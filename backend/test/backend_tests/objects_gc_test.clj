;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.objects-gc-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.file-changes :as fchanges]
   [app.loggers.audit :as audit]
   [app.rpc :as-alias rpc]
   [app.storage :as sto]
   [app.tasks.delete-object :as dobj]
   [app.tasks.objects-gc :as ogc]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [mockery.core :refer [with-mocks]])
  (:import
   (java.util.concurrent CountDownLatch TimeUnit)))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private real-audit-submit audit/submit)

(defn- create-deleted-file!
  "Creates a file and applies the deletion cascade on it (the same task the RPC
  uses), so its children are marked as deleted for the given date. Returns the
  file."
  [profile i deleted-at]
  (let [file (th/create-file* i {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)})]
    (th/run-task! :delete-object {:object :file
                                  :deleted-at deleted-at
                                  :id (:id file)})
    file))

(defn- block-file!
  "Leaves an unmarked `file_media_object` pointing at the file, which is what
  happens in production: a child that the deletion cascade did not mark. Its
  `NO ACTION` foreign key used to block file deletion."
  [file]
  (let [media (sto/put-object! (::sto/storage th/*system*)
                               {::sto/content (sto/content "media")
                                :content-type "text/plain"
                                :bucket "file-media-object"})]
    (th/create-file-media-object* {:file-id (:id file)
                                   :media-id (:id media)})))

(defn- create-storage-object
  [content]
  (sto/put-object! (::sto/storage th/*system*)
                   {::sto/content (sto/content content)
                    :content-type "text/plain"
                    :bucket "file-media-object"}))

(defn- find-file
  [id]
  (th/db-get :file {:id id} {::db/remove-deleted false}))

(t/deftest deletes-the-pending-files
  (let [profile (th/create-profile* 1)
        file    (create-deleted-file! profile 1 (ct/in-past "10m"))
        result  (th/run-legacy-objects-gc {})]

    (t/is (pos? (:processed result)))
    (t/is (nil? (find-file (:id file))))))

(t/deftest deletes-the-pending-file-changes
  ;; The pending file changes are locked per file, with a constant `file_id`,
  ;; so the rows of a file that is pending deletion are gone after the run.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})

        _       (th/db-insert! :file-change
                               {:file-id (:id file)
                                :kind fchanges/revision-kind
                                :deleted-at (ct/in-past "10m")})

        result  (th/run-legacy-objects-gc {})]

    (t/is (pos? (:processed result)))
    (t/is (nil? (th/db-get :file-change {:file-id (:id file)}
                           {::db/remove-deleted false})))))

(t/deftest deletes-the-undated-revision-of-an-expired-file
  ;; A new revision has no deletion date: it follows the file, so the
  ;; collector removes it once the file has been in the trash long enough.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        rev-id  (uuid/next)]
    (th/db-insert! :file-change {:id rev-id
                                 :file-id (:id file)
                                 :kind fchanges/revision-kind})
    (th/db-insert! :file-data {:file-id (:id file)
                               :id rev-id
                               :type "revision"
                               :backend "db"})
    (th/db-update! :file {:deleted-at (ct/in-past "10m")} {:id (:id file)})
    (let [result (th/run-legacy-objects-gc {})]
      (t/is (pos? (:processed result)))
      (t/is (nil? (th/db-get :file-change {:id rev-id} {::db/remove-deleted false})))
      (t/is (nil? (th/db-get :file-data {:file-id (:id file) :id rev-id}
                             {::db/remove-deleted false}))))))

(t/deftest a-dated-main-of-a-live-file-survives-the-collector
  ;; A date on main data never sets its own schedule, even if an older
  ;; writer left one behind on an active file.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]

    (th/db-update! :file-data {:deleted-at (ct/in-past "10m")}
                   {:file-id (:id file) :id (:id file)})

    (th/run-legacy-objects-gc {})

    (t/testing "the file content is still there"
      (t/is (some? (th/db-get :file-data {:file-id (:id file) :id (:id file)}
                              {::db/remove-deleted false}))))

    (t/testing "and so is the file"
      (t/is (some? (find-file (:id file)))))))

(t/deftest deletes-the-pending-file-changes-of-several-chunks
  ;; More pending rows than the chunk size: the plan walks the cursor and each
  ;; chunk locks its own rows, one query per file, with a constant `file_id`
  ;; so the planner prunes the partition.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        _       (dotimes [revn 5]
                  (th/db-insert! :file-change
                                 {:file-id (:id file)
                                  :revn revn
                                  :kind fchanges/revision-kind
                                  :deleted-at (ct/in-past "10m")}))
        result  (th/run-legacy-objects-gc {:chunk-size 2})]

    (t/is (pos? (:processed result)))
    (t/is (empty? (th/db-query :file-change {:file-id (:id file)}
                               {::db/remove-deleted false})))))

(t/deftest a-chunk-spanning-several-files-deletes-all-of-them
  ;; The rows of one chunk can belong to different files. Each group is locked
  ;; with its own `file_id`, and every row is still deleted; buffering the
  ;; groups instead of locking them would leave them behind.
  (let [profile (th/create-profile* 1)
        opts    {:profile-id (:id profile)
                 :project-id (:default-project-id profile)}
        files   [(th/create-file* 1 opts)
                 (th/create-file* 2 opts)]

        _       (doseq [file files]
                  (dotimes [revn 2]
                    (th/db-insert! :file-change
                                   {:file-id (:id file)
                                    :revn revn
                                    :kind fchanges/revision-kind
                                    :deleted-at (ct/in-past "10m")})))

        ;; one chunk holds the rows of both files
        result  (th/run-legacy-objects-gc {:chunk-size 4})]

    (t/is (pos? (:processed result)))
    (doseq [file files]
      (t/is (empty? (th/db-query :file-change {:file-id (:id file)}
                                 {::db/remove-deleted false}))))))

(t/deftest profile-cascade-keeps-profile-deletion-date
  ;; The cascade marks the owned rows with the deletion date of the profile,
  ;; like the RPC delete-profile flow does, not with the timestamp of the run.
  ;; The team survives because only the profiles chunk runs here, so its row
  ;; still shows that date.
  (let [profile (th/create-profile* 1)
        _       (th/db-update! :profile {:deleted-at (ct/in-past "30m")} {:id (:id profile)})

        deleted-at (:deleted-at (th/db-get :profile {:id (:id profile)}
                                           {::db/remove-deleted false}))

        cfg     {::db/pool th/*pool*
                 ::sto/storage (::sto/storage th/*system*)
                 ::ogc/threshold deleted-at}
        total   (#'ogc/delete-profiles-chunk cfg [(:id profile)])]

    (t/testing "the profile is gone and the chunk reports it"
      (t/is (= 1 total))
      (t/is (nil? (th/db-get :profile {:id (:id profile)} {::db/remove-deleted false}))))

    (t/testing "the owned team keeps the deletion date of the profile"
      (t/is (= deleted-at (:deleted-at (th/db-get :team {:id (:default-team-id profile)}
                                                  {::db/remove-deleted false})))))))

(t/deftest an-unmarked-child-does-not-block-file-deletion
  ;; A child left without a deletion mark used to abort the chunk. The file
  ;; row wins now: it and the child are purged in the same run.
  (let [profile (th/create-profile* 1)
        blocked (create-deleted-file! profile 1 (ct/in-past "30m"))
        clean   (create-deleted-file! profile 2 (ct/in-past "20m"))

        _       (block-file! blocked)
        result  (th/run-legacy-objects-gc {:chunk-size 1})]

    (t/testing "both files are deleted"
      (t/is (nil? (find-file (:id clean))))
      (t/is (nil? (find-file (:id blocked)))))

    (t/testing "the unmarked child is gone"
      (t/is (empty? (th/db-query :file-media-object {:file-id (:id blocked)}
                                 {::db/remove-deleted false}))))

    (t/testing "the run finishes"
      (t/is (pos? (:processed result))))))

(t/deftest hard-delete-removes-descendants-with-later-dates
  ;; Every descendant goes with the file even when its own deletion date is
  ;; still in the future or it was never marked at all.
  (let [profile        (th/create-profile* 1)
        file           (th/create-file* 1 {:profile-id (:id profile)
                                           :project-id (:default-project-id profile)})
        file-id        (:id file)
        media-row      (block-file! file)
        media-object   (:media-id media-row)
        fmo-thumb      (create-storage-object "fmo-thumb")
        file-thumb     (create-storage-object "file-thumb")
        tagged-object  (create-storage-object "tagged-object")
        fragment       (create-storage-object "fragment")
        shared         (th/create-file* 2 {:profile-id (:id profile)
                                           :project-id (:default-project-id profile)})
        future         (ct/in-future {:days 2})
        released       [media-object (:id fmo-thumb) (:id file-thumb)
                        (:id tagged-object) (:id fragment)]]
    (th/db-update! :file {:deleted-at (ct/in-past "10m")} {:id file-id})
    (th/db-update! :file-media-object {:thumbnail-id (:id fmo-thumb)}
                   {:id (:id media-row)})
    (th/create-file-media-object* {:file-id (:id shared)
                                   :media-id media-object})

    (th/db-insert! :file-change
                   {:file-id file-id
                    :kind fchanges/revision-kind
                    :deleted-at future})
    (th/db-insert! :file-data
                   {:file-id file-id
                    :id (uuid/next)
                    :type "fragment"
                    :storage-object-id (:id fragment)
                    :deleted-at future})
    (th/db-insert! :file-thumbnail
                   {:file-id file-id
                    :revn 1
                    :media-id (:id file-thumb)
                    :deleted-at future})
    (th/db-insert! :file-tagged-object-thumbnail
                   {:file-id file-id
                    :object-id "frame-1"
                    :media-id (:id tagged-object)})

    (t/is (every? #(nil? (:touched-at (th/db-get :storage-object {:id %})))
                  released))

    (let [result (th/run-legacy-objects-gc {})]
      (t/is (pos? (:processed result)))
      (t/is (nil? (find-file file-id)))
      (doseq [[table params] [[:file-change {:file-id file-id}]
                              [:file-data {:file-id file-id}]
                              [:file-media-object {:file-id file-id}]
                              [:file-thumbnail {:file-id file-id}]
                              [:file-tagged-object-thumbnail {:file-id file-id}]]]
        (t/is (empty? (th/db-query table params {::db/remove-deleted false}))
              (str table " still has rows for the deleted file")))

      (t/testing "every released storage object is touched"
        (doseq [id released]
          (t/is (some? (:touched-at (th/db-get :storage-object {:id id})))
                (str id " was not touched"))))

      (t/testing "a shared storage object keeps its other reference"
        (t/is (some? (th/db-get :file-media-object {:file-id (:id shared)})))
        (t/is (nil? (:deleted-at (th/db-get :storage-object {:id media-object}))))))))

(defn- submitted-events
  [audit-mock]
  (->> (:call-args-list @audit-mock)
       (map second)))

(defn- events-named
  [audit-mock event-name]
  (filter #(= event-name (:name %))
          (submitted-events audit-mock)))

(t/deftest gc-emits-hard-delete-objects-for-teams
  ;; When the GC physically deletes a team, the projection must drop its row,
  ;; so the event carries the purged ids.
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config (conj cf/flags :nexus)
      (let [profile (th/create-profile* 1 {:is-active true})
            team    (th/create-team* 71 {:profile-id (:id profile)})]
        (th/command! {::th/type :delete-team
                      ::rpc/profile-id (:id profile)
                      :id (:id team)})
        ;; Run the queued cascade so the default project is marked deleted too,
        ;; then purge everything the way production does.
        (th/run-pending-jobs)
        (th/reset-mock! audit-mock)
        (th/run-legacy-objects-gc {:skip-delay true})
        (t/is (nil? (th/db-get :team {:id (:id team)} {::db/remove-deleted false})))
        (let [events (filter #(contains? (get-in % [:props :objects]) :team-ids)
                             (events-named audit-mock "hard-delete-objects"))]
          ;; Every chunk carries exactly its own entity key and nothing
          ;; else: no flat team-ids are resolved after the delete.
          (t/is (= 1 (count events)))
          (let [event (first events)]
            (t/is (= "command" (:type event)))
            (t/is (= #{:objects} (set (keys (:props event)))))
            (t/is (= {:team-ids [(:id team)]} (get-in event [:props :objects])))
            (t/is (= "objects-gc" (get-in event [:context :triggered-by])))))))))

(t/deftest gc-emits-hard-delete-objects-for-projects
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config (conj cf/flags :nexus)
      (let [profile (th/create-profile* 1 {:is-active true})
            team    (th/create-team* 72 {:profile-id (:id profile)})
            project (th/create-project* 72 {:profile-id (:id profile)
                                            :team-id (:id team)})]
        (th/command! {::th/type :delete-project
                      ::rpc/profile-id (:id profile)
                      :id (:id project)})
        (th/run-pending-jobs)
        (th/reset-mock! audit-mock)
        (th/run-legacy-objects-gc {:skip-delay true})
        (t/is (nil? (th/db-get :project {:id (:id project)} {::db/remove-deleted false})))
        (let [events (filter #(contains? (get-in % [:props :objects]) :project-ids)
                             (events-named audit-mock "hard-delete-objects"))]
          (t/is (= 1 (count events)))
          (let [event (first events)]
            (t/is (= "command" (:type event)))
            (t/is (= #{:objects} (set (keys (:props event)))))
            (t/is (= {:project-ids [(:id project)]} (get-in event [:props :objects])))
            (t/is (= "objects-gc" (get-in event [:context :triggered-by])))))))))

(t/deftest gc-emits-hard-delete-objects-for-files
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config (conj cf/flags :nexus)
      (let [profile (th/create-profile* 1 {:is-active true})
            team    (th/create-team* 73 {:profile-id (:id profile)})
            project (th/create-project* 73 {:profile-id (:id profile)
                                            :team-id (:id team)})
            file    (th/create-file* 73 {:profile-id (:id profile)
                                         :project-id (:id project)})]
        (th/command! {::th/type :delete-file
                      ::rpc/profile-id (:id profile)
                      :id (:id file)})
        (th/run-pending-jobs)
        (th/reset-mock! audit-mock)
        (th/run-legacy-objects-gc {:skip-delay true})
        (t/is (nil? (th/db-get :file {:id (:id file)} {::db/remove-deleted false})))
        (let [events (filter #(contains? (get-in % [:props :objects]) :file-ids)
                             (events-named audit-mock "hard-delete-objects"))]
          (t/is (= 1 (count events)))
          (let [event (first events)]
            (t/is (= "command" (:type event)))
            (t/is (= #{:objects} (set (keys (:props event)))))
            (t/is (= {:file-ids [(:id file)]} (get-in event [:props :objects])))
            (t/is (= "objects-gc" (get-in event [:context :triggered-by])))))))))

(t/deftest gc-emits-no-event-without-a-consumer
  ;; The GC must stay silent when the audit log is off, even though the row is
  ;; still purged.
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})
          team    (th/create-team* 74 {:profile-id (:id profile)})]
      (th/command! {::th/type :delete-team
                    ::rpc/profile-id (:id profile)
                    :id (:id team)})
      (th/run-pending-jobs)
      (th/reset-mock! audit-mock)
      (th/run-legacy-objects-gc {:skip-delay true})
      (t/is (nil? (th/db-get :team {:id (:id team)} {::db/remove-deleted false})))
      (t/is (empty? (:call-args-list @audit-mock))))))

(t/deftest gc-deletes-file-data-and-touches-its-storage-object
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        expiry  (ct/in-past "30m")
        sobject (sto/put-object! (::sto/storage th/*system*)
                                 {::sto/content (sto/content "file-data")
                                  :content-type "application/octet-stream"
                                  :bucket "file-data"
                                  :file-id (:id file)
                                  :id (:id file)})]

    ;; A main row goes to the trash with its file, not by itself.
    (th/db-update! :file {:deleted-at expiry} {:id (:id file)})
    (th/db-update! :file-data
                   {:backend "storage"
                    :data nil
                    :storage-object-id (:id sobject)
                    :deleted-at expiry}
                   {:file-id (:id file) :id (:id file)})

    (th/run-legacy-objects-gc {})

    (t/testing "the row is purged"
      (t/is (nil? (th/db-get :file-data {:file-id (:id file) :id (:id file)}
                             {::db/remove-deleted false}))))

    (t/testing "the storage object is touched for the storage GC"
      (t/is (some? (:touched-at (th/db-get :storage-object {:id (:id sobject)})))))))

(t/deftest gc-emits-events-only-for-committed-chunks
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config (conj cf/flags :nexus)
      (let [profile  (th/create-profile* 1)
            first-a  (create-deleted-file! profile 1 (ct/in-past "30m"))
            first-b  (create-deleted-file! profile 2 (ct/in-past "20m"))
            third    (create-deleted-file! profile 3 (ct/in-past "10m"))]
        (block-file! first-b)
        (th/reset-mock! audit-mock)
        (let [result (th/run-legacy-objects-gc {:chunk-size 2})
              events (filter #(contains? (get-in % [:props :objects]) :file-ids)
                             (events-named audit-mock "hard-delete-objects"))]
          (t/testing "every file is purged with its children"
            (t/is (nil? (find-file (:id first-a))))
            (t/is (nil? (find-file (:id first-b))))
            (t/is (nil? (find-file (:id third)))))
          (t/testing "each committed chunk reports its own file ids"
            (t/is (pos? (:processed result)))
            (t/is (= 2 (count events)))
            (t/is (= #{(:id first-a) (:id first-b)}
                     (set (get-in (first events) [:props :objects :file-ids]))))
            (t/is (= [(:id third)] (get-in (second events) [:props :objects :file-ids])))))))))

(t/deftest gc-rolls-back-chunk-and-touch-when-audit-fails
  ;; A failure after the first event is written must roll back both the purge
  ;; and the storage touches, leaving no persisted event for that chunk.
  (let [original-submit real-audit-submit
        fail-once (atom false)]
    (th/with-audit-config
      (conj cf/flags :nexus)
      [audit/submit (fn [cfg event]
                      (let [result (original-submit cfg event)]
                        (when @fail-once
                          (reset! fail-once false)
                          (throw (ex-info "audit down" {})))
                        result))]
      (let [profile (th/create-profile* 1)
            first-a (create-deleted-file! profile 1 (ct/in-past "30m"))
            first-b (create-deleted-file! profile 2 (ct/in-past "20m"))
            third   (create-deleted-file! profile 3 (ct/in-past "10m"))
            media   (block-file! first-b)]
        (reset! fail-once true)
        (let [result (th/run-legacy-objects-gc {:chunk-size 2})
              events (->> (th/db-exec! ["SELECT * FROM audit_log WHERE name = ? AND source = 'backend'"
                                        "hard-delete-objects"])
                          (mapv #(update % :props db/decode-transit-pgobject)))]
          (t/testing "the failed chunk keeps its files, children and marks"
            (t/is (some? (find-file (:id first-a))))
            (t/is (some? (find-file (:id first-b))))
            (t/is (some? (th/db-get :file-media-object {:file-id (:id first-b)})))
            (t/is (nil? (:touched-at (th/db-get :storage-object {:id (:media-id media)})))))

          (t/testing "only the committed chunk leaves a persisted event"
            (t/is (nil? (find-file (:id third))))
            (t/is (pos? (:processed result)))
            (t/is (= 1 (count events)))
            (t/is (= #{(:id third)}
                     (set (get-in (first events) [:props :objects :file-ids]))))))))))

(t/deftest delete-files-chunk-only-purges-locked-rows
  ;; The ids passed to the chunk come from an earlier scan. A file restored
  ;; between the scan and the lock keeps its row and all its descendants.
  (let [profile  (th/create-profile* 1)
        eligible (create-deleted-file! profile 1 (ct/in-past "10m"))
        restored (create-deleted-file! profile 2 (ct/in-past "20m"))
        media    (block-file! restored)]
    (th/db-update! :file {:deleted-at nil} {:id (:id restored)})
    (th/db-insert! :file-change
                   {:file-id (:id restored)
                    :kind fchanges/revision-kind
                    :deleted-at (ct/in-future {:days 2})})

    (let [cfg {::db/pool th/*pool*
               ::sto/storage (::sto/storage th/*system*)
               ::ogc/threshold (ct/in-past "1m")}
          total (#'ogc/delete-files-chunk cfg [(:id eligible) (:id restored)])]
      (t/is (= 1 total))
      (t/is (nil? (find-file (:id eligible))))
      (t/is (some? (find-file (:id restored))))
      (t/is (some? (th/db-get :file-media-object {:file-id (:id restored)})))
      (t/is (some? (th/db-get :file-change {:file-id (:id restored)}
                              {::db/remove-deleted false})))
      (t/is (nil? (:touched-at (th/db-get :storage-object {:id (:media-id media)})))))))

(t/deftest poisoned-storage-metadata-does-not-roll-back-the-chunk
  ;; A child pointing at a storage object with corrupt metadata must not
  ;; take the other files of the chunk with it.
  (let [profile  (th/create-profile* 1)
        poisoned (create-deleted-file! profile 1 (ct/in-past "30m"))
        clean    (create-deleted-file! profile 2 (ct/in-past "20m"))
        media    (block-file! poisoned)]
    (th/db-exec-one! ["UPDATE storage_object SET metadata = '[]'::jsonb WHERE id = ?"
                      (:media-id media)])
    (let [result (th/run-legacy-objects-gc {})]
      (t/is (pos? (:processed result)))
      (t/is (nil? (find-file (:id poisoned))))
      (t/is (nil? (find-file (:id clean))))
      (let [row (th/db-exec-one! ["SELECT metadata::text AS metadata, touched_at
                                     FROM storage_object WHERE id = ?"
                                  (:media-id media)])]
        (t/is (some? (:touched-at row)))
        (t/is (= "[]" (:metadata row)))))))

(t/deftest invalid-transit-metadata-does-not-roll-back-the-chunk
  (let [profile  (th/create-profile* 1)
        poisoned (create-deleted-file! profile 1 (ct/in-past "30m"))
        clean    (create-deleted-file! profile 2 (ct/in-past "20m"))
        media    (block-file! poisoned)
        id       (:media-id media)]
    (th/db-exec-one! ["UPDATE storage_object SET metadata = '{\"~:bucket\":\"~ufoo\"}'::jsonb WHERE id = ?" id])
    (let [result (th/run-legacy-objects-gc {:chunk-size 2})
          row    (th/db-exec-one! ["SELECT touched_at, metadata = '{\"~:bucket\":\"~ufoo\"}'::jsonb AS unchanged FROM storage_object WHERE id = ?" id])]
      (t/is (pos? (:processed result)))
      (t/is (nil? (find-file (:id poisoned))))
      (t/is (nil? (find-file (:id clean))))
      (t/is (some? (:touched-at row)))
      (t/is (:unchanged row)))))

(t/deftest purge-and-storage-gc-touched-can-interleave
  ;; Put the larger id first in the touch order, so omitting the ordered
  ;; pre-lock cannot accidentally pass this test.
  (let [profile (th/create-profile* 1)
        file    (create-deleted-file! profile 1 (ct/in-past "30m"))
        media   (block-file! file)
        other   (create-storage-object "second lock order object")
        ids     (mapv :id (th/db-exec! ["SELECT id FROM storage_object
                                        WHERE id IN (?, ?) ORDER BY id"
                                        (:media-id media) (:id other)]))
        [a b]   ids
        cfg     {::db/pool th/*pool*
                 ::sto/storage (::sto/storage th/*system*)
                 ::ogc/threshold (ct/in-past "1m")}
        purger  (atom nil)]
    (th/db-update! :file-media-object {:media-id b :thumbnail-id a} {:id (:id media)})
    (try
      (with-open [conn (db/open th/*pool*)]
        (db/tx-run! conn
                    (fn [{:keys [::db/conn]}]
                      (db/exec-one! conn ["SELECT id FROM storage_object WHERE id = ? FOR UPDATE" a])
                      (let [holder-pid (:pid (db/exec-one! conn ["SELECT pg_backend_pid() AS pid"]))
                            deadline   (+ (System/nanoTime) 5000000000)]
                        (reset! purger (future (#'ogc/delete-files-chunk cfg [(:id file)])))
                        (let [blocked (loop []
                                        (let [row (th/db-exec-one!
                                                   ["SELECT pid FROM pg_stat_activity
                                                     WHERE ? = ANY(pg_blocking_pids(pid))"
                                                    holder-pid])]
                                          (cond
                                            row true
                                            (> (System/nanoTime) deadline) false
                                            :else (do (Thread/yield) (recur)))))]
                          (t/is blocked "purge must wait for the transaction holding A")
                          (when blocked
                            (t/is
                             (= :free
                                (try
                                  (with-open [probe (db/open th/*pool*)]
                                    (db/tx-run! probe
                                                (fn [{:keys [::db/conn]}]
                                                  (db/exec-one! conn ["SELECT id FROM storage_object WHERE id = ? FOR UPDATE NOWAIT" b])
                                                  :free)))
                                  (catch java.sql.SQLException e
                                    (if (= "55P03" (.getSQLState e))
                                      :locked
                                      (throw e)))))
                             "B must remain unlocked while purge waits for A")))))))
      (finally
        (when-let [task @purger]
          (let [result (deref task 10000 ::timeout)]
            (when (= ::timeout result)
              (future-cancel task))
            (t/is (= 1 result) "purge must complete after A is released")))))
    (t/is (nil? (find-file (:id file))))
    (doseq [id ids]
      (t/is (some? (:touched-at (th/db-get :storage-object {:id id})))))))

(t/deftest snapshot-deletion-and-purge-lock-rows-in-the-same-order
  (let [profile    (th/create-profile* 1)
        file       (create-deleted-file! profile 1 (ct/in-past "30m"))
        file-id    (:id file)
        snapshot   (uuid/next)
        object     (create-storage-object "snapshot")
        locked     (promise)
        release    (CountDownLatch. 1)
        original   db/update!
        cfg        {::db/pool th/*pool*
                    ::sto/storage (::sto/storage th/*system*)
                    ::ogc/threshold (ct/in-past "1m")}
        job        (atom nil)
        purge      (atom nil)]
    (th/db-insert! :file-change {:id snapshot :file-id file-id :kind fchanges/revision-kind})
    (th/db-insert! :file-data {:id snapshot :file-id file-id :type "snapshot"
                               :storage-object-id (:id object)})
    (try
      (with-redefs [db/update! (fn [conn table & args]
                                 (let [result (apply original conn table args)]
                                   (when (= :file-change table)
                                     (deliver locked (:pid (db/exec-one! conn ["SELECT pg_backend_pid() AS pid"])))
                                     (when-not (.await release 10 TimeUnit/SECONDS)
                                       (throw (ex-info "snapshot lock release timed out" {}))))
                                   result))]
        (reset! job
                (future
                  (with-open [conn (db/open th/*pool*)]
                    (db/tx-run! conn
                                (fn [{:keys [::db/conn] :as tx}]
                                  (db/exec-one! conn ["SET LOCAL lock_timeout = '8s'"])
                                  (dobj/delete-object tx {:object :snapshot :id snapshot
                                                          :file-id file-id :deleted-at (ct/now)})
                                  :completed)))))
        (let [pid (deref locked 10000 ::timeout)]
          (t/is (not= ::timeout pid) "snapshot must lock file_change")
          (when (not= ::timeout pid)
            (reset! purge (future (#'ogc/delete-files-chunk cfg [file-id])))
            (let [deadline (+ (System/nanoTime) 5000000000)
                  waiting  (loop []
                             (let [row (th/db-exec-one! ["SELECT pid FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))" pid])]
                               (cond
                                 row true
                                 (> (System/nanoTime) deadline) false
                                 :else (do (Thread/yield) (recur)))))]
              (t/is waiting "purge must wait for snapshot")
              (when waiting
                (t/is (= :free
                         (try
                           (with-open [conn (db/open th/*pool*)]
                             (db/tx-run! conn
                                         (fn [{:keys [::db/conn]}]
                                           (db/exec-one! conn ["SELECT id FROM file_data WHERE file_id = ? AND id = ? FOR UPDATE NOWAIT"
                                                               file-id snapshot])
                                           :free)))
                           (catch java.sql.SQLException e
                             (if (= "55P03" (.getSQLState e))
                               :locked
                               (throw e)))))
                      "purge must not hold file_data while waiting for file_change"))))))
      (finally
        (.countDown release)
        (when-let [task @job]
          (let [result (deref task 10000 ::timeout)]
            (when (= ::timeout result) (future-cancel task))
            (t/is (= :completed result) "snapshot job must complete")))
        (when-let [task @purge]
          (let [result (deref task 10000 ::timeout)]
            (when (= ::timeout result) (future-cancel task))
            (t/is (= 1 result) "purge must complete")))))
    (t/is (nil? (find-file file-id)))
    (t/is (empty? (th/db-query :file-change {:file-id file-id} {::db/remove-deleted false})))
    (t/is (empty? (th/db-query :file-data {:file-id file-id} {::db/remove-deleted false})))
    (t/is (some? (:touched-at (th/db-get :storage-object {:id (:id object)}))))))
