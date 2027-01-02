;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.profile-purge-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.http.errors :as http-errors]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.rpc :as-alias rpc]
   [app.storage :as sto]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [yetti.response :as yres]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- mark-profile
  [id deadline]
  (th/db-update! :profile {:deleted-at deadline} {:id id}))

(defn- mark-root-profile
  [id deadline]
  (th/db-update! :profile {:deleted-at deadline} {:id id}))

(defn- submit-profile-job
  [id]
  (jobs/submit th/*system* {::jobs/name :jobs-gc ::jobs/params {} ::jobs/profile-id id}))

(defn- submit-profile-job-result
  [id]
  (try
    (submit-profile-job id)
    (catch Exception cause cause)))

(t/deftest future-root-only-profile-rejects-job
  (let [id (:id (th/create-profile* 1))]
    (mark-root-profile id (ct/in-future "1h"))
    (t/is (th/ex-of-code? (submit-profile-job-result id) :profile-purge-in-progress))
    (t/is (empty? (th/db-query :job {:profile-id id})))))

(t/deftest job-admission-distinguishes-blocking-from-deletion
  (let [id (:id (th/create-profile* 1))]
    (th/db-update! :profile {:is-blocked true} {:id id})
    (t/is (uuid? (submit-profile-job id)))
    (mark-profile id (ct/in-future "24h"))
    (t/is (th/ex-of-code? (submit-profile-job-result id) :profile-purge-in-progress))
    (t/is (uuid? (jobs/submit th/*system* {::jobs/name :jobs-gc ::jobs/params {}})))
    (t/is (= 1 (count (th/db-query :job {:profile-id id}))))))

(t/deftest restored-root-only-profile-allows-job
  (let [id (:id (th/create-profile* 1))]
    (mark-root-profile id (ct/in-past "1h"))
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/update! cfg :profile {:deleted-at nil} {:id id})))
    (t/is (uuid? (submit-profile-job id)))))

(t/deftest due-profile-rejects-job
  (let [id (:id (th/create-profile* 1))]
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id id})
    (t/is (th/ex-of-code? (submit-profile-job-result id) :profile-purge-in-progress))))

(t/deftest missing-profile-still-fails-foreign-key-check
  (let [failure (submit-profile-job-result (uuid/next))]
    (t/is (= "23503" (.getSQLState ^java.sql.SQLException failure)))))

(defn- check-busy-profile [id]
  (let [failure (submit-profile-job-result id)
        cause   (ex-cause failure)]
    (t/is (instance? java.sql.SQLTransientException failure))
    (t/is (= "55P03" (some-> ^java.sql.SQLException cause .getSQLState)))
    (t/is (empty? (th/db-query :job {:profile-id id})))
    failure))

(t/deftest job-admission-succeeds-after-profile-lock-release
  (let [id (:id (th/create-profile* 1))]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/get* cfg :profile {:id id} {::db/for-update true})
                  (let [response (http-errors/handle (check-busy-profile id) {})]
                    (t/is (= 503 (::yres/status response)))
                    (t/is (= :database-unavailable (get-in response [::yres/body :code]))))))
    (t/is (uuid? (submit-profile-job id)))))

(t/deftest profile-mark-lock-prevents-concurrent-job-admission
  (let [id      (:id (th/create-profile* 1))
        marked  (promise)
        release (promise)]
    (let [mark (future
                 (db/tx-run! th/*system*
                             (fn [cfg]
                               (db/update! cfg :profile {:deleted-at (ct/in-past "1h")} {:id id})
                               (deliver marked true)
                               @release)))]
      (try
        (t/is (= true (deref marked 10000 :timeout)))
        (check-busy-profile id)
        (finally
          (deliver release true)
          @mark))
      (t/is (th/ex-of-code? (submit-profile-job-result id) :profile-purge-in-progress)))))

(t/deftest profile-delete-lock-prevents-concurrent-job-admission
  (let [id      (:id (th/create-profile* 1))
        deleted (promise)
        release (promise)]
    (let [deletion (future
                     (db/tx-run! th/*system*
                                 (fn [{:keys [::db/conn] :as cfg}]
                                   (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                                   (db/delete! cfg :profile {:id id})
                                   (deliver deleted true)
                                   @release)))]
      (try
        (t/is (= true (deref deleted 10000 :timeout)))
        (check-busy-profile id)
        (finally
          (deliver release true)
          @deletion))
      (t/is (= "23503" (.getSQLState ^java.sql.SQLException (submit-profile-job-result id))))
      (t/is (empty? (th/db-query :job {:profile-id id}))))))

(defn- get-row
  [table id]
  (th/db-get table {:id id} {::db/remove-deleted false}))

(defn- get-next-job
  [job-name]
  (let [[job :as page] (th/db-query :job {:name (name job-name) :status "new"})]
    (t/is (= 1 (count page)))
    job))

(defn- execute
  [job]
  (th/execute-job th/*system* job))

(defn- run-purge
  []
  (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler {})))
  (let [job (get-next-job :purge-profile)]
    (t/is (nil? (:profile-id job)))
    (execute job)))

(defn- resume
  [job]
  (th/db-exec! ["UPDATE job SET scheduled_at = clock_timestamp() WHERE id = ?" (:id job)])
  (execute job))

(defn- complete-owned-default
  []
  (let [team-job (execute (get-next-job :purge-team))]
    (t/is (= "retry" (:status team-job)))
    (t/is (= {:deleted true} (:result (execute (get-next-job :purge-project)))))
    (t/is (= {:deleted true} (:result (resume team-job))))))

(t/deftest a-marked-profile-admits-cleanup-without-changing-the-owned-team-deadline
  (let [{:keys [id default-team-id]} (th/create-profile* 1)
        deadline (ct/in-past "1h")]
    (mark-root-profile id deadline)
    (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id default-team-id})
    (let [team-deadline (:deleted-at (get-row :team default-team-id))]
      (t/is (= "retry" (:status (run-purge))))
      (t/is (some? (get-row :profile id)))
      (t/is (= team-deadline (:deleted-at (get-row :team default-team-id))))
      (t/is (some? (get-next-job :purge-team))))))

(t/deftest a-profile-purge-detaches-jobs-after-child-cleanup
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:default-team-id profile)
        old     (ct/in-past "24h")
        session (uuid/next)
        job     (th/create-job* :export-binfile {:profile-id id})
        terminal (th/create-job* :export-binfile {:profile-id id})
        blob    (:id (sto/put-object! (::sto/storage th/*system*) {::sto/content (sto/content "chunk")
                                                                   :content-type "application/octet-stream"
                                                                   :bucket "upload-session"}))]
    (th/db-insert! :upload-session {:id session :profile-id id :total-chunks 1})
    (th/db-insert! :upload-session-chunk {:session-id session :object-id blob :chunk-index 0})
    (th/db-update! :job {:status "completed" :modified-at old} {:id terminal})
    (mark-profile id old)
    (t/is (th/ex-of-code? (try (jobs/submit th/*system* {::jobs/name :jobs-gc ::jobs/params {} ::jobs/profile-id id})
                               (catch Exception cause cause))
                          :profile-purge-in-progress))
    (t/is (some? (get-row :profile id)))
    (let [parent (run-purge)]
      (t/is (= "retry" (:status parent)))
      (complete-owned-default)
      (t/is (some? (get-row :profile id)))
      (t/is (= {:deleted true} (:result (resume parent)))))
    (t/is (nil? (:profile-id (jobs/get-job th/*system* job))))
    (t/is (nil? (:profile-id (jobs/get-job th/*system* terminal))))
    (t/is (some? (jobs/get-job th/*system* job)))
    (th/run-task! :jobs-gc {:min-age "1h"})
    (t/is (some? (jobs/get-job th/*system* terminal)))
    (th/db-update! :job {:expires-at old} {:id terminal})
    (th/run-task! :jobs-gc {:min-age "1h"})
    (t/is (nil? (jobs/get-job th/*system* terminal)))
    (t/is (nil? (get-row :profile id)))
    (t/is (nil? (get-row :upload-session session)))
    (t/is (nil? (th/db-get :upload-session-chunk {:session-id session :chunk-index 0})))
    (t/is (some? (:touched-at (get-row :storage-object blob))))
    (t/is (nil? (get-row :team team-id)))))

(t/deftest a-profile-purge-rechecks-ownership-after-profile-mark
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:default-team-id profile)]
    (mark-profile id (ct/in-past "1h"))
    (th/db-update! :team-profile-rel {:is-owner false} {:team-id team-id :profile-id id})
    (t/is (= {:deleted false :blocked "unverified-defaults"} (:result (run-purge))))
    (t/is (some? (get-row :profile id)))
    (t/is (nil? (:deleted-at (get-row :team team-id))))))

(t/deftest a-profile-purge-does-not-delete-a-team-where-the-profile-is-only-a-member
  (let [member  (th/create-profile* 1)
        owner   (th/create-profile* 2)
        id      (:id member)
        team-id (:id (th/create-team* 1 {:profile-id (:id owner)}))
        project (:id (th/create-project* 1 {:team-id team-id :profile-id (:id owner)}))
        file    (:id (th/create-file* 1 {:project-id project :profile-id (:id owner)}))]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id id :can-edit true})
    (t/is (uuid? (jobs/submit th/*system* {::jobs/name :jobs-gc ::jobs/params {}
                                           ::jobs/profile-id (:id owner)})))
    (mark-profile id (ct/in-past "1h"))
    (let [out (th/command! {::th/type :update-team-member-role ::rpc/profile-id (:id owner)
                            :team-id team-id :member-id id :role :owner})]
      (t/is (th/ex-of-code? (:error out) :member-does-not-exist)))
    (let [parent (run-purge)]
      (t/is (= "retry" (:status parent)))
      (complete-owned-default)
      (t/is (= {:deleted true} (:result (resume parent)))))
    (t/is (nil? (get-row :profile id)))
    (t/is (= team-id (:id (th/db-get :team {:id team-id}))))
    (t/is (= project (:project-id (th/db-get :file {:id file}))))))

(t/deftest a-profile-purge-rolls-back-session-reclaim-and-handoff-on-audit-failure
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:default-team-id profile)
        session (uuid/next)]
    (th/db-insert! :upload-session {:id session :profile-id id :total-chunks 1})
    (th/db-insert! :upload-session-chunk {:session-id session :chunk-index 0})
    (mark-root-profile id (ct/in-past "1h"))
    (let [deadline (:deleted-at (get-row :profile id))
          parent   (run-purge)]
      (t/is (= "retry" (:status parent)))
      (complete-owned-default)
      (th/with-audit-config (conj cf/flags :nexus)
        [audit/submit (fn [_ {:keys [name]}]
                        (when (= "hard-delete-objects" name)
                          (throw (ex-info "Audit unavailable" {}))))]
        (t/is (= 1 (:retry-num (resume parent))))
        (t/is (some? (get-row :profile id)))
        (t/is (= deadline (:deleted-at (get-row :profile id))))
        (t/is (nil? (get-row :team team-id)))
        (t/is (some? (get-row :upload-session session)))
        (t/is (some? (th/db-get :upload-session-chunk {:session-id session :chunk-index 0}))))
      (t/is (= {:deleted true} (:result (resume parent))))
      (t/is (nil? (get-row :profile id))))))
