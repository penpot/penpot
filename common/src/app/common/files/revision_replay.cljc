;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.files.revision-replay
  "Replay persisted revisions on their exact, materialized base."
  (:require
   [app.common.exceptions :as ex]
   [app.common.features :as cfeat]
   [app.common.files.change-patches :as patches]
   [app.common.files.changes :as changes]
   [app.common.files.migrations :as fmg]
   [app.common.transit :as transit]
   [app.common.types.file.change :as ctc]
   [clojure.set :as set]))

(defn known-migration-record?
  "An applied data migration or the SREPL media repair receipt.
  The receipt belongs in file context, not in the runnable migration catalog."
  [id]
  (or (contains? fmg/available-migrations id)
      (= "internal/procs/media-refs" id)))

(defn- current-migration-history?
  [migrations]
  (let [recorded (set migrations)]
    (and (set/subset? fmg/available-migrations recorded)
         (every? known-migration-record? recorded))))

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
                    (current-migration-history? migrations))))))

(defn- independent-editor-change?
  [{:keys [type id name] :as change}]
  ;; A title-only page edit has no derived clock, touched pass, or library lookup.
  (and (= :mod-page type) (uuid? id) (string? name)
       (= #{:type :id :name} (set (keys change)))
       (changes/valid-change? change)))

(defn valid-resolved-projection?
  "A resolved effect may include a clock-independent editor edit. Shape
  alone does not prove this complete effect on the writer's exact base."
  [items]
  (and (vector? items) (seq items)
       (some changes/resolved-change? items)
       (every? #(or (supported-result? %) (independent-editor-change? %)) items)
       (not-any? transit/pointer? (tree-seq coll? seq items))))

(defn- apply-items
  [file items mode]
  (when (some transit/pointer? (tree-seq coll? seq items))
    (ex/raise :type :validation :code :invalid-revision :hint "unresolved pointer in revision"))
  (changes/process-file-changes file items mode))

(defn apply-changes
  "Replay established history on its materialized base. The exact file may
  contain legacy damage; verify the changed links separately before delivery."
  [file items]
  (apply-items file items :file))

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

(defn- same-result?
  [result after]
  (and (patches/same-data? (:data result) (:data after))
       (empty? (context-patch result after))))

(defn projection-matches?
  "Check that the complete wire effect reproduces the persisted result."
  [before after items]
  (try
    (same-result? (apply-items before items :exact) after)
    (catch #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core.ExceptionInfo) cause
      (if (#{:validation :assertion} (:type (ex-data cause)))
        false
        (throw cause)))))

(defn stored-effect-matches?
  "Check the scoped stored effect, even when legacy context is not deliverable."
  [before after items]
  (same-result? (apply-changes before items) after))

(defn describe-effect
  "Describe final values from a writer's materialized base and result.
  Deriving this effect does not run the edit or apply its patches again."
  [before after]
  (let [context (context-patch before after)]
    (cond-> (patches/derive-data (:data before) (:data after))
      (seq context) (conj (ctc/patch-context context)))))

(defn valid-effect-links?
  "Validate links changed by a materialized effect against the final data."
  [before after items]
  (try
    (let [before (:data before)
          after  (:data after)
          links  (reduce (fn [links item]
                           (if (= :patch-entry (:type item))
                             (patches/collect-entry-links links before after item)
                             links))
                         {} items)]
      (patches/check-links after links)
      true)
    (catch #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core.ExceptionInfo) cause
      (if (= :invalid-revision (:code (ex-data cause)))
        false
        (throw cause)))))

(defn- derive-effect
  [before after mode]
  (let [items   (describe-effect before after)
        result  (apply-items before items mode)]
    (when-not (same-result? result after)
      (ex/raise :type :validation :code :invalid-revision :hint "incomplete revision changes"))
    items))

(defn derive-changes
  "Derive the exact stored effect for a materialized revision."
  [before after]
  (derive-effect before after :file))

(defn derive-resolved
  "Derive final values and verify the changed links before delivery."
  [before after]
  (derive-effect before after :exact))

(defn apply-revision
  "Replay the canonical commit operations in order. Flatten adjacent
  public changes so touched effects run once. A replacement requires a
  new base and cannot be replayed."
  [file payload]
  (let [commits (:commits payload)]
    (cond
      (contains? payload :replacement)
      (ex/raise :type :validation :code :invalid-revision :hint "cannot replay a replacement")

      (not (and (seq commits) (every? #(vector? (:redo-changes %)) commits)))
      (ex/raise :type :validation :code :invalid-revision :hint "missing revision commits or redo changes")

      :else
      (apply-changes file (vec (changes/skip-validate-changes (changes/flatten-commit-redo commits)))))))

(defn complete-migration
  "Add the runner's file identity and versioned context to emitted content
  changes. Verify the complete redo without deriving a document diff."
  [before after content]
  (let [fields  #(select-keys (:data %) [:id :version])
        data    (patches/diff-fields (fields before) (fields after))
        context (context-patch before after)
        redo     (cond-> content
                   (seq data) (conj (ctc/patch-data data))
                   (seq context) (conj (ctc/patch-context context)))
        result   (apply-changes before redo)]
    (when-not (same-result? result after)
      (ex/raise :type :validation :code :invalid-revision :hint "incomplete emitted migration"))
    {:redo-changes redo :file result}))
