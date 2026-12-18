;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.files.revision-replay
  "Replay persisted revisions on their exact, materialized base."
  (:require
   [app.common.features :as cfeat]
   [app.common.files.change-patches :as patches]
   [app.common.files.changes :as changes]
   [app.common.files.migrations :as fmg]
   [app.common.files.revision-ops :as ops]
   [app.common.transit :as transit]
   [clojure.set :as set]))

(defn- supported-result?
  [{:keys [type version add-features remove-features migrations remove nil-features] :as item}]
  (and (changes/resolved-change? item)
       (changes/valid-change? item)
       (or (not= :patch-file-context type)
           (and (empty? remove) (not nil-features)
                (or (not (contains? item :version)) (= fmg/version version))
                (every? cfeat/supported-features add-features)
                (every? cfeat/supported-features remove-features)
                (or (not (contains? item :migrations))
                    (= fmg/available-migrations (set migrations)))))))

(defn valid-resolved-projection?
  "A replay certificate requires a nonempty vector of materialized final
  values with a context that this reader understands."
  [items]
  (and (vector? items) (seq items)
       (every? supported-result? items)
       (not-any? transit/pointer? (tree-seq coll? seq items))))

(defn apply-changes
  "Apply a resolved projection or read a historical internal vector."
  [file items]
  (if (and (vector? items) (every? changes/resolved-change? items))
    (do
      (when (some transit/pointer? (tree-seq coll? seq items))
        (ops/invalid-revision "unresolved pointer in revision"))
      (changes/process-file-changes file items :exact))
    (ops/apply-internal file items)))

(defn- derive-container
  [section id before after]
  (let [old-objects (:objects before)
        new-objects (:objects after)
        attributes  (dissoc after :objects)
        put         (reduce-kv (fn [result id shape]
                                 (if (= shape (get old-objects id))
                                   result
                                   (assoc result id shape)))
                               {} new-objects)
        removed     (into [] (remove #(contains? new-objects %)) (keys old-objects))]
    (cond-> {:type :revision/patch-container :section section :id id
             :put put :remove removed}
      (not= (dissoc before :objects) attributes)
      (assoc :attributes attributes))))

(defn- derive-records
  [result section before after]
  (let [result (reduce-kv
                (fn [result id value]
                  (let [old (get before id)]
                    (cond
                      (= old value)
                      result

                      (and (#{:pages-index :components} section)
                           (map? (:objects old))
                           (map? (:objects value)))
                      (conj result (derive-container section id old value))

                      :else
                      (conj result {:type :revision/put-record :section section
                                    :id id :value value}))))
                result after)]
    (reduce (fn [result id]
              (if (contains? after id)
                result
                (conj result {:type :revision/remove-record :section section :id id})))
            result (keys before))))

(defn- same-section?
  [before after section]
  (let [old (get before section)
        new (get after section)]
    (and (= (contains? before section) (contains? after section))
         (or (= old new)
             ;; TokensLib uses identity equality. Compare its persisted
             ;; values including the order of sets and themes.
             (and (= :tokens-lib section)
                  (= (transit/encode-str old) (transit/encode-str new)))))))

(defn- same-data?
  [before after]
  (or (identical? before after)
      (and (= (count before) (count after))
           (every? #(same-section? before after %) (keys before)))))

(defn- derive-data
  [before after]
  (let [sections (into (set (keys before)) (keys after))]
    (reduce
     (fn [result section]
       (let [old (get before section)
             new (get after section)]
         (cond
           (not (contains? after section))
           (conj result {:type :revision/remove-section :section section})

           (same-section? before after section)
           result

           (and (contains? patches/record-sections section)
                (map? new) (or (map? old) (seq new)))
           (derive-records result section old new)

           :else
           (conj result {:type :revision/set-section :section section :value new}))))
     [] sections)))

(defn- derive-context
  [before after]
  (cond-> {}
    (not= (:version before) (:version after))
    (assoc :version (:version after))

    (not= (:features before) (:features after))
    (assoc :features (:features after))

    (or (not= (seq (:migrations before)) (seq (:migrations after)))
        (not= (contains? before :migrations) (contains? after :migrations)))
    (assoc :migrations (:migrations after))))

(defn derive-changes
  "Describe only changed content and versioned context. Callers supply
  materialized files with effective migrations, not storage references."
  [before-file after-file]
  (let [context (derive-context before-file after-file)
        items   (cond-> (derive-data (:data before-file) (:data after-file))
                  (seq context) (conj (assoc context :type :revision/context)))
        result  (apply-changes before-file items)]
    (when-not (and (same-data? (:data result) (:data after-file))
                   (empty? (derive-context result after-file)))
      (ops/invalid-revision "incomplete revision changes"))
    items))

(defn- context-patch
  [before after]
  (let [removed (into [] (filter #(and (contains? before %) (not (contains? after %))))
                      [:version :features :migrations])
        old     (or (:features before) #{})
        new     (:features after)]
    (cond-> {}
      (seq removed) (assoc :remove removed)
      (and (contains? after :version) (not= (find before :version) (find after :version)))
      (assoc :version (:version after))
      (and new (not= (:features before) new))
      (assoc :add-features (vec (sort (set/difference new old)))
             :remove-features (vec (sort (set/difference old new))))
      (and (nil? new) (contains? after :features) (not= (find before :features) (find after :features)))
      (assoc :nil-features true)
      (and (contains? after :migrations)
           (or (not= (find before :migrations) (find after :migrations))
               (not= (seq (:migrations before)) (seq (:migrations after)))))
      (assoc :migrations (some-> (:migrations after) vec)))))

(defn derive-resolved
  "Derive final values without running ordinary editor operations twice."
  [before after]
  (let [context (context-patch before after)
        items   (cond-> (patches/derive-data (:data before) (:data after))
                  (seq context) (conj (assoc context :type :patch-file-context)))
        result  (apply-changes before items)]
    (when-not (and (patches/same-data? (:data result) (:data after))
                   (empty? (context-patch result after)))
      (ops/invalid-revision "incomplete resolved changes"))
    items))

(defn apply-revision
  "Replay the canonical commit operations in order. Flatten adjacent
  public changes so touched effects run once. A replacement requires a
  new base and cannot be replayed."
  [file payload]
  (let [commits (:commits payload)]
    (cond
      (contains? payload :replacement)
      (ops/invalid-revision "cannot replay a replacement")

      (not (and (seq commits) (every? #(vector? (:redo-changes %)) commits)))
      (ops/invalid-revision "missing revision commits or redo changes")

      :else
      (ops/apply-operations file (changes/flatten-commit-redo commits)))))

(defn complete-migration
  "Add the runner's file identity and versioned context to emitted content
  changes. Verify the complete redo without deriving a document diff."
  [before after content]
  (let [fields  #(select-keys (:data %) [:id :version])
        data    (patches/diff-fields (fields before) (fields after))
        context (context-patch before after)
        redo     (cond-> content
                   (seq data) (conj (assoc data :type :patch-file-data))
                   (seq context) (conj (assoc context :type :patch-file-context)))
        result   (apply-revision before {:commits [{:redo-changes redo}]})]
    (when-not (and (patches/same-data? (:data result) (:data after))
                   (empty? (context-patch result after)))
      (ops/invalid-revision "incomplete emitted migration"))
    {:redo-changes redo :file result}))
