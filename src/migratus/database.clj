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
(ns migratus.database
  (:require [clojure.java.io :as io]
            [clojure.tools.logging :as log]
            [clojure.string :as str]
            [migratus.migration.sql :as sql-mig]
            [migratus.properties :as props]
            [migratus.protocols :as proto]
            [migratus.utils :as utils]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [next.jdbc.sql :as sql])
  (:import java.io.File
           [java.sql Connection SQLException]
           [javax.sql DataSource]
           [java.util.jar JarEntry JarFile]))

(def default-migrations-table "schema_migrations")

(declare table-exists?)

(defn migration-table-name
  "Makes migration table name available from config."
  [config]
  (:migration-table-name config default-migrations-table))

(defn- table-schema-prefix
  "Returns the schema/catalog qualifier of a SQL table name, including the
   trailing dot, or an empty string when the table name is unqualified. Dots
   inside double-quoted identifiers are ignored."
  [table-name]
  (let [s (str table-name)
        n (.length ^String s)]
    (loop [i 0 in-quotes? false last-dot nil]
      (if (>= i n)
        (if last-dot (subs s 0 (inc last-dot)) "")
        (let [c (.charAt ^String s i)]
          (cond
            (= c \")
            (if (and in-quotes?
                     (< (inc i) n)
                     (= \" (.charAt ^String s (inc i))))
              (recur (+ i 2) in-quotes? last-dot)
              (recur (inc i) (not in-quotes?) last-dot))

            (and (= c \.) (not in-quotes?))
            (recur (inc i) in-quotes? i)

            :else
            (recur (inc i) in-quotes? last-dot)))))))

(defn- run-table-suffix [table-name]
  (format "%08x" (bit-and (.hashCode ^String (str table-name)) 0xffffffff)))

(defn run-table-name
  "Ledger table used to track migrate runs. Derived from the migration table
  name and placed in the same schema so custom, schema-qualified, and quoted
  table names keep working."
  [table-name]
  (str (table-schema-prefix table-name)
       "migratus_runs_" (run-table-suffix table-name)))

(defn run-members-table-name
  "Table mapping each migrate run to the migration ids it applied, in the same
  schema as the migration table."
  [table-name]
  (str (table-schema-prefix table-name)
       "migratus_run_migrations_" (run-table-suffix table-name)))

(defn connection-or-spec
  "Migration code from java.jdbc to next.jdbc .
   java.jdbc accepts a spec that contains a ^java.sql.Connection as :connection.
   Return :connection or the db spec."
  [db]
  (let [conn (:connection db)]
    (if conn conn db)))

(def reserved-id -1)

(defn- table-key
  "The table name as the keyword that the next.jdbc.sql functions expect.
   `(keyword \"a/b\")` would lose the part before the slash, taking it for a
   namespace."
  [table-name]
  (keyword nil (str table-name)))

(def ^:private ^:dynamic *run-members-table-present*
  "When bound, overrides whether membership cleanup should run. Callers inside
   a transaction compute this before starting it, because probing for a missing
   table with a failing SELECT aborts the transaction on Postgres."
  nil)

(defn- run-members-table-present?
  [db table-name]
  (if (some? *run-members-table-present*)
    *run-members-table-present*
    (table-exists? db (run-members-table-name table-name))))

(defn- record-run-member!
  "Records that the migration was applied in the run. The run itself is recorded
   along with the first of its migrations, so one that applies nothing, because
   it failed or another instance had the table reserved, isn't taken for the
   last run. Called with the migration table reserved."
  [db table-name run-id id]
  (let [t-con     (connection-or-spec db)
        run-table (run-table-name table-name)]
    (when (empty? (sql/query t-con [(str "SELECT run_id FROM " run-table " WHERE run_id = ?") run-id]))
      (jdbc/execute! t-con [(str "INSERT INTO " run-table " (run_id) VALUES (?)") run-id]))
    (jdbc/execute! t-con [(str "INSERT INTO " (run-members-table-name table-name)
                               " (run_id, migration_id) VALUES (?, ?)")
                          run-id id])))

(defn- delete-run-memberships!
  [db table-name ids]
  (when (and (seq ids) (run-members-table-present? db table-name))
    (jdbc/execute! (connection-or-spec db)
                   (into [(str "DELETE FROM " (run-members-table-name table-name)
                               " WHERE migration_id IN ("
                               (str/join "," (repeat (count ids) "?")) ")")]
                         ids))))

(defn- reservation-conflict?
  "True if e, thrown by inserting the reservation row, can mean that another
   instance has the table reserved: a duplicate key, a lock timeout, etc.
   Drivers don't agree on the SQLState for those (SQLite has none at all), so
   this rules out the ones that can't be: failure to connect (08), to log in
   (28), SQL that is invalid or not permitted (42), and a read-only transaction
   (25006), such as on a replica."
  [e]
  (and (instance? SQLException e)
       (let [state (str (.getSQLState ^SQLException e))]
         (not-any? #(str/starts-with? state %) ["08" "28" "42" "25006"]))))

(defn mark-reserved
  "Reserves the migration table, so that only one instance at a time runs
   migrations. Returns false if it's already reserved, throws if the attempt
   failed for any other reason."
  [db table-name]
  (try
    (sql/insert! (connection-or-spec db) (table-key table-name) {:id reserved-id} {:return-keys false})
    true
    (catch Exception e
      (when-not (reservation-conflict? e)
        (log/error e "failed to reserve migration table" (str "'" table-name "'"))
        (throw e))
      (log/infof "mark-reserved failed %s" (ex-message e))
      false)))

(defn mark-unreserved [db table-name]
  (sql/delete! (connection-or-spec db) (table-key table-name) ["id=?" reserved-id]))

(defn- with-reservation
  "Calls f with the migration table reserved. Returns the result of f, or
   :ignore without calling it if another instance has the table reserved."
  [db table-name f]
  (if (mark-reserved db table-name)
    (let [result (try
                   (f)
                   (catch Throwable t
                     ;; After a failed statement Postgres rejects any other in
                     ;; the same transaction, this one included. That mustn't
                     ;; replace the error that explains what went wrong.
                     (try
                       (mark-unreserved db table-name)
                       (catch Exception e
                         (log/warn "failed to unreserve migration table" (str "'" table-name "':")
                                   (ex-message e))))
                     (throw t)))]
      (mark-unreserved db table-name)
      result)
    :ignore))

(defn complete? [db table-name id]
  (first (sql/query (connection-or-spec db)
                    [(str "SELECT * from " table-name " WHERE id=?") id])))

(defn complete-all? [db table-name ids]
  (when (seq ids)
    (not-empty
     (sql/query (connection-or-spec db)
                  [(str "SELECT * FROM " table-name " WHERE id IN ("
                        (str/join "," ids)
                        ")")]))))

(defn mark-complete [db table-name description id]
  (log/debug "marking" id "complete")
  (sql/insert! (connection-or-spec db)
               (table-key table-name)
               {:id          id
                :applied     (java.sql.Timestamp. (.getTime (java.util.Date.)))
                :description description}))

(defn mark-not-complete [db table-name id]
  (log/debug "marking" id "not complete")
  (sql/delete! (connection-or-spec db) (table-key table-name) ["id=?" id])
  (delete-run-memberships! db table-name [id]))

(defn mark-not-complete-all [db table-name ids]
  (log/debug "marking" ids "not complete")
  (when (seq ids)
    (jdbc/execute! (connection-or-spec db)
                   [(str "DELETE FROM " table-name " WHERE id IN ("
                         (str/join "," ids)
                         ")")])
    (delete-run-memberships! db table-name ids)))

(defn migrate-up*
  ([db config migration]
   (migrate-up* db config migration nil))
  ([db {:keys [tx-handles-ddl?] :as config} {:keys [name] :as migration} run-id]
   (let [id         (proto/id migration)
         table-name (migration-table-name config)]
     (with-reservation db table-name
       (fn []
         (try
           (if (complete? db table-name id)
             (log/info "Migration" name "has been applied by another instance")
             (do
               (proto/up migration (assoc config :conn db))
               ;; marking it complete comes last: if anything before that fails
               ;; the migration is backed out
               (when run-id
                 (record-run-member! db table-name run-id id))
               (mark-complete db table-name name id)))
           :success
           (catch Throwable up-e
             (if tx-handles-ddl?
               (log/error (format "Migration %s failed because %s" name (.getMessage up-e)))
               (do
                 (log/error (format "Migration %s failed because %s backing out" name (.getMessage up-e)))
                 (try
                   (proto/down migration (assoc config :conn db))
                   (catch Throwable down-e
                     (log/debug down-e (format "As expected, one of the statements failed in %s while backing out the migration" name))))))
             (throw up-e))))))))

(defn migrate-down* [db config migration]
  (let [id         (proto/id migration)
        table-name (migration-table-name config)]
    (with-reservation db table-name
      (fn []
        (when (complete? db table-name id)
          (proto/down migration (assoc config :conn db))
          (mark-not-complete db table-name id)
          :success)))))

(defn mark-complete-repeatable [db table-name description id checksum]
  (log/debug "marking repeatable" description "complete with checksum" checksum)
  ;; not mark-not-complete: repeatable migrations aren't part of a run, and
  ;; looking for the table that tracks those would abort the transaction on
  ;; Postgres if it's missing
  (sql/delete! (connection-or-spec db) (table-key table-name) ["id=?" id])
  (sql/insert! (connection-or-spec db)
               (table-key table-name)
               {:id          id
                :applied     (java.sql.Timestamp. (.getTime (java.util.Date.)))
                :description description
                :checksum    checksum}))

(defn migrate-repeatable-up* [db config name checksum migration]
  (let [id         (proto/id migration)
        table-name (migration-table-name config)]
    (with-reservation db table-name
      (fn []
        (try
          (proto/up migration (assoc config :conn db))
          (mark-complete-repeatable db table-name name id checksum)
          :success
          (catch Throwable up-e
            (log/error (format "Repeatable migration %s failed because %s" name (.getMessage up-e)))
            (throw up-e)))))))

(defn- execute-modified!
  "Runs each of the statements that modify-sql-fn, as returned by
   wrap-modify-sql-fn, makes out of sql."
  [connectable modify-sql-fn sql]
  (doseq [statement (modify-sql-fn sql)]
    (jdbc/execute! connectable [statement])))

(defn- change-schema-unless!
  "Calls change!, unless done? returns true. If it fails that isn't an error if
   done? returns true by then: another instance made the change in the meantime."
  [done? change!]
  (when-not (done?)
    (try
      (change!)
      (catch SQLException e
        (when-not (try
                    (done?)
                    ;; the transaction is aborted, e says why
                    (catch SQLException _
                      false))
          (throw e))))))

(defn- create-table-if-missing!
  [db table-name modify-sql-fn ddl]
  (when-not (table-exists? db table-name)
    (try
      (execute-modified! (connection-or-spec db) modify-sql-fn ddl)
      (catch SQLException e
        ;; Another instance may have created the table between the check and
        ;; the CREATE statement.
        (try
          (sql/query (connection-or-spec db) [(str "SELECT 1 FROM " table-name)])
          (catch SQLException select-e
            ;; "already exists" alone would hide that it's not permitted to read it
            (throw (ex-info (str "failed to create table '" table-name "': " (ex-message e)
                                 ", failed to read it: " (ex-message select-e))
                            {:table table-name}
                            e))))))))

(defn ensure-run-table!
  "Creates the tables used to track migrate runs, if missing. They only use what
   the migration table does, so as to work with any database that it works with."
  [db table-name modify-sql-fn]
  (let [run-table     (run-table-name table-name)
        members-table (run-members-table-name table-name)]
    (create-table-if-missing!
     db run-table modify-sql-fn
     (str "CREATE TABLE " run-table " (run_id BIGINT UNIQUE NOT NULL)"))
    (create-table-if-missing!
     db members-table modify-sql-fn
     (str "CREATE TABLE " members-table
          " (run_id BIGINT NOT NULL, migration_id BIGINT NOT NULL)"))
    run-table))

(defn- last-run-id [db table-name]
  (some-> (sql/query (connection-or-spec db)
                     [(str "SELECT MAX(run_id) AS max_run_id FROM " (run-table-name table-name))]
                     {:builder-fn rs/as-unqualified-lower-maps})
          first
          :max_run_id
          long))

(defn start-run* [db config]
  (inc (or (last-run-id db (migration-table-name config)) 0)))

(defn- repeatable-row?
  "Repeatable migrations are recorded with a checksum; regular ones without.
   Checked in Clojure rather than SQL so the queries also work against a
   migration table that predates the checksum column."
  [row]
  (some? (:checksum row)))

(defn repeatable-checksums* [db table-name]
  (let [t-con (connection-or-spec db)]
    (->> (sql/query t-con
                    [(str "select * from " table-name " where id != " reserved-id)]
                    {:builder-fn rs/as-unqualified-lower-maps})
         (filter repeatable-row?)
         ;; coerce: some drivers return BIGINT as e.g. BigDecimal
         (map (juxt :description #(long (:checksum %))))
         (into {}))))

(defn column-names
  "Lower-cased column names of table-name. Reads the result set metadata of an
   empty select rather than probing for a column with a query that fails, since
   a failed statement would abort an enclosing transaction on Postgres."
  [db table-name]
  (let [conn-or-spec     (connection-or-spec db)
        own-connection?  (not (instance? Connection conn-or-spec))
        ^Connection conn (if own-connection? (jdbc/get-connection conn-or-spec) conn-or-spec)]
    (try
      (with-open [stmt (.createStatement conn)
                  rs   (.executeQuery stmt (str "SELECT * FROM " table-name " WHERE 1=0"))]
        (let [md (.getMetaData rs)]
          (set (for [i (range 1 (inc (.getColumnCount md)))]
                 (str/lower-case (.getColumnName md i))))))
      (finally
        (when own-connection?
          (.close conn))))))

(defn ensure-checksum-column!
  "Adds the checksum column used to track repeatable migrations, if missing.
   Done lazily, the first time a repeatable migration is applied, so that
   upgrading migratus doesn't alter the migration table of projects that
   don't use repeatable migrations."
  [db table-name modify-sql-fn]
  (change-schema-unless!
   #(contains? (column-names db table-name) "checksum")
   (fn []
     (log/info "adding checksum column to migration table" (str "'" table-name "'"))
     (execute-modified! (connection-or-spec db) modify-sql-fn
                        (str "ALTER TABLE " table-name " ADD checksum BIGINT")))))

(defn clear-repeatable-checksums* [db table-name]
  (when (contains? (column-names db table-name) "checksum")
    (jdbc/execute! (connection-or-spec db)
                   [(str "DELETE FROM " table-name " WHERE checksum IS NOT NULL")])))

(defn squash* [db config ids name]
  (let [table-name (migration-table-name config)]
    (with-reservation db table-name
      (fn []
        (when (complete-all? db table-name ids)
          (mark-not-complete-all db table-name ids)
          (mark-complete db table-name name (first ids))
          :success)))))

(defn find-init-script-file [migration-dir init-script-name]
  (first
    (filter (fn [^File f] (and (.isFile f) (= (.getName f) init-script-name)))
            (file-seq migration-dir))))

(defn find-init-script-resource [migration-dir ^JarFile jar init-script-name]
  (let [init-script-path (utils/normalize-path
                           (.getPath (io/file migration-dir init-script-name)))]
    (some->> (.entries jar)
             (enumeration-seq)
             (filter (fn [^JarEntry entry]
                       (.endsWith (.getName entry) init-script-path)))
             (first)
             (.getInputStream jar))))

(defn find-init-script-in
  [migration-dir dir init-script-name]
  (when migration-dir
    (if (instance? File migration-dir)
      (find-init-script-file migration-dir init-script-name)
      (find-init-script-resource dir migration-dir init-script-name))))

(defn find-init-script [dir init-script-name]
  (let [dir (utils/ensure-trailing-slash dir)]
    (when-let [migration-dir (utils/find-migration-dir dir)]
      (find-init-script-in migration-dir dir init-script-name))))

(defn connection-from-datasource [ds]
  (try (.getConnection ^DataSource ds)
       (catch Exception e
         (log/error e (str "Error getting DB connection from source" ds))
         (throw e))))

(defn connect*
  "Connects to the store - SQL database in this case.
   Accepts a ^java.sql.Connection, ^javax.sql.DataSource or a db spec."
  [db]
  (assert (map? db) "db must be a map")
  (let [^Connection conn
        (cond
          (:connection db) (let [c (:connection db)]
                             (assert (instance? Connection c) "c is not a Connection")
                             c)
          (:datasource db) (let [ds (:datasource db)]
                             (assert (instance? DataSource ds) "ds is not a DataSource")
                             (connection-from-datasource ds))
          :else (try
                  ;; @ieugen: We can set auto-commit here as next.jdbc supports it.
                  ;; But I guess we need to conside the case when we get a Connection directly
                  (jdbc/get-connection db)
                  (catch Exception e
                    (log/error e (str "Error creating DB connection for "
                                      (utils/censor-password db)))
                    (throw e))))]
    ;; Mutate Connection: set autocommit to false is necessary for transactional mode
    ;; and must be enabled for non transactional mode
    (if (:transaction? db)
      (.setAutoCommit conn false)
      (.setAutoCommit conn true))
    {:connection conn}))

(defn disconnect* [db config]
  (when-let [^Connection conn (:connection db)]
    (when-not (or (.isClosed conn) (:managed-connection? (:db config)))
      (.close conn))))

(defn- compare-applied
  [[applied-a id-a] [applied-b id-b]]
  (let [c (compare applied-a applied-b)]
    (if (zero? c)
      (compare id-a id-b)
      c)))

(defn- sort-completed-rows [rows]
  (sort-by (juxt :applied :id) #(compare-applied %2 %1) rows))

(defn completed-ids* [db table-name]
  (let [t-con (connection-or-spec db)]
    (->> (sql/query t-con
                    [(str "select * from " table-name " where id != " reserved-id)]
                    {:builder-fn rs/as-unqualified-lower-maps})
         (remove repeatable-row?)
         sort-completed-rows
         (map :id)
         (doall))))

(defn completed* [db table-name]
  (let [t-con (connection-or-spec db)]
    (->> (sql/query t-con
                    [(str "select * from " table-name " where id != " reserved-id)]
                    {:builder-fn rs/as-unqualified-lower-maps})
         ;; coerce: some drivers return BIGINT as e.g. BigDecimal
         (map #(if (repeatable-row? %) (update % :checksum long) (dissoc % :checksum)))
         sort-completed-rows
         (vec))))

(defn table-exists?
  "Checks whether the migrations table exists, by attempting to select from
  it. Note that this appears to be the only truly portable way to determine
  whether the table exists in a schema which the `db` configuration will find
  via a `SELECT FROM` or `INSERT INTO` the table. (In particular, note that
  attempting to find the table in the database meta-data as exposed by the JDBC
  driver does *not* tell you whether the table is on the current schema search
  path.)"
  [db table-name]
  (try
    ;; TODO: @ieugen: do we need :rollback-only here ?
    (let [db (connection-or-spec db)]
      (sql/query db [(str "SELECT 1 FROM " table-name)]))
    true
    (catch SQLException _
      false)))

(defn last-run-ids* [db table-name]
  (let [members-table (run-members-table-name table-name)]
    (if-let [run-id (and (table-exists? db (run-table-name table-name))
                         (table-exists? db members-table)
                         (last-run-id db table-name))]
      (let [member-ids (->> (sql/query (connection-or-spec db)
                                       [(str "SELECT migration_id FROM " members-table
                                             " WHERE run_id = ?")
                                        run-id]
                                       {:builder-fn rs/as-unqualified-lower-maps})
                            (map (comp long :migration_id))
                            set)]
        (filterv #(contains? member-ids (long %)) (completed-ids* db table-name)))
      [])))

(defn migration-table-up-to-date?
  [db table-name]
  (every? (column-names db table-name) ["applied" "description"]))

(defn datetime-backend?
  "Checks whether the underlying backend requires the applied column to be
  of type datetime instead of timestamp."
  [db]
  (let [^Connection conn (:connection db)
        db-name          (.. conn getMetaData getDatabaseProductName)]
    ;; TODO: @ieugen: we could leverage honeysql here but it might be a heavy extra dependency?!
    (if (= "Microsoft SQL Server" db-name)
      "DATETIME"
      "TIMESTAMP")))

(defn create-migration-table!
  "Creates the schema for the migration table via t-con in db in table-name"
  [db modify-sql-fn table-name]
  (log/info "creating migration table" (str "'" table-name "'"))
  (let [timestamp-column-type (datetime-backend? db)]
    (jdbc/with-transaction [t-con (connection-or-spec db)]
      (execute-modified!
       t-con
       modify-sql-fn
       (str "CREATE TABLE " table-name
            " (id BIGINT UNIQUE NOT NULL, applied " timestamp-column-type
            ", description VARCHAR(1024), checksum BIGINT )")))))

(defn update-migration-table!
  "Adds the description and applied columns to a migration table created by an
   old version of migratus, via t-con in db in table-name. Only the missing
   columns are added. (The checksum column is added separately, only when
   needed, by ensure-checksum-column!.)"
  [db modify-sql-fn table-name]
  (log/info "updating migration table" (str "'" table-name "'"))
  (let [existing (column-names db table-name)
        missing  (remove (comp existing first)
                         [["description" "VARCHAR(1024)"]
                          ["applied" (datetime-backend? db)]])]
    (jdbc/with-transaction [t-con (connection-or-spec db)]
      (doseq [[column type] missing]
        (execute-modified! t-con modify-sql-fn
                           (str "ALTER TABLE " table-name " ADD " column " " type))))))


(defn init-schema! [db table-name modify-sql-fn]
  ;; Note: the table-exists? *has* to be done in its own top-level
  ;; transaction. It can't be run in the same transaction as other code, because
  ;; if the table doesn't exist, then the error it raises internally in
  ;; detecting that will (on Postgres, at least) mark the transaction as
  ;; rollback only. That is, the act of detecting that it is necessary to create
  ;; the table renders the current transaction unusable for that purpose. I
  ;; blame Heisenberg.
  (change-schema-unless! #(table-exists? db table-name)
                         #(create-migration-table! db modify-sql-fn table-name))
  (change-schema-unless! #(migration-table-up-to-date? db table-name)
                         #(update-migration-table! db modify-sql-fn table-name)))

(defn run-init-script! [init-script-name init-script conn modify-sql-fn _transaction?]
  (try
    (log/info "running initialization script" (str "'" init-script-name "'"))
    (log/trace "\n" init-script "\n")
    ;; Split the script into individual statements so that multiple statements
    ;; work regardless of the JDBC driver (see #93). Unlike migrations, the
    ;; statement text is preserved verbatim (comments are not stripped) so that
    ;; '--' inside string literals is left intact for the driver to parse.
    (doseq [command (sql-mig/split-init-commands init-script)]
      (execute-modified! conn modify-sql-fn command))
    (catch Throwable t
      (log/error t "failed to initialize the database with:\n" init-script "\n")
      (throw t))))

(defn inject-properties [init-script properties]
  (if properties
    (props/inject-properties properties init-script)
    init-script))

(defn- init-db-with-location!
  [db migration-dir dir init-script-name modify-sql-fn transaction? properties]
  (if-let [init-script (some-> (find-init-script-in migration-dir dir init-script-name)
                               slurp
                               (inject-properties properties))]
    (if transaction?
      (jdbc/with-transaction [t-con (connection-or-spec db)]
        (run-init-script! init-script-name init-script t-con modify-sql-fn transaction?))
      (run-init-script! init-script-name init-script (connection-or-spec db) modify-sql-fn transaction?))
    (do
      (log/error "could not locate the initialization script" (str "'" init-script-name "'"))
      :failure)))

(defn init-db! [db migration-dir init-script-name modify-sql-fn transaction? properties]
  (let [dir (utils/ensure-trailing-slash migration-dir)]
    (init-db-with-location! db (utils/find-migration-dir dir) dir
                            init-script-name modify-sql-fn transaction? properties)))

(defn- migrate-up-with-tx
  "Runs migrate-up* in a transaction when the migration opts into one,
   otherwise against the configured database spec."
  [connection config migration run-id]
  (if (proto/tx? migration :up)
    (jdbc/with-transaction [t-con (connection-or-spec connection)]
      (migrate-up* t-con config migration run-id))
    (migrate-up* (:db config) config migration run-id)))

(defn- run-members-table-exists?
  "Checked outside migration transactions so a missing membership table does not
   abort the transaction on Postgres."
  [db config]
  (table-exists? db (run-members-table-name (migration-table-name config))))

(defrecord Database [connection config]
  proto/Store
  (config [this] config)
  (init [this]
    (let [conn (connect* (assoc (:db config) :transaction? (:init-in-transaction? config)))
          dir (utils/ensure-trailing-slash (utils/get-migration-dir config))
          migration-dir (utils/find-migration-dir-for-config config)]
      (try
        (init-db-with-location! conn
                                migration-dir
                                dir
                                (utils/get-init-script config)
                                (sql-mig/wrap-modify-sql-fn (:modify-sql-fn config))
                                (get config :init-in-transaction? true)
                                (props/load-properties config))
        (finally
          (disconnect* conn config)))))
  (completed-ids [this]
    (completed-ids* @connection (migration-table-name config)))
  (completed [this]
    (completed* @connection (migration-table-name config)))
  (migrate-up [this migration]
              (log/info "Connection is " @connection
                        "Config is" (update config :db utils/censor-password))
              (migrate-up-with-tx @connection config migration nil))
  (migrate-down [this migration]
                (log/info "Connection is " @connection
                          "Config is" (update config :db utils/censor-password))
                (let [members-present? (run-members-table-exists? @connection config)]
                  (binding [*run-members-table-present* members-present?]
                    (if (proto/tx? migration :down)
                      (jdbc/with-transaction [t-con (connection-or-spec @connection)]
                        (migrate-down* t-con config migration))
                      (migrate-down* (:db config) config migration)))))
  (squash [this ids name]
          (log/info "Connection is " @connection
                    "Config is" (update config :db utils/censor-password))
          (let [members-present? (run-members-table-exists? @connection config)]
            (binding [*run-members-table-present* members-present?]
              (jdbc/with-transaction [t-con (connection-or-spec @connection)]
                (squash* t-con config ids name)))))
  (connect [this]
    (reset! connection (connect* (:db config)))
    (init-schema! @connection
                  (migration-table-name config)
                  (sql-mig/wrap-modify-sql-fn (:modify-sql-fn config)))
    this)
  (disconnect [this]
    (disconnect* @connection config)
    (reset! connection nil))
  (repeatable-checksums [this]
    (repeatable-checksums* @connection (migration-table-name config)))
  (migrate-repeatable-up [this name checksum migration]
                          (log/info "Connection is " @connection
                                    "Config is" (update config :db utils/censor-password))
                          (ensure-checksum-column! @connection
                                                   (migration-table-name config)
                                                   (sql-mig/wrap-modify-sql-fn (:modify-sql-fn config)))
                          (if (proto/tx? migration :up)
                            (jdbc/with-transaction [t-con (connection-or-spec @connection)]
                              (migrate-repeatable-up* t-con config name checksum migration))
                            (migrate-repeatable-up* (:db config) config name checksum migration)))
  (clear-repeatable-checksums [this]
    (clear-repeatable-checksums* @connection (migration-table-name config)))
  (execute-in-tx [this f]
    (let [conn @connection]
      (jdbc/with-transaction [t-con (connection-or-spec conn)]
        ;; f has to use t-con: on Jolt that isn't the same connection, and a
        ;; transaction started on the original one would commit on its own
        (reset! connection {:connection t-con})
        (try
          (f)
          (finally
            (reset! connection conn))))))
  proto/MigrationRunStore
  (ensure-run-tracking [this]
    (ensure-run-table! @connection
                       (migration-table-name config)
                       (sql-mig/wrap-modify-sql-fn (:modify-sql-fn config))))
  (start-run [this]
    (start-run* @connection config))
  (migrate-up-in-run [this migration run-id]
    (migrate-up-with-tx @connection config migration run-id))
  (last-run-ids [this]
    (last-run-ids* @connection (migration-table-name config))))

(defmethod proto/make-store :database
  [config]
  (->Database (atom nil) config))
