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
(ns migratus.core
  (:require
    [clojure.set :as set]
    [clojure.string :as str]
    [clojure.tools.logging :as log]
    [migratus.migrations :as mig]
    [migratus.protocols :as proto]
    [migratus.utils :as utils]
    migratus.database
    [next.jdbc.transaction :as jdbc-tx])
  (:import
    [java.time Instant]))

(defmacro ^{:private true} assert-args
  [& pairs]
  `(do (when-not ~(first pairs)
         (throw (IllegalArgumentException.
                  (str (first ~'&form) " requires " ~(second pairs) " in " ~'*ns* ":" (:line (meta ~'&form))))))
       ~(let [more (nnext pairs)]
          (when more
            (list* `assert-args more)))))

(defmacro with-store
  "bindings => name init
  Evaluates body in a try expression with name bound to the value
  of the init, and (proto/connect name) called before body, and a
  finally clause that calls (proto/disconnect name)."
  ([bindings & body]
   (assert-args
     (vector? bindings) "a vector for its binding"
     (= 2 (count bindings)) "exactly 2 forms in binding vector"
     (symbol? (bindings 0)) "only Symbols in bindings")
   (let [form (bindings 0) init (bindings 1)]
     `(let [~form ~init]
        (try
          (proto/connect ~form)
          ~@body
          (finally
            (proto/disconnect ~form)))))))

(defn- interrupted!
  "Stops migration orchestration when the thread has been cancelled."
  []
  (when (Thread/interrupted)
    (log/info "Thread cancellation detected.  Stopping migration.")
    (throw (InterruptedException. "Migration interrupted by thread cancellation."))))

(defn run [store ids command]
  (binding [jdbc-tx/*nested-tx* :ignore]
    (try
      (log/info "Starting migrations")
      (proto/connect store)
      (interrupted!)
      (command store ids)
      (catch java.sql.BatchUpdateException e
        (throw (or (.getNextException e) e)))
      (finally
        (log/info "Ending migrations")
        (proto/disconnect store)))))

(defn require-plugin [{:keys [store]}]
  (when-not store
    (throw (Exception. "Store is not configured")))
  (let [plugin (symbol (str "migratus." (name store)))]
    (require plugin)))

(defn completed-migrations [config store]
  (let [completed? (set (proto/completed-ids store))]
    (filter (comp completed? proto/id) (mig/list-migrations config))))

(defn gather-migrations
  "Returns a list of all migrations from migration dir and db, ordered by id,
  with enriched data:
    - date and time when was applied, unless it's a repeatable migration that
      has changed since;
    - migration type (:sql or :edn), if it's in the migration dir;
    - description;"
  [config store]
  (let [completed-migrations (map #(-> % (assoc :applied-checksum (:checksum %)) (dissoc :checksum))
                                  (proto/completed store))
        available-migrations (map #(assoc % :mig-type (proto/migration-type %))
                                  (mig/list-migrations config))
        unify-mig-values (fn [[_ v]]
                           (let [{:keys [checksum applied-checksum] :as migration} (apply merge v)]
                             (cond-> migration
                               (and checksum (not= checksum applied-checksum)) (dissoc :applied))))]
    (->> (concat completed-migrations available-migrations)
         (group-by :id)
         (map unify-mig-values)
         (sort-by :id))))

(defn all-migrations [config]
  (with-store
    [store (proto/make-store config)]
    (->> store
         (gather-migrations config)
         (map (fn [e] {:id (:id e) :name (or (:name e) (:description e)) :applied (:applied e)})))))

(defn migrations-between
  "Returns a list of non-repeatable migrations between from(inclusive) and to(inclusive)."
  [config from to]
  (with-store
    [store (proto/make-store config)]
    (->> store
         (gather-migrations config)
         (filter (fn [e]
                   (and (not (or (:checksum e) (:applied-checksum e)))
                        (>= (:id e) from)
                        (<= (:id e) to)))))))

(defn migration-name [migration]
  (str (proto/id migration) "-" (proto/name migration)))

(defn repeatable-migration?
  [migration]
  (satisfies? proto/RepeatableMigration migration))

(defn- future-id?
  "True for a valid fourteen-digit UTC timestamp later than now. Legacy or
  invalid ids are never future."
  [^Instant now id]
  (when-let [instant (utils/parse-timestamp (str id))]
    (.isAfter ^Instant instant now)))

(defn- future-migration?
  "True for a non-repeatable migration that isn't to be applied until later."
  [now migration]
  (and (not (repeatable-migration? migration))
       (future-id? now (proto/id migration))))

(defn migration-status
  "Returns a map with :id, :name, :applied and :status for each migration in the
  migration dir or the db, ordered by id. The status is one of
    - :applied;
    - :pending, to be applied by migrate, which for a repeatable migration can
      be since it has changed;
    - :future, not applied by migrate until the time in its id;
    - :missing, applied but not in the migration dir."
  [config]
  (with-store
    [store (proto/make-store config)]
    (let [now        (utils/now)
          completed? (set (proto/completed-ids store))]
      (->> (gather-migrations config store)
           (mapv (fn [{:keys [id name description applied mig-type checksum]}]
                   {:id      id
                    :name    (or name description)
                    :applied applied
                    :status  (cond
                               (nil? mig-type) :missing
                               ;; in a table created by an old version of
                               ;; migratus applied can be missing
                               (or applied (completed? id)) :applied
                               (and (not checksum) (future-id? now id)) :future
                               :else :pending)}))))))

(defn uncompleted-migrations
  "Returns a list of uncompleted, non-repeatable migrations.
   Fetch list of applied migrations from db and existing migrations from migrations dir.
   See `pending-repeatable-migrations` for repeatable migrations."
  [config store]
  (let [completed? (set (proto/completed-ids store))]
    (remove (fn [migration]
              (or (repeatable-migration? migration)
                  (completed? (proto/id migration))))
            (mig/list-migrations config))))

(defn- pending-repeatable
  "Of the given migrations, the repeatable ones whose current checksum differs
   from (or is missing from) what was last recorded for them in the store."
  [store migrations]
  (let [repeatable (filter repeatable-migration? migrations)]
    ;; only query the store when there are repeatable migrations, so stores
    ;; that don't implement repeatable-checksums keep working
    (when (seq repeatable)
      (let [applied-checksums (proto/repeatable-checksums store)]
        (remove (fn [migration]
                  (= (get applied-checksums (proto/name migration))
                     (proto/checksum migration)))
                repeatable)))))

(defn pending-repeatable-migrations
  "Returns repeatable migrations whose current checksum differs from (or is
   missing from) what was last recorded for them in the store."
  [config store]
  (pending-repeatable store (mig/list-migrations config)))

(defn- up*
  ([store migration] (up* store migration nil))
  ([store migration run-id]
   (log/info "Up" (migration-name migration))
   (if run-id
     (proto/migrate-up-in-run store migration run-id)
     (proto/migrate-up store migration))))

(defn- migrate-up*
  ([store migrations] (migrate-up* store migrations nil))
  ([store migrations run-id]
   (let [migrations (sort-by proto/id migrations)]
     (when (seq migrations)
       (log/info "Running up for" (pr-str (vec (map proto/id migrations))))
       (loop [[migration & more] migrations]
         (when migration
           (interrupted!)
           (case (up* store migration run-id)
             :success (recur more)
             :ignore (do
                       (log/info "Migration reserved by another instance. Ignoring.")
                       :ignore)
             (do
               (log/error "Stopping:" (migration-name migration) "failed to migrate")
               :failure))))))))

(defn- repeatable-up* [store migration]
  (log/info "Repeatable up" (migration-name migration))
  (proto/migrate-repeatable-up store (proto/name migration) (proto/checksum migration) migration))

(defn- migrate-repeatable-up* [store migrations]
  (let [migrations (sort-by proto/id migrations)]
    (when (seq migrations)
      (log/info "Running repeatable migrations for" (pr-str (mapv proto/name migrations)))
      (loop [[migration & more] migrations]
        (when migration
          (case (repeatable-up* store migration)
            :success (recur more)
            :ignore (do
                      (log/info "Migration reserved by another instance. Ignoring.")
                      :ignore)
            (do
              (log/error "Stopping:" (migration-name migration) "failed to migrate")
              :failure)))))))

(defn- assert-transactable!
  "When config requests running the whole batch in a single transaction,
   fail fast (before opening that transaction) if any migration in the
   batch opts out of running inside a transaction (`-- :disable-transaction`
   for SQL, `:transaction? false` for EDN) -- mixing the two isn't
   supported: the migration would silently end up inside the batch
   transaction anyway, where statements like `CREATE INDEX CONCURRENTLY`
   simply fail."
  [config migrations]
  (when (:migrate-in-transaction? config)
    (when-let [incompatible (seq (remove #(proto/tx? % :up) migrations))]
      (throw (ex-info
               (str "Cannot run in a single transaction (:migrate-in-transaction? true): "
                    "the following migrations opt out of running inside a transaction "
                    "(e.g. via `-- :disable-transaction`) and must be applied separately, "
                    "without :migrate-in-transaction?: "
                    (str/join ", " (map migration-name incompatible)))
               {:migrations (mapv proto/id incompatible)})))))

(defn- execute-in-tx
  "Runs (f), in a single transaction spanning the whole batch when
   :migrate-in-transaction? is set."
  [config store f]
  (if (:migrate-in-transaction? config)
    (proto/execute-in-tx store f)
    (f)))

(defn- run-migrate
  ([store regular repeatable]
   (run-migrate store regular repeatable nil))
  ([store regular repeatable run-id]
   (let [regular-result (migrate-up* store regular run-id)]
     (if (contains? #{:ignore :failure} regular-result)
       regular-result
       (migrate-repeatable-up* store repeatable)))))

(defn- run-migrate-batch
  "Applies regular and repeatable migrations as one migrate batch, recording
   the regular migrations, if any, in a run when the store supports run tracking."
  [config store regular repeatable]
  (let [run-aware? (and (seq regular)
                        (satisfies? proto/MigrationRunStore store))]
    ;; assert before opening the batch transaction (execute-in-tx), so an
    ;; incompatible migration is rejected without touching the database
    (assert-transactable! config (concat regular repeatable))
    (when run-aware?
      (proto/ensure-run-tracking store))
    (execute-in-tx config store
      (fn []
        (let [run-id (when run-aware?
                       (proto/start-run store))]
          (run-migrate store regular repeatable run-id))))))

(defn migrate
  "Bring up any migrations that are not completed.
  Migrations with a future fourteen-digit UTC timestamp are skipped until their
  timestamp has passed. Returns nil if successful, :ignore if the table is
  reserved, :failure otherwise. Supports thread cancellation."
  [config]
  (run (proto/make-store config) nil
       (fn [store _]
         (let [now        (utils/now)
               regular    (->> (uncompleted-migrations config store)
                               (remove #(future-migration? now %)))
               repeatable (pending-repeatable-migrations config store)]
           (run-migrate-batch config store regular repeatable)))))

(defn up
  "Bring up the migrations identified by ids.
  Any migrations that are already complete will be skipped."
  [config & ids]
  (run (proto/make-store config) ids
       (fn [store ids]
         (let [completed  (set (proto/completed-ids store))
               ids        (set/difference (set ids) completed)
               migrations (filter (comp ids proto/id) (mig/list-migrations config))
               regular    (remove repeatable-migration? migrations)
               repeatable (pending-repeatable store migrations)]
           (assert-transactable! config (concat regular repeatable))
           (execute-in-tx config store (fn [] (run-migrate store regular repeatable)))))))

(defn- down-migrations!
  "Returns :ignore, without going on to the next migration, if another instance
  has the table reserved, nil otherwise."
  [store migrations]
  (when (seq migrations)
    (log/info "Running down for" (pr-str (vec (map proto/id migrations))))
    (loop [[migration & more] migrations]
      (when migration
        (log/info "Down" (migration-name migration))
        (if (= :ignore (proto/migrate-down store migration))
          (do
            (log/info "Migration reserved by another instance. Ignoring.")
            :ignore)
          (recur more))))))

(defn- warn-of-missing
  "Logs which of the ids, of completed migrations, aren't those of any of the
  available ones, and so can't be brought down."
  [ids available]
  (when-let [missing (seq (remove (set (map proto/id available)) ids))]
    (log/warn "Not running down for" (pr-str (vec missing))
              "since there are no such migrations in the migration directory")))

(defn- run-down [config store ids]
  (let [completed  (set (proto/completed-ids store))
        ids        (set/intersection (set ids) completed)
        available  (mig/list-migrations config)
        migrations (reverse (sort-by proto/id (filter (comp ids proto/id) available)))]
    (warn-of-missing ids available)
    (down-migrations! store migrations)))

(defn- run-down-ordered
  "Bring down the given ids in the order supplied, skipping ids that are not
  completed or repeatable."
  [config store ids]
  (let [completed (set (proto/completed-ids store))
        ids       (filter completed (distinct ids))
        available (mig/list-migrations config)
        by-id     (into {} (map (juxt proto/id identity))
                        (remove repeatable-migration? available))]
    (warn-of-missing ids available)
    (down-migrations! store (keep by-id ids))))

(defn down
  "Bring down the migrations identified by ids.
  Any migrations that are not completed will be skipped. Returns :ignore, as do
  the rollback functions, if the table is reserved, in which case the remaining
  migrations aren't brought down."
  [config & ids]
  (run (proto/make-store config) ids (partial run-down config)))

(defn- rollback* [config store _]
  (run-down-ordered config store (take 1 (proto/completed-ids store))))

(defn- reset* [config store _]
  (or (run-down config store (proto/completed-ids store))
      ;; the objects repeatable migrations define may have been dropped along with
      ;; the schema, so have the migrate that follows re-apply all of them
      (when (some repeatable-migration? (mig/list-migrations config))
        (proto/clear-repeatable-checksums store)
        nil)))

(defn rollback
  "Rollback the last migration that was successfully applied."
  [config]
  (run (proto/make-store config) nil (partial rollback* config)))

(defn- rollback-steps* [config store n]
  (if (zero? n)
    nil
    (run-down-ordered config store (take n (proto/completed-ids store)))))

(defn rollback-steps
  "Rollback the last n migrations that were successfully applied, in reverse
  application order. Zero is a no-op, fewer available migrations rolls back all
  available, and negative counts are rejected."
  [config n]
  (when-not (and (integer? n) (not (neg? n)))
    (throw (IllegalArgumentException.
             (str "Rollback steps must be a non-negative integer, got " (pr-str n)))))
  (run (proto/make-store config) nil
       (fn [store _]
         (rollback-steps* config store n))))

(defn- rollback-last-run* [config store _]
  (if (satisfies? proto/MigrationRunStore store)
    (run-down-ordered config store (proto/last-run-ids store))
    (throw (UnsupportedOperationException.
             "The configured store does not support rolling back the last migrate run"))))

(defn rollback-last-run
  "Rollback the migrations that are still completed and were applied by the most
  recent migrate run. A migrate that had nothing to apply doesn't count as one.
  Doing this again without a migrate in between doesn't roll back an older run."
  [config]
  (run (proto/make-store config) nil (partial rollback-last-run* config)))

(defn reset
  "Reset the database by down-ing all migrations successfully
  applied, then up-ing all migrations. Returns the same as migrate."
  [config]
  (or (run (proto/make-store config) nil (partial reset* config))
      (migrate config)))

(defn init
  "Initialize the data store. Returns :failure if the init script isn't found."
  [config & [name]]
  (proto/init (proto/make-store config)))

(defn create
  "Create a new migration with the current date. Accepts an optional migration
  type and an options map with :timestamp (a valid fourteen-digit UTC string,
  number, or Instant) or :future-days (a non-negative integer)."
  ([config name]
   (mig/create config name :sql {}))
  ([config name migration-type]
   (mig/create config name (or migration-type :sql) {}))
  ([config name migration-type opts]
   (mig/create config name (or migration-type :sql) opts)))

(defn create-squash
  "Delete all migrations between from and to,
   squash them into a single migration with the given name and last applied migration date."
  [config & [from-id to-id name]]
  (let [migrations (migrations-between config from-id to-id)
        ups (str/join "\n--;;\n" (map :up migrations))
        downs (str/join "\n--;;\n" (reverse (map :down migrations)))
        id (:id (last migrations))]
    (when (empty? migrations)
      (throw (IllegalArgumentException. (str "No migrations between " from-id " and " to-id "."))))
    (when (not (every? #(= (:mig-type %) :sql) migrations))
      (throw (IllegalArgumentException. "All migrations must be of the same type.")))
    ;; check all of them before deleting any
    (doseq [migration migrations]
      (when (not (:applied migration))
        (throw (IllegalArgumentException. (str "Migration " (:id migration) " is not applied. Apply it first.")))))
    (mig/destroy-ids config (map :id migrations))
    (mig/create-squash config id name :sql ups downs)))

(defn destroy
  "Destroy migration"
  [config & [name]]
  (mig/destroy config name))

(defn select-migrations
  "List pairs of id and name for migrations selected by the selection-fn."
  [config selection-fn]
  (with-store [store (proto/make-store config)]
              (->> store
                   (selection-fn config)
                   (mapv (juxt proto/id proto/name)))))

(defn completed-list
  "List of completed migrations"
  [config]
  (let [migrations (select-migrations config completed-migrations)]
    (log/debug (apply str "You have " (count migrations) " completed migrations:\n"
                      (str/join "\n" migrations)))
    (mapv second migrations)))

(defn pending-list
  "List of pending migrations, including repeatable migrations whose checksum
   has changed since they were last applied."
  [config]
  (with-store [store (proto/make-store config)]
              (let [migrations (concat (uncompleted-migrations config store)
                                       (pending-repeatable-migrations config store))]
                (log/debug (apply str "You have " (count migrations) " pending migrations:\n"
                                  (str/join "\n" (map (juxt proto/id proto/name) migrations))))
                (mapv proto/name migrations))))

(defn squashing-list
  "List to be squashed migrations"
  [config from to]
  (let [migrations (migrations-between config from to)]
    (log/debug (apply str "You have " (count migrations) " migrations to be squashed:\n"
                      (str/join "\n" migrations)))
    (doseq [migration migrations]
      (when (not (:applied migration))
        (throw (IllegalArgumentException. (str "Migration " (:id migration) " is not applied. Apply it first.")))))
    (mapv :name migrations)))

(defn squash-between
    "Squash a batch of migrations into a single migration"
    [config from-id to-id name]
  (with-store [store (proto/make-store config)]
    (let [completed-ids (->> (proto/completed-ids store)
                             (filter (fn [mig-id]
                                       (and (>= mig-id from-id)
                                            (<= mig-id to-id))))
                             (sort >))]
      (log/debug (apply str "You have " (count completed-ids) " migrations to be squashed:\n"
                        (str/join "\n" completed-ids)))
      (proto/squash store completed-ids name))))

(defn migrate-until-just-before
  "Run all migrations preceding migration-id. This is useful when testing that a
  migration behaves as expected on fixture data. This only considers uncompleted
  migrations, and will not migrate down. Migrations it applies are recorded as a
  migrate run."
  [config migration-id]
  (run (proto/make-store config) nil
       (fn [store _]
         (let [now (utils/now)
               ids (->> (uncompleted-migrations config store)
                        (remove #(future-migration? now %))
                        (map proto/id)
                        distinct
                        sort
                        (take-while #(< % migration-id))
                        set)
               migrations (filter (comp ids proto/id) (mig/list-migrations config))
               regular    (remove repeatable-migration? migrations)
               repeatable (pending-repeatable store migrations)]
           (run-migrate-batch config store regular repeatable)))))

(defn rollback-until-just-after
  "Migrate down all migrations after migration-id. This only considers completed
  migrations, and will not migrate up."
  [config migration-id]
  (with-store [store (proto/make-store config)]
              (->> (completed-migrations config store)
                   (map proto/id)
                   distinct
                   sort
                   reverse
                   (take-while #(> % migration-id))
                   (apply down config))))
