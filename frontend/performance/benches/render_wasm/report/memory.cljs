;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.report.memory
  (:require
   [benches.render-wasm.memory :as memory]
   [benches.render-wasm.report.analysis :as analysis]))

(defn- checkpoint-id
  [{:keys [phase source tag]}]
  [phase source tag])

(defn- get-execution-checkpoints
  [execution limit warmup failed]
  (let [samples (:memory-samples execution)
        groups  (group-by checkpoint-id samples)
        status  (cond
                  warmup :warmup
                  failed :failed
                  :else :measured)
        owner   (select-keys execution [:preparation-id :attempt-id])]
    (map (fn [id]
           {:id id :status status :owner owner :limit limit :samples (get groups id)})
         (distinct (map checkpoint-id samples)))))

(defn- get-checkpoint-report
  [id executions settings]
  (let [measured    (filterv #(= :measured (:status %)) executions)
        diagnostics (into []
                          (mapcat (fn [{:keys [owner limit samples]}]
                                    (keep (fn [{:keys [values invalid-reason]}]
                                            (when-some [reason (or invalid-reason
                                                                   (memory/get-invalid-reason values limit))]
                                              (assoc owner :reason reason)))
                                          samples)))
                          measured)
        repeated    (count (filter #(next (:samples %)) measured))
        unavailable (cond
                      (seq diagnostics) :invalid-sample
                      (pos? repeated) :repeated-tag
                      (empty? measured) :no-measured-samples)
        values      (when-not unavailable
                      (mapv (comp :values first :samples) measured))
        counts      (frequencies (map :status executions))]
    (cond-> {:id id
             :samples (reduce + (map (comp count :samples) executions))
             :measured (get counts :measured 0)
             :warmup (get counts :warmup 0)
             :failed (get counts :failed 0)
             :repeated repeated
             :diagnostics diagnostics}
      unavailable
      (assoc :unavailable unavailable)

      values
      (assoc :statistics
             {:allocator-in-use-bytes (analysis/statistics (mapv :allocator-in-use-bytes values) settings)
              :allocator-free-bytes (analysis/statistics (mapv :allocator-free-bytes values) settings)
              :linear-memory-bytes (analysis/statistics (mapv :linear-memory-bytes values) settings)}))))

(defn get-report
  "Reports checkpoint statistics from one case's saved memory evidence."
  [preparations attempts reuse settings]
  (let [limits      (into {}
                          (map (juxt :preparation-id #(get-in % [:diagnostics :linear-memory-limit-bytes])))
                          preparations)
        get-limit   (comp limits :preparation-id)
        checkpoints (into (into []
                                (mapcat #(get-execution-checkpoints % (get-limit %)
                                                                    (and (not reuse) (:warmup? %))
                                                                    (:failure %)))
                                preparations)
                          (mapcat #(get-execution-checkpoints % (get-limit %) (:warmup? %) (= :failed (:outcome %))))
                          attempts)
        groups      (group-by :id checkpoints)]
    {:linear-memory-limits (into [] (comp (keep get-limit) (distinct)) preparations)
     :checkpoints (mapv #(get-checkpoint-report % (get groups %) settings)
                        (distinct (map :id checkpoints)))}))
