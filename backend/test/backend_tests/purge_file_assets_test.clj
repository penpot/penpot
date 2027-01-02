;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.purge-file-assets-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.storage :as sto]
   [backend-tests.helpers :as th]
   [backend-tests.job-attempt-fixture :as attempt]
   [clojure.test :as t])
  (:import
   java.sql.SQLException))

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

(defn- create-expired-media-in-two-projects
  []
  (let [profile    (th/create-profile* 1)
        project-id (:id (th/create-project* 1 {:profile-id (:id profile) :team-id (:default-team-id profile)}))
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))
        other-id   (create-file profile 2)
        deadline   (ct/in-past "1h")]
    {:file-id file-id
     :project-id project-id
     :media (create-media file-id (create-blob :file-media-object) nil deadline)
     :other (create-media other-id (create-blob :file-media-object) nil deadline)}))

(t/deftest a-marked-project-does-not-defer-media-expiration
  (let [{:keys [project-id media other]} (create-expired-media-in-two-projects)]
    (th/db-update! :project {:deleted-at (ct/in-future "1h")} {:id project-id})
    (t/is (= {:processed 2} (th/run-task! :purge-file-assets)))
    (t/is (nil? (get-row :file-media-object media)))
    (t/is (nil? (get-row :file-media-object other)))))

(t/deftest a-locked-file-defers-only-its-own-expired-media
  (let [{:keys [file-id media other]} (create-expired-media-in-two-projects)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/exec-one! cfg ["SELECT id FROM file WHERE id = ? FOR UPDATE" file-id])
                  (t/is (= {:processed 1} (th/run-task! :purge-file-assets)))
                  (t/is (some? (get-row :file-media-object media)))
                  (t/is (nil? (get-row :file-media-object other)))))
    (t/is (= {:processed 1} (th/run-task! :purge-file-assets)))
    (t/is (nil? (get-row :file-media-object media)))))

(t/deftest a-marked-team-does-not-defer-media-expiration
  (let [profile (th/create-profile* 1)
        file-id (create-file profile 1)
        media   (create-media file-id (create-blob :file-media-object) nil (ct/in-past "1h"))]
    (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id (:default-team-id profile)})
    (t/is (= {:processed 1} (th/run-task! :purge-file-assets)))
    (t/is (nil? (get-row :file-media-object media)))))

(t/deftest expired-media-releases-both-references-but-shared-bytes-stay-live
  (let [profile   (th/create-profile* 1)
        file-a    (create-file profile 1)
        file-b    (create-file profile 2)
        media-id  (create-blob :file-media-object)
        thumb-id  (create-blob :file-media-object)
        expired   (create-media file-a media-id thumb-id (ct/in-past "1h"))
        retained  (create-media file-b media-id nil nil)]
    (t/is (= {:processed 1} (th/run-task! :purge-file-assets)))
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
    (t/is (= {:processed 1} (th/run-task! :purge-file-assets)))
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
    (t/is (= {:processed 1} (th/run-task! :purge-file-assets)))
    (t/is (nil? (get-row table expired)))
    (t/is (some? (get-row table newer)))
    (t/is (some? (get-row table same-frame)))
    (t/is (some? (:touched-at (get-blob blob-id))))))

(defn- create-tagged-thumbnails
  [frame-deadline component-deadline]
  (let [file-id        (create-file (th/create-profile* 1) 1)
        table          :file-tagged-object-thumbnail
        key            {:file-id file-id :object-id "legacy-object"}
        frame-blob     (create-blob :file-object-thumbnail)
        component-blob (create-blob :file-object-thumbnail)
        frame          (create-thumbnail table (assoc key :tag "frame") frame-blob frame-deadline)
        component      (create-thumbnail table (assoc key :tag "component") component-blob component-deadline)]
    {:frame frame :frame-blob frame-blob
     :component component :component-blob component-blob}))

(t/deftest object-thumbnail-expiry-keeps-the-current-tag-for-the-same-object
  (let [{:keys [frame frame-blob component component-blob]}
        (create-tagged-thumbnails (ct/in-past "1h") (ct/in-future "1h"))
        table           :file-tagged-object-thumbnail
        retained        (get-row table component)
        frame-touch     (:touched-at (get-blob frame-blob))
        component-touch (:touched-at (get-blob component-blob))]
    (t/is (= {:processed 1} (th/run-task! :purge-file-assets)))
    (t/is (nil? (get-row table frame)))
    (t/is (= retained (get-row table component)))
    (t/is (some? (:touched-at (get-blob frame-blob))))
    (t/is (not= frame-touch (:touched-at (get-blob frame-blob))))
    (t/is (= component-touch (:touched-at (get-blob component-blob))))))

(t/deftest expired-tags-for-one-object-release-both-storage-references
  (let [{:keys [frame frame-blob component component-blob]}
        (create-tagged-thumbnails (ct/in-past "2h") (ct/in-past "1h"))
        table           :file-tagged-object-thumbnail
        frame-touch     (:touched-at (get-blob frame-blob))
        component-touch (:touched-at (get-blob component-blob))]
    (t/is (= {:processed 2} (th/run-task! :purge-file-assets)))
    (t/is (nil? (get-row table frame)))
    (t/is (nil? (get-row table component)))
    (t/is (some? (:touched-at (get-blob frame-blob))))
    (t/is (not= frame-touch (:touched-at (get-blob frame-blob))))
    (t/is (some? (:touched-at (get-blob component-blob))))
    (t/is (not= component-touch (:touched-at (get-blob component-blob))))))

(t/deftest zero-row-delete-neither-counts-nor-releases-the-tag
  (let [{:keys [frame frame-blob component component-blob]}
        (create-tagged-thumbnails (ct/in-past "1h") (ct/in-past "2h"))
        table           :file-tagged-object-thumbnail
        component-touch (:touched-at (get-blob component-blob))
        delete          db/delete!
        touch           sto/touch-released
        released        (volatile! #{})]
    (with-redefs [db/delete! (fn [conn target key]
                               (if (and (= table target) (= component key))
                                 {:next.jdbc/update-count 0}
                                 (delete conn target key)))
                  sto/touch-released (fn [cfg ids]
                                       (vswap! released into ids)
                                       (touch cfg ids))]
      (t/is (= {:processed 1} (th/run-task! :purge-file-assets))))
    (t/is (= #{frame-blob} @released))
    (t/is (= component-blob (:media-id (get-row table component))))
    (t/is (= component-touch (:touched-at (get-blob component-blob))))
    (t/is (nil? (get-row table frame)))
    (t/is (some? (:touched-at (get-blob frame-blob))))))

(defn- assert-failed-thumbnail-chunk
  [failure]
  (let [{:keys [frame frame-blob component component-blob]}
        (create-tagged-thumbnails (ct/in-past "2h") (ct/in-past "2h"))
        table           :file-tagged-object-thumbnail
        later-blob      (create-blob :file-object-thumbnail)
        later           (create-thumbnail table (assoc frame :object-id "later") later-blob (ct/in-past "1h"))
        frame-touch     (:touched-at (get-blob frame-blob))
        component-touch (:touched-at (get-blob component-blob))
        delete          db/delete!
        touch           sto/touch-released]
    (with-redefs [db/delete! (fn [conn target key]
                               ;; The lock query orders component before frame.
                               (when (and (= failure :delete) (= target table) (= key frame))
                                 (throw (SQLException. "Frame delete failed")))
                               (delete conn target key))
                  sto/touch-released (fn [cfg ids]
                                       (touch cfg ids)
                                       (when (and (= failure :touch) (contains? ids frame-blob))
                                         (throw (SQLException. "Frame touch failed"))))]
      (t/is (= {:processed 1} (th/run-task! :purge-file-assets {:chunk-size 2}))))
    (t/is (= frame-blob (:media-id (get-row table frame))))
    (t/is (= component-blob (:media-id (get-row table component))))
    (t/is (= frame-touch (:touched-at (get-blob frame-blob))))
    (t/is (= component-touch (:touched-at (get-blob component-blob))))
    (t/is (nil? (get-row table later)))
    (t/is (some? (:touched-at (get-blob later-blob))))))

(t/deftest failed-delete-rolls-back-both-tags-but-not-the-next-chunk
  (assert-failed-thumbnail-chunk :delete))

(t/deftest failed-touch-rolls-back-both-tags-but-not-the-next-chunk
  (assert-failed-thumbnail-chunk :touch))

(t/deftest a-tag-with-a-failing-touch-does-not-block-the-next-tag
  (let [{:keys [frame frame-blob component component-blob]}
        (create-tagged-thumbnails (ct/in-past "2h") (ct/in-past "1h"))
        table           :file-tagged-object-thumbnail
        retained        (get-row table frame)
        frame-touch     (:touched-at (get-blob frame-blob))
        component-touch (:touched-at (get-blob component-blob))
        touch           sto/touch-released]
    (with-redefs [sto/touch-released
                  (fn [cfg ids]
                    (touch cfg ids)
                    (when (contains? ids frame-blob)
                      (throw (ex-info "Frame touch failed" {}))))]
      (t/is (= {:processed 1} (th/run-task! :purge-file-assets {:chunk-size 1}))))
    (t/is (= retained (get-row table frame)))
    (t/is (= frame-touch (:touched-at (get-blob frame-blob))))
    (t/is (nil? (get-row table component)))
    (t/is (some? (:touched-at (get-blob component-blob))))
    (t/is (not= component-touch (:touched-at (get-blob component-blob))))))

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
      (t/is (= {:processed 0} (th/run-task! :purge-file-assets))))
    (t/is (= blob-id (:media-id (get-row :file-thumbnail key))))
    (t/is (nil? (:deleted-at (get-row :file-thumbnail key))))
    (t/is (nil? (:touched-at (get-blob blob-id))))))

(t/deftest a-restorable-file-loses-only-expired-assets
  (let [file-id (create-file (th/create-profile* 1) 1)
        due     (ct/in-past "1h")
        blob-id (create-blob :file-media-object)
        media   (create-media file-id blob-id nil due)
        future  (create-media file-id blob-id nil (ct/in-future "2h"))
        thumb   (create-thumbnail :file-thumbnail {:file-id file-id :revn 1} blob-id due)
        object  (create-thumbnail :file-tagged-object-thumbnail {:file-id file-id :object-id "frame-1"} blob-id due)]
    (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id file-id})
    (t/is (= {:processed 3} (th/run-task! :purge-file-assets)))
    (t/is (nil? (get-row :file-media-object media)))
    (t/is (nil? (get-row :file-thumbnail thumb)))
    (t/is (nil? (get-row :file-tagged-object-thumbnail object)))
    (t/is (some? (get-row :file-media-object future)))
    (t/is (some? (:touched-at (get-blob blob-id))))))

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
        touch   sto/touch-released]
    (with-redefs [sto/touch-released (fn [cfg ids]
                                       (touch cfg ids)
                                       (when (some #{blocked} ids)
                                         (throw (ex-info "asset touch failed" {}))))]
      (t/is (= {:processed 3} (th/run-task! :purge-file-assets {:chunk-size 1}))))
    (t/is (every? #(apply get-row %) failed))
    (t/is (not-any? #(apply get-row %) later))
    (t/is (nil? (:touched-at (get-blob blocked))))
    (t/is (some? (:touched-at (get-blob free))))
    (t/is (= {:processed 3} (th/run-task! :purge-file-assets {:chunk-size 1})))))

(t/deftest interrupted-asset-sweep-rechecks-expiry-on-the-next-run
  (let [file-id    (create-file (th/create-profile* 1) 1)
        media-id   (create-blob :file-media-object)
        thumb-id   (create-blob :file-media-object)
        later-id   (create-blob :file-media-object)
        first-row  (create-media file-id media-id thumb-id (ct/in-past "2h"))
        second-row (create-media file-id later-id nil (ct/in-past "1h"))
        params    {:chunk-size 1}
        job-id    (attempt/claim-with-expired-lease :purge-file-assets params)]
    (attempt/interrupt-gc-after-first-batch job-id params)
    (t/is (nil? (get-row :file-media-object first-row)))
    (t/is (some? (:touched-at (get-blob media-id))))
    (t/is (some? (:touched-at (get-blob thumb-id))))
    (t/is (some? (get-row :file-media-object second-row)))
    (th/db-update! :file-media-object {:deleted-at nil} second-row)
    (t/is (= {:processed 0} (th/run-task! :purge-file-assets)))
    (t/is (= later-id (:media-id (get-row :file-media-object second-row))))
    (t/is (nil? (:touched-at (get-blob later-id))))
    (th/db-update! :file-media-object {:deleted-at (ct/in-past "1h")} second-row)
    (t/is (= {:processed 1} (th/run-task! :purge-file-assets)))
    (t/is (nil? (get-row :file-media-object second-row)))
    (t/is (some? (:touched-at (get-blob later-id))))))

(t/deftest interrupted-asset-batch-rolls-back-and-stops-the-scan
  (let [file-id    (create-file (th/create-profile* 1) 1)
        first-id   (create-blob :file-media-object)
        second-id  (create-blob :file-media-object)
        first-row  (create-media file-id first-id nil (ct/in-past "2h"))
        second-row (create-media file-id second-id nil (ct/in-past "1h"))
        touch      sto/touch-released]
    (with-redefs [sto/touch-released
                  (fn [cfg ids]
                    (touch cfg ids)
                    (when (contains? ids first-id)
                      (throw (InterruptedException.))))]
      (t/is (thrown? InterruptedException (th/run-task! :purge-file-assets {:chunk-size 1}))))
    (t/is (some? (get-row :file-media-object first-row)))
    (t/is (some? (get-row :file-media-object second-row)))
    (t/is (nil? (:touched-at (get-blob first-id))))
    (t/is (nil? (:touched-at (get-blob second-id))))))

(defn- run-assets-with-failed-touch
  [cause]
  (let [file-id    (create-file (th/create-profile* 1) 1)
        first-id   (create-blob :file-media-object)
        second-id  (create-blob :file-media-object)
        first-row  (create-media file-id first-id nil (ct/in-past "2h"))
        second-row (create-media file-id second-id nil (ct/in-past "1h"))
        touch      sto/touch-released
        touched    (volatile! #{})
        outcome    (try
                     (with-redefs [sto/touch-released
                                   (fn [cfg ids]
                                     (touch cfg ids)
                                     (vswap! touched into ids)
                                     (when (contains? ids first-id)
                                       (throw cause)))]
                       (th/run-task! :purge-file-assets {:chunk-size 1}))
                     (catch InterruptedException cause
                       cause))]
    (t/is (= first-id (:media-id (get-row :file-media-object first-row))))
    (t/is (nil? (:touched-at (get-blob first-id))))
    {:outcome outcome
     :later-attempted (contains? @touched second-id)
     :later-row (get-row :file-media-object second-row)
     :later-touch (:touched-at (get-blob second-id))}))

(t/deftest wrapped-jdbc-interruption-rolls-back-asset-batch-and-stops-the-scan
  (let [interrupted (InterruptedException.)
        result      (run-assets-with-failed-touch (SQLException. "JDBC interrupted" interrupted))]
    (t/is (identical? interrupted (:outcome result)))
    (t/is (false? (:later-attempted result)))
    (t/is (some? (:later-row result)))
    (t/is (nil? (:later-touch result)))))

(t/deftest ordinary-sql-error-in-asset-batch-allows-the-next-batch
  (let [result (run-assets-with-failed-touch (SQLException. "Asset touch failed"))]
    (t/is (= {:processed 1} (:outcome result)))
    (t/is (nil? (:later-row result)))
    (t/is (some? (:later-touch result)))))
