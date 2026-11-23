;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.storage.gc-touched
  "This task is part of the garbage collection process of storage
  objects and is responsible on analyzing the touched objects and mark
  them for deletion if corresponds.

  For example: when file_media_object is deleted, the depending
  storage_object are marked as touched. This means that some files
  that depend on a concrete storage_object are no longer exists and
  maybe this storage_object is no longer necessary and can be eligible
  for elimination. This task periodically analyzes touched objects and
  mark them as freeze (means that has other references and the object
  is still valid) or deleted (no more references to this object so is
  ready to be deleted)."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.metrics :as mtx]
   [app.storage :as sto]
   [app.storage.impl :as impl]
   [integrant.core :as ig]))

(def ^:private sql:has-team-font-variant-refs
  "SELECT ((SELECT EXISTS (SELECT 1 FROM team_font_variant WHERE woff1_file_id = ?)) OR
           (SELECT EXISTS (SELECT 1 FROM team_font_variant WHERE woff2_file_id = ?)) OR
           (SELECT EXISTS (SELECT 1 FROM team_font_variant WHERE otf_file_id = ?)) OR
           (SELECT EXISTS (SELECT 1 FROM team_font_variant WHERE ttf_file_id = ?))) AS has_refs")

(defn- has-team-font-variant-refs?
  [conn {:keys [id]}]
  (-> (db/exec-one! conn [sql:has-team-font-variant-refs id id id id])
      (get :has-refs)))

(def ^:private
  sql:has-file-media-object-refs
  "SELECT ((SELECT EXISTS (SELECT 1 FROM file_media_object WHERE media_id = ?)) OR
           (SELECT EXISTS (SELECT 1 FROM file_media_object WHERE thumbnail_id = ?))) AS has_refs")

(defn- has-file-media-object-refs?
  [conn {:keys [id]}]
  (-> (db/exec-one! conn [sql:has-file-media-object-refs id id])
      (get :has-refs)))

(def ^:private sql:has-profile-refs
  "SELECT ((SELECT EXISTS (SELECT 1 FROM profile WHERE photo_id = ?)) OR
           (SELECT EXISTS (SELECT 1 FROM team WHERE photo_id = ?))) AS has_refs")

(defn- has-profile-refs?
  [conn {:keys [id]}]
  (-> (db/exec-one! conn [sql:has-profile-refs id id])
      (get :has-refs)))

(def ^:private
  sql:has-file-object-thumbnail-refs
  "SELECT EXISTS (SELECT 1 FROM file_tagged_object_thumbnail WHERE media_id = ?) AS has_refs")

(defn- has-file-object-thumbnails-refs?
  [conn {:keys [id]}]
  (-> (db/exec-one! conn [sql:has-file-object-thumbnail-refs id])
      (get :has-refs)))

(def ^:private sql:has-file-thumbnail-refs
  "SELECT EXISTS (SELECT 1 FROM file_thumbnail WHERE media_id = ?) AS has_refs")

(defn- has-file-thumbnails-refs?
  [conn {:keys [id]}]
  (-> (db/exec-one! conn [sql:has-file-thumbnail-refs id])
      (get :has-refs)))

;; Objects in the job-resource bucket are referenced by the resource_id
;; column of job rows (the unified jobs substrate). A live job row of
;; any status keeps the object frozen; once no row references it (the
;; jobs GC deletes expiring/retained rows and marks the object as
;; touched before/at the same time) the object becomes deletable.

(def ^:private sql:has-job-resource-refs
  "SELECT EXISTS (SELECT 1 FROM job WHERE resource_id = ?) AS has_refs")

(defn- has-job-resource-refs?
  "Checks if ANY job row (any status) references the object. Terminal states
  (completed, failed, cancelled, aborted) also freeze the object because the jobs GC
  hasn't run yet to clean them up. Once the jobs GC deletes the row, the
  object becomes eligible for storage GC."
  [conn {:keys [id]}]
  (-> (db/exec-one! conn [sql:has-job-resource-refs id])
      (get :has-refs)))

(def ^:private
  sql:has-upload-session-chunk-refs
  "SELECT EXISTS (SELECT 1 FROM upload_session_chunk WHERE object_id = ?) AS has_refs")

(defn- has-upload-session-chunk-refs?
  [conn {:keys [id]}]
  (-> (db/exec-one! conn [sql:has-upload-session-chunk-refs id])
      (get :has-refs)))

(def sql:exists-file-data-refs
  "SELECT EXISTS (
     SELECT 1 FROM file_data
      WHERE storage_object_id = ?
   ) AS has_refs")

(defn- has-file-data-refs?
  [conn sobject]
  (-> (db/exec-one! conn [sql:exists-file-data-refs (:id sobject)])
      (get :has-refs)))

(def ^:private sql:mark-freeze-in-bulk
  "UPDATE storage_object
      SET touched_at = NULL
    WHERE id = ANY(?::uuid[])")

(defn- mark-freeze-in-bulk
  [conn ids]
  (let [ids (db/create-array conn "uuid" ids)]
    (db/exec-one! conn [sql:mark-freeze-in-bulk ids])))

(def ^:private sql:mark-delete-in-bulk
  "UPDATE storage_object
      SET deleted_at = ?,
          touched_at = NULL
    WHERE id = ANY(?::uuid[])")

(defn- mark-delete-in-bulk
  [conn ids]
  (let [ids (db/create-array conn "uuid" ids)]
    (db/exec-one! conn [sql:mark-delete-in-bulk (ct/now) ids])))

(def ^:private sql:defer-in-bulk
  "UPDATE storage_object
      SET touched_at = ?
    WHERE id = ANY(?::uuid[])")

(defn- defer-in-bulk
  [conn ids timestamp]
  (let [ids (db/create-array conn "uuid" ids)]
    (db/exec-one! conn [sql:defer-in-bulk timestamp ids])))

;; NOTE: A getter that retrieves the key which will be used for group
;; ids; previously we have no value, then we introduced the
;; `:reference` prop, and then it is renamed to `:bucket` and now is
;; string instead. This is implemented in this way for backward
;; comaptibilty.

;; NOTE: we use the "file-media-object" as default value for
;; backward compatibility because when we deploy it we can
;; have old backend instances running in the same time as
;; the new one and we can still have storage-objects created
;; without bucket value.  And we know that if it does not
;; have value, it means :file-media-object.

(defn- lookup-bucket
  [{:keys [id metadata]}]
  (or (some-> metadata :bucket)
      (do
        ;; Only reachable when the metadata column is NULL: the decode
        ;; always sets :bucket on non-nil metadata (0155 also backfills
        ;; NULL columns). Keep working, but make it visible.
        (l/wrn :hint "storage object without bucket metadata, using fallback"
               :id (str id))
        sto/default-bucket)))

(def ^:private sql:lock-storage-objects
  "SELECT id FROM storage_object WHERE id = ANY(?::uuid[]) ORDER BY id FOR UPDATE")

(defn- verify-frozen
  "Re-checks, holding the row locks, that the about-to-freeze objects are
  still referenced. A concurrent purge (mapping delete plus touch) either
  commits before the check and the object moves to deletion, or blocks on
  the lock and its touch wins last, so no touch is ever swallowed by a
  stale freeze. Ids are locked in order to avoid lock-order inversions
  between workers. Returns [still-frozen-ids now-deletable-ids]."
  [conn has-refs? bucket objects]
  (let [by-id  (into {} (map (juxt :id identity)) objects)
        ids    (db/create-array conn "uuid" (sort (keys by-id)))
        locked (into #{} (map :id) (db/exec! conn [sql:lock-storage-objects ids]))]
    (reduce (fn [[frozen deletable] {:keys [id] :as object}]
              (if (and (contains? locked id) (has-refs? conn object))
                [(conj frozen id) deletable]
                (do
                  (l/dbg :id (str id)
                         :status "delete-after-recheck"
                         :bucket bucket)
                  [frozen (conj deletable id)])))
            [#{} #{}]
            objects)))

(defn- process-objects
  [conn has-refs? bucket objects]
  (loop [to-freeze #{}
         to-delete #{}
         objects   (seq objects)]
    (if-let [{:keys [id] :as object} (first objects)]
      (if (has-refs? conn object)
        (do
          (l/dbg :id (str id)
                 :status "freeze"
                 :bucket bucket)
          (recur (conj to-freeze object) to-delete (rest objects)))
        (do
          (l/dbg :id (str id)
                 :status "delete"
                 :bucket bucket)
          (recur to-freeze (conj to-delete id) (rest objects))))
      (let [[frozen deletable] (if (seq to-freeze)
                                 (verify-frozen conn has-refs? bucket to-freeze)
                                 [#{} #{}])
            doomed (into to-delete deletable)]
        (some->> (seq frozen) (mark-freeze-in-bulk conn))
        (some->> (seq doomed) (mark-delete-in-bulk conn))
        [(count frozen) (count doomed)]))))

(def ^:private sql:lock-touched-file-data
  "SELECT id, deleted_at
     FROM storage_object
    WHERE id = ANY(?::uuid[])
      AND status = 'valid'
      AND touched_at <= ?
    ORDER BY id
      FOR NO KEY UPDATE SKIP LOCKED")

(defn- process-file-data
  [conn timestamp objects]
  (let [ids    (db/create-array conn "uuid" (map :id objects))
        locked (db/exec! conn [sql:lock-touched-file-data ids timestamp])
        {marked true live false} (group-by (comp some? :deleted-at) locked)
        ;; In READ COMMITTED this statement sees any attach committed
        ;; before we took the lock. In-flight attaches keep their touch
        ;; for a later scan, and new attaches wait for our decision.
        {frozen true doomed false} (group-by #(has-file-data-refs? conn %) live)
        clear  (into [] (map :id) (concat frozen marked))]
    ;; A touch on an already marked row must not move its deletion date
    ;; or leave it eligible for every iteration of this scan.
    (some->> (seq clear) (mark-freeze-in-bulk conn))
    (some->> (seq doomed) (map :id) (mark-delete-in-bulk conn))
    [(count frozen) (count doomed)]))

;; NOTE: upload-session chunks are 1:1 with their mapping and never
;; shared, but the scan owns the liveness decision anyway: a referenced
;; chunk freezes, so gc-deleted never meets a live NO ACTION reference.
;; The freeze path re-verifies under row locks (see verify-frozen).
(defn- process-bucket
  [conn bucket objects]
  (cond
    (= bucket "file-media-object")       (process-objects conn has-file-media-object-refs? bucket objects)
    (= bucket "team-font-variant")       (process-objects conn has-team-font-variant-refs? bucket objects)
    (= bucket "file-object-thumbnail")   (process-objects conn has-file-object-thumbnails-refs? bucket objects)
    (= bucket "file-thumbnail")          (process-objects conn has-file-thumbnails-refs? bucket objects)
    (= bucket "profile")                 (process-objects conn has-profile-refs? bucket objects)
    (= bucket sto/tempfile-bucket)       (process-objects conn (constantly false) sto/tempfile-bucket objects)
    (= bucket sto/upload-session-bucket) (process-objects conn has-upload-session-chunk-refs? sto/upload-session-bucket objects)
    (= bucket sto/job-resource-bucket)   (process-objects conn has-job-resource-refs? bucket objects)
    (= bucket "organization")            (process-objects conn (constantly false) bucket objects)
    :else
    (ex/raise :type :internal
              :code :unexpected-unknown-reference
              :hint (dm/fmt "unknown reference '%'" bucket))))

(defn- defer-poison
  "Defer corrupt rows by one day in their own transaction, separate from
  the healthy-chunk work."
  [{:keys [::db/conn]} poison-ids]
  (defer-in-bulk conn poison-ids (ct/plus (ct/now) {:days 1})))

(defn process-chunk
  [{:keys [::db/conn ::timestamp] :as cfg} chunk]
  (db/set-tx-isolation cfg :read-committed)
  (let [buckets     (d/group-by lookup-bucket identity #{} chunk)
        [nfo ndo]   (reduce-kv (fn [[nfo ndo] bucket objects]
                                 (let [[nfo' ndo'] (process-bucket conn bucket objects)]
                                   [(+ nfo nfo') (+ ndo ndo')]))
                               [0 0]
                               (dissoc buckets "file-data"))]
    ;; Do not wait for other buckets while holding any file-data locks.
    (if-let [objects (get buckets "file-data")]
      (let [[nfo' ndo'] (process-file-data conn timestamp objects)]
        [(+ nfo nfo') (+ ndo ndo')])
      [nfo ndo])))

(def ^:private sql:get-touched-storage-objects
  "SELECT so.*
     FROM storage_object AS so
    WHERE so.touched_at IS NOT NULL
      AND so.touched_at <= ?
      AND so.status = 'valid'
    ORDER BY touched_at ASC
      FOR UPDATE
     SKIP LOCKED
    LIMIT 10")

(defn- try-decode-row
  "Decode a touched row, capturing corrupt metadata as poison instead
  of aborting the whole chunk. Poison rows are deferred by the caller."
  [row]
  (try
    [:ok (impl/decode-row row)]
    ;; Exception, not Throwable: JVM Errors (OOM, StackOverflow) must
    ;; not be swallowed as a deferrable data problem.
    (catch Exception cause
      (l/err :hint "storage object with corrupt metadata, deferring evaluation"
             :id (str (:id row))
             :cause cause)
      [:poison (:id row)])))

(defn get-chunk
  [conn timestamp]
  (let [grouped (->> (db/exec! conn [sql:get-touched-storage-objects timestamp])
                     (map try-decode-row)
                     (group-by first))]
    {:chunk  (not-empty (mapv second (:ok grouped)))
     :poison (not-empty (mapv second (:poison grouped)))}))

(defn- process-touched
  [{:keys [::db/pool ::mtx/metrics ::timestamp] :as cfg}]
  (loop [freezed 0
         deleted 0]
    (let [{:keys [chunk poison]} (get-chunk pool timestamp)]
      (when (seq poison)
        (mtx/run! metrics :id :storage-gc-poison :inc (count poison))
        (db/tx-run! cfg defer-poison poison))
      ;; Keep draining after a poison-only batch: the deferred rows leave
      ;; the selection and the next batch may hold healthy objects.
      (if (or (seq chunk) (seq poison))
        (let [[nfo ndo] (if (seq chunk)
                          (db/tx-run! cfg process-chunk chunk)
                          [0 0])]
          (jobs/heartbeat cfg)
          (recur (long (+ freezed nfo))
                 (long (+ deleted ndo))))
        {:freeze freezed :delete deleted}))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; HANDLER
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(declare execute-storage-gc-touched)

(defmethod ig/assert-key ::job-def
  [_ params]
  (assert (db/pool? (::db/pool params)) "expect valid storage")
  (assert (mtx/metrics? (::mtx/metrics params)) "expect valid metrics"))

(defmethod ig/expand-key ::job-def
  [k v]
  {k (merge {::min-age (ct/duration {:hours 2})} v)})

(def schema:storage-gc-touched-params
  "Optional :skip-delay processes all touched objects immediately,
  bypassing the min-age threshold (repl-driven deletion cascades)."
  [:map {:closed true}
   [:skip-delay {:optional true} :boolean]])

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name      :storage-gc-touched
   ::jobs/schema    schema:storage-gc-touched-params
   ::jobs/handler
   (fn [_context params]
     (execute-storage-gc-touched cfg params))
   ::jobs/decoder   (sm/decoder schema:storage-gc-touched-params sm/json-transformer)
   ::jobs/validator (sm/validator schema:storage-gc-touched-params)})

(defn execute-storage-gc-touched
  "Plain job handler: analyze the touched storage objects and freeze or
  delete them depending on their references."
  ([cfg] (execute-storage-gc-touched cfg {}))
  ([cfg params]
   (let [threshold (if (:skip-delay params)
                     (ct/now)
                     (ct/minus (ct/now) (::min-age cfg)))]
     (process-touched (assoc cfg ::timestamp threshold)))))
