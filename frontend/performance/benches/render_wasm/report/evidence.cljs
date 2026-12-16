;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.report.evidence
  "Reads cases, phase executions and command measurements from benchmark runs."
  (:require
   [app.common.schema :as sm]
   [benches.render-wasm.quantities :as quantities]))

(def phase-order [:preparation :main :reset])

(defn preparation-warmup?
  "Reports whether a preparation belongs only to a warmup slot."
  [{:keys [context]} preparation]
  (and (not= :reuse context) (:warmup? preparation)))

(defn- get-preparation-execution
  [definition {:keys [phases failure] :as preparation}]
  (when-let [block (first phases)]
    (assoc block
           :warmup? (preparation-warmup? definition preparation)
           :preparation-outcome (if failure :failed :completed))))

(defn- get-attempt-executions
  [{:keys [attempt-id warmup? outcome phases]}]
  (map #(assoc % :attempt-id attempt-id :warmup? warmup? :attempt-outcome outcome)
       phases))

(defn- get-executions
  [definition preparations attempts]
  (group-by :phase
            (concat (keep #(get-preparation-execution definition %) preparations)
                    (mapcat get-attempt-executions attempts))))

(defn- get-command-ids
  [executions]
  (into []
        (distinct)
        (for [phase phase-order
              block (get executions phase)
              {:keys [command metrics]} (:events block)
              metric (keys metrics)]
          [phase command metric])))

(defn get-case
  "Returns the selected case's saved evidence with chronological executions by phase
  and distinct [phase command metric] keys in first appearance order.
  Execution blocks carry their owner outcomes and effective warmup status."
  [run case-id]
  (let [definition   (some #(when (= case-id (:id %)) %) (get-in run [:plan :cases]))
        preparations (filterv #(= case-id (:case-id %)) (:preparations run))
        attempts     (filterv #(= case-id (:case-id %)) (:attempts run))
        executions   (get-executions definition preparations attempts)]
    {:case-id case-id
     :definition definition
     :quantities (:quantities run)
     :preparations preparations
     :attempts attempts
     :outcome (get-in run [:case-outcomes case-id])
     :remaining (get-in run [:remaining case-id])
     :executions executions
     :command-ids (get-command-ids executions)}))

(defn get-quantity-description
  "Returns a valid saved description for the metric, or nil."
  [catalog metric]
  (let [description (get catalog metric)]
    (when (sm/validate quantities/schema:description description)
      description)))

(defn invalid-reason
  "Returns the reason a raw value is invalid, or nil."
  [value]
  (cond
    (not (js/Number.isFinite value)) :non-finite
    (neg? value) :negative
    :else nil))

(defn failed-execution?
  "Returns whether the phase or its preparation or attempt failed."
  [{:keys [outcome attempt-outcome preparation-outcome]}]
  (or (= :failed outcome)
      (= :failed attempt-outcome)
      (= :failed preparation-outcome)))

(defn get-metric-calls
  "Returns the saved vectors for a metric within one phase execution.
  Call numbers start at one and count every invocation of the selected command,
  or every invocation in the phase when command is nil."
  [events command metric]
  (let [indexed (map-indexed vector events)
        scoped  (if (some? command)
                  (filter #(= command (:command (second %))) indexed)
                  indexed)]
    (into []
          (keep-indexed (fn [index [event-index event]]
                          (when-some [values (get-in event [:metrics metric])]
                            {:event-index event-index :call (inc index) :values values})))
          scoped)))
