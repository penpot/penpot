;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.save.attempt
  "One strict v2 attempt. State belongs to the transaction, never the file."
  (:require
   [app.binfile.common :as-alias bfc]
   [app.common.features :as cfeat]
   [app.common.files.validate :as val]
   [app.common.fressian :as fres]
   [app.common.time :as ct]
   [app.common.types.objects-map :as omap]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.save.delta :as delta]
   [app.features.save.evidence :as evidence]
   [app.features.save.identity :as sid]
   [app.features.save.tree :as tree]
   [app.util.blob :as blob]
   [app.util.pointer-map :as pmap]
   [clojure.set :as set]))

(defn start
  "Compare the effective backend features before the save merges them
  with stored features. Neither a newly inherited nor a lost feature
  can stand in for the original reader context."
  [cfg version file features changes commits skip-validate]
  (when (and (= :v2 version) (sid/get-provider cfg) (seq commits) (not skip-validate)
             (every? cf/flags [:file-validation :file-schema-validation])
             (not-any? cf/flags [:file-catch-up :soft-file-validation :soft-file-schema-validation])
             (= "db" (:backend file) (cf/get :file-data-backend))
             (= features (set/difference (:features file) cfeat/frontend-only-features))
             (every? features ["components/v2" "fdata/pointer-map" "fdata/objects-map"])
             (= 4 (blob/get-encoding-version))
             (not (thread-bound? #'fres/*write-handler-lookup*))
             (not (thread-bound? #'fres/*read-handler-lookup*))
             (<= 1 (count changes) (:changes delta/limits)))
    (let [{:keys [schema] :as scope} (val/get-affected-scope changes)]
      (when (and (seq schema) (every? schema (keep :page-id changes)))
        (volatile! {:scope scope})))))

(defn capture-base
  [{:keys [::state] :as cfg} file]
  (when state
    (let [scope (:scope @state)]
      (vreset! state (when-let [base (evidence/get-base-key cfg file scope)]
                       {:base base :scope scope})))))

(defn- supported-effects?
  [data {:keys [mode file pages components]}]
  ;; Leave changes to arbitrary Fressian fields to ordinary validation.
  ;; The v4 instant reader truncates to milliseconds but preserves the
  ;; only predicate on a component timestamp, ct/inst?.
  (and (= :delta mode) (empty? file)
       (every? (fn [[id {:keys [fields]}]]
                 (or (empty? fields)
                     (and (= #{:name} fields) (string? (get-in data [:pages-index id :name])))))
               pages)
       (every? (fn [[id fields]]
                 (and (= #{:modified-at} fields)
                      (ct/inst? (get-in data [:components id :modified-at]))))
               components)))

(defn acquire
  "Run outside change failure handling, after both strict checks succeeded."
  [{:keys [::state]} original file changes]
  (when-let [{:keys [scope]} (some-> state deref)]
    (fdata/with-untracked
      (let [data   (:data file)
            effect (delta/detect-batch (:data original) data changes)]
        (when (and (supported-effects? data effect)
                   (every? #(let [page (get-in data [:pages-index %])]
                              (and (pmap/loaded? page) (= % (:id page))
                                   (omap/objects-map? (:objects page))))
                           (:schema scope)))
          (when-let [facts (tree/get-facts file scope)]
            (when-not (:external facts)
              (vswap! state assoc
                      :facts (assoc facts :absent-libraries #{} :library-reads [])
                      :order (val/get-affected-order data scope)
                      :effect effect :validated data :written {}))))))))

(defn- observe-pointer
  [state id item result]
  (when @state
    (if (and (true? (:written result)) (nil? (:storage-object-id result))
             (= id (pmap/get-id item)) (not (contains? (:written @state) id)))
      (vswap! state assoc-in [:written id] item)
      (vreset! state nil))))

(defn- matching-pointers?
  [data written]
  (let [pointers (concat (vals data) (vals (:pages-index data)))
        modified (filter #(and (pmap/pointer-map? %) (pmap/modified? %)) pointers)]
    (and (= (count modified) (count written))
         (every? #(identical? % (get written (pmap/get-id %))) modified))))

(defn- observe-encoding
  [state file content]
  (when-let [{:keys [validated written effect scope order]} @state]
    (when (and (identical? validated (:data file))
               (matching-pointers? validated written))
      (fdata/with-untracked
        ;; Decode only the main payload, never the page blobs. Fressian can
        ;; turn an array map into a hash map and change referential order.
        (let [cold (blob/decode content)]
          (when (and (or (empty? (:components scope)) (not (pmap/pointer-map? (:components cold))))
                     (= order (val/get-affected-order cold scope))
                     (delta/compacted-entries-match? validated effect))
            (vswap! state assoc :saved file)))))))

(defn observe-persistence
  [cfg state]
  (if (:facts (some-> state deref))
    (assoc cfg ::fdata/on-persist-pointer (partial observe-pointer state)
           ::bfc/on-encode (partial observe-encoding state))
    cfg))

(defn publish-after-commit
  [cfg state result]
  (when-let [{:keys [base saved facts written]} (some-> state deref)]
    (when (and saved (nil? (:storage-object-id result)))
      (when-let [publish (evidence/prepare-publication cfg saved result base written facts)]
        (db/after-commit publish)))))
