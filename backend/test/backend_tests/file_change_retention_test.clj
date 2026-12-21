;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.file-change-retention-test
  "Lifetime of `file_change` and `file_data` rows through the file lifecycle.

  A row carries `deleted_at` only when it has its own schedule: automatic
  snapshots and rows deleted on purpose. A revision or a manual version
  without a date follows the file: the trash does not date it, and the
  collector removes it with the expired file.
  Revisions with a preexisting expiry keep their own schedule."
  (:require
   [app.binfile.common :as bfc]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.features.file-snapshots :as fsnap]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.files :as files]
   [app.tasks.objects-gc :as objects-gc]
   [app.util.blob :as blob]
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
  "Return the ID of a history fixture with its payload and retention date."
  [file-id {:keys [label created-at deleted-at created-by revn]
            :or {revn 1}}]
  (let [created-at (or created-at (ct/now))
        id         (uuid/next)]
    (th/insert-history {:id         id
                        :file-id    file-id
                        :created-at created-at
                        :updated-at created-at
                        :deleted-at deleted-at
                        :revn       revn
                        :version    0
                        :created-by (or created-by "system")
                        :label      label
                        :kind       (if label fchanges/snapshot-kind fchanges/revision-kind)
                        :changes    (when-not label (blob/encode []))}
                       {:type        (if label "snapshot" "revision")
                        :created-at  created-at
                        :modified-at created-at
                        :data        (blob/encode (if label {:fixture true} (th/revision-payload [])))})
    id))

(defn- insert-revision
  "A revision with a canonical payload and a preexisting one-hour expiry."
  [file-id created-at]
  (insert-change file-id {:created-at created-at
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
  [profile file]
  (let [changes [(th/add-rect-change (first (get-in file [:data :pages])) (uuid/next))]
        params  {::th/type :update-file-v2
                 ::rpc/profile-id (:id profile)
                 :id (:id file)
                 :session-id (uuid/next)
                 :revn (:revn file)
                 :vern (:vern file)
                 :features (:features file)
                 :commits [(th/editor-commit changes (:revn file))]}
        result  (th/command! params)]
    (t/is (nil? (:error result)))
    (-> result :result :written peek :id)))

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

(defn- run-while-restore-holds-file-lock
  [profile file deadline f]
  (let [restore  @#'files/restore-files
        admitted (promise)
        release  (promise)]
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
              (f))
            (finally
              (deliver release true)))
          (deref restoring 10000 ::timeout))))))

(t/deftest restore-clears-snapshot-dates-like-the-previous-release
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[_ file]       (create-file 1)
          file-id        (:id file)
          trash-at       (ct/in-future {:days 30})
          snapshot-at    (ct/in-future {:days 7})
          snapshot-id    (insert-change file-id {:label "Automatic" :deleted-at snapshot-at})]
      (th/db-update! :file-change {:label nil} {:file-id file-id :id snapshot-id})
      (th/db-update! :file {:deleted-at trash-at} {:id file-id})
      (th/db-update! :file-data {:deleted-at trash-at} {:file-id file-id :id snapshot-id})
      (restore-file file-id)
      (t/is (nil? (:deleted-at (find-change snapshot-id))))
      (t/is (nil? (:deleted-at (find-file-data file-id snapshot-id)))))))

(t/deftest restore-clears-only-inherited-revision-dates
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[_ file]    (create-file 1)
          file-id     (:id file)
          trash-at    (ct/in-future {:days 30})
          other-at    (ct/in-future {:days 7})
          retained-id (insert-change file-id {:deleted-at trash-at})
          distinct-id (insert-change file-id {:deleted-at other-at :revn 2})]
      (th/db-update! :file-change {:label "Not a version"} {:file-id file-id :id distinct-id})
      (th/db-update! :file {:deleted-at trash-at} {:id file-id})
      (restore-file file-id)
      (t/is (nil? (:deleted-at (find-change retained-id))))
      (t/is (nil? (:deleted-at (find-file-data file-id retained-id))))
      (t/is (= other-at (:deleted-at (find-change distinct-id))))
      (t/is (= other-at (:deleted-at (find-file-data file-id distinct-id)))))))

(th/deftest-before-payload-fk new-revisions-are-not-dated-and-existing-expiry-still-applies
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[_ old-file]       (create-file 1)
          [owner file]       (create-file 2)
          old-file-id        (:id old-file)
          expiring-id        (insert-revision old-file-id test-now)
          id                 (save-file owner file)
          expires-at         (ct/plus test-now revision-lifetime)]
      (t/is (= expires-at (:deleted-at (find-change expiring-id))))
      (t/is (= expires-at (:deleted-at (find-file-data old-file-id expiring-id))))
      (binding [ct/*clock* (ct/fixed-clock (ct/plus expires-at revision-lifetime))]
        (th/run-legacy-objects-gc {}))
      (t/is (nil? (find-change expiring-id)))
      (t/is (nil? (find-file-data old-file-id expiring-id)))
      (let [row     (find-change id)
            payload (find-file-data (:id file) id)
            commits (some-> payload :data blob/decode :commits)]
        (t/is (nil? (:deleted-at row)))
        (t/is (nil? (:deleted-at payload)))
        (t/is (nil? (:retained (fdata/decode-metadata (:metadata payload))))
              "the payload carries no retention marker")
        (t/is (seq commits))
        (t/is (= (blob/decode (:changes row)) (into [] (mapcat :redo-changes) commits)))))))

(t/deftest a-restored-file-keeps-its-storage-backed-revision
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[profile file] (create-file 1)
          file-id        (:id file)
          revision-id    (save-file profile file)
          payload        (blob/decode (:data (find-file-data file-id revision-id)))]
      (th/store-file-data-in-storage file-id revision-id)
      (let [stored (find-file-data file-id revision-id)]
        (t/is (= "storage" (:backend stored)))
        (t/is (uuid? (:storage-object-id stored)))
        (t/is (nil? (:retained (fdata/decode-metadata (:metadata stored)))))
        (t/is (= 1 (:revn (th/db-get :file-change {:file-id file-id
                                                   :id revision-id
                                                   :kind fchanges/revision-kind}))))
        (t/is (= payload (get-revision-data stored))))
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

;; TODO(P13): Re-enable once offload skips metadata-only base revisions.
#_(t/deftest offload-preserves-a-revision-with-empty-redo
    (binding [ct/*clock* (ct/fixed-clock test-now)]
      (let [[_ file]    (create-file 1)
            file-id     (:id file)
            revision-id (insert-change file-id {})
            before      (blob/decode (:data (find-file-data file-id revision-id)))]
        (t/is (pos? (:offloaded (th/run-task! :offload-file-data {:file-id file-id}))))
        (let [after (find-file-data file-id revision-id)]
          (t/is (= "storage" (:backend after)))
          (t/is (= "revision" (:type after)))
          (t/is (nil? (:deleted-at after)))
          (t/is (= [[]] (mapv :redo-changes (:commits before))))
          (t/is (= before (get-revision-data after)))))))

(t/deftest a-restore-admitted-before-expiry-keeps-both-rows-during-gc
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[profile file]  (create-file 1)
          [_ control]     (create-file 2)
          file-id         (:id file)
          control-id      (:id control)
          revision-id     (save-file profile file)
          payload         (blob/decode (:data (find-file-data file-id revision-id)))]
      ;; The control file is expired in the same pass. The collector must
      ;; delete its undated main row, which proves that the `file_data` chunk
      ;; ran and was not skipped silently.
      (th/db-update! :file {:deleted-at (ct/in-past {:hours 1})} {:id control-id})
      (request-delete profile file)
      ;; Give the control the history shape that the legacy purge can delete.
      (th/delete-initial-file-base control-id)
      (let [deadline (:deleted-at (find-file file-id))]
        (t/is (= #{file-id}
                 (run-while-restore-holds-file-lock
                  profile file deadline
                  (fn []
                    (th/run-legacy-objects-gc {})
                    (t/is (some? (find-change revision-id)))
                    (t/is (some? (find-file-data file-id revision-id)))
                    (t/is (nil? (find-file-data control-id control-id))
                          "the control file's payload is deleted in the same pass"))))))
      (t/is (nil? (:deleted-at (find-file file-id))))
      (let [restored (find-file-data file-id revision-id)]
        (t/is (nil? (:deleted-at (find-change revision-id))))
        (t/is (nil? (:deleted-at restored)))
        (t/is (= payload (some-> restored :data blob/decode))))
      (t/is (= 1 (:revn (bfc/get-file th/*system* file-id :realize? true)))))))

(t/deftest legacy-trash-dates-do-not-let-gc-bypass-an-admitted-restore
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[profile file] (create-file 1)
          file-id        (:id file)
          revision-id    (save-file profile file)
          current        (bfc/get-file th/*system* file-id)
          document       (:data (bfc/get-file th/*system* file-id :realize? true))
          fragments      (fdata/get-used-pointer-ids (:data current))
          trash-at       (ct/in-future {:days 7})
          snapshot       (fsnap/create th/*system* current {:label "Manual"
                                                            :created-by "user"
                                                            :profile-id (:id profile)})]
      (t/is (seq fragments))
      ;; Reproduce the old writer's dates without running a data migration.
      (th/db-update! :file {:deleted-at trash-at} {:id file-id})
      (th/db-update! :file-data {:deleted-at trash-at} {:file-id file-id})
      (th/db-update! :file-change {:deleted-at trash-at} {:file-id file-id})
      (binding [ct/*clock* (ct/fixed-clock (ct/minus trash-at (ct/duration {:millis 1})))]
        (th/run-legacy-objects-gc {}))
      (t/is (= #{file-id}
               (run-while-restore-holds-file-lock
                profile file trash-at
                #(th/run-legacy-objects-gc {}))))
      (binding [ct/*clock* (ct/fixed-clock trash-at)]
        (th/run-legacy-objects-gc {}))
      (t/testing "the current document and the snapshot are still readable"
        (when (t/is (some? (find-file-data file-id file-id)))
          (t/is (= document (:data (bfc/get-file th/*system* file-id :realize? true)))))
        (doseq [id fragments]
          (t/is (some? (th/db-get :file-data {:file-id file-id :id id}))))
        (let [out (th/command! {::th/type :get-file-snapshot
                                ::rpc/profile-id (:id profile)
                                :file-id file-id
                                :id (:id snapshot)})]
          (t/is (nil? (:error out)))))
      (t/testing "the revision and manual snapshot follow the restored file"
        (t/is (some? (th/db-get :file-change {:file-id file-id :id revision-id})))
        (t/is (some? (th/db-get :file-data {:file-id file-id :id revision-id})))
        (t/is (some? (th/db-get :file-change {:file-id file-id :id (:id snapshot)})))
        (t/is (some? (th/db-get :file-data {:file-id file-id :id (:id snapshot)})))))))

(th/deftest-before-payload-fk gc-at-the-deadline-prevents-restore-before-the-file-row-is-deleted
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[profile file] (create-file 1)
          file-id        (:id file)
          revision-id    (save-file profile file)
          purge-files    @#'objects-gc/delete-files-chunk
          rows-deleted   (promise)
          release        (promise)]
      (request-delete profile file)
      (let [deadline (:deleted-at (find-file file-id))]
        (th/db-update! :file-data {:deleted-at deadline} {:file-id file-id})
        (th/db-update! :file-change {:deleted-at deadline} {:file-id file-id}))
      ;; Keep the ordinary revision to verify that the legacy purge deletes it.
      (th/delete-initial-file-base file-id)
      (binding [ct/*clock* (ct/fixed-clock (:deleted-at (find-file file-id)))]
        (with-redefs-fn {#'objects-gc/delete-files-chunk
                         (fn [cfg ids]
                           (deliver rows-deleted true)
                           (when (= ::timeout (deref release 15000 ::timeout))
                             (throw (ex-info "Timed out waiting for restore" {})))
                           (purge-files cfg ids))}
          (fn []
            (let [collecting (future (th/run-legacy-objects-gc {}))]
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

(th/deftest-before-payload-fk permanent-delete-collects-a-storage-backed-revision-and-its-file
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[profile file] (create-file 1)
          file-id        (:id file)
          revision-id    (save-file profile file)]
      (th/store-file-data-in-storage file-id revision-id)
      (let [storage-id (:storage-object-id (find-file-data file-id revision-id))]
        (t/is (uuid? storage-id))
        (th/run-task! :storage-gc-touched {:skip-delay true})
        (t/is (nil? (:touched-at (th/db-get :storage-object {:id storage-id}))))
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
          ;; The legacy purge must still remove the ordinary revision.
          (th/delete-initial-file-base file-id)
          (th/run-legacy-objects-gc {})
          (t/is (nil? (find-change revision-id)))
          (t/is (nil? (find-file-data file-id revision-id)))
          (t/is (nil? (find-file file-id)))
          (t/is (= #{} (request-restore profile file)))
          (t/is (some? (:touched-at (th/db-get :storage-object {:id storage-id}))))
          (th/run-task! :storage-gc-touched {:skip-delay true})
          (t/is (some? (:deleted-at (th/db-get :storage-object {:id storage-id}
                                               {::db/remove-deleted false})))))))))

(t/deftest deleting-a-file-leaves-every-child-alone
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[_ file] (create-file 1)
          file-id   (:id file)
          trash-at  (ct/in-future {:days 7})
          old-at    (ct/in-past {:hours 2})
          auto-at   (ct/in-future {:days 2})

          dated-id  (insert-revision file-id old-at)
          dated-at  (:deleted-at (find-change dated-id))

          auto-id   (insert-change file-id {:created-at old-at
                                            :created-by "system"
                                            :label      "automatic"
                                            :deleted-at auto-at})
          manual-id (insert-change file-id {:created-at old-at
                                            :created-by "user"
                                            :label      "manual"
                                            :revn       2})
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
        (t/is (= dated-at (:deleted-at (find-change dated-id))))
        (t/is (= auto-at (:deleted-at (find-change auto-id))))
        (t/is (nil? (:deleted-at (find-change manual-id))))
        (t/is (= auto-at (:deleted-at (find-file-data file-id auto-id))))
        (t/is (nil? (:deleted-at (find-file-data file-id manual-id))))
        (t/is (nil? (:deleted-at (find-file-data file-id main-id))))))))

(t/deftest updating-a-snapshot-cannot-reach-a-labelled-revision
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[profile file] (create-file 1)
          file-id        (:id file)
          revision-id    (insert-revision file-id test-now)
          revision-at    (:deleted-at (find-change revision-id))
          _              (th/db-update! :file-change {:label "Not a version"} {:file-id file-id :id revision-id})

          out (th/command! {::th/type :update-file-snapshot
                            ::rpc/profile-id (:id profile)
                            :file-id file-id
                            :id revision-id
                            :label "renamed"})]

      (t/testing "the RPC rejects the id"
        (t/is (th/ex-info? (:error out)))
        (t/is (= :not-found (:type (ex-data (:error out))))))

      (t/testing "and the revision keeps the date it was born with"
        (t/is (= revision-at (:deleted-at (find-change revision-id))))))))

(th/deftest-before-payload-fk a-deleted-then-restored-file-does-not-leak-its-revisions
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

      (th/run-legacy-objects-gc {})

      (t/testing "so the collector takes it"
        (t/is (nil? (find-change revision-id)))))))

(t/deftest file-restore-brings-back-an-unpurged-deleted-snapshot-like-the-previous-release
  (binding [ct/*clock* (ct/fixed-clock test-now)]
    (let [[_ file] (create-file 1)
          file-id   (:id file)
          version-id (insert-change file-id {:created-at test-now
                                             :created-by "user"
                                             :label      "deleted version"})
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

      (t/is (nil? (:deleted-at (find-change version-id))))
      (t/is (nil? (:deleted-at (find-file-data file-id version-id)))))))
