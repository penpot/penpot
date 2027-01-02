;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.purge-file-assets
  "Remove only asset rows already marked for deletion whose `deleted_at`
  deadline has passed. Never determine which media are unused.

  Scan media objects, file thumbnails by revision and object thumbnails
  by tag and object ID daily at one cutoff. Tags expire independently.
  Each read-only scan feeds separate write transactions of up to
  `:chunk-size` rows (default 100).

  Lock still-due assets first, then their files, skipping busy rows.
  Ignore deletion marks on files and ancestors. Delete eligible assets
  and touch only the Storage objects they released in the same transaction.
  `:processed` counts deleted rows across all three scans.

  Signal progress between chunks. Eligibility and row locks govern commits,
  not the job lease. Propagate interruptions without undoing earlier chunks;
  skip failed chunks and let a later sweep rediscover remaining rows."
  (:require
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.db :as db]
   [app.features.logical-deletion :as ldel]
   [app.jobs :as jobs]
   [app.storage :as sto]
   [integrant.core :as ig]))

(def ^:private sql:scan-media
  "Buffer only candidate IDs. The write transaction must recheck expiry
  before releasing either storage reference."
  "SELECT id FROM file_media_object
    WHERE deleted_at <= ?
    ORDER BY deleted_at, id")

(def ^:private sql:lock-media
  "Skip busy or revived media and capture both current references under
  lock for storage cleanup."
  "SELECT id, file_id, media_id, thumbnail_id FROM file_media_object
    WHERE id = ANY(?::uuid[]) AND deleted_at <= ?
    ORDER BY id
      FOR UPDATE SKIP LOCKED")

(def ^:private media-objects
  {:table :file-media-object
   :id-cols [[:id "uuid"]]
   :scan-sql sql:scan-media
   :lock-sql sql:lock-media})

(def ^:private sql:scan-thumbnails
  "Keep revisions separate so expiry of an old preview cannot remove a
  newer one for the same file."
  "SELECT file_id, revn FROM file_thumbnail
    WHERE deleted_at <= ?
    ORDER BY deleted_at, file_id, revn")

(def ^:private sql:lock-thumbnails
  "Pair each file with its scanned revision, not every revision in the
  batch. Skip busy previews and recheck expiry under lock."
  "SELECT file_id, revn, media_id FROM file_thumbnail
    WHERE (file_id, revn) IN (SELECT * FROM unnest(?::uuid[], ?::bigint[]))
      AND deleted_at <= ?
    ORDER BY file_id, revn
      FOR UPDATE SKIP LOCKED")

(def ^:private file-thumbnails
  {:table :file-thumbnail
   :id-cols [[:file-id "uuid"] [:revn "int8"]]
   :scan-sql sql:scan-thumbnails
   :lock-sql sql:lock-thumbnails})

(def ^:private sql:scan-object-thumbnails
  "Include the tag because legacy thumbnails for one object can expire
  independently."
  "SELECT file_id, tag, object_id FROM file_tagged_object_thumbnail
    WHERE deleted_at <= ?
    ORDER BY deleted_at, file_id, tag, object_id")

(def ^:private sql:lock-object-thumbnails
  "Match complete keys across the parallel arrays and skip busy rows.
  Only still-expired tags may release their media."
  "SELECT file_id, tag, object_id, media_id FROM file_tagged_object_thumbnail
    WHERE (file_id, tag, object_id) IN (SELECT * FROM unnest(?::uuid[], ?::text[], ?::text[]))
      AND deleted_at <= ?
    ORDER BY file_id, tag, object_id
      FOR UPDATE SKIP LOCKED")

(def ^:private object-thumbnails
  {:table :file-tagged-object-thumbnail
   :id-cols [[:file-id "uuid"] [:tag "text"] [:object-id "text"]]
   :scan-sql sql:scan-object-thumbnails
   :lock-sql sql:lock-object-thumbnails})

(defn- get-id
  "Build the same complete key for buffering and deletion. In particular,
  an object ID can occur under several tags in one file, and only one of
  those thumbnails may have expired."
  [id-cols row]
  ;; Copy the values before a db/plan cursor advances.
  (reduce (fn [id [col]] (assoc id col (get row col))) {} id-cols))

(defn- purge-chunk
  "Recheck the asset deadline and lock the file in the write transaction.
  Use the locked rows, not the scan, for Storage IDs: a thumbnail may have
  changed or become active again. Return zero on a deferred batch, but
  let interruption stop the sweep."
  [cfg cutoff {:keys [table id-cols lock-sql]} rows]
  (try
    (db/tx-run! (assoc cfg ::db/lock-timeout (ct/duration "3s"))
                (fn [{:keys [::db/conn] :as cfg}]
                  (db/disable-deletion-protection conn)
                  (let [params  (into [lock-sql]
                                      (map (fn [[col type]]
                                             (db/create-array conn type (map col rows))))
                                      id-cols)
                        locked  (db/exec! conn (conj params cutoff))
                        allowed (ldel/lock-files-for-cleanup cfg locked)
                        deleted (reduce (fn [deleted row]
                                          (let [result (db/delete! conn table (get-id id-cols row))]
                                            (if (pos? (db/get-update-count result))
                                              (conj deleted row)
                                              deleted)))
                                        [] allowed)]
                    (sto/touch-released cfg
                                        (into #{} (comp (mapcat (juxt :media-id :thumbnail-id))
                                                        (remove nil?))
                                              deleted))
                    (count deleted))))
    (catch Exception cause
      (ex/rethrow-interruption cause)
      (l/err :hint "error purging file asset chunk, deferring it"
             :table table
             :chunk-size (count rows)
             :cause cause)
      0)))

(defn- purge-assets
  "Stream one asset table without holding its write locks for the full
  scan. Each chunk commits independently, so a busy or failed chunk does
  not prevent later candidates from making progress."
  [cfg cutoff chunk-size {:keys [scan-sql id-cols] :as asset}]
  (let [rf (fn
             ([total] total)
             ([total rows]
              (let [deleted (purge-chunk cfg cutoff asset rows)]
                (jobs/heartbeat cfg)
                (+ total deleted))))]
    (db/tx-run! (assoc cfg ::db/read-only true)
                (fn [{:keys [::db/conn]}]
                  (transduce (comp (map (partial get-id id-cols)) (partition-all chunk-size))
                             rf 0 (db/plan conn [scan-sql cutoff] {:fetch-size 100}))))))

(defn- execute
  "Use one expiry cutoff across all asset types so a long media scan
  does not extend the thumbnail expiry window. Count deleted asset rows,
  not the number of distinct blobs they referenced."
  [cfg {:keys [chunk-size] :or {chunk-size 100}}]
  (let [cfg    (db/own-transaction cfg)
        cutoff (ct/now)]
    {:processed (+ (purge-assets cfg cutoff chunk-size media-objects)
                   (purge-assets cfg cutoff chunk-size file-thumbnails)
                   (purge-assets cfg cutoff chunk-size object-thumbnails))}))

(def ^:private schema:params
  [:map {:closed true}
   [:chunk-size {:optional true} [:int {:min 1 :max 100}]]])

(defmethod ig/assert-key ::job-def
  [_ cfg]
  (assert (db/pool? (::db/pool cfg)) "expected a valid database pool")
  (assert (sto/valid-storage? (::sto/storage cfg)) "expected valid storage to be provided"))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name          :purge-file-assets
   ::jobs/schema        schema:params
   ::jobs/result-schema [:map [:processed :int]]
   ::jobs/handler       (fn [_ params] (execute cfg params))
   ::jobs/decoder       (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator     (sm/validator schema:params)})
