;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.save.scope
  "Local obligations for a previously validated base. No evidence storage,
  repair, or RPC policy belongs here."
  (:require
   [app.common.files.validate :as val]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.types.component :as ctk]
   [app.common.types.file :as ctf]
   [app.common.types.objects-map :as omap]
   [app.common.types.page :as ctp]
   [app.common.types.shape :as cts]
   [app.features.save.delta :as delta]
   [app.features.save.tree :as tree]
   [app.util.pointer-map :as pmap])
  (:import
   clojure.lang.ExceptionInfo))

(def ^:private file-fields
  #{:options :tokens-lib :tokens-status :own-tokens-status :tokens-source})

(def ^:private page-fields
  #{:name :index :default-grids :flows :guides :plugin-data :background
    :background-token :pixel-grid-color :pixel-grid-opacity :comment-thread-positions})

(defn- conforms?
  [check value]
  (try
    (check value)
    true
    (catch ExceptionInfo cause
      ;; A fragment load can fail while checking the non-page fields.
      ;; Only handle a schema rejection of this projection itself.
      (let [{:keys [code ::sm/explain]} (ex-data cause)]
        (if (and (= :data-validation code) (identical? value (:value explain)))
          false
          (throw cause))))))

(defn- same-header?
  "Only :data and :revn are replaced during application. Do not compare
  arbitrary metadata by value or traverse the embedded data here."
  [before after]
  (and (= (count before) (count after))
       (int? (:revn before)) (= (inc (:revn before)) (:revn after))
       (reduce-kv (fn [_ k v]
                    (if (or (#{:data :revn} k)
                            (and (contains? after k) (identical? v (get after k))))
                      true
                      (reduced false)))
                  true before)))

(defn- matching-base?
  [proof before libraries]
  (and (= (:rules proof) (:version val/affected-rules))
       (= (:id proof) (:id before) (get-in before [:data :id]))
       (= (:revn proof) (:revn before))
       (= (:vern proof) (:vern before))
       (= (:version proof) (:version before))
       (= (:features proof) (:features before))
       (contains? (:features before) "components/v2")
       (identical? before (get libraries (:id before)))))

(defn- eligible-page?
  [index id]
  (let [page (get index id)]
    (and (uuid? id) (pmap/pointer-map? page)
         ;; A shared cold page inherits its representation from the proof.
         (or (not (pmap/loaded? page))
             (and (= id (:id page)) (omap/objects-map? (:objects page)))))))

(defn- same-order?
  [budget data {:keys [scope order]}]
  (let [components (:components data)
        selected   (seq (:components scope))]
    (and (or (not selected) (not (pmap/pointer-map? components)) (pmap/loaded? components))
         (not (neg? (vswap! budget - (count (:pages-index data)) (if selected (count components) 0))))
         (= order (val/get-affected-order data scope)))))

(defn- same-scope?
  [proof changes]
  (and (vector? changes) (<= 1 (count changes) (:changes delta/limits))
       (let [{:keys [pages schema] :as scope} (val/get-affected-scope changes)]
         (and (seq schema)
              (= scope (:scope proof))
              (= pages (:tree proof))
              (boolean? (:variants proof))
              (every? schema pages)
              (every? schema (keep :page-id changes))))))

(defn- known-options?
  [options]
  (or (nil? options)
      (and (map? options) (not (pmap/pointer-map? options))
           (<= (count options) 2)
           (every? #{:components-v2 :base-font-size} (keys options)))))

(defn- obligations
  [modified]
  (let [readers (:shape-readers val/affected-rules)]
    (reduce-kv (fn [work id attrs]
                 (reduce (fn [work attr]
                           (update work (get readers attr :unknown) (fnil conj #{}) id))
                         work attrs))
               {:schema (set (keys modified))} modified)))

(defn- valid-shape?
  [objects id]
  (let [shape (get objects id)]
    (and (uuid? id) (= id (:id shape)) (cts/valid-shape? shape))))

(defn- structure-checks
  [budget remaining data page old {:keys [scope variants library-reads]} nodes {:keys [modified removed]}]
  (cond
    (empty? nodes) {}

    (or (not (contains? (:pages scope) (:id page))) (seq (:components scope))
        (not (vector? library-reads)) (seq library-reads))
    nil

    (and (= 1 (count nodes)) (ctk/instance-head? (get (:objects page) (first nodes))))
    (let [id (first nodes)]
      (when (and (not variants) (= #{:shapes} (get modified id))
                 (tree/flat-copy-reorder? budget remaining data page old id))
        {:subtree [id]}))

    (tree/valid-changes? budget remaining old (:objects page) nodes variants)
    {:frame (remove removed nodes)}))

(defn- page-work
  [budget remaining before after {:keys [scope] :as proof} id
   {:keys [added removed modified fields] :as diff}]
  (when (and (contains? (:schema scope) id)
             (every? page-fields fields))
    (let [page    (get-in after [:pages-index id])
          objects (:objects page)
          old     (get-in before [:pages-index id :objects])
          work    (obligations modified)
          nodes   (into (into added removed) (:tree work))
          allowed (if (contains? (:pages scope) id) #{:schema :name :geometry :touched :tree} #{:schema})]
      (when (and (every? allowed (keys work))
                 (every? #(tree/ordinary-name? (get objects %)) (:name work))
                 (every? #(and (tree/slot-free? budget (get old %))
                               (tree/slot-free? budget (get objects %))) (:touched work)))
        (when-let [checks (structure-checks budget remaining after page old proof nodes diff)]
          ;; Project the loaded map, not the tracked pointer, and only
          ;; after the changed entries have passed their own schema.
          (when (and (every? #(valid-shape? objects %) (into (:schema work) added))
                     (or (empty? fields) (conforms? ctp/check-page (assoc @page :objects {}))))
            (cond-> (merge checks (select-keys work [:geometry :touched]))
              (seq added) (update :geometry (fnil into #{}) added))))))))

(defn- valid-effects?
  [budget {:keys [order] :as proof} before after libraries effect]
  (let [data      (:data after)
        remaining (volatile! tree/max-nodes)
        work      (reduce-kv (fn [result id diff]
                               (if-let [checks (page-work budget remaining (:data before) data proof id diff)]
                                 (assoc result id checks)
                                 (reduced nil)))
                             {} (:pages effect))]
    (and work
         (not (next (filter :subtree (vals work))))
         (val/valid-local-checks? after libraries
                                  (keep #(find work %) (:pages order)))
         (or (empty? (:file effect))
             (conforms? ctf/check-file-data (assoc data :pages-index {}))))))

(defn- valid-timestamps?
  [data components]
  (every? (fn [[id fields]]
            (and (= #{:modified-at} fields)
                 (ct/inst? (get-in data [:components id :modified-at]))))
          components))

(defn- get-covered-effect
  [proof before after libraries effect limit]
  (let [old    (:data before)
        new    (:data after)
        budget (volatile! (- limit (:inspected effect)))
        schema (get-in proof [:scope :schema])]
    (when (and (valid-timestamps? new (:components effect))
               (every? file-fields (:file effect))
               (or (not (contains? (:file effect) :options))
                   (and (known-options? (:options old)) (known-options? (:options new))
                        (= (get-in old [:options :components-v2]) (get-in new [:options :components-v2]))))
               (every? #(eligible-page? (:pages-index old) %) schema)
               (every? #(eligible-page? (:pages-index new) %) schema)
               (same-order? budget old proof)
               (same-order? budget new proof)
               (valid-effects? budget proof before after libraries effect))
      (assoc effect :inspected (- (:entries delta/limits) @budget)))))

(defn decide
  "Check the final result of the complete redo. The caller must have
  authenticated the base and its dependencies before supplying proof.
  Only a joint success can replace the two ordinary validators. Pass the
  covered effect to renewal without scanning the page or resetting the
  entry budget a second time."
  [proof before after libraries changes & [on-covered]]
  (let [limit (- (:entries delta/limits) (count before) (count after))]
    (cond
      (not (and (not (neg? limit)) (matching-base? proof before libraries)
                (same-header? before after)))
      {:mode :ordinary :reason :context}

      (not (same-scope? proof changes))
      {:mode :ordinary :reason :scope}

      :else
      (let [effect (delta/detect-batch (:data before) (:data after) changes {:max-entries limit})]
        (if (= :ordinary (:mode effect))
          effect
          (if-let [covered (get-covered-effect proof before after libraries effect limit)]
            (do
              (when on-covered (on-covered covered))
              {:mode :both})
            {:mode :ordinary :reason :effect}))))))
