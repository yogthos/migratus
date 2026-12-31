(ns migratus.migration.sql
  (:require [next.jdbc :as jdbc]
            [next.jdbc.prepare :as prepare]
            [clojure.string :as str]
            [clojure.tools.logging :as log]
            [migratus.protocols :as proto]
            [migratus.utils :as utils]
            [clojure.java.io :as io])
  (:import
    (java.sql Connection
              SQLException)
    java.util.regex.Pattern))

(def ^Pattern sep (Pattern/compile "--+;;.*(?:\r?\n|\\z)"))

(def ^:private block-comment
  ;; excludes /*! */ and /*+ */, which hold SQL that MySQL runs and optimizer hints
  "/\\*(?![!+])(?:[^*]|\\*(?!/))*+\\*/")

(def ^:private ^Pattern sql-token
  "The parts of a script in which `--`, `;` and quotes have no special meaning,
   along with the `--` comments themselves. Finding whole tokens is what tells
   a comment from the `--` in '5--10'. A quote or $tag$ that is never closed
   doesn't match, so it can't hide the comments that follow it."
  (Pattern/compile
    (str/join "|"
              ["[eE]'(?:[^'\\\\]|\\\\.|'')*+'" ; Postgres E'it\'s'
               ;; Words are tokens so that the E' in SOME'..' or the $b$ in a$b$c
               ;; isn't found. A lookbehind would do, but is very slow on Jolt.
               "\\w[\\w$]*+"
               ;; A backslash is an ordinary character in standard SQL, 'C:\',
               ;; and an escape in MySQL, 'it\'s'. A literal can't be directly
               ;; followed by a word, so there the quote has to be an escaped one.
               "'(?:[^'\\\\]|''|\\\\'(?=\\w)|\\\\)*+'"
               "\"[^\"]*+\""
               "`[^`]*+`"
               "\\$((?:[a-zA-Z_]\\w*)?)\\$.*?\\$\\1\\$" ; Postgres $tag$ body $tag$
               "/\\*.*?\\*/"
               "--[^\r\n]*"])
    Pattern/DOTALL))

(def ^:private ^Pattern trailing-block-comments
  "Also matches any other token, so that a semicolon inside one isn't found."
  (Pattern/compile (str sql-token "|;\\s*(?:" block-comment "\\s*)++\\z") Pattern/DOTALL))

(def ^:private ^Pattern no-sql
  (Pattern/compile (str "(?:\\s|" block-comment ")*+")))

(defn- leading-comment-lines
  "The leading `--`-comment (and blank) lines at the top of a script, up to
   the first substantive line. Markers like `-- :disable-transaction` and
   `-- :repeatable` are looked for among these, one per line, so they can be
   combined in either order instead of only the first one in the file
   'winning' and the rest being silently ignored."
  [sql]
  (->> (str/split-lines sql)
       (take-while #(let [line (str/trim %)]
                      (or (str/blank? line) (str/starts-with? line "--"))))))

(defn- has-marker? [sql marker]
  (boolean (and sql
               (some #(str/starts-with? (str/trim %) marker)
                     (leading-comment-lines sql)))))

(defn use-tx? [sql]
  (not (has-marker? sql "-- :disable-transaction")))

(defn repeatable? [sql]
  (has-marker? sql "-- :repeatable"))

(defn- expectation
  "The number of rows in an `-- expect n;;` comment, nil for any other token."
  [token]
  (some->> token (re-matches #"-- expect (-?\d+)\s*;;\s*") second Long/parseLong))

(defn- remove-line-comments
  "Removes the `--` comments for which remove? returns true."
  [sql remove?]
  (str/replace sql sql-token
               (fn [[token]]
                 (if (and (str/starts-with? token "--") (remove? token))
                   ""
                   token))))

(defn sanitize
  "Removes `--` comments, except for the `-- expect n;;` ones when
   expect-results? is set, and any comments after the last semicolon. JDBC
   drivers can take what follows a semicolon for another statement (see #208)."
  [command expect-results?]
  (-> command
      (remove-line-comments (if expect-results? (complement expectation) (constantly true)))
      (str/replace trailing-block-comments
                   (fn [[token]] (if (str/starts-with? token ";") ";" token)))
      (str/trim)))

(defn- no-sql?
  "True for a script that has only comments and whitespace in it."
  [sql]
  (boolean (re-matches no-sql (sanitize sql false))))

(defn split-commands [commands expect-results?]
  (->> (.split sep commands)
       (remove no-sql?)
       (map #(sanitize % expect-results?))
       (not-empty)))

(defn split-init-commands
  "Split an init script into statements on '--;;' separators. Unlike
   split-commands, each statement's original text is preserved (comments are
   NOT stripped), and the JDBC driver parses any comments itself. Sections that
   contain only comments or whitespace are dropped rather than executed as
   empty statements."
  [commands]
  (->> (.split sep commands)
       (remove no-sql?)
       (map str/trim)
       (not-empty)))

(defn check-expectations [result c]
  (let [expected (last (keep (comp expectation first) (re-seq sql-token c)))]
    (assert expected (str "No expectation on command: " c))
    (let [actual  (first result)
          command (str/trim (remove-line-comments c expectation))
          message (format "%s %d"
                          (str/upper-case (first (str/split command #"\s+" 2)))
                          actual)]
      (if (= actual expected)
        (log/info message)
        (log/error message "Expected" expected)))))

(defn wrap-modify-sql-fn
  "Returns a function that applies old-modify-fn, if any, to a statement and
   always returns a vector of statements. Those left without any SQL, such as
   by commenting out a statement, are dropped since not every database accepts
   them."
  [old-modify-fn]
  (fn [sql]
    (let [modify-fn (or old-modify-fn identity)
          result (modify-fn sql)]
      (into [] (remove no-sql?) (if (string? result) [result] result)))))

(defn- multiple-statements? [sql]
  (> (count (re-seq #"[^\s;][^;]*;" (str/replace sql sql-token "_"))) 1))

(defn parse-commands-sql [{:keys [command-separator]} commands]
  (when (and (nil? command-separator) (multiple-statements? commands))
    (log/warn "Mismatch between number of SQL statements and '--;;' separators. Please ensure each statement is separated by '--;;'."))
  (if command-separator
    (->>
      (str/split commands (re-pattern command-separator))
      (map str/trim)
      (remove empty?))
    commands))

(defn do-commands
  "Adapt db-do-commands to jdbc
   https://cljdoc.org/d/com.github.seancorfield/next.jdbc/1.2.780/doc/migration-from-clojure-java-jdbc"
  [connectable commands]
  (cond
    (instance? Connection connectable)
    (with-open [stmt (prepare/statement connectable)]
      ;; We test for (string? commands) because migratus.test.migrations.sql tests fails otherwise.
      ;; Perhaps it is a bug in migratus.test.mock implementation ?!
      (if (string? commands)
        (run! #(.addBatch stmt %) [commands])
        (run! #(.addBatch stmt %) commands))
      (into [] (.executeBatch stmt)))
    (:connection connectable)
    (do-commands (:connection connectable) commands)
    :else
    (with-open [conn (jdbc/get-connection connectable)]
      (do-commands conn commands))))

(defn execute-command [config t-con expect-results? commands]
  (log/trace "executing" commands)
  (cond->
    (try
      (do-commands t-con (parse-commands-sql config (cond-> commands
                                                      expect-results? (remove-line-comments expectation))))
      (catch SQLException e
        (log/error (format "failed to execute command:\n %s" commands))
        (loop [e e]
          (if-let [next-e (.getNextException e)]
            (recur next-e)
            (log/error (.getMessage e))))
        (throw e))
      (catch Throwable t
        (log/error (format "failed to execute command:\n %s\nFailure: %s" commands (.getMessage t)))
        (throw t)))
    expect-results? (check-expectations commands)))

(defn- run-sql*
  [config conn expect-results? commands direction]
  (log/debug "found" (count commands) (name direction) "migrations")
  (doseq [c commands]
    (execute-command config conn expect-results? c)))

(defn run-sql
  [{:keys [conn db modify-sql-fn expect-results?] :as config} sql direction]
  (when-let [commands (mapcat (wrap-modify-sql-fn modify-sql-fn) (split-commands sql expect-results?))]
    (if (use-tx? sql)
      (jdbc/with-transaction [t-con (or conn db)]
        (run-sql* config t-con expect-results? commands direction))
      (run-sql* config (or conn db) expect-results? commands direction))))

(defrecord SqlMigration [id name up down]
  proto/Migration
  (id [_this]
    id)
  (migration-type [_this] :sql)
  (name [_this]
    name)
  (tx? [this direction]
    (if-let [sql (get this direction)]
      (use-tx? sql)
      (throw (Exception. (format "SQL %s commands not found for %d" direction id)))))
  (up [_this config]
    (if up
      (run-sql config up :up)
      (throw (Exception. (format "Up commands not found for %d" id)))))
  (down [_this config]
    (if down
      (run-sql config down :down)
      (throw (Exception. (format "Down commands not found for %d" id))))))

;; Repeatable SQL migration: re-runs `up` whenever its checksum changes, no
;; down -- like a repeatable EDN migration (migratus.migration.edn), there's
;; no meaningful "down" for a definition that's just re-applied. Marked by a
;; `-- :repeatable` comment on the first line of the up script, the same way
;; `-- :disable-transaction` opts a migration out of running in a transaction.
(defrecord RepeatableSqlMigration [id name up checksum]
  proto/Migration
  (id [_this]
    id)
  (migration-type [_this] :sql)
  (name [_this]
    name)
  (tx? [_this _direction]
    (if up
      (use-tx? up)
      (throw (Exception. (format "SQL up commands not found for %d" id)))))
  (up [_this config]
    (if up
      (run-sql config up :up)
      (throw (Exception. (format "Up commands not found for %d" id)))))
  (down [_this _config] :noop)

  proto/RepeatableMigration
  (checksum [_this]
    checksum))

(defmethod proto/make-migration* :sql
  [_ mig-id mig-name payload _config]
  (if (repeatable? (:up payload))
    (->RepeatableSqlMigration mig-id mig-name (:up payload) (utils/crc32 (:up payload)))
    (->SqlMigration mig-id mig-name (:up payload) (:down payload))))


(defmethod proto/get-extension* :sql
  [_]
  "sql")

(defmethod proto/migration-files* :sql
  [x migration-name]
  (let [ext (proto/get-extension* x)]
    [(str migration-name ".up." ext)
     (str migration-name ".down." ext)]))

(defmethod proto/squash-migration-files* :sql
  [x migration-dir migration-name ups downs]
  (doall
   (for [[mig-file ^String sql] (map vector (proto/migration-files* x migration-name) [ups downs])]
     (let [file (io/file migration-dir mig-file)]
       (.createNewFile file)
       (with-open [writer (java.io.BufferedWriter. (java.io.FileWriter. file))]
         (.write writer sql))
       (.getName (io/file migration-dir mig-file))))))
