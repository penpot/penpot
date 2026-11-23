;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.objects-gc-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.file-changes :as fchanges]
   [app.features.file-snapshots :as fsnap]
   [app.loggers.audit :as audit]
   [app.rpc :as-alias rpc]
   [app.storage :as sto]
   [app.tasks.objects-gc :as ogc]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [mockery.core :refer [with-mocks]]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private submit-audit audit/submit)

(defn- get-snapshot-purge-events
  []
  (th/db-query :audit-log {:name "file-snapshots-purged"}))

(defn- create-snapshot
  []
  (let [profile  (th/create-profile* 1)
        file-id  (:id (th/create-file* 1 {:profile-id (:id profile)
                                          :project-id (:default-project-id profile)}))
        snapshot (fsnap/create! th/*system* (bfc/get-file th/*system* file-id)
                                {:profile-id (:id profile) :created-by "user"})]
    {:file-id file-id :id (:id snapshot)}))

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

(defn- find-file
  [id]
  (th/db-get :file {:id id} {::db/remove-deleted false}))

(defn- run-with-failing-delete
  [table where params]
  (let [delete db/delete!]
    (with-redefs [db/delete! (fn [conn target conditions & opts]
                               (if (and (= target table) (= conditions where))
                                 (throw (ex-info "injected delete failure" {:table table}))
                                 (apply delete conn target conditions opts)))]
      (th/run-task! :objects-gc params))))

(t/deftest deletes-the-pending-files
  (let [profile (th/create-profile* 1)
        file    (create-deleted-file! profile 1 (ct/in-past "10m"))
        result  (th/run-task! :objects-gc {})]

    (t/is (pos? (:processed result)))
    (t/is (nil? (find-file (:id file))))))

(defn- put-child-object
  [bucket]
  (sto/put-object! (::sto/storage th/*system*)
                   {::sto/content (sto/content "file child")
                    :content-type "application/octet-stream"
                    :bucket bucket}))

(defn- assert-purged-with-child
  [table bucket attrs]
  (let [profile (th/create-profile* 1)
        file-id (:id (create-deleted-file! profile 1 (ct/in-past "10m")))
        object  (put-child-object bucket)
        where   (assoc attrs :file-id file-id)]
    (th/db-insert! table (assoc where :media-id (:id object)))
    (t/is (= "trashed" (:deletion-state (find-file file-id))))
    (t/is (nil? (:deleted-at (th/db-get table where))))
    (t/is (nil? (:touched-at (th/db-get :storage-object {:id (:id object)}))))

    (th/run-task! :objects-gc {})

    (t/is (nil? (find-file file-id)))
    (t/is (nil? (th/db-get table where {::db/remove-deleted false})))
    (t/is (some? (:touched-at (th/db-get :storage-object {:id (:id object)}))))
    (t/is (zero? (:processed (th/run-task! :objects-gc {}))))))

(t/deftest purges-a-file-with-an-unmarked-media-row
  (assert-purged-with-child :file-media-object "file-media-object"
                            {:id (uuid/next) :name "Media" :width 1 :height 1
                             :mtype "image/png" :is-local true}))

(t/deftest purges-a-file-with-an-unmarked-file-thumbnail
  (assert-purged-with-child :file-thumbnail "file-thumbnail" {:revn 0}))

(t/deftest purges-a-file-with-an-unmarked-object-thumbnail
  (assert-purged-with-child :file-tagged-object-thumbnail "file-object-thumbnail"
                            {:object-id "frame" :tag "frame"}))

(t/deftest a-failed-child-delete-rolls-back-the-touch-and-purge-resumes
  (let [profile   (th/create-profile* 1)
        file-id   (:id (create-deleted-file! profile 1 (ct/in-past "10m")))
        object-id (:id (put-child-object "file-media-object"))
        child     (th/create-file-media-object* {:file-id file-id :media-id object-id})]
    (run-with-failing-delete :file-media-object {:id (:id child)} {:chunk-size 1})

    (t/is (= "purging" (:deletion-state (find-file file-id))))
    (t/is (some? (th/db-get :file-media-object {:id (:id child)})))
    (t/is (nil? (:touched-at (th/db-get :storage-object {:id object-id}))))

    (th/run-task! :objects-gc {})

    (t/is (nil? (find-file file-id)))
    (t/is (some? (:touched-at (th/db-get :storage-object {:id object-id}))))
    (th/run-task! :storage-gc-touched {:skip-delay true})
    (t/is (some? (:deleted-at (th/db-get :storage-object {:id object-id}
                                         {::db/remove-deleted false}))))))

(t/deftest purging-an-unmarked-child-preserves-its-shared-blob
  (let [profile   (th/create-profile* 1)
        file-id   (:id (create-deleted-file! profile 1 (ct/in-past "10m")))
        survivor  (th/create-file* 2 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)})
        object-id (:id (put-child-object "file-media-object"))
        child     (th/create-file-media-object* {:file-id file-id :media-id object-id})
        shared    (th/create-file-media-object* {:file-id (:id survivor) :media-id object-id})]
    (th/run-task! :objects-gc {})
    (t/is (nil? (find-file file-id)))
    (t/is (nil? (th/db-get :file-media-object {:id (:id child)})))
    (t/is (some? (:touched-at (th/db-get :storage-object {:id object-id}))))

    (th/run-task! :storage-gc-touched {:skip-delay true})
    (t/is (= object-id (:media-id (th/db-get :file-media-object {:id (:id shared)}))))
    (t/is (some? (sto/get-object (::sto/storage th/*system*) object-id)))))

(t/deftest a-recoverable-file-keeps-its-unmarked-media
  (let [profile   (th/create-profile* 1)
        file-id   (:id (create-deleted-file! profile 1 (ct/in-future "1h")))
        object-id (:id (put-child-object "file-media-object"))
        child     (th/create-file-media-object* {:file-id file-id :media-id object-id})]
    (th/run-task! :objects-gc {})

    (t/is (= "trashed" (:deletion-state (find-file file-id))))
    (t/is (= object-id (:media-id (th/db-get :file-media-object {:id (:id child)}))))
    (t/is (nil? (:touched-at (th/db-get :storage-object {:id object-id}))))))

(t/deftest snapshot-history-purge-and-its-audit-event-roll-back-together
  (th/with-audit-config (conj cf/flags :file-snapshots-purged-audit)
    [audit/submit submit-audit]
    (let [{:keys [file-id] :as where} (create-snapshot)]
      (th/db-update! :file-change {:deleted-at (ct/in-past "1h")} where)
      (with-redefs [audit/submit (fn [cfg event]
                                   (submit-audit cfg event)
                                   (when (= "file-snapshots-purged" (:name event))
                                     (throw (ex-info "abort snapshot purge" {}))))]
        (th/run-task! :objects-gc))
      (t/is (some? (th/db-get :file-change where {::db/remove-deleted false})))
      (t/is (empty? (get-snapshot-purge-events)))

      (th/run-task! :objects-gc)
      (t/is (nil? (th/db-get :file-change where {::db/remove-deleted false})))
      (let [events (get-snapshot-purge-events)]
        (t/is (= 1 (count events)))
        (t/is (= {:file-ids [file-id]} (-> events first :props db/decode-transit-pgobject)))))))

(t/deftest only-deleted-snapshots-contribute-to-the-purge-event
  (th/with-audit-config (conj cf/flags :file-snapshots-purged-audit)
    [audit/submit submit-audit]
    (let [profile (th/create-profile* 1)
          file    (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)})
          other   (th/create-file* 2 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)})
          expired (ct/in-past "1h")
          props   {:file-id (:id file) :deleted-at expired}
          unnamed (th/db-insert! :file-change (assoc props :kind fchanges/snapshot-kind))
          current (th/db-insert! :file-change (assoc props :label "snapshot" :revn 1
                                                     :kind fchanges/snapshot-kind))
          later   (th/db-insert! :file-change (assoc props :label "not due" :revn 2
                                                     :kind fchanges/snapshot-kind
                                                     :deleted-at (ct/in-future "1h")))
          rev     (th/db-insert! :file-change {:file-id (:id other)
                                               :kind fchanges/revision-kind
                                               :label "revision"
                                               :deleted-at expired})]
      (th/run-task! :objects-gc)
      (t/is (nil? (th/db-get :file-change (select-keys unnamed [:id :file-id]) {::db/remove-deleted false})))
      (t/is (nil? (th/db-get :file-change (select-keys current [:id :file-id]) {::db/remove-deleted false})))
      (t/is (nil? (th/db-get :file-change (select-keys rev [:id :file-id]) {::db/remove-deleted false})))
      (t/is (some? (th/db-get :file-change (select-keys later [:id :file-id]) {::db/remove-deleted false})))
      (let [events (get-snapshot-purge-events)]
        (t/is (= [{:file-ids [(:id file)]}]
                 (mapv (comp db/decode-transit-pgobject :props) events)))
        (t/is (= ["worker"] (mapv :source events)))
        (t/is (= ["objects-gc"]
                 (mapv (comp :initiator db/decode-transit-pgobject :context) events)))))))

(t/deftest purging-a-snapshot-payload-with-history-left-does-not-emit-a-purge-event
  (th/with-audit-config (conj cf/flags :file-snapshots-purged-audit)
    [audit/submit submit-audit]
    (let [where (create-snapshot)]
      (th/db-update! :file-data {:deleted-at (ct/in-past "1h")} where)
      (th/db-update! :file-change {:deleted-at (ct/in-future "1h")} where)
      (th/run-task! :objects-gc)
      (t/is (nil? (th/db-get :file-data where {::db/remove-deleted false})))
      (t/is (some? (th/db-get :file-change where {::db/remove-deleted false})))
      (t/is (empty? (get-snapshot-purge-events))))))

(t/deftest snapshot-history-still-expires-with-the-purge-event-disabled
  (th/with-audit-config (disj cf/flags :file-snapshots-purged-audit)
    [audit/submit submit-audit]
    (let [where (create-snapshot)]
      (th/db-update! :file-change {:deleted-at (ct/in-past "1h")} where)
      (th/run-task! :objects-gc)
      (t/is (nil? (th/db-get :file-change where {::db/remove-deleted false})))
      (t/is (empty? (get-snapshot-purge-events))))))

(t/deftest final-file-purge-removes-history-with-no-deadline
  (th/with-audit-config (conj cf/flags :file-snapshots-purged-audit)
    [audit/submit submit-audit]
    (binding [ct/*clock* (ct/fixed-clock (ct/inst "2026-12-03T16:00:00Z"))]
      (let [profile  (th/create-profile* 1)
            file     (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)})
            file-id  (:id file)
            snapshot (fsnap/create! th/*system* (bfc/get-file th/*system* file-id)
                                    {:profile-id (:id profile) :created-by "user"})
            revision (th/db-insert! :file-change {:file-id file-id :kind fchanges/revision-kind})
            refs     {:file-id file-id}]
        (th/db-update! :file-change {:label nil} (assoc refs :id (:id snapshot)))
        (th/run-task! :delete-object {:object :file :id file-id :deleted-at (ct/in-past {:hours 1})})
        (t/is (some? (th/db-get :file-change (assoc refs :id (:id snapshot)))))
        (t/is (some? (th/db-get :file-change (assoc refs :id (:id revision)))))
        (th/run-task! :objects-gc {:chunk-size 1})
        (t/is (nil? (find-file file-id)))
        (t/is (empty? (th/db-query :file-data refs)))
        (t/is (empty? (th/db-query :file-change refs)))
        (t/is (= [{:file-ids [file-id]}]
                 (mapv (comp db/decode-transit-pgobject :props) (get-snapshot-purge-events))))))))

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

        result  (th/run-task! :objects-gc {})]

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
    (let [result (th/run-task! :objects-gc {})]
      (t/is (pos? (:processed result)))
      (t/is (nil? (th/db-get :file-change {:id rev-id} {::db/remove-deleted false})))
      (t/is (nil? (th/db-get :file-data {:file-id (:id file) :id rev-id}
                             {::db/remove-deleted false}))))))

(t/deftest a-dated-main-of-a-live-file-survives-the-collector
  ;; `0161` clears the main dates that earlier releases wrote on trashed
  ;; files. Until it runs, or if a writer puts one back, a dated main of a
  ;; live file must not be read as its own schedule: the main guard in the
  ;; lock query is the last defense.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]

    (th/db-update! :file-data {:deleted-at (ct/in-past "10m")}
                   {:file-id (:id file) :id (:id file)})

    (th/run-task! :objects-gc {})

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
        result  (th/run-task! :objects-gc {:chunk-size 2})]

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
        result  (th/run-task! :objects-gc {:chunk-size 4})]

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

(t/deftest blocked-chunk-does-not-stop-the-run
  ;; Chunks of one file: the blocked file takes down its own chunk and nothing
  ;; else, so the clean file of the next chunk is still deleted and the run
  ;; finishes. The next run retries the blocked file.
  (let [profile (th/create-profile* 1)
        blocked (create-deleted-file! profile 1 (ct/in-past "30m"))
        clean   (create-deleted-file! profile 2 (ct/in-past "20m"))
        result  (run-with-failing-delete :file {:id (:id blocked)} {:chunk-size 1})]

    (t/testing "the clean file of the next chunk is deleted"
      (t/is (nil? (find-file (:id clean)))))

    (t/testing "the blocked file stays in purging"
      (t/is (= "purging" (:deletion-state (find-file (:id blocked))))))

    (t/testing "the run finishes"
      (t/is (pos? (:processed result))))

    (th/run-task! :objects-gc {:chunk-size 1})
    (t/is (nil? (find-file (:id blocked))))))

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
        (th/run-task! :objects-gc {:skip-delay true})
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
        (th/run-task! :objects-gc {:skip-delay true})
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
        (th/run-task! :objects-gc {:skip-delay true})
        (t/is (nil? (th/db-get :file {:id (:id file)} {::db/remove-deleted false})))
        (let [events (filter #(contains? (get-in % [:props :objects]) :file-ids)
                             (events-named audit-mock "hard-delete-objects"))]
          (t/is (= 1 (count events)))
          (let [event (first events)]
            (t/is (= "command" (:type event)))
            (t/is (= #{:objects} (set (keys (:props event)))))
            (t/is (= {:file-ids [(:id file)]} (get-in event [:props :objects])))
            (t/is (= "objects-gc" (get-in event [:context :triggered-by])))))))))

(t/deftest gc-emits-an-event-without-external-archives
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})
          team    (th/create-team* 74 {:profile-id (:id profile)})]
      (th/command! {::th/type :delete-team
                    ::rpc/profile-id (:id profile)
                    :id (:id team)})
      (th/run-pending-jobs)
      (th/reset-mock! audit-mock)
      (th/run-task! :objects-gc {:skip-delay true})
      (t/is (nil? (th/db-get :team {:id (:id team)} {::db/remove-deleted false})))
      (t/is (= [[(:id team)]]
               (into [] (keep #(get-in % [:props :objects :team-ids]))
                     (events-named audit-mock "hard-delete-objects")))))))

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

    (th/run-task! :objects-gc {})

    (t/testing "the row is purged"
      (t/is (nil? (th/db-get :file-data {:file-id (:id file) :id (:id file)}
                             {::db/remove-deleted false}))))

    (t/testing "the storage object is touched for the storage GC"
      (t/is (some? (:touched-at (th/db-get :storage-object {:id (:id sobject)})))))))

(t/deftest gc-emits-events-only-for-committed-chunks
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config (conj cf/flags :nexus)
      (let [profile     (th/create-profile* 1)
            rolled-back (create-deleted-file! profile 1 (ct/in-past "30m"))
            blocked     (create-deleted-file! profile 2 (ct/in-past "20m"))
            clean       (create-deleted-file! profile 3 (ct/in-past "10m"))]
        (th/reset-mock! audit-mock)
        (let [result (run-with-failing-delete :file {:id (:id blocked)} {:chunk-size 2})
              events (filter #(contains? (get-in % [:props :objects]) :file-ids)
                             (events-named audit-mock "hard-delete-objects"))]
          (t/testing "the failed chunk keeps both files"
            (t/is (some? (find-file (:id rolled-back))))
            (t/is (some? (find-file (:id blocked)))))
          (t/testing "the next chunk commits and reports only its deleted file"
            (t/is (nil? (find-file (:id clean))))
            (t/is (pos? (:processed result)))
            (t/is (= 1 (count events)))
            (t/is (= [(:id clean)] (get-in (first events) [:props :objects :file-ids])))))))))
