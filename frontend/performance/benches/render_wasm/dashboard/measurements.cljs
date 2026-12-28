;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.dashboard.measurements
  (:require
   [benches.render-wasm.memory :as memory]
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
  [metric fallback-metric {:keys [diagnostics] :as preparation}]
  (let [key (if (contains? diagnostics metric) metric fallback-metric)]
    (when (contains? diagnostics key)
      (let [value (get diagnostics key)]
        (get-execution-reading preparation value (evidence/invalid-reason value))))))

(defn- get-setup-row
  [preparations metric fallback-metric description]
  (let [readings (into [] (keep #(get-setup-reading metric fallback-metric %)) preparations)]
    {:id [:preparation nil metric]
     :definition {:unit :ms :description description}
     :readings readings
     :missing (- (count preparations) (count readings))}))

(defn- get-setup-rows
  [preparations show-warmups]
  (if (seq preparations)
    (let [visible (get-visible show-warmups preparations)]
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

(defn- get-owner-snapshots
  [limit owner]
  (map-indexed (fn [index {:keys [values invalid-reason] :as snapshot}]
                 (assoc snapshot
                        :owner owner
                        :reading (inc index)
                        :limit limit
                        :invalid-reason (or invalid-reason (memory/get-invalid-reason values limit))))
               (:memory-samples owner)))

(defn- get-memory-reading
  [metric {:keys [owner values reading invalid-reason] :as snapshot}]
  (merge (get-execution-reading owner (get values metric) invalid-reason)
         (select-keys snapshot [:phase :source :tag :invalid-reason])
         {:reading reading
          :linear-memory-bytes (:linear-memory-bytes values)}))

(defn- get-memory-row
  [[phase source tag] snapshots metric label]
  {:id [phase nil [source tag metric]]
   :checkpoint [source tag]
   :name label
   :definition {:unit :bytes}
   :readings (mapv (partial get-memory-reading metric) snapshots)})

(defn- get-memory-rows
  [snapshots]
  (let [get-id (juxt :phase :source :tag)
        groups (group-by get-id snapshots)]
    (into []
          (mapcat (fn [id]
                    (let [samples (get groups id)]
                      [(get-memory-row id samples :allocator-in-use-bytes "Allocator in use")
                       (get-memory-row id samples :allocator-free-bytes "Allocator free chunks")])))
          (distinct (map get-id snapshots)))))

(defn- get-memory-traces
  [executions show-warmups]
  (let [groups (group-by :preparation-id executions)]
    (into []
          (comp (map-indexed
                 (fn [renderer id]
                   (let [samples (mapcat (fn [{:keys [warmup? snapshots]}]
                                           (if (and warmup? (not show-warmups))
                                             [nil]
                                             snapshots))
                                         (get groups id))]
                     (into []
                           (keep-indexed (fn [index sample]
                                           (when sample
                                             (assoc (get-memory-reading :allocator-in-use-bytes sample)
                                                    :renderer (inc renderer)
                                                    :ordinal index))))
                           samples))))
                (filter seq))
          (distinct (map :preparation-id executions)))))

(defn- get-memory-chart
  [preparations attempts show-warmups]
  (let [owners (concat preparations attempts)]
    (when (some (comp seq :memory-samples) owners)
      (let [limits     (into {}
                             (map (juxt :preparation-id #(get-in % [:diagnostics :linear-memory-limit-bytes])))
                             preparations)
            executions (mapv (fn [{:keys [preparation-id] :as owner}]
                               (assoc (select-keys owner [:preparation-id :warmup?])
                                      :snapshots (get-owner-snapshots (get limits preparation-id) owner)))
                             owners)
            visible    (into [] (mapcat :snapshots) (get-visible show-warmups executions))
            capacities (into []
                             (comp (remove :invalid-reason)
                                   (map #(get-in % [:values :linear-memory-bytes])))
                             visible)]
        {:rows (get-memory-rows visible)
         :traces (get-memory-traces executions show-warmups)
         :capacity-range (when (seq capacities) [(reduce min capacities) (reduce max capacities)])
         :limits (into []
                       (comp (map :limit)
                             (filter #(and (js/Number.isSafeInteger %) (pos? %)))
                             (distinct))
                       visible)}))))

(defn get-case-rows
  "Returns timing rows and any memory chart for a saved case.
  The show-warmups option controls which readings contribute to the rows."
  [{:keys [definition preparations attempts quantities executions command-ids]}
   {:keys [show-warmups] :or {show-warmups true}}]
  (let [preparations (mapv (fn [preparation]
                             (assoc preparation
                                    :warmup? (evidence/preparation-warmup? definition preparation)
                                    :preparation-outcome (if (:failure preparation) :failed :completed)))
                           preparations)
        visible      (update-vals executions #(get-visible show-warmups %))
        ids          (group-command-ids command-ids)]
    {:setup-rows (get-setup-rows preparations show-warmups)
     :command-rows (mapv #(get-command-row quantities visible %) ids)
     :phase-rows (into []
                       (keep #(get-phase-row % (get visible %)))
                       evidence/phase-order)
     :memory (get-memory-chart preparations attempts show-warmups)}))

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
