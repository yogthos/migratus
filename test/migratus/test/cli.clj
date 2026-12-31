(ns migratus.test.cli
  (:require
    [clojure.data.json :as json]
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [migratus.cli :as cli]
    [migratus.core :as core]
    [migratus.database :as db]
    [migratus.migrations :as mig]
    [migratus.protocols :as proto])
  (:import
    java.io.StringWriter
    java.time.LocalDateTime
    [java.util Date HashMap]))

(deftest issue-35-cli-rollback-options
  (let [calls (atom [])]
    (with-redefs [core/rollback-steps    (fn [_ n] (swap! calls conj [:steps n]))
                  core/rollback-last-run (fn [_] (swap! calls conj [:last-run]))
                  core/rollback          (fn [_] (swap! calls conj [:one]))]
      (binding [*err* (StringWriter.)]
        (cli/run-rollback {} ["--steps" "2"])
        (cli/run-rollback {} ["--last-run"])
        (cli/run-rollback {} ["--steps" "2" "--last-run"])
        (cli/run-rollback {} ["--steps" "0"])
        (cli/run-rollback {} ["--steps" "2" "--until-just-after" "1"])
        (cli/run-rollback {} []))
      (is (= [[:steps 2] [:last-run] [:one]] @calls)))))

(deftest migration-id-options
  (let [calls (atom [])]
    (with-redefs [core/migrate-until-just-before (fn [_ id] (swap! calls conj [:before id]))
                  core/rollback-until-just-after (fn [_ id] (swap! calls conj [:after id]))]
      (binding [*err* (StringWriter.)]
        (cli/run-migrate {} ["--until-just-before" "20200101000000"])
        (cli/run-rollback {} ["--until-just-after" "3"])
        (cli/run-rollback {} ["--until-just-after" "three"])))
    (is (= [[:before 20200101000000] [:after 3]] @calls))))

(deftest load-env-config-test
  (testing "MIGRATUS_CONFIG is merged with the other variables"
    (let [env (doto (HashMap.)
                (.put "MIGRATUS_CONFIG" "{:store :database :migration-dir \"my-migrations\"}")
                (.put "MIGRATUS_DB_SPEC" "{:jdbcUrl \"config-could-be-ignored\"}"))]
      (is (= {:store         :database
              :migration-dir "my-migrations"
              :db            {:jdbcUrl "config-could-be-ignored"}}
             (cli/env->config! env)))))
  (testing "empty when no env vars present"
    (is (= {} (cli/env->config! (HashMap.)))))
  (testing "each of the variables"
    (let [env (doto (HashMap.)
                (.put "MIGRATUS_STORE" "database")
                (.put "MIGRATUS_MIGRATION_DIR" "resources/migrations")
                (.put "MIGRATUS_TABLE_NAME" "my_migrations")
                (.put "MIGRATUS_INIT_IN_TRANSACTION" "false")
                (.put "MIGRATUS_DB_SPEC" "{:jdbcUrl \"jdbc:h2:local-db\"}"))]
      (is (= {:store                :database
              :migration-dir        "resources/migrations"
              :migration-table-name "my_migrations"
              :init-in-transaction? false
              :db                   {:jdbcUrl "jdbc:h2:local-db"}}
             (cli/env->config! env))))))

(defn- with-project
  "Calls f with the root directory and the configuration of a new project."
  [f]
  (let [root (io/file "target" (str "cli-" (System/nanoTime)))]
    (.mkdirs (io/file root "migs"))
    (try
      (f root {:store                :database
               :parent-migration-dir (str root)
               :migration-dir        "migs"
               :db                   {:dbtype "h2" :dbname (.getAbsolutePath (io/file root "db"))}})
      (finally
        (run! io/delete-file (reverse (file-seq root)))))))

(defn- write-migration! [root id name up down]
  (spit (io/file root "migs" (str id "-" name ".up.sql")) up)
  (when down
    (spit (io/file root "migs" (str id "-" name ".down.sql")) down)))

(defn- write-table-migrations! [root ids]
  (doseq [id ids]
    (write-migration! root id (str "m" id)
                      (str "CREATE TABLE m" id "(id BIGINT);") (str "DROP TABLE m" id ";"))))

(defn- run-main*
  "What's printed to stdout and stderr by the CLI, and the code that it exits with."
  [cfg & args]
  (let [out  (StringWriter.)
        code (atom 0)]
    ;; the root logger's handlers aren't changed, for the sake of the tests that follow
    (with-redefs [cli/set-logger-format (constantly nil)
                  cli/exit              #(reset! code %)]
      (binding [*out* out *err* out]
        (apply cli/-main (if cfg (concat ["--config" (pr-str cfg)] args) args))))
    {:out (str out) :code @code}))

(defn- run-main [& args]
  (:out (apply run-main* args)))

(deftest load-config-test
  (with-project
    (fn [root _]
      (let [file (io/file root "my.edn")]
        (spit file (pr-str {:store :database :migration-dir "migs" :db {:dbtype "h2" :dbname "a"}}))
        (with-redefs [cli/env->config! (constantly {:migration-table-name "from_env" :db {:dbname "b"}})]
          (testing "later sources take precedence, and nested maps are merged"
            (is (= {:store                :database
                    :migration-dir        "other"
                    :migration-table-name "from_env"
                    :db                   {:dbtype "h2" :dbname "b"}}
                   (cli/load-config! (str file) "{:migration-dir \"other\"}"))))
          (testing "--config also takes the name of a file"
            (is (= "migs" (:migration-dir (cli/load-config! nil (str file)))))
            (is (= "migs" (:migration-dir (cli/load-config! (str file)))))))
        (testing "a file that was asked for has to exist"
          (is (thrown? java.io.FileNotFoundException (cli/load-config! "no-such-file.edn" nil))))))))

(deftest config-validation-test
  (is (= ["Missing :store option"] (cli/config-errors nil) (cli/config-errors {})))
  (is (= ["Value of :store should be a keyword"] (cli/config-errors {:store "database"})))
  (is (= ["Missing :db option for :database store"] (cli/config-errors {:store :database})))
  (is (= ["Value of :db should be a map"] (cli/config-errors {:store :database :db ""})))
  (is (nil? (cli/config-errors {:store :database :db {}})))
  (is (nil? (cli/config-errors {:store :custom})))
  (is (thrown-with-msg? Exception #"Missing :db option" (run-main {:store :database} "migrate"))))

(deftest main-test
  (with-project
    (fn [root cfg]
      (write-table-migrations! root [1 2 3])
      (testing "--help doesn't run the action"
        (with-redefs [core/reset (fn [_] (throw (Exception. "reset was run")))]
          (is (str/includes? (run-main cfg "reset" "--help") "Usage: migratus")))
        (is (str/includes? (run-main nil "rollback" "--help") "--last-run"))
        (is (str/includes? (run-main nil "--help") "--config-file")))
      (testing "mistakes are reported, and nothing is run"
        (let [ran (atom [])]
          (with-redefs [core/init    (fn [& _] (swap! ran conj :init))
                        core/reset   (fn [& _] (swap! ran conj :reset))
                        core/migrate (fn [& _] (swap! ran conj :migrate))
                        core/migrate-until-just-before (fn [& _] (swap! ran conj :migrate-until))
                        core/rollback       (fn [& _] (swap! ran conj :rollback))
                        core/rollback-steps (fn [& _] (swap! ran conj :rollback-steps))
                        core/rollback-last-run (fn [& _] (swap! ran conj :rollback-last-run))
                        core/create  (fn [& _] (swap! ran conj :create))
                        core/up      (fn [& _] (swap! ran conj :up))
                        core/down    (fn [& _] (swap! ran conj :down))]
            (doseq [[message & args] [["Unknown option" "--no-such-option" "migrate"]
                                      ["Unknown option" "migrate" "--no-such-option"]
                                      ["Unknown option" "rollback" "--no-such-option"]
                                      ["Unknown option" "status" "--no-such-option"]
                                      ["Unknown option" "list" "--no-such-option"]
                                      ["Unknown option" "init" "--no-such-option"]
                                      ["Unknown option" "reset" "--dry-run"]
                                      ["Unknown option" "create" "--no-such-option" "name"]
                                      ["Unknown option" "up" "--no-such-option" "1"]
                                      ["Unknown option" "down" "--no-such-option" "1"]
                                      ["mutually exclusive" "rollback" "--steps" "1" "--last-run"]
                                      ["positive integer" "rollback" "--steps" "0"]
                                      ["Unsupported format" "list" "--format" "xml"]
                                      ["No action supplied"]
                                      ["does not support this action" "migrat"]
                                      ["does not support this action" "migrate" "1"]
                                      ["does not support this action" "migrate" "--until-just-before" "1" "2"]
                                      ["does not support this action" "rollback" "1"]
                                      ["does not support this action" "rollback" "--steps" "1" "2"]
                                      ["does not support this action" "status" "1"]
                                      ["does not support this action" "list" "applied"]
                                      ["does not support this action" "init" "1"]
                                      ["does not support this action" "reset" "1"]
                                      ["you must provide its name" "create"]
                                      ["you must provide its name" "create" "two" "names"]
                                      ["you must provide a migration-id" "up"]
                                      ["you must provide a migration-id" "down"]
                                      ["Invalid migration-id: m1" "up" "1" "m1"]
                                      ["Invalid migration-id: m1" "down" "m1"]
                                      ["Invalid migration-id: 99999999999999999999" "up" "99999999999999999999"]
                                      ["No migration with id 7, 8 in" "up" "1" "7" "8"]
                                      ["No migration with id 7 in" "down" "7"]]]
              (testing (pr-str args)
                (let [{:keys [out code]} (apply run-main* cfg args)]
                  (is (str/includes? out message))
                  (is (= 1 code)))))
            (is (= [] @ran)))))
      (testing "a migration that failed without an exception"
        (with-redefs [core/migrate (constantly :failure)]
          (is (= 1 (:code (run-main* cfg "migrate"))))
          (is (= 1 (:code (run-main* cfg "reset"))))))
      (testing "init without a script"
        (is (= 1 (:code (run-main* cfg "init"))))
        (spit (io/file root "migs" "init.sql") "CREATE TABLE from_init(id BIGINT);")
        (is (= 0 (:code (run-main* cfg "init")))))
      (testing "migrations skipped as another instance has the table reserved"
        (with-redefs [db/mark-reserved (constantly false)]
          (doseq [args [["migrate"] ["up" "1"]]]
            (is (= 0 (:code (apply run-main* cfg args)))))
          (is (= [] (core/completed-list cfg)))))
      (testing "the exit code is 0 otherwise"
        (doseq [args [["--help"] ["migrate" "--help"] ["reset" "--help"] ["create" "--help"]
                      ["status"] ["list"] ["list" "--applied"] ["rollback"]]]
          (testing (pr-str args)
            (is (= 0 (:code (apply run-main* cfg args)))))))
      (testing "a failure is thrown, so that the process exits with an error"
        (write-migration! root 9 "bad" "CREATE TABLE;" "SELECT 1;")
        (is (thrown? Exception (run-main cfg "up" "9")))
        (core/destroy cfg "bad"))
      (testing "actions"
        (run-main cfg "migrate" "--until-just-before" "3")
        (is (= ["m1" "m2"] (sort (core/completed-list cfg))))
        (run-main cfg "MIGRATE")
        (is (= ["m1" "m2" "m3"] (sort (core/completed-list cfg))))
        (run-main cfg "rollback" "--steps" "2")
        (is (= ["m1"] (core/completed-list cfg)))
        (run-main cfg "up" "2" "3")
        (run-main cfg "rollback" "--until-just-after" "1")
        (is (= ["m1"] (core/completed-list cfg)))
        (run-main cfg "down" "1")
        (is (= [] (core/completed-list cfg)))
        (run-main cfg "reset")
        (is (= 3 (count (core/completed-list cfg)))))
      (testing "create"
        (let [[_ file] (re-find #"Created migration (\d{14}-new-one.up.sql)" (run-main cfg "create" "new one"))]
          (is (.exists (io/file root "migs" file))))))))

(deftest list-and-status-test
  (with-project
    (fn [root cfg]
      (write-table-migrations! root [1 2])
      (write-migration! root 3 "view" "-- :repeatable\nDELETE FROM m1;" nil)
      (run-main cfg "migrate")
      (write-table-migrations! root [4 20990101000000])
      (core/destroy cfg "m2")
      (let [listed (fn [& args]
                     (mapv #(get % "name")
                           (json/read-str (apply run-main cfg "list" "--format" "json" args))))
            status (fn []
                     (->> (str/split-lines (run-main cfg "status"))
                          rest
                          (map #(let [[id _ name status] (map str/trim (str/split % #"\|"))] [id name status]))))]
        (testing "a repeatable migration is only pending once it has changed"
          (is (= ["m4" "m20990101000000"] (listed "--pending")))
          (is (= [["1" "m1" "applied"]
                  ["2" "m2" "missing"]
                  ["3" "view" "applied"]
                  ["4" "m4" "pending"]
                  ["20990101000000" "m20990101000000" "future"]]
                 (status)))
          (write-migration! root 3 "view" "-- :repeatable\nDELETE FROM m1 WHERE id = 1;" nil)
          (is (= #{"view" "m4" "m20990101000000"} (set (listed "--pending"))))
          (is (= ["3" "view" "pending"] (nth (status) 2))))
        (testing "migrations are listed by id, whatever the order the files are found in"
          (let [list-migrations mig/list-migrations]
            (doseq [order [identity reverse]]
              (with-redefs [mig/list-migrations #(order (sort-by proto/id (list-migrations %)))]
                (is (= ["m1" "m2" "view" "m4" "m20990101000000"] (map second (status))))
                (is (= ["m4" "m20990101000000"] (remove #{"view"} (listed "--pending"))))
                (is (= ["m1" "m2" "view" "m4" "m20990101000000"] (listed "--available")))))))
        (testing "EDN output can be read"
          (is (= #{"view" "m4" "m20990101000000"}
                 (set (map :name (edn/read-string (run-main cfg "list" "--format" "edn")))))))
        (testing "the password isn't shown"
          (let [output (with-redefs [core/migration-status (constantly [])]
                         (run-main (assoc cfg :db {:jdbcUrl "jdbc:h2:db?password=secret" :password "secret"})
                                   "status" "--show-config"))]
            (is (str/includes? output "uri-censored"))
            (is (not (str/includes? output "secret")))))))))

(deftest applied-date-types
  (testing "drivers return different types for the time a migration was applied at"
    (let [date  (Date. 1767225600000)
          local (cli/util-date-to-local-datetime date)]
      (is (instance? LocalDateTime local))
      (is (= (:applied (cli/parse-migration-applied-date {:applied date}))
             (:applied (cli/parse-migration-applied-date {:applied (.getTime date)}))
             (:applied (cli/parse-migration-applied-date {:applied local}))))
      (is (= "2026-01-01 00:00:00"
             (:applied (cli/parse-migration-applied-date {:applied "2026-01-01 00:00:00"}))))
      (is (nil? (:applied (cli/parse-migration-applied-date {:applied nil})))))))
