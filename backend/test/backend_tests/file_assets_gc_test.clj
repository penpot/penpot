;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.file-assets-gc-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.storage :as sto]
   [app.tasks.purge-storage :as purge-storage]
   [backend-tests.helpers :as th]
   [backend-tests.job-attempt-fixture :as attempt]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset th/clean-storage)

(defn- create-file
  [profile n]
  (:id (th/create-file* n {:profile-id (:id profile)
                           :project-id (:default-project-id profile)})))

(defn- create-blob
  [bucket]
  (:id (sto/put-object! (::sto/storage th/*system*)
                        {::sto/content (sto/content (str (uuid/next)))
                         :content-type "application/octet-stream"
                         :bucket (name bucket)})))

(defn- create-media
  [file-id media-id thumbnail-id deadline]
  (let [row (th/create-file-media-object* {:file-id file-id :media-id media-id})]
    (th/db-update! :file-media-object {:thumbnail-id thumbnail-id :deleted-at deadline} {:id (:id row)})
    (select-keys row [:id])))

(defn- create-thumbnail
  [table key media-id deadline]
  (th/db-insert! table (assoc key :media-id media-id :deleted-at deadline))
  key)

(defn- get-row
  [table key]
  (th/db-get table key {::db/remove-deleted false}))

(defn- get-blob
  [id]
  (get-row :storage-object {:id id}))

(t/deftest expired-media-releases-both-references-but-shared-bytes-stay-live
  (let [profile   (th/create-profile* 1)
        file-a    (create-file profile 1)
        file-b    (create-file profile 2)
        media-id  (create-blob :file-media-object)
        thumb-id  (create-blob :file-media-object)
        expired   (create-media file-a media-id thumb-id (ct/in-past "1h"))
        retained  (create-media file-b media-id nil nil)]
    (t/is (= {:processed 1} (th/run-task! :file-assets-gc)))
    (t/is (nil? (get-row :file-media-object expired)))
    (t/is (= media-id (:media-id (get-row :file-media-object retained))))
    (t/is (some? (:touched-at (get-blob media-id))))
    (t/is (some? (:touched-at (get-blob thumb-id))))
    (th/run-task! :storage-gc-touched {:skip-delay true})
    (let [storage (::sto/storage th/*system*)
          object  (sto/get-object storage media-id)]
      (t/is (some? object))
      (when object
        (t/is (bytes? (sto/get-object-bytes storage object)))))))

(t/deftest file-thumbnail-expiry-matches-both-file-and-revision
  (let [profile  (th/create-profile* 1)
        file-a   (create-file profile 1)
        file-b   (create-file profile 2)
        blob-id  (create-blob :file-thumbnail)
        expired  (create-thumbnail :file-thumbnail {:file-id file-a :revn 1} blob-id (ct/in-past "1h"))
        newer    (create-thumbnail :file-thumbnail {:file-id file-a :revn 2} blob-id (ct/in-future "1h"))
        same-rev (create-thumbnail :file-thumbnail {:file-id file-b :revn 1} blob-id nil)]
    (t/is (= {:processed 1} (th/run-task! :file-assets-gc)))
    (t/is (nil? (get-row :file-thumbnail expired)))
    (t/is (some? (get-row :file-thumbnail newer)))
    (t/is (some? (get-row :file-thumbnail same-rev)))
    (t/is (some? (:touched-at (get-blob blob-id))))))

(t/deftest object-thumbnail-expiry-matches-both-file-and-object
  (let [profile    (th/create-profile* 1)
        file-a     (create-file profile 1)
        file-b     (create-file profile 2)
        table      :file-tagged-object-thumbnail
        blob-id    (create-blob :file-object-thumbnail)
        expired    (create-thumbnail table {:file-id file-a :object-id "frame-1"} blob-id (ct/in-past "1h"))
        newer      (create-thumbnail table {:file-id file-a :object-id "frame-2"} blob-id (ct/in-future "1h"))
        same-frame (create-thumbnail table {:file-id file-b :object-id "frame-1"} blob-id nil)]
    (t/is (= {:processed 1} (th/run-task! :file-assets-gc)))
    (t/is (nil? (get-row table expired)))
    (t/is (some? (get-row table newer)))
    (t/is (some? (get-row table same-frame)))
    (t/is (some? (:touched-at (get-blob blob-id))))))

(t/deftest a-thumbnail-reactivated-after-discovery-is-kept
  (let [file-id (create-file (th/create-profile* 1) 1)
        blob-id (create-blob :file-thumbnail)
        key     (create-thumbnail :file-thumbnail {:file-id file-id :revn 1} blob-id (ct/in-past "1h"))
        plan    db/plan]
    (with-redefs [db/plan (fn [& args]
                            ;; Run the committed reactivation between the scan
                            ;; reading the row and the write transaction.
                            (eduction (map (fn [row]
                                             (th/db-update! :file-thumbnail {:deleted-at nil} key)
                                             row))
                                      (apply plan args)))]
      (t/is (= {:processed 0} (th/run-task! :file-assets-gc))))
    (t/is (= blob-id (:media-id (get-row :file-thumbnail key))))
    (t/is (nil? (:deleted-at (get-row :file-thumbnail key))))
    (t/is (nil? (:touched-at (get-blob blob-id))))))

(t/deftest a-restorable-file-keeps-its-marked-assets
  (let [file-id (create-file (th/create-profile* 1) 1)
        due     (ct/in-past "1h")
        blob-id (create-blob :file-media-object)
        media   (create-media file-id blob-id nil due)
        thumb   (create-thumbnail :file-thumbnail {:file-id file-id :revn 1} blob-id due)
        object  (create-thumbnail :file-tagged-object-thumbnail {:file-id file-id :object-id "frame-1"} blob-id due)]
    (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id file-id})
    (t/is (= {:processed 0} (th/run-task! :file-assets-gc)))
    (t/is (some? (get-row :file-media-object media)))
    (t/is (some? (get-row :file-thumbnail thumb)))
    (t/is (some? (get-row :file-tagged-object-thumbnail object)))
    (t/is (nil? (:touched-at (get-blob blob-id))))))

(t/deftest rolled-back-asset-batches-do-not-stall-later-batches
  (let [file-id (create-file (th/create-profile* 1) 1)
        old     (ct/in-past "2h")
        due     (ct/in-past "1h")
        blocked (create-blob :file-media-object)
        free    (create-blob :file-media-object)
        table   :file-tagged-object-thumbnail
        failed  [[:file-media-object (create-media file-id blocked nil old)]
                 [:file-thumbnail (create-thumbnail :file-thumbnail {:file-id file-id :revn 1} blocked old)]
                 [table (create-thumbnail table {:file-id file-id :object-id "failed"} blocked old)]]
        later   [[:file-media-object (create-media file-id free nil due)]
                 [:file-thumbnail (create-thumbnail :file-thumbnail {:file-id file-id :revn 2} free due)]
                 [table (create-thumbnail table {:file-id file-id :object-id "later"} free due)]]
        touch   purge-storage/touch-released]
    (with-redefs [purge-storage/touch-released (fn [cfg ids]
                                                 (touch cfg ids)
                                                 (when (some #{blocked} ids)
                                                   (throw (ex-info "asset touch failed" {}))))]
      (t/is (= {:processed 3} (th/run-task! :file-assets-gc {:chunk-size 1}))))
    (t/is (every? #(apply get-row %) failed))
    (t/is (not-any? #(apply get-row %) later))
    (t/is (nil? (:touched-at (get-blob blocked))))
    (t/is (some? (:touched-at (get-blob free))))
    (t/is (= {:processed 3} (th/run-task! :file-assets-gc {:chunk-size 1})))))

(t/deftest revoked-asset-attempt-rolls-back-the-current-batch
  (let [file-id    (create-file (th/create-profile* 1) 1)
        media-id   (create-blob :file-media-object)
        thumb-id   (create-blob :file-media-object)
        later-id   (create-blob :file-media-object)
        first-row  (create-media file-id media-id thumb-id (ct/in-past "2h"))
        second-row (create-media file-id later-id nil (ct/in-past "1h"))
        old-touch  (ct/inst "2026-12-01T00:00:00Z")
        _          (th/db-update! :storage-object {:touched-at old-touch} {:id media-id})
        touch      purge-storage/touch-released
        batches    (atom [])
        job-id     (attempt/submit-and-claim :file-assets-gc :cron {:chunk-size 1})
        cause      (attempt/run-with-revocation
                    job-id
                    (fn [pause]
                      (with-redefs [purge-storage/touch-released
                                    (fn [cfg ids]
                                      (touch cfg ids)
                                      (swap! batches conj ids)
                                      (when (contains? ids media-id)
                                        (pause)))]
                        (th/run-claimed-handler th/*system* job-id {:chunk-size 1}))))]
    (t/is (= {:type :interrupt :code :job-interrupted}
             (select-keys (ex-data cause) [:type :code])))
    (t/is (= [#{media-id thumb-id}] @batches))
    (t/is (= media-id (:media-id (get-row :file-media-object first-row))))
    (t/is (= thumb-id (:thumbnail-id (get-row :file-media-object first-row))))
    (t/is (= old-touch (:touched-at (get-blob media-id))))
    (t/is (nil? (:touched-at (get-blob thumb-id))))
    (t/is (= later-id (:media-id (get-row :file-media-object second-row))))
    (t/is (nil? (:touched-at (get-blob later-id))))))

(t/deftest interrupted-asset-batch-rolls-back-and-stops-the-scan
  (let [file-id    (create-file (th/create-profile* 1) 1)
        first-id   (create-blob :file-media-object)
        second-id  (create-blob :file-media-object)
        first-row  (create-media file-id first-id nil (ct/in-past "2h"))
        second-row (create-media file-id second-id nil (ct/in-past "1h"))
        touch      purge-storage/touch-released]
    (with-redefs [purge-storage/touch-released
                  (fn [cfg ids]
                    (touch cfg ids)
                    (when (contains? ids first-id)
                      (throw (InterruptedException.))))]
      (t/is (thrown? InterruptedException (th/run-task! :file-assets-gc {:chunk-size 1}))))
    (t/is (some? (get-row :file-media-object first-row)))
    (t/is (some? (get-row :file-media-object second-row)))
    (t/is (nil? (:touched-at (get-blob first-id))))
    (t/is (nil? (:touched-at (get-blob second-id))))))
