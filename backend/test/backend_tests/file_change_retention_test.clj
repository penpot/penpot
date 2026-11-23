;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.file-change-retention-test
  "Lifetime of `file_change` and `file_data` rows through the file lifecycle.

  A row carries `deleted_at` only when it has its own schedule: automatic
  snapshots and rows deleted on purpose. A revision or a manual version
  without a date follows the file: the trash does not date it, a restore
  does not clear it, and the collector removes it with the expired file.
  Legacy revisions keep the one-hour schedule they were born with."
  (:require
   [app.binfile.common :as bfc]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.files :as files]
   [app.tasks.objects-gc :as objects-gc]
   [app.util.blob :as blob]
   [app.util.migrations :as mg]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private test-now
  "The instant every test pins the clock to. Whole seconds on purpose: a value
  with a sub-second part does not survive the round trip through the database,
  and the test could not compare it for equality."
  (ct/inst "2026-10-01T00:00:00Z"))

(def ^:private revision-lifetime
  "The lifetime of revisions written before unconditional retention."
  (ct/duration {:hours 1}))

(defn- create-file
  [i]
  (let [profile (th/create-profile* i {:is-active true})]
    [profile (th/create-file* i {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)})]))

(defn- insert-change
  "Inserts a `file_change` row of the specified kind and returns its id."
  [file-id {:keys [kind label data changes created-at deleted-at created-by revn]
            :or {revn 1}}]
  (let [created-at (or created-at (ct/now))
        id         (uuid/next)]
    (th/db-insert! :file-change
                   {:id         id
                    :file-id    file-id
                    :created-at created-at
                    :updated-at created-at
                    :deleted-at deleted-at
                    :revn       revn
                    :version    0
                    :created-by (or created-by "system")
                    :label      label
                    :kind       kind
                    :data       data
                    :changes    changes}
                   {::db/return-keys false})
    id))

(defn- insert-revision
  "A revision written under the old one-hour expiry policy. It predates the
  revision payload, so it has no row in `file_data`."
  [file-id created-at]
  (insert-change file-id {:kind       fchanges/revision-kind
                          :created-at created-at
                          :changes    (blob/encode {:foo "bar"})
                          :deleted-at (ct/plus created-at revision-lifetime)}))

(defn- insert-file-data
  "A `file_data` payload. A revision payload shares the id of its revision.
  The date, when present, is its own schedule."
  [file-id id {:keys [type created-at deleted-at]}]
  (th/db-insert! :file-data
                 {:file-id     file-id
                  :id          id
                  :created-at  created-at
                  :modified-at created-at
                  :type        (or type "revision")
                  :backend     "db"
                  :data        (blob/encode {:fixture true})
                  :deleted-at  deleted-at}
                 {::db/return-keys false}))

(defn- find-change
  [id]
  (th/db-get :file-change {:id id} {::db/remove-deleted false}))

(defn- find-file-data
  [file-id id]
  (th/db-get :file-data {:file-id file-id :id id} {::db/remove-deleted false}))

(defn- find-file
  [id]
  (th/db-get :file {:id id} {::db/remove-deleted false}))

(defn- get-revision-data
  [row]
  (db/run! th/*system*
           (fn [cfg]
             (->> (fdata/resolve-file-data cfg row)
                  :data
                  blob/decode))))

(defn- restore-file
  [file-id]
  (db/tx-run! th/*system*
              (fn [{:keys [::db/conn]}]
                (#'files/restore-files conn [file-id]))))

(defn- save-file
  [command profile file]
  (let [changes [(th/add-rect-change (first (get-in file [:data :pages])) (uuid/next))]
        params  {::th/type command
                 ::rpc/profile-id (:id profile)
                 :id (:id file)
                 :session-id (uuid/next)
                 :revn (:revn file)
                 :vern (:vern file)
                 :features (:features file)}
        params  (if (= :update-file command)
                  (assoc params :changes changes)
                  (assoc params :commits [(th/editor-commit changes (:revn file))]))
        result  (th/command! params)]
    (t/is (nil? (:error result)))
    (-> result :result (get (if (= :update-file command) :lagged :written)) peek :id)))

(defn- request-delete
  [profile file]
  (let [result (th/command! {::th/type :delete-file
                             ::rpc/profile-id (:id profile)
                             :id (:id file)})]
    (t/is (nil? (:error result)))
    (th/run-pending-jobs)))

(defn- request-restore
  [profile file]
  (let [result (th/command! {::th/type :restore-deleted-team-files
                             ::rpc/profile-id (:id profile)
                             :team-id (:default-team-id profile)
                             :ids #{(:id file)}})]
    (t/is (nil? (:error result)))
    (-> result :result th/consume-sse peek peek)))

(t/deftest restore-reconciles-legacy-trash-dates-with-version-deadlines
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[_ file]       (create-file 1)
          file-id        (:id file)
          trash-date     (ct/plus test-now (ct/duration {:days 30}))
          version-date   (ct/plus test-now (ct/duration {:days 7}))
          inherited-id   (insert-change file-id {:kind fchanges/snapshot-kind :label "inherited" :deleted-at trash-date})
          explicit-id    (insert-change file-id {:kind fchanges/snapshot-kind :label "deleted" :deleted-at version-date :revn 2})]
      (th/db-update! :file {:deleted-at trash-date} {:id file-id})
      (insert-file-data file-id inherited-id {:type "snapshot" :created-at test-now :deleted-at trash-date})
      (insert-file-data file-id explicit-id {:type "snapshot" :created-at test-now :deleted-at trash-date})
      (restore-file file-id)
      (t/is (nil? (:deleted-at (find-change inherited-id))))
      (t/is (nil? (:deleted-at (find-file-data file-id inherited-id))))
      (t/is (= version-date (:deleted-at (find-change explicit-id))))
      (t/is (= version-date (:deleted-at (find-file-data file-id explicit-id)))))))

(t/deftest restore-reconciles-only-dates-matching-the-file
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[_ file]     (create-file 1)
          file-id      (:id file)
          trash-at     (ct/in-future {:days 30})
          other-at     (ct/in-future {:days 7})
          revision-id  (insert-change file-id {:kind fchanges/revision-kind :deleted-at trash-at})
          missing-id   (insert-change file-id {:kind fchanges/snapshot-kind :label "missing" :deleted-at trash-at :revn 2})
          fragment-id  (uuid/next)
          separate-id  (uuid/next)]
      (th/db-update! :file {:deleted-at trash-at} {:id file-id})
      (th/db-update! :file-data {:deleted-at trash-at} {:file-id file-id :id file-id})
      (insert-file-data file-id revision-id {:created-at test-now :deleted-at trash-at})
      (insert-file-data file-id fragment-id {:type "fragment" :created-at test-now :deleted-at trash-at})
      (insert-file-data file-id separate-id {:type "fragment" :created-at test-now :deleted-at other-at})
      (restore-file file-id)
      (restore-file file-id)
      (t/is (nil? (:deleted-at (find-file-data file-id file-id))))
      (t/is (nil? (:deleted-at (find-file-data file-id revision-id))))
      (t/is (nil? (:deleted-at (find-change revision-id))))
      (t/is (nil? (:deleted-at (find-change missing-id))))
      (t/is (nil? (:deleted-at (find-file-data file-id fragment-id))))
      (t/is (= other-at (:deleted-at (find-file-data file-id separate-id)))))))

(t/deftest restore-without-a-file-deadline-preserves-child-dates
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[_ file]    (create-file 1)
          file-id     (:id file)
          deadline    (ct/in-future {:days 7})
          snapshot-id (insert-change file-id {:kind fchanges/snapshot-kind :label "version" :deleted-at deadline})]
      (insert-file-data file-id snapshot-id {:type "snapshot" :created-at test-now :deleted-at deadline})
      (restore-file file-id)
      (t/is (= deadline (:deleted-at (find-change snapshot-id))))
      (t/is (= deadline (:deleted-at (find-file-data file-id snapshot-id)))))))

(t/deftest restore-reconciles-a-revision-payload-to-its-distinct-deadline
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[_ file]    (create-file 1)
          file-id     (:id file)
          trash-at    (ct/in-future {:days 30})
          revision-at (ct/in-future {:days 7})
          revision-id (insert-change file-id {:kind fchanges/revision-kind :deleted-at revision-at})]
      (th/db-update! :file {:deleted-at trash-at} {:id file-id})
      (insert-file-data file-id revision-id {:created-at test-now :deleted-at trash-at})
      (restore-file file-id)
      (t/is (= revision-at (:deleted-at (find-change revision-id))))
      (t/is (= revision-at (:deleted-at (find-file-data file-id revision-id)))))))

(t/deftest restore-handles-unpaired-legacy-payloads
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[_ file]    (create-file 1)
          file-id     (:id file)
          trash-at    (ct/in-future {:days 30})
          revision-id (uuid/next)
          snapshot-id (uuid/next)]
      (th/db-update! :file {:deleted-at trash-at} {:id file-id})
      (insert-file-data file-id revision-id {:created-at test-now :deleted-at trash-at})
      (insert-file-data file-id snapshot-id {:type "snapshot" :created-at test-now :deleted-at trash-at})
      (restore-file file-id)
      (t/is (= trash-at (:deleted-at (find-file-data file-id revision-id))))
      (t/is (= trash-at (:deleted-at (find-file-data file-id snapshot-id)))))))

(t/deftest restore-and-snapshot-deletion-keep-the-same-deadline
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[_ file]    (create-file 1)
          file-id     (:id file)
          trash-at    (ct/in-future {:days 30})
          version-at  (ct/in-future {:days 7})
          snapshot-id (insert-change file-id {:kind fchanges/snapshot-kind :label "version" :deleted-at trash-at})
          locked      (promise)
          release     (promise)
          starting    (promise)]
      (th/db-update! :file {:deleted-at trash-at} {:id file-id})
      (insert-file-data file-id snapshot-id {:type "snapshot" :created-at test-now :deleted-at trash-at})
      (let [deleting (future
                       (db/tx-run! th/*system*
                                   (fn [{:keys [::db/conn]}]
                                     (db/update! conn :file-change {:deleted-at version-at}
                                                 {:file-id file-id :id snapshot-id})
                                     (deliver locked true)
                                     (when (= ::timeout (deref release 10000 ::timeout))
                                       (throw (ex-info "Timed out waiting for restore" {})))
                                     (db/update! conn :file-data {:deleted-at version-at}
                                                 {:file-id file-id :id snapshot-id}))))]
        (try
          (t/is (= true (deref locked 10000 ::timeout)))
          (let [restoring (future
                            (deliver starting true)
                            (restore-file file-id))]
            (t/is (= true (deref starting 10000 ::timeout)))
            (deliver release true)
            (t/is (not= ::timeout (deref deleting 10000 ::timeout)))
            (t/is (not= ::timeout (deref restoring 10000 ::timeout))))
          (finally
            (deliver release true))))
      (t/is (= version-at (:deleted-at (find-change snapshot-id))))
      (t/is (= version-at (:deleted-at (find-file-data file-id snapshot-id)))))))

(t/deftest new-revisions-are-not-dated-and-legacy-ones-expire
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[_ old-file]       (create-file 1)
          [v1-owner v1-file] (create-file 2)
          [v2-owner v2-file] (create-file 3)
          old-file-id        (:id old-file)
          expiring-id        (insert-revision old-file-id test-now)
          v1-id              (save-file :update-file v1-owner v1-file)
          v2-id              (save-file :update-file-v2 v2-owner v2-file)
          expires-at         (ct/plus test-now revision-lifetime)]
      (t/is (= expires-at (:deleted-at (find-change expiring-id))))
      (t/is (nil? (find-file-data old-file-id expiring-id))
            "a legacy revision has no payload")
      (binding [ct/*clock* (ct/fixed-clock (ct/plus expires-at revision-lifetime))]
        (th/run-task! :objects-gc {}))
      (t/is (nil? (find-change expiring-id)))
      (doseq [[file id] [[v1-file v1-id] [v2-file v2-id]]]
        (let [row     (find-change id)
              payload (find-file-data (:id file) id)
              commits (some-> payload :data blob/decode :commits)]
          (t/is (nil? (:deleted-at row)))
          (t/is (nil? (:deleted-at payload)))
          (t/is (nil? (:retained (fdata/decode-metadata (:metadata payload))))
                "the payload carries no retention marker")
          (t/is (seq commits))
          (t/is (= (blob/decode (:changes row)) (into [] (mapcat :redo-changes) commits))))))))

(t/deftest a-restored-file-keeps-its-offloaded-revision
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[profile file] (create-file 1)
          file-id        (:id file)
          revision-id    (save-file :update-file profile file)
          payload        (blob/decode (:data (find-file-data file-id revision-id)))]
      (t/is (pos? (:offloaded (th/run-task! :offload-file-data {:file-id file-id}))))
      (let [offloaded (find-file-data file-id revision-id)]
        (t/is (= "storage" (:backend offloaded)))
        (t/is (nil? (:retained (fdata/decode-metadata (:metadata offloaded)))))
        (t/is (= [revision-id] (mapv :id (th/db-query :file-change {:file-id file-id
                                                                    :kind fchanges/revision-kind}))))
        (t/is (= payload (get-revision-data offloaded))))
      (request-delete profile file)
      (t/testing "the trash leaves the revision and its payload undated"
        (t/is (nil? (:deleted-at (find-change revision-id))))
        (t/is (nil? (:deleted-at (find-file-data file-id revision-id)))))
      (let [deadline   (:deleted-at (find-file file-id))
            storage-id (:storage-object-id (find-file-data file-id revision-id))]
        (th/db-update! :file-change {:deleted-at deadline} {:file-id file-id :id revision-id})
        (th/db-update! :file-data {:deleted-at deadline} {:file-id file-id :id revision-id})
        (th/db-update! :storage-object {:deleted-at deadline} {:id storage-id})
        (t/is (= #{file-id} (request-restore profile file)))
        (t/is (nil? (:deleted-at (th/db-get :storage-object {:id storage-id}
                                            {::db/remove-deleted false})))))
      (let [restored (find-file-data file-id revision-id)]
        (t/is (nil? (:deleted-at (find-change revision-id))))
        (t/is (nil? (:deleted-at restored)))
        (t/is (= payload (get-revision-data restored)))))))

(t/deftest a-restore-admitted-before-expiry-keeps-both-rows-during-gc
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[profile file]  (create-file 1)
          [_ control]     (create-file 2)
          file-id         (:id file)
          control-id      (:id control)
          revision-id     (save-file :update-file profile file)
          payload         (blob/decode (:data (find-file-data file-id revision-id)))
          restore         @#'files/restore-files
          admitted        (promise)
          release         (promise)]
      ;; The control file is expired in the same pass. The collector must
      ;; delete its undated main row, which proves that the `file_data` chunk
      ;; ran and was not skipped silently.
      (th/db-update! :file {:deleted-at (ct/in-past {:hours 1})} {:id control-id})
      (request-delete profile file)
      (let [deadline (:deleted-at (find-file file-id))]
        (with-redefs-fn {#'files/restore-files
                         (fn [conn ids]
                           (deliver admitted true)
                           (when (= ::timeout (deref release 15000 ::timeout))
                             (throw (ex-info "Timed out waiting for GC" {})))
                           (restore conn ids))}
          (fn []
            (let [restoring (future
                              (binding [ct/*clock* (ct/fixed-clock (ct/minus deadline (ct/duration {:millis 1})))]
                                (request-restore profile file)))]
              (try
                (t/is (= true (deref admitted 10000 ::timeout)))
                (binding [ct/*clock* (ct/fixed-clock deadline)]
                  (th/run-task! :objects-gc {}))
                (t/is (some? (find-change revision-id)))
                (t/is (some? (find-file-data file-id revision-id)))
                (t/is (nil? (find-file-data control-id control-id))
                      "the control file's payload is deleted in the same pass")
                (finally
                  (deliver release true)))
              (t/is (= #{file-id} (deref restoring 10000 ::timeout)))))))
      (t/is (nil? (:deleted-at (find-file file-id))))
      (let [restored (find-file-data file-id revision-id)]
        (t/is (nil? (:deleted-at (find-change revision-id))))
        (t/is (nil? (:deleted-at restored)))
        (t/is (= payload (some-> restored :data blob/decode))))
      (t/is (= 1 (:revn (bfc/get-file th/*system* file-id :realize? true)))))))

(t/deftest gc-at-the-deadline-prevents-restore-before-the-file-row-is-deleted
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[profile file] (create-file 1)
          file-id        (:id file)
          revision-id    (save-file :update-file profile file)
          purge-files    @#'objects-gc/delete-files-chunk
          rows-deleted   (promise)
          release        (promise)]
      (request-delete profile file)
      (binding [ct/*clock* (ct/fixed-clock (:deleted-at (find-file file-id)))]
        (with-redefs-fn {#'objects-gc/delete-files-chunk
                         (fn [cfg ids]
                           (deliver rows-deleted true)
                           (when (= ::timeout (deref release 15000 ::timeout))
                             (throw (ex-info "Timed out waiting for restore" {})))
                           (purge-files cfg ids))}
          (fn []
            (let [collecting (future (th/run-task! :objects-gc {}))]
              (try
                (t/is (= true (deref rows-deleted 10000 ::timeout)))
                (t/is (some? (find-file file-id)))
                (t/is (nil? (find-change revision-id)))
                (t/is (nil? (find-file-data file-id revision-id)))
                (t/is (= #{} (request-restore profile file)))
                (finally
                  (deliver release true)))
              (t/is (map? (deref collecting 10000 ::timeout)))))))
      (t/is (nil? (find-file file-id))))))

(t/deftest permanent-delete-collects-an-offloaded-revision-and-its-file
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[profile file] (create-file 1)
          file-id        (:id file)
          revision-id    (save-file :update-file profile file)]
      (th/run-task! :offload-file-data {:file-id file-id})
      (let [storage-id (:storage-object-id (find-file-data file-id revision-id))]
        (t/is (uuid? storage-id))
        (request-delete profile file)
        (binding [ct/*clock* (ct/fixed-clock (ct/plus test-now (ct/duration {:days 1})))]
          (let [result (th/command! {::th/type :permanently-delete-team-files
                                     ::rpc/profile-id (:id profile)
                                     :team-id (:default-team-id profile)
                                     :ids #{file-id}})]
            (t/is (nil? (:error result)))
            (t/is (= #{file-id} (-> result :result th/consume-sse peek peek))))
          (t/is (= #{} (request-restore profile file)))
          (th/run-pending-jobs)
          (t/testing "a purge dates the file, not its revisions"
            (t/is (some? (:deleted-at (find-file file-id))))
            (t/is (nil? (:deleted-at (find-change revision-id))))
            (t/is (nil? (:deleted-at (find-file-data file-id revision-id)))))
          (th/run-task! :objects-gc {})
          (t/is (nil? (find-change revision-id)))
          (t/is (nil? (find-file-data file-id revision-id)))
          (t/is (nil? (find-file file-id)))
          (t/is (= #{} (request-restore profile file)))
          (t/is (some? (:touched-at (th/db-get :storage-object {:id storage-id}))))
          (th/run-task! :storage-gc-touched {:skip-delay true})
          (t/is (some? (:deleted-at (th/db-get :storage-object {:id storage-id}
                                               {::db/remove-deleted false})))))))))

(t/deftest restoring-a-file-leaves-every-child-alone
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[_ file] (create-file 1)
          file-id   (:id file)
          old-at    (ct/in-past {:hours 2})
          auto-at   (ct/in-future {:days 2})
          trash-at  (ct/in-future {:days 7})

          legacy-id (insert-revision file-id old-at)
          legacy-at (:deleted-at (find-change legacy-id))

          auto-id   (insert-change file-id {:kind       fchanges/snapshot-kind
                                            :created-at old-at
                                            :created-by "system"
                                            :label      "automatic"
                                            :deleted-at auto-at})
          _         (insert-file-data file-id auto-id {:type "snapshot"
                                                       :created-at old-at
                                                       :deleted-at auto-at})

          manual-id (insert-change file-id {:kind       fchanges/snapshot-kind
                                            :created-at old-at
                                            :created-by "user"
                                            :revn       2})]

      (th/db-update! :file {:deleted-at trash-at} {:id file-id})
      (restore-file file-id)

      (t/testing "the file is back"
        (t/is (nil? (:deleted-at (find-file file-id)))))

      (t/testing "a legacy revision keeps its schedule"
        (t/is (= legacy-at (:deleted-at (find-change legacy-id)))))

      (t/testing "an automatic snapshot keeps its retention"
        (t/is (= auto-at (:deleted-at (find-change auto-id)))))

      (t/testing "and so does its payload"
        (t/is (= auto-at (:deleted-at (find-file-data file-id auto-id)))))

      (t/testing "a manual version stays undated and follows the file"
        (t/is (nil? (:deleted-at (find-change manual-id))))))))

(t/deftest deleting-a-file-leaves-every-child-alone
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[_ file] (create-file 1)
          file-id   (:id file)
          trash-at  (ct/in-future {:days 7})
          old-at    (ct/in-past {:hours 2})
          auto-at   (ct/in-future {:days 2})

          legacy-id (insert-revision file-id old-at)
          legacy-at (:deleted-at (find-change legacy-id))

          auto-id   (insert-change file-id {:kind       fchanges/snapshot-kind
                                            :created-at old-at
                                            :created-by "system"
                                            :label      "automatic"
                                            :deleted-at auto-at})
          _         (insert-file-data file-id auto-id {:type "snapshot"
                                                       :created-at old-at
                                                       :deleted-at auto-at})

          manual-id (insert-change file-id {:kind       fchanges/snapshot-kind
                                            :created-at old-at
                                            :created-by "user"
                                            :revn       2})
          _         (insert-file-data file-id manual-id {:type "snapshot"
                                                         :created-at old-at})

          main-id   (uuid/next)
          _         (insert-file-data file-id main-id {:type "main"
                                                       :created-at old-at})]

      (th/db-update! :file {:deleted-at trash-at} {:id file-id})
      (th/run-task! :delete-object {:object     :file
                                    :deleted-at trash-at
                                    :id         file-id})

      (t/testing "the file is in the trash"
        (t/is (= trash-at (:deleted-at (find-file file-id)))))

      (t/testing "no child takes the file's date"
        (t/is (= legacy-at (:deleted-at (find-change legacy-id))))
        (t/is (= auto-at (:deleted-at (find-change auto-id))))
        (t/is (nil? (:deleted-at (find-change manual-id))))
        (t/is (= auto-at (:deleted-at (find-file-data file-id auto-id))))
        (t/is (nil? (:deleted-at (find-file-data file-id manual-id))))
        (t/is (nil? (:deleted-at (find-file-data file-id main-id))))))))

(t/deftest updating-a-snapshot-cannot-reach-a-revision
  ;; An otherwise visible row cannot be pinned or renamed as a snapshot
  ;; just because it has a label.
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[profile file] (create-file 1)
          file-id        (:id file)
          revision-id    (insert-revision file-id test-now)
          where          {:file-id file-id :id revision-id}
          _              (th/db-update! :file-change {:label "Revision"} where)
          revision-at    (:deleted-at (find-change revision-id))

          out (th/command! {::th/type :update-file-snapshot
                            ::rpc/profile-id (:id profile)
                            :file-id file-id
                            :id revision-id
                            :label "renamed"})]

      (t/testing "the RPC rejects the id"
        (t/is (th/ex-info? (:error out)))
        (t/is (th/ex-of-code? (:error out) :snapshot-not-found)))

      (t/testing "and the revision keeps the date it was born with"
        (t/is (= revision-at (:deleted-at (find-change revision-id))))
        (t/is (= "Revision" (:label (find-change revision-id))))))))

(t/deftest deleting-a-snapshot-does-not-mark-a-revision
  (let [[_ file] (create-file 1)
        file-id  (:id file)
        revision (insert-revision file-id (ct/now))
        before   (:deleted-at (find-change revision))]
    (th/run-task! :delete-object {:object :snapshot
                                  :file-id file-id
                                  :id revision
                                  :deleted-at (ct/in-future "3h")})
    (t/is (= before (:deleted-at (find-change revision))))))

(t/deftest a-deleted-then-restored-file-does-not-leak-its-revisions
  ;; The lifecycle that leaked 358,517 rows in production: a file is edited, it
  ;; ends up in the trash, it comes back, and the revisions that were scheduled
  ;; to die an hour after they were written have to die anyway.
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[_ file] (create-file 1)
          file-id   (:id file)
          old-at    (ct/in-past {:hours 2})

          revision-id (insert-revision file-id old-at)
          revision-at (:deleted-at (find-change revision-id))]

      (let [trash-at (ct/in-future {:days 7})]
        (th/db-update! :file {:deleted-at trash-at} {:id file-id})
        (th/run-task! :delete-object {:object     :file
                                      :deleted-at trash-at
                                      :id         file-id}))

      (t/testing "deleting the file leaves the revision schedule alone"
        (t/is (= revision-at (:deleted-at (find-change revision-id)))))

      (restore-file file-id)

      (t/testing "restoring the file leaves it alone too"
        (t/is (= revision-at (:deleted-at (find-change revision-id)))))

      (th/run-task! :objects-gc {})

      (t/testing "so the collector takes it"
        (t/is (nil? (find-change revision-id)))))))

(t/deftest restoring-a-file-keeps-a-version-deleted-before-the-trash
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[_ file] (create-file 1)
          file-id   (:id file)
          version-id (insert-change file-id {:kind       fchanges/snapshot-kind
                                             :created-at test-now
                                             :created-by "user"
                                             :label      "deleted version"})
          _          (insert-file-data file-id version-id {:type "snapshot"
                                                           :created-at test-now})
          deleted-at (ct/plus test-now (ct/duration {:hours 1}))]

      (th/run-task! :delete-object {:object     :snapshot
                                    :id         version-id
                                    :file-id    file-id
                                    :deleted-at deleted-at})
      (t/is (= deleted-at (:deleted-at (find-change version-id))))

      (let [trash-at (ct/in-future {:days 7})]
        (th/db-update! :file {:deleted-at trash-at} {:id file-id})
        (th/run-task! :delete-object {:object     :file
                                      :deleted-at trash-at
                                      :id         file-id}))

      (restore-file file-id)

      (t/testing "the version the user deleted stays deleted"
        (t/is (= deleted-at (:deleted-at (find-change version-id))))
        (t/is (= deleted-at (:deleted-at (find-file-data file-id version-id))))))))

;; --- Legacy trash dates (migration 0161)

(def ^:private clear-legacy-trash-dates
  (mg/resource "app/migrations/sql/0161-clear-legacy-trash-dates.sql"))

(defn- apply-clear-legacy-trash-dates!
  []
  (db/tx-run! th/*system*
              (fn [{:keys [::db/conn]}]
                (clear-legacy-trash-dates conn))))

(t/deftest a-migration-clears-the-dates-of-a-trashed-file-before-its-restore
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[_ file]   (create-file 1)
          file-id     (:id file)
          old-at      (ct/in-past {:hours 2})
          trash-at    (ct/in-future {:days 7})
          version-id  (insert-change file-id {:kind       fchanges/snapshot-kind
                                              :created-at old-at
                                              :created-by "system"
                                              :label      "automatic"
                                              :deleted-at trash-at})
          revision-id (insert-revision file-id old-at)
          fragment-id (uuid/next)]

      ;; The previous release dated every child when the file went to the
      ;; trash. Without the migration the collector deletes them after the
      ;; file comes back.
      (th/db-update! :file {:deleted-at trash-at} {:id file-id})
      (th/db-update! :file-data {:deleted-at trash-at} {:file-id file-id :id file-id})
      (insert-file-data file-id version-id {:type "snapshot"
                                            :created-at old-at
                                            :deleted-at trash-at})
      (insert-file-data file-id revision-id {:type "revision"
                                             :created-at old-at
                                             :deleted-at trash-at})
      (insert-file-data file-id fragment-id {:type "fragment"
                                             :created-at old-at
                                             :deleted-at trash-at})

      (apply-clear-legacy-trash-dates!)
      (restore-file file-id)
      (th/run-task! :objects-gc {})

      (t/testing "the main row the migration cleared survives the collector"
        (t/is (some? (find-file-data file-id file-id))))

      (t/testing "a version dated by the old trash follows the file again"
        (t/is (nil? (:deleted-at (find-change version-id))))
        (t/is (some? (find-file-data file-id version-id))))

      (t/testing "the fragment follows the file and the revision payload keeps its schedule"
        (t/is (some? (find-file-data file-id fragment-id)))
        (t/is (nil? (find-file-data file-id revision-id))))

      (t/testing "a legacy revision keeps its own hour and the collector takes it"
        (t/is (nil? (find-change revision-id)))))))
