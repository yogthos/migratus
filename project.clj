(defproject migratus "1.6.9"
  :description "MIGRATE ALL THE THINGS!"
  :url "http://github.com/yogthos/migratus"
  :license {:name "Apache License, Version 2.0"
            :url "http://www.apache.org/licenses/LICENSE-2.0.html"
            :distribution :repo}
  :aliases {"test!" ["do" "clean," "test"]}
  :dependencies [[com.github.seancorfield/next.jdbc "1.3.955"]
                 [org.clojure/clojure "1.10.1"]
                 [org.clojure/tools.logging "1.1.0"]
                 [org.clojure/tools.cli "1.0.219"]
                 [org.clojure/data.json "2.5.0"]]
  :profiles {:dev {:dependencies [[jar-migrations "1.0.0"]
                                  [ch.qos.logback/logback-classic "1.2.3"]
                                  [clj-test-containers/clj-test-containers "0.7.1"]
                                  [clj-commons/clj-yaml "1.0.29"]
                                  [com.h2database/h2 "2.1.214"]
                                  [hikari-cp/hikari-cp "2.13.0"]
                                  [org.clojure/tools.trace "0.7.11"]
                                  [org.postgresql/postgresql "42.2.5"]]
                   ;; testcontainers' docker-java defaults to API 1.32, rejected by
                   ;; modern Docker daemons (min 1.40); force a supported version.
                   :jvm-opts ["-Dapi.version=1.41"]}})
