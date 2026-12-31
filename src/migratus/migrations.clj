(ns migratus.migrations
  "Handles migrations stored on the filesystem or in a jar, as files."
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.tools.logging :as log]
    migratus.migration.edn
    migratus.migration.sql
    [migratus.properties :as props]
    [migratus.protocols :as proto]
    [migratus.utils :as utils])
  (:import
    [java.io File StringWriter]
    java.time.Instant
    [java.util.jar JarEntry JarFile]
    java.util.regex.Pattern))

(defn ->kebab-case
  "Converts a string to kebab case:

   - CamelCase to camel-case
   - each run of whitespace to a single dash
   - underscores to dashes
   - upper case to lower case"
  [s]
  (-> (reduce
        (fn [s c]
          (if (and
                (not-empty s)
                (Character/isLowerCase (char (last s)))
                (Character/isUpperCase (char c)))
            (str s "-" c)
            (str s c)))
        "" s)
      (str/replace #"[\s]+" "-")
      (.replaceAll "_" "-")
      (.toLowerCase)))

(defn parse-migration-id [id]
  (try
    (Long/parseLong id)
    (catch Exception e
      (log/error e (str "failed to parse migration id: " id)))))

(def migration-file-pattern #"^(\d+)-([^\.]+)((?:\.[^\.]+)+)$")

(defn valid-extension?
  "Returns true if file-name extension matches one of the file extensions supported
   by all migration protocols/multimethods implemented"
  [file-name]
  (-> (->> (proto/get-all-supported-extensions)
           (interpose "|")
           (apply str)
           (format "^.*?\\.(%s)$"))
      re-pattern
      (re-matches file-name)
      boolean))

(defn parse-name [file-name]
  (when (valid-extension? file-name)
    (let [[id name ext] (next (re-matches migration-file-pattern file-name))
          migration-type (remove empty? (some-> ext (str/split #"\.")))]
      (when (and id name (< 0 (count migration-type) 3))
        [id name migration-type]))))

(defn warn-on-invalid-migration [file-name]
  (log/warn (str "skipping: '" file-name "'")
            "migrations must match pattern:"
            (str migration-file-pattern)))

(defn migration-map
  [[id mig-name exts] content properties]
  (let [content  (if properties
                   (props/inject-properties properties content)
                   content)
        mig-type (keyword (last exts))
        payload  (if (= 1 (count exts))
                   content
                   {(keyword (first exts)) content})]
    {id {mig-name {mig-type payload}}}))

(defn- relative-file-path
  [^File root ^File f]
  (utils/normalize-path
    (str (.relativize (.toPath (.getAbsoluteFile root))
                      (.toPath (.getAbsoluteFile f))))))

(defn find-migration-files
  "Finds the migration files in migration-dir, a File, other than those that match
   a glob in exclude-scripts. Returns a seq of maps, one for each file, that can
   be merged into one of all migrations:

   {<migration id> {<migration name> {:sql {:up <contents>}}}}"
  [migration-dir exclude-scripts properties]
  (log/debug "Looking for migrations in" migration-dir)
  (->> (for [f (filter (fn [^File f] (.isFile f))
                       (file-seq migration-dir))
             :let [file-name (.getName ^File f)
                   relative-path (relative-file-path migration-dir f)]
             :when (not (utils/script-excluded? relative-path migration-dir exclude-scripts))]
         (if-let [mig (parse-name file-name)]
           (migration-map mig (slurp f) properties)
           (warn-on-invalid-migration file-name)))
       (remove nil?)))


(defn find-migration-resources
  "Like find-migration-files, for the migrations under dir in a JarFile."
  [dir jar exclude-scripts properties]
  (log/debug "Looking for migrations in" dir jar)
  (->> (for [entry (enumeration-seq (.entries ^JarFile jar))
             :when (.matches (.getName ^JarEntry entry)
                             (str "^" (Pattern/quote dir) ".+"))
             :let [entry-name       (subs (.getName ^JarEntry entry) (count dir))
                   relative-path    (utils/normalize-path entry-name)
                   last-slash-index (str/last-index-of entry-name "/")
                   file-name        (subs entry-name (if-not last-slash-index 0
                                                                              (+ 1 last-slash-index)))]
             :when (not (utils/script-excluded? relative-path jar exclude-scripts))]
         (if-let [mig (parse-name file-name)]
           (let [w (StringWriter.)]
             (io/copy (.getInputStream ^JarFile jar entry) w)
             (migration-map mig (.toString w) properties))
           (warn-on-invalid-migration file-name)))
       (remove nil?)))

(defn- read-migrations-from-location [migration-dir dir exclude-scripts properties]
  (cond
    ;; not an error, there may not be any migrations yet
    (nil? migration-dir)
    (log/warn "could not find migration directory" (str "'" dir "'"))

    (instance? File migration-dir)
    (find-migration-files migration-dir exclude-scripts properties)

    :else
    (find-migration-resources dir migration-dir exclude-scripts properties)))

(defn read-migrations
  ([dir exclude-scripts properties]
   (read-migrations-from-location (utils/find-migration-dir dir)
                                  dir exclude-scripts properties))
  ([dir exclude-scripts properties config]
   (read-migrations-from-location (utils/find-migration-dir-for-config
                                    (assoc config :migration-dir dir))
                                  dir exclude-scripts properties)))

(defn find-migrations*
  ([dir exclude-scripts properties]
   (->> (read-migrations (utils/ensure-trailing-slash dir) exclude-scripts properties)
        (apply utils/deep-merge)))
  ([dir exclude-scripts properties config]
   (->> (read-migrations (utils/ensure-trailing-slash dir) exclude-scripts properties config)
        (apply utils/deep-merge))))

(defn find-migrations
  ([dir exclude-scripts properties]
   (let [dirs (if (string? dir) [dir] dir)
         fm (fn [d] (find-migrations* d exclude-scripts properties))]
     (into {} (map fm) dirs)))
  ([dir exclude-scripts properties config]
   (let [dirs (if (string? dir) [dir] dir)
         fm (fn [d] (find-migrations* d exclude-scripts properties
                                      (assoc config :migration-dir d)))]
     (into {} (map fm) dirs))))

(defn find-or-create-migration-dir
  "Returns the migration directory. Creates it, along with its parents, if it
   does not exist."
  ([dir] (find-or-create-migration-dir utils/default-migration-parent dir false))
  ([parent-dir dir]
   (find-or-create-migration-dir parent-dir dir
                                 (not= parent-dir utils/default-migration-parent)))
  ([parent-dir dir explicit-parent?]
   (if-let [migration-dir (when-not (or explicit-parent? (.isAbsolute (io/file dir)))
                            (or (utils/find-migration-dir
                                  (ClassLoader/getSystemClassLoader) parent-dir dir)
                                (utils/find-migration-dir
                                  (.getContextClassLoader (Thread/currentThread)) parent-dir dir)))]
     migration-dir

     ;; Couldn't find the migration dir, or it has to be in parent-dir: create
     ;; it there unless it exists
     (let [new-migration-dir (utils/migration-dir-in parent-dir dir)]
       (io/make-parents new-migration-dir ".")
       new-migration-dir))))

(defn make-migration
  "Constructs a Migration instance from the merged migration file maps collected
  by find-migrations. Expected structure for `mig` is:
  {`migration-name` {`migration-type` payload}} where the structure of `payload`
  is specific to the migration type."
  [config id mig]
  (if-let [id (parse-migration-id id)]
    (if (= 1 (count mig))
      (let [[mig-name mig'] (first mig)]
        (if (= 1 (count mig'))
          (let [[mig-type payload] (first mig')]
            (proto/make-migration* mig-type id mig-name payload config))
          (throw (Exception.
                   (format
                     "Multiple migration types specified for migration %d %s"
                     id (pr-str (map name (keys mig'))))))))
      (throw (Exception. (format "Multiple migrations with id %d %s"
                                 id (pr-str (keys mig))))))
    (throw (Exception. (str "Invalid migration id: " id)))))

(defn list-migrations
  "Finds all migrations and returns a seq of Migration instances."
  [config]
  (doall
    (for [[id mig] (find-migrations (utils/get-migration-dir config)
                                    (utils/get-exclude-scripts config)
                                    (props/load-properties config)
                                    config)]
      (make-migration config id mig))))

(defn- validate-create-options!
  [opts]
  (when-not (map? opts)
    (throw (IllegalArgumentException.
             (str "Migration create options must be a map, got " (pr-str opts)))))
  (let [unknown (remove #{:timestamp :future-days} (keys opts))]
    (when (seq unknown)
      (throw (IllegalArgumentException.
               (str "Unknown migration create options: " (pr-str (vec unknown))))))))

(defn- timestamp-from-option [value]
  (cond
    (and (instance? Instant value)
         (utils/valid-timestamp? (utils/format-timestamp value)))
    (utils/format-timestamp value)

    (and (or (string? value) (integer? value))
         (utils/valid-timestamp? (str value)))
    (str value)

    :else
    (throw (IllegalArgumentException.
             (str "Invalid migration timestamp: " (pr-str value))))))

(def ^:private max-future-days
  "A thousand years. A timestamp past the year 9999 has more than fourteen digits."
  365000)

(defn- create-timestamp [opts]
  (validate-create-options! opts)
  (let [days (:future-days opts)
        timestamp (:timestamp opts)]
    (when (and (some? days) (some? timestamp))
      (throw (IllegalArgumentException.
               "Specify either :timestamp or :future-days, not both")))
    (cond
      (some? days)
      (do
        (when-not (and (integer? days) (<= 0 days max-future-days))
          (throw (IllegalArgumentException.
                   (str "Invalid :future-days: " (pr-str days)))))
        (utils/format-timestamp
          (.plusSeconds (utils/now) (* (long days) 24 60 60))))

      (some? timestamp)
      (timestamp-from-option timestamp)

      :else
      (utils/timestamp))))

(defn create
  "Creates the files for a new migration in the migration directory, which is
   created as well if it does not exist. Returns the names of the files.
   See migratus.core/create for opts."
  ([config name migration-type]
   (create config name migration-type {}))
  ([config name migration-type opts]
   (let [stamp         (create-timestamp (or opts {}))
         migration-dir (find-or-create-migration-dir
                         (utils/get-parent-migration-dir config)
                         (utils/get-migration-dir config)
                         (some? (:parent-migration-dir config)))
         migration-name (->kebab-case (str stamp "-" name))]
     (doall
      (for [mig-file (proto/migration-files* migration-type migration-name)]
        (let [file (io/file migration-dir mig-file)]
          (.createNewFile file)
          (.getName file)))))))

(defn create-squash [config id name migration-type ups downs]
  (let [migration-dir  (find-or-create-migration-dir
                        (utils/get-parent-migration-dir config)
                        (utils/get-migration-dir config)
                        (some? (:parent-migration-dir config)))
        migration-name (->kebab-case (str id "-" name))]
    (proto/squash-migration-files* migration-type migration-dir migration-name ups downs)))

(defn- delete-migration-files
  "Deletes the files for which (delete? id name) returns true."
  [config delete?]
  (when-let [migration-dir (utils/find-migration-dir-for-config config)]
    (when (instance? File migration-dir)
      (doseq [^File f (file-seq migration-dir)
              :let [[_ id mig-name] (re-matches migration-file-pattern (.getName f))]
              :when (and id (delete? (parse-migration-id id) mig-name))]
        (.delete f)))))

(defn destroy
  "Deletes the files, both up and down, of the migrations with the given name."
  [config name]
  (let [names (hash-set name (->kebab-case name))]
    (delete-migration-files config (fn [_id mig-name] (contains? names mig-name)))))

(defn destroy-ids
  "Deletes the files of the migrations with the given ids. Unlike an id, a name
   can be shared by several migrations."
  [config ids]
  (let [ids (set ids)]
    (delete-migration-files config (fn [id _mig-name] (contains? ids id)))))
