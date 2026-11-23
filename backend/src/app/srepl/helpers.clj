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
   [app.common.exceptions :as ex]
   [app.common.files.migrations :as fmg]
   [app.common.files.validate :as cfv]
   [app.common.time :as ct]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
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

(def ^:private sql:get-and-lock-team-files
  "SELECT f.id
     FROM file AS f
     JOIN project AS p ON (p.id = f.project_id)
    WHERE p.team_id = ?
      AND p.deleted_at IS NULL
      AND f.deleted_at IS NULL
      FOR UPDATE")

(defn get-team
  [conn team-id]
  (-> (db/get conn :team {:id team-id}
              {::db/remove-deleted false
               ::db/check-deleted false})
      (update :features db/decode-pgarray #{})))

(defn get-and-lock-team-files
  [conn team-id]
  (transduce (map :id) conj []
             (db/plan conn [sql:get-and-lock-team-files team-id])))

(defn reset-file-data!
  "Hardcode replace of the data of one file."
  [system id data]
  (db/tx-run! system
              (fn [system]
                (db/update! system :file
                            {:data data}
                            {:id id}))))


(def ^:private sql:available-admin-snapshots
  ;; Match the operator visibility predicate in fsnap/load-snapshot
  ;; without loading the payload. Restore rechecks visibility by ID.
  "SELECT id, file_id, label, revn, created_at, created_by
     FROM file_change
    WHERE kind = 1
      AND created_by = 'admin'
      AND (deleted_at IS NULL OR deleted_at >= ?::timestamptz)")

(def ^:private sql:available-operator-snapshots
  ;; Operator backups are automatic (`system`) now; legacy rows are `admin`.
  "SELECT id, file_id, label, revn, created_at, created_by
     FROM file_change
    WHERE kind = 1
      AND created_by IN ('system', 'admin')
      AND (deleted_at IS NULL OR deleted_at >= ?::timestamptz)")

(defn get-admin-file-snapshots
  "List available administrative backup metadata for one file."
  [cfg file-id]
  (let [sql (str sql:available-admin-snapshots " AND file_id = ? ORDER BY created_at DESC")]
    (db/exec! cfg [sql (ct/now) file-id])))

(defn- get-team-snapshot-selection
  [conn team-id file-ids label]
  (let [sql        (str sql:available-operator-snapshots " AND file_id = ANY(?) AND label = ?")
        candidates (db/exec! conn [sql (ct/now) (db/create-array conn "uuid" file-ids) label])
        counts     (frequencies (map :file-id candidates))
        missing    (filterv #(not (contains? counts %)) file-ids)
        ambiguous  (filterv #(> (get counts % 0) 1) file-ids)]
    (when (seq missing)
      (ex/raise :type :validation
                :code :incomplete-team-snapshot
                :hint "no available administrative backup with this label for some files"
                :team-id team-id
                :label label
                :file-ids missing))
    (when (seq ambiguous)
      (ex/raise :type :validation
                :code :ambiguous-team-snapshot
                :hint "more than one available administrative backup with this label for some files"
                :team-id team-id
                :label label
                :file-ids ambiguous))
    candidates))

(def ^:private sql:snapshots-with-file
  "WITH files AS (
     SELECT f.id AS file_id,
            (SELECT fc.id
               FROM file_change AS fc
              WHERE fc.label = ?
                AND fc.kind = ?
                AND fc.file_id = f.id
              ORDER BY fc.created_at DESC
              LIMIT 1) AS id
       FROM file AS f
   ) SELECT * FROM files
      WHERE file_id = ANY(?)
        AND id IS NOT NULL")

(defn search-file-snapshots
  "Find the newest snapshot with the given stored label for each file."
  [conn file-ids label]
  (db/exec! conn [sql:snapshots-with-file label fchanges/snapshot-kind
                  (db/create-array conn "uuid" file-ids)]))

(defn take-team-snapshot!
  [system team-id label]
  (let [conn (db/get-connection system)]
    (reduce (fn [result file-id]
              (let [sp (db/savepoint conn "take-team-snapshot")]
                (try
                  (let [file     (bfc/get-file system file-id :realize? true :lock-for-update? true)
                        snapshot (fsnap/create! system file {:label label
                                                             :created-by "system"
                                                             :keep? true})
                        entry    (select-keys snapshot [:file-id :id :revn :label])]
                    (case (:snapshot-result snapshot)
                      :created  (update result :created conj entry)
                      :existing (update result :existing conj entry)
                      (update result :conflict conj entry)))
                  (catch InterruptedException cause
                    (throw cause))
                  (catch Error cause
                    (throw cause))
                  (catch Exception cause
                    (db/rollback! conn sp)
                    (update result :error
                            conj {:file-id file-id
                                  :revn (:revn (db/get* conn :file {:id file-id}))
                                  :label label
                                  :code (or (:code (ex-data cause)) :unexpected)}))
                  (finally
                    (db/release! conn sp)))))
            {:created [] :existing [] :conflict [] :error []}
            (get-and-lock-team-files conn team-id))))

(defn restore-team-snapshot!
  [system team-id label]
  (let [conn      (db/get-connection system)
        file-ids  (get-and-lock-team-files conn team-id)
        snapshots (get-team-snapshot-selection conn team-id file-ids label)]
    (doseq [{:keys [file-id id]} snapshots]
      (fsnap/restore! system file-id id :operator true))
    (count snapshots)))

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
