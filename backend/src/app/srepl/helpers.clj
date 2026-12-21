;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.srepl.helpers
  "A  main namespace for server repl."
  (:refer-clojure :exclude [parse-uuid])
  (:require
   [app.binfile.common :as bfc]
   [app.common.data :as d]
   [app.common.files.migrations :as fmg]
   [app.common.files.validate :as cfv]
   [app.common.time :as ct]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-branches :as fbranches]
   [app.features.file-snapshots :as fsnap]
   [app.system :as sys]))

(def ^:dynamic *system* nil)

(defn println!
  [& params]
  (locking println
    (apply println params)))

(defn get-current-system
  []
  *system*)

(defn parse-uuid
  [v]
  (if (string? v)
    (d/parse-uuid v)
    v))

(defn get-file
  "Get the migrated data of one file."
  ([id]
   (get-file (or *system* sys/system) id))
  ([system id]
   (db/run! system bfc/get-file id)))

(defn get-raw-file
  "Get the migrated data of one file."
  ([id] (get-raw-file (or *system* sys/system) id))
  ([system id]
   (db/run! system
            (fn [system]
              (bfc/get-file system id :decode? false)))))

(defn update-team!
  [system {:keys [id] :as team}]
  (let [conn   (db/get-connection system)
        params (-> team
                   (update :features db/encode-pgarray conn "text")
                   (dissoc :id))]
    (db/update! conn :team
                params
                {:id id})
    team))

(defn get-team
  [conn team-id]
  (-> (db/get conn :team {:id team-id}
              {::db/remove-deleted false
               ::db/check-deleted false})
      (update :features db/decode-pgarray #{})))

(defn reset-file-data!
  "Hardcode replace of the data of one file."
  [system id data]
  (db/tx-run! system
              (fn [system]
                (db/update! system :file
                            {:data data}
                            {:id id}))))


(def ^:private sql:available-admin-snapshots
  ;; Match the administrative visibility predicate in fsnap/load-snapshot
  ;; without loading the payload. Restore rechecks visibility by ID.
  "SELECT id, file_id, label, revn, created_at, created_by
     FROM file_change
    WHERE file_id = ?
      AND branch_id = ?
      AND label IS NOT NULL
      AND created_by = 'admin'
      AND (deleted_at IS NULL OR deleted_at >= ?::timestamptz)
    ORDER BY created_at DESC")

(defn get-admin-file-snapshots
  "List available administrative backups from the file's default branch."
  [cfg file-id]
  (db/exec! cfg [sql:available-admin-snapshots file-id fbranches/default-branch-id (ct/now)]))

(defn mark-migrated!
  "A helper that inserts an entry in the file migration table for make
  file migrated for the specified migration label."
  [system file-id label]
  (db/insert! system :file-migration
              {:file-id file-id
               :name label}
              {::db/return-keys false}))

(defn process-file!
  [system file-id update-fn
   & {:keys [::profile-id ::snapshot-label ::validate? ::with-libraries?]
      :or {validate? true} :as opts}]
  (let [file  (bfc/get-file system file-id
                            :lock-for-update? true
                            :realize? true)

        libs  (when with-libraries?
                (bfc/get-resolved-file-libraries system file))

        ;; The libraries stay lazy, so the loader must be bound while the
        ;; transformation walks them.
        file' (fdata/with-pointers system
                (when file
                  (if with-libraries?
                    (update-fn file libs opts)
                    (update-fn file opts))))]

    (when (and (some? file')
               (or (fmg/migrated? file)
                   (not (identical? file file'))))

      (when validate?
        (cfv/validate-file-schema! file'))

      (when (string? snapshot-label)
        (fsnap/create! system file
                       {:label snapshot-label
                        :profile-id profile-id
                        :deleted-at (ct/in-future {:days 30})
                        :created-by "system"}))

      (let [file' (update file' :revn inc)]
        (bfc/update-file! system file' ::bfc/reset-migrations? (::bfc/reset-migrations? opts))
        true))))
