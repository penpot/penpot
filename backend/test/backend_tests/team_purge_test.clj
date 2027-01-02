;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.team-purge-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.http.session :as session]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.main :as main]
   [app.rpc :as rpc]
   [app.srepl.main :as srepl]
   [app.storage :as sto]
   [app.system :as sys]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- get-row
  [table id]
  (th/db-get table {:id id} {::db/remove-deleted false}))

(defn- get-pending
  [job-name]
  (th/db-query :job {:name (name job-name) :status "new"}))

(defn- execute
  [job & {:keys [make-due]}]
  (when make-due
    ;; Discovery uses the fixed application clock, unlike the claim.
    (th/db-exec! ["UPDATE job SET scheduled_at = clock_timestamp() WHERE id = ?" (:id job)]))
  (th/execute-job th/*system* job))

(defn- run-next
  [job-name & {:keys [make-due]}]
  (let [[job :as pending] (get-pending job-name)]
    (t/is (= 1 (count pending)))
    (execute job :make-due make-due)))

(defn- mark
  [object id deadline]
  (th/db-update! object {:deleted-at deadline} {:id id}))

(defn- create-font
  [team-id props]
  (:id (th/db-insert! :team-font-variant
                      (merge {:id (uuid/next)
                              :team-id team-id
                              :font-id (uuid/next)
                              :font-family "Fixture"
                              :font-weight 400
                              :font-style "normal"}
                             props))))

(defn- put-blob
  [bucket content]
  (:id (sto/put-object! (::sto/storage th/*system*) {::sto/content (sto/content content)
                                                     :content-type "application/octet-stream"
                                                     :bucket bucket})))

(defn- scan-teams
  []
  (th/run-task! :purge-team-scheduler {}))

(defn- get-new-job
  [object id]
  (th/db-get :job {:name (th/get-purge-job-name object)
                   :label (str (name object) ":" id)
                   :status "new"}))

(defn- check-reason
  [job root-type root-id]
  (t/is (= {:type (name root-type) :id (str root-id)}
           (get-in (jobs/get-job th/*system* (:id job)) [:params :deletion-source]))))

(defn- check-waiting
  [job attempt]
  (t/is (= {:id (:id job) :status "retry" :retry-num 0 :result nil :error nil}
           (select-keys attempt [:id :status :retry-num :result :error]))))

(defn- check-shared-team-purge [origin]
  (let [owner       (th/create-profile* 1)
        member      (th/create-profile* 2)
        owner-id    (:id owner)
        member-id   (:id member)
        team        (th/create-team* 1 {:profile-id owner-id})
        team-id     (:id team)
        project-id  (:default-project-id team)
        file-id     (:id (th/create-file* 1 {:profile-id owner-id :project-id project-id}))
        font-id     (create-font team-id {})
        session-id  (:id (session/create-session (::session/manager th/*system*) {:profile-id owner-id}))
        memberships #(into #{} (map :profile-id) (th/db-query :team-profile-rel {:team-id team-id}))
        delete-user {::th/type :delete-profile ::rpc/profile-id owner-id}]
    (th/create-team-role* {:team-id team-id :profile-id member-id :role :editor})
    (with-redefs [cf/flags (disj cf/flags :admin-console)]
      (case origin
        :rpc
        (do
          (t/testing "Admission and immediate session revocation"
            (t/is (= :owner-teams-with-people (-> (th/command! delete-user) :error ex-data :code)))
            (t/is (nil? (:error (th/command! {::th/type :delete-team ::rpc/profile-id owner-id :id team-id}))))
            (t/is (true? (:future (th/db-exec-one!
                                   ["SELECT deleted_at > clock_timestamp() AS future FROM team WHERE id = ?" team-id]))))
            (t/is (= #{owner-id member-id} (memberships)))
            (t/is (some? (get-row :http-session-v2 session-id)))
            (t/is (nil? (:error (th/command! delete-user))))
            (t/is (empty? (th/db-query :http-session-v2 {:profile-id owner-id})))
            (t/is (some? (:deleted-at (get-row :profile owner-id))))
            (t/is (some? (get-row :team team-id)))
            (t/is (nil? (:deleted-at (get-row :project project-id))))
            (t/is (nil? (:deleted-at (get-row :file file-id))))
            (t/is (nil? (:deleted-at (get-row :team-font-variant font-id)))))
          (t/is (= {:admitted 0} (th/run-task! :purge-profile-scheduler)))
          (th/db-exec! ["UPDATE profile SET deleted_at = clock_timestamp() - interval '1 second' WHERE id = ?" owner-id]))

        :srepl
        (with-redefs [sys/system th/*system*]
          (srepl/delete-profile! (str owner-id)))

        :legacy
        (mark :profile owner-id (ct/in-past "24h")))
      (let [profile-deadline (:deleted-at (get-row :profile owner-id))
            waiting
            (t/testing "The profile purges both branches while the shared team is not due"
              (t/is (= {:admitted 0} (scan-teams)))
              (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler)))
              (let [profile-job (get-new-job :profile owner-id)]
                (check-reason profile-job :profile owner-id)
                (check-waiting profile-job (execute profile-job))
                (let [personal-team (get-new-job :team (:default-team-id owner))]
                  (t/is (= #{(:id personal-team) (:id (get-new-job :team team-id))} (set (map :id (get-pending :purge-team)))))
                  (check-reason personal-team :profile owner-id)
                  (check-waiting personal-team (execute personal-team))
                  (let [personal-project (get-new-job :project (:default-project-id owner))]
                    (check-reason personal-project :profile owner-id)
                    (t/is (= {:deleted true} (:result (execute personal-project))))
                    (t/is (nil? (get-row :project (:default-project-id owner)))))
                  (t/is (= {:deleted true} (:result (execute personal-team :make-due true))))
                  (t/is (nil? (get-row :team (:default-team-id owner)))))
                (let [attempt (execute profile-job :make-due true)]
                  (check-waiting profile-job attempt)
                  (t/is (= #{owner-id member-id} (memberships)))
                  (t/is (nil? (get-new-job :project project-id)))
                  (t/is (nil? (get-new-job :file file-id)))
                  (t/is (nil? (get-new-job :team-font-variant font-id)))
                  (t/is (some? (get-row :project project-id)))
                  (t/is (some? (get-row :file file-id)))
                  (t/is (some? (get-row :team-font-variant font-id)))
                  attempt)))]
        (when (= "retry" (:status waiting))
          (t/testing "The same profile job authorizes the shared team and descendants before the team deadline"
            (t/is (= {:admitted 0} (th/run-task! :purge-profile-scheduler)))
            (if (= origin :rpc)
              (t/is (pos? (compare (:deleted-at (get-row :team team-id)) (ct/now))))
              (t/is (nil? (:deleted-at (get-row :team team-id)))))
            (t/is (th/ex-of-type? (:error (th/command! {::th/type :get-team ::rpc/profile-id member-id
                                                        :file-id file-id})) :not-found))
            (check-waiting waiting (execute waiting :make-due true))
            (let [team-job (get-new-job :team team-id)]
              (t/is (some? team-job))
              (when team-job
                (check-reason team-job :profile owner-id)
                (check-waiting team-job (execute team-job))
                (let [project-job (get-new-job :project project-id)
                      font-job    (get-new-job :team-font-variant font-id)]
                  (check-reason project-job :profile owner-id)
                  (check-reason font-job :profile owner-id)
                  (when (check-waiting project-job (execute project-job))
                    (let [file-job (get-new-job :file file-id)]
                      (check-reason file-job :profile owner-id)
                      (t/is (= {:deleted true} (:result (execute file-job)))))
                    (t/is (= {:deleted true} (:result (execute font-job))))
                    (t/is (= {:deleted true} (:result (execute project-job :make-due true))))
                    (t/is (= {:deleted true} (:result (execute team-job :make-due true))))
                    (t/is (nil? (get-row :file file-id)))
                    (t/is (nil? (get-row :project project-id)))
                    (t/is (nil? (get-row :team-font-variant font-id)))
                    (t/is (nil? (get-row :team team-id)))
                    (t/is (= profile-deadline (:deleted-at (get-row :profile owner-id))))
                    (t/testing "The profile completes only after purging the shared team and its memberships"
                      (t/is (empty? (memberships)))
                      (t/is (= {:deleted true} (:result (execute waiting :make-due true))))
                      (t/is (nil? (get-row :profile owner-id)))
                      (t/is (= (select-keys member [:id :default-team-id :default-project-id])
                               (select-keys (get-row :profile member-id) [:id :default-team-id :default-project-id])))
                      (t/is (some? (get-row :team (:default-team-id member))))
                      (t/is (some? (get-row :project (:default-project-id member)))))))))))))))

(t/deftest account-purge-deletes-its-marked-shared-team
  (check-shared-team-purge :rpc))

(t/deftest srepl-profile-purge-deletes-an-active-shared-team
  (check-shared-team-purge :srepl))

(t/deftest legacy-profile-purge-deletes-an-active-shared-team
  (check-shared-team-purge :legacy))

(t/deftest team-scheduler-is-registered-and-enqueues-without-deleting
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))]
    (mark :team team-id (ct/in-past "1h"))
    (t/is (some #(= :purge-team-scheduler (:job %)) (main/worker-cron-entries)))
    (t/is (= {:admitted 1} (scan-teams)))
    (t/is (some? (get-row :team team-id)))))

(t/deftest team-purge-deletes-projects-and-fonts-in-separate-jobs
  (let [profile    (th/create-profile* 1)
        team       (th/create-team* 1 {:profile-id (:id profile)})
        team-id    (:id team)
        project-id (:default-project-id team)
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))
        blob       (put-blob "team-font-variant" "shared font")
        photo      (put-blob "profile" "team photo")
        font-id    (create-font team-id {:ttf-file-id blob})
        shared     (create-font (:default-team-id profile) {:ttf-file-id blob})
        expired    (create-font (:default-team-id profile) {:deleted-at (ct/in-past "1h")})
        events     (atom [])]
    (th/db-update! :team {:photo-id photo} {:id team-id})
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit (fn [_ event] (swap! events conj event))]
      (mark :project project-id (ct/in-future "1h"))
      (mark :team team-id (ct/in-past "1h"))
      (th/db-update! :team-font-variant {:deleted-at nil} {:id font-id})
      (th/db-update! :file {:deleted-at nil} {:id file-id})
      (t/is (= {:admitted 1} (th/run-task! :purge-team-font-scheduler)))
      (t/is (some? (get-row :team-font-variant expired)))
      (t/is (= {:deleted true} (:result (run-next :purge-team-font))))
      (t/is (nil? (get-row :team-font-variant expired)))
      (t/is (some? (get-row :team-font-variant font-id)))
      (t/is (some? (get-row :project project-id)))
      (t/is (some #(= :purge-team-scheduler (:job %)) (main/worker-cron-entries)))
      (t/is (= {:admitted 1} (scan-teams)))
      (let [team-job (run-next :purge-team)]
        (t/is (= "retry" (:status team-job)))
        (t/is (= {:deleted true} (:result (run-next :purge-team-font))))
        (t/is (some? (:touched-at (get-row :storage-object blob))))
        (t/is (nil? (:touched-at (get-row :storage-object photo))))
        (let [project-job (run-next :purge-project)]
          (t/is (= "retry" (:status project-job)))
          (t/is (= {:deleted true} (:result (run-next :purge-file))))
          (t/is (some? (get-row :project project-id)))
          (t/is (some? (get-row :team team-id)))
          (t/is (= {:admitted 0} (scan-teams)))
          (t/is (= {:deleted true} (:result (execute project-job :make-due true)))))
        (t/is (not-any? #(get-in % [:props :objects :team-ids]) (filter #(= "hard-delete-objects" (:name %)) @events)))
        (t/is (= {:deleted true} (:result (execute team-job :make-due true)))))
      (t/is (nil? (get-row :team team-id)))
      (t/is (some? (:touched-at (get-row :storage-object photo))))
      (t/is (= [[team-id]] (keep #(get-in % [:props :objects :team-ids]) (filter #(= "hard-delete-objects" (:name %)) @events))))
      (binding [ct/*clock* (ct/fixed-clock (ct/in-future "3h"))]
        (th/run-task! :storage-gc-touched {}))
      (t/is (some? (get-row :team-font-variant shared)))
      (t/is (nil? (:deleted-at (get-row :storage-object blob)))))))

(t/deftest root-only-team-purges-unmarked-font-and-keeps-shared-blob
  (let [profile (th/create-profile* 1)
        team (th/create-team* 1 {:profile-id (:id profile)})
        team-id (:id team)
        project-id (:default-project-id team)
        blob (put-blob "team-font-variant" "root-only shared font")
        font (create-font team-id {:ttf-file-id blob})
        shared (create-font (:default-team-id profile) {:ttf-file-id blob})
        input {:team-id team-id :deletion-source {:type :team :id team-id}}]
    (th/db-force-delete :project {:id project-id})
    (mark :team team-id (ct/in-past "1h"))
    (jobs/submit th/*system* {::jobs/name :purge-team ::jobs/queue :maintenance
                              ::jobs/params input})
    (let [parent (run-next :purge-team)]
      (t/is (= "retry" (:status parent)))
      (t/is (nil? (:deleted-at (get-row :team-font-variant font))))
      (t/is (= {:deleted true} (:result (run-next :purge-team-font))))
      (t/is (nil? (get-row :team-font-variant font)))
      (t/is (= {:deleted true} (:result (execute parent :make-due true)))))
    (jobs/submit th/*system* {::jobs/name :purge-team ::jobs/queue :maintenance ::jobs/params input})
    (t/is (= {:deleted false} (:result (run-next :purge-team))))
    (binding [ct/*clock* (ct/fixed-clock (ct/in-future "3h"))]
      (th/run-task! :storage-gc-touched {}))
    (t/is (some? (get-row :team-font-variant shared)))
    (t/is (nil? (:deleted-at (get-row :storage-object blob))))))

(t/deftest font-discovery-allows-expiry-before-a-future-team-deadline
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))
        old     (ct/in-past "1h")
        font    (create-font team-id {:deleted-at old})]
    (mark :team team-id (ct/in-future "1h"))
    (t/is (= {:admitted 1} (th/run-task! :purge-team-font-scheduler)))
    (t/is (= {:deleted true} (:result (run-next :purge-team-font))))
    (t/is (nil? (get-row :team-font-variant font)))
    (t/is (= {:admitted 0} (scan-teams)))))

(defn- check-personal-default-blocks-team
  [default-key target-key]
  (let [owner-id  (:id (th/create-profile* 1))
        member-id (:id (th/create-profile* 2))
        team      (th/create-team* 1 {:profile-id owner-id})
        team-id   (:id team)
        target-id (target-key team)
        font      (create-font team-id {})
        old       (ct/in-past "1h")]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id member-id})
    (mark :profile owner-id old)
    (mark :team team-id old)
    (t/is (= {:admitted 1} (scan-teams)))
    (th/db-update! :profile {default-key target-id} {:id owner-id})
    (let [{:keys [status error]} (run-next :purge-team)]
      (t/is (= "retry" status))
      (t/is (= :team-purge-blocked (:code error))))
    (t/is (empty? (get-pending :purge-project)))
    (t/is (empty? (get-pending :purge-team-font)))
    (t/is (= target-id (default-key (get-row :profile owner-id))))
    (t/is (some? (get-row :team team-id)))
    (t/is (some? (get-row :project (:default-project-id team))))
    (t/is (some? (get-row :team-font-variant font)))))

(t/deftest a-team-purge-does-not-start-with-a-referenced-personal-default
  (check-personal-default-blocks-team :default-project-id :default-project-id))

(t/deftest a-team-purge-does-not-start-with-a-default-team-reference
  (check-personal-default-blocks-team :default-team-id :id))

(t/deftest shared-team-can-expire-before-its-owner
  (let [owner  (th/create-profile* 1)
        member (th/create-profile* 2)
        team   (th/create-team* 1 {:profile-id (:id owner)})]
    (th/create-team-role* {:team-id (:id team) :profile-id (:id member) :role :editor})
    (mark :profile (:id owner) (ct/in-future "1h"))
    (mark :team (:id team) (ct/in-past "1h"))
    (t/is (= {:admitted 0} (th/run-task! :purge-profile-scheduler)))
    (t/is (= {:admitted 1} (scan-teams)))
    (let [job (get-new-job :team (:id team))]
      (check-reason job :team (:id team))
      (check-waiting job (execute job))
      (t/is (= {:deleted true} (:result (run-next :purge-project))))
      (t/is (= {:deleted true} (:result (execute job :make-due true)))))
    (t/is (nil? (get-row :team (:id team))))
    (t/is (some? (get-row :profile (:id owner))))
    (t/is (some? (get-row :profile (:id member))))))

(t/deftest a-team-purge-checks-membership-again-after-admission
  (let [owner-id  (:id (th/create-profile* 1))
        member-id (:id (th/create-profile* 2))
        team-id   (:id (th/create-team* 1 {:profile-id owner-id}))
        old       (ct/in-past "1h")]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id member-id})
    (mark :profile owner-id old)
    (mark :team team-id old)
    (t/is (= {:admitted 1} (scan-teams)))
    (th/db-delete! :team-profile-rel {:team-id team-id :profile-id member-id})
    (let [{:keys [status error]} (run-next :purge-team)]
      (t/is (= "retry" status))
      (t/is (= :team-purge-blocked (:code error))))
    (t/is (empty? (get-pending :purge-project)))
    (t/is (some? (get-row :team team-id)))))

(t/deftest a-team-font-job-cannot-delete-after-team-restore
  (let [profile (th/create-profile* 1)
        member  (th/create-profile* 2)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))
        blob    (put-blob "team-font-variant" "font to retain")
        font    (create-font team-id {:ttf-file-id blob})
        old     (ct/in-past "1h")]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id member)})
    (mark :profile (:id profile) old)
    (mark :team team-id old)
    (t/is (= {:admitted 1} (scan-teams)))
    (let [job (get-new-job :team team-id)]
      (check-waiting job (execute job)))
    (mark :team team-id nil)
    (t/is (= {:deleted false} (:result (run-next :purge-team-font))))
    (t/is (= blob (:ttf-file-id (get-row :team-font-variant font))))
    (t/is (nil? (:touched-at (get-row :storage-object blob))))))

(t/deftest an-account-rooted-team-is-purged-before-the-profile
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        font    (create-font team-id {})
        old     (ct/in-past "1h")]
    (mark :profile (:id profile) old)
    (t/is (= {:admitted 0} (scan-teams)))
    (t/is (some? (get-row :profile (:id profile))))
    (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler {})))
    (let [profile-job (run-next :purge-profile)]
      (t/is (= "retry" (:status profile-job)))
      (t/is (some? (get-row :team team-id)))
      (t/is (some? (get-row :team-font-variant font)))
      (let [team-job (run-next :purge-team)]
        (t/is (= "retry" (:status team-job)))
        (t/is (= {:deleted true} (:result (run-next :purge-team-font))))
        (t/is (nil? (get-row :team-font-variant font)))
        (t/is (= {:deleted true} (:result (run-next :purge-project))))
        (t/is (= {:deleted true} (:result (execute team-job :make-due true)))))
      (t/is (nil? (get-row :team team-id)))
      (t/is (= {:deleted true} (:result (execute profile-job :make-due true)))))
    (t/is (nil? (get-row :profile (:id profile))))))

(t/deftest a-locked-font-never-counts-as-missing-and-does-not-block-another-team
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))
        other   (:id (th/create-team* 2 {:profile-id (:id profile)}))
        font    (create-font team-id {})
        old     (ct/in-past "1h")]
    (mark :team team-id old)
    (mark :team other old)
    (t/is (= {:admitted 2} (scan-teams)))
    (let [parents (get-pending :purge-team)
          target  (some #(when (= (:label %) (str "team:" team-id)) %) parents)]
      (run! execute parents)
      (run! execute (get-pending :purge-project))
      (let [font-job (first (get-pending :purge-team-font))]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (db/exec-one! cfg ["SELECT id FROM team_font_variant WHERE id = ? FOR UPDATE" font])
                      (t/is (= "retry" (:status (execute font-job))))
                      (run! #(execute % :make-due true) parents)
                      (t/is (nil? (get-row :team other)))
                      (t/is (some? (get-row :team team-id)))
                      (t/is (some? (get-row :team-font-variant font)))))
        (t/is (= {:deleted true} (:result (execute font-job :make-due true)))))
      (t/is (= {:deleted true} (:result (execute target :make-due true)))))
    (t/is (nil? (get-row :team team-id)))))
