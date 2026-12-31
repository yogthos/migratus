(ns migratus.utils
  (:require
    [clojure.string :as str]
    [clojure.java.io :as io])
  (:import
    java.io.File
    [java.time Instant LocalDateTime ZoneOffset]
    [java.time.format DateTimeFormatter DateTimeParseException ResolverStyle]
    java.util.jar.JarFile
    [java.util Map]
    [java.util.zip CRC32]
    [java.net URL URLDecoder URI]
    [java.nio.file FileSystem FileSystems FileSystemNotFoundException FileSystemAlreadyExistsException]))

(def default-migration-parent "resources/")
(def default-migration-dir "migrations")
(def default-init-script-name "init.sql")

(def ^:dynamic *clock*
  "Source of the current Instant. Dynamically bindable for tests."
  #(Instant/now))

(defn now
  "Returns the current Instant from the clock."
  []
  (*clock*))

(def ^DateTimeFormatter timestamp-formatter
  (-> (DateTimeFormatter/ofPattern "uuuuMMddHHmmss")
      (.withResolverStyle ResolverStyle/STRICT)))

(defn format-timestamp
  "Formats an Instant as a fourteen-digit UTC migration timestamp."
  [^Instant instant]
  (.format timestamp-formatter (LocalDateTime/ofInstant instant ZoneOffset/UTC)))

(defn parse-timestamp
  "Parses a fourteen-digit UTC migration timestamp into an Instant.
  Returns nil when value is not a valid fourteen-digit timestamp."
  [value]
  (let [s (str value)]
    (when (re-matches #"\d{14}" s)
      (try
        (.toInstant (LocalDateTime/parse s timestamp-formatter) ZoneOffset/UTC)
        (catch DateTimeParseException _ nil)))))

(defn valid-timestamp?
  "Returns true when value is a valid fourteen-digit UTC migration timestamp."
  [value]
  (some? (parse-timestamp value)))

(defn timestamp
  "Returns the current time as a fourteen-digit UTC migration timestamp."
  []
  (format-timestamp (now)))

(defn crc32 [^String s]
  (let [crc (CRC32.)
        bytes (.getBytes s "UTF-8")]
    (.update crc bytes)
    (.getValue crc)))

(defn get-parent-migration-dir
  "Gets the :parent-migration-dir from config, or default if missing."
  [config]
  (get config :parent-migration-dir default-migration-parent))

(defn get-migration-dir
  "Gets the :migration-dir from config, or default if missing."
  [config]
  (get config :migration-dir default-migration-dir))

(defn get-init-script
  "Gets the :init-script from config, or default if missing."
  [config]
  (get config :init-script default-init-script-name))

(defn get-exclude-scripts
  "Returns a set of script name globs to exclude when finding migrations"
  [config]
  (into #{(get-init-script config)}
        (get config :exclude-scripts)))

(defn resolve-uri
  ^URI [^JarFile migration-dir]
  (URI. (str "jar:" (-> migration-dir .getName io/file .getAbsoluteFile .toURI))))

(defn get-file-system
  [uri]
  (let [get-fs (fn []
                 (try
                   (FileSystems/getFileSystem uri)
                   (catch FileSystemNotFoundException _
                     (FileSystems/newFileSystem uri ^Map {}))))]
    (or
      (try (get-fs)
        (catch FileSystemAlreadyExistsException _ nil))
      (get-fs))))

(defn normalize-path
  "Replace backslashes with forwardslashes"
  [^String s]
  (str/replace s "\\" "/"))

(defn script-excluded?
  "Returns true if the script should be excluded according
  to the collection of globs in exclude-scripts. The script may be a path
  relative to the migration directory; globs are matched against both that
  relative path and the script's basename."
  [script migration-dir exclude-scripts]
  (when (seq exclude-scripts)
    (let [^FileSystem fs (if (instance? File migration-dir)
                           (.getFileSystem (.toPath ^File migration-dir))
                           (get-file-system (resolve-uri migration-dir)))
          normalized (normalize-path (str script))
          file-name (last (str/split normalized #"/"))
          paths (distinct
                  [(.getPath fs normalized (make-array String 0))
                   (.getPath fs file-name (make-array String 0))])]
      (some (fn [pattern]
              (let [matcher (.getPathMatcher fs (str "glob:" pattern))]
                (some #(.matches matcher %) paths)))
            exclude-scripts))))

(defn ensure-trailing-slash
  "Put a trailing slash on the dirname if not present"
  [dir]
  (if (not= (last dir) \/)
    (str dir "/")
    dir))

(defn jar-name
  ^String [^String s]
  (some-> s
          (str/replace "+" "%2B")
          (URLDecoder/decode "UTF-8")
          (.split "!/")
          ^String (first)
          (.replaceFirst "file:" "")))

(defn jar-file [^URL url]
  (some-> url
          (.getFile)
          (jar-name)
          (JarFile.)))

(defn- classpath-migration-dir
  [^ClassLoader class-loader ^String dir]
  (when-let [^URL url (.getResource class-loader dir)]
    (if (= "jar" (.getProtocol url))
      (jar-file url)
      (File. (URLDecoder/decode (.getFile url) "UTF-8")))))

(defn migration-dir-in
  "The file for dir in parent-dir, or for dir itself if that's an absolute path."
  ^File [parent-dir dir]
  (let [migration-dir (io/file dir)]
    (if (.isAbsolute migration-dir)
      migration-dir
      (io/file parent-dir migration-dir))))

(defn- existing-migration-dir [parent-dir dir]
  (let [migration-dir (migration-dir-in parent-dir dir)]
    (cond
      (.exists migration-dir)
      migration-dir

      ;; there's nowhere else to look for it
      (.isAbsolute (io/file dir))
      (throw (IllegalStateException. (str "Could not find migrations dir " dir))))))

(defn find-migration-dir
  "Finds the given directory on the classpath. For backward
  compatibility, tries the System ClassLoader first, but falls back to
  using the Context ClassLoader like Clojure's compiler.
  If classloaders return nothing try to find it on a filesystem.
  When explicit-parent? is true, parent-dir/dir is checked before the
  classpath. Throws if dir is an absolute path that doesn't exist."
  ([^String dir]
   (or (find-migration-dir (ClassLoader/getSystemClassLoader) default-migration-parent dir)
       (-> (Thread/currentThread)
           (.getContextClassLoader)
           (find-migration-dir default-migration-parent dir))))
  ([^ClassLoader class-loader ^String parent-dir ^String dir]
   (find-migration-dir class-loader parent-dir dir false))
  ([^ClassLoader class-loader ^String parent-dir ^String dir explicit-parent?]
   (if explicit-parent?
     (or (existing-migration-dir parent-dir dir)
         (classpath-migration-dir class-loader dir)
         (let [no-implicit-parent-dir (io/file dir)]
           (when (.exists no-implicit-parent-dir)
             no-implicit-parent-dir)))
     (or (classpath-migration-dir class-loader dir)
         (existing-migration-dir parent-dir dir)
         (let [no-implicit-parent-dir (io/file dir)]
           (when (.exists no-implicit-parent-dir)
             no-implicit-parent-dir))))))

(defn find-migration-dir-for-config
  "Resolves the migration directory for config, honoring an explicit
  :parent-migration-dir before the classpath. Returns a File or JarFile,
  or nil when the directory cannot be found."
  [config]
  (let [dir      (ensure-trailing-slash (get-migration-dir config))
        parent   (get-parent-migration-dir config)
        explicit? (some? (:parent-migration-dir config))]
    (or (find-migration-dir (ClassLoader/getSystemClassLoader) parent dir explicit?)
        (find-migration-dir (.getContextClassLoader (Thread/currentThread))
                            parent dir explicit?))))

(defn deep-merge
  "Merge keys at all nested levels of the maps."
  [& maps]
  (apply merge-with deep-merge maps))

(defn recursive-delete
  "Delete a file, including all children if it's a directory"
  [^File f]
  (when (.exists f)
    (if (.isDirectory f)
      (doseq [child (.listFiles f)]
        (recursive-delete child))
      (.delete f))))

(defmulti censor-password class)

(defmethod censor-password String [uri]
  (if (empty? uri)
    ""
    "uri-censored"))

(defmethod censor-password :default
  [{:keys [password connection-uri jdbcUrl] :as db-spec}]
  (let [password-map
        (if (empty? password)
          nil
          ;; Show only first character of password if given db-spec has password
          {:password
           (str (subs password 0 (min 1 (count password)))
                "<censored>")})
        uri-map
        (if (empty? connection-uri)
          nil
          ;; Censor entire uri instead of trying to parse out and replace only a possible password parameter
          {:connection-uri "uri-censored"})
        jdbc-url-map
        (when-not (empty? jdbcUrl)
          {:jdbcUrl "uri-censored"})]
    (merge db-spec password-map uri-map jdbc-url-map)))
