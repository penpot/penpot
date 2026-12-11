;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.file-data-gc-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.file-changes :as fchanges]
   [app.jobs :as jobs]
   [app.tasks.legacy-purge :as legacy-purge]
   [app.tasks.purge-storage :as purge-storage]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- create-file
  ([profile n]
   (create-file profile n {}))
  ([profile n opts]
   (:id (th/create-file* n (merge {:profile-id (:id profile) :project-id (:default-project-id profile)} opts)))))

(defn- get-row
  [table file-id id]
  (th/db-get table {:file-id file-id :id id} {::db/remove-deleted false}))

(defn- create-snapshot-metadata
  [file-id id deadline]
  (th/db-insert! :file-change {:file-id file-id :id id :kind fchanges/snapshot-kind
                               :label "Snapshot" :deleted-at deadline}))

(defn- create-data
  [file-id id type deadline]
  (th/db-insert! :file-data {:file-id file-id :id id :type type :deleted-at deadline}))

(t/deftest legacy-snapshot-ownership-matches-both-file-and-payload-id
  (let [profile (th/create-profile* 1)
        file-a  (create-file profile 1)
        file-b  (create-file profile 2)
        id      (uuid/next)
        expired (ct/in-past "1h")
        future  (ct/inst (inst-ms (ct/in-future "1h")))]
    (create-snapshot-metadata file-a id future)
    (create-data file-a id "snapshot" expired)
    (create-data file-b id "snapshot" expired)
    (t/is (= {:processed 1} (th/run-task! :file-data-gc)))
    (t/is (= future (:deleted-at (get-row :file-change file-a id))))
    (t/is (some? (get-row :file-data file-a id)))
    (t/is (nil? (get-row :file-data file-b id)))))

(t/deftest a-locked-snapshot-with-metadata-does-not-block-an-unrelated-fragment
  (let [owner     (th/create-profile* 1)
        file-a    (create-file owner 1)
        file-b    (create-file (th/create-profile* 2) 2)
        snapshot  (uuid/next)
        fragment  (uuid/next)
        expired   (ct/in-past "2h")]
    (create-snapshot-metadata file-a snapshot expired)
    (create-data file-a snapshot "snapshot" expired)
    (create-data file-b fragment "fragment" (ct/in-past "1h"))
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/exec-one! cfg ["SELECT id FROM file_data WHERE file_id = ? AND id = ? FOR UPDATE"
                                     file-a snapshot])
                  ;; An unnecessary path check on this snapshot would try
                  ;; to lock this membership and defer the whole batch.
                  (db/exec-one! cfg ["SELECT profile_id FROM team_profile_rel
                                      WHERE team_id = ? AND profile_id = ? FOR UPDATE"
                                     (:default-team-id owner) (:id owner)])
                  (t/is (= {:processed 1} (th/run-task! :file-data-gc {:chunk-size 2})))))
    (t/is (some? (get-row :file-change file-a snapshot)))
    (t/is (some? (get-row :file-data file-a snapshot)))
    (t/is (nil? (get-row :file-data file-b fragment)))))

(t/deftest file-change-metadata-never-owns-fragment-expiry
  (let [file-id (create-file (th/create-profile* 1) 1)
        id      (uuid/next)]
    (th/db-insert! :file-change {:file-id file-id :id id :kind fchanges/revision-kind
                                 :deleted-at (ct/in-future "1h")})
    (create-data file-id id "fragment" (ct/in-past "1h"))
    (t/is (= {:processed 1} (th/run-task! :file-data-gc)))
    (t/is (some? (get-row :file-change file-id id)))
    (t/is (nil? (get-row :file-data file-id id)))))

(t/deftest revision-metadata-protects-only-its-paired-payload
  (let [profile (th/create-profile* 1)
        file-a  (create-file profile 1)
        file-b  (create-file profile 2)
        id      (uuid/next)
        expired (ct/in-past "1h")]
    (th/db-insert! :file-change {:file-id file-a :id id :kind fchanges/revision-kind
                                 :deleted-at expired})
    (create-data file-a id "revision" expired)
    (create-data file-b id "revision" expired)
    (t/is (= {:processed 1} (th/run-task! :file-data-gc)))
    (t/is (some? (get-row :file-data file-a id)))
    (t/is (nil? (get-row :file-data file-b id)))))

(t/deftest a-live-files-main-payload-does-not-expire
  (let [file-id (create-file (th/create-profile* 1) 1)]
    (th/db-update! :file-data {:deleted-at (ct/in-past "1h")} {:file-id file-id :id file-id})
    (t/is (= {:processed 0} (th/run-task! :file-data-gc)))
    (t/is (some? (get-row :file-data file-id file-id)))))

(t/deftest restorable-linked-library-keeps-marked-main-and-fragments
  (let [profile  (th/create-profile* 1)
        library  (create-file profile 1 {:is-shared true})
        consumer (create-file profile 2)
        fragment (uuid/next)
        expired  (ct/in-past "1h")]
    (th/link-file-to-library* {:file-id consumer :library-id library})
    (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id library})
    (th/db-update! :file-data {:deleted-at expired} {:file-id library :id library})
    (create-data library fragment "fragment" expired)
    (t/is (= {:processed 0} (th/run-task! :file-data-gc)))
    (t/is (some? (get-row :file-data library library)))
    (t/is (some? (get-row :file-data library fragment)))
    (t/is (some? (th/db-get :file-library-rel {:file-id consumer :library-file-id library})))))

(t/deftest delayed-snapshot-delete-marks-a-legacy-orphan-for-expiry
  (let [file-id (create-file (th/create-profile* 1) 1)
        id      (uuid/next)
        expired (ct/inst (inst-ms (ct/in-past "1h")))]
    (create-snapshot-metadata file-id id expired)
    (create-data file-id id "snapshot" nil)
    (let [job-id (jobs/submit th/*system* {::jobs/name :delete-object
                                           ::jobs/params {:object :snapshot :file-id file-id :id id
                                                          :deleted-at expired}})
          job    (th/db-get :job {:id job-id})]
      ;; Simulate the old collector removing metadata before the queued mark.
      (th/db-force-delete :file-change {:file-id file-id :id id})
      (t/is (nil? (get-row :file-change file-id id)))
      (t/is (= {:processed 0} (th/run-task! :file-data-gc)))
      (t/is (some? (get-row :file-data file-id id)))
      (t/is (nil? (:deleted-at (get-row :file-data file-id id))))
      (t/is (= "completed" (:status (#'runner/execute-job th/*system* job))))
      (t/is (= expired (:deleted-at (get-row :file-data file-id id))))
      (t/is (= {:processed 1} (th/run-task! :file-data-gc)))
      (t/is (nil? (get-row :file-data file-id id))))))

(t/deftest snapshot-metadata-committed-between-discovery-and-write-protects-payload
  (let [file-id (create-file (th/create-profile* 1) 1)
        id      (uuid/next)
        guard   legacy-purge/get-unblocked-rows]
    (create-data file-id id "snapshot" (ct/in-past "1h"))
    (with-redefs [legacy-purge/get-unblocked-rows
                  (fn [cfg object id-fn rows]
                    (create-snapshot-metadata file-id id nil)
                    (guard cfg object id-fn rows))]
      (t/is (= {:processed 0} (th/run-task! :file-data-gc))))
    (t/is (some? (get-row :file-change file-id id)))
    (t/is (some? (get-row :file-data file-id id)))))

(t/deftest a-failed-file-data-batch-rolls-back-and-later-batches-commit
  (let [file-id (create-file (th/create-profile* 1) 1)
        first   (uuid/next)
        later   (uuid/next)
        ref-id  (:id (th/db-insert! :storage-object {:backend "fs"}))
        touch   purge-storage/touch-released]
    (create-data file-id first "fragment" (ct/in-past "2h"))
    (th/db-update! :file-data {:storage-object-id ref-id :backend "storage"} {:file-id file-id :id first})
    (create-data file-id later "fragment" (ct/in-past "1h"))
    (with-redefs [purge-storage/touch-released (fn [cfg ids]
                                                 (touch cfg ids)
                                                 (when (some #{ref-id} ids)
                                                   (throw (ex-info "file data touch failed" {}))))]
      (t/is (= {:processed 1} (th/run-task! :file-data-gc {:chunk-size 1}))))
    (t/is (some? (get-row :file-data file-id first)))
    (t/is (nil? (get-row :file-data file-id later)))
    (t/is (nil? (:touched-at (th/db-get :storage-object {:id ref-id}))))
    (t/is (= {:processed 1} (th/run-task! :file-data-gc)))
    (t/is (some? (:touched-at (th/db-get :storage-object {:id ref-id}))))))
