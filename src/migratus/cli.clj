(ns migratus.cli
  {:authors ["Eugen Stan <eugen@ieugen.ro>" "Andrei Stan"]}
  (:refer-clojure :exclude [parse-long])
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.core :as core]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.cli :refer [parse-opts]]
            [clojure.tools.logging :as log]
            [migratus.core :as migratus]
            [migratus.migrations :as mig]
            [migratus.protocols :as proto]
            [migratus.utils :as utils])
  (:import [java.time Instant LocalDateTime ZoneId ZoneOffset]
           [java.time.format DateTimeFormatter]
           [java.util.logging
            ConsoleHandler
            Formatter
            LogRecord
            Logger
            SimpleFormatter]
           java.util.Date))

;; needed fro Clojure 1.10 compatibility
(defn parse-long [s]
  (Long/valueOf s))

(defn validate-format [s]
  (boolean (some (set (list s)) #{"plain" "edn" "json"})))

(def default-config-file "migratus.edn")

(def global-cli-options
  [[nil "--config CONFIG" "Configuration as an EDN map, or the name of a configuration file"]
   [nil "--config-file NAME" (str "Configuration file name, " default-config-file " by default")]
   ["-v" nil "Verbosity level; may be specified multiple times to increase value"
    :id :verbosity
    :default 0
    :update-fn inc]
   ["-h" "--help"]])

(def ^:private help-cli-options
  "Of the actions that don't have any others."
  [["-h" "--help"]])

(def status-cli-options
  [[nil "--show-config" "Display the configuration, without the database password"]
   ["-h" "--help"]])

(def migrate-cli-options
  [[nil "--until-just-before MIGRATION-ID" "Run all migrations preceding migration-id. This is useful when testing that a migration behaves as expected on fixture data. This only considers uncompleted migrations, and will not migrate down."
    :parse-fn parse-long]
   ["-h" "--help"]])

(def rollback-cli-options
  [[nil "--until-just-after MIGRATION-ID" "Migrate down all migrations after migration-id. This only considers completed migrations, and will not migrate up."
    :parse-fn parse-long]
   [nil "--steps N" "Roll back the last N migrations"
    :parse-fn parse-long
    :validate [#(pos? %) "Steps must be a positive integer"]]
   [nil "--last-run" "Roll back the migrations applied by the last migrate run"]
   ["-h" "--help"]])

(def list-cli-options
  [[nil "--available" "List all migrations, applied and non applied"]
   [nil "--pending" "List pending migrations"]
   [nil "--applied" "List applied migrations"]
   [nil "--format FORMAT" "Option to print in plain text (default), edn or json" :default "plain"
    :validate [#(validate-format %) "Unsupported format. Valid options: plain (default), edn, json."]]
   ["-h" "--help"]])

(defn usage [options-summary]
  (->> ["Usage: migratus action [options]"
        ""
        "Actions:"
        "  init"
        "  create NAME"
        "  status"
        "  migrate"
        "  reset"
        "  rollback"
        "  up ID..."
        "  down ID..."
        "  list"
        ""
        "Use migratus action --help for the options of status, migrate, rollback and list."
        ""
        "options:"
        options-summary]
       (str/join \newline)))

(defn error-msg
  "Prints the errors. Returns ::invalid, which makes -main exit with an error."
  [errors]
  (binding [*out* *err*]
    (println "The following errors occurred while parsing your command:\n\n"
             (str/join  \newline errors)))
  ::invalid)

(defn no-match-message
  "No matching clause message info. Returns ::invalid, like error-msg."
  [arguments summary]
  (binding [*out* *err*]
    (println "Migratus API does not support this action(s) : " arguments "\n\n"
              (usage summary)))
  ::invalid)

(defn- censor-config [cfg]
  (cond-> cfg
    (map? (:db cfg)) (update :db utils/censor-password)))

(defn run-migrate [cfg args]
  (let [{:keys [options arguments errors summary]} (parse-opts args migrate-cli-options :in-order true)]

    (cond
      errors (error-msg errors)
      (seq arguments) (no-match-message args summary)
      (:until-just-before options)
      (do (log/debug "configuration is: \n" (censor-config cfg) "\n"
                    "until just before:" (:until-just-before options))
          (migratus/migrate-until-just-before cfg (:until-just-before options)))
      :else
      (do (log/debug "calling (migrate cfg)" (censor-config cfg))
          (migratus/migrate cfg)))))

(defn run-rollback [cfg args]
  (let [{:keys [options arguments errors summary]} (parse-opts args rollback-cli-options :in-order true)]

    (cond
      errors (error-msg errors)
      (seq arguments) (no-match-message args summary)

      (> (count (filter some? [(:until-just-after options)
                               (:steps options)
                               (:last-run options)]))
         1)
      (error-msg ["Options --until-just-after, --steps and --last-run are mutually exclusive"])

      (:until-just-after options)
      (do (log/debug "configuration is: \n" (censor-config cfg) "\n"
                    "until just after:" (:until-just-after options))
          (migratus/rollback-until-just-after cfg (:until-just-after options)))

      (:steps options)
      (do (log/debug "configuration is: \n" (censor-config cfg) "\n"
                    "steps:" (:steps options))
          (migratus/rollback-steps cfg (:steps options)))

      (:last-run options)
      (do (log/debug "configuration is: \n" (censor-config cfg))
          (migratus/rollback-last-run cfg))

      :else
      (do (log/debug "configuration is: \n" (censor-config cfg))
          (migratus/rollback cfg)))))

(defn util-date-to-local-datetime [^Date util-date]
  (when (some? util-date)
    (LocalDateTime/ofInstant (Instant/ofEpochMilli (.getTime util-date)) (ZoneId/systemDefault))))

(defn- applied->str
  "Formats the time a migration was applied at, which the driver decides the type
   of: SQLite's returns a number and others a java.time value or a string."
  [applied ^DateTimeFormatter formatter]
  (let [applied (if (integer? applied) (Date. (long applied)) applied)]
    (cond
      (nil? applied) nil
      (instance? Date applied) (.format ^LocalDateTime (util-date-to-local-datetime applied) formatter)
      (instance? LocalDateTime applied) (.format ^LocalDateTime applied formatter)
      :else (str applied))))

(defn parse-migration-applied-date [{:keys [id name applied]}]
  {:id id :name name :applied (applied->str applied DateTimeFormatter/ISO_LOCAL_DATE_TIME)})

(defn parsed-migrations-data [cfg]
  (let [all-migrations (migratus/all-migrations cfg)]
    (map parse-migration-applied-date all-migrations)))

(defn pending-migrations [cfg]
  (let [keep-pending-migs (fn [mig] (nil? (:applied mig)))]
    (filter keep-pending-migs (parsed-migrations-data cfg))))

(defn applied-migrations [cfg]
  (let [keep-applied-migs (fn [mig] (not= nil (:applied mig)))]
    (filter keep-applied-migs (parsed-migrations-data cfg))))

(defn col-width
  "Set column width for CLI table"
  [n]
  (apply str (repeat n "-")))

(defn table-line [n]
  (let [str (str "%-" n "s")]
    (core/format str, (col-width n))))

(defn format-mig-data [m]
  (let [{:keys [id name applied]} m
        applied? (if (nil? applied)
                   "pending"
                   applied)
        fmt-str "%1$-15s | %2$-22s | %3$-20s"]
    (println (core/format fmt-str, id, name, applied?))))

(defn format-pending-mig-data [m]
  (let [{:keys [id name]} m
        fmt-str "%1$-15s| %2$-22s%3$s"]
    (println (core/format fmt-str, id, name, ))))

(defn mig-print-fmt [data & format-opts]
  (let [pending? (:pending format-opts)]
    (if pending?
      (do (println (table-line 43))
          (println (core/format "%-15s%-24s",
                                 "MIGRATION-ID" "| NAME"))
          (println (table-line 41))
          (doseq [d data] (format-pending-mig-data d)))
      (do (println (table-line 67))
          (println (core/format "%-16s%-25s%-22s",
                                 "MIGRATION-ID" "| NAME" "| APPLIED"))
          (println (table-line 67))
          (doseq [d data] (format-mig-data d))))))

(defn cli-print-migs! [data f & format-opts]
  (case f
    "plain" (mig-print-fmt data format-opts)
    "edn" (prn data)
    "json" (println (json/write-str data))
    nil))

(defn list-pending-migrations [migs format]
  (cli-print-migs! migs format {:pending true}))

(defn run-list [cfg args]
  (let [{:keys [options arguments errors summary]} (parse-opts args list-cli-options :in-order true)
        {:keys [available pending applied]} options
        {f :format} options]
    (cond
      errors (error-msg errors)
      (seq arguments) (no-match-message args summary)
      applied (let [applied-migs (applied-migrations cfg)]
                (cli-print-migs! applied-migs f))
      ;; pending ones are listed by default as well
      (and available (not pending))
      (let [available-migs (parsed-migrations-data cfg)]
        (cli-print-migs! available-migs f))
      :else (let [pending-migs (pending-migrations cfg)]
              (list-pending-migrations pending-migs f)))))

(def ^:private status-date-format (DateTimeFormatter/ofPattern "uuuu-MM-dd HH:mm:ss"))

(defn format-status-line
  "One line about a migration, as returned by migratus.core/migration-status."
  [{:keys [id name applied status]}]
  ;; .19 cuts off the fractional seconds of a date that's a string
  (str/trimr (core/format "%-15s| %-20.19s| %-30s| %s"
                          id
                          (or (applied->str applied status-date-format) "")
                          (or name "")
                          (core/name status))))

(defn run-status
  "Displays all migrations, both those applied to the database and those in the
   migration directory, along with what's to be done about each."
  [cfg args]
  (let [{:keys [options arguments errors summary]} (parse-opts args status-cli-options)]
    (cond
      errors (error-msg errors)
      (seq arguments) (no-match-message args summary)
      :else
      (do (when (:show-config options)
            (println "Configuration:" (pr-str (censor-config cfg))))
          (println (core/format "%-15s| %-20s| %-30s| %s" "MIGRATION-ID" "APPLIED" "NAME" "STATUS"))
          (run! (comp println format-status-line) (migratus/migration-status cfg))))))

(defn simple-formatter
  "Clojure bridge for java.util.logging.SimpleFormatter.
   Can register a clojure fn as a logger formatter.

   * format-fn - clojure fn that receives the record to send to logging."
  (^SimpleFormatter [format-fn]
   (proxy [SimpleFormatter] []
     (format [record]
       (format-fn record)))))

(defn format-log-record
  "Format jul logger record."
  (^String [^LogRecord record]
   (let [fmt "%5$s%n"
         instant (.getInstant record)
         date (-> instant (.atZone ZoneOffset/UTC))
         level (.getLevel record)
         src (.getSourceClassName record)
         msg (.getMessage record)
         thr (.getThrown record)
         logger (.getLoggerName record)]
     (core/format fmt date src logger level msg thr))))

(defn verbose-log-level [v]
  (case v
    0  java.util.logging.Level/INFO  ;; :info
    1  java.util.logging.Level/FINE  ;; :debug
    java.util.logging.Level/FINEST)) ;; :trace

(defn set-logger-format
  "Configure JUL logger to use a custom log formatter.

   * formatter - instance of java.util.logging.Formatter"
  ([verbosity]
   (set-logger-format verbosity (simple-formatter format-log-record)))
  ([verbosity ^Formatter formatter]
   (let [main-logger (doto (Logger/getLogger "")
                       (.setUseParentHandlers false)
                       (.setLevel (verbose-log-level verbosity)))
         handler (doto (ConsoleHandler.)
                   (.setFormatter formatter)
                   (.setLevel (verbose-log-level verbosity)))
         handlers (.getHandlers main-logger)]
     (doseq [h handlers]
       (.removeHandler main-logger h))
     (.addHandler main-logger handler))))

(defn- merge-config
  "Merges maps at all levels. The value from the last map wins otherwise."
  [& configs]
  (apply merge-with
         (fn [a b] (if (and (map? a) (map? b)) (merge-config a b) b))
         configs))

(defn env->config!
  "Reads configuration from these environment variables, all of them optional:

   - MIGRATUS_CONFIG - the configuration as an EDN map
   - MIGRATUS_STORE - :store, without the colon
   - MIGRATUS_MIGRATION_DIR - :migration-dir
   - MIGRATUS_DB_SPEC - :db as an EDN map
   - MIGRATUS_TABLE_NAME - :migration-table-name
   - MIGRATUS_INIT_IN_TRANSACTION - :init-in-transaction?, true or false

   The other variables take precedence over MIGRATUS_CONFIG."
  ([]
   (env->config! (System/getenv)))
  ([env]
   (let [config              (get env "MIGRATUS_CONFIG")
         store               (get env "MIGRATUS_STORE")
         migration-dir       (get env "MIGRATUS_MIGRATION_DIR")
         table               (get env "MIGRATUS_TABLE_NAME")
         init-in-transaction (get env "MIGRATUS_INIT_IN_TRANSACTION")
         db                  (get env "MIGRATUS_DB_SPEC")]
     (cond-> (if config (edn/read-string config) {})
       store (assoc :store (keyword store))
       migration-dir (assoc :migration-dir migration-dir)
       table (assoc :migration-table-name table)
       init-in-transaction (assoc :init-in-transaction? (Boolean/parseBoolean init-in-transaction))
       db (assoc :db (edn/read-string db))))))

(defn file->config!
  "Reads the configuration file as EDN."
  [config-file]
  (edn/read-string (slurp (io/file config-file))))

(defn load-config!
  "Merges the configuration from these sources, the later ones taking precedence:

   - config-file, or migratus.edn if that exists
   - environment variables, see env->config!
   - config, an EDN map. If it's anything else it's taken for the name of the
     configuration file."
  ([config]
   (load-config! nil config))
  ([config-file config]
   (let [inline?     (some-> config str/triml (str/starts-with? "{"))
         config-file (or config-file (when-not inline? config))]
     (merge-config (cond
                     config-file (file->config! config-file)
                     (.exists (io/file default-config-file)) (file->config! default-config-file))
                   (env->config!)
                   (when inline? (edn/read-string config))))))

(defn config-errors
  "Returns the reasons for which migratus can't use the configuration, if any."
  [{:keys [store db]}]
  (cond
    (nil? store) ["Missing :store option"]
    (not (keyword? store)) ["Value of :store should be a keyword"]
    (not= :database store) nil
    (nil? db) ["Missing :db option for :database store"]
    (not (map? db)) ["Value of :db should be a map"]))

(defn- assert-valid-config [cfg]
  (when-let [errors (config-errors cfg)]
    (throw (ex-info (str "Invalid configuration: " (str/join ", " errors)
                         ". It can be specified with --config, environment variables or a "
                         default-config-file " file.")
                    {:errors errors}))))

(defn create
  "Creates the files for a migration and prints their names."
  [cfg args]
  (let [{:keys [arguments errors]} (parse-opts args help-cli-options)
        [name & more] arguments]
    (cond
      errors (error-msg errors)
      (or (str/blank? name) more)
      (error-msg ["To create a migration you must provide its name: create <name>"])
      :else
      (doseq [file (migratus/create cfg name)]
        (println "Created migration" file)))))

(defn- parse-id [s]
  (try
    (parse-long s)
    (catch NumberFormatException _
      nil)))

(defn- unknown-ids
  "Of the ids, those that aren't of any migration in the migration directory."
  [cfg ids]
  (remove (set (map proto/id (mig/list-migrations cfg))) ids))

(defn- run-with-ids [f action cfg args]
  (let [{:keys [arguments errors]} (parse-opts args help-cli-options)
        invalid (remove parse-id arguments)
        ids     (keep parse-id arguments)]
    (cond
      errors (error-msg errors)
      (empty? arguments)
      (error-msg [(str "To run action " action " you must provide a migration-id as a parameter: "
                       action " <migration-id>")])
      (seq invalid)
      (error-msg [(str "Invalid migration-id: " (str/join ", " invalid))])
      :else
      (if-let [unknown (seq (unknown-ids cfg ids))]
        (error-msg [(str "No migration with id " (str/join ", " unknown) " in "
                         (utils/get-migration-dir cfg))])
        (apply f cfg ids)))))

(defn up [cfg args]
  (run-with-ids migratus/up "up" cfg args))

(defn down [cfg args]
  (run-with-ids migratus/down "down" cfg args))

(defn- run-without-args [f cfg args]
  (let [{:keys [arguments errors summary]} (parse-opts args help-cli-options)]
    (cond
      errors (error-msg errors)
      (seq arguments) (no-match-message args summary)
      :else (f cfg))))

(defn- exit [code]
  (System/exit code))

(defn- jul-available?
  "Jolt has no java.util.logging. What's logged there is up to its own backend."
  []
  (try
    (Class/forName "java.util.logging.Logger")
    true
    (catch ClassNotFoundException _
      false)))

(def ^:private actions
  "Of those that need a complete configuration, the function to run."
  {"init"     (fn [cfg args] (run-without-args migratus/init cfg args))
   "status"   run-status
   "migrate"  run-migrate
   "rollback" run-rollback
   "reset"    (fn [cfg args] (run-without-args migratus/reset cfg args))
   "up"       up
   "down"     down
   "list"     run-list})

(def ^:private action-options
  {"status"   status-cli-options
   "migrate"  migrate-cli-options
   "rollback" rollback-cli-options
   "list"     list-cli-options})

(defn- run-action
  "Runs what's asked for by the command line arguments. Returns ::invalid if
   there's something wrong with those, or else what the action returns."
  [args]
  (let [{:keys [options arguments errors summary]} (parse-opts args global-cli-options :in-order true)
        [action & action-args] arguments
        action      (some-> action str/lower-case)
        load-config #(load-config! (:config-file options) (:config options))]
    (when (jul-available?)
      (set-logger-format (:verbosity options)))
    (cond
      errors
      (error-msg errors)

      (:help options)
      (println (usage summary))

      (nil? action)
      (error-msg ["No action supplied" "" (usage summary)])

      ;; checked before running anything, so that the action doesn't have to
      (some #{"-h" "--help"} action-args)
      (println (usage (if-let [cli-options (action-options action)]
                        (:summary (parse-opts [] cli-options))
                        summary)))

      (= "create" action)
      (create (load-config) action-args)

      (contains? actions action)
      (let [cfg (load-config)]
        (assert-valid-config cfg)
        ((actions action) cfg action-args))

      :else
      (no-match-message arguments summary))))

(defn -main
  "Exits with 1 if the arguments are invalid, or if a migration failed or the
   init script is missing."
  [& args]
  (when (contains? #{::invalid :failure} (run-action args))
    (exit 1)))
