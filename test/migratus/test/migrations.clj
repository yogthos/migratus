(ns migratus.test.migrations
  (:require
    [clojure.java.io :as io]
    [clojure.test :refer [deftest is testing]]
    [migratus.core :as core]
    [migratus.migration.sql :as sql-mig]
    [migratus.migrations :as sut]
    [migratus.properties :as props]
    [migratus.protocols :as proto]
    [migratus.utils :as utils]
    [next.jdbc :as jdbc]
    [next.jdbc.result-set :as rs])
  (:import
    java.io.File
    java.time.Instant
    java.util.jar.JarFile
    [java.util.zip ZipEntry ZipOutputStream]))

(deftest test-parse-name
  (is (= ["20111202110600" "create-foo-table" ["up" "sql"]]
        (sut/parse-name "20111202110600-create-foo-table.up.sql")))
  (is (= ["20111202110600" "create-foo-table" ["down" "sql"]]
        (sut/parse-name "20111202110600-create-foo-table.down.sql"))))

(def multi-stmt-up
  (str "-- this is the first statement\n\n"
    "CREATE TABLE\nquux\n"
    "(id bigint,\n"
    " name varchar(255));\n\n"
    "--;;\n"
    "-- comment for the second statement\n\n"
    "CREATE TABLE quux2(id bigint, name varchar(255));\n"))

(def multi-stmt-down
  (str "DROP TABLE quux2;\n"
    "--;;\n"
    "DROP TABLE quux;\n"))

(deftest test-properties
  (is (nil? (props/load-properties {})))
  (is (number? (get (props/load-properties {:properties {}}) "${migratus.timestamp}")))
  (let [props (props/load-properties
                {:properties
                 {:env ["path"]
                  :map {:foo "bar"
                        :baz {:bar "foo"}}}})]
    (is (seq (get props "${path}")))
    (is (= "bar" (get props "${foo}")))
    (is (= "foo" (get props "${baz.bar}")))))

(deftest test-find-migrations
  (let [create-migrations {"20111202113000"
                           {"create-bar-table"
                            {:sql
                             {:up   "CREATE TABLE IF NOT EXISTS bar(id BIGINT);\n"
                              :down "DROP TABLE IF EXISTS bar;\n"}}}
                           "20111202110600"
                           {"create-foo-table"
                            {:sql
                             {:up   "CREATE TABLE IF NOT EXISTS foo(id bigint);\n"
                              :down "DROP TABLE IF EXISTS foo;\n"}}}}
        migrations (assoc create-migrations "20120827170200"
                                            {"multiple-statements"
                                             {:sql
                                              {:up   multi-stmt-up
                                               :down multi-stmt-down}}})]
    (is (= migrations (sut/find-migrations "migrations" ["init.sql"] nil))
        "single migrations dir")
    (is (= create-migrations (sut/find-migrations "migrations" ["init.sql" "*-multiple-*"] nil))
        "single migrations dir with glob exclusions"))
  (is (= {"20220604110500"
          {"create-foo1-table"
           {:sql
            {:down "DROP TABLE IF EXISTS foo1;"
             :up "CREATE TABLE IF NOT EXISTS foo1(id bigint);"}}}
          "20220604113000"
          {"create-bar1-table"
           {:sql
            {:down "DROP TABLE IF EXISTS bar1;"
             :up "CREATE TABLE IF NOT EXISTS bar1(id BIGINT);"}}}
          "20220604113500"
          {"create-bar2-table"
           {:sql
            {:up "CREATE TABLE IF NOT EXISTS bar2(id BIGINT);"
             :down "DROP TABLE IF EXISTS bar2;"}}}
          "20220604111500"
          {"create-foo2-table"
           {:sql
            {:down "DROP TABLE IF EXISTS foo2;",
             :up "CREATE TABLE IF NOT EXISTS foo2(id bigint);"}}}}
         (sut/find-migrations ["migrations1" "migrations2"] [] nil))
    "multiple migrations dirs")
  (is (= {"20111202110600" {"create-foo-table" {:sql {:up   "CREATE TABLE IF NOT EXISTS foo(id bigint);\n",
                                                      :down "DROP TABLE IF EXISTS TEST_SCHEMA.foo;\n"}},
                            "create-schema"    {:sql {:up "CREATE SCHEMA TEST_SCHEMA\n"}}}}
         (sut/find-migrations "migrations-with-props" [] {"${migratus.schema}" "TEST_SCHEMA"}))))

(deftest test-find-jar-migrations
  (let [dir "migrations-in-jar"
        url (java.net.URL. (str "jar:file:test/migrations-jar/migrations.jar!/" dir))]
    (is (not (nil? (utils/jar-file url))))))

(deftest test-list-migrations
  (is (= #{(sql-mig/->SqlMigration
             20111202113000
             "create-bar-table"
             "CREATE TABLE IF NOT EXISTS bar(id BIGINT);\n"
             "DROP TABLE IF EXISTS bar;\n")
           (sql-mig/->SqlMigration
             20111202110600
             "create-foo-table"
             "CREATE TABLE IF NOT EXISTS foo(id bigint);\n"
             "DROP TABLE IF EXISTS foo;\n")
           (sql-mig/->SqlMigration
             20120827170200
             "multiple-statements"
             multi-stmt-up
             multi-stmt-down)}
        (set (sut/list-migrations {:migration-dir "migrations"})))))

(deftest test-list-migrations-bad-type
  (is (empty?
        (sut/list-migrations {:migration-dir "migrations-bad-type"}))))

(deftest test-list-migrations-duplicate-type
  (is (thrown-with-msg?
        Exception
        #"Multiple migration types"
        (sut/list-migrations {:migration-dir "migrations-duplicate-type"}))))

(deftest test-list-migrations-duplicate-name
  (is (thrown-with-msg?
        Exception
        #"Multiple migrations with id"
        (sut/list-migrations {:migration-dir "migrations-duplicate-name"}))))

(deftest test-list-migrations-repeatable
  (let [migrations (sut/list-migrations {:migration-dir "migrations-repeatable"})
        by-name     (into {} (map (juxt proto/name identity)) migrations)
        table       (get by-name "create-table-quux")
        trigger     (get by-name "create-trigger-quux")]
    (is (= 2 (count migrations)))

    (is (= (sql-mig/->SqlMigration
             20220820030400
             "create-table-quux"
             "CREATE TABLE IF NOT EXISTS quux(id bigint, name varchar(255), updated_at timestamp);\n--;;\nCREATE INDEX quux_name on quux(name);\n"
             "DROP TABLE IF EXISTS quux;")
          table)
        "the regular migration parses as a plain SqlMigration")

    (is (instance? migratus.migration.sql.RepeatableSqlMigration trigger)
        "a migration whose up script starts with -- :repeatable parses as a RepeatableSqlMigration")
    (is (satisfies? proto/RepeatableMigration trigger))
    (is (= :sql (proto/migration-type trigger)))
    (is (= 20220820030300 (proto/id trigger)))
    (let [up-sql "-- :repeatable\nCREATE OR REPLACE FUNCTION quux_set_updated_at()\nRETURNS TRIGGER AS $$\nBEGIN\n  NEW.updated_at = now();\n  RETURN NEW;\nEND;\n$$ LANGUAGE plpgsql;\n--;;\nDROP TRIGGER IF EXISTS quux_set_updated_at ON quux;\n--;;\nCREATE TRIGGER quux_set_updated_at\nBEFORE UPDATE ON quux\nFOR EACH ROW\nEXECUTE PROCEDURE quux_set_updated_at();\n"]
      (is (= (utils/crc32 up-sql) (proto/checksum trigger))))))

(deftest test-list-migrations-repeatable-edn
  (let [migrations (sut/list-migrations {:migration-dir "migrations-repeatable-edn"})
        payload    "{:ns migratus.test.migration.edn.test-script\n :up-fn migrate-up\n :repeatable? true}\n"]
    (is (= 1 (count migrations)))
    (let [mig (first migrations)]
      (is (instance? migratus.migration.edn.RepeatableEdnMigration mig)
          "a payload with :repeatable? true parses as a RepeatableEdnMigration")
      (is (satisfies? proto/RepeatableMigration mig))
      (is (= :edn (proto/migration-type mig)))
      (is (= 20220820030300 (proto/id mig)))
      (is (= "say-hello" (proto/name mig)))
      (is (true? (proto/tx? mig :up))
          "defaults to running in a transaction, same as a regular EDN migration")
      (is (= :noop (proto/down mig {}))
          "repeatable migrations have no down")
      (is (= (utils/crc32 payload) (proto/checksum mig))
          "checksum is derived from the whole EDN payload, not just :up-fn"))))

(deftest test-destroy
  (let [dir     (io/file "test/migrations-destroy")
        destroy (fn [name files]
                  (.mkdirs dir)
                  (doseq [f files]
                    (spit (io/file dir f) ""))
                  (try
                    (sut/destroy {:migration-dir "migrations-destroy"} name)
                    (set (map #(.getName %) (.listFiles dir)))
                    (finally
                      (utils/recursive-delete dir)
                      (.delete dir))))]
    (testing "all the files of the migration are deleted"
      (is (= #{"2-bar.up.sql"}
             (destroy "foo" ["1-foo.up.sql" "1-foo.down.sql" "2-bar.up.sql"]))))
    (testing "a migration whose name merely ends with the given one is left alone"
      (is (= #{"2-create-foo.up.sql" "2-create-foo.down.sql"}
             (destroy "foo" ["1-foo.up.sql" "2-create-foo.up.sql" "2-create-foo.down.sql"]))))
    (testing "the name can be given as it is in the file or as it was passed to create"
      (is (= #{} (destroy "create_foo" ["1-create_foo.up.sql"])))
      (is (= #{} (destroy "createFoo" ["1-create-foo.up.sql"]))))))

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

(defn- write-jar! [^File jar-file entries]
  (with-open [zos (ZipOutputStream. (io/output-stream jar-file))]
    (doseq [[entry-name content] entries]
      (.putNextEntry zos (ZipEntry. entry-name))
      (.write zos (.getBytes ^String content "UTF-8"))
      (.closeEntry zos)))
  jar-file)

(defn- make-temp-config [root mig-name & [extra]]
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

(defn- table-exists? [config table]
  (try
    (with-open [conn (jdbc/get-connection (:db config))]
      (jdbc/execute! conn [(str "SELECT 1 FROM " table)]))
    true
    (catch Throwable _
      false)))

(defn- completed-ids-in-db [config]
  (with-open [conn (jdbc/get-connection (:db config))]
    (->> (jdbc/execute! conn ["SELECT id FROM schema_migrations WHERE id != -1"]
                        {:builder-fn rs/as-unqualified-lower-maps})
         (map :id)
         (map #(long %))
         set)))

;; #268 ----------------------------------------------------------------------

(deftest issue-268-parent-migration-dir
  (testing "custom parent outside the classpath is used by list, init, migrate and destroy"
    (with-temp-root "issue268"
      (fn [root]
        (let [{:keys [config mig-dir]} (make-temp-config root "custom-migrations")]
          (write-file! (io/file mig-dir "init.sql") "CREATE TABLE init_marker(id BIGINT);")
          (write-migration! mig-dir 20200101000000 "create-foo"
                            "CREATE TABLE foo(id BIGINT);"
                            "DROP TABLE IF EXISTS foo;")
          (is (= [20200101000000] (mapv proto/id (sut/list-migrations config))))
          (core/init config)
          (is (table-exists? config "init_marker"))
          (core/migrate config)
          (is (table-exists? config "foo"))
          (is (= #{20200101000000} (completed-ids-in-db config)))
          (sut/destroy config "create-foo")
          (is (= #{"init.sql"}
                 (set (map (fn [^File f] (.getName f))
                           (filter (fn [^File f] (.isFile f)) (file-seq mig-dir))))))))))
  (testing "an explicit parent takes precedence over a same-named classpath directory"
    (with-temp-root "issue268-precedence"
      (fn [root]
        (let [parent  (io/file root "parent")
              mig-dir (io/file parent "migrations")
              config  {:parent-migration-dir (str parent)
                       :migration-dir        "migrations"}]
          (write-migration! mig-dir 20200101000009 "custom-only"
                            "SELECT 1;" "SELECT 1;")
          (is (= [20200101000009] (mapv proto/id (sut/list-migrations config))))))))
  (testing "create adds the directory to an explicit parent rather than using a same-named one on the classpath"
    (with-temp-root "issue268-create"
      (fn [root]
        (let [created (core/create {:parent-migration-dir (str root)
                                    :migration-dir        "migrations-no-tx"}
                                   "new-file")
              on-classpath (map #(io/file "test/migrations-no-tx" %) created)]
          (is (every? #(.exists (io/file root "migrations-no-tx" %)) created))
          (is (not-any? #(.exists ^File %) on-classpath))
          (run! #(.delete ^File %) on-classpath))))))

;; #282 ----------------------------------------------------------------------

(deftest issue-282-exclude-scripts-relative-paths
  (testing "filesystem discovery matches paths relative to the migration directory and basenames"
    (with-temp-root "issue282"
      (fn [root]
        (let [{:keys [config mig-dir]}
              (make-temp-config root "migs"
                                {:exclude-scripts ["sub/20200101000000-ignored.*"
                                                   "20200101000002-ignored-by-name.*"
                                                   "ignored-dir/**"]})]
          (write-migration! (io/file mig-dir "sub") 20200101000000 "ignored"
                            "CREATE TABLE ignored_t(id BIGINT);" "DROP TABLE IF EXISTS ignored_t;")
          (write-migration! (io/file mig-dir "sub") 20200101000001 "kept"
                            "CREATE TABLE kept_t(id BIGINT);" "DROP TABLE IF EXISTS kept_t;")
          (write-migration! mig-dir 20200101000002 "ignored-by-name"
                            "CREATE TABLE ignored_name_t(id BIGINT);" "DROP TABLE IF EXISTS ignored_name_t;")
          (write-migration! (io/file mig-dir "ignored-dir" "deep") 20200101000004 "skipped"
                            "CREATE TABLE skipped_t(id BIGINT);" "DROP TABLE IF EXISTS skipped_t;")
          (write-migration! (io/file mig-dir "deep" "more") 20200101000003 "kept2"
                            "CREATE TABLE kept2_t(id BIGINT);" "DROP TABLE IF EXISTS kept2_t;")
          (is (= #{20200101000001 20200101000003}
                 (set (map proto/id (sut/list-migrations config)))))))))
  (testing "jar discovery matches relative entry paths"
    (with-temp-root "issue282-jar"
      (fn [root]
        (let [jar-file (write-jar! (io/file root "nested.jar")
                                   [["migrations/sub/20200101000000-ignored.up.sql" "SELECT 1;"]
                                    ["migrations/sub/20200101000001-kept.up.sql" "SELECT 1;"]
                                    ["migrations/20200101000002-ignored-by-name.up.sql" "SELECT 1;"]])]
          (with-open [jar (JarFile. jar-file)]
            (let [migs (sut/find-migration-resources
                         "migrations/" jar
                         #{"sub/20200101000000-ignored.*" "20200101000002-ignored-by-name.*"}
                         nil)]
              (is (= #{"20200101000001"} (set (map (comp first keys) migs))))))))))
  (testing "a jar entry's relative path keeps a directory named like the migration directory"
    (with-temp-root "issue282-jar-nested"
      (fn [root]
        (let [jar-file (write-jar! (io/file root "nested.jar")
                                   [["migrations/old/migrations/20200101000000-ignored.up.sql" "SELECT 1;"]])]
          (with-open [jar (JarFile. jar-file)]
            (is (empty? (sut/find-migration-resources
                          "migrations/" jar #{"old/migrations/*"} nil)))))))))

;; #243 creation --------------------------------------------------------------

(deftest issue-243-create-future-timestamp
  (with-temp-root "issue243-create"
    (fn [root]
      (let [parent (io/file root "parent")
            config {:parent-migration-dir (str parent)
                    :migration-dir        "future-create"}]
        (let [created (core/create config "future-thing" :sql {:timestamp "20990101000000"})]
          (is (= #{"20990101000000-future-thing.up.sql"
                   "20990101000000-future-thing.down.sql"}
                 (set created)))
          (doseq [f created]
            (is (.exists (io/file parent "future-create" f)))))
        (let [created (core/create config "instant-thing" :sql
                                   {:timestamp (Instant/parse "2099-02-01T00:00:00Z")})]
          (is (every? #(re-matches #"^20990201000000-.*" %) created)))
        (let [created (core/create config "days-thing" :sql {:future-days 30})]
          (is (every? #(re-matches #"^\d{14}-.*" %) created))
          (is (every? #(pos? (compare (str (first (re-matches #"^(\d{14})-.*" %))) (utils/timestamp)))
                      created)))
        (testing "invalid timestamps are rejected before creating files"
          (let [invalid-config (assoc config :migration-dir "invalid-create")]
            (is (thrown? IllegalArgumentException
                         (core/create invalid-config "bad" :sql {:timestamp "2099010100000"})))
            (is (not (.exists (io/file parent "invalid-create"))))))
        (testing "in a directory given by its absolute path, which is created"
          (doseq [parent-config [{} {:parent-migration-dir (str parent)}]]
            (let [dir     (.getAbsoluteFile (io/file root (str "absolute" (count parent-config))))
                  created (core/create (assoc parent-config :migration-dir (str dir)) "absolute")]
              (is (every? #(.exists (io/file dir %)) created)))))
        (testing "days that don't lead to a fourteen-digit timestamp are rejected"
          (let [invalid-config (assoc config :migration-dir "invalid-create-3")]
            (doseq [days [4000000 Long/MAX_VALUE -1 "1"]]
              (is (thrown? IllegalArgumentException
                           (core/create invalid-config "bad" :sql {:future-days days}))))
            (is (not (.exists (io/file parent "invalid-create-3"))))))
        (testing "positional timestamps and alias options are rejected before creating files"
          (let [invalid-config (assoc config :migration-dir "invalid-create-2")]
            (is (thrown? Exception
                         (core/create invalid-config "bad" :sql "20990101000000")))
            (is (thrown? IllegalArgumentException
                         (core/create invalid-config "bad" :sql {:id "20990101000000"})))
            (is (not (.exists (io/file parent "invalid-create-2"))))))))))
