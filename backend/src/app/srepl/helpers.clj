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
   [app.features.file-migrations :as fmigr]
   [app.features.file-revisions :as frev]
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

(def ^:private sql:available-admin-snapshots
  ;; Match the administrative visibility predicate in fsnap/load-snapshot
  ;; without loading the payload. Restore rechecks visibility by ID.
  "SELECT id, file_id, label, revn, created_at, created_by
     FROM file_change
    WHERE label IS NOT NULL
      AND created_by = 'admin'
      AND (deleted_at IS NULL OR deleted_at >= ?::timestamptz)")

(defn get-admin-file-snapshots
  "List available administrative backup metadata for one file."
  [cfg file-id]
  (let [sql (str sql:available-admin-snapshots " AND file_id = ? ORDER BY created_at DESC")]
    (db/exec! cfg [sql (ct/now) file-id])))

(defn persist-transition
  [system {:keys [file] :as step} reset-migrations? & [original]]
  (fdata/with-tracked-pointers system
    (let [target  (cond-> (vary-meta file dissoc ::fmg/migrated)
                    original (->> (fdata/reattach-unchanged original)))
          written (bfc/update-file! system target ::bfc/reset-migrations? reset-migrations?)
          file    (fmigr/resolve-applied-migrations system file)]
      (bfc/record-transition system step file written)
      true)))

(defn process-file!
  [system file-id update-fn
   & {:keys [::profile-id ::snapshot-label ::validate? ::with-libraries?]
      :or {validate? true} :as opts}]
  (let [locked   (bfc/get-file system file-id :lock-for-update? true)
        original (fdata/original-pointers (:data locked))
        file     (fdata/realize system locked)

        libs     (when with-libraries?
                   (bfc/get-resolved-file-libraries system file))

        ;; The libraries stay lazy, so the loader must be bound while the
        ;; transformation walks them.
        file'    (fdata/with-pointers system
                   (when file
                     (if with-libraries?
                       (update-fn file libs opts)
                       (update-fn file opts))))
        ;; A custom transformation cannot redirect the locked write,
        ;; change the epoch, or supply a different storage pointer.
        step     (when file'
                   (frev/transition file (merge file (select-keys file' [:data :features :version :migrations]))
                                    :derived/repair))]
    (when step

      (when validate?
        (cfv/validate-file-schema! (:file step)))

      (when (string? snapshot-label)
        (fsnap/create! system file
                       {:label snapshot-label
                        :profile-id profile-id
                        :deleted-at (ct/in-future {:days 30})
                        :created-by "system"}))

      (persist-transition system step
                          (or (::bfc/reset-migrations? opts)
                              (not= (seq (:migrations file)) (seq (:migrations (:file step)))))
                          (when (contains? (:features (:file step)) "fdata/pointer-map")
                            original)))))
