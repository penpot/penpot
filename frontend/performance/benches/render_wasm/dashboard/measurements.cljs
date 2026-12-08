;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.dashboard.measurements
  (:require
   [benches.render-wasm.report.evidence :as evidence]))

(defn- get-status
  [invalid? failed? warmup?]
  (cond
    invalid? :invalid
    failed? :failed
    warmup? :warmup
    :else :completed))

(defn- get-execution-reading
  [execution value invalid?]
  (assoc (select-keys execution [:attempt-id :preparation-id :warmup?])
         :value value
         :status (get-status invalid? (evidence/failed-execution? execution) (:warmup? execution))))

(defn- get-call-readings
  [execution definition {:keys [call values]}]
  (let [length (count values)]
    (map-indexed (fn [index value]
                   (let [invalid? (or (nil? definition) (evidence/invalid-reason value))]
                     (assoc (get-execution-reading execution value invalid?)
                            :call call :reading (inc index) :length length)))
                 values)))

(defn- get-command-row
  [quantities executions [phase command metric :as id]]
  (let [definition         (evidence/get-quantity-description quantities metric)
        calls-by-execution (mapv (fn [execution]
                                   [execution (evidence/get-metric-calls (:events execution) command metric)])
                                 (get executions phase))]
    {:id id
     :definition definition
     :missing (count (filter (comp empty? second) calls-by-execution))
     :readings (into []
                     (mapcat (fn [[execution calls]]
                               (mapcat #(get-call-readings execution definition %) calls)))
                     calls-by-execution)}))

(defn- group-command-ids
  [ids]
  (let [scope    (juxt first second)
        by-scope (group-by scope ids)]
    (mapcat by-scope (distinct (map scope ids)))))

(defn- get-visible
  [show-warmups records]
  (if show-warmups
    records
    (filterv (complement :warmup?) records)))

(defn- get-setup-reading
  [metric fallback-metric {:keys [preparation-id diagnostics failure warmup?]}]
  (let [key (if (contains? diagnostics metric) metric fallback-metric)]
    (when (contains? diagnostics key)
      (let [value (get diagnostics key)]
        {:preparation-id preparation-id
         :warmup? warmup?
         :value value
         :status (get-status (evidence/invalid-reason value) (boolean failure) warmup?)}))))

(defn- get-setup-row
  [preparations metric fallback-metric description]
  (let [readings (into [] (keep #(get-setup-reading metric fallback-metric %)) preparations)]
    {:id [:preparation nil metric]
     :definition {:unit :ms :description description}
     :readings readings
     :missing (- (count preparations) (count readings))}))

(defn- get-setup-rows
  [definition preparations show-warmups]
  (if (seq preparations)
    (let [preparations (mapv #(assoc % :warmup? (evidence/preparation-warmup? definition %)) preparations)
          visible      (get-visible show-warmups preparations)]
      [(get-setup-row visible :module-init-ms :module-ms "Module initialization")
       (get-setup-row visible :graphics-init-ms :graphics-ms "Graphics initialization")
       (get-setup-row visible :upload-ms :upload-ms "Scene upload")])
    []))

(defn- get-phase-reading
  [{:keys [elapsed-ms] :as execution}]
  (when (some? elapsed-ms)
    (get-execution-reading execution elapsed-ms false)))

(defn- get-phase-row
  [phase executions]
  (let [readings (into [] (keep get-phase-reading) executions)]
    (when (seq readings)
      {:id [phase nil :elapsed-ms]
       :definition {:unit :ms :description "Phase elapsed"}
       :readings readings
       :missing (- (count executions) (count readings))})))

(defn get-case-rows
  "Returns setup, command and phase rows for a saved case.
  The show-warmups option controls which readings contribute to the rows."
  [{:keys [definition preparations quantities executions command-ids]}
   {:keys [show-warmups] :or {show-warmups true}}]
  (let [visible (update-vals executions #(get-visible show-warmups %))
        ids     (group-command-ids command-ids)]
    {:setup-rows (get-setup-rows definition preparations show-warmups)
     :command-rows (mapv #(get-command-row quantities visible %) ids)
     :phase-rows (into []
                       (keep #(get-phase-row % (get visible %)))
                       evidence/phase-order)}))

(defn- command-elapsed?
  [{[_phase _command metric] :id}]
  (= :command/elapsed metric))

(defn get-timing-rows
  "Returns the case's strip rows for the selected timing view."
  [{:keys [setup-rows command-rows phase-rows]} view]
  (case view
    :phase phase-rows
    :all (into setup-rows command-rows)
    :elapsed (filterv command-elapsed? command-rows)
    :internal (filterv (complement command-elapsed?) command-rows)
    []))
