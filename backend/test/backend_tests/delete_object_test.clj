;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.delete-object-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.file-changes :as fchanges]
   [app.features.file-lifecycle :as lifecycle]
   [app.jobs :as jobs]
   [app.msgbus :as mbus]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.files :as files]
   [app.storage :as sto]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- get-pending-deletes
  []
  (th/db-query :job {:name "delete-object" :status "new"}))

(defn- restore-stream
  [profile file-ids]
  (th/command! {::th/type :restore-deleted-team-files
                ::rpc/profile-id (:id profile)
                :team-id (:default-team-id profile)
                :ids file-ids}))

(defn- check-restore-error [out code]
  (let [[event data] (last (th/consume-sse (:result out)))]
    (t/is (= :error event))
    (t/is (= code (:code data)))
    data))

(defn- run-purge-scheduler
  [job-name]
  (let [job-id (jobs/submit th/*system* {::jobs/name job-name
                                         ::jobs/queue :maintenance
                                         ::jobs/params {}})]
    (th/execute-job th/*system* {:id job-id})))

(defn- restore-files-in-trash
  [profile file-ids]
  (let [out (restore-stream profile file-ids)]
    (t/is (nil? (:error out)))
    (t/is (= [:end file-ids] (last (th/consume-sse (:result out)))))))

(defn- get-deletion-mark
  [object id]
  (:deleted-at (th/db-get object {:id id} {::db/remove-deleted false})))

(t/deftest trash-uses-the-earliest-file-or-project-deadline
  (let [profile    (th/create-profile* 1)
        team-id    (:default-team-id profile)
        project-id (:id (th/create-project* 1 {:profile-id (:id profile) :team-id team-id}))
        opts       {:profile-id (:id profile) :project-id project-id}
        file-id    (:id (th/create-file* 1 opts))
        sibling-id (:id (th/create-file* 2 opts))
        deadline   (ct/inst "2026-10-31T00:00:00Z")
        later      (ct/plus deadline (ct/duration "1h"))
        get-trash  #(-> (th/command! {::th/type :get-team-deleted-files
                                      ::rpc/profile-id (:id profile)
                                      :team-id team-id})
                        :result)]
    (th/db-update! :project {:deleted-at deadline} {:id project-id})
    (th/db-update! :file {:deleted-at later} {:id file-id})
    (binding [ct/*clock* (ct/fixed-clock (ct/minus deadline (ct/duration "1s")))]
      (t/is (= {file-id deadline sibling-id deadline}
               (into {} (map (juxt :id :will-be-deleted-at)) (get-trash)))))
    (binding [ct/*clock* (ct/fixed-clock deadline)]
      (t/is (empty? (get-trash))))))

(t/deftest permanent-delete-keeps-an-earlier-deadline
  (let [profile    (th/create-profile* 1)
        team-id    (:default-team-id profile)
        project-id (:id (th/create-project* 1 {:profile-id (:id profile) :team-id team-id}))
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))
        expired    (ct/truncate (ct/in-past "1h") :micros)]
    (th/db-update! :file {:deleted-at expired} {:id file-id})
    (th/db-update! :project {:deleted-at expired} {:id project-id})
    (let [out (th/command! {::th/type :permanently-delete-team-files
                            ::rpc/profile-id (:id profile)
                            :team-id team-id
                            :ids #{file-id}
                            :project-ids #{project-id}})]
      (t/is (= [:end #{file-id}] (last (th/consume-sse (:result out)))))
      (t/is (= expired (get-deletion-mark :file file-id)))
      (t/is (= expired (get-deletion-mark :project project-id))))))

(t/deftest restore-progress-does-not-depend-on-workers-or-the-purge-backlog
  (let [profile (th/create-profile* 1)
        other   (th/create-profile* 2)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        foreign (:id (th/create-file* 2 {:profile-id (:id other)
                                         :project-id (:default-project-id other)}))]
    (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id file-id})
    (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id foreign})
    (dotimes [_ 40]
      (let [id (uuid/next)]
        (jobs/submit th/*system* {::jobs/name :purge-file
                                  ::jobs/queue :maintenance
                                  ::jobs/delay (ct/duration "1h")
                                  ::jobs/params {:file-id id :deletion-source {:type :file :id id}}})))
    (let [pending #(into #{} (map :id) (th/db-query :job {:name "purge-file" :status "new"}))
          before  (pending)]
      (t/is (= 40 (count before)))
      (with-redefs [jobs/get-job (fn [& _] (throw (ex-info "Unexpected job lookup" {})))]
        (t/is (= [[:progress {:file-id file-id :index 1 :total 2}] [:end #{file-id}]]
                 (th/consume-sse (:result (restore-stream profile #{file-id foreign}))))))
      (t/is (= before (pending)))
      (t/is (nil? (get-deletion-mark :file file-id)))
      (t/is (some? (get-deletion-mark :file foreign))))))

(t/deftest empty-restore-returns-no-files
  (restore-files-in-trash (th/create-profile* 1) #{}))

(t/deftest restore-compares-paths-independently-of-lock-order
  (let [profile (th/create-profile* 1)
        opts    {:profile-id (:id profile) :team-id (:default-team-id profile)}
        first-p (th/create-project* 1 (assoc opts :id #uuid "10000000-0000-0000-0000-000000000001"))
        last-p  (th/create-project* 2 (assoc opts :id #uuid "20000000-0000-0000-0000-000000000002"))
        a       (th/create-file* 1 {:id #uuid "10000000-0000-0000-0000-000000000003"
                                    :profile-id (:id profile) :project-id (:id last-p)})
        b       (th/create-file* 2 {:id #uuid "20000000-0000-0000-0000-000000000004"
                                    :profile-id (:id profile) :project-id (:id first-p)})]
    (th/db-update! :project {:deleted-at (ct/in-future "24h")} {:id (:id first-p)})
    (th/db-update! :file {:deleted-at (ct/in-future "12h")} {:id (:id a)})
    (restore-files-in-trash profile #{(:id a) (:id b)})
    (t/is (nil? (get-deletion-mark :project (:id first-p))))
    (t/is (nil? (get-deletion-mark :file (:id a))))))

(t/deftest legacy-restore-rejects-the-whole-selection-when-a-file-expires
  (let [profile   (th/create-profile* 1)
        opts      {:profile-id (:id profile) :project-id (:default-project-id profile)}
        restorable (:id (th/create-file* 1 opts))
        expired   (:id (th/create-file* 2 opts))]
    (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id restorable})
    (th/db-update! :file {:deleted-at (ct/now)} {:id expired})
    (let [out    (restore-stream profile #{restorable expired})
          frames (th/consume-sse (:result out))]
      (t/is (= [:error] (mapv first frames)))
      (t/is (= :restore-deadline-expired (get-in frames [0 1 :code])))
      (t/is (some? (get-deletion-mark :file expired)))
      (t/is (some? (get-deletion-mark :file restorable))))
    (let [out (restore-stream profile #{restorable})]
      (t/is (= [:end #{restorable}] (last (th/consume-sse (:result out))))))))

(t/deftest permanent-delete-does-not-advance-the-personal-default-project
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        future     (ct/in-future "48h")]
    (th/db-update! :project {:deleted-at future} {:id project-id})
    (let [before (get-deletion-mark :project project-id)
          out    (th/command! {::th/type :permanently-delete-team-files
                               ::rpc/profile-id (:id profile)
                               :team-id (:default-team-id profile)
                               :ids #{}
                               :project-ids #{project-id}})]
      (t/is (nil? (:error out)))
      (t/is (= [:end #{}] (last (th/consume-sse (:result out)))))
      (t/is (= before (get-deletion-mark :project project-id)))
      (t/is (empty? (get-pending-deletes))))))

(defn- check-restore-contention [table]
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        id      (case table
                  :profile (:id profile)
                  :project (:default-project-id profile)
                  :file file-id)]
    (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id file-id})
    (db/tx-run! (assoc th/*system* ::db/rollback true)
                (fn [cfg]
                  (db/get cfg table {:id id} {::db/remove-deleted false ::db/for-update true})
                  (check-restore-error (restore-stream profile #{file-id}) :database-unavailable)
                  (t/is (some? (get-deletion-mark :file file-id)))))
    (restore-files-in-trash profile #{file-id})))

(t/deftest restore-reports-a-locked-file
  (check-restore-contention :file))

(t/deftest restore-reports-a-locked-project
  (check-restore-contention :project))

(t/deftest restore-reports-a-locked-profile
  (check-restore-contention :profile))

(t/deftest restore-holds-the-requester-through-the-last-write
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        restore @#'files/restore-files-and-projects
        state   (atom nil)]
    (th/db-update! :file {:deleted-at (ct/in-future "24h")} {:id (:id file)})
    (with-redefs-fn {#'files/restore-files-and-projects
                     (fn [cfg rows total]
                       (let [result (restore cfg rows total)]
                         ;; An update to deleted_at needs a NO KEY UPDATE lock.
                         (try
                           (th/db-exec-one! ["SELECT id FROM profile WHERE id = ? FOR NO KEY UPDATE NOWAIT"
                                             (:id profile)])
                           (catch java.sql.SQLException cause
                             (reset! state (.getSQLState cause))))
                         result))}
      #(restore-files-in-trash profile #{(:id file)}))
    (t/is (= "55P03" @state))
    (t/is (nil? (get-deletion-mark :file (:id file))))))

(defn- check-marked-editor [deadline]
  (let [owner   (th/create-profile* 1)
        editor  (th/create-profile* 2)
        team-id (:default-team-id owner)
        file-id (:id (th/create-file* 1 {:profile-id (:id owner)
                                         :project-id (:default-project-id owner)}))
        member  {:profile-id (:id editor) :team-id team-id}]
    (th/db-insert! :team-profile-rel (assoc member :can-edit true))
    (th/db-update! :file {:deleted-at (ct/in-future "24h")} {:id file-id})
    (let [out (restore-stream (assoc editor :default-team-id team-id) #{file-id})]
      (th/db-update! :profile {:deleted-at deadline} {:id (:id editor)})
      (t/is (:can-edit (th/db-get :team-profile-rel member)))
      (t/is (= :not-found (:type (check-restore-error out :object-not-found))))
      (t/is (some? (get-deletion-mark :file file-id))))))

(t/deftest restore-denies-an-editor-marked-for-future-deletion
  (check-marked-editor (ct/in-future "24h")))

(t/deftest restore-denies-an-editor-past-the-deletion-deadline
  (check-marked-editor (ct/in-past "1h")))

(t/deftest restore-denies-a-missing-requester
  (let [owner (th/create-profile* 1)
        out   (restore-stream (assoc owner :id (uuid/next)) #{})]
    (t/is (= :not-found (:type (check-restore-error out :object-not-found))))))

(t/deftest restore-denies-a-hidden-team
  (let [owner (th/create-profile* 1)
        file  (th/create-file* 1 {:profile-id (:id owner)
                                  :project-id (:default-project-id owner)})
        out   (restore-stream owner #{(:id file)})]
    (th/db-update! :file {:deleted-at (ct/in-future "24h")} {:id (:id file)})
    (th/db-update! :profile {:deleted-at (ct/in-future "24h")} {:id (:id owner)})
    (check-restore-error out :object-not-found)
    (t/is (some? (get-deletion-mark :file (:id file))))))

(t/deftest restore-does-not-write-while-account-deletion-is-in-flight
  (let [owner   (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id owner) :team-id (:default-team-id owner)})
        opts    {:profile-id (:id owner) :project-id (:id project)}
        file    (th/create-file* 1 opts)
        sibling (th/create-file* 2 opts)
        out     (restore-stream owner #{(:id file)})]
    (th/db-update! :project {:deleted-at (ct/in-future "24h")} {:id (:id project)})
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/update! cfg :profile {:deleted-at (ct/in-future "1h")} {:id (:id owner)})
                  (check-restore-error out :database-unavailable)))
    (check-restore-error (restore-stream owner #{(:id file)}) :object-not-found)
    (t/is (some? (get-deletion-mark :project (:id project))))
    (t/is (nil? (get-deletion-mark :file (:id sibling))))))

(t/deftest restore-rechecks-the-project-deadline-at-execution
  (let [profile    (th/create-profile* 1)
        project-id (:id (th/create-project* 1 {:profile-id (:id profile)
                                               :team-id (:default-team-id profile)}))
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile)
                                            :project-id project-id}))
        sibling-id (:id (th/create-file* 2 {:profile-id (:id profile)
                                            :project-id project-id}))
        deadline   (ct/inst "2026-10-31T00:00:00Z")]
    (th/db-update! :project {:deleted-at deadline} {:id project-id})
    (let [out (binding [ct/*clock* (ct/fixed-clock (ct/minus deadline (ct/duration "1s")))]
                (restore-stream profile #{file-id}))]
      (t/is (nil? (:error out)))
      (binding [ct/*clock* (ct/fixed-clock deadline)]
        (check-restore-error out :restore-deadline-expired))
      (t/is (some? (get-deletion-mark :project project-id)))
      (t/is (nil? (get-deletion-mark :file sibling-id))))))

(t/deftest project-purge-scheduler-discovers-a-root-with-legacy-marks
  (let [profile  (th/create-profile* 1)
        project  (th/create-project* 1 {:profile-id (:id profile) :team-id (:default-team-id profile)})
        file     (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
        revision (uuid/next)
        deadline (ct/truncate (ct/in-past "1h") :micros)]
    (th/insert-history {:id revision :file-id (:id file) :kind fchanges/revision-kind :revn 1}
                       {:type "revision"})
    (th/db-update! :project {:deleted-at deadline} {:id (:id project)})
    (th/db-update! :file {:deleted-at deadline} {:id (:id file)})
    (t/is (pos? (get-in (run-purge-scheduler :purge-project-scheduler) [:result :admitted])))
    (t/is (= deadline (get-deletion-mark :project (:id project))))
    (t/is (= deadline (get-deletion-mark :file (:id file))))
    (t/is (nil? (:deleted-at (th/db-get :file-change {:id revision :file-id (:id file)}
                                        {::db/remove-deleted false}))))
    (t/is (nil? (:deleted-at (th/db-get :file-data {:id revision :file-id (:id file)}
                                        {::db/remove-deleted false}))))
    (let [job     (first (th/db-query :job {:name "purge-project" :status "new"}))
          job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-project)
          params  (jobs/decode-params job-def (:params job))]
      (t/is (= {:type :project :id (:id project)} (:deletion-source params))))))

(t/deftest file-deletion-marks-only-the-file-without-enqueuing-a-cascade
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        result  (th/command! {::th/type :delete-file
                              ::rpc/profile-id (:id profile)
                              :id (:id file)})]
    (t/is (nil? (:error result)))
    (t/is (some? (get-deletion-mark :file (:id file))))
    (t/is (empty? (get-pending-deletes)))))

(t/deftest file-deletion-rolls-back-when-notification-fails
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    (with-redefs [mbus/pub! (fn [& _] (throw (ex-info "Notification failed" {:type :internal})))]
      (let [result (th/command! {::th/type :delete-file
                                 ::rpc/profile-id (:id profile)
                                 :id (:id file)})]
        (t/is (th/ex-of-type? (:error result) :internal))))
    (t/is (nil? (get-deletion-mark :file (:id file))))
    (t/is (empty? (get-pending-deletes)))))

(t/deftest restoring-a-project-keeps-independently-deleted-files
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
        sibling (th/create-file* 2 {:profile-id (:id profile) :project-id (:id project)})
        live    (th/create-file* 3 {:profile-id (:id profile) :project-id (:id project)})
        deadline (ct/in-future "24h")]
    (th/db-update! :project {:deleted-at deadline} {:id (:id project)})
    (th/db-update! :file {:deleted-at (ct/plus deadline "1h")} {:id (:id sibling)})
    (let [stored-deadline  (get-deletion-mark :project (:id project))
          sibling-deadline (get-deletion-mark :file (:id sibling))]
      (restore-files-in-trash profile #{(:id file)})
      (t/is (nil? (get-deletion-mark :project (:id project))))
      (t/is (nil? (get-deletion-mark :file (:id file))))
      (t/is (= stored-deadline (get-deletion-mark :file (:id live))))
      (t/is (= sibling-deadline (get-deletion-mark :file (:id sibling)))))))

(t/deftest restoring-a-file-keeps-independently-deleted-media
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        storage (::sto/storage th/*system*)
        object  (sto/put-object! storage {::sto/content (sto/content "media")
                                          :bucket "file-media-object"
                                          :content-type "image/png"})
        media   (th/create-file-media-object* {:file-id (:id file) :media-id (:id object)})
        at      (ct/truncate (ct/in-future "24h") :micros)]
    (th/db-update! :file {:deleted-at at} {:id (:id file)})
    (th/db-update! :file-media-object {:deleted-at (ct/plus at "1h")} {:id (:id media)})
    (restore-files-in-trash profile #{(:id file)})
    (t/is (nil? (get-deletion-mark :file (:id file))))
    (t/is (some? (:deleted-at (th/db-get :file-media-object {:id (:id media)}
                                         {::db/remove-deleted false}))))))

(t/deftest restoring-a-project-does-not-report-an-independently-marked-file-as-restored
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
        at      (ct/truncate (ct/in-future "24h") :micros)]
    (th/db-update! :project {:deleted-at at} {:id (:id project)})
    (th/db-update! :file {:deleted-at (ct/plus at "1h")} {:id (:id file)})
    (let [out (restore-stream profile #{(:id file)})]
      (t/is (nil? (:error out)))
      (t/is (= [:end #{}] (last (th/consume-sse (:result out))))))
    (t/is (nil? (get-deletion-mark :project (:id project))))
    (t/is (= (ct/truncate (ct/plus at "1h") :micros)
             (get-deletion-mark :file (:id file))))))

(t/deftest restoring-a-project-ignores-an-expired-independent-file
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})]
    (th/db-update! :project {:deleted-at (ct/in-future "24h")} {:id (:id project)})
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id (:id file)})
    (let [out (restore-stream profile #{(:id file)})]
      (t/is (nil? (:error out)))
      (t/is (= [:end #{}] (last (th/consume-sse (:result out))))))
    (t/is (nil? (get-deletion-mark :project (:id project))))
    (t/is (some? (get-deletion-mark :file (:id file))))))

(t/deftest permanent-delete-advances-the-file-deadline-without-a-cascade
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    (th/db-update! :file {:deleted-at (ct/in-future "24h")} {:id (:id file)})
    (let [result (th/command! {::th/type :permanently-delete-team-files
                               ::rpc/profile-id (:id profile)
                               :team-id (:default-team-id profile)
                               :ids #{(:id file)}})]
      (t/is (nil? (:error result)))
      (th/consume-sse (:result result)))
    (t/is (not (ct/is-after? (get-deletion-mark :file (:id file)) (ct/now))))
    (t/is (empty? (get-pending-deletes)))))

(t/deftest permanent-project-delete-authorizes-files-without-advancing-their-deadlines
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        project (th/create-project* 1 {:profile-id (:id profile) :team-id team-id})
        cover   (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
        get-row #(th/db-get %1 {:id %2} {::db/remove-deleted false})]
    (th/db-update! :project {:deleted-at (ct/in-future "48h")} {:id (:id project)})
    (th/db-update! :file {:deleted-at (ct/in-future "24h")} {:id (:id cover)})
    (let [before (:deleted-at (get-row :file (:id cover)))
          out    (th/command! {::th/type :permanently-delete-team-files
                               ::rpc/profile-id (:id profile)
                               :team-id team-id
                               :ids #{}
                               :project-ids #{(:id project)}})]
      (t/is (nil? (:error out)))
      (t/is (= [:end #{}] (last (th/consume-sse (:result out)))))
      (t/is (= before (:deleted-at (get-row :file (:id cover)))))
      (t/is (ct/is-before? (:deleted-at (get-row :project (:id project))) before))
      (let [job-id (jobs/submit th/*system* {::jobs/name :purge-file
                                             ::jobs/queue :maintenance
                                             ::jobs/params {:file-id (:id cover)
                                                            :project-id (:id project)
                                                            :deletion-source {:type :project :id (:id project)}}})]
        (t/is (= {:deleted true}
                 (:result (th/execute-job th/*system* {:id job-id})))))
      (t/is (nil? (get-row :file (:id cover)))))))

(t/deftest team-deletion-preserves-a-library-link-to-an-independent-file
  (let [profile   (th/create-profile* 1)
        team      (th/create-team* 1 {:profile-id (:id profile)})
        project   (th/create-project* 1 {:profile-id (:id profile) :team-id (:id team)})
        options   {:profile-id (:id profile) :project-id (:id project)}
        library   (th/create-file* 1 (assoc options :is-shared true))
        survivor  (th/create-file* 2 options)
        deadline  (ct/plus (ct/now) (ct/duration "48h"))
        get-row   #(th/db-get :file {:id %} {::db/remove-deleted false})]
    (th/link-file-to-library* {:file-id (:id survivor) :library-id (:id library)})
    (th/db-update! :file {:deleted-at deadline} {:id (:id survivor)})
    (let [revision    (:revn (get-row (:id survivor)))
          marked-at   (:deleted-at (get-row (:id survivor)))
          out         (th/command! {::th/type :delete-team
                                    ::rpc/profile-id (:id profile)
                                    :id (:id team)})]
      (t/is (nil? (:error out)))
      (t/is (empty? (get-pending-deletes)))
      (t/is (= marked-at (:deleted-at (get-row (:id survivor)))))
      (t/is (= revision (:revn (get-row (:id survivor)))))
      (t/is (some? (th/db-get :file-library-rel {:file-id (:id survivor)
                                                 :library-file-id (:id library)}))))))

(t/deftest file-purge-scheduler-discovers-a-legacy-mark
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        file-id (:id file)
        at      (ct/minus (ct/now) (ct/duration "48h"))]
    (th/db-update! :file {:deleted-at at} {:id file-id})
    (let [before (get-deletion-mark :file file-id)]
      (t/is (= before (get-deletion-mark :file file-id)))
      (t/is (pos? (get-in (run-purge-scheduler :purge-file-scheduler) [:result :admitted])))
      (let [job     (first (th/db-query :job {:name "purge-file" :status "new"}))
            job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-file)
            params  (jobs/decode-params job-def (:params job))]
        (t/is (= {:type :file :id file-id} (:deletion-source params)))))))

(t/deftest partial-project-restore-keeps-unselected-files-deleted
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        options {:profile-id (:id profile) :project-id (:id project)}
        file    (th/create-file* 1 options)
        sibling (th/create-file* 2 options)
        out     (th/command! {::th/type :delete-project
                              ::rpc/profile-id (:id profile)
                              :id (:id project)})
        get-row #(th/db-get %1 {:id %2} {::db/remove-deleted false})]
    (t/is (nil? (:error out)))
    (t/is (nil? (:deleted-at (get-row :file (:id sibling)))))
    (let [deadline (:deleted-at (get-row :project (:id project)))]
      (restore-files-in-trash profile #{(:id file)})
      (t/is (nil? (:deleted-at (get-row :project (:id project)))))
      (t/is (nil? (:deleted-at (get-row :file (:id file)))))
      (t/is (= deadline (:deleted-at (get-row :file (:id sibling))))))))

(t/deftest restore-runs-on-stream-consumption-and-preserves-independent-trash
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        options {:profile-id (:id profile) :project-id (:id project)}
        cover   (th/create-file* 1 options)
        icons   (th/create-file* 2 options)
        notes   (th/create-file* 3 options)
        at      (.truncatedTo (ct/in-future "24h") java.time.temporal.ChronoUnit/MICROS)
        earlier (ct/minus at (ct/duration "1h"))
        get-row #(th/db-get %1 {:id %2} {::db/remove-deleted false})]
    (th/db-update! :project {:deleted-at at} {:id (:id project)})
    (th/db-update! :file {:deleted-at earlier} {:id (:id notes)})
    (let [out (restore-stream profile #{(:id cover)})]
      (t/is (nil? (:error out)))
      (t/is (= at (:deleted-at (get-row :project (:id project)))))
      (t/is (= [:end #{(:id cover)}] (last (th/consume-sse (:result out)))))
      (t/is (nil? (:deleted-at (get-row :project (:id project)))))
      (t/is (nil? (:deleted-at (get-row :file (:id cover)))))
      (t/is (= at (:deleted-at (get-row :file (:id icons)))))
      (t/is (= earlier (:deleted-at (get-row :file (:id notes))))))))

(t/deftest restore-clears-a-legacy-file-mark
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        file-id (:id file)]
    (th/db-update! :file {:deleted-at (ct/in-future "48h")} {:id file-id})
    (let [out (restore-stream profile #{file-id})]
      (t/is (nil? (:error out)))
      (t/is (= [:end #{file-id}] (last (th/consume-sse (:result out)))))
      (t/is (nil? (get-deletion-mark :file file-id))))))

(t/deftest restore-rejects-a-move-between-project-and-file-locks
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        project (th/create-project* 1 {:profile-id (:id profile) :team-id team-id})
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (th/db-update! :file {:deleted-at (ct/in-future "24h")} {:id file-id})
    ;; Direct SQL on another connection simulates a move. The move-files
    ;; RPC itself requires a live file and project.
    (let [lock-rows lifecycle/lock-rows
          out       (restore-stream profile #{file-id})]
      (with-redefs [lifecycle/lock-rows
                    (fn [execute conn [sql :as query]]
                      (let [rows (lock-rows execute conn query)]
                        (when (= sql @#'files/sql:lock-projects-to-restore)
                          (th/db-update! :file {:project-id (:id project)} {:id file-id}))
                        rows))]
        (check-restore-error out :restore-scope-changed))
      (t/is (= (:id project) (:project-id (th/db-get :file {:id file-id} {::db/remove-deleted false}))))
      (t/is (some? (get-deletion-mark :file file-id))))))

(t/deftest partial-restore-with-legacy-cascade-marks
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        opts    {:profile-id (:id profile) :project-id (:id project)}
        cover   (th/create-file* 1 opts)
        icons   (th/create-file* 2 opts)]
    (let [deadline (ct/truncate (ct/in-future "48h") :micros)]
      (th/db-update! :project {:deleted-at deadline} {:id (:id project)})
      (th/db-update! :file {:deleted-at deadline} {:id (:id cover)})
      (th/db-update! :file {:deleted-at deadline} {:id (:id icons)})
      (let [out (restore-stream profile #{(:id cover)})]
        (t/is (nil? (:error out)))
        (t/is (= [:end #{(:id cover)}] (last (th/consume-sse (:result out)))))
        (t/is (some? (db/get* th/*system* :file {:id (:id cover)})))
        (t/is (nil? (db/get* th/*system* :file {:id (:id icons)})))
        (t/is (nil? (get-deletion-mark :project (:id project))))
        (t/is (= deadline (get-deletion-mark :file (:id icons))))))))

(defn- get-deadline
  [table where]
  (:deleted-at (th/db-get table where {::db/remove-deleted false})))

(t/deftest project-deletion-leaves-the-children-schedules-alone
  (let [profile  (th/create-profile* 1 {:is-active true})
        project  (th/create-project* 1 {:profile-id (:id profile)
                                        :team-id (:default-team-id profile)})
        file-id  (:id (th/create-file* 1 {:profile-id (:id profile)
                                          :project-id (:id project)}))
        revision {:file-id file-id :id (uuid/next)}
        dated    {:file-id file-id :id (uuid/next)}
        snapshot {:file-id file-id :id (uuid/next)}
        manual   {:file-id file-id :id (uuid/next)}
        now      (ct/inst "2025-10-31T00:00:00Z")
        earlier  (ct/plus now (ct/duration {:days 1}))
        old-date (ct/plus now (ct/duration {:hours 1}))
        snap-date (ct/plus now (ct/duration {:days 2}))]
    (th/insert-history (assoc revision :revn 1 :kind 2 :updated-at now))
    (th/insert-history (assoc dated :revn 2 :kind 2 :deleted-at old-date))
    (th/insert-history (assoc snapshot :revn 1 :kind 1 :label "System" :deleted-at snap-date))
    (th/insert-history (assoc manual :kind 1 :label "Manual" :revn 2))
    (th/db-update! :file {:deleted-at earlier} {:id file-id})
    (binding [ct/*clock* (ct/fixed-clock now)]
      (t/is (th/success? (th/command! {::th/type :delete-project
                                       ::rpc/profile-id (:id profile)
                                       :id (:id project)})))
      (t/is (ct/is-after? (get-deadline :project {:id (:id project)}) earlier))
      (t/is (nil? (get-deadline :file-change revision)))
      (t/is (nil? (get-deadline :file-data revision))))
    (t/is (= earlier (get-deadline :file {:id file-id})))
    (t/testing "project deletion leaves the file and its children alone"
      (t/is (nil? (get-deadline :file-change revision)))
      (t/is (nil? (get-deadline :file-data revision)))
      (t/is (= now (:updated-at (th/db-get :file-change revision {::db/remove-deleted false}))))
      (t/is (= old-date (get-deadline :file-change dated)))
      (t/is (= old-date (get-deadline :file-data dated)))
      (t/is (= snap-date (get-deadline :file-change snapshot)))
      (t/is (= snap-date (get-deadline :file-data snapshot)))
      (t/is (nil? (get-deadline :file-change manual)))
      (t/is (nil? (get-deadline :file-data manual))))
    (binding [ct/*clock* (ct/fixed-clock (ct/plus now (ct/duration {:hours 2})))]
      (let [out (th/command! {::th/type :permanently-delete-team-files
                              ::rpc/profile-id (:id profile)
                              :team-id (:default-team-id profile)
                              :ids #{file-id}})]
        (t/is (th/success? out))
        (th/consume-sse (:result out)))
      (t/testing "the purge dates the file and leaves its children alone too"
        (t/is (= (ct/now) (get-deadline :file {:id file-id})))
        (t/is (nil? (get-deadline :file-change revision)))
        (t/is (nil? (get-deadline :file-data revision)))
        (t/is (= snap-date (get-deadline :file-change snapshot))))
      (let [job-id (jobs/submit th/*system* {::jobs/name :purge-file
                                             ::jobs/queue :maintenance
                                             ::jobs/params {:file-id file-id
                                                            :deletion-source {:type :file :id file-id}}})]
        (t/is (= {:deleted true}
                 (:result (th/execute-job th/*system* {:id job-id})))))
      (t/testing "the independently due file is purged with its branches and history"
        (t/is (empty? (th/db-query :file-branch {:file-id file-id} {::db/remove-deleted false})))
        (t/is (empty? (th/db-query :file-change {:file-id file-id} {::db/remove-deleted false})))
        (t/is (empty? (th/db-query :file-data {:file-id file-id} {::db/remove-deleted false})))
        (t/is (nil? (th/db-get :file {:id file-id} {::db/remove-deleted false})))))))
