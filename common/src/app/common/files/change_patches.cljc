;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.files.change-patches
  "Differences between final values. Never run editor effects here."
  (:require
   [app.common.data :as d]
   [app.common.time :as ct]
   [app.common.types.file.change :as ctc]
   [app.common.types.objects-map :as omap]
   [app.common.types.shape :as cts]
   [app.common.types.tokens-lib :as tokens]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [clojure.datafy :refer [datafy]]))

(def record-sections ctc/record-sections)

(def disjoint-keys? ctc/disjoint-keys?)

(defn- token-value?
  [value]
  (or (tokens/tokens-lib? value) (tokens/token-set? value)
      (tokens/token-theme? value) (tokens/token? value) (ctos/tokens-status? value)))

(declare same-value?)

(defn- same-encoded-entry?
  [before after id]
  (when (and (omap/objects-map? before) (omap/objects-map? after))
    (when-let [encoded (omap/get-encoded before id)]
      (= encoded (omap/get-encoded after id)))))

(defn- same-field?
  [before k value]
  (let [old (get before k)]
    (and (contains? before k)
         ;; Page and child indexes require vectors. Other historic
         ;; vector normalizations belong to the migration that names them.
         (or (not (contains? #{:pages :shapes} k))
             (= (vector? old) (vector? value)))
         (same-value? old value))))

(defn same-value?
  "Compare model values, excluding metadata and storage representation.
  Collection order and representation matter where the model preserves them."
  [before after]
  (or (identical? before after)
      (cond
        (and (ct/inst? before) (ct/inst? after))
        (= (inst-ms before) (inst-ms after))

        (or (token-value? before) (token-value? after))
        (and (= (type before) (type after))
             (same-value? (datafy before) (datafy after)))

        (and (omap/objects-map? before) (omap/objects-map? after))
        (and (= (count before) (count after))
             (every? (fn [id]
                       (or (same-encoded-entry? before after id)
                           (same-field? before id (get after id))))
                     (keys after)))

        (and (map? before) (map? after))
        (and (= (cts/shape? before) (cts/shape? after))
             (or (= (type before) (type after))
                 (not (or (record? before) (record? after))))
             (= (d/ordered-map? before) (d/ordered-map? after))
             (or (not (d/ordered-map? after)) (= (keys before) (keys after)))
             (= (count before) (count after))
             (every? (fn [[k v]] (same-field? before k v)) after))

        (or (d/ordered-set? before) (d/ordered-set? after))
        (and (d/ordered-set? before) (d/ordered-set? after)
             (same-value? (vec before) (vec after)))

        (and (sequential? before) (sequential? after))
        (loop [old (seq before) new (seq after)]
          (if (and old new)
            (and (same-value? (first old) (first new))
                 (recur (next old) (next new)))
            (= old new)))

        :else (= before after))))

(defn same-data?
  [before after]
  (same-value? before after))

(defn vectorized?
  "Whether the new value is a vector and the old one was not."
  [before after]
  (and (vector? after) (not (vector? before))))

(defn diff-fields
  "Optionally retain representation changes detected by (normalized? k old new)."
  ([before after]
   (diff-fields before after nil))
  ([before after normalized?]
   (let [assigned (reduce-kv (fn [acc k v]
                               (if (and (same-field? before k v)
                                        (not (and normalized? (normalized? k (get before k) v))))
                                 acc
                                 (assoc acc k v)))
                             {} after)
         removed  (sort-by str (remove #(contains? after %) (keys before)))]
     (cond-> {}
       (seq assigned) (assoc :set assigned)
       (seq removed) (assoc :remove (vec removed))))))

(defn apply-fields
  [value {assigned :set removed :remove}]
  (into (reduce dissoc value removed) assigned))

(defn diff-tokens
  [before after]
  (when-not (same-value? (find before :applied-tokens) (find after :applied-tokens))
    (let [tokens (:applied-tokens after)]
      (cond-> (diff-fields (:applied-tokens before) tokens)
        (empty? tokens)
        (assoc :empty (cond
                        (not (contains? after :applied-tokens)) :absent
                        (nil? tokens) :nil
                        :else :map))))))

(defn apply-tokens
  [shape patch]
  (let [tokens (apply-fields (or (:applied-tokens shape) {}) patch)]
    (if (seq tokens)
      (assoc shape :applied-tokens tokens)
      (case (:empty patch)
        :map (assoc shape :applied-tokens {})
        :nil (assoc shape :applied-tokens nil)
        (dissoc shape :applied-tokens)))))

(defn- derive-entity
  [target before after id diff]
  (when-not (same-encoded-entry? before after id)
    (let [item (assoc target :id id)
          old  (get before id)
          new  (get after id)]
      (cond
        (not (contains? after id))
        (ctc/patch-entry item {:op :delete})

        (not (contains? before id))
        (ctc/patch-entry item {:op :create :value new})

        (or (not= (cts/shape? old) (cts/shape? new))
            (and (not (map? old)) (map? new)))
        (ctc/patch-entry item {:op :replace :value new})

        (not (identical? old new))
        (when-let [fields (not-empty (diff old new))]
          (ctc/patch-entry item (assoc fields :op :modify)))))))

(defn- ordered-ids
  [before after]
  (sort-by str (into (set (keys before)) (keys after))))

(defn- diff-object
  [normalized? before after]
  (let [tokens (diff-tokens before after)]
    (cond-> (diff-fields (dissoc before :applied-tokens) (dissoc after :applied-tokens) normalized?)
      tokens (assoc :tokens tokens))))

(defn derive-objects
  "Derive object changes, optionally retaining normalization of selected fields."
  ([target before after]
   (derive-objects target before after nil))
  ([target before after normalized?]
   (let [diff (partial diff-object normalized?)]
     (into [] (keep #(derive-entity target before after % diff))
           (ordered-ids before after)))))

(defn- field-state
  [record k]
  (cond
    (map? (get record k)) :map
    (not (contains? record k)) :absent
    (nil? (get record k)) :nil
    :else :invalid))

(defn- set-field-state
  [record k state]
  (case state
    :map (if (map? (get record k)) record (assoc record k {}))
    :absent (dissoc record k)
    :nil (assoc record k nil)))

(defn- diff-record
  [before after]
  (let [state (field-state after :objects)]
    (cond-> (diff-fields (dissoc before :objects) (dissoc after :objects))
      (not= state (field-state before :objects)) (assoc :objects-state state))))

(defn- derive-section
  [items section before after]
  (let [target {:section section}
        id-key (if (= section :pages-index) :page-id :component-id)]
    (reduce
     (fn [items id]
       (let [item (derive-entity target before after id diff-record)
             old  (:objects (get before id))
             new  (:objects (get after id))]
         (cond-> items
           item
           (conj item)
           (and (contains? #{nil :modify} (:op item)) (map? new) (not (identical? old new)))
           (into (derive-objects {id-key id} (when (map? old) old) new)))))
     items (ordered-ids before after))))

(defn derive-data
  [before after]
  (let [attrs      #(apply dissoc % record-sections)
        fields     (diff-fields (attrs before) (attrs after))
        dropped    (:remove fields)
        nil-fields (into [] (filter #(and (not (ctc/data-fields %)) (nil? (get before %)))) dropped)
        fields     (cond-> fields
                     (seq nil-fields)
                     (-> (assoc :remove-nil nil-fields)
                         (update :remove #(into [] (remove (set nil-fields)) %))))
        sections   (sort record-sections)
        states     (reduce (fn [acc k]
                             (let [state (field-state after k)]
                               (cond-> acc
                                 (not= (field-state before k) state) (assoc k state))))
                           {} sections)
        patch      (cond-> fields (seq states) (assoc :sections states))]
    (reduce (fn [items section]
              (let [old (get before section)
                    new (get after section)]
                (if (and (map? new) (not (identical? old new)))
                  (derive-section items section (when (map? old) old) new)
                  items)))
            (cond-> [] (seq patch) (conj (ctc/patch-data patch)))
            sections)))

(defn- object-path
  [{:keys [page-id component-id] :as change}]
  (if (contains? change :page-id)
    [:pages-index page-id :objects]
    [:components component-id :objects]))

(defn- entry-path
  [{:keys [section] :as change}]
  (if (ctc/object-entry? change)
    (object-path change)
    [section]))

(defn collect-links
  "Remember only the endpoints affected by this object patch. The old
  parent comes from the actual replay base, not the change payload."
  [links before after {:keys [id] :as change}]
  (let [path       (object-path change)
        old        (get (get-in before path) id)
        new        (get (get-in after path) id)
        old-parent (:parent-id old)
        new-parent (:parent-id new)
        moved?     (and id (not= id uuid/zero) (not= old-parent new-parent))
        links      (cond-> links
                     (and moved? old-parent) (update [path old-parent] (fnil conj #{}) id)
                     (and moved? new-parent) (update [path new-parent] (fnil conj #{}) id))]
    (if (and id (not= (:shapes old) (:shapes new)))
      ;; A parent-only repair (0032) can add a missing link. Do not
      ;; revalidate unrelated legacy links that the patch leaves alone.
      (let [from    (frequencies (:shapes old))
            to      (frequencies (:shapes new))
            changed (filter #(not= (get from %) (get to %)) (concat (keys from) (keys to)))]
        (cond-> links
          (seq changed) (update [path id] (fnil into #{}) changed)))
      links)))

(defn collect-entry-links
  "Collect object endpoints written by either an object patch or a complete page or component."
  [links before after {:keys [section op id] :as change}]
  (cond
    (ctc/object-entry? change)
    (collect-links links before after change)

    (and (#{:pages-index :components} section) (#{:create :replace} op))
    (let [target (if (= :pages-index section) {:page-id id} {:component-id id})
          path   (object-path target)
          old    (get-in before path)
          new    (get-in after path)]
      (if (and (map? new) (not (identical? old new)))
        (reduce #(collect-links %1 before after (assoc target :id %2))
                links (ordered-ids (when (map? old) old) new))
        links))

    :else links))

(defn check-links
  "Check both directions after applying all adjacent resolved items."
  [data links]
  (doseq [[[path parent-id] children] links
          :let [objects (get-in data path)
                parent  (get objects parent-id)
                counts  (frequencies (:shapes parent))]
          child-id children]
    (let [linked? (and (not= child-id uuid/zero)
                       (= parent-id (:parent-id (get objects child-id))))]
      ;; A deleted component stores only its own subtree. Its main
      ;; instance may still name a parent outside that subtree.
      (when-not (or (= (get counts child-id 0) (if linked? 1 0))
                    (and (nil? parent) (= :components (first path))
                         (= child-id (get-in data [:components (second path) :main-instance-id]))))
        (throw (ex-info "inconsistent revision parent and child"
                        {:type :validation :code :invalid-revision
                         :parent-id parent-id :child-id child-id}))))))

(defn target-present?
  "Direct application ignores a missing destination. Exact replay must
  distinguish that case from a successful modification."
  [data {:keys [type op id] :as change}]
  (case type
    :patch-entry
    (let [entities (get-in data (entry-path change))]
      (and (map? entities)
           (case op
             :modify (map? (get entities id))
             :replace (contains? entities id)
             :create (not (contains? entities id))
             :delete true)))

    :patch-data
    (every? #(and (contains? data %) (nil? (get data %))) (:remove-nil change))

    true))

(defn- apply-entity
  [entities {:keys [op id value tokens objects-state] :as change}]
  (case op
    :delete (dissoc entities id)
    :replace (if (contains? entities id) (assoc entities id value) entities)
    :create (if (contains? entities id)
              (throw (ex-info "conflicting creation" {:type :validation :code :id-conflict}))
              (assoc entities id value))
    :modify (if-let [entity (get entities id)]
              (assoc entities id (cond-> (apply-fields entity change)
                                   tokens (apply-tokens tokens)
                                   objects-state (set-field-state :objects objects-state)))
              entities)))

(defn apply-data
  [data {:keys [type sections] :as change}]
  (case type
    :patch-data
    (reduce-kv set-field-state
               (apply-fields (reduce dissoc data (:remove-nil change)) change)
               sections)
    :patch-entry
    (let [path (entry-path change)]
      (if (map? (get-in data path))
        (update-in data path apply-entity change)
        data))))
