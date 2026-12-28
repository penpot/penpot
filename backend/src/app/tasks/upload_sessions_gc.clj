;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.upload-sessions-gc
  (:require
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.tasks.profile-purge-data :as profile-data]
   [integrant.core :as ig]))

(def ^:private sql:expired
  "((deleted_at IS NOT NULL AND deleted_at <= ?)
    OR (deleted_at IS NULL AND created_at <= ?))")

(def ^:private sql:get-sessions
  (str "SELECT id FROM upload_session
         WHERE " sql:expired "
         ORDER BY created_at ASC"))

(def ^:private sql:lock-sessions
  (str "SELECT id, profile_id, deleted_at FROM upload_session
         WHERE id = ANY(?::uuid[]) AND " sql:expired "
         FOR UPDATE SKIP LOCKED"))

(defn- purge-chunk
  [cfg ids threshold stalled-threshold]
  (try
    (db/tx-run! cfg
                (fn [{:keys [::db/conn] :as cfg}]
                  (let [ids     (db/create-array conn "uuid" ids)
                        rows    (db/exec! conn [sql:lock-sessions ids threshold stalled-threshold])
                        deleted (reduce (fn [total {:keys [id deleted-at] :as session}]
                                          (if (and (nil? deleted-at)
                                                   (jobs/active-import-for-upload? cfg session))
                                            total
                                            (do
                                              (l/trc :obj "upload-session" :id id)
                                              (+ total (profile-data/purge-upload-session cfg id)))))
                                        0 rows)]
                    (when jobs/*job-id*
                      (jobs/protect-attempt cfg jobs/*job-id*))
                    deleted)))
    (catch InterruptedException cause
      (throw cause))
    (catch Throwable cause
      (when (= :interrupt (:type (ex-data cause)))
        (throw cause))
      (l/err :hint "error purging upload session chunk, skipping it"
             :chunk ids
             :cause cause)
      0)))

(defn- execute
  [cfg chunk-size]
  (let [cfg               (db/own-transaction cfg)
        threshold         (ct/now)
        stalled-threshold (ct/minus threshold {:hours 1})
        rf                (fn ([total] total)
                            ([total ids]
                             (let [deleted (purge-chunk cfg ids threshold stalled-threshold)]
                               (jobs/heartbeat cfg)
                               (+ total deleted))))]
    ;; Only independent expiry belongs here; account deletion reclaims its
    ;; sessions in the profile purge transaction. Copy each ID while its
    ;; cursor row is valid, then recheck expiry in the chunk's write transaction.
    {:processed (db/tx-run! (assoc cfg ::db/read-only true)
                            (fn [{:keys [::db/conn]}]
                              (transduce (comp (map :id) (partition-all chunk-size)) rf 0
                                         (db/plan conn [sql:get-sessions threshold stalled-threshold]
                                                  {:fetch-size 5}))))}))

(defmethod ig/init-key ::job-def
  [_ cfg]
  (let [schema [:map {:closed true}
                [:chunk-size {:optional true} [:int {:min 1 :max 100}]]]]
    {::jobs/name :upload-sessions-gc
     ::jobs/schema schema
     ::jobs/decoder (sm/decoder schema sm/json-transformer)
     ::jobs/validator (sm/validator schema)
     ::jobs/result-schema [:map [:processed :int]]
     ::jobs/handler (fn [_ {:keys [chunk-size] :or {chunk-size 100}}]
                      (execute cfg chunk-size))}))
