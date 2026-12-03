;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter-tests.runner
  (:require
   ["node:child_process" :as child-process]
   [app.common.logging :as l]
   [cljs.test :as t]
   [clojure.string :as str]
   [clojure.tools.cli :refer [parse-opts]]
   [exporter-tests.browser-scope-test]
   [exporter-tests.browser-test]
   [exporter-tests.config-test]
   [exporter-tests.consumer-api-test]
   [exporter-tests.consumer-redis-shutdown-test]
   [exporter-tests.consumer-test]
   [exporter-tests.consumer-worker-test]
   [exporter-tests.exporter-config-test]
   [exporter-tests.exporter-consumer-config-test]
   [exporter-tests.exporter-consumer-plan-test]
   [exporter-tests.exporter-jobs-test]
   [exporter-tests.exporter-resources-test]
   [exporter-tests.exporter-shell-test]
   [exporter-tests.exporter-tmpdir-test]
   [exporter-tests.exporter-util-mime-test]
   [exporter-tests.exporter-util-object-test]
   [exporter-tests.exporter-wasm-render-test]
   [exporter-tests.exporter-wasm-svg-test]
   [exporter-tests.exporter-wasm-worker-test]
   [exporter-tests.main-test]
   [exporter-tests.renderer-browser-test]
   [exporter-tests.renderer-test]
   [exporter-tests.system-test]
   [exporter-tests.wasm-pool-service-test]
   [exporter-tests.wasm-scope-test]
   [goog.object :as gobj]))

(enable-console-print!)

;; The tests that ride the mock http must never leave a rejected promise
;; dangling: a dangling one kills the whole run with ERR_UNHANDLED_REJECTION
;; and without any way to point at the chain that broke. The run keeps
;; going so it can report every test, but the summary counts each one as
;; a failure: a broken chain is a regression, not a log line.
(def ^:private dangling-rejections (atom []))

(js/process.on "unhandledRejection"
               (fn [reason _promise]
                 (swap! dangling-rejections conj reason)))

(defn- rejection-text
  [reason]
  (let [stack (unchecked-get reason "stack")]
    (if (string? stack)
      (str reason "\n" stack)
      (str reason))))

(def test-namespaces
  ['exporter-tests.browser-scope-test
   'exporter-tests.browser-test
   'exporter-tests.config-test
   'exporter-tests.consumer-api-test
   'exporter-tests.consumer-redis-shutdown-test
   'exporter-tests.consumer-test
   'exporter-tests.consumer-worker-test
   'exporter-tests.exporter-config-test
   'exporter-tests.exporter-consumer-config-test
   'exporter-tests.exporter-consumer-plan-test
   'exporter-tests.exporter-jobs-test
   'exporter-tests.exporter-resources-test
   'exporter-tests.exporter-shell-test
   'exporter-tests.exporter-tmpdir-test
   'exporter-tests.exporter-util-mime-test
   'exporter-tests.exporter-util-object-test
   'exporter-tests.exporter-wasm-render-test
   'exporter-tests.exporter-wasm-svg-test
   'exporter-tests.exporter-wasm-worker-test
   'exporter-tests.main-test
   'exporter-tests.renderer-browser-test
   'exporter-tests.renderer-test
   'exporter-tests.runner
   'exporter-tests.system-test
   'exporter-tests.wasm-pool-service-test
   'exporter-tests.wasm-scope-test])

(assert (every? find-ns-obj test-namespaces)
        "test-namespaces contains a namespace that isn't required in runner.cljs")

(defmethod t/report [:cljs.test/default :begin-test-var]
  [m]
  (let [v (:var m)]
    (println (str "  ▸ " (:ns (meta v)) "/" (:name (meta v))))))

(def ^:private run-state (atom :not-started))

(js/process.on "exit"
               (fn [_code]
                 (when (= :running @run-state)
                   (js/console.error "Test run exited before end-run-tests")
                   (set! (.-exitCode js/process) 1))))

(defmethod t/report [:cljs.test/default :end-run-tests]
  [result]
  (reset! run-state :completed)
  (.exit js/process (if (cljs.test/successful? result) 0 1)))

(t/deftest ^:async unfinished-test-run-exits-with-failure
  (if (some? (.. js/process -env -PENPOT_TEST_RUNNER_PENDING))
    (await (js/Promise. (fn [_resolve _reject])))
    (let [env    (js/Object.assign #js {} (.-env js/process)
                                   #js {:PENPOT_TEST_RUNNER_PENDING "1"})
          result (child-process/spawnSync
                  (.-execPath js/process)
                  #js [(aget (.-argv js/process) 1)
                       "--focus"
                       "exporter-tests.runner/unfinished-test-run-exits-with-failure"]
                  #js {:env env :encoding "utf8" :timeout 30000})]
      (t/is (= 1 (.-status result)))
      (t/is (str/includes? (.-stderr result) "Test run exited before end-run-tests")))))

(def ^:private log-levels
  #{:trace :debug :info :warn :error})

(def cli-options
  [["-f" "--focus FOCUS" "Run one test namespace or one test var, e.g. exporter-tests.exporter-wasm-svg-test/creates-the-correct-gradient-element"]
   ["-l" "--log-level LEVEL" "Set app logger level: trace|debug|info|warn|error"
    :parse-fn keyword
    :validate [log-levels "must be one of trace, debug, info, warn, error"]]
   ["-h" "--help"]])

(defn- argv
  []
  (let [args (->> (.-argv js/process)
                  (array-seq)
                  (drop 2))]
    ;; `pnpm run test -- --focus ...` forwards the separator to the node
    ;; process, so drop one leading `--` before handing args to tools.cli.
    (cond-> args
      (= "--" (first args)) rest)))

(defn- usage
  [summary]
  (str "Usage: node target/tests/test.js [options]\n\n"
       "Options:\n"
       summary "\n\n"
       "Build first with: pnpm run build:test\n\n"
       "Focus examples:\n"
       "  node target/tests/test.js --focus exporter-tests.exporter-wasm-svg-test\n"
       "  node target/tests/test.js --focus exporter-tests.exporter-wasm-svg-test/creates-the-correct-gradient-element\n\n"
       "Log level example:\n"
       "  node target/tests/test.js --focus exporter-tests.exporter-wasm-svg-test --log-level warn"))

(defn- fail
  [message]
  (js/console.error message)
  (.exit js/process 1))

(defn- parse-focus
  [focus]
  (let [[ns-name test-name & extra] (str/split focus #"/")]
    (cond
      (or (str/blank? ns-name) (seq extra))
      (fail (str "Invalid --focus value: " focus))

      (some? test-name)
      {:ns (symbol ns-name) :test test-name}

      :else
      {:ns (symbol ns-name)})))

(defn- fixture-value
  [ns-obj fixture-name]
  (let [value (gobj/get ns-obj (munge fixture-name))]
    (when-not (undefined? value)
      value)))

(defn- ns-test-vars
  [ns-sym]
  (when-let [ns-obj (find-ns-obj ns-sym)]
    (->> (js-keys ns-obj)
         (keep (fn [key]
                 (some-> (gobj/get ns-obj key)
                         (.-cljs$lang$var))))
         (filter (comp :test meta))
         (sort-by (comp :line meta)))))

(defn- ns-fixtures
  [ns-sym vars]
  (when-let [ns-obj (find-ns-obj ns-sym)]
    (let [ns-key        (or (some-> vars first meta :ns) ns-sym)
          once-fixtures (fixture-value ns-obj "cljs-test-once-fixtures")
          each-fixtures (fixture-value ns-obj "cljs-test-each-fixtures")]
      {:once (when once-fixtures {ns-key once-fixtures})
       :each (when each-fixtures {ns-key each-fixtures})})))

(defn- selected-tests
  [{:keys [ns test]}]
  (when-not (some #{ns} test-namespaces)
    (fail (str "Unknown test namespace: " ns)))
  (let [vars (vec (ns-test-vars ns))]
    (when (empty? vars)
      (fail (str "No tests found in namespace: " ns)))
    (if test
      (let [test-sym (symbol test)
            test-var (some #(when (= test-sym (:name (meta %))) %) vars)]
        (if test-var
          {:vars [test-var]
           :fixtures (ns-fixtures ns [test-var])}
          (fail (str "Unknown test var: " ns "/" test))))
      {:vars vars
       :fixtures (ns-fixtures ns vars)})))

(defn- merge-fixtures
  [fixtures]
  {:once (apply merge (keep :once fixtures))
   :each (apply merge (keep :each fixtures))})

(defn- run-test-vars
  [tests]
  (let [vars     (vec (mapcat :vars tests))
        fixtures (merge-fixtures (map :fixtures tests))
        env      (assoc (t/empty-env)
                        :once-fixtures (:once fixtures)
                        :each-fixtures (:each fixtures))
        summary  (volatile! {:test 0 :pass 0 :fail 0 :error 0 :type :summary})]
    (reset! run-state :running)
    (t/set-env! env)
    (t/run-block
     (concat (t/test-vars-block vars)
             [(fn []
                (vswap! summary
                        (partial merge-with +)
                        (:report-counters (t/get-current-env))))
              (fn []
                (let [dangling @dangling-rejections]
                  (when (seq dangling)
                    (doseq [reason dangling]
                      (println (str "UNHANDLED-REJECTION: " (rejection-text reason))))
                    (vswap! summary update :fail + (count dangling))))
                (t/report @summary)
                (t/report (assoc @summary :type :end-run-tests)))]))))

(defn- run-focused-test
  [focus]
  (run-test-vars [(selected-tests (parse-focus focus))]))

(defn -main
  []
  (let [{:keys [options errors summary]} (parse-opts (argv) cli-options)]
    (cond
      (seq errors)
      (fail (str/join "\n" errors))

      (:help options)
      (do
        (println (usage summary))
        (.exit js/process 0))

      :else
      (do
        (l/setup! {:app (or (:log-level options) :warn)})
        (if (:focus options)
          (run-focused-test (:focus options))
          (run-test-vars (map #(selected-tests {:ns %}) test-namespaces)))))))
