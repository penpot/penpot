;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.file-data-gc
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

(def ^:private sql:residual
  "((d.type NOT IN ('snapshot', 'revision') OR NOT EXISTS (
       SELECT 1 FROM file_change AS c WHERE c.file_id = d.file_id AND c.id = d.id))
    AND (d.type <> 'main' OR NOT EXISTS (
       SELECT 1 FROM file AS f WHERE f.id = d.file_id AND f.deleted_at IS NULL)))")

(def ^:private sql:get-expired-data
  (str "SELECT d.file_id, d.id FROM file_data AS d
         WHERE d.deleted_at <= ? AND " sql:residual "
         ORDER BY d.deleted_at, d.file_id, d.id"))

(def ^:private sql:lock-expired-data
  (str "SELECT d.id FROM file_data AS d
         WHERE d.file_id = ? AND d.id = ANY(?::uuid[]) AND d.deleted_at <= ?
           AND " sql:residual "
         ORDER BY d.id
           FOR UPDATE OF d SKIP LOCKED"))

(def ^:private sql:delete-data
  (str "DELETE FROM file_data AS d
         WHERE d.file_id = ? AND d.id = ANY(?::uuid[])
           AND " sql:residual "
         RETURNING d.storage_object_id"))

(defn- delete-expired-data
  [conn cutoff file-id rows]
  (let [ids    (db/create-array conn "uuid" (map :id rows))
        locked (db/exec! conn [sql:lock-expired-data file-id ids cutoff])]
    (when (seq locked)
      ;; The file path is locked before the payload. Snapshot creation takes
      ;; the exclusive file lock or uses a fresh ID; legacy snapshot jobs only
      ;; update metadata. Recheck for metadata without locking it: snapshot
      ;; writers and history GC lock file_change before touching file_data.
      (let [ids (db/create-array conn "uuid" (map :id locked))]
        (db/exec! conn [sql:delete-data file-id ids])))))

(defn- purge-chunk
  [cfg cutoff rows]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn] :as cfg}]
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (db/exec-one! conn ["SET LOCAL lock_timeout = '3s'"])
                  (let [allowed (legacy-purge/get-unblocked-rows cfg :file :file-id rows)
                        ;; Use a constant file_id per statement so PostgreSQL
                        ;; can prune file_data and file_change partitions.
                        deleted (into []
                                      (mapcat (fn [[file-id rows]]
                                                (delete-expired-data conn cutoff file-id rows)))
                                      (sort-by key (group-by :file-id allowed)))]
                    (storage/touch-released cfg (into #{} (keep :storage-object-id) deleted))
                    (count deleted))))
    (catch Exception cause
      (l/err :hint "error purging file data chunk, deferring it"
             :chunk-size (count rows)
             :cause cause)
      0)))

(defn- get-key
  [row]
  {:file-id (:file-id row) :id (:id row)})

(defn- execute
  [cfg {:keys [chunk-size] :or {chunk-size 100}}]
  (let [cfg    (db/own-transaction cfg)
        cutoff (ct/now)
        rf     (fn
                 ([total] total)
                 ([total rows]
                  (let [deleted (purge-chunk cfg cutoff rows)]
                    (jobs/heartbeat cfg)
                    (+ total deleted))))]
    {:processed (db/tx-run! (assoc cfg ::db/read-only true)
                            (fn [{:keys [::db/conn]}]
                              (transduce (comp (map get-key) (partition-all chunk-size))
                                         rf 0 (db/plan conn [sql:get-expired-data cutoff]
                                                       {:fetch-size 100}))))}))

(def ^:private schema:params
  [:map {:closed true}
   [:chunk-size {:optional true} [:int {:min 1 :max 100}]]])

(defmethod ig/assert-key ::job-def
  [_ cfg]
  (assert (db/pool? (::db/pool cfg)) "expected a valid database pool")
  (assert (sto/valid-storage? (::sto/storage cfg)) "expected valid storage to be provided"))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name          :file-data-gc
   ::jobs/schema        schema:params
   ::jobs/result-schema [:map [:processed :int]]
   ::jobs/handler       (fn [_ params] (execute cfg params))
   ::jobs/decoder       (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator     (sm/validator schema:params)})
