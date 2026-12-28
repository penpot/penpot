;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.node.cli.deferred
  "Executes commands that compile benchmark catalogues or builds."
  (:require
   [app.common.transit :as transit]
   [benches.render-wasm.errors :as errors :refer [attempt failure?]]
   [benches.render-wasm.node.catalog.checkout :as checkout]
   [benches.render-wasm.node.cli.execution :as execution]
   [benches.render-wasm.node.log :as log]
   [benches.render-wasm.node.outcome :as outcome]
   [benches.render-wasm.node.runner.build :as build]
   [benches.render-wasm.node.runner.feature-comparison :as feature-comparison]
   [benches.render-wasm.node.runner.run :as run]
   [benches.render-wasm.node.storage.artifacts :as artifacts]
   [benches.render-wasm.report.format :as format]
   [benches.render-wasm.result :as result]
   [clojure.string :as str]))

(defn- format-list-line
  [kind indent {:keys [id description]}]
  (str indent
       (log/result-label kind (errors/terminal-text (result/case-name id) 1024))
       "  "
       (errors/terminal-text (str/replace description #"\s+" " ") 1024)))

(defn- format-listing
  [scenes]
  (str/join "\n\n"
            (map (fn [{:keys [cases] :as scene}]
                   (str/join "\n" (cons (format-list-line :heading "" scene)
                                        (map #(format-list-line :item "  " %) cases))))
                 scenes)))

(defn- ^:async list-command
  [{:keys [get-root signal]} _]
  (let [scenes (await (checkout/get-listing (get-root) signal))]
    (outcome/succeeded {:report (format-listing scenes)})))

(defn- ^:async build-command
  [{:keys [get-root signal]} options]
  (let [created (atom nil)
        result  (attempt :catch-fatal
                         (await (build/prepare
                                 {:root (get-root)
                                  :selection {:default-features? (:default-features options)
                                              :features (:features options)}
                                  :build-timeout-ms (:build-timeout-ms options)
                                  :font-dirs (:font-dirs options)
                                  :signal signal :on-created #(reset! created %)})))
        result  (if (failure? result)
                  (outcome/failed result {:build @created})
                  (outcome/succeeded {:build result :log-path (:log-path result)}))]
    (cond-> result
      @created (assoc :report (str "Build " (:id @created) "\nOutput " (:dir @created))))))

(defn- get-status
  [exit-code]
  (case exit-code
    0 "completed"
    (130 143) "interrupted"
    "failed"))

(defn- get-command-report
  [{:keys [browser-engine home exit-code]} kind id batch]
  (when (or batch home)
    (str (when batch (str "Browser " (name browser-engine) "\n"))
         (when home (str kind " " id "\nOutput " (:dir home)))
         (when (or batch (= kind "Comparison"))
           (str (when home "\n") "Status " (get-status exit-code))))))

(defn- with-reports
  [result format]
  (let [batch   (:browser-results result)
        reports (keep #(format % (some? batch)) (or batch [result]))]
    (cond-> result
      (seq reports) (assoc :report (str/join "\n\n" reports)))))

(defn- ^:async run-command
  [{:keys [get-root signal services]} options]
  (let [result (await (run/run (get-root) options signal services))]
    (with-reports result
      (fn [{:keys [home report] :as response} batch]
        (when-let [header (get-command-report response "Run" (:run-id home) batch)]
          (str header
               (when report (str "\nReport\n" report))))))))

(defn- get-ab-report
  [{:keys [home exit-code comparison errors] :as response} batch]
  (when-let [header (get-command-report response "Comparison" (:comparison-id home) batch)]
    (let [failures (when (and home (= 1 exit-code) (= :failed (:status comparison)) (empty? errors))
                     (format/format-feature-comparison-failures comparison home))]
      (str header (when failures (str "\n" failures))))))

(defn- ^:async ab-command
  [{:keys [get-root signal services]} options]
  (let [root     (get-root)
        prepared (await (feature-comparison/prepare root options signal))]
    (if (:dry-run options)
      (outcome/succeeded {:report (feature-comparison/format-plan prepared)})
      (with-reports (await (feature-comparison/execute root prepared signal {:services services}))
        get-ab-report))))

(def ^:private handlers
  {"list" list-command
   "build" build-command
   "run" run-command
   "ab" ab-command})

(defn ^:async execute
  "Accepts a Transit string containing a complete request and returns its
  numeric exit status after final publication."
  [text]
  (let [request (attempt :catch-fatal (transit/decode-str text))]
    (if (failure? request)
      (execution/fail request)
      (await (execution/execute request handlers {:get-root artifacts/frontend-root})))))
