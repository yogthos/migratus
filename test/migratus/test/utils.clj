(ns migratus.test.utils
  (:require [clojure.java.io :as io]
            [clojure.test :refer :all]
            [migratus.utils :refer :all])
  (:import [java.nio.file FileSystemAlreadyExistsException FileSystems]
           [java.util.jar JarFile]))

(deftest test-censor-password
  (is (= nil (censor-password nil)))
  (is (= "" (censor-password "")))
  (is (= {:password nil} (censor-password {:password nil})))
  (is (= {:password "1<censored>" :user "user"}
         (censor-password {:password "1234" :user "user"})))
  (is (= "uri-censored"
         (censor-password
           "jdbc:postgresql://fake.example.org/my_dev?user=my_user&password=thisIsNot123ARealPass")))
  (is (= {:connection-uri "uri-censored"}
         (censor-password {:connection-uri "jdbc:postgresql://fake.example.org/my_dev?user=my_user&password=thisIsNot123ARealPass"})))
  (is (= {:connection-uri "uri-censored" :password "1<censored>" :user "user"}
         (censor-password {:password "1234" :user "user"
                           :connection-uri "jdbc:postgresql://fake.example.org/my_dev?user=my_user&password=thisIsNot123ARealPass"}))))

(deftest test-censor-jdbc-url
  (is (= {:jdbcUrl "uri-censored" :password "1<censored>" :user "user"}
         (censor-password {:password "1234" :user "user"
                           :jdbcUrl "jdbc:postgresql://fake.example.org/my_dev?user=my_user&password=thisIsNot123ARealPass"}))))

(deftest test-find-migration-dir
  (let [expected (.getAbsoluteFile (io/file "test/migrations"))]
    (testing "returns nil for a relative path that does not exist"
      (is (nil? (find-migration-dir "migration-dir-does-not-exist"))))
    (testing "finds a directory on the classpath"
      (is (= expected (.getAbsoluteFile ^java.io.File (find-migration-dir "migrations")))))
    (testing "finds a directory relative to the working directory"
      (is (= expected (.getAbsoluteFile ^java.io.File (find-migration-dir "test/migrations")))))
    (testing "finds a directory by its absolute path"
      (is (= expected (find-migration-dir (str expected))))
      (is (= expected (find-migration-dir-for-config {:migration-dir (str expected)
                                                      :parent-migration-dir "test"})
             (.getAbsoluteFile (io/file (str expected "/"))))))
    (testing "throws for an absolute path that does not exist"
      (is (thrown? IllegalStateException
                   (find-migration-dir (str expected "-does-not-exist")))))))

(deftest test-jar-name
  (is (nil? (jar-name nil)))
  (testing "handles file prefix"
    (is (= "///tmp/default/clojure-1.10.1.jar"
           (jar-name "file:///tmp/default/clojure-1.10.1.jar"))))
  (testing "handles '+' in paths"
    (is (= "/tmp/default+uberjar/foo.jar"
           (jar-name "/tmp/default+uberjar/foo.jar")))))

(deftest test-script-excluded-jar-race-condition
  (testing "script-excluded? doesn't throw FileSystemAlreadyExistsException when called concurrently"
    (let [jar-path (.getAbsolutePath (io/file "test/migrations-jar/migrations.jar"))
          threads 10
          attempts 10
          errors (atom [])]
      (dotimes [_ attempts]
        (let [jar (JarFile. jar-path)
              uri (resolve-uri jar)
              _ (try (.close (FileSystems/getFileSystem uri))
                  (catch Exception _))]
          (->> (mapv
                 (fn [_]
                   (future
                     (try
                       (script-excluded? "test.sql" jar #{"*.clj"})
                       (catch FileSystemAlreadyExistsException e
                         (swap! errors conj e)))))
                 (range threads))
            (mapv #(deref % 500 nil)))))
      (is (zero? (count @errors))))))

(deftest test-script-excluded-relative-paths-and-basenames
  (let [dir (io/file "target" (str "utils-exclude-" (System/nanoTime)))]
    (.mkdirs (io/file dir "sub"))
    (try
      (is (script-excluded? "sub/ignored.sql" dir #{"sub/*.sql"}))
      (is (script-excluded? "sub/ignored.sql" dir #{"ignored.sql"}))
      (is (not (script-excluded? "sub/kept.sql" dir #{"sub/ignored.sql"})))
      (finally
        (recursive-delete dir)))))

(deftest test-timestamp-format-and-parse
  (is (= "20990101010203"
         (format-timestamp (java.time.Instant/parse "2099-01-01T01:02:03Z"))))
  (is (= "20990101010203" (format-timestamp (parse-timestamp "20990101010203"))))
  (is (nil? (parse-timestamp "2099010100000")))
  (is (nil? (parse-timestamp "20200101999999")))
  (is (nil? (parse-timestamp "2099-01-01"))))
