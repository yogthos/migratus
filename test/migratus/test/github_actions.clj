(ns migratus.test.github-actions
  "Structural checks on the GitHub Actions workflow so the CI contract
   (runs on every commit, same Clojure/JDK matrix CircleCI used, Docker for
   testcontainers) is enforced by a test rather than by eyeballing YAML."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [clj-yaml.core :as yaml])
  (:import (java.io File)))

(def ^:private workflow-path
  (str (System/getProperty "user.dir") "/.github/workflows/test.yml"))

(def ^:private workflow
  (delay (yaml/parse-string (slurp workflow-path))))

(use-fixtures :once
  (fn [f]
    (is (.exists (File. workflow-path)) (str "workflow file missing: " workflow-path))
    (f)))

(deftest runs-on-every-commit-and-pr
  ;; YAML 1.1 reads the bare key `on` as the boolean true, so that is the
  ;; key clj-yaml files the trigger map under.
  (let [on (get @workflow true)]
    (testing "triggers"
      (is (contains? on :push) "no :push trigger")
      (is (contains? on :pull_request) "no :pull_request trigger"))
    (testing "push is not restricted to specific branches"
      (is (nil? (get-in on [:push :branches])))))
  (is (= "ubuntu-latest" (get-in @workflow [:jobs :test :runs-on]))
      "expected ubuntu-latest"))

(deftest matches-circleci-matrix
  (let [matrix (get-in @workflow [:jobs :test :strategy :matrix :include])]
    (is (= [["1.10" "8"] ["1.11" "8"] ["1.11" "11"] ["1.11" "17"]]
           (mapv (juxt :clojure :java) matrix)))))

(deftest uses-temurin-jdk-per-matrix-leg
  (let [with (->> (get-in @workflow [:jobs :test :steps])
                  (filter #(str/starts-with? (str (:uses %)) "actions/setup-java@"))
                  first
                  :with)]
    (is (= "temurin" (:distribution with)))
    (is (= "${{ matrix.java }}" (:java-version with)))))

(deftest checks-out-and-caches-deps
  (let [steps (get-in @workflow [:jobs :test :steps])
        uses  (keep :uses steps)]
    (is (some #(str/starts-with? % "actions/checkout@") uses))
    (is (some #(str/starts-with? % "actions/cache@") uses)
        "no dependency cache")
    (is (some #(str/includes? (str (:path %)) ".m2") (keep :with steps))
        "cache does not include ~/.m2")))

(deftest runs-kaocha-in-docker-enabled-runner
  (let [steps   (get-in @workflow [:jobs :test :steps])
        run-cmd (->> steps (filter :run) (map :run) (map str) (clojure.string/join "\n"))]
    (is (str/includes? run-cmd "bin/kaocha"))
    (is (not (str/includes? (str/lower-case run-cmd) "lein test"))
        "kaocha, not lein, is the CI runner")))

(deftest clojure-version-alias-is-threaded-through-kaocha-wrapper
  ;; `bin/kaocha` forwards "$@" straight to kaocha, so an alias on its
  ;; command line would be read as a test-suite name. The alias must reach
  ;; the wrapper only via the CLJ_CONFIG_ALIAS env var, which it splices
  ;; into -M:test-runner:dev.
  (let [run-cmd (->> (get-in @workflow [:jobs :test :steps])
                     (filter #(str/includes? (str (:run %)) "bin/kaocha"))
                     first :run str)]
    (is (not (re-find #"CLJ_CONFIG_ALIAS" run-cmd))
        "alias must not be referenced on the kaocha command line")
    (is (not (re-find #":clojure1\.1[01]" run-cmd))
        "alias must not appear as a kaocha positional arg"))
  (is (string? (get-in @workflow [:jobs :test :env :CLJ_CONFIG_ALIAS]))
      "alias must be exported as a job-level env var")
  (let [kaocha (slurp "bin/kaocha")]
    (is (re-find #"-M:test-runner:dev\$\{CLJ_CONFIG_ALIAS" kaocha)
        "bin/kaocha must splice CLJ_CONFIG_ALIAS into the -M alias list")))

(deftest every-matrix-leg-pins-clojure-explicitly
  ;; deps.edn has no top-level org.clojure/clojure dep, so a leg with no
  ;; alias would ride whatever Clojure the CLI image happens to ship. Both
  ;; versions must resolve to an explicit :clojure1.1x alias.
  (let [alias-expr (str (get-in @workflow [:jobs :test :env :CLJ_CONFIG_ALIAS]))]
    (is (str/includes? alias-expr ":clojure1.10"))
    (is (str/includes? alias-expr ":clojure1.11"))
    (is (not (str/includes? alias-expr "''"))
        "no leg may fall through to an empty alias")))

(deftest uploads-junit-report-even-on-failure
  (let [upload (->> (get-in @workflow [:jobs :test :steps])
                    (filter #(str/starts-with? (str (:uses %)) "actions/upload-artifact@"))
                    first)]
    (is (= "always()" (:if upload)) "upload must run on red builds too")
    (is (str/includes? (str (get-in upload [:with :path])) "target/test-reports"))))
