;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.purge-parent-reason-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-model :as model]
   [app.features.deletion-order :as orders]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.tasks.purge-continuation :as continuation]
   [app.tasks.purge-queue :as queue]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private real-audit-submit audit/submit)

(defn- flags
  []
  (conj cf/flags :file-purge-jobs :project-purge-jobs :team-purge-jobs
        :deletion-generations :preserve-deleted-libraries))

(defn- make-branch
  []
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 1 {:profile-id (:id profile)})
        project (th/create-project* 1 {:profile-id (:id profile) :team-id (:id team)})
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})]
    {:profile-id (:id profile) :team-id (:id team)
     :project-id (:id project) :file-id (:id file)}))

(defn- make-empty-team
  []
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))]
    (doseq [{:keys [id]} (th/db-exec! ["SELECT id FROM project WHERE team_id = ?" team-id])]
      (th/db-force-delete :project {:id id}))
    team-id))

(defn- params
  [path root target]
  (cond-> {:reason {:version 1 :root {:type root :id (get path (keyword (str (name root) "-id")))}}}
    (or (= target :team) (= root :team)) (assoc :team-id (:team-id path))
    (= target :project) (assoc :project-id (:project-id path))))

(defn- mark
  [object id]
  (db/tx-run! th/*system*
              (fn [cfg]
                (db/update! cfg object {:deleted-at (ct/in-past "1h")} {:id id})
                (model/record cfg object id))))

(defn- mark-legacy
  [object id]
  (let [generation (uuid/next)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/update! cfg object {:deleted-at (ct/in-past "1h")} {:id id})
                  (orders/record-order cfg object id {:generation generation :root-type object :root-id id})
                  (orders/record-propagation cfg object id generation)))
    generation))

(defn- requeue-parent
  [object id]
  (th/db-exec! ["UPDATE purge_continuation SET next_attempt_at = clock_timestamp() - interval '1 second'
                  WHERE object_type = ? AND object_id = ?" (name object) id])
  (t/is (= {:admitted 1} (continuation/run-pass th/*system*)))
  (:id (first (th/db-exec! ["SELECT id FROM job WHERE name = ? AND status = 'new'"
                            (str "purge-" (name object))]))))

(defn- submit
  [job params]
  (jobs/submit th/*system* {::jobs/name job ::jobs/queue :purge ::jobs/params params}))

(defn- execute
  [job]
  (#'runner/execute-job th/*system* (th/db-get :job {:id job})))

(t/deftest project-enqueues-file-and-persists-continuation
  (let [{:keys [project-id file-id] :as path} (make-branch)
        input (params path :project :project)]
    (mark :project project-id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-project input)))))
      (let [rows (th/db-exec! ["SELECT params FROM job WHERE name = 'purge-file'"])]
        (t/is (= 1 (count rows)))
        (let [job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-file)
              child (jobs/decode-params job-def (db/decode-json-pgobject (:params (first rows))))]
          (t/is (= (assoc input :file-id file-id) child))))
      (t/is (= 1 (count (th/db-exec! ["SELECT object_id FROM purge_continuation WHERE object_id = ?" project-id])))))))

(t/deftest team-enqueues-project-with-team-reason
  (let [{:keys [team-id project-id] :as path} (make-branch)
        input (params path :team :team)]
    (mark :team team-id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-team input)))))
      (let [rows (th/db-exec! ["SELECT params FROM job WHERE name = 'purge-project'"])
            job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-project)
            children (map #(jobs/decode-params job-def (db/decode-json-pgobject (:params %))) rows)]
        (t/is (some #{(assoc input :project-id project-id)} children)))
      (t/is (empty? (th/db-exec! ["SELECT id FROM job WHERE name = 'purge-team-font-variant'"]))))))

(t/deftest restored-root-removes-continuation-without-deleting
  (let [{:keys [project-id] :as path} (make-branch)
        input (params path :project :project)]
    (mark :project project-id)
    (with-redefs [cf/flags (flags)]
      (t/is (:waiting (:result (execute (submit :purge-project input)))))
      (db/tx-run! th/*system* (fn [cfg]
                                (db/update! cfg :project {:deleted-at nil} {:id project-id})
                                (model/forget cfg :project project-id)))
      (t/is (= {:deleted false} (:result (execute (submit :purge-project input)))))
      (t/is (empty? (th/db-exec! ["SELECT object_id FROM purge_continuation WHERE object_id = ?" project-id])))
      (t/is (some? (th/db-get :project {:id project-id}))))))

(t/deftest reason-schemas-preserve-legacy-and-reject-invalid
  (let [project-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-project)
        team-def    (jobs/get-job-def (jobs/get-defs th/*system*) :purge-team)
        project-id  (uuid/next)
        team-id     (uuid/next)]
    (t/is (jobs/validate-params project-def {:project-id project-id :generation (uuid/next)}))
    (t/is (jobs/validate-params team-def {:team-id team-id :generation (uuid/next)}))
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (jobs/validate-params project-def
                                         {:project-id project-id
                                          :reason {:version 1 :root {:type :project :id (uuid/next)}}})))))

(t/deftest final-project-delete-retires-marker-and-duplicate-is-a-noop
  (let [{:keys [project-id file-id] :as path} (make-branch)
        input (params path :project :project)]
    (mark :project project-id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted true} (:result (execute (submit :purge-file (assoc input :file-id file-id))))))
      (t/is (= {:deleted true} (:result (execute (submit :purge-project input)))))
      (t/is (= {:deleted false} (:result (execute (submit :purge-project input)))))
      (t/is (not (model/registered? th/*system* :project project-id)))
      (t/is (nil? (th/db-get :project {:id project-id} {::db/remove-deleted false}))))))

(t/deftest team-with-fonts-submits-font-jobs
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 1 {:profile-id (:id profile)})
        team-id (:id team)
        font-id (uuid/next)
        input   (params {:team-id team-id} :team :team)]
    (th/db-insert! :team-font-variant {:id font-id :team-id team-id :font-id (uuid/next)
                                       :font-family "Fixture" :font-weight 400 :font-style "normal"})
    (mark :team team-id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-team input)))))
      (t/is (some? (th/db-get :team-font-variant {:id font-id})))
      (let [row (first (th/db-exec! ["SELECT params FROM job WHERE name = 'purge-team-font-variant'"]))
            job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-team-font-variant)]
        (t/is (= (assoc input :font-variant-id font-id)
                 (jobs/decode-params job-def (db/decode-json-pgobject (:params row))))))
      (t/is (= 1 (count (th/db-exec! ["SELECT object_id FROM purge_continuation WHERE object_id = ?" team-id])))))))

(t/deftest moved-project-is-not-authorized-by-old-team
  (let [{:keys [team-id project-id] :as path} (make-branch)
        other (th/create-profile* 2)
        input (params path :team :project)]
    (mark :team team-id)
    (th/db-update! :project {:team-id (:default-team-id other)} {:id project-id})
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false} (:result (execute (submit :purge-project input)))))
      (t/is (some? (th/db-get :project {:id project-id} {::db/remove-deleted false}))))))

(t/deftest aborted-job-rolls-back-child-and-continuation
  (let [{:keys [project-id] :as path} (make-branch)
        input (params path :project :project)
        job   (atom nil)
        register continuation/register]
    (mark :project project-id)
    (with-redefs [cf/flags (flags)
                  continuation/register (fn [cfg object params]
                                          (register cfg object params)
                                          (th/db-update! :job {:status "aborted"} {:id @job}))]
      (reset! job (submit :purge-project input))
      (t/is (= "interrupted" (:status (execute @job))))
      (t/is (empty? (th/db-exec! ["SELECT id FROM job WHERE name = 'purge-file'"])))
      (t/is (empty? (th/db-exec! ["SELECT object_id FROM purge_continuation WHERE object_id = ?" project-id]))))))

(t/deftest full-queue-keeps-a-durable-continuation
  (let [{:keys [project-id] :as path} (make-branch)
        input (params path :project :project)]
    (mark :project project-id)
    (with-redefs [cf/flags (flags)]
      (dotimes [_ 31]
        (let [id (uuid/next)]
          (submit :purge-file {:file-id id :reason {:version 1 :root {:type :file :id id}}})))
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-project input)))))
      (t/is (= 31 (count (th/db-exec! ["SELECT id FROM job WHERE name = 'purge-file'"]))))
      (t/is (= 1 (count (th/db-exec! ["SELECT object_id FROM purge_continuation WHERE object_id = ?" project-id])))))))

(t/deftest locked-project-retries
  (let [{:keys [project-id] :as path} (make-branch)
        input (params path :project :project)]
    (mark :project project-id)
    (with-redefs [cf/flags (flags)]
      (let [job (submit :purge-project input)]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (db/exec-one! cfg ["SELECT id FROM project WHERE id = ? FOR UPDATE" project-id])
                      (t/is (= "retry" (:status (execute job))))))))))

(t/deftest one-free-slot-admits-team-project
  (let [{:keys [team-id] :as path} (make-branch)
        input (params path :team :team)]
    (mark :team team-id)
    (with-redefs [cf/flags (flags)]
      (dotimes [_ 30]
        (let [id (uuid/next)]
          (submit :purge-file {:file-id id :reason {:version 1 :root {:type :file :id id}}})))
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-team input)))))
      (t/is (= 1 (count (th/db-exec! ["SELECT id FROM job WHERE name = 'purge-project'"])))))))

(t/deftest team-reason-project-admits-file
  (let [{:keys [team-id file-id] :as path} (make-branch)
        input (params path :team :project)]
    (mark :team team-id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-project input)))))
      (let [row (first (th/db-exec! ["SELECT params FROM job WHERE name = 'purge-file'"]))
            job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-file)]
        (t/is (= (assoc input :file-id file-id)
                 (jobs/decode-params job-def (db/decode-json-pgobject (:params row)))))))))

(t/deftest empty-team-finalizes
  (let [team-id (make-empty-team)
        input   (params {:team-id team-id} :team :team)]
    (mark :team team-id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted true} (:result (execute (submit :purge-team input)))))
      (t/is (= {:deleted false} (:result (execute (submit :purge-team input)))))
      (t/is (not (model/registered? th/*system* :team team-id))))))

(t/deftest team-audits-only-the-final-delete
  (let [team-id (make-empty-team)
        input   (params {:team-id team-id} :team :team)]
    (mark :team team-id)
    (th/with-audit-config (conj (flags) :nexus)
      [audit/submit real-audit-submit]
      (t/is (= {:deleted true} (:result (execute (submit :purge-team input)))))
      (t/is (= {:deleted false} (:result (execute (submit :purge-team input)))))
      (let [rows (th/db-exec! ["SELECT props FROM audit_log WHERE name = 'hard-delete-objects'"])]
        (t/is (= 1 (count rows)))
        (t/is (= (:reason input) (:reason (db/decode-transit-pgobject (:props (first rows))))))))))

(t/deftest profile-reasons-schedule-children-without-profile-purge-flag
  (let [{:keys [profile-id team-id project-id] :as path} (make-branch)]
    (mark :profile profile-id)
    (with-redefs [cf/flags (flags)]
      (t/is (:waiting (:result (execute (submit :purge-team (params path :profile :team))))))
      (t/is (:waiting (:result (execute (submit :purge-project (assoc (params path :profile :project)
                                                                      :team-id team-id))))))
      (t/is (some? (th/db-get :team {:id team-id})))
      (t/is (some? (th/db-get :project {:id project-id})))
      (t/is (= 1 (count (th/db-exec! ["SELECT id FROM job WHERE name = 'purge-file'"])))))))

(defn- profile-params
  [{:keys [profile-id team-id project-id]} target]
  (cond-> {:team-id team-id :reason {:version 1 :root {:type :profile :id profile-id}}}
    (= target :project) (assoc :project-id project-id)))

(t/deftest profile-root-finalizes-default-project-and-team
  (let [profile (th/create-profile* 1)
        path {:profile-id (:id profile) :team-id (:default-team-id profile)
              :project-id (:default-project-id profile)}
        {:keys [profile-id team-id project-id]} path]
    (mark :profile profile-id)
    (with-redefs [cf/flags (conj (flags) :profile-purge-jobs)]
      (t/is (= {:deleted true} (:result (execute (submit :purge-project (profile-params path :project))))))
      (let [row (th/db-get :profile {:id profile-id} {::db/remove-deleted false})]
        (t/is (nil? (:default-project-id row)))
        (t/is (= team-id (:default-team-id row))))
      (t/is (nil? (th/db-get :project {:id project-id} {::db/remove-deleted false})))
      (t/is (= {:deleted true} (:result (execute (submit :purge-team (profile-params path :team))))))
      (t/is (nil? (:default-team-id (th/db-get :profile {:id profile-id} {::db/remove-deleted false}))))
      (t/is (model/registered? th/*system* :profile profile-id)))))

(t/deftest profile-root-preserves-defaults-while-children-remain
  (let [{:keys [profile-id team-id project-id file-id] :as path} (make-branch)]
    (mark :profile profile-id)
    (with-redefs [cf/flags (conj (flags) :profile-purge-jobs)]
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-team (profile-params path :team))))))
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-project (profile-params path :project))))))
      (let [profile (th/db-get :profile {:id profile-id} {::db/remove-deleted false})]
        (t/is (not= team-id (:default-team-id profile)))
        (t/is (not= project-id (:default-project-id profile))))
      (t/is (some? (th/db-get :file {:id file-id})))
      (t/is (= 1 (count (th/db-exec! ["SELECT id FROM job WHERE name = 'purge-file'"]))))
      (t/is (= 2 (count (th/db-exec! ["SELECT object_id FROM purge_continuation
                                        WHERE object_id IN (?, ?)" team-id project-id])))))))

(t/deftest profile-root-other-profile-default-blocks-project
  (let [profile (th/create-profile* 1)
        other (th/create-profile* 2)
        path {:profile-id (:id profile) :team-id (:default-team-id profile)
              :project-id (:default-project-id profile)}
        {:keys [profile-id project-id]} path]
    (th/db-update! :profile {:default-project-id project-id} {:id (:id other)})
    (mark :profile profile-id)
    (with-redefs [cf/flags (conj (flags) :profile-purge-jobs)]
      (t/is (= "retry" (:status (execute (submit :purge-project (profile-params path :project))))))
      (t/is (= project-id (:default-project-id (th/db-get :profile {:id profile-id} {::db/remove-deleted false}))))
      (t/is (= project-id (:default-project-id (th/db-get :profile {:id (:id other)}))))
      (t/is (some? (th/db-get :project {:id project-id}))))))

(t/deftest profile-root-other-profile-default-blocks-team
  (let [profile (th/create-profile* 1)
        other (th/create-profile* 2)
        path {:profile-id (:id profile) :team-id (:default-team-id profile)
              :project-id (:default-project-id profile)}
        {:keys [profile-id team-id project-id]} path]
    (th/db-update! :profile {:default-project-id nil} {:id profile-id})
    (th/db-force-delete :project {:id project-id})
    (th/db-update! :profile {:default-team-id team-id} {:id (:id other)})
    (mark :profile profile-id)
    (with-redefs [cf/flags (conj (flags) :profile-purge-jobs)]
      (t/is (= "retry" (:status (execute (submit :purge-team (profile-params path :team))))))
      (t/is (= team-id (:default-team-id (th/db-get :profile {:id profile-id} {::db/remove-deleted false}))))
      (t/is (= team-id (:default-team-id (th/db-get :profile {:id (:id other)}))))
      (t/is (some? (th/db-get :team {:id team-id}))))))

(t/deftest profile-root-default-project-requires-project-ownership
  (let [profile (th/create-profile* 1)
        path {:profile-id (:id profile) :team-id (:default-team-id profile)
              :project-id (:default-project-id profile)}]
    (th/db-update! :project-profile-rel {:is-owner false}
                   {:project-id (:project-id path) :profile-id (:id profile)})
    (mark :profile (:id profile))
    (with-redefs [cf/flags (conj (flags) :profile-purge-jobs)]
      (t/is (= "retry" (:status (execute (submit :purge-project (profile-params path :project))))))
      (t/is (= (:project-id path) (:default-project-id
                                   (th/db-get :profile {:id (:id profile)} {::db/remove-deleted false}))))
      (t/is (some? (th/db-get :project {:id (:project-id path)}))))))

(t/deftest profile-root-unrelated-defaults-do-not-block-other-team
  (let [profile (th/create-profile* 1)
        team (th/create-team* 2 {:profile-id (:id profile)})
        path {:profile-id (:id profile) :team-id (:id team) :project-id (:default-project-id team)}
        defaults (select-keys profile [:default-team-id :default-project-id])]
    (mark :profile (:id profile))
    (with-redefs [cf/flags (conj (flags) :profile-purge-jobs)]
      (t/is (= {:deleted true} (:result (execute (submit :purge-project (profile-params path :project))))))
      (t/is (= {:deleted true} (:result (execute (submit :purge-team (profile-params path :team))))))
      (t/is (= defaults (select-keys (th/db-get :profile {:id (:id profile)} {::db/remove-deleted false})
                                     [:default-team-id :default-project-id]))))))

(t/deftest profile-root-moved-or-shared-team-is-not-authorized
  (let [{:keys [profile-id team-id project-id] :as path} (make-branch)
        other (th/create-profile* 2)]
    (mark :profile profile-id)
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id other)})
    (with-redefs [cf/flags (conj (flags) :profile-purge-jobs)]
      (t/is (= {:deleted false} (:result (execute (submit :purge-project (profile-params path :project))))))
      (t/is (= {:deleted false} (:result (execute (submit :purge-team (profile-params path :team))))))
      (th/db-update! :project {:team-id (:default-team-id other)} {:id project-id})
      (t/is (= {:deleted false} (:result (execute (submit :purge-project (profile-params path :project))))))
      (t/is (some? (th/db-get :project {:id project-id}))))))

(t/deftest profile-root-project-abort-restores-default-and-delete
  (let [profile (th/create-profile* 1)
        path {:profile-id (:id profile) :team-id (:default-team-id profile)
              :project-id (:default-project-id profile)}
        job (atom nil)]
    (mark :profile (:id profile))
    (th/with-audit-config (conj (flags) :profile-purge-jobs :nexus)
      [audit/submit (fn [cfg event]
                      (real-audit-submit cfg event)
                      (th/db-update! :job {:status "aborted"} {:id @job}))]
      (reset! job (submit :purge-project (profile-params path :project)))
      (t/is (= "interrupted" (:status (execute @job))))
      (t/is (= (:project-id path) (:default-project-id
                                   (th/db-get :profile {:id (:id profile)} {::db/remove-deleted false}))))
      (t/is (some? (th/db-get :project {:id (:project-id path)})))
      (t/is (empty? (th/db-exec! ["SELECT id FROM audit_log WHERE name = 'hard-delete-objects'"]))))))

(t/deftest profile-root-waiting-keeps-its-own-defaults
  (let [profile (th/create-profile* 1)
        path {:profile-id (:id profile) :team-id (:default-team-id profile)
              :project-id (:default-project-id profile)}
        defaults (select-keys profile [:default-team-id :default-project-id])]
    (th/create-file* 1 {:profile-id (:id profile) :project-id (:project-id path)})
    (mark :profile (:id profile))
    (with-redefs [cf/flags (conj (flags) :profile-purge-jobs)]
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-team (profile-params path :team))))))
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-project (profile-params path :project))))))
      (t/is (= defaults (select-keys (th/db-get :profile {:id (:id profile)} {::db/remove-deleted false})
                                     [:default-team-id :default-project-id]))))))

(t/deftest profile-root-team-abort-restores-default-and-delete
  (let [profile (th/create-profile* 1)
        path {:profile-id (:id profile) :team-id (:default-team-id profile)
              :project-id (:default-project-id profile)}
        job (atom nil)]
    (mark :profile (:id profile))
    (with-redefs [cf/flags (conj (flags) :profile-purge-jobs)]
      (t/is (= {:deleted true} (:result (execute (submit :purge-project (profile-params path :project)))))))
    (th/with-audit-config (conj (flags) :profile-purge-jobs :nexus)
      [audit/submit (fn [cfg event]
                      (real-audit-submit cfg event)
                      (th/db-update! :job {:status "aborted"} {:id @job}))]
      (reset! job (submit :purge-team (profile-params path :team)))
      (t/is (= "interrupted" (:status (execute @job))))
      (t/is (= (:team-id path) (:default-team-id
                                (th/db-get :profile {:id (:id profile)} {::db/remove-deleted false}))))
      (t/is (some? (th/db-get :team {:id (:team-id path)})))
      (t/is (empty? (th/db-exec! ["SELECT id FROM audit_log WHERE name = 'hard-delete-objects'"]))))))

(t/deftest profile-root-restored-or-unregistered-is-not-authorized
  (let [profile (th/create-profile* 1)
        path {:profile-id (:id profile) :team-id (:default-team-id profile)
              :project-id (:default-project-id profile)}]
    (mark :profile (:id profile))
    (with-redefs [cf/flags (conj (flags) :profile-purge-jobs)]
      (model/forget th/*system* :profile (:id profile))
      (t/is (= {:deleted false} (:result (execute (submit :purge-project (profile-params path :project))))))
      (model/record th/*system* :profile (:id profile))
      (th/db-update! :profile {:deleted-at nil} {:id (:id profile)})
      (t/is (= {:deleted false} (:result (execute (submit :purge-team (profile-params path :team))))))
      (t/is (some? (th/db-get :project {:id (:project-id path)}))))))

(t/deftest profile-root-team-with-fonts-submits-font-jobs
  (let [profile (th/create-profile* 1)
        team (th/create-team* 2 {:profile-id (:id profile)})
        path {:profile-id (:id profile) :team-id (:id team) :project-id (:default-project-id team)}
        font-id (uuid/next)]
    (th/db-force-delete :project {:id (:project-id path)})
    (th/db-insert! :team-font-variant {:id font-id :team-id (:team-id path) :font-id (uuid/next)
                                       :font-family "Fixture" :font-weight 400 :font-style "normal"})
    (mark :profile (:id profile))
    (with-redefs [cf/flags (conj (flags) :profile-purge-jobs)]
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-team (profile-params path :team))))))
      (let [row (first (th/db-exec! ["SELECT params FROM job WHERE name = 'purge-team-font-variant'"]))
            job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-team-font-variant)]
        (t/is (= (assoc (profile-params path :team) :font-variant-id font-id)
                 (jobs/decode-params job-def (db/decode-json-pgobject (:params row))))))
      (t/is (= 1 (count (th/db-exec! ["SELECT object_id FROM purge_continuation WHERE object_id = ?" (:team-id path)])))))))

(t/deftest legacy-project-continuation-requeues-and-finalizes
  (let [{:keys [project-id file-id]} (make-branch)
        generation (mark-legacy :project project-id)
        input {:project-id project-id :generation generation}]
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-project input)))))
      (let [row (first (th/db-exec! ["SELECT params FROM purge_continuation WHERE object_id = ?" project-id]))
            job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-project)
            child (:id (first (th/db-exec! ["SELECT id FROM job WHERE name = 'purge-file'"])))]
        (t/is (= input (jobs/decode-params job-def (db/decode-json-pgobject (:params row)))))
        (t/is (= {:deleted true} (:result (execute child))))
        (t/is (nil? (th/db-get :file {:id file-id} {::db/remove-deleted false}))))
      (let [job (requeue-parent :project project-id)]
        (t/is (= {:deleted true} (:result (execute job))))
        (t/is (empty? (th/db-exec! ["SELECT object_id FROM purge_continuation WHERE object_id = ?" project-id])))))))

(t/deftest legacy-team-continuation-requeues-and-finalizes
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))
        generation (mark-legacy :team team-id)
        input {:team-id team-id :generation generation}]
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-team input)))))
      (let [row (first (th/db-exec! ["SELECT params FROM purge_continuation WHERE object_id = ?" team-id]))
            job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-team)
            child (:id (first (th/db-exec! ["SELECT id FROM job WHERE name = 'purge-project'"])))]
        (t/is (= input (jobs/decode-params job-def (db/decode-json-pgobject (:params row)))))
        (t/is (= {:deleted true} (:result (execute child)))))
      (let [job (requeue-parent :team team-id)]
        (t/is (= {:deleted true} (:result (execute job))))
        (t/is (empty? (th/db-exec! ["SELECT object_id FROM purge_continuation WHERE object_id = ?" team-id])))))))

(t/deftest legacy-project-aborted-job-rolls-back-continuation-and-child
  (let [{:keys [project-id]} (make-branch)
        generation (mark-legacy :project project-id)
        input {:project-id project-id :generation generation}
        job (atom nil)
        register continuation/register]
    (with-redefs [cf/flags (flags)
                  continuation/register (fn [cfg object params]
                                          (register cfg object params)
                                          (th/db-update! :job {:status "aborted"} {:id @job}))]
      (reset! job (submit :purge-project input))
      (t/is (= "interrupted" (:status (execute @job))))
      (t/is (empty? (th/db-exec! ["SELECT id FROM job WHERE name = 'purge-file'"])))
      (t/is (empty? (th/db-exec! ["SELECT object_id FROM purge_continuation WHERE object_id = ?" project-id]))))))

(t/deftest legacy-stale-generation-forgets-only-its-continuation
  (let [{:keys [project-id]} (make-branch)
        generation (mark-legacy :project project-id)
        input {:project-id project-id :generation generation}]
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-project input)))))
      (th/db-update! :project {:deleted-at nil} {:id project-id})
      (t/is (= {:deleted false} (:result (execute (submit :purge-project input)))))
      (t/is (empty? (th/db-exec! ["SELECT object_id FROM purge_continuation WHERE object_id = ?" project-id]))))))

(t/deftest legacy-team-aborted-job-rolls-back-continuation-and-child
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))
        generation (mark-legacy :team team-id)
        input {:team-id team-id :generation generation}
        job (atom nil)
        register continuation/register]
    (with-redefs [cf/flags (flags)
                  continuation/register (fn [cfg object params]
                                          (register cfg object params)
                                          (th/db-update! :job {:status "aborted"} {:id @job}))]
      (reset! job (submit :purge-team input))
      (t/is (= "interrupted" (:status (execute @job))))
      (t/is (empty? (th/db-exec! ["SELECT id FROM job WHERE name = 'purge-project'"])))
      (t/is (empty? (th/db-exec! ["SELECT object_id FROM purge_continuation WHERE object_id = ?" team-id])))
      (t/is (empty? (th/db-exec! ["SELECT parent_id FROM purge_scan_cursor WHERE parent_type = 'team' AND parent_id = ?"
                                  team-id]))))))

(t/deftest legacy-project-full-queue-keeps-continuation
  (let [{:keys [project-id]} (make-branch)
        input {:project-id project-id :generation (mark-legacy :project project-id)}]
    (with-redefs [cf/flags (flags)]
      (dotimes [_ 31]
        (let [id (uuid/next)]
          (submit :purge-file {:file-id id :reason {:version 1 :root {:type :file :id id}}})))
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-project input)))))
      (t/is (= 31 (count (th/db-exec! ["SELECT id FROM job WHERE name = 'purge-file'"]))))
      (t/is (= 1 (count (th/db-exec! ["SELECT object_id FROM purge_continuation WHERE object_id = ?" project-id])))))))

(t/deftest legacy-team-stale-generation-forgets-its-continuation
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))
        input {:team-id team-id :generation (mark-legacy :team team-id)}]
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-team input)))))
      (th/db-update! :team {:deleted-at nil} {:id team-id})
      (t/is (= {:deleted false} (:result (execute (submit :purge-team input)))))
      (t/is (empty? (th/db-exec! ["SELECT object_id FROM purge_continuation WHERE object_id = ?" team-id]))))))

(t/deftest legacy-admission-lock-contention-retries-without-continuation
  (let [{:keys [project-id]} (make-branch)
        input {:project-id project-id :generation (mark-legacy :project project-id)}]
    (with-redefs [cf/flags (flags)
                  queue/get-free-slots (fn [_ _] nil)]
      (t/is (= "retry" (:status (execute (submit :purge-project input)))))
      (t/is (empty? (th/db-exec! ["SELECT object_id FROM purge_continuation WHERE object_id = ?" project-id]))))))

(defn- fill-purge-queue
  [n]
  (dotimes [_ n]
    (let [id (uuid/next)]
      (submit :purge-file {:file-id id :reason {:version 1 :root {:type :file :id id}}}))))

(defn- create-font
  [team-id]
  (let [id (uuid/next)]
    (th/db-insert! :team-font-variant {:id id :team-id team-id :font-id (uuid/next)
                                       :font-family "Fixture" :font-weight 400 :font-style "normal"})
    id))

(defn- get-new-child-jobs
  []
  (th/db-exec! ["SELECT id, name, params FROM job WHERE status = 'new'
                  AND name IN ('purge-project', 'purge-team-font-variant')"]))

(t/deftest reason-team-alternates-one-free-slot
  (let [profile (th/create-profile* 1)
        team (th/create-team* 1 {:profile-id (:id profile)})
        team-id (:id team)
        _ (create-font team-id)
        input (params {:team-id team-id} :team :team)]
    (mark :team team-id)
    (with-redefs [cf/flags (flags)]
      (fill-purge-queue 30)
      (t/is (:waiting (:result (execute (submit :purge-team input)))))
      (let [child (first (get-new-child-jobs))]
        (t/is (= "purge-project" (:name child)))
        (th/db-update! :job {:status "aborted"} {:id (:id child)}))
      (t/is (:waiting (:result (execute (submit :purge-team input)))))
      (t/is (= ["purge-team-font-variant"] (mapv :name (get-new-child-jobs)))))))

(t/deftest reason-team-uses-free-slot-when-project-already-active
  (let [profile (th/create-profile* 1)
        team (th/create-team* 1 {:profile-id (:id profile)})
        team-id (:id team)
        project-id (:default-project-id team)
        _ (create-font team-id)
        input (params {:team-id team-id} :team :team)]
    (mark :team team-id)
    (with-redefs [cf/flags (flags)]
      (fill-purge-queue 29)
      (submit :purge-project (assoc input :project-id project-id))
      (t/is (:waiting (:result (execute (submit :purge-team input)))))
      (t/is (= #{"purge-project" "purge-team-font-variant"}
               (into #{} (map :name) (get-new-child-jobs)))))))

(t/deftest reason-team-uses-capacity-left-by-empty-family
  (let [team-id (make-empty-team)
        input (params {:team-id team-id} :team :team)]
    (dotimes [_ 6] (create-font team-id))
    (mark :team team-id)
    (with-redefs [cf/flags (flags)]
      (t/is (:waiting (:result (execute (submit :purge-team input)))))
      (t/is (= 6 (count (get-new-child-jobs))))
      (t/is (every? #(= "purge-team-font-variant" (:name %)) (get-new-child-jobs))))))

(t/deftest reason-team-does-not-duplicate-active-font
  (let [team-id (make-empty-team)
        _ (create-font team-id)
        input (params {:team-id team-id} :team :team)]
    (mark :team team-id)
    (with-redefs [cf/flags (flags)]
      (t/is (:waiting (:result (execute (submit :purge-team input)))))
      (t/is (:waiting (:result (execute (submit :purge-team input)))))
      (t/is (= ["purge-team-font-variant"] (mapv :name (get-new-child-jobs)))))))

(t/deftest reason-team-full-queue-keeps-continuation-and-retries
  (let [team-id (make-empty-team)
        _ (create-font team-id)
        input (params {:team-id team-id} :team :team)]
    (mark :team team-id)
    (with-redefs [cf/flags (flags)]
      (fill-purge-queue 31)
      (t/is (:waiting (:result (execute (submit :purge-team input)))))
      (t/is (empty? (get-new-child-jobs)))
      (t/is (= 1 (count (th/db-exec! ["SELECT object_id FROM purge_continuation WHERE object_id = ?" team-id]))))
      (let [filler (:id (first (th/db-exec! ["SELECT id FROM job WHERE name = 'purge-file' LIMIT 1"])))]
        (th/db-update! :job {:status "aborted"} {:id filler}))
      (t/is (:waiting (:result (execute (requeue-parent :team team-id)))))
      (t/is (= ["purge-team-font-variant"] (mapv :name (get-new-child-jobs)))))))

(t/deftest reason-team-abort-rolls-back-children-and-cursors
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))
        _ (create-font team-id)
        input (params {:team-id team-id} :team :team)
        job (atom nil)
        register continuation/register]
    (mark :team team-id)
    (with-redefs [cf/flags (flags)
                  continuation/register (fn [cfg object params]
                                          (register cfg object params)
                                          (th/db-update! :job {:status "aborted"} {:id @job}))]
      (reset! job (submit :purge-team input))
      (t/is (= "interrupted" (:status (execute @job))))
      (t/is (empty? (get-new-child-jobs)))
      (t/is (empty? (th/db-exec! ["SELECT object_id FROM purge_continuation WHERE object_id = ?" team-id])))
      (t/is (empty? (th/db-exec! ["SELECT parent_id FROM reason_purge_scan_cursor WHERE parent_type = 'team' AND parent_id = ?" team-id]))))))

(t/deftest reason-team-locked-font-does-not-prevent-project-admission
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))
        font-id (create-font team-id)
        input (params {:team-id team-id} :team :team)]
    (mark :team team-id)
    (with-redefs [cf/flags (flags)]
      (let [job (submit :purge-team input)]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (db/exec-one! cfg ["SELECT id FROM team_font_variant WHERE id = ? FOR UPDATE" font-id])
                      (t/is (:waiting (:result (execute job))))
                      (t/is (= #{"purge-project" "purge-team-font-variant"}
                               (into #{} (map :name) (get-new-child-jobs))))
                      (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false})))))))))

(t/deftest legacy-team-alternates-with-one-free-slot
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 1 {:profile-id (:id profile)})
        team-id (:id team)
        project-id (:default-project-id team)
        font-id (create-font team-id)
        generation (mark-legacy :team team-id)
        input {:team-id team-id :generation generation}]
    (with-redefs [cf/flags (flags)]
      (fill-purge-queue 30)
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-team input)))))
      (let [[child :as children] (get-new-child-jobs)
            job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-project)]
        (t/is (= 1 (count children)))
        (t/is (= "purge-project" (:name child)))
        (t/is (= (assoc input :project-id project-id)
                 (jobs/decode-params job-def (db/decode-json-pgobject (:params child)))))
        (th/db-update! :job {:status "aborted"} {:id (:id child)}))
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-team input)))))
      (let [[child :as children] (get-new-child-jobs)
            job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-team-font-variant)]
        (t/is (= 1 (count children)))
        (t/is (= "purge-team-font-variant" (:name child)))
        (t/is (= (assoc input :font-variant-id font-id)
                 (jobs/decode-params job-def (db/decode-json-pgobject (:params child)))))
        (th/db-update! :job {:status "aborted"} {:id (:id child)}))
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-team input)))))
      (t/is (= ["purge-project"] (mapv :name (get-new-child-jobs))))
      (t/is (= #{"project" "team-font-variant" "legacy-team-turn"}
               (into #{} (map :child-type)
                     (th/db-exec! ["SELECT child_type FROM purge_scan_cursor WHERE parent_type = 'team' AND parent_id = ?"
                                   team-id])))))))

(t/deftest legacy-team-uses-one-slot-with-only-projects
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))
        input {:team-id team-id :generation (mark-legacy :team team-id)}]
    (with-redefs [cf/flags (flags)]
      (fill-purge-queue 30)
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-team input)))))
      (t/is (= ["purge-project"] (mapv :name (get-new-child-jobs)))))))

(t/deftest legacy-team-uses-one-slot-with-only-fonts
  (let [team-id (make-empty-team)
        _ (create-font team-id)
        input {:team-id team-id :generation (mark-legacy :team team-id)}]
    (with-redefs [cf/flags (flags)]
      (fill-purge-queue 30)
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-team input)))))
      (t/is (= ["purge-team-font-variant"] (mapv :name (get-new-child-jobs)))))))

(t/deftest legacy-team-uses-slot-when-first-child-already-has-active-job
  (let [profile (th/create-profile* 1)
        team (th/create-team* 1 {:profile-id (:id profile)})
        team-id (:id team)
        project-id (:default-project-id team)
        _ (create-font team-id)
        input {:team-id team-id :generation (mark-legacy :team team-id)}]
    (with-redefs [cf/flags (flags)]
      (fill-purge-queue 29)
      (jobs/submit th/*system* {::jobs/name :purge-project
                                ::jobs/queue :purge
                                ::jobs/label (str "project:" project-id)
                                ::jobs/skip-if-active true
                                ::jobs/params (assoc input :project-id project-id)})
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-team input)))))
      (t/is (= #{"purge-project" "purge-team-font-variant"}
               (into #{} (map :name) (get-new-child-jobs)))))))

(t/deftest legacy-team-does-not-treat-locked-font-as-absent
  (let [team-id (make-empty-team)
        font-id (create-font team-id)
        input {:team-id team-id :generation (mark-legacy :team team-id)}]
    (with-redefs [cf/flags (flags)]
      (fill-purge-queue 30)
      (let [job (submit :purge-team input)]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (db/exec-one! cfg ["SELECT id FROM team_font_variant WHERE id = ? FOR UPDATE" font-id])
                      (t/is (= {:deleted false :waiting true} (:result (execute job))))
                      (t/is (= ["purge-team-font-variant"] (mapv :name (get-new-child-jobs))))))))))

(t/deftest legacy-team-turns-are-isolated-by-team-and-generation
  (let [profile (th/create-profile* 1)
        team-a (:id (th/create-team* 1 {:profile-id (:id profile)}))
        team-b (:id (th/create-team* 2 {:profile-id (:id profile)}))
        _ (create-font team-a)
        _ (create-font team-b)
        input-a {:team-id team-a :generation (mark-legacy :team team-a)}
        input-b {:team-id team-b :generation (mark-legacy :team team-b)}]
    (with-redefs [cf/flags (flags)]
      (fill-purge-queue 30)
      (t/is (:waiting (:result (execute (submit :purge-team input-a)))))
      (let [child (first (get-new-child-jobs))]
        (t/is (= "purge-project" (:name child)))
        (th/db-update! :job {:status "aborted"} {:id (:id child)}))
      (t/is (:waiting (:result (execute (submit :purge-team input-b)))))
      (let [child (first (get-new-child-jobs))]
        (t/is (= "purge-project" (:name child)))
        (th/db-update! :job {:status "aborted"} {:id (:id child)}))
      (let [new-input (assoc input-a :generation (mark-legacy :team team-a))]
        (t/is (:waiting (:result (execute (submit :purge-team new-input)))))
        (t/is (= ["purge-project"] (mapv :name (get-new-child-jobs))))
        (t/is (= 2 (count (th/db-exec! ["SELECT parent_id FROM purge_scan_cursor
                                          WHERE parent_type = 'team' AND child_type = 'legacy-team-turn'"]))))))))

(t/deftest legacy-team-uses-unused-font-capacity-for-projects
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))
        input {:team-id team-id :generation (mark-legacy :team team-id)}]
    (dotimes [n 5]
      (th/create-project* (+ n 1) {:profile-id (:id profile) :team-id team-id}))
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-team input)))))
      (t/is (= 6 (count (get-new-child-jobs))))
      (t/is (every? #(= "purge-project" (:name %)) (get-new-child-jobs))))))

(t/deftest legacy-team-uses-unused-project-capacity-for-fonts
  (let [team-id (make-empty-team)
        input {:team-id team-id :generation (mark-legacy :team team-id)}]
    (dotimes [_ 6] (create-font team-id))
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-team input)))))
      (t/is (= 6 (count (get-new-child-jobs))))
      (t/is (every? #(= "purge-team-font-variant" (:name %)) (get-new-child-jobs))))))
