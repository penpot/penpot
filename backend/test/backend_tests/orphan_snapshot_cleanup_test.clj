;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.orphan-snapshot-cleanup-test
  (:require
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.storage.schema :as stsch]
   [backend-tests.helpers :as th]
   [backend-tests.runbook :as runbook]
   [clojure.string :as str]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- create-file
  []
  (let [profile (th/create-profile* 1 {:is-active true})]
    (:id (th/create-file* 1 {:profile-id (:id profile)
                             :project-id (:default-project-id profile)}))))

(defn- get-statements
  [file-id ids]
  (runbook/get-statements "### Offline orphan snapshot cleanup"
                          {"<file-id>" (str file-id)
                           "<approved-snapshot-id>" (str/join "," ids)}))

(defn- run-batch
  [file-id ids & {:as opts}]
  (runbook/run-transaction th/*system* (get-statements file-id ids) opts))

(defn- get-data
  [file-id id]
  (th/db-get :file-data {:file-id file-id :id id} {::db/remove-deleted false}))

(t/deftest deletes-only-selected-unpaired-snapshots-in-one-file
  (let [profile   (th/create-profile* 1 {:is-active true})
        params    {:profile-id (:id profile) :project-id (:default-project-id profile)}
        file-id   (:id (th/create-file* 1 params))
        other     (:id (th/create-file* 2 params))
        base-id   (:base-source-change-id (th/db-get :file-change {:file-id file-id :kind 2 :revn 0}))
        orphan    (uuid/next)
        paired    (uuid/next)
        unlisted  (uuid/next)
        elsewhere (uuid/next)
        fragment  (uuid/next)
        revision  (uuid/next)
        future    (uuid/next)]
    (doseq [id [orphan paired unlisted]]
      (th/db-insert! :file-data {:file-id file-id :id id :type "snapshot"}))
    (th/db-insert! :file-change {:file-id file-id :id paired :kind 2 :revn 1})
    (th/insert-history {:file-id other :id orphan :kind 1 :revn 1 :label "Other"})
    (th/db-insert! :file-data {:file-id other :id elsewhere :type "snapshot"})
    (th/db-insert! :file-data {:file-id file-id :id fragment :type "fragment"})
    (th/db-insert! :file-data {:file-id file-id :id revision :type "revision"})
    (th/db-insert! :file-data {:file-id file-id :id future :type "future"})
    (let [selected [orphan paired elsewhere file-id base-id fragment revision future]]
      (t/is (empty? (run-batch file-id (repeat 1001 orphan))))
      (t/is (= [{:file-id file-id :snapshot-id orphan}] (run-batch file-id selected)))
      (t/is (nil? (get-data file-id orphan)))
      (t/is (every? #(some? (get-data file-id %))
                    [file-id base-id paired unlisted fragment revision future]))
      (t/is (some? (get-data other orphan)))
      (t/is (some? (get-data other elsewhere)))
      (t/is (empty? (run-batch file-id selected))))))

(t/deftest rollback-restores-deletion-and-storage-touch
  (let [file-id (create-file)
        id      (uuid/next)
        blob    (:id (th/db-insert! :storage-object {:backend "fs"}))]
    (th/db-insert! :file-data {:file-id file-id :id id :type "snapshot" :storage-object-id blob})
    (th/db-update! :storage-object {:touched-at nil} {:id blob})
    (t/is (= [id] (mapv :snapshot-id (run-batch file-id [id] :rollback true))))
    (t/is (some? (get-data file-id id)))
    (t/is (nil? (:touched-at (th/db-get :storage-object {:id blob}))))
    (run-batch file-id [id])
    (t/is (nil? (get-data file-id id)))
    (t/is (some? (:touched-at (th/db-get :storage-object {:id blob}))))))

(t/deftest shared-storage-remains-referenced
  (let [file-id (create-file)
        orphan  (uuid/next)
        paired  (uuid/next)
        blob    (:id (th/db-insert! :storage-object
                                    {:backend "fs"
                                     :metadata (stsch/encode-metadata
                                                {:bucket "file-data" :content-type "application/octet-stream"
                                                 :file-id file-id :id orphan})}))]
    (th/db-insert! :file-data {:file-id file-id :id orphan :type "snapshot" :storage-object-id blob})
    (th/db-insert! :file-data {:file-id file-id :id paired :type "snapshot" :storage-object-id blob})
    (th/db-insert! :file-change {:file-id file-id :id paired :kind 1 :revn 1 :label "Version"})
    (run-batch file-id [orphan paired])
    (t/is (nil? (get-data file-id orphan)))
    (t/is (= blob (:storage-object-id (get-data file-id paired))))
    (th/run-task! :storage-gc-touched {:skip-delay true})
    (t/is (nil? (:deleted-at (th/db-get :storage-object {:id blob} {::db/remove-deleted false}))))))

(t/deftest concurrent-metadata-writer-forces-retry-and-is-revalidated
  (let [file-id (create-file)
        id      (uuid/next)
        ready   (promise)
        release (promise)]
    (th/db-insert! :file-data {:file-id file-id :id id :type "snapshot"})
    (let [writer (future
                   (db/tx-run! th/*system*
                               (fn [{:keys [::db/conn]}]
                                 (db/exec! conn ["INSERT INTO file_change (file_id, id, kind, revn) VALUES (?, ?, 2, 1)"
                                                 file-id id])
                                 (deliver ready true)
                                 (when (= ::timeout (deref release 15000 ::timeout))
                                   (throw (ex-info "Timed out" {}))))))]
      (try
        (t/is (= true (deref ready 10000 ::timeout)))
        (t/is (thrown? Exception (run-batch file-id [id])))
        (finally (deliver release true)))
      (t/is (nil? (deref writer 10000 ::timeout))))
    (t/is (empty? (run-batch file-id [id])))
    (t/is (some? (get-data file-id id)))))

(t/deftest cleanup-locks-exclude-writes-to-both-partitions
  (let [file-id (create-file)
        id      (uuid/next)
        ready   (promise)
        release (promise)]
    (th/db-insert! :file-data {:file-id file-id :id id :type "snapshot"})
    (th/db-insert! :file-change {:file-id file-id :id id :kind 1 :revn 1 :label "Version"})
    (let [data-table   (:partition (db/exec-one! th/*pool* ["SELECT tableoid::regclass::text AS partition FROM file_data WHERE file_id = ? AND id = ?" file-id id]))
          change-table (:partition (db/exec-one! th/*pool* ["SELECT tableoid::regclass::text AS partition FROM file_change WHERE file_id = ? AND id = ?" file-id id]))
          cleanup      (future
                         (db/tx-run! th/*system*
                                     (fn [{:keys [::db/conn]}]
                                       (doseq [sql (subvec (get-statements file-id [id]) 1 4)]
                                         (db/exec! conn [sql]))
                                       (deliver ready true)
                                       (when (= ::timeout (deref release 15000 ::timeout))
                                         (throw (ex-info "Timed out" {}))))))]
      (try
        (t/is (= true (deref ready 10000 ::timeout)))
        (doseq [table [data-table change-table]]
          (t/is (thrown? Exception
                         (db/tx-run! th/*system*
                                     (fn [{:keys [::db/conn]}]
                                       (db/exec! conn ["SET LOCAL lock_timeout = '100ms'"])
                                       (db/exec! conn [(str "UPDATE " table " SET deleted_at = NULL WHERE file_id = ? AND id = ?")
                                                       file-id id]))))))
        (finally (deliver release true)))
      (t/is (nil? (deref cleanup 10000 ::timeout))))))
