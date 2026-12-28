;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.file-assets-gc
  (:require
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.storage :as sto]
   [app.tasks.legacy-purge :as legacy-purge]
   [app.tasks.purge-storage :as storage]
   [integrant.core :as ig]))

(def ^:private media-objects
  {:table :file-media-object
   :id-cols [[:id "uuid"]]
   :scan-sql "SELECT id FROM file_media_object
               WHERE deleted_at <= ?
               ORDER BY deleted_at, id"
   :lock-sql "SELECT id, file_id, media_id, thumbnail_id FROM file_media_object
               WHERE id = ANY(?::uuid[]) AND deleted_at <= ?
               ORDER BY id
                 FOR UPDATE SKIP LOCKED"})

(def ^:private file-thumbnails
  {:table :file-thumbnail
   :id-cols [[:file-id "uuid"] [:revn "int8"]]
   :scan-sql "SELECT file_id, revn FROM file_thumbnail
               WHERE deleted_at <= ?
               ORDER BY deleted_at, file_id, revn"
   :lock-sql "SELECT file_id, revn, media_id FROM file_thumbnail
               WHERE (file_id, revn) IN (SELECT * FROM unnest(?::uuid[], ?::bigint[]))
                 AND deleted_at <= ?
               ORDER BY file_id, revn
                 FOR UPDATE SKIP LOCKED"})

(def ^:private object-thumbnails
  {:table :file-tagged-object-thumbnail
   :id-cols [[:file-id "uuid"] [:object-id "text"]]
   :scan-sql "SELECT file_id, object_id FROM file_tagged_object_thumbnail
               WHERE deleted_at <= ?
               ORDER BY deleted_at, file_id, object_id"
   :lock-sql "SELECT file_id, object_id, media_id FROM file_tagged_object_thumbnail
               WHERE (file_id, object_id) IN (SELECT * FROM unnest(?::uuid[], ?::text[]))
                 AND deleted_at <= ?
               ORDER BY file_id, object_id
                 FOR UPDATE SKIP LOCKED"})

(defn- get-id
  [id-cols row]
  ;; Copy the values before a db/plan cursor advances.
  (reduce (fn [id [col]] (assoc id col (get row col))) {} id-cols))

(defn- purge-chunk
  [cfg cutoff {:keys [table id-cols lock-sql]} rows]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn] :as cfg}]
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (db/exec-one! conn ["SET LOCAL lock_timeout = '3s'"])
                  (let [params  (into [lock-sql]
                                      (map (fn [[col type]]
                                             (db/create-array conn type (map col rows))))
                                      id-cols)
                        locked  (db/exec! conn (conj params cutoff))
                        allowed (legacy-purge/get-unblocked-rows cfg :file :file-id locked)
                        deleted (filterv (fn [row]
                                           (pos? (db/get-update-count
                                                  (db/delete! conn table (get-id id-cols row)))))
                                         allowed)]
                    (storage/touch-released cfg
                                            (into #{} (comp (mapcat (juxt :media-id :thumbnail-id))
                                                            (remove nil?))
                                                  deleted))
                    (when jobs/*job-id*
                      (jobs/protect-attempt cfg jobs/*job-id*))
                    (count deleted))))
    (catch InterruptedException cause
      (throw cause))
    (catch Exception cause
      (when (= :interrupt (:type (ex-data cause)))
        (throw cause))
      (l/err :hint "error purging file asset chunk, deferring it"
             :table table
             :chunk-size (count rows)
             :cause cause)
      0)))

(defn- purge-assets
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
  {::jobs/name          :file-assets-gc
   ::jobs/schema        schema:params
   ::jobs/result-schema [:map [:processed :int]]
   ::jobs/handler       (fn [_ params] (execute cfg params))
   ::jobs/decoder       (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator     (sm/validator schema:params)})
