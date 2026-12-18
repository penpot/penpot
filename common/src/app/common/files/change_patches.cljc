;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.files.change-patches
  "Differences between final values. Never run editor effects here."
  (:require
   [app.common.schema :as sm]
   [app.common.transit :as transit]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [clojure.datafy :refer [datafy]]))

(def record-sections #{:pages-index :components :colors :typographies :media})

(def ^:private data-fields
  #{:id :version :pages :options :plugin-data :tokens-lib
    :tokens-status :own-tokens-status :tokens-source})

(defn disjoint-keys?
  [{assigned :set removed :remove}]
  (and (or (nil? assigned) (map? assigned))
       (or (nil? removed) (vector? removed))
       (= (count removed) (count (set removed)))
       (not-any? #(contains? assigned %) removed)))

(defn- same-field?
  [before k value]
  (let [old (get before k)]
    (and (contains? before k)
         (or (= old value)
             (case k
               ;; TokensStatus compares by identity, but activation is two
               ;; unordered sets of IDs. Library order, in contrast, matters.
               (:tokens-status :own-tokens-status)
               (and (ctos/tokens-status? old) (ctos/tokens-status? value)
                    (= (datafy old) (datafy value)))

               :tokens-lib
               (= (transit/encode-str old) (transit/encode-str value))

               false)))))

(defn same-data?
  [before after]
  (or (identical? before after)
      (and (= (count before) (count after))
           (every? (fn [[k v]] (same-field? before k v)) after))))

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
  (when (not= (find before :applied-tokens) (find after :applied-tokens))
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

(def ^:private schema:tokens
  [:and
   [:map {:closed true}
    [:set {:optional true} [:map-of :keyword :any]]
    [:remove {:optional true} [:vector :keyword]]
    [:empty {:optional true} [:enum :map :nil :absent]]]
   [:fn disjoint-keys?]])

(defn- valid-object?
  [{:keys [page-id component-id op id value tokens] :as change}]
  (and (not= (some? page-id) (some? component-id))
       (disjoint-keys? change)
       (case op
         :modify (and id (not value)
                      (not-any? #{:applied-tokens}
                                (concat (keys (:set change)) (:remove change))))
         :create (and id value (not (or tokens (:set change) (:remove change))))
         :delete (not (or value tokens (:set change) (:remove change)))
         false)))

(def schema:object
  [:and
   [:map {:title "PatchObject" :closed true}
    [:type [:= :patch-obj]]
    [:page-id {:optional true} ::sm/uuid]
    [:component-id {:optional true} ::sm/uuid]
    [:id [:maybe ::sm/uuid]]
    [:op [:enum :create :modify :delete]]
    [:value {:optional true} :map]
    [:set {:optional true} [:map-of :keyword :any]]
    [:remove {:optional true} [:vector :keyword]]
    [:tokens {:optional true} schema:tokens]]
   [:fn valid-object?]])

(defn- derive-entity
  ([target before after id diff]
   (derive-entity target before after id diff not=))
  ([target before after id diff changed?]
   (let [item (assoc target :id id)
         old  (get before id)
         new  (get after id)]
     (cond
       (not (contains? after id)) (assoc item :op :delete)
       (not (contains? before id)) (assoc item :op :create :value new)
       (changed? old new) (into (assoc item :op :modify) (diff old new))))))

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
   (let [target   (assoc target :type :patch-obj)
         diff     (partial diff-object normalized?)
         changed? (if normalized?
                    (fn [old new]
                      (or (not= old new)
                          (some (fn [[k v]] (normalized? k (get old k) v)) new)))
                    not=)]
     (into [] (keep #(derive-entity target before after % diff changed?))
           (ordered-ids before after)))))

(def schema:record
  [:and
   [:map {:title "PatchRecord" :closed true}
    [:type [:= :patch-record]]
    [:section [::sm/one-of record-sections]]
    [:id ::sm/uuid]
    [:op [:enum :create :modify :delete]]
    [:value {:optional true} :map]
    [:set {:optional true} [:map-of :keyword :any]]
    [:remove {:optional true} [:vector :keyword]]
    [:objects-state {:optional true} [:enum :map :nil :absent]]]
   [:fn (fn [{:keys [op value objects-state] :as patch}]
          (and (disjoint-keys? patch)
               (not-any? #{:objects} (concat (keys (:set patch)) (:remove patch)))
               (case op
                 :create (and (some? value) (not (or (:set patch) (:remove patch) objects-state)))
                 :modify (nil? value)
                 :delete (not (or value (:set patch) (:remove patch) objects-state))
                 false)))]])

(def schema:file-data
  (let [field [::sm/one-of data-fields]]
    [:and
     [:map {:title "PatchFileData" :closed true}
      [:type [:= :patch-file-data]]
      [:set {:optional true} [:map-of field :any]]
      [:remove {:optional true} [:vector field]]
      [:sections {:optional true} [:map-of [::sm/one-of record-sections] [:enum :map :nil :absent]]]]
     [:fn disjoint-keys?]]))

(defn- field-state
  [record k]
  (cond
    (map? (get record k)) :map
    (not (contains? record k)) :absent
    (nil? (get record k)) :nil
    :else (throw (ex-info "invalid record collection" {:type :validation :code :invalid-revision}))))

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
  (let [target {:type :patch-record :section section}
        id-key (if (= section :pages-index) :page-id :component-id)]
    (reduce
     (fn [items id]
       (let [item (derive-entity target before after id diff-record)
             old  (:objects (get before id))
             new  (:objects (get after id))]
         (cond-> items
           (and item (or (not= :modify (:op item)) (:set item) (:remove item) (:objects-state item)))
           (conj item)
           (and (= :modify (:op item)) (map? new) (not= old new))
           (into (derive-objects {id-key id} old new)))))
     items (ordered-ids before after))))

(defn derive-data
  [before after]
  (let [attrs    #(apply dissoc % record-sections)
        fields   (diff-fields (attrs before) (attrs after))
        sections (sort record-sections)
        states   (reduce (fn [acc k]
                           (let [state (field-state after k)]
                             (cond-> acc
                               (not= (field-state before k) state) (assoc k state))))
                         {} sections)
        patch    (cond-> fields (seq states) (assoc :sections states))]
    (reduce (fn [items section]
              (let [old (get before section)
                    new (get after section)]
                (if (and (map? new) (not= old new))
                  (derive-section items section old new)
                  items)))
            (cond-> [] (seq patch) (conj (assoc patch :type :patch-file-data)))
            sections)))

(defn- object-path
  [{:keys [page-id component-id]}]
  (if page-id
    [:pages-index page-id :objects]
    [:components component-id :objects]))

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
  [data {:keys [type section op id] :as change}]
  (if op
    (let [entities (if (= :patch-obj type)
                     (get-in data (object-path change))
                     (get data section))]
      (and (map? entities)
           (or (not= :modify op) (map? (get entities id)))))
    true))

(defn- apply-entity
  [entities {:keys [op id value tokens objects-state] :as change}]
  (case op
    :delete (dissoc entities id)
    :create (cond
              (not (contains? entities id)) (assoc entities id value)
              (= value (get entities id)) entities
              :else (throw (ex-info "conflicting creation" {:type :validation :code :id-conflict})))
    :modify (if-let [entity (get entities id)]
              (assoc entities id (cond-> (apply-fields entity change)
                                   tokens (apply-tokens tokens)
                                   objects-state (set-field-state :objects objects-state)))
              entities)))

(defn apply-data
  [data {:keys [type sections section] :as change}]
  (case type
    :patch-file-data (reduce-kv set-field-state (apply-fields data change) sections)
    (:patch-obj :patch-record)
    (let [path (if (= :patch-obj type) (object-path change) [section])]
      (if (map? (get-in data path))
        (update-in data path apply-entity change)
        data))))
