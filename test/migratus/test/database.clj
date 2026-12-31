;;;; Copyright © 2011 Paul Stadig
;;;;
;;;; Licensed under the Apache License, Version 2.0 (the "License"); you may not
;;;; use this file except in compliance with the License.  You may obtain a copy
;;;; of the License at
;;;;
;;;;   http://www.apache.org/licenses/LICENSE-2.0
;;;;
;;;; Unless required by applicable law or agreed to in writing, software
;;;; distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
;;;; WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.  See the
;;;; License for the specific language governing permissions and limitations
;;;; under the License.
(ns migratus.test.database
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [next.jdbc.quoted :as q]
            [next.jdbc.sql :as sql]
            [migratus.protocols :as proto]
            [migratus.core :as core]
            [migratus.migrations :as mig]
            [clojure.test :refer :all]
            [migratus.database :refer :all :as db]
            [clojure.tools.logging :as log]
            [clojure.tools.logging.test :as log-test]
            [migratus.test.migration.edn :as test-edn]
            [migratus.test.migration.sql :as test-sql]
            [migratus.utils :as utils])
  (:import java.io.File
           [java.sql Connection SQLException]
           java.time.Instant
           java.util.jar.JarFile
           (java.util.concurrent CancellationException)))

(def config (merge test-sql/test-config
                   {:store                :database
                    :command-separator    ";"
                    :migration-table-name "foo_bar"}))

(defn verify-data [config table-name]
  (let [db     (connect* (:db config))
        conn   (:connection db)
        result (sql/query conn
                          [(str "SELECT * from " table-name)]
                          {:builder-fn rs/as-unqualified-lower-maps})]
    (.close conn)
    result))

(defn test-with-store [store & commands]
  (try
    (proto/connect store)
    (doseq [cmd commands]
      (cmd (proto/config store)))
    (finally
      (proto/disconnect store))))

(use-fixtures :each test-sql/setup-test-db)

(def db-mem {:dbtype "h2:mem"
             :name "mem-db"})

(deftest test-connect*-returns-a-connection
  (testing "connect* works with a ^java.sql.Connection"
    (let [ds (jdbc/get-datasource db-mem)]
      (with-open [connection (jdbc/get-connection ds)]
        (let [res (db/connect* {:connection connection})]
          (is (map? res) "connect* response is a map")
          (is (contains? res :connection) "connect* response contains :connection")
          (is (instance? Connection (:connection res))
              "connect* response has a ^java.sql.Connection")
          (is (= connection (:connection res))
              "connect* response contains the same connection we passed")))))

  (testing "connect* works with a ^javax.sql.DataSource"
    (let [ds (jdbc/get-datasource db-mem)
          res (db/connect* {:datasource ds})]
      (is (map? res) "connect* response is a map")
      (is (contains? res :connection) "connect* response contains :connection")
      (is (instance? Connection (:connection res))
          "connect* response has a ^java.sql.Connection")))

  (testing "connect* works with a db spec"
    (let [res (db/connect* db-mem)]
      (is (map? res) "connect* response is a map")
      (is (contains? res :connection) "connect* response contains :connection")
      (is (instance? Connection (:connection res))
          "connect* response has a ^java.sql.Connection"))))

(deftest test-find-init-script-resource
  (testing "finds init.sql under migrations/ in a JAR file"
    (let [jar-file    (JarFile. "test/migrations-jar/init-test.jar")
          init-script (find-init-script-resource "migrations/" jar-file "init.sql")]
      (is (not (nil? init-script)))
      (is (= "CREATE SCHEMA foo;\n" (slurp init-script)))))
  (testing "a script that isn't in the JAR file isn't found"
    (is (nil? (find-init-script-resource "migrations/" (JarFile. "test/migrations-jar/init-test.jar") "nope.sql")))))

(deftest test-make-store
  (testing "should create default table name"
    (is (not (test-sql/verify-table-exists?
               (dissoc config :migration-table-name) default-migrations-table)))
    (test-with-store
      (proto/make-store (dissoc config :migration-table-name))
      (fn [config]
        (is (test-sql/verify-table-exists? config default-migrations-table)))))
  (test-sql/reset-db)
  (testing "should create schema_migrations table"
    (is (not (test-sql/verify-table-exists? config "foo_bar")))
    (test-with-store
      (proto/make-store config)
      (fn [config]
        (is (test-sql/verify-table-exists? config "foo_bar")))))
  (test-sql/reset-db)
  (testing "should use complex table name"
    (let [table-name "U&\"\\00d6ffnungszeit\""
          config (assoc config :migration-table-name table-name)]
      (is (not (test-sql/verify-table-exists? config table-name)))
      (test-with-store
        (proto/make-store config)
        (fn [config]
          (is (test-sql/verify-table-exists? config table-name)))))))

(deftest test-make-store-pass-conn
  (testing "should create default table name"
    (is (not (test-sql/verify-table-exists?
              (dissoc config :migration-table-name) default-migrations-table)))
    (test-with-store
     (proto/make-store (-> (dissoc config :migration-table-name)
                           (assoc :db {:connection (jdbc/get-connection (:db config))})))
     (fn [_]
       (test-sql/verify-table-exists? (dissoc config :migration-table-name)
                                      default-migrations-table))))
  (test-sql/reset-db))

(deftest test-init
  (testing "db init"
    (let [config (assoc config :init-script "init.sql")]
      (test-sql/reset-db)
      (let [store (proto/make-store config)]
        (proto/init store)
        (is (test-sql/verify-table-exists? config "foo")))
      (test-sql/reset-db)
      (let [store (proto/make-store (assoc config :init-in-transaction? false))]
        (proto/init store)
        (is (test-sql/verify-table-exists? config "foo"))))))

(deftest test-init-parses-multiple-statements
  (testing "init parses the init script the same way migrations do, running each --;; statement separately (#93)"
    (let [seen (atom [])
          cfg  (-> config
                   (assoc :init-script "init-multiple.sql")
                   (assoc :modify-sql-fn (fn [sql]
                                           (swap! seen conj sql)
                                           sql)))]
      (doseq [init-cfg [cfg (assoc cfg :init-in-transaction? false)]]
        (test-sql/reset-db)
        (reset! seen [])
        (let [store (proto/make-store init-cfg)]
          (proto/init store)
          (is (= 2 (count @seen))
              "init should invoke modify-sql-fn once per --;; statement")
          (is (test-sql/verify-table-exists? init-cfg "init_first"))
          (is (test-sql/verify-table-exists? init-cfg "init_second")))))))

(deftest test-init-handles-comments-and-literals
  (testing "init preserves '--' inside string literals and skips comment-only sections (#93)"
    (let [cfg (assoc config :init-script "init-comment-edge.sql")]
      (doseq [init-cfg [cfg (assoc cfg :init-in-transaction? false)]]
        (test-sql/reset-db)
        (let [store (proto/make-store init-cfg)]
          (proto/init store)
          (is (test-sql/verify-table-exists? init-cfg "init_edge"))
          (is (= [{:v "5--10"}] (verify-data init-cfg "init_edge"))
              "the '--' inside the string literal must not be stripped as a comment"))))))

(deftest test-migrate
  (is (not (test-sql/verify-table-exists? config "foo")))
  (is (not (test-sql/verify-table-exists? config "bar")))
  (is (not (test-sql/verify-table-exists? config "quux")))
  (is (not (test-sql/verify-table-exists? config "quux2")))
  (core/migrate config)
  (is (test-sql/verify-table-exists? config "foo"))
  (is (test-sql/verify-table-exists? config "bar"))
  (is (test-sql/verify-table-exists? config "quux"))
  (is (test-sql/verify-table-exists? config "quux2"))
  (core/down config 20111202110600)
  (is (not (test-sql/verify-table-exists? config "foo")))
  (is (test-sql/verify-table-exists? config "bar"))
  (is (test-sql/verify-table-exists? config "quux"))
  (is (test-sql/verify-table-exists? config "quux2"))
  (core/migrate config)
  (is (test-sql/verify-table-exists? config "foo"))
  (is (test-sql/verify-table-exists? config "bar"))
  (is (test-sql/verify-table-exists? config "quux"))
  (is (test-sql/verify-table-exists? config "quux2"))
  (core/down config 20111202110600 20120827170200)
  (is (not (test-sql/verify-table-exists? config "foo")))
  (is (test-sql/verify-table-exists? config "bar"))
  (is (not (test-sql/verify-table-exists? config "quux")))
  (is (not (test-sql/verify-table-exists? config "quux2")))
  (core/up config 20111202110600 20120827170200)
  (is (test-sql/verify-table-exists? config "foo"))
  (is (test-sql/verify-table-exists? config "bar"))
  (is (test-sql/verify-table-exists? config "quux"))
  (is (test-sql/verify-table-exists? config "quux2")))

(defn comment-out-bar-statements [sql]
  (if (re-find #"CREATE TABLE IF NOT EXISTS bar" sql)
    (str "-- " sql)
    sql))

(defn multi-bar-statements [sql]
  (if (re-find #"CREATE TABLE IF NOT EXISTS bar" sql)
    ["CREATE TABLE IF NOT EXISTS bar1"
     "CREATE TABLE IF NOT EXISTS bar2"]
    sql))

(deftest test-migrate-with-modify-sql-fn
  (is (not (test-sql/verify-table-exists? config "foo")))
  (is (not (test-sql/verify-table-exists? config "bar")))
  (is (not (test-sql/verify-table-exists? config "quux")))
  (is (not (test-sql/verify-table-exists? config "quux2")))
  (core/migrate (assoc config :modify-sql-fn comment-out-bar-statements))
  (is (test-sql/verify-table-exists? config "foo"))
  (is (not (test-sql/verify-table-exists? config "bar")))
  (is (test-sql/verify-table-exists? config "quux"))
  (is (test-sql/verify-table-exists? config "quux2")))

(deftest test-migrate-with-multi-statement-modify-sql-fn
  (is (not (test-sql/verify-table-exists? config "foo")))
  (is (not (test-sql/verify-table-exists? config "bar")))
  (is (not (test-sql/verify-table-exists? config "quux")))
  (is (not (test-sql/verify-table-exists? config "quux2")))
  (core/migrate (assoc config :modify-sql-fn multi-bar-statements))
  (is (test-sql/verify-table-exists? config "foo"))
  (is (not (test-sql/verify-table-exists? config "bar")))
  (is (test-sql/verify-table-exists? config "bar1"))
  (is (test-sql/verify-table-exists? config "bar2"))
  (is (test-sql/verify-table-exists? config "quux"))
  (is (test-sql/verify-table-exists? config "quux2")))

(deftest test-migration-table-creation-is-hooked
  (let [hook-called (atom false)]
    (core/migrate
      (assoc config
        :migration-table-name "schema_migrations"
        :modify-sql-fn (fn [sql]
                         (when (re-find #"CREATE TABLE schema_migrations" sql)
                           (reset! hook-called true))
                         sql)))
    (is @hook-called)))

(defn- add-extra-table [sql]
  [sql "CREATE TABLE IF NOT EXISTS extra(id bigint)"])

(deftest test-modify-sql-fn-can-return-multiple-statements
  (testing "for the statements that set up the migration table"
    (core/migrate (assoc config
                    :migration-dir "migrations-no-such-dir"
                    :modify-sql-fn add-extra-table))
    (is (test-sql/verify-table-exists? config "foo_bar"))
    (is (test-sql/verify-table-exists? config "extra")))
  (testing "for the init script"
    (doseq [in-transaction? [true false]]
      (test-sql/reset-db)
      (core/init (assoc config
                   :init-script "init.sql"
                   :init-in-transaction? in-transaction?
                   :modify-sql-fn add-extra-table))
      (is (test-sql/verify-table-exists? config "foo"))
      (is (test-sql/verify-table-exists? config "extra")))))

(deftest test-migration-table-name-with-slash
  (let [config (assoc config :migration-table-name "\"a/b\"")]
    (is (nil? (core/migrate config)))
    (is (test-sql/verify-table-exists? config "foo"))
    (is (= 3 (count (core/completed-list config))))
    (core/down config 20111202110600)
    (is (= 2 (count (core/completed-list config))))))

(deftest test-migration-table-name-as-symbol
  (let [config (assoc config :migration-table-name 'foo_bar)]
    (is (nil? (core/migrate config)))
    (is (= 3 (count (core/completed-list config))))))

(deftest test-mark-not-complete-all-accepts-a-wrapped-connection
  (core/migrate config)
  (with-open [conn (jdbc/get-connection (:db config))]
    (mark-not-complete-all {:connection conn} "foo_bar" [20111202110600 20111202113000]))
  (is (= ["multiple-statements"] (core/completed-list config))))

(deftest test-migrate-until-just-before
  (is (not (test-sql/verify-table-exists? config "foo")))
  (is (not (test-sql/verify-table-exists? config "bar")))
  (is (not (test-sql/verify-table-exists? config "quux")))
  (is (not (test-sql/verify-table-exists? config "quux2")))
  (core/migrate-until-just-before config 20120827170200)
  (is (test-sql/verify-table-exists? config "foo"))
  (is (test-sql/verify-table-exists? config "bar"))
  (is (not (test-sql/verify-table-exists? config "quux")))
  (is (not (test-sql/verify-table-exists? config "quux2")))
  (core/migrate config)
  (is (test-sql/verify-table-exists? config "foo"))
  (is (test-sql/verify-table-exists? config "bar"))
  (is (test-sql/verify-table-exists? config "quux"))
  (is (test-sql/verify-table-exists? config "quux2")))

(deftest test-rollback-until-just-after
  (core/migrate config)
  (is (test-sql/verify-table-exists? config "foo"))
  (is (test-sql/verify-table-exists? config "bar"))
  (is (test-sql/verify-table-exists? config "quux"))
  (is (test-sql/verify-table-exists? config "quux2"))
  (core/rollback-until-just-after config 20111202110600)
  (is (test-sql/verify-table-exists? config "foo"))
  (is (not (test-sql/verify-table-exists? config "bar")))
  (is (not (test-sql/verify-table-exists? config "quux")))
  (is (not (test-sql/verify-table-exists? config "quux2"))))

(deftest test-mark-not-complete-conforms-to-jdbc-spec
  (testing "mark-not-complete should pass a keyword table-name to next.jdbc.sql/delete! (issue #279)"
    (require 'next.jdbc.specs)
    (let [instrument!   (resolve 'next.jdbc.specs/instrument)
          unstrument!   (resolve 'next.jdbc.specs/unstrument)]
      (try
        (instrument!)
        (core/migrate config)
        (is (test-sql/verify-table-exists? config "bar"))
        (core/down config 20111202113000)
        (is (not (test-sql/verify-table-exists? config "bar")))
        (finally
          (unstrument!))))))


(comment

  (use 'clojure.tools.trace)
  (trace-ns migratus.test.migration.sql)
  (trace-ns migratus.test.database)
  (trace-ns migratus.database)
  (trace-ns migratus.migration.sql)
  (trace-ns migratus.protocols)
  (trace-ns migratus.core)
  (trace-ns next.jdbc)
  (trace-ns next.jdbc.sql)
  (trace-ns next.jdbc.protocols)

  (run-test test-rollback-until-just-after)
  (run-test test-squash)

  (core/migrate config)
  (db/mark-unreserved (:db config) "foo_bar")
  (db/mark-reserved (:db config) "foo_bar")

  (jdbc/execute! (:db config) ["select * from foo_bar"])
  (next.jdbc.sql/insert! (:db config) "foo_bar" {:id -1})
  (jdbc/execute-one! (:db config) ["insert into foo_bar(id) values (?)" -1] {:return-keys false})

  (jdbc/execute! (:db config)
                 [(str "CREATE TABLE " (q/ansi "table")
                       "(id BIGINT UNIQUE NOT NULL, applied TIMESTAMP,
                        description VARCHAR(1024) )")])
  (run-test test-init)
  (run-test test-rollback-until-just-after)
  (run-test test-backing-out-bad-migration-no-tx)

  )


(deftest test-migration-ignored-when-already-reserved
  (test-with-store
    (proto/make-store config)
    (fn [{:keys [db migration-table-name] :as config}]
      (testing "can only reserve once"
        (is (mark-reserved db migration-table-name))
        (is (not (mark-reserved db migration-table-name))))
      (testing "migrations don't run when locked"
        (is (not (test-sql/verify-table-exists? config "foo")))
        (is (= :ignore (core/migrate config)))
        (is (not (test-sql/verify-table-exists? config "foo"))))
      (testing "migrations run once lock is freed"
        (mark-unreserved db migration-table-name)
        (is (nil? (core/migrate config)))
        (is (test-sql/verify-table-exists? config "foo")))
      (testing "rollback migration isn't run when locked"
        (is (mark-reserved db migration-table-name))
        (core/down config 20111202110600)
        (is (test-sql/verify-table-exists? config "foo")))
      (testing "rollback migration run once lock is freed"
        (mark-unreserved db migration-table-name)
        (core/down config 20111202110600)
        (is (not (test-sql/verify-table-exists? config "foo")))))))

(comment
  (run-test test-migration-ignored-when-already-reserved)

  )

(deftest test-failure-to-reserve-is-not-a-reservation
  (testing "an error that isn't about another instance's reservation is thrown (#241)"
    (doseq [e [(ex-info "Call to next.jdbc.sql/insert! did not conform to spec." {})
               (SQLException. "permission denied for table foo_bar" "42501")
               (SQLException. "connection refused" "08001")
               (SQLException. "cannot execute INSERT in a read-only transaction" "25006")]]
      (with-redefs [sql/insert! (fn [& _] (throw e))]
        (is (identical? e (try (core/migrate config) (catch Exception e e))))
        (is (identical? e (try (core/migrate (assoc config :migration-dir "migrations-no-tx"))
                               (catch Exception e e))))))
    (is (not (test-sql/verify-table-exists? config "foo"))))
  (testing "a conflicting row or lock means the table is reserved"
    (doseq [e [(SQLException. "duplicate key" "23505")
               (SQLException. "lock timeout" "HYT00")
               (SQLException. "no SQLState, as from SQLite")]]
      (with-redefs [sql/insert! (fn [& _] (throw e))]
        (is (= :ignore (core/migrate config)))))))

(deftest test-original-error-is-thrown-when-unreserving-fails
  (testing "Postgres rejects every statement, including the delete, once one failed in a transaction"
    (with-redefs [sql/delete! (fn [& _] (throw (SQLException. "current transaction is aborted" "25P02")))]
      (is (thrown-with-msg? SQLException #"MOST"
            (core/migrate (assoc config :migration-dir "migrations-intentionally-broken")))))))

(defn copy-dir
  [^File from ^File to]
  (when-not (.exists to)
    (.mkdirs to))
  (doseq [f (.listFiles from)
          :when (.isFile f)]
    (io/copy f (io/file to (.getName f)))))

(deftest test-migration-sql-edn-mixed
  (let [migration-dir (io/file "test/migrations-mixed")
        test-config   (merge config
                             test-edn/test-config
                             {:parent-migration-dir "test"
                              :migration-dir "migrations-mixed"})]
    (try
      (utils/recursive-delete (io/file test-edn/test-dir))
      (utils/recursive-delete migration-dir)
      (copy-dir (io/file "test/migrations") migration-dir)
      (copy-dir (io/file "test/migrations-edn") migration-dir)

      (is (not (test-sql/verify-table-exists? test-config "foo")))
      (is (not (test-sql/verify-table-exists? test-config "bar")))
      (is (not (test-sql/verify-table-exists? test-config "quux")))
      (is (not (test-sql/verify-table-exists? test-config "quux2")))
      (is (not (test-edn/test-file-exists?)))

      (core/migrate test-config)

      (is (test-sql/verify-table-exists? test-config "foo"))
      (is (test-sql/verify-table-exists? test-config "bar"))
      (is (test-sql/verify-table-exists? test-config "quux"))
      (is (test-sql/verify-table-exists? test-config "quux2"))
      (is (test-edn/test-file-exists?))

      (finally
        (utils/recursive-delete migration-dir)))))

(deftest test-squashing-list
  (core/migrate config)
  (let [squashing-list (core/squashing-list config 20111202110600 20241202113000)]
    (is (= squashing-list ["create-foo-table"
                           "create-bar-table"
                           "multiple-statements"]))))

(deftest test-create-squash-and-squash-between
  (let [migration-dir (io/file "test/migrations-squash")
        config (merge config
                      test-edn/test-config
                      {:parent-migration-dir "test"
                       :migration-dir "migrations-squash"})]
    (try
      (utils/recursive-delete migration-dir)
      (copy-dir (io/file "test/migrations1") migration-dir)
      (core/migrate config)
      (core/create-squash config 20111202110600 20241202113000 "test-squash")
      (is (test-sql/verify-table-exists? config "foo1"))
      (is (test-sql/verify-table-exists? config "bar1"))
      (is (.exists (io/file (str migration-dir "/20220604113000-test-squash.up.sql"))))
      (is (.exists (io/file (str migration-dir "/20220604113000-test-squash.down.sql"))))
      (core/squash-between config 20111202110600 20241202113000 "test-squash")
      (is (test-sql/verify-table-exists? config "foo1"))
      (is (test-sql/verify-table-exists? config "bar1"))
      (let [from-db (verify-data config (:migration-table-name config))]
        (is (= (map #(dissoc % :applied :checksum) from-db)
               '({:id          20220604113000,
                  :description "test-squash"}))))
      (finally
        (utils/recursive-delete migration-dir)))))

(deftest test-create-squash-with-not-applied-migrations
  (let [migration-dir (io/file "test/migrations-squash")
        config (merge config
                      test-edn/test-config
                      {:parent-migration-dir "test"
                       :migration-dir "migrations-squash"})]
    (try
      (utils/recursive-delete migration-dir)
      (copy-dir (io/file "test/migrations") migration-dir)
      (core/create-squash config 20111202110600 20241202113000 "test-squash")
      (catch IllegalArgumentException e
        (is (re-find #"Migration 20111202110600 is not applied. Apply it first." (.getMessage e))))
      (finally
        (utils/recursive-delete migration-dir)))))

(deftest test-create-squash-only-deletes-what-it-squashes
  (let [dir    (io/file "test/migrations-squash")
        config (assoc config :migration-dir "migrations-squash")
        files  #(set (map (fn [^File f] (.getName f)) (.listFiles dir)))]
    (try
      (utils/recursive-delete dir)
      (.mkdirs dir)
      (doseq [[id name] [[1 "fix"] [2 "add"] [3 "fix"]]]
        (spit (io/file dir (format "%d-%s.up.sql" id name)) (format "create table t%d(id int);" id))
        (spit (io/file dir (format "%d-%s.down.sql" id name)) (format "drop table t%d;" id)))
      (core/up config 1)
      (testing "nothing is deleted if one of the migrations isn't applied"
        (let [before (files)]
          (is (thrown-with-msg? IllegalArgumentException #"Migration 2 is not applied"
                (core/create-squash config 1 2 "squashed")))
          (is (= before (files)))))
      (testing "nothing is created if there are no migrations in the range"
        (let [before (files)]
          (is (thrown-with-msg? IllegalArgumentException #"No migrations between 7 and 9"
                (core/create-squash config 7 9 "squashed")))
          (is (= before (files)))))
      (testing "a migration outside the range is kept, even if it has the same name as one inside"
        (core/up config 2)
        (core/create-squash config 1 2 "squashed")
        (is (= #{"2-squashed.up.sql" "2-squashed.down.sql" "3-fix.up.sql" "3-fix.down.sql"}
               (files)))
        (is (= "create table t1(id int);\n--;;\ncreate table t2(id int);"
               (slurp (io/file dir "2-squashed.up.sql")))))
      (finally
        (utils/recursive-delete dir)))))




(comment

  (run-test test-migration-ignored-when-already-reserved)
  )


(deftest test-description-and-applied-fields
  (core/migrate config)
  (let [from-db (verify-data config (:migration-table-name config))]
    (testing "descriptions match")
    (is (= (map #(dissoc % :applied :checksum) from-db)
           '({:id          20111202110600,
              :description "create-foo-table"}
              {:id          20111202113000,
               :description "create-bar-table"}
              {:id          20120827170200,
               :description "multiple-statements"})))
    (testing "applied are timestamps")
    (is (every? identity (map #(-> %
                                   :applied
                                   type
                                   (= java.sql.Timestamp))
                              from-db)))))

(defn- test-backing-out* [test-config]
  (let [{:keys [db migration-table-name]} test-config]
    (testing "should fail")
    (is (thrown? Throwable (core/migrate test-config)))
    (testing "first statement in migration was backed out because second one failed")
    (is (not (test-sql/verify-table-exists? test-config "quux2")))
    (testing "third statement in migration was backed out because second one failed")
    (is (not (test-sql/verify-table-exists? test-config "quux3")))
    (testing "migration was not applied")
    (is (not (complete? db migration-table-name 20120827170200)))
    #_#_(testing "table should be unreserved after migration failure")
    (is (false? (mark-reserved db migration-table-name)))))

(deftest test-backing-out-bad-migration
  (log/debug "running backout tests")
  (test-backing-out* (assoc config :migration-dir "migrations-intentionally-broken")))

(deftest test-backing-out-bad-migration-no-tx
  (log/debug "running backout tests without tx")
  (test-backing-out* (assoc config :migration-dir "migrations-intentionally-broken-no-tx")))

(deftest test-comment-parsing-in-migration
  (log/debug "running comment parsing test")
  (is (not (test-sql/verify-table-exists? config "quux")))
  (core/migrate (assoc config :migration-dir "migrations-parse"))
  (is (test-sql/verify-table-exists? config "quux"))
  (core/down config 20241012170200))

(deftest test-no-tx-migration
  (let [{:keys [db migration-table-name] :as test-config} (assoc config :migration-dir "migrations-no-tx")]
    (is (not (test-sql/verify-table-exists? test-config "foo")))
    (core/migrate test-config)
    (is (test-sql/verify-table-exists? test-config "foo"))
    (core/down test-config 20111202110600)
    (is (not (test-sql/verify-table-exists? test-config "foo")))))

(deftest test-no-tx-migration-pass-conn
  (with-open [conn (jdbc/get-connection (:db config))]
    (let [test-config (assoc config
                                   :migration-dir "migrations-no-tx"
                                   :db {:connection conn :managed-connection? true})]
      (is (not (test-sql/verify-table-exists? test-config "foo")))
      (core/migrate test-config)
      (is (test-sql/verify-table-exists? test-config "foo"))
      (core/down test-config 20111202110600)
      (is (not (test-sql/verify-table-exists? test-config "foo"))))))

(deftest test-cancellation-observed
  (let [lines-processed (atom 0)
        future-instance (atom nil)
        future-instance-set (promise)
        migration-in-future (future (core/migrate
                                     (assoc config
                                       :migration-table-name "schema_migrations"
                                       :modify-sql-fn (fn [sql]
                                                        (when (re-find #"CREATE TABLE schema_migrations" sql)
                                                          (deref future-instance-set)
                                                          (future-cancel @future-instance))
                                                        (swap! lines-processed inc)
                                                        sql))))]
    (reset! future-instance migration-in-future)
    (deliver future-instance-set true)
    (is (thrown? CancellationException @migration-in-future))
    (Thread/sleep 100)
    (is (= 1 @lines-processed))))

(deftest test-upgrade-from-pre-checksum-migration-table
  (let [table   (:migration-table-name config)
        db      (:db config)
        columns #(db/column-names db table)]
    ;; the migration table as created by migratus 1.6.x, with one applied migration
    (jdbc/execute! db [(str "CREATE TABLE " table
                            " (id BIGINT UNIQUE NOT NULL, applied TIMESTAMP, description VARCHAR(1024))")])
    (sql/insert! db (keyword table) {:id          20111202110600
                                     :applied     (java.sql.Timestamp. (System/currentTimeMillis))
                                     :description "create-foo-table"})
    (jdbc/execute! db ["CREATE TABLE IF NOT EXISTS foo (id bigint)"])

    (testing "upgrading doesn't alter the table of a project without repeatable migrations"
      (core/migrate config)
      (is (= #{"id" "applied" "description"} (columns)))
      (is (= [20111202110600 20111202113000 20120827170200]
             (sort (map :id (verify-data config table))))))

    (testing "the checksum column is added the first time a repeatable migration runs"
      (let [sql        "-- :repeatable\nCREATE TABLE IF NOT EXISTS repeatable_target (id bigint);"
            repeatable (migratus.migration.sql/->RepeatableSqlMigration
                         20200101000000 "repeatable-target" sql (utils/crc32 sql))
            list-migrations migratus.migrations/list-migrations]
        (with-redefs [migratus.migrations/list-migrations #(conj (vec (list-migrations %)) repeatable)]
          (is (= ["repeatable-target"] (core/pending-list config)))
          (core/migrate config)
          (is (contains? (columns) "checksum"))
          (is (test-sql/verify-table-exists? config "repeatable_target"))
          (is (empty? (core/pending-list config)))
          (testing "and regular migration bookkeeping is unaffected"
            (is (= 3 (count (core/completed-list config))))
            (core/rollback config)
            (is (= 2 (count (core/completed-list config))))))))))

(deftest test-reset-reapplies-repeatable-migrations
  (let [sql        "-- :repeatable\nCREATE TABLE IF NOT EXISTS repeatable_target (id bigint);"
        repeatable (migratus.migration.sql/->RepeatableSqlMigration
                     20200101000000 "repeatable-target" sql (utils/crc32 sql))
        list-migrations migratus.migrations/list-migrations]
    (with-redefs [migratus.migrations/list-migrations #(conj (vec (list-migrations %)) repeatable)]
      (core/migrate config)
      (jdbc/execute! (:db config) ["DROP TABLE repeatable_target"])
      (core/reset config)
      (is (test-sql/verify-table-exists? config "repeatable_target")))))

;; Helpers for isolated H2 databases used by regression tests for #248 and #35.

(defn- delete-tree! [^File f]
  (when (.exists f)
    (doseq [^File child (reverse (file-seq f))]
      (.delete child))))

(defn- with-temp-root [prefix f]
  (let [root (io/file "target" (str prefix "-" (System/nanoTime)))]
    (.mkdirs root)
    (try
      (f root)
      (finally
        (delete-tree! root)))))

(defn- write-file! [path content]
  (let [^File f (io/file path)]
    (when-let [^File parent (.getParentFile f)]
      (.mkdirs parent))
    (spit f content)
    f))

(defn- write-migration! [mig-dir id name up down]
  (write-file! (io/file mig-dir (str id "-" name ".up.sql")) up)
  (write-file! (io/file mig-dir (str id "-" name ".down.sql")) down))

(defn- make-issue-config [root mig-name & [extra]]
  (let [parent  (io/file root "parent")
        mig-dir (io/file parent mig-name)
        db-file (io/file root "db")]
    {:config  (merge {:store                :database
                      :parent-migration-dir (str (.getAbsolutePath parent) File/separator)
                      :migration-dir        mig-name
                      :db                   {:dbtype "h2"
                                             :dbname (str (.getAbsolutePath db-file))}}
                     extra)
     :mig-dir mig-dir}))

(defn- local-table-exists? [config table]
  (try
    (with-open [conn (jdbc/get-connection (:db config))]
      (jdbc/execute! conn [(str "SELECT 1 FROM " table)]))
    true
    (catch Throwable _
      false)))

(defn- completed-ids-in-db
  ([config] (completed-ids-in-db config "schema_migrations"))
  ([config table]
   (with-open [conn (jdbc/get-connection (:db config))]
     (->> (jdbc/execute! conn [(str "SELECT id FROM " table " WHERE id != -1")]
                         {:builder-fn rs/as-unqualified-lower-maps})
          (map :id)
          (map #(long %))
          set))))

(defn- down-log [config]
  (with-open [conn (jdbc/get-connection (:db config))]
    (->> (jdbc/execute! conn ["SELECT id FROM down_log ORDER BY seq"]
                        {:builder-fn rs/as-unqualified-lower-maps})
         (map :id)
         (mapv #(long %)))))

;; #248 ----------------------------------------------------------------------

(deftest issue-248-tied-applied-timestamps
  (with-temp-root "issue248"
    (fn [root]
      (let [{:keys [config mig-dir]} (make-issue-config root "migs")]
        (write-migration! mig-dir 1 "create-foo"
                          "CREATE TABLE foo(id BIGINT);"
                          "DROP TABLE IF EXISTS foo;")
        (write-migration! mig-dir 2 "create-bar"
                          "CREATE TABLE bar(id BIGINT);"
                          "DROP TABLE IF EXISTS bar;")
        (core/migrate config)
        (with-open [conn (jdbc/get-connection (:db config))]
          (jdbc/execute! conn ["UPDATE schema_migrations SET applied = TIMESTAMP '2020-01-01 00:00:00'"]))
        (let [store (proto/make-store config)]
          (try
            (proto/connect store)
            (is (= [2 1] (vec (proto/completed-ids store)))
                "tied applied timestamps are ordered by descending id")
            (finally
              (proto/disconnect store))))
        (core/rollback config)
        (is (= #{1} (completed-ids-in-db config)))
        (is (local-table-exists? config "foo"))
        (is (not (local-table-exists? config "bar"))
            "rollback brings down the higher id migration when timestamps tie")
        (core/rollback config)
        (is (empty? (completed-ids-in-db config)))
        (is (not (local-table-exists? config "foo")))))))

;; #268 init regression --------------------------------------------------------

(deftest init-with-missing-migration-directory-logs-and-does-not-throw
  (with-temp-root "init-missing-dir"
    (fn [root]
      (let [{:keys [config]} (make-issue-config root "no-such-migrations")
            config (assoc config :init-script "init.sql")]
        (is (nil? (db/find-init-script-in nil "no-such-migrations/" "init.sql")))
        (is (= :failure (core/init config)))))))

(deftest init-result
  (with-temp-root "init-result"
    (fn [root]
      (let [{:keys [config mig-dir]} (make-issue-config root "migs")]
        (write-migration! mig-dir 1 "m1" "CREATE TABLE m1(id BIGINT);" "DROP TABLE m1;")
        (doseq [in-transaction? [true false]
                :let [config (assoc config :init-in-transaction? in-transaction?)]]
          (is (= :failure (core/init (assoc config :init-script "no-such-script.sql"))))
          (write-file! (io/file mig-dir "init.sql") "CREATE TABLE IF NOT EXISTS from_init(id BIGINT);")
          (is (nil? (core/init config)))
          (is (local-table-exists? config "from_init")))))))

(deftest missing-migration-directory-is-logged
  (with-temp-root "missing-dir"
    (fn [root]
      (let [{:keys [config]} (make-issue-config root "no-such-migrations")]
        (log-test/with-log
          (is (nil? (core/migrate config)))
          (is (log-test/logged? 'migratus.migrations :warn #"no-such-migrations")))))))

;; other instances -------------------------------------------------------------

(defn- with-table-migrations
  "Calls f with the configuration of a new project that has migrations for the
   tables m1, m2, etc."
  [prefix ids f]
  (with-temp-root prefix
    (fn [root]
      (let [{:keys [config mig-dir]} (make-issue-config root "migs")]
        (doseq [id ids]
          (write-migration! mig-dir id (str "m" id)
                            (str "CREATE TABLE m" id "(id BIGINT);") (str "DROP TABLE m" id ";")))
        (f config)))))

(defn- in-another-instance
  "Calls f in a thread that doesn't have the bindings of this one, among them
   the transaction it's in."
  [f]
  (doto (Thread. ^Runnable f) .start .join))

(deftest migration-applied-by-another-instance
  (testing "between finding out what to apply and applying it"
    (doseq [migrate [core/migrate
                     #(core/migrate-until-just-before % 4)
                     #(core/up % 1 2 3)]]
      (with-table-migrations "applied-by-another" [1 2 3]
        (fn [config]
          (let [mark-reserved  db/mark-reserved
                other-instance (atom #(core/up config 1 2))]
            (with-redefs [db/mark-reserved (fn [db table-name]
                                             (when-let [f @other-instance]
                                               (reset! other-instance nil)
                                               (in-another-instance f))
                                             (mark-reserved db table-name))]
              (is (nil? (migrate config))))
            (is (= #{1 2 3} (completed-ids-in-db config)))
            (is (local-table-exists? config "m3"))))))))

(defn- just-before
  "A :modify-sql-fn that has another instance migrate, using config, right before
   this one executes the SQL that re matches."
  [re config]
  (let [migrated? (atom false)]
    (fn [sql]
      (when (and (re-find re sql) (compare-and-set! migrated? false true))
        (in-another-instance #(core/migrate config)))
      sql)))

(deftest migration-table-changed-by-another-instance
  (testing "created, after this one found it to be missing"
    (with-table-migrations "created-by-another" [1]
      (fn [config]
        (is (nil? (core/migrate (assoc config :modify-sql-fn
                                       (just-before #"CREATE TABLE schema_migrations " config)))))
        (is (= #{1} (completed-ids-in-db config))))))
  (doseq [[columns re] {"id BIGINT UNIQUE NOT NULL" #"ADD description"
                        "id BIGINT UNIQUE NOT NULL, applied TIMESTAMP, description VARCHAR(1024)" #"ADD checksum"}]
    (testing (str "altered, from just " columns)
      (with-temp-root "altered-by-another"
        (fn [root]
          (let [{:keys [config mig-dir]} (make-issue-config root "migs")]
            (write-file! (io/file mig-dir "1-m1.up.sql") "-- :repeatable\nCREATE TABLE IF NOT EXISTS m1(id BIGINT);")
            (with-open [conn (jdbc/get-connection (:db config))]
              (jdbc/execute! conn [(str "CREATE TABLE schema_migrations (" columns ")")]))
            (is (nil? (core/migrate (assoc config :modify-sql-fn (just-before re config)))))
            (is (= [] (core/pending-list config))))))))
  (testing "any other failure is thrown"
    (with-table-migrations "not-created" [1]
      (fn [config]
        (is (thrown? SQLException
                     (core/migrate (assoc config :modify-sql-fn
                                          #(str/replace % "CREATE TABLE schema_migrations" "CREATE TABLE")))))))))

(deftest rollback-stops-when-reserved
  (doseq [rollback [#(core/rollback-steps % 2)
                    core/rollback-last-run
                    #(core/rollback-until-just-after % 1)
                    #(core/down % 2 3)]]
    (with-table-migrations "rollback-reserved" [1 2 3]
      (fn [config]
        (core/migrate config)
        (let [mark-reserved mark-reserved
              attempts      (atom 0)]
          (testing "rather than carry on with an earlier migration"
            ;; reserved by another instance the first time only
            (with-redefs [db/mark-reserved (fn [db table-name]
                                             (and (< 1 (swap! attempts inc))
                                                  (mark-reserved db table-name)))]
              (is (= :ignore (rollback config))))
            (is (= 1 @attempts))
            (is (= #{1 2 3} (completed-ids-in-db config)))))))))

(deftest missing-migrations-are-not-rolled-back-silently
  (doseq [rollback [core/rollback
                    #(core/rollback-steps % 1)
                    #(core/down % 2)]]
    (with-table-migrations "rollback-missing" [1 2]
      (fn [config]
        (core/migrate config)
        (core/destroy config "m2")
        (log-test/with-log
          (is (nil? (rollback config)))
          (is (log-test/logged? 'migratus.core :warn #"Not running down for \[2\]")))
        (is (= #{1 2} (completed-ids-in-db config)))))))

(deftest reset-stops-when-reserved
  (with-table-migrations "reset-reserved" [1 2]
    (fn [config]
      (core/migrate-until-just-before config 2)
      (let [mark-reserved mark-reserved
            attempts      (atom 0)]
        (with-redefs [db/mark-reserved (fn [db table-name]
                                         (and (< 1 (swap! attempts inc))
                                              (mark-reserved db table-name)))]
          (is (= :ignore (core/reset config))))
        (is (= #{1} (completed-ids-in-db config)) "nothing is migrated either"))
      (is (nil? (core/reset config)))
      (is (= #{1 2} (completed-ids-in-db config))))))

;; #35 run tracking -----------------------------------------------------------

(deftest run-table-creation-is-hooked
  (with-temp-root "run-table-hook"
    (fn [root]
      (let [{:keys [config mig-dir]} (make-issue-config root "migs")
            seen (atom [])
            run-table (db/run-table-name "schema_migrations")
            hooked-config (assoc config
                                 :modify-sql-fn (fn [sql]
                                                  (swap! seen conj sql)
                                                  sql))]
        (write-migration! mig-dir 1 "a" "CREATE TABLE a(id BIGINT);" "DROP TABLE a;")
        (core/migrate hooked-config)
        (is (some #(re-find (re-pattern (str "CREATE TABLE " run-table)) %)
                  @seen)
            "the run table DDL goes through :modify-sql-fn")))))

(deftest run-table-name-keeps-migration-table-schema
  (let [run (db/run-table-name "app_schema.schema_migrations")]
    (is (str/starts-with? run "app_schema."))
    (is (not (str/starts-with? run "app_schema.app_schema."))))
  (let [run (db/run-table-name "\"Mixed.Schema\".\"schema_migrations\"")]
    (is (str/starts-with? run "\"Mixed.Schema\"."))
    (is (not (str/includes? run "schema_migrations"))))
  (let [run (db/run-table-name "\"a/b\"")]
    (is (not (str/includes? run ".")))))

(deftest run-tracking-is-created-by-the-first-applied-migration
  (with-temp-root "run-lazy"
    (fn [root]
      (let [{:keys [config mig-dir]} (make-issue-config root "migs")
            run-table (db/run-table-name "schema_migrations")
            seen (atom [])
            hooked-config (assoc config :modify-sql-fn (fn [sql] (swap! seen conj sql) sql))]
        (core/migrate config)
        (is (local-table-exists? config "schema_migrations"))
        (is (not (local-table-exists? config run-table))
            "a migrate with nothing to apply doesn't add any tables")
        (write-migration! mig-dir 1 "a" "CREATE TABLE a(id BIGINT);" "DROP TABLE a;")
        (core/migrate hooked-config)
        (is (local-table-exists? config run-table))
        (is (not-any? #(re-find #"(?i)identity|auto_?increment" %) @seen)
            "the tables only use the column types that the migration table does")))))

(deftest run-ids-increase
  (with-temp-root "run-ids"
    (fn [root]
      (let [{:keys [config mig-dir]} (make-issue-config root "migs")
            store   (proto/make-store config)
            migrate (fn [id]
                      (let [run-id (proto/start-run store)]
                        (proto/migrate-up-in-run
                          store (first (filter #(= id (proto/id %)) (mig/list-migrations config))) run-id)
                        run-id))]
        (doseq [id [1 2]]
          (write-migration! mig-dir id (str "m" id)
                            (str "CREATE TABLE m" id "(id BIGINT);") (str "DROP TABLE m" id ";")))
        (try
          (proto/connect store)
          (proto/ensure-run-tracking store)
          (is (< (migrate 1) (migrate 2)))
          (finally
            (proto/disconnect store)))))))

(deftest migration-is-not-complete-if-its-run-cannot-be-recorded
  (with-temp-root "run-record-failure"
    (fn [root]
      (let [{:keys [config mig-dir]} (make-issue-config root "migs")]
        (write-migration! mig-dir 1 "a"
                          "-- :disable-transaction\nCREATE TABLE a(id BIGINT);"
                          "-- :disable-transaction\nDROP TABLE a;")
        (with-open [conn (jdbc/get-connection (:db config))]
          (jdbc/execute! conn [(str "CREATE TABLE " (db/run-table-name "schema_migrations") "(run_id BIGINT)")])
          (jdbc/execute! conn [(str "CREATE TABLE " (db/run-members-table-name "schema_migrations") "(other BIGINT)")]))
        (is (thrown? SQLException (core/migrate config)))
        (is (not (local-table-exists? config "a")) "the migration was backed out")
        (is (empty? (completed-ids-in-db config)))))))

(deftest run-table-in-migration-table-schema
  (with-temp-root "run-schema"
    (fn [root]
      (let [{:keys [config mig-dir]} (make-issue-config root "migs")
            config (assoc config :migration-table-name "run_schema.schema_migrations")
            table "run_schema.schema_migrations"
            run-table (db/run-table-name table)
            unqualified-run (subs run-table (inc (str/last-index-of run-table ".")))]
        (with-open [conn (jdbc/get-connection (:db config))]
          (jdbc/execute! conn ["CREATE SCHEMA run_schema"]))
        (write-migration! mig-dir 20200101000001 "m1"
                          "CREATE TABLE m1_tbl(id BIGINT);"
                          "DROP TABLE IF EXISTS m1_tbl;")
        (core/migrate config)
        (is (local-table-exists? config table))
        (is (local-table-exists? config run-table))
        (is (not (local-table-exists? config unqualified-run))
            "the run table is created in the migration table's schema, not the search path")
        (core/rollback-last-run config)
        (is (empty? (completed-ids-in-db config table)))
        (is (not (local-table-exists? config "m1_tbl")))))))

(deftest issue-243-database-skips-future-migration
  (with-temp-root "issue243-db"
    (fn [root]
      (let [{:keys [config mig-dir]} (make-issue-config root "migs")]
        (write-migration! mig-dir 20200101000000 "past"
                          "CREATE TABLE past_tbl(id BIGINT);"
                          "DROP TABLE IF EXISTS past_tbl;")
        (write-migration! mig-dir 20990101000000 "future"
                          "CREATE TABLE future_tbl(id BIGINT);"
                          "DROP TABLE IF EXISTS future_tbl;")
        (core/migrate config)
        (is (= #{20200101000000} (completed-ids-in-db config)))
        (is (local-table-exists? config "past_tbl"))
        (is (not (local-table-exists? config "future_tbl")))
        (with-redefs [utils/now (constantly (Instant/parse "2099-02-01T00:00:00Z"))]
          (core/migrate config))
        (is (= #{20200101000000 20990101000000} (completed-ids-in-db config)))
        (is (local-table-exists? config "future_tbl"))))))

(deftest issue-35-rollback-last-run-database
  (testing "rolls back only the migrations applied by the last migrate run"
    (with-temp-root "issue35-last-run"
      (fn [root]
        (let [{:keys [config mig-dir]} (make-issue-config root "migs")]
          (with-open [conn (jdbc/get-connection (:db config))]
            (jdbc/execute! conn ["CREATE TABLE down_log(seq BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, id BIGINT)"]))
          (doseq [id [20200101000001 20200101000002]]
            (write-migration! mig-dir id (str "m" id)
                              (str "CREATE TABLE t" id "(id BIGINT);")
                              (str "INSERT INTO down_log(id) VALUES (" id ");\n--;;\nDROP TABLE IF EXISTS t" id ";")))
          (core/migrate config)
          (write-migration! mig-dir 20200101000003 "m3"
                            "CREATE TABLE t20200101000003(id BIGINT);"
                            "INSERT INTO down_log(id) VALUES (20200101000003);\n--;;\nDROP TABLE IF EXISTS t20200101000003;")
          (core/migrate config)
          (is (= #{20200101000001 20200101000002 20200101000003}
                 (completed-ids-in-db config)))
          (core/rollback-last-run config)
          (is (= #{20200101000001 20200101000002} (completed-ids-in-db config)))
          (is (= [20200101000003] (down-log config)))
          (testing "repeating last-run is a no-op rather than targeting an older run"
            (core/rollback-last-run config)
            (is (= [20200101000003] (down-log config)))
            (is (= #{20200101000001 20200101000002} (completed-ids-in-db config))))
          (testing "an explicit up is not retroactively part of the last run"
            (core/up config 20200101000003)
            (core/rollback-last-run config)
            (is (local-table-exists? config "t20200101000003"))
            (is (= [20200101000003] (down-log config))))
          (testing "nor does it become part of it by a migrate that has nothing to apply"
            (core/migrate config)
            (core/rollback-last-run config)
            (is (local-table-exists? config "t20200101000003"))
            (is (= #{20200101000001 20200101000002 20200101000003}
                   (completed-ids-in-db config))))))))
  (testing "a migrate that applies nothing doesn't replace the last run"
    (with-temp-root "issue35-empty-run"
      (fn [root]
        (let [{:keys [config mig-dir]} (make-issue-config root "migs")]
          (doseq [id [1 2]]
            (write-migration! mig-dir id (str "m" id)
                              (str "CREATE TABLE m" id "(id BIGINT);") (str "DROP TABLE m" id ";")))
          (core/migrate config)
          (testing "since there's nothing pending"
            (core/migrate config))
          (testing "since another instance has the table reserved"
            (write-migration! mig-dir 3 "m3" "CREATE TABLE m3(id BIGINT);" "DROP TABLE m3;")
            (with-open [conn (jdbc/get-connection (:db config))]
              (db/mark-reserved conn "schema_migrations"))
            (is (= :ignore (core/migrate config)))
            (with-open [conn (jdbc/get-connection (:db config))]
              (db/mark-unreserved conn "schema_migrations")))
          (core/rollback-last-run config)
          (is (empty? (completed-ids-in-db config)))))))
  (testing "rolls back all migrations of the last batch in reverse order"
    (with-temp-root "issue35-full-batch"
      (fn [root]
        (let [{:keys [config mig-dir]} (make-issue-config root "migs")]
          (with-open [conn (jdbc/get-connection (:db config))]
            (jdbc/execute! conn ["CREATE TABLE down_log(seq BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, id BIGINT)"]))
          (doseq [id [20200101000001 20200101000002 20200101000003]]
            (write-migration! mig-dir id (str "m" id)
                              (str "CREATE TABLE t" id "(id BIGINT);")
                              (str "INSERT INTO down_log(id) VALUES (" id ");\n--;;\nDROP TABLE IF EXISTS t" id ";")))
          (core/migrate config)
          (core/rollback-last-run config)
          (is (= [20200101000003 20200101000002 20200101000001] (down-log config)))
          (is (empty? (completed-ids-in-db config)))
          (doseq [id [20200101000001 20200101000002 20200101000003]]
            (is (not (local-table-exists? config (str "t" id))))))))))

(deftest down-and-rollback-work-without-run-tables
  (with-temp-root "no-run-tables"
    (fn [root]
      (let [{:keys [config mig-dir]} (make-issue-config root "migs")
            run-table     (db/run-table-name "schema_migrations")
            members-table (db/run-members-table-name "schema_migrations")]
        (write-migration! mig-dir 20200101000001 "m1"
                          "CREATE TABLE t1(id BIGINT);"
                          "DROP TABLE IF EXISTS t1;")
        (write-migration! mig-dir 20200101000002 "m2"
                          "CREATE TABLE t2(id BIGINT);"
                          "DROP TABLE IF EXISTS t2;")
        (with-open [conn (jdbc/get-connection (:db config))]
          (jdbc/execute! conn ["CREATE TABLE schema_migrations (id BIGINT UNIQUE NOT NULL, applied TIMESTAMP, description VARCHAR(1024))"])
          (jdbc/execute! conn ["INSERT INTO schema_migrations (id, applied, description) VALUES (20200101000001, TIMESTAMP '2020-01-01 00:00:00', 'm1')"])
          (jdbc/execute! conn ["INSERT INTO schema_migrations (id, applied, description) VALUES (20200101000002, TIMESTAMP '2020-01-01 00:00:01', 'm2')"])
          (jdbc/execute! conn ["CREATE TABLE t1(id BIGINT)"])
          (jdbc/execute! conn ["CREATE TABLE t2(id BIGINT)"]))
        (is (not (db/table-exists? (:db config) run-table)))
        (is (not (db/table-exists? (:db config) members-table)))
        (core/rollback config)
        (is (= #{20200101000001} (completed-ids-in-db config)))
        (is (not (local-table-exists? config "t2")))
        (is (not (db/table-exists? (:db config) run-table))
            "rollback does not create run tables when they are absent")
        (core/down config 20200101000001)
        (is (empty? (completed-ids-in-db config)))
        (is (not (local-table-exists? config "t1")))))))

(deftest migrate-until-just-before-is-recorded-as-a-run
  (with-temp-root "until-before-run"
    (fn [root]
      (let [{:keys [config mig-dir]} (make-issue-config root "migs")]
        (doseq [id [20200101000001 20200101000002 20200101000003]]
          (write-migration! mig-dir id (str "m" id)
                            (str "CREATE TABLE t" id "(id BIGINT);")
                            (str "DROP TABLE IF EXISTS t" id ";")))
        (core/migrate-until-just-before config 20200101000003)
        (is (= #{20200101000001 20200101000002} (completed-ids-in-db config)))
        (core/rollback-last-run config)
        (is (empty? (completed-ids-in-db config)))
        (doseq [id [20200101000001 20200101000002]]
          (is (not (local-table-exists? config (str "t" id)))))))))

(deftest squash-range-with-a-repeatable-migration
  (with-temp-root "squash-repeatable"
    (fn [root]
      (let [{:keys [config mig-dir]} (make-issue-config root "migs")]
        (doseq [id [1 3]]
          (write-migration! mig-dir id (str "m" id)
                            (str "CREATE TABLE m" id "(id BIGINT);") (str "DROP TABLE m" id ";")))
        (write-file! (io/file mig-dir "2-r.up.sql") "-- :repeatable\nDELETE FROM m1;")
        (core/migrate config)
        (is (= ["m1" "m3"] (core/squashing-list config 1 3)))
        (core/create-squash config 1 3 "squashed")
        (core/squash-between config 1 3 "squashed")
        (is (= #{"r" "squashed"} (set (map proto/name (mig/list-migrations config)))))
        (is (= [] (core/pending-list config)))))))
