;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.report.summarize
  "Offline analysis of phase durations and command histories."
  (:require
   [benches.render-wasm.report.analysis :as analysis]
   [benches.render-wasm.report.evidence :as evidence]
   [benches.render-wasm.report.memory :as memory]))

(def source-coverage
  "Recorded inputs and settings checked; runtime-helper identity is unverified. Git SHA and dirty state record provenance.")

(def interpretation
  "Intervals are exploratory and conditional on available executions. Incomplete and timed-out cases can select which observations survive. Caches can correlate attempts; repeat whole runs to investigate findings. Full denotes renderer submission completion. Sums combine only one metric type within one phase execution. Finite clock resolution can produce valid zero durations.")

(defn- count-executions
  [blocks]
  {:executions (count blocks)
   :completed (count (filter #(= :completed (:outcome %)) blocks))
   :failed (count (filter #(= :failed (:outcome %)) blocks))
   :warmup (count (filter :warmup? blocks))})

(defn- get-phase-counts
  [executions]
  (into {}
        (map (fn [phase] [phase (count-executions (get executions phase))]))
        evidence/phase-order))

(defn get-metric-ids
  "Returns [phase command-or-global metric] keys in first appearance order."
  [{:keys [command-ids]}]
  (into []
        (comp
         (mapcat (fn [[phase _command metric :as id]] [id [phase :global metric]]))
         (distinct))
        command-ids))

(defn- get-execution-value
  [block command metric]
  (let [calls   (evidence/get-metric-calls (:events block) command metric)
        values  (vec (mapcat :values calls))
        invalid (vec (for [{:keys [event-index values]} calls
                           [value-index value] (map-indexed vector values)
                           :let [reason (evidence/invalid-reason value)]
                           :when reason]
                       (assoc (select-keys block [:attempt-id :preparation-id])
                              :event-index event-index :value-index value-index
                              :value value :reason reason)))
        total   (when (and (seq values) (empty? invalid)) (reduce + 0 values))]
    {:invocations (count calls)
     :raw-values (count values)
     :diagnostics (cond-> invalid
                    (and (some? total) (not (js/Number.isFinite total)))
                    (conj {:reason :non-finite-sum}))
     :value total}))

(defn- get-sample-exclusion
  "Returns the reason an execution cannot contribute to statistics."
  [block]
  (cond
    (:warmup? block) :warmup
    (evidence/failed-execution? block) :failed))

(defn get-phase-elapsed-values
  "Returns pairs of phase and eligible elapsed readings in report order.
  Each execution contributes its saved duration in milliseconds when present."
  [{:keys [executions]}]
  (into []
        (keep (fn [phase]
                (let [values (into []
                                   (comp (remove get-sample-exclusion) (keep :elapsed-ms))
                                   (get executions phase))]
                  (when (seq values)
                    [phase values]))))
        evidence/phase-order))

(defn- add-observation
  [command metric definition out block]
  (if-let [exclusion (get-sample-exclusion block)]
    (update-in out [:counts exclusion] inc)
    (let [{:keys [value invocations raw-values diagnostics]} (get-execution-value block command metric)
          kind                                               (cond
                                                               (zero? invocations) :absent
                                                               (or (nil? definition) (seq diagnostics)) :invalid
                                                               :else :valid)]
      (cond-> (-> out
                  (update-in [:counts kind] inc)
                  (update-in [:counts :invocations] + invocations)
                  (update-in [:counts :raw-values] + raw-values)
                  (update :diagnostics into diagnostics))
        (= kind :valid) (update :values conj value)))))

(defn get-observations
  "Returns execution sums, accounting counts and diagnostics for one metric key.
  Each eligible phase execution contributes at most one sum."
  [{:keys [executions quantities remaining]} [phase scope metric]]
  (let [command    (when (not= :global scope) scope)
        definition (evidence/get-quantity-description quantities metric)
        diagnostic (when-not definition
                     {:reason (if (contains? quantities metric) :malformed-quantity :unknown-quantity)
                      :metric metric :description (get quantities metric)})
        counts     {:valid 0 :invalid 0 :absent 0 :failed 0 :warmup 0
                    :invocations 0 :raw-values 0
                    :unattempted (if (= :preparation phase) 0 (:repetitions remaining))}]
    (reduce (partial add-observation command metric definition)
            {:definition definition
             :values []
             :counts counts
             :diagnostics (if diagnostic [diagnostic] [])}
            (get executions phase))))

(defn get-metric-report
  "Returns the definition, counts, diagnostics and statistics for one metric's execution sums."
  [{:keys [definition values counts diagnostics]} analysis]
  {:definitions (if definition [definition] [])
   :statistic :sum
   :counts counts
   :diagnostics diagnostics
   :statistics (analysis/statistics values analysis)})

(defn case-report
  "Reports a case's saved facts with the selected metric summaries."
  [{:keys [case-id definition outcome preparations executions remaining attempts]} metrics]
  {:case-id case-id
   :definition definition
   :outcome outcome
   :preparations preparations
   :phases (get-phase-counts executions)
   :remaining remaining
   :failed-attempts (filterv #(= :failed (:outcome %)) attempts)
   :metrics metrics})

(defn- summarize-case
  [{:keys [preparations attempts definition] :as case-data} analysis memory-mode]
  (let [metrics (into {}
                      (map (fn [id] [id (get-metric-report (get-observations case-data id) analysis)]))
                      (get-metric-ids case-data))
        report  (case-report case-data metrics)
        elapsed (mapv (fn [[phase values]] [phase (analysis/statistics values analysis)])
                      (get-phase-elapsed-values case-data))]
    (cond-> report
      (seq elapsed) (assoc :phase-elapsed elapsed)
      memory-mode (assoc :memory (memory/get-report preparations attempts
                                                    (= :reuse (:context definition)) analysis)))))

(defn summarize
  "Reports a validated saved run using saved cases and quantity descriptions.

  Args:
    run: validated saved run.
    overrides: optional statistical settings overriding the saved defaults.

  Returns:
    A report with provenance, termination and separate analyses for each case."
  ([run] (summarize run nil))
  ([run overrides]
   (let [analysis    (analysis/resolve-settings (merge (:analysis run) overrides))
         memory-mode (get-in run [:plan :memory])]
     {:run-id (:run-id run) :metadata (:metadata run) :analysis analysis
      :termination (:termination run)
      :source-coverage source-coverage :interpretation interpretation
      :cases (mapv (fn [{:keys [id]}]
                     (summarize-case (evidence/get-case run id) analysis memory-mode))
                   (get-in run [:plan :cases]))})))
