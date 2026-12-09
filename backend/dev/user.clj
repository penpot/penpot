;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns user
  (:require
   [app.binfile.common :as bfc]
   [app.common.data :as d]
   [app.common.debug :as debug]
   [app.common.exceptions :as ex]
   [app.common.files.helpers :as cfh]
   [app.common.fressian :as fres]
   [app.common.geom.matrix :as gmt]
   [app.common.json :as json]
   [app.common.logging :as l]
   [app.common.perf :as perf]
   [app.common.pprint :as pp]
   [app.common.schema :as sm]
   [app.common.schema.desc-js-like :as smdj]
   [app.common.schema.desc-native :as smdn]
   [app.common.schema.generators :as sg]
   [app.common.schema.openapi :as oapi]
   [app.common.spec :as us]
   [app.common.time :as ct]
   [app.common.transit :as t]
   [app.common.types.file :as ctf]
   [app.common.uuid :as uuid]
   [app.common.uri :as u]
   [app.config :as cf]
   [app.db :as db]
   [app.main :as main]
   [app.srepl.helpers :as h]
   [app.srepl.main :refer :all]
   [app.util.blob :as blob]
   [clj-async-profiler.core :as prof]
   [clojure.contrib.humanize :as hum]
   [clojure.datafy :refer [datafy]]
   [clojure.java.io :as io]
   [clojure.pprint :refer [pprint print-table]]
   [clojure.repl :refer :all]
   [clojure.spec.alpha :as s]
   [clojure.stacktrace :as trace]
   [clojure.test :as test]
   [clojure.test.check.generators :as tgen]
   [clojure.tools.namespace.repl :as repl]
   [clojure.walk :refer [macroexpand-all]]
   [criterium.core  :as crit]
   [cuerdas.core :as str]
   [datoteka.fs :as fs]
   [integrant.core :as ig]
   [malli.core :as m]
   [malli.dev.pretty :as mdp]
   [malli.error :as me]
   [malli.generator :as mg]
   [malli.registry :as mr]
   [malli.transform :as mt]
   [malli.util :as mu]
   [promesa.exec :as px]))

(repl/disable-reload! (find-ns 'integrant.core))
(repl/disable-reload! (find-ns 'app.common.debug))

(set! *warn-on-reflection* true)

(add-tap #'debug/tap-handler)

;; --- Benchmarking Tools

(defmacro run-quick-bench
  [& exprs]
  `(crit/with-progress-reporting (crit/quick-bench (do ~@exprs) :verbose)))

(defmacro run-quick-bench'
  [& exprs]
  `(crit/quick-bench (do ~@exprs)))

(defmacro run-bench
  [& exprs]
  `(crit/with-progress-reporting (crit/bench (do ~@exprs) :verbose)))

(defmacro run-bench'
  [& exprs]
  `(crit/bench (do ~@exprs)))

;; --- Development Stuff

(def ^:private all-tests #"^backend-tests.*-test$")

(defn- reload!
  "Reload the changed namespaces, and throw an ex-info whose `:verdict`
  is `:reload-failed` when the reload fails."
  []
  (let [result (repl/refresh)]
    (when (instance? Throwable result)
      (throw (ex-info (str "Reload failed: " (ex-message result))
                      {:verdict :reload-failed}
                      result)))))

(defn- run-unit
  "Run the tests of a namespace symbol or a var symbol, and return the
  `clojure.test` counters."
  [o]
  (if-let [sns (namespace o)]
    (do (require (symbol sns))
        (binding [test/*report-counters* (ref test/*initial-report-counters*)]
          (test/test-vars [(resolve o)])
          @test/*report-counters*))
    (test/test-ns o)))

(defn- run-tests
  "Reload the changed namespaces, then run the tests `o` names: a regex
  over namespace names, a namespace symbol, or a var symbol. Returns
  the `clojure.test` counters, and throws when the reload fails."
  ([] (run-tests all-tests))
  ([o]
   (reload!)
   (if (instance? java.util.regex.Pattern o)
     (test/run-all-tests o)
     (run-unit o))))

(defn run-tests!
  "Reload the changed namespaces, then run the tests each target names
  (a regex over namespace names, a namespace symbol, or a var symbol),
  or every backend test when there is none, one namespace or var at a
  time. An options map may come first: before each namespace or var,
  the run stops when the file `:stop-file` names exists or when the
  epoch millisecond `:deadline-ms` has passed.

  Prints the `clojure.test` summary and returns the counters, or throws
  when the run does not pass, so that a caller over nREPL, such as
  `scripts/test-repl`, gets a non-zero exit. The ex-info carries the
  counters and a `:verdict`: `:failed`, `:cancelled` or `:deadline`
  (with `:not-run`, the namespaces and vars left), or `:reload-failed`."
  [& args]
  (let [[opts targets] (if (map? (first args)) [(first args) (rest args)] [nil args])
        {:keys [stop-file deadline-ms]} opts
        _     (reload!)
        units (mapcat (fn [o]
                        (if (instance? java.util.regex.Pattern o)
                          (->> (all-ns) (map ns-name) (filter #(re-matches o (name %))) sort)
                          [o]))
                      (or (seq targets) [all-tests]))]
    (loop [units   units
           summary {:test 0 :pass 0 :fail 0 :error 0}]
      (let [stop (cond
                   (empty? units) nil
                   (some-> stop-file io/file .exists) :cancelled
                   (some-> deadline-ms (< (System/currentTimeMillis))) :deadline)]
        (if (and (seq units) (not stop))
          (recur (rest units)
                 (merge-with + summary (select-keys (run-unit (first units)) (keys summary))))
          (do
            (test/do-report (assoc summary :type :summary))
            (cond
              stop
              (throw (ex-info (format "Stopped (%s) with %d namespaces or vars not run"
                                      (name stop) (count units))
                              (assoc summary :verdict stop :not-run (count units))))

              (pos? (+ (:fail summary) (:error summary)))
              (throw (ex-info (format "%d failures, %d errors in %d tests"
                                      (:fail summary) (:error summary) (:test summary))
                              (assoc summary :verdict :failed)))

              :else
              summary)))))))

(defn- start
  []
  (try
    (main/start)
    (catch Throwable cause
      (ex/print-throwable cause))))

(defn- stop
  []
  (main/stop))

(defn restart
  []
  (main/restart))

(defn restart-all
  []
  (main/restart-all))

;; (defn compression-bench
;;   [data]
;;   (let [humanize (fn [v] (hum/filesize v :binary true :format " %.4f "))
;;         v1 (time (humanize (alength (blob/encode data {:version 1}))))
;;         v3 (time (humanize (alength (blob/encode data {:version 3}))))
;;         v4 (time (humanize (alength (blob/encode data {:version 4}))))
;;         v5 (time (humanize (alength (blob/encode data {:version 5}))))
;;         v6 (time (humanize (alength (blob/encode data {:version 6}))))
;;         ]
;;     (print-table
;;      [{
;;        :v1 v1
;;        :v3 v3
;;        :v4 v4
;;        :v5 v5
;;        :v6 v6
;;        }])))

(defn calculate-frames
  [{:keys [data]}]
  (->> (vals (:pages-index data))
       (mapcat (comp vals :objects))
       (filter cfh/is-direct-child-of-root?)
       (filter cfh/frame-shape?)
       (count)))
