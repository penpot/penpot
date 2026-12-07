;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.dashboard.measurements
  (:require
   [benches.render-wasm.report.summarize :as report]))

(def phases [:preparation :main :reset])

(defn- get-status
  [block invalid?]
  (cond
    invalid? :invalid
    (report/failed-execution? block) :failed
    (:warmup? block) :warmup
    :else :completed))

(defn- get-command-row
  [run case-id executions [phase command metric :as id]]
  (let [definition   (first (report/definitions run case-id id))
        measurements (mapv (fn [block]
                             [block (report/get-metric-calls (:events block) command metric)])
                           (get executions phase))]
    {:id id
     :definition definition
     :missing (count (filter (comp empty? second) measurements))
     :readings
     (vec (for [[block calls] measurements
                {:keys [call values]} calls
                [index value] (map-indexed vector values)]
            (assoc (select-keys block [:attempt-id :preparation-id :warmup?])
                   :value value
                   :status (get-status block (or (nil? definition)
                                                 (report/invalid-reason value)))
                   :call call
                   :reading (inc index)
                   :length (count values))))}))

(defn- get-setup-row
  [preparations reuse? metric partial-metric description]
  (let [readings (into []
                       (keep (fn [{:keys [preparation-id diagnostics failure warmup?]}]
                               (let [key (if (contains? diagnostics metric) metric partial-metric)]
                                 (when (contains? diagnostics key)
                                   (let [value  (get diagnostics key)
                                         block  {:warmup? (and (not reuse?) warmup?)
                                                 :preparation-outcome (if failure :failed :completed)}
                                         status (get-status block (report/invalid-reason value))]
                                     {:preparation-id preparation-id
                                      :warmup? (:warmup? block)
                                      :value value
                                      :status status})))))
                       preparations)]
    {:id [:preparation nil metric]
     :definition {:unit :ms :description description}
     :readings readings
     :missing (- (count preparations) (count readings))}))

(defn- get-phase-row
  [phase executions]
  (let [readings (into []
                       (keep (fn [{:keys [elapsed-ms] :as execution}]
                               (when (some? elapsed-ms)
                                 (assoc (select-keys execution [:attempt-id :preparation-id :warmup?])
                                        :value elapsed-ms
                                        :status (get-status execution false)))))
                       executions)]
    (when (seq readings)
      {:id [phase nil :elapsed-ms]
       :definition {:unit :ms :description "Phase elapsed"}
       :readings readings
       :missing (- (count executions) (count readings))})))

(defn- get-command-ids
  [run case-id]
  (let [ids      (remove #(= :global (second %)) (report/metric-ids run case-id))
        scope    (juxt first second)
        by-scope (group-by scope ids)]
    (mapcat by-scope (distinct (map scope ids)))))

(defn get-case
  "Returns the selected case's command, setup, and phase rows and saved evidence.
  The show-warmups option controls which readings contribute to the rows."
  ([run case-id]
   (get-case run case-id {}))
  ([run case-id {:keys [show-warmups] :or {show-warmups true}}]
   (let [preparations      (filterv #(= case-id (:case-id %)) (:preparations run))
         definition        (some #(when (= case-id (:id %)) %) (get-in run [:plan :cases]))
         reuse?            (= :reuse (:context definition))
         get-visible       (fn [blocks]
                             (if show-warmups
                               blocks
                               (filterv (complement :warmup?) blocks)))
         plotted-preps     (if reuse? preparations (get-visible preparations))
         setup-rows        (when (seq preparations)
                             [(get-setup-row plotted-preps reuse? :module-init-ms :module-ms "Module initialization")
                              (get-setup-row plotted-preps reuse? :graphics-init-ms :graphics-ms "Graphics initialization")
                              (get-setup-row plotted-preps reuse? :upload-ms :upload-ms "Scene upload")])
         executions        (into {}
                                 (map (fn [phase] [phase (get-visible (report/executions run case-id phase))]))
                                 phases)
         ids               (get-command-ids run case-id)]
     {:definition definition
      :rows (into (vec setup-rows) (map #(get-command-row run case-id executions %)) ids)
      :phase-rows (into [] (keep #(get-phase-row % (get executions %))) phases)
      :outcome (get-in run [:case-outcomes case-id])
      :remaining (get-in run [:remaining case-id])
      :preparations preparations
      :attempts (report/case-attempts run case-id)})))

(defn get-timing-rows
  "Returns the case's strip rows for the selected timing view."
  [{:keys [rows phase-rows]} view]
  (case view
    :phase phase-rows
    :all rows
    (filterv (fn [{[_ command metric] :id}]
               (and command
                    (= view (if (= :command/elapsed metric) :elapsed :internal))))
             rows)))
