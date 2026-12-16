;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-d
  "Ephemeral evidence for one isolated JVM, one strict save and one leaf edit."
  (:require
   [app.common.files.changes :as cpc]
   [app.common.files.validate :as val]
   [app.common.types.objects-map :as omap]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.rpc.commands.files-update :as save]
   [app.util.pointer-map :as pmap]))

(defn strict-context?
  [cfg skip]
  (and (= :v2 (::save/save-version cfg))
       (not (::save/file-migrated cfg))
       (not skip)
       (every? cf/flags [:file-validation :file-schema-validation])
       (not-any? cf/flags [:soft-file-validation :soft-file-schema-validation :file-catch-up])))

(defn assumed?
  [variant]
  (contains? #{:assumed-ref :assumed-both :b-assumed-ref :b-assumed-both} variant))

(defn ordinary-leaf?
  [objects shape]
  (and (= :rect (:type shape))
       (empty? (:shapes shape))
       (string? (:name shape))
       (not (cts/has-images? shape))
       (#'save/ordinary-shape? objects (:id shape))
       (loop [node shape]
         (and (not-any? #(some? (get node %)) [:variant-id :variant-name :is-variant-container])
              (or (= uuid/zero (:id node))
                  (recur (get objects (:parent-id node))))))))

(defn get-local-storage
  "The main digest covers inline data and the pointer layout. Require every
  immutable fragment to remain local, readable and on the same row version.
  xmin is only an extra invalidation check within this short-lived cluster."
  [{:keys [::db/conn]} {:keys [id data]}]
  (let [pointers (filter pmap/pointer-map? (concat (vals data) (vals (:pages-index data))))
        ids      (into #{} (map pmap/get-id) pointers)]
    (when (every? #(= id (:file-id (meta %))) pointers)
      (let [main (db/exec-one! conn ["SELECT encode(sha256(data), 'hex') AS digest
                                       FROM file_data WHERE file_id=? AND id=? AND type='main'
                                        AND backend='db' AND deleted_at IS NULL" id id])
            rows (db/exec! conn ["SELECT id, xmin::text AS stamp FROM file_data
                                   WHERE file_id=? AND id=ANY(?) AND type='fragment'
                                     AND backend='db' AND data IS NOT NULL AND deleted_at IS NULL"
                                 id (db/create-array conn "uuid" ids)])]
        (when (and (:digest main) (= (count ids) (count rows)))
          {:main (:digest main) :dependencies (into {} (map (juxt :id :stamp)) rows)})))))

(defn- get-storage
  [{:keys [::db/conn] :as cfg} {:keys [id] :as file}]
  (when-not (db/exec-one! conn ["SELECT 1 FROM file_library_rel WHERE file_id=? LIMIT 1" id])
    (get-local-storage cfg file)))

(defn get-evidence
  [cfg file page-id assumed]
  (let [page (get-in file [:data :pages-index page-id])]
    (when (and (= (:id file) (get-in file [:data :id]))
               (contains? (:features file) "components/v2")
               (pmap/pointer-map? page))
      (when-let [storage (if assumed {} (get-storage cfg file))]
        (merge (select-keys file [:id :revn :vern :version :features])
               {:rules :leaf-v1 :page page-id :fragment (pmap/get-id page) :assumed assumed}
               storage)))))

(defn prove
  "Inspect the actual server base and the actual result. Only the explicitly
  assumed mode trusts the processor not to write outside the selected leaf."
  [cfg before after change proof assumed shadow]
  (fdata/with-untracked
    (let [{:keys [page-id id]} change
          path                  [:pages-index page-id :objects]
          expected              (#'save/get-expected-rename (:data before) change)
          objects               (when expected (get-in (:data before) path))]
      (if-not (and (omap/objects-map? objects)
                   (ordinary-leaf? objects (get objects id))
                   (empty? (:media-refs @cpc/*state*)))
        :ineligible
        (let [stamp (get-evidence cfg before page-id assumed)]
          (cond
            (nil? stamp) :unsupported
            (nil? proof) :new
            (not= stamp proof) :stale
            (not= (get-in expected (conj path id)) (get-in (:data after) (conj path id))) :effect
            (and (or (not assumed) shadow) (not (#'save/same-data? expected (:data after)))) :effect
            :else :hit))))))

(defn check-leaf
  [file {:keys [page-id id]}]
  (cts/check-shape (get-in file [:data :pages-index page-id :objects id])))

(defn attempt-hooks
  "Intercept only the first whole-batch validation. Retry, repair and base
  checks retain their normal validators. Publish no proof until commit."
  [bindings issued path max-changes decide validate-hit stamp & [admit-batch? publication]]
  (let [process  @#'save/process-changes-and-validate
        recover  @#'save/repair-or-reject
        validate @#'save/validate-file
        persist  (get bindings #'save/persist-file! save/persist-file!)
        base     (volatile! nil)
        publish  (volatile! nil)]
    (assoc bindings
           #'save/process-changes-and-validate
           (fn [cfg file changes commits skip]
             (vreset! issued nil)
             (vreset! publish nil)
             (vreset! path (cond
                             (not (strict-context? cfg skip)) :unsupported
                             (not (and (<= 1 (count changes) max-changes)
                                       (if admit-batch?
                                         (and (seq commits) (admit-batch? cfg file changes commits))
                                         (= 1 (count commits))))) :batch
                             :else nil))
             (when-not @path (vreset! base [file changes]))
             (try
               (let [result (process cfg file changes commits skip)]
                 (when (some result [::save/rejected ::save/repair ::save/media-relink-changes])
                   (vreset! publish nil))
                 result)
               (finally (vreset! base nil))))
           #'save/repair-or-reject
           (fn [& args]
             ;; An application failure can precede the first validation.
             (vreset! base nil)
             (when (or (nil? @path) (#{:both :ref :new} @path))
               (vreset! path :retry))
             (vreset! publish nil)
             (apply recover args))
           #'save/validate-file
           (fn [cfg file libs changes skip]
             (let [[before batch] @base]
               (vreset! base nil)
               (if-not (and before (identical? batch changes) (strict-context? cfg skip))
                 (validate cfg file libs changes skip)
                 (let [reason (decide cfg before file libs changes)]
                   (vreset! path reason)
                   (if (#{:ref :both} reason)
                     (fdata/with-untracked
                       (validate-hit cfg file libs changes skip))
                     (validate cfg file libs changes skip))
                   (when (#{:ref :both :new :stale} reason)
                     (vreset! publish (if publication (publication changes) (:page-id (first changes)))))))))
           #'save/persist-file!
           (fn [cfg file]
             (let [result (persist cfg file)]
               (when-let [scope @publish]
                 (vreset! publish nil)
                 (when-let [evidence (stamp cfg file scope result)]
                   (db/after-commit #(vreset! issued evidence))))
               result)))))

(defn hooks
  [bindings variant proof issued path shadow]
  (let [assumed  (assumed? variant)
        both     (contains? #{:guarded-both :assumed-both :b-guarded-both :b-assumed-both} variant)
        validate @#'save/validate-file]
    (attempt-hooks
     bindings issued path 1
     (fn [cfg before file _libs changes]
       (let [reason (prove cfg before file (first changes) proof assumed shadow)]
         (if (= :hit reason) (if both :both :ref) reason)))
     (fn [cfg file libs changes skip]
       (when both (check-leaf file (first changes)))
       (cond
         shadow (validate cfg file libs changes skip)
         (not both) (val/validate-file-schema-affected! file changes)))
     (fn [cfg file page-id _] (get-evidence cfg file page-id assumed)))))
