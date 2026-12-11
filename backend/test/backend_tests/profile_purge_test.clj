;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.profile-purge-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-model :as deletion-model]
   [app.features.deletion-order :as orders]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.storage :as sto]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- purge-flags
  []
  (conj cf/flags :file-purge-jobs :project-purge-jobs :team-purge-jobs :profile-purge-jobs
        :deletion-generations :preserve-deleted-libraries))

(defn- mark-profile
  [id deadline]
  (db/tx-run! th/*system*
              (fn [cfg]
                (db/update! cfg :profile {:deleted-at deadline} {:id id})
                (orders/admit-delete cfg :profile id deadline))))

(defn- mark-root-profile
  [id deadline]
  (db/tx-run! th/*system*
              (fn [cfg]
                (db/update! cfg :profile {:deleted-at deadline} {:id id})
                (deletion-model/record cfg :profile id))))

(defn- submit-profile-job
  [id]
  (jobs/submit th/*system* {::jobs/name :jobs-gc ::jobs/params {} ::jobs/profile-id id}))

(defn- submit-profile-job-result
  [id]
  (try
    (submit-profile-job id)
    (catch Exception cause cause)))

(t/deftest due-root-only-profile-rejects-job-with-root-admission-disabled
  (let [id (:id (th/create-profile* 1))]
    (with-redefs [cf/flags (disj (purge-flags) :root-only-deletion)]
      (mark-root-profile id (ct/in-past "1h"))
      (t/is (th/ex-of-code? (submit-profile-job-result id) :profile-purge-in-progress)))))

(t/deftest due-root-only-profile-rejects-job-with-purge-jobs-disabled
  (let [id (:id (th/create-profile* 1))]
    (with-redefs [cf/flags (disj (purge-flags) :profile-purge-jobs)]
      (mark-root-profile id (ct/in-past "1h"))
      (t/is (th/ex-of-code? (submit-profile-job-result id) :profile-purge-in-progress)))))

(t/deftest future-root-only-profile-allows-job
  (let [id (:id (th/create-profile* 1))]
    (with-redefs [cf/flags (purge-flags)]
      (mark-root-profile id (ct/in-future "1h"))
      (t/is (uuid? (submit-profile-job id))))))

(t/deftest restored-root-only-profile-allows-job
  (let [id (:id (th/create-profile* 1))]
    (with-redefs [cf/flags (purge-flags)]
      (mark-root-profile id (ct/in-past "1h"))
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/update! cfg :profile {:deleted-at nil} {:id id})
                    (deletion-model/forget cfg :profile id)))
      (t/is (uuid? (submit-profile-job id))))))

(t/deftest due-legacy-profile-without-order-allows-job
  (let [id (:id (th/create-profile* 1))]
    (with-redefs [cf/flags (purge-flags)]
      (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id id})
      (t/is (uuid? (submit-profile-job id))))))

(t/deftest due-legacy-profile-order-rejects-job
  (let [id (:id (th/create-profile* 1))]
    (with-redefs [cf/flags (purge-flags)]
      (mark-profile id (ct/in-past "1h"))
      (t/is (th/ex-of-code? (submit-profile-job-result id) :profile-purge-in-progress)))))

(t/deftest missing-profile-still-fails-foreign-key-check
  (with-redefs [cf/flags (purge-flags)]
    (let [failure (submit-profile-job-result (uuid/next))]
      (t/is (= "23503" (.getSQLState ^java.sql.SQLException failure))))))

(t/deftest profile-mark-lock-prevents-concurrent-job-admission
  (let [id      (:id (th/create-profile* 1))
        marked  (promise)
        release (promise)]
    (with-redefs [cf/flags (purge-flags)]
      (let [mark (future
                   (db/tx-run! th/*system*
                               (fn [cfg]
                                 (db/update! cfg :profile {:deleted-at (ct/in-past "1h")} {:id id})
                                 (deletion-model/record cfg :profile id)
                                 (deliver marked true)
                                 @release)))]
        (try
          (t/is (= true (deref marked 10000 :timeout)))
          (t/is (= "55P03" (.getSQLState ^java.sql.SQLException (submit-profile-job-result id))))
          (finally
            (deliver release true)
            @mark))
        (t/is (th/ex-of-code? (submit-profile-job-result id) :profile-purge-in-progress))))))

(t/deftest profile-delete-lock-prevents-concurrent-job-admission
  (let [id      (:id (th/create-profile* 1))
        deleted (promise)
        release (promise)]
    (with-redefs [cf/flags (purge-flags)]
      (let [deletion (future
                       (db/tx-run! th/*system*
                                   (fn [{:keys [::db/conn] :as cfg}]
                                     (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                                     (db/delete! cfg :profile {:id id})
                                     (deliver deleted true)
                                     @release)))]
        (try
          (t/is (= true (deref deleted 10000 :timeout)))
          (t/is (= "55P03" (.getSQLState ^java.sql.SQLException (submit-profile-job-result id))))
          (finally
            (deliver release true)
            @deletion))
        (t/is (= "23503" (.getSQLState ^java.sql.SQLException (submit-profile-job-result id))))
        (t/is (empty? (th/db-query :job {:profile-id id})))))))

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
  (#'runner/execute-job th/*system* job))

(defn- run-purge
  []
  (t/is (= {:admitted 1} (th/run-task! :profile-purge-scheduler {})))
  (let [job (get-next-job :purge-profile)]
    (t/is (nil? (:profile-id job)))
    (execute job)))

(t/deftest a-profile-purge-detaches-jobs-and-preserves-the-handoff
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
    (with-redefs [cf/flags (purge-flags)]
      (let [{:keys [generation]} (mark-profile id old)]
        (t/is (th/ex-of-code? (try (jobs/submit th/*system* {::jobs/name :jobs-gc ::jobs/params {} ::jobs/profile-id id})
                                   (catch Exception cause cause))
                              :profile-purge-in-progress))
        (t/is (= {:deleted false} (th/run-legacy-purge :profile id)))
        (t/is (some? (get-row :profile id)))
        (t/is (= {:deleted true} (:result (run-purge))))
        (t/is (nil? (:profile-id (jobs/get-job th/*system* job))))
        (t/is (nil? (:profile-id (jobs/get-job th/*system* terminal))))
        (t/is (some? (jobs/get-job th/*system* job)))
        (th/run-task! :jobs-gc {:min-age "1h"})
        (t/is (some? (jobs/get-job th/*system* terminal)))
        (th/db-update! :job {:expires-at old} {:id terminal})
        (th/run-task! :jobs-gc {:min-age "1h"})
        (t/is (nil? (jobs/get-job th/*system* terminal)))
        (binding [ct/*clock* (ct/fixed-clock (ct/in-future "12m"))]
          (t/is (= {:admitted 1} (th/run-task! :team-purge-scheduler {}))))
        (t/is (nil? (get-row :profile id)))
        (t/is (nil? (get-row :upload-session session)))
        (t/is (nil? (th/db-get :upload-session-chunk {:session-id session :chunk-index 0})))
        (t/is (some? (:touched-at (get-row :storage-object blob))))
        (t/is (= generation (:generation (th/db-get :profile-purge-target {:team-id team-id :profile-id id}))))
        (t/is (= {:deleted false} (th/run-legacy-purge :team team-id)))
        (t/is (some? (get-row :team team-id)))
        (t/is (= {:deleted false :waiting true} (:result (execute (get-next-job :purge-team)))))
        (t/is (= {:deleted true} (:result (execute (get-next-job :purge-project)))))
        (binding [ct/*clock* (ct/fixed-clock (ct/in-future "14m"))]
          (t/is (= {:admitted 1} (th/run-task! :team-purge-scheduler {})))
          (t/is (= {:deleted true} (:result (execute (get-next-job :purge-team))))))
        (t/is (nil? (get-row :team team-id)))
        (t/is (nil? (th/db-get :profile-purge-target {:team-id team-id :profile-id id})))))))

(t/deftest a-profile-purge-rechecks-ownership-after-order-admission
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:default-team-id profile)]
    (with-redefs [cf/flags (purge-flags)]
      (mark-profile id (ct/in-past "1h"))
      (th/db-update! :team-profile-rel {:is-owner false} {:team-id team-id :profile-id id})
      (t/is (= {:deleted false :blocked "unverified-defaults"} (:result (run-purge))))
      (t/is (some? (get-row :profile id)))
      (t/is (nil? (:deleted-at (get-row :team team-id))))
      (t/is (nil? (th/db-get :profile-purge-target {:team-id team-id :profile-id id}))))))

(t/deftest a-profile-purge-does-not-delete-a-team-where-the-profile-is-only-a-member
  (let [member  (th/create-profile* 1)
        owner   (th/create-profile* 2)
        id      (:id member)
        team-id (:id (th/create-team* 1 {:profile-id (:id owner)}))]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id id :can-edit true})
    (with-redefs [cf/flags (purge-flags)]
      (t/is (uuid? (jobs/submit th/*system* {::jobs/name :jobs-gc ::jobs/params {}
                                             ::jobs/profile-id (:id owner)})))
      (mark-profile id (ct/in-past "1h"))
      (t/is (= {:deleted true} (:result (run-purge))))
      (t/is (nil? (get-row :profile id)))
      (t/is (nil? (:deleted-at (get-row :team team-id))))
      (t/is (nil? (th/db-get :profile-purge-target {:team-id team-id}))))))

(t/deftest a-profile-purge-rolls-back-session-reclaim-and-handoff-on-audit-failure
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:default-team-id profile)
        session (uuid/next)]
    (th/db-insert! :upload-session {:id session :profile-id id :total-chunks 1})
    (th/db-insert! :upload-session-chunk {:session-id session :chunk-index 0})
    (th/with-audit-config (conj (purge-flags) :nexus)
      [audit/submit (fn [_ {:keys [name]}]
                      (when (= "hard-delete-objects" name)
                        (throw (ex-info "Audit unavailable" {}))))]
      (let [{:keys [generation]} (mark-profile id (ct/in-past "1h"))]
        (t/is (= "retry" (:status (run-purge))))
        (t/is (some? (get-row :profile id)))
        (t/is (= generation (:generation (orders/get-deletion-order th/*system* :profile id))))
        (t/is (nil? (th/db-get :profile-purge-target {:team-id team-id :profile-id id})))
        (t/is (nil? (:deleted-at (get-row :team team-id))))
        (t/is (some? (get-row :upload-session session)))
        (t/is (some? (th/db-get :upload-session-chunk {:session-id session :chunk-index 0})))))))
