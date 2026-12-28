;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.node.runner.browsers
  "Executes selected browsers serially."
  (:require
   ["path" :as path]
   [benches.render-wasm.errors :as errors :refer [attempt failure?]]
   [benches.render-wasm.node.outcome :as outcome]
   [benches.render-wasm.node.process :as process]
   [benches.render-wasm.node.settings :as settings]
   [benches.render-wasm.node.storage.artifacts :as artifacts]
   [promesa.core :as p]))

(defn- plan-executions
  [options browsers output-root]
  (let [last-browser (peek browsers)]
    (mapv (fn [engine]
            (cond-> (assoc options
                           :browser-engine engine
                           :last-browser (= last-browser engine))
              output-root (assoc :output-dir (path/join output-root (name engine)))))
          browsers)))

(defn- get-execution-plan
  [{:keys [browsers output-dir] :as options}]
  (let [browsers    (or browsers [settings/default-browser])
        output-root (when (next browsers)
                      (artifacts/check-output-dir output-dir))]
    (plan-executions options browsers output-root)))

(defn- get-interruption-code
  [result]
  (#{130 143} (:exit-code result)))

(defn- batch-result
  [results signal-name]
  {:browser-results results
   :errors (into [] (mapcat :errors) results)
   :exit-code (or (when signal-name (outcome/interruption-code signal-name))
                  (some-> results peek get-interruption-code)
                  (if (every? (comp zero? :exit-code) results) 0 1))})

(defn- ^:async execute-browser
  [execute options]
  (let [result (attempt :catch-fatal (await (execute options)))]
    (assoc (if (failure? result) (outcome/failed result {:stop true}) result)
           :browser-engine (:browser-engine options))))

(defn- stops-batch?
  [result]
  (boolean
   (or (:stop result)
       (get-interruption-code result)
       (some #(or (errors/fatal? %) (process/unresolved? %)) (:errors result)))))

(defn- collect-browser-result
  [run-browser signal results job]
  (if (or (process/signal-name signal)
          (some-> results peek stops-batch?))
    results
    (p/fmap #(conj results %) (run-browser job))))

(defn- execute-batch
  [run-browser signal [job & jobs]]
  (let [collect (partial collect-browser-result run-browser signal)]
    (->> (collect [] job)
         (p/mcat #(p/reduce collect % jobs))
         (p/fmap #(batch-result % (process/signal-name signal))))))

(defn ^:async execute
  "Executes one command per browser. Returns the command outcome for a single
  browser or a batch outcome with the results in order."
  [options signal execute-one]
  (let [plan        (get-execution-plan options)
        run-browser (partial execute-browser execute-one)]
    (if (next plan)
      (await (execute-batch run-browser signal plan))
      (await (run-browser (first plan))))))
