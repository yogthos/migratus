(ns migratus.test.migration.sql
  (:require [clojure.java.io :as io]
            [clojure.test :refer :all]
            [migratus.core :as core]
            [migratus.database :as db]
            [migratus.migration.sql :refer :all]
            migratus.mock
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]))

(def db-store (str (.getName (io/file ".")) "/site.db"))

(def db-spec {:dbtype "h2"
              :dbname  db-store})

(def test-config {:migration-dir "migrations/"
                  :db            db-spec})

(defn db-tables-and-views
  "Fetch tables and views (database metadata) from DB.
   Returns a collection of table metadata."
  [datasource]
  (with-open [con (jdbc/get-connection datasource)]
    (-> (.getMetaData con)
        (.getTables nil nil nil (into-array ["TABLE" "VIEW"]))
        (rs/datafiable-result-set datasource))))

(defn reset-db []
  (letfn [(delete [f]
            (when (.exists f)
              (.delete f)))]
    (delete (io/file "site.db.trace.db"))
    (delete (io/file "site.db.mv.db"))
    (delete (io/file "site.db"))))

(defn setup-test-db [f]
  (reset-db)
  (f))

(use-fixtures :each setup-test-db)

(defn verify-table-exists? [config table-name]
  (let [db (:db config)]
    (db/table-exists? db table-name)))

(deftest test-run-sql-migrations
  (let [config (merge test-config
                      {:store :mock
                       :completed-ids (atom #{})})]

    (is (not (verify-table-exists? config "foo")))
    (is (not (verify-table-exists? config "bar")))
    (is (not (verify-table-exists? config "quux")))
    (is (not (verify-table-exists? config "quux2")))

    (core/migrate config)

    (is (verify-table-exists? config "foo"))
    (is (verify-table-exists? config "bar"))
    (is (verify-table-exists? config "quux"))
    (is (verify-table-exists? config "quux2"))

    (core/rollback config)

    (is (verify-table-exists? config "foo"))
    (is (verify-table-exists? config "bar"))
    (is (not (verify-table-exists? config "quux")))
    (is (not (verify-table-exists? config "quux2")))))


(deftest test-use-tx-and-repeatable-markers
  (testing "each marker alone is recognized"
    (is (false? (use-tx? "-- :disable-transaction\nCREATE INDEX CONCURRENTLY ...;")))
    (is (true? (repeatable? "-- :repeatable\nCREATE OR REPLACE FUNCTION f() ...;"))))
  (testing "neither marker present"
    (is (true? (use-tx? "CREATE TABLE foo(id bigint);")))
    (is (false? (repeatable? "CREATE TABLE foo(id bigint);"))))
  (testing "both markers combine regardless of order -- neither one silently loses to the other"
    (is (false? (use-tx? "-- :repeatable\n-- :disable-transaction\nCREATE INDEX CONCURRENTLY ...;")))
    (is (true? (repeatable? "-- :repeatable\n-- :disable-transaction\nCREATE INDEX CONCURRENTLY ...;")))
    (is (false? (use-tx? "-- :disable-transaction\n-- :repeatable\nCREATE INDEX CONCURRENTLY ...;")))
    (is (true? (repeatable? "-- :disable-transaction\n-- :repeatable\nCREATE INDEX CONCURRENTLY ...;"))))
  (testing "a blank line between markers is tolerated"
    (is (false? (use-tx? "-- :repeatable\n\n-- :disable-transaction\nCREATE INDEX CONCURRENTLY ...;")))
    (is (true? (repeatable? "-- :repeatable\n\n-- :disable-transaction\nCREATE INDEX CONCURRENTLY ...;"))))
  (testing "a marker after the first substantive line doesn't count"
    (is (true? (use-tx? "CREATE TABLE foo(id bigint);\n-- :disable-transaction\n")))
    (is (false? (repeatable? "CREATE TABLE foo(id bigint);\n-- :repeatable\n")))))

(deftest test-split-init-commands
  (testing "splits multiple statements on --;;"
    (is (= ["CREATE TABLE a (id int);" "CREATE TABLE b (id int);"]
           (split-init-commands "CREATE TABLE a (id int);\n--;;\nCREATE TABLE b (id int);\n"))))
  (testing "preserves '--' inside a string literal instead of stripping it"
    (is (= ["INSERT INTO t VALUES ('5--10');"]
           (split-init-commands "INSERT INTO t VALUES ('5--10');"))))
  (testing "keeps a statement on the same line as the separator"
    (is (= ["CREATE TABLE a (id int);" "CREATE TABLE b (id int);"]
           (split-init-commands "CREATE TABLE a (id int); --;;\nCREATE TABLE b (id int);\n--;;"))))
  (testing "drops comment-only sections between separators"
    (is (= ["CREATE TABLE b (id int);"]
           (split-init-commands "-- header\n--;;\nCREATE TABLE b (id int);\n"))))
  (testing "returns nil when nothing executable remains"
    (is (nil? (split-init-commands "-- just a comment\n")))
    (is (nil? (split-init-commands "")))))

(deftest test-split-commands
  (testing "line comments are removed, wherever they are (#208)"
    (is (= ["select 2;"] (split-commands "select 2; -- Thing\n" false)))
    (is (= ["select 2;"] (split-commands "select 2; -- Thing; and another; thing" false)))
    (is (= ["select 1, \n2;"] (split-commands "select 1, -- Thing\n2;" false)))
    (is (= ["select 1, \r\n2;"] (split-commands "select 1, -- don't\r\n2; -- can't\r\n" false))))
  (testing "a block comment after the last semicolon is removed (#208)"
    (is (= ["select 2;"] (split-commands "select 2; /* Thing */\n" false)))
    (is (= ["select 2;"] (split-commands "select 2; /* a; */ -- b\n /* c\n * d */" false)))
    (is (= ["select 1; /* a */ select 2;"] (split-commands "select 1; /* a */ select 2; /* b */" false))))
  (testing "other block comments are left for the database to parse"
    (is (= ["/* a -- b */ select /*+ hint */ 2;"]
           (split-commands "/* a -- b */ select /*+ hint */ 2;" false)))
    (is (= ["select 2; /*!40101 SET NAMES utf8 */"]
           (split-commands "select 2; /*!40101 SET NAMES utf8 */" false))
        "MySQL runs the contents of these"))
  (testing "a semicolon inside a block comment isn't the last one"
    (is (= ["select 2 /* a; /* b */"] (split-commands "select 2 /* a; /* b */" false))))
  (testing "'--' that doesn't start a comment is preserved"
    (doseq [sql ["insert into t values ('5--10');"
                 "insert into t values ('it''s -- fine', '--');"
                 "insert into t values ('C:\\', '--');"
                 "insert into t values ('it\\'s -- fine');"
                 "insert into t values (E'\\' -- fine');"
                 "insert into t values (DATE'2020-01-01', '--\\', '--');"
                 "select a$b$c, '--', d$b$e from t;"
                 "select \"a--b\" from t;"
                 "select `a--b` from t;"
                 "do $$ begin -- note\n perform 'a--b'; end; $$;"
                 "do $f$ begin -- it's $$\n perform 1; end; $f$;"]]
      (is (= [sql] (split-commands sql false)))
      (is (= [sql] (split-commands (str sql " -- it's a comment\n") false)))))
  (testing "an unterminated quote doesn't hide the comments after it"
    (is (= ["select ' ;"] (split-commands "select ' ; -- Thing" false))))
  (testing "indentation inside a literal is preserved"
    (is (= ["insert into t values ('a\n   b');"]
           (split-commands "  insert into t values ('a\n   b');\n" false))))
  (testing "a statement on the same line as the separator is kept"
    (is (= ["select 1;" "select 2;"] (split-commands "select 1; --;;\nselect 2;" false)))
    (is (= ["select 1;" "select 2;"] (split-commands "select 1;\n -- next --;; \r\nselect 2;\n--;;" false)))
    (is (= ["select 1;" "select 2;"] (split-commands "select 1;\n-----;;\nselect 2;" false))))
  (testing "sections without any SQL are dropped"
    (is (= ["select 1;"] (split-commands "-- header\n--;;\n /* another */ \n--;;\nselect 1;" false)))
    (is (nil? (split-commands "-- just a comment\n" false))))
  (testing "a long literal doesn't overflow the stack"
    (let [sql (str "insert into t values ('" (apply str (repeat 200000 "a''b\\c\n")) "');")]
      (is (= [sql] (split-commands (str sql " -- Thing") false))))))

(deftest test-wrap-modify-sql-fn
  (is (= ["select 1;"] ((wrap-modify-sql-fn nil) "select 1;")))
  (is (= ["select 1;" "select 2;"] ((wrap-modify-sql-fn #(list % "select 2;")) "select 1;")))
  (testing "statements that end up without any SQL are dropped"
    (is (= [] ((wrap-modify-sql-fn #(str "-- " %)) "select 1;")))
    (is (= ["select 1;"] ((wrap-modify-sql-fn #(vector "" % "/* done */")) "select 1;")))))

(deftest test-expectations
  (testing "only expectations survive when :expect-results? is set"
    (is (= ["-- expect 1;;\nselect 1;"]
           (split-commands "-- header\n--;;\n-- expect 1;;\nselect 1; -- we expect one\n" true))))
  (letfn [(run [config sql]
            (let [executed (atom []), checked (atom [])]
              (with-redefs [do-commands        (fn [_ commands] (swap! executed conj commands) [1])
                            check-expectations (fn [result c] (swap! checked conj [result c]))]
                (execute-command config nil true sql))
              [@executed @checked]))]
    (testing "the expectation itself isn't sent to the database"
      (is (= [["\nselect 1;"] [[[1] "-- expect 1;;\nselect 1;"]]]
             (run {} "-- expect 1;;\nselect 1;")))
      (is (= [[["select 1"]] [[[1] "-- expect 1;;\nselect 1;"]]]
             (run {:command-separator ";"} "-- expect 1;;\nselect 1;")))))
  (testing "expectations can be checked with any line ending"
    (is (nil? (check-expectations [1] "-- expect 1;;\nselect 1;")))
    (is (nil? (check-expectations [1] "-- expect 1;;\r\nselect 1;\r\n"))))
  (testing "a missing expectation is an error"
    (is (thrown? AssertionError (check-expectations [1] "select 1;")))
    (is (thrown? AssertionError (check-expectations [1] "select '-- expect 1;;';")))))

(deftest test-multiple-statements-check
  (let [multiple? #'migratus.migration.sql/multiple-statements?]
    (is (multiple? "select 1; select 2;"))
    (is (multiple? "select 1;\nselect 2;"))
    (is (not (multiple? "select 1;")))
    (testing "semicolons that don't end a statement aren't counted"
      (is (not (multiple? "insert into t values (';', ';');")))
      (is (not (multiple? "do $$ begin perform 1; perform 2; end; $$;"))))))

(comment
  (use 'clojure.tools.trace)

  (trace-ns clojure.test)
  (trace-ns migratus.test.migration.sql)
  (trace-ns migratus.test.database)
  (trace-ns migratus.database)
  (trace-ns migratus.migration.sql)
  (trace-ns migratus.protocols)
  (trace-ns migratus.core)
  (trace-ns migratus.mock)
  (trace-ns next.jdbc)
  (trace-ns next.jdbc.sql)
  (trace-ns next.jdbc.protocols)


  (run-test test-run-sql-migrations)

  0
  )
