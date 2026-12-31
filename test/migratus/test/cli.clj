(ns migratus.test.cli
  (:require
    [clojure.test :refer [deftest is]]
    [migratus.cli :as cli]
    [migratus.core :as core])
  (:import
    java.io.StringWriter))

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
