(ns migratus.testcontainers.postgres
  "Integration tests for postgresql using testcontainers.org"
  {:authors ["Eugen Stan"]}
  (:require [clj-test-containers.core :as tc]
            [clojure.tools.logging :as log]
            [clojure.test :refer [deftest is testing]]
            [migratus.test.migration.sql :as test-sql]
            [migratus.core :as migratus]
            [migratus.database :as db]
            [migratus.migration.sql :as sql-mig]
            [migratus.migrations :as mig]
            [migratus.protocols :as proto]
            [migratus.utils :as utils]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [next.jdbc.transaction :as jdbc-tx])
  (:import java.sql.SQLException))

(def postgres-image (or (System/getenv "MIGRATUS_TESTCONTAINERS_POSTGRES_IMAGE") 
                        "postgres:14"))

(def pg-container-spec {:image-name    postgres-image
                        :exposed-ports [5432]
                        :env-vars      {"POSTGRES_PASSWORD" "pw"}
                        :wait-for      {:wait-strategy :port}})


(defn- pg-datasource
  "A datasource for the container, once it accepts connections. The port is open
   before that, since the image restarts the server after initializing it."
  [initialized-pg-container]
  (let [ds (jdbc/get-datasource {:dbtype   "postgresql"
                                 :dbname   "postgres"
                                 :user     "postgres"
                                 :password "pw"
                                 :host     (:host initialized-pg-container)
                                 :port     (get (:mapped-ports initialized-pg-container) 5432)})]
    (loop [attempts 60]
      (when-let [e (try
                     (jdbc/execute! ds ["SELECT 1"])
                     nil
                     (catch SQLException e e))]
        (when (zero? attempts)
          (throw e))
        (Thread/sleep 500)
        (recur (dec attempts))))
    ds))


(deftest postgres-migrations-test

  (testing "Migrations are applied successfully in PostgreSQL."
    (binding [;; Testing that everything works even if some wrapper code prohibits nested transactions.
              jdbc-tx/*nested-tx* :prohibit]
      (let [pg-container (tc/create pg-container-spec)
            initialized-pg-container (tc/start! pg-container)
            meta->table-names #(into #{} (map :pg_class/table_name %))]
        (let [ds (pg-datasource initialized-pg-container)
              config {:store                :database
                      :migration-dir        "migrations-postgres"
                      :init-script          "init.sql"
                      :migration-table-name "foo_bar"
                      :db                   {:datasource ds}}]
          (is (= [] (test-sql/db-tables-and-views ds)) "db is empty before migrations")

          ;; init
          (migratus/init config)
          (let [db-meta (test-sql/db-tables-and-views ds)
                table-names (meta->table-names db-meta)]
            (is (= #{"foo"} table-names) "db is initialized"))
          ;; #93: the init script uses --;; separators and a comment-only
          ;; section, and inserts a value containing '--'. Splitting must run
          ;; each statement while leaving '--' inside the literal intact.
          (is (= "5--10"
                 (:note (jdbc/execute-one! ds ["SELECT note FROM foo WHERE id = 1"]
                                           {:builder-fn rs/as-unqualified-lower-maps})))
              "'--' inside the init-script string literal is preserved on postgres")

          ;; migrate
          (migratus/migrate config)
          (let [db-meta (test-sql/db-tables-and-views ds)
                table-names (meta->table-names db-meta)
                expected-tables #{"quux" "foo" "foo_bar"
                                  (db/run-table-name "foo_bar")
                                  (db/run-members-table-name "foo_bar")}]
            (log/info "Tables are" table-names)
            (is (= expected-tables table-names))))

        (tc/stop! initialized-pg-container)))))

(deftest comments-test
  (let [pg-container (tc/create pg-container-spec)
        initialized-pg-container (tc/start! pg-container)]
    (let [ds     (pg-datasource initialized-pg-container)
          config {:store                :database
                  :migration-dir        "migrations-postgres-comments"
                  :migration-table-name "comments_migrations"
                  :db                   {:datasource ds}}
          query  (fn [sql]
                   (jdbc/execute-one! ds [sql] {:builder-fn rs/as-unqualified-lower-maps}))]
      (testing "issue #208: comments can follow the semicolon"
        (is (nil? (migratus/migrate config)))
        (is (= ["create-note"] (migratus/completed-list config))))
      (testing "'--' in a string literal or a function body isn't taken for a comment"
        (is (= {:note "5--10--"} (query "SELECT first_note() AS note")))
        (is (re-find #"-- it's kept" (:prosrc (query "SELECT prosrc FROM pg_proc WHERE proname = 'first_note'")))))
      (testing "the down migration is parsed the same way"
        (migratus/rollback config)
        (is (= [] (migratus/completed-list config)))))
    (tc/stop! initialized-pg-container)))

(deftest failure-test
  (let [pg-container (tc/create pg-container-spec)
        initialized-pg-container (tc/start! pg-container)]
    (let [ds     (pg-datasource initialized-pg-container)
          config {:store                :database
                  :migration-dir        "migrations-postgres-comments"
                  :migration-table-name "failure_migrations"
                  :db                   {:datasource ds}}]
      (testing "the error thrown is the one that made the migration fail, not that the transaction is aborted"
        (jdbc/execute! ds ["CREATE TABLE note(id bigint)"])
        (is (thrown-with-msg? Exception #"relation \"note\" already exists" (migratus/migrate config)))
        (jdbc/execute! ds ["DROP TABLE note"]))
      (testing "issue #241: not being permitted to reserve the migration table isn't the same as it being reserved"
        (jdbc/execute! ds ["CREATE ROLE reader LOGIN PASSWORD 'pw'"])
        (jdbc/execute! ds ["GRANT SELECT ON failure_migrations TO reader"])
        (with-open [conn (jdbc/get-connection ds {:user "reader" :password "pw"})]
          (is (thrown-with-msg? Exception #"permission denied"
                (migratus/migrate (assoc config :db {:connection conn})))))
        (jdbc/execute! ds ["GRANT INSERT, DELETE ON failure_migrations TO reader"])
        (jdbc/execute! ds ["ALTER ROLE reader SET default_transaction_read_only = on"])
        (with-open [conn (jdbc/get-connection ds {:user "reader" :password "pw"})]
          (is (thrown-with-msg? Exception #"read-only transaction"
                (migratus/migrate (assoc config :db {:connection conn}))))))
      (testing "a failed migration doesn't leave the table reserved"
        (is (nil? (migratus/migrate config)))
        (is (= ["create-note"] (migratus/completed-list config)))))
    (tc/stop! initialized-pg-container)))

(deftest concurrent-migrate-test
  (testing "instances started at the same time wait for each other, and none of them fails"
    (let [pg-container (tc/create pg-container-spec)
          initialized-pg-container (tc/start! pg-container)]
      (let [ds      (pg-datasource initialized-pg-container)
            config  {:store         :database
                     :migration-dir "migrations"
                     :db            {:datasource ds}
                     ;; long enough for the others to be waiting
                     :modify-sql-fn (fn [sql] (Thread/sleep 100) sql)}
            start   (promise)
            ;; not futures, those would share the bindings of this thread
            results (repeatedly 3 promise)
            threads (mapv (fn [result]
                            (doto (Thread. ^Runnable (fn []
                                                       @start
                                                       (deliver result (try
                                                                         (migratus/migrate config)
                                                                         (catch Throwable t t)))))
                              .start))
                          results)]
        (deliver start true)
        (run! #(.join ^Thread %) threads)
        (is (= [nil nil nil] (mapv deref results)))
        (is (= 3 (count (migratus/completed-list config))))
        (is (= [] (migratus/pending-list config)))
        (tc/stop! initialized-pg-container)))))

(deftest single-transaction-rollback-test
  (testing "issue #274: :migrate-in-transaction? runs a whole batch of pending migrations atomically"
    (let [pg-container (tc/create pg-container-spec)
          initialized-pg-container (tc/start! pg-container)]
      (let [ds (pg-datasource initialized-pg-container)
            table-exists? (fn [table]
                            (contains? (->> (test-sql/db-tables-and-views ds)
                                            (map :pg_class/table_name)
                                            (into #{}))
                                       table))
            base-config {:store                :database
                        :migration-dir        "migrations-postgres-single-tx"
                        :migration-table-name "single_tx_migrations"
                        :db                   {:datasource ds}}]

        (testing "by default, an earlier successful migration in the batch survives a later failure"
          (is (thrown? Throwable (migratus/migrate base-config)))
          (is (table-exists? "good_table")))

        (jdbc/execute! ds ["DROP TABLE IF EXISTS good_table"])
        (jdbc/execute! ds ["DROP TABLE IF EXISTS single_tx_migrations"])

        (testing "with :migrate-in-transaction? true, the whole batch (including the earlier success) is rolled back"
          (is (thrown? Throwable (migratus/migrate (assoc base-config :migrate-in-transaction? true))))
          (is (not (table-exists? "good_table"))))

        (tc/stop! initialized-pg-container)))))

(deftest repeatable-migration-test
  (testing "repeatable migrations run after regular ones, react to schema created earlier in the batch,
           and are skipped on the next run while their checksum is unchanged"
    (let [pg-container (tc/create pg-container-spec)
          initialized-pg-container (tc/start! pg-container)]
      (let [ds (pg-datasource initialized-pg-container)
            config {:store                :database
                    :migration-dir        "migrations-repeatable"
                    :init-script          "init.sql"
                    :migration-table-name "repeatable_migrations"
                    :db                   {:datasource ds}}
            updated-at (fn []
                        (:updated_at (jdbc/execute-one! ds ["SELECT updated_at FROM quux WHERE id = 1"]
                                                        {:builder-fn rs/as-unqualified-lower-maps})))
            trigger-applied-at (fn []
                                 (:applied (jdbc/execute-one!
                                            ds ["SELECT applied FROM repeatable_migrations WHERE checksum IS NOT NULL"]
                                            {:builder-fn rs/as-unqualified-lower-maps})))]
        (migratus/init config)
        (migratus/migrate config)

        (testing "the repeatable migration's trigger, which depends on the quux table from an earlier migration, fires on update"
          (jdbc/execute! ds ["INSERT INTO quux(id, name) VALUES (1, 'a')"])
          (is (nil? (updated-at)))
          (jdbc/execute! ds ["UPDATE quux SET name = 'b' WHERE id = 1"])
          (is (some? (updated-at))))

        (testing "re-running migrate with an unchanged checksum does not re-apply the repeatable migration"
          (let [applied-before (trigger-applied-at)]
            (migratus/migrate config)
            (is (= applied-before (trigger-applied-at)))))

        (testing "a changed checksum re-applies the repeatable migration"
          (let [applied-before  (trigger-applied-at)
                original-list-migrations mig/list-migrations
                ;; same trigger, with a harmless comment added so its checksum differs
                changed-sql     (str "-- :repeatable\n"
                                     "-- recreate the trigger (content changed)\n"
                                     "CREATE OR REPLACE FUNCTION quux_set_updated_at()\n"
                                     "RETURNS TRIGGER AS $$\nBEGIN\n  NEW.updated_at = now();\n  RETURN NEW;\nEND;\n"
                                     "$$ LANGUAGE plpgsql;\n"
                                     "--;;\n"
                                     "DROP TRIGGER IF EXISTS quux_set_updated_at ON quux;\n"
                                     "--;;\n"
                                     "CREATE TRIGGER quux_set_updated_at\nBEFORE UPDATE ON quux\n"
                                     "FOR EACH ROW\nEXECUTE PROCEDURE quux_set_updated_at();\n")
                changed-migration (sql-mig/->RepeatableSqlMigration
                                    20220820030300 "create-trigger-quux" changed-sql
                                    (utils/crc32 changed-sql))]
            (with-redefs [mig/list-migrations
                          (fn [cfg]
                            (conj (remove #(= "create-trigger-quux" (proto/name %))
                                          (original-list-migrations cfg))
                                  changed-migration))]
              (migratus/migrate config))
            (is (not= applied-before (trigger-applied-at))
                "the repeatable migration re-ran because its checksum changed")))

        (tc/stop! initialized-pg-container)))))

(deftest repeatable-in-single-transaction-test
  (testing "a repeatable migration can be applied in the batch transaction before any run has been tracked"
    (let [pg-container (tc/create pg-container-spec)
          initialized-pg-container (tc/start! pg-container)]
      (let [ds (pg-datasource initialized-pg-container)
            config {:store                   :database
                    :migration-dir           "migrations-repeatable"
                    :init-script             "init.sql"
                    :migrate-in-transaction? true
                    :db                      {:datasource ds}}]
        (migratus/init config)
        (is (nil? (migratus/up config 20220820030400 20220820030300)))
        (is (= ["create-table-quux"] (migratus/completed-list config)))
        (is (= [] (migratus/pending-list config)))
        (tc/stop! initialized-pg-container)))))
