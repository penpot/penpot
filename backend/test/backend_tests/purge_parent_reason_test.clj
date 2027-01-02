;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.purge-parent-reason-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.purge :as purge]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.srepl.main :as srepl]
   [app.system :as sys]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private real-audit-submit audit/submit)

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
  (cond-> {:deletion-source {:type root :id (get path (keyword (str (name root) "-id")))}}
    (or (= target :team) (= root :team)) (assoc :team-id (:team-id path))
    (= target :project) (assoc :project-id (:project-id path))))

(defn- mark
  [object id]
  (th/db-update! object {:deleted-at (ct/in-past "1h")} {:id id}))

(defn- submit
  [job params]
  (jobs/submit th/*system* {::jobs/name job ::jobs/queue :maintenance
                            ::jobs/params params}))

(defn- execute
  [job]
  (th/execute-job th/*system* (th/db-get :job {:id job})))

(defn- resume
  [id]
  (th/db-exec! ["UPDATE job SET scheduled_at = clock_timestamp() WHERE id = ?" id])
  (execute id))

(defn- waiting?
  [{:keys [status retry-num result error]}]
  (and (= "retry" status) (zero? retry-num) (nil? result) (nil? error)))

(defn- check-project-wait
  [submit-parent queue]
  (let [path       (make-branch)
        project-id (:project-id path)
        file-id    (:file-id path)
        complete   jobs/complete
        wait       jobs/reschedule-job
        writes     (atom [])]
    (mark :project project-id)
    (let [id (submit-parent project-id (params path :project :project))]
      (t/is (= [queue true] ((juxt :queue :replay-safe) (th/db-get :job {:id id}))))
      (with-redefs [jobs/complete (fn [& args]
                                    (swap! writes conj :complete)
                                    (apply complete args))
                    jobs/reschedule-job (fn [& args]
                                          (swap! writes conj :wait)
                                          (apply wait args))]
        (let [row (execute id)]
          (t/is (= id (:id row)))
          (t/is (waiting? row)))
        (t/is (= [:wait] @writes))
        (let [child (th/db-get :job {:name "purge-file" :label (str "file:" file-id)})]
          (t/is (= "new" (:status child)))
          (t/is (= {:deleted true} (:result (execute (:id child)))))
          (t/is (= [:wait :complete] @writes)))))))

(t/deftest purge-producer-uses-the-project-replay-policy
  (check-project-wait #(purge/submit-job th/*system* :project %1 %2) "maintenance"))

(t/deftest srepl-uses-the-project-replay-policy
  (with-redefs [sys/system th/*system*]
    (check-project-wait (fn [_ input] (srepl/submit-job :purge-project input)) "application")))

(defn- get-new-job
  [object id]
  (th/db-get :job {:name (th/get-purge-job-name object)
                   :status "new" :label (str (name object) ":" id)}))

(t/deftest project-enqueues-file-and-retains-the-same-job
  (let [{:keys [project-id file-id] :as path} (make-branch)
        input (params path :project :project)]
    (mark :project project-id)
    (let [id      (submit :purge-project input)
          parent  (execute id)
          child   (get-new-job :file file-id)
          job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-file)]
      (t/is (waiting? parent))
      (t/is (= id (:id parent)))
      (t/is (= (assoc input :file-id file-id)
               (jobs/decode-params job-def (db/decode-json-pgobject (:params child)))))
      (dotimes [n (inc (:max-retries parent))]
        (let [attempt (resume id)]
          (t/is (waiting? attempt))
          (t/is (= (+ n 2) (:attempt-no attempt)))))
      (t/is (= [(:id child)] (mapv :id (th/db-query :job {:name "purge-file"})))))))

(t/deftest unregistered-expired-project-authorizes-all-current-files
  (let [{:keys [profile-id project-id file-id] :as path} (make-branch)
        future-id                                        (:id (th/create-file* 2 {:profile-id profile-id :project-id project-id}))
        expired-id                                       (:id (th/create-file* 3 {:profile-id profile-id :project-id project-id}))
        future                                           (ct/truncate (ct/in-future "24h") :micros)
        input                                            (params path :project :project)]
    (th/db-update! :project {:deleted-at (ct/in-past "1h")} {:id project-id})
    (th/db-update! :file {:deleted-at future} {:id future-id})
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id expired-id})
    (let [id (submit :purge-project input)]
      (t/is (waiting? (execute id)))
      (t/is (nil? (:deleted-at (th/db-get :file {:id file-id} {::db/remove-deleted false}))))
      (t/is (= future (:deleted-at (th/db-get :file {:id future-id} {::db/remove-deleted false}))))
      (doseq [file [file-id future-id expired-id]]
        (t/is (= {:deleted true} (:result (execute (:id (get-new-job :file file))))))
        (t/is (nil? (th/db-get :file {:id file} {::db/remove-deleted false}))))
      (t/is (= {:deleted true} (:result (resume id)))))))

(t/deftest team-enqueues-project-with-team-reason
  (let [{:keys [team-id project-id] :as path} (make-branch)
        input (params path :team :team)]
    (mark :team team-id)
    (t/is (waiting? (execute (submit :purge-team input))))
    (let [rows (th/db-exec! ["SELECT params FROM job WHERE name = 'purge-project'"])
          job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-project)
          children (map #(jobs/decode-params job-def (db/decode-json-pgobject (:params %))) rows)]
      (t/is (some #{(assoc input :project-id project-id)} children)))
    (t/is (empty? (th/db-exec! ["SELECT id FROM job WHERE name = 'purge-team-font'"])))))

(t/deftest unregistered-expired-team-authorizes-future-project-and-font
  (let [{:keys [team-id project-id] :as path} (make-branch)
        font-id (uuid/next)
        input (params path :team :team)]
    (th/db-insert! :team-font-variant {:id font-id :team-id team-id :font-id (uuid/next)
                                       :font-family "Fixture" :font-weight 400 :font-style "normal"
                                       :deleted-at (ct/in-future "24h")})
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :project {:deleted-at (ct/in-future "24h")} {:id project-id})
    (t/is (waiting? (execute (submit :purge-team input))))
    (t/is (waiting? (execute (:id (get-new-job :project project-id)))))
    (t/is (= {:deleted true} (:result (execute (:id (get-new-job :team-font-variant font-id))))))
    (t/is (nil? (th/db-get :team-font-variant {:id font-id} {::db/remove-deleted false})))))

(t/deftest expired-team-authorizes-future-project
  (let [{:keys [team-id project-id] :as path} (make-branch)
        input (params path :team :project)]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :project {:deleted-at (ct/in-future "24h")} {:id project-id})
    (t/is (waiting? (execute (submit :purge-project input))))))

(t/deftest expired-team-schedules-its-children
  (let [{:keys [team-id] :as path} (make-branch)]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (t/is (waiting? (execute (submit :purge-team (params path :team :team)))))))

(t/deftest expired-project-authorizes-future-file
  (let [{:keys [project-id file-id] :as path} (make-branch)
        input (assoc (params path :project :project) :file-id file-id)]
    (th/db-update! :project {:deleted-at (ct/in-past "1h")} {:id project-id})
    (th/db-update! :file {:deleted-at (ct/in-future "24h")} {:id file-id})
    (t/is (= {:deleted true} (:result (execute (submit :purge-file input)))))
    (t/is (nil? (th/db-get :file {:id file-id} {::db/remove-deleted false})))))

(t/deftest expired-team-still-defers-project-referenced-by-another-profile
  (let [{:keys [profile-id team-id project-id file-id] :as path} (make-branch)
        other                                                  (:id (th/create-profile* 2))]
    (mark :team team-id)
    (mark :profile profile-id)
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id other})
    (let [job (submit :purge-project (params path :team :project))]
      (th/db-update! :profile {:default-project-id project-id} {:id other})
      (let [{:keys [status error]} (execute job)]
        (t/is (= "retry" status))
        (t/is (= :project-purge-blocked (:code error))))
      (t/is (= project-id (:default-project-id (th/db-get :profile {:id other}))))
      (t/is (some? (th/db-get :project {:id project-id} {::db/remove-deleted false})))
      (t/is (nil? (get-new-job :file file-id))))))

(t/deftest project-root-admits-files-under-an-expired-shared-team-with-a-marked-owner
  (let [{:keys [profile-id team-id project-id file-id] :as path} (make-branch)
        other                                                  (:id (th/create-profile* 2))]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id other})
    (mark :profile profile-id)
    (mark :team team-id)
    (mark :project project-id)
    (t/is (waiting? (execute (submit :purge-project (params path :project :project)))))
    (t/is (some? (th/db-get :project {:id project-id} {::db/remove-deleted false})))
    (t/is (some? (get-new-job :file file-id)))))

(t/deftest project-expiry-does-not-inherit-a-sibling-default
  (let [{:keys [profile-id team-id project-id file-id]} (make-branch)
        sibling (th/create-project* 2 {:profile-id profile-id :team-id team-id})]
    (th/db-update! :profile {:default-project-id (:id sibling)} {:id profile-id})
    (mark :team team-id)
    (mark :project project-id)
    (t/is (= {:admitted 1} (th/run-task! :purge-project-scheduler)))
    (let [job-id (:id (get-new-job :project project-id))]
      (t/is (waiting? (execute job-id)))
      (t/is (= {:deleted true} (:result (execute (:id (get-new-job :file file-id))))))
      (t/is (= {:deleted true} (:result (resume job-id)))))
    (t/is (some? (th/db-get :project {:id (:id sibling)})))
    (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false})))))

(t/deftest project-root-defers-a-default-project-in-a-live-team
  (let [{:keys [project-id file-id] :as path} (make-branch)
        other                               (:id (th/create-profile* 2))]
    (mark :project project-id)
    (th/db-update! :profile {:default-project-id project-id} {:id other})
    (let [{:keys [status error]} (execute (submit :purge-project (params path :project :project)))]
      (t/is (= "retry" status))
      (t/is (= :project-purge-blocked (:code error)))
      (t/is (some? (th/db-get :project {:id project-id} {::db/remove-deleted false})))
      (t/is (nil? (get-new-job :file file-id))))))

(t/deftest project-child-locks-its-hierarchy-once-per-attempt
  (let [{:keys [team-id project-id file-id] :as path} (make-branch)
        locks                                       (atom [])
        observe                                     (fn [execute-sql]
                                                      (fn [conn [sql :as query] & [opts]]
                                                        (when (re-find #"(?is)\b(?:FROM|JOIN)\s+(?:project|team)\b.*\bFOR\s+(?:UPDATE|SHARE|NO KEY UPDATE|KEY SHARE)\b" sql)
                                                          (swap! locks conj sql))
                                                        (execute-sql conn query opts)))]
    (mark :team team-id)
    (th/db-update! :project {:deleted-at (ct/in-future "1h")} {:id project-id})
    (let [job (submit :purge-project (params path :team :project))]
      ;; Count SQL round trips without substituting any database result.
      (with-redefs [db/exec! (observe db/exec!)
                    db/exec-one! (observe db/exec-one!)]
        (t/is (waiting? (execute job)))))
    (t/is (some? (get-new-job :file file-id)))
    (t/is (= 1 (count @locks)) (pr-str @locks))))

(t/deftest expired-project-can-schedule-under-future-team
  (let [{:keys [team-id project-id] :as path} (make-branch)]
    (th/db-update! :team {:deleted-at (ct/in-future "24h")} {:id team-id})
    (th/db-update! :project {:deleted-at (ct/in-past "1h")} {:id project-id})
    (t/is (waiting? (execute (submit :purge-project (params path :project :project)))))
    (t/is (some? (th/db-get :project {:id project-id} {::db/remove-deleted false})))))

(t/deftest a-default-reference-blocks-project-purge-under-its-team
  (let [{:keys [team-id project-id] :as path} (make-branch)
        other (:id (th/create-profile* 2))]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :project {:deleted-at (ct/in-future "24h")} {:id project-id})
    (th/db-update! :profile {:default-project-id project-id} {:id other})
    (let [{:keys [status error]} (execute (submit :purge-project (params path :team :project)))]
      (t/is (= "retry" status))
      (t/is (= :project-purge-blocked (:code error))))
    (t/is (some? (th/db-get :project {:id project-id} {::db/remove-deleted false})))))

(t/deftest profile-root-ignores-the-current-deadline-of-a-shared-team
  (let [{:keys [profile-id team-id project-id] :as path} (make-branch)
        other                                          (:id (th/create-profile* 2))]
    (mark :profile profile-id)
    (mark :team team-id)
    (th/db-insert! :team-profile-rel {:profile-id other :team-id team-id})
    (let [job (submit :purge-team (params path :profile :team))]
      (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id team-id})
      (t/is (waiting? (execute job))))
    (t/is (some? (get-new-job :project project-id)))
    (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false})))))

(t/deftest restored-root-completes-the-waiting-job-without-deleting
  (let [{:keys [project-id file-id] :as path} (make-branch)
        input (params path :project :project)]
    (mark :project project-id)
    (let [id (submit :purge-project input)]
      (t/is (waiting? (execute id)))
      (th/db-update! :project {:deleted-at nil} {:id project-id})
      (t/is (= {:deleted false} (:result (resume id))))
      (t/is (= {:deleted false} (:result (execute (:id (get-new-job :file file-id))))))
      (t/is (some? (th/db-get :project {:id project-id})))
      (t/is (some? (th/db-get :file {:id file-id}))))))

(t/deftest submission-rejects-a-project-root-that-does-not-match-the-target
  (let [project-id (uuid/next)]
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (submit :purge-project {:project-id project-id
                                           :deletion-source {:type :project :id (uuid/next)}})))
    (t/is (empty? (th/db-query :job {:name "purge-project"})))))

(t/deftest final-project-delete-and-duplicate-is-a-noop
  (let [{:keys [project-id file-id] :as path} (make-branch)
        input (params path :project :project)]
    (mark :project project-id)
    (t/is (= {:deleted true} (:result (execute (submit :purge-file (assoc input :file-id file-id))))))
    (t/is (= {:deleted true} (:result (execute (submit :purge-project input)))))
    (t/is (= {:deleted false} (:result (execute (submit :purge-project input)))))
    (t/is (nil? (th/db-get :project {:id project-id} {::db/remove-deleted false})))))

(t/deftest team-with-fonts-submits-font-jobs
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 1 {:profile-id (:id profile)})
        team-id (:id team)
        font-id (uuid/next)
        input   (params {:team-id team-id} :team :team)]
    (th/db-insert! :team-font-variant {:id font-id :team-id team-id :font-id (uuid/next)
                                       :font-family "Fixture" :font-weight 400 :font-style "normal"})
    (mark :team team-id)
    (t/is (waiting? (execute (submit :purge-team input))))
    (t/is (some? (th/db-get :team-font-variant {:id font-id})))
    (let [row (first (th/db-exec! ["SELECT params FROM job WHERE name = 'purge-team-font'"]))
          job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-team-font)]
      (t/is (= (assoc input :font-variant-id font-id)
               (jobs/decode-params job-def (db/decode-json-pgobject (:params row))))))))

(t/deftest moved-project-is-not-authorized-by-old-team
  (let [{:keys [team-id project-id] :as path} (make-branch)
        other (th/create-profile* 2)
        input (params path :team :project)]
    (mark :team team-id)
    (th/db-update! :project {:team-id (:default-team-id other)} {:id project-id})
    (t/is (= {:deleted false} (:result (execute (submit :purge-project input)))))
    (t/is (some? (th/db-get :project {:id project-id} {::db/remove-deleted false})))))

(t/deftest locked-project-retries
  (let [{:keys [project-id] :as path} (make-branch)
        input (params path :project :project)]
    (mark :project project-id)
    (let [job (submit :purge-project input)]
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/exec-one! cfg ["SELECT id FROM project WHERE id = ? FOR UPDATE" project-id])
                    (t/is (= "retry" (:status (execute job)))))))))

(t/deftest team-reason-project-admits-file
  (let [{:keys [team-id file-id] :as path} (make-branch)
        input (params path :team :project)]
    (mark :team team-id)
    (t/is (waiting? (execute (submit :purge-project input))))
    (let [row (first (th/db-exec! ["SELECT params FROM job WHERE name = 'purge-file'"]))
          job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-file)]
      (t/is (= (assoc input :file-id file-id)
               (jobs/decode-params job-def (db/decode-json-pgobject (:params row))))))))

(t/deftest empty-team-finalizes
  (let [team-id (make-empty-team)
        input   (params {:team-id team-id} :team :team)]
    (mark :team team-id)
    (t/is (= {:deleted true} (:result (execute (submit :purge-team input)))))
    (t/is (= {:deleted false} (:result (execute (submit :purge-team input)))))
    (t/is (nil? (th/db-get :team {:id team-id} {::db/remove-deleted false})))))

(t/deftest team-audits-only-the-final-delete
  (let [team-id (make-empty-team)
        input   (params {:team-id team-id} :team :team)]
    (mark :team team-id)
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit real-audit-submit]
      (t/is (= {:deleted true} (:result (execute (submit :purge-team input)))))
      (t/is (= {:deleted false} (:result (execute (submit :purge-team input)))))
      (let [rows (th/db-exec! ["SELECT props FROM audit_log WHERE name = 'hard-delete-objects'"])]
        (t/is (= 1 (count rows)))
        (t/is (= (:deletion-source input) (:deletion-source (db/decode-transit-pgobject (:props (first rows))))))))))

(t/deftest profile-reasons-schedule-children
  (let [{:keys [profile-id team-id project-id] :as path} (make-branch)]
    (mark :profile profile-id)
    (t/is (waiting? (execute (submit :purge-team (params path :profile :team)))))
    (t/is (waiting? (execute (:id (get-new-job :project project-id)))))
    (t/is (some? (th/db-get :team {:id team-id})))
    (t/is (some? (th/db-get :project {:id project-id})))
    (t/is (= 1 (count (th/db-exec! ["SELECT id FROM job WHERE name = 'purge-file'"]))))))

(defn- profile-params
  [{:keys [profile-id team-id project-id]} target]
  (cond-> {:team-id team-id :deletion-source {:type :profile :id profile-id}}
    (= target :project) (assoc :project-id project-id)))

(t/deftest profile-root-finalizes-default-project-and-team
  (let [profile (th/create-profile* 1)
        path {:profile-id (:id profile) :team-id (:default-team-id profile)
              :project-id (:default-project-id profile)}
        {:keys [profile-id team-id project-id]} path]
    (mark :profile profile-id)
    (t/is (= {:deleted true} (:result (execute (submit :purge-project (profile-params path :project))))))
    (let [row (th/db-get :profile {:id profile-id} {::db/remove-deleted false})]
      (t/is (nil? (:default-project-id row)))
      (t/is (= team-id (:default-team-id row))))
    (t/is (nil? (th/db-get :project {:id project-id} {::db/remove-deleted false})))
    (t/is (= {:deleted true} (:result (execute (submit :purge-team (profile-params path :team))))))
    (t/is (nil? (:default-team-id (th/db-get :profile {:id profile-id} {::db/remove-deleted false}))))
    (t/is (some? (th/db-get :profile {:id profile-id} {::db/remove-deleted false})))))

(t/deftest profile-root-preserves-defaults-while-children-remain
  (let [{:keys [profile-id team-id project-id file-id] :as path} (make-branch)]
    (mark :profile profile-id)
    (t/is (waiting? (execute (submit :purge-team (profile-params path :team)))))
    (t/is (waiting? (execute (:id (get-new-job :project project-id)))))
    (let [profile (th/db-get :profile {:id profile-id} {::db/remove-deleted false})]
      (t/is (not= team-id (:default-team-id profile)))
      (t/is (not= project-id (:default-project-id profile))))
    (t/is (some? (th/db-get :file {:id file-id})))
    (t/is (= 1 (count (th/db-exec! ["SELECT id FROM job WHERE name = 'purge-file'"]))))))

(t/deftest profile-root-other-profile-default-blocks-project
  (let [profile (th/create-profile* 1)
        other (th/create-profile* 2)
        path {:profile-id (:id profile) :team-id (:default-team-id profile)
              :project-id (:default-project-id profile)}
        {:keys [profile-id project-id]} path]
    (th/db-update! :profile {:default-project-id project-id} {:id (:id other)})
    (mark :profile profile-id)
    (t/is (= "retry" (:status (execute (submit :purge-project (profile-params path :project))))))
    (t/is (= project-id (:default-project-id (th/db-get :profile {:id profile-id} {::db/remove-deleted false}))))
    (t/is (= project-id (:default-project-id (th/db-get :profile {:id (:id other)}))))
    (t/is (some? (th/db-get :project {:id project-id})))))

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
    (t/is (= "retry" (:status (execute (submit :purge-team (profile-params path :team))))))
    (t/is (= team-id (:default-team-id (th/db-get :profile {:id profile-id} {::db/remove-deleted false}))))
    (t/is (= team-id (:default-team-id (th/db-get :profile {:id (:id other)}))))
    (t/is (some? (th/db-get :team {:id team-id})))))

(t/deftest profile-root-default-project-requires-project-ownership
  (let [profile (th/create-profile* 1)
        path {:profile-id (:id profile) :team-id (:default-team-id profile)
              :project-id (:default-project-id profile)}]
    (th/db-update! :project-profile-rel {:is-owner false}
                   {:project-id (:project-id path) :profile-id (:id profile)})
    (mark :profile (:id profile))
    (t/is (= "retry" (:status (execute (submit :purge-project (profile-params path :project))))))
    (t/is (= (:project-id path) (:default-project-id
                                 (th/db-get :profile {:id (:id profile)} {::db/remove-deleted false}))))
    (t/is (some? (th/db-get :project {:id (:project-id path)})))))

(t/deftest profile-root-unrelated-defaults-do-not-block-other-team
  (let [profile (th/create-profile* 1)
        team (th/create-team* 2 {:profile-id (:id profile)})
        path {:profile-id (:id profile) :team-id (:id team) :project-id (:default-project-id team)}
        defaults (select-keys profile [:default-team-id :default-project-id])]
    (mark :profile (:id profile))
    (t/is (= {:deleted true} (:result (execute (submit :purge-project (profile-params path :project))))))
    (t/is (= {:deleted true} (:result (execute (submit :purge-team (profile-params path :team))))))
    (t/is (= defaults (select-keys (th/db-get :profile {:id (:id profile)} {::db/remove-deleted false})
                                   [:default-team-id :default-project-id])))))

(t/deftest profile-root-does-not-authorize-a-project-after-it-moves-to-another-team
  (let [{:keys [profile-id team-id project-id] :as path} (make-branch)
        other (th/create-profile* 2)]
    (mark :profile profile-id)
    (mark :team team-id)
    (let [job (submit :purge-project (profile-params path :project))]
      (th/db-update! :project {:team-id (:default-team-id other)} {:id project-id})
      (t/is (= {:deleted false} (:result (execute job))))
      (t/is (some? (th/db-get :project {:id project-id}))))))

(t/deftest profile-root-does-not-authorize-a-shared-team-after-ownership-transfer
  (let [{:keys [profile-id team-id project-id] :as path} (make-branch)
        other                                          (:id (th/create-profile* 2))]
    (mark :profile profile-id)
    (mark :team team-id)
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id other})
    (let [team-job (submit :purge-team (profile-params path :team))]
      (th/db-update! :team-profile-rel {:is-owner false} {:team-id team-id :profile-id profile-id})
      (th/db-update! :team-profile-rel {:is-owner true} {:team-id team-id :profile-id other})
      (t/is (= {:deleted false} (:result (execute team-job))))
      (t/is (nil? (get-new-job :project project-id)))
      (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false}))))))

(t/deftest profile-root-project-abort-keeps-default-removal-and-delete
  (let [profile (th/create-profile* 1)
        path {:profile-id (:id profile) :team-id (:default-team-id profile)
              :project-id (:default-project-id profile)}
        job (atom nil)]
    (mark :profile (:id profile))
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit (fn [cfg event]
                      (real-audit-submit cfg event)
                      (th/db-update! :job {:status "aborted"} {:id @job}))]
      (reset! job (submit :purge-project (profile-params path :project)))
      (t/is (= "aborted" (:status (execute @job))))
      (t/is (empty? (th/db-query :job-event {:job-id @job :kind "end"})))
      (t/is (nil? (:default-project-id
                   (th/db-get :profile {:id (:id profile)} {::db/remove-deleted false}))))
      (t/is (nil? (th/db-get :project {:id (:project-id path)})))
      (t/is (= 1 (count (th/db-query :audit-log {:name "hard-delete-objects"})))))))

(t/deftest profile-root-waiting-keeps-its-own-defaults
  (let [profile (th/create-profile* 1)
        path {:profile-id (:id profile) :team-id (:default-team-id profile)
              :project-id (:default-project-id profile)}
        defaults (select-keys profile [:default-team-id :default-project-id])]
    (th/create-file* 1 {:profile-id (:id profile) :project-id (:project-id path)})
    (mark :profile (:id profile))
    (t/is (waiting? (execute (submit :purge-team (profile-params path :team)))))
    (t/is (waiting? (execute (:id (get-new-job :project (:project-id path))))))
    (t/is (= defaults (select-keys (th/db-get :profile {:id (:id profile)} {::db/remove-deleted false})
                                   [:default-team-id :default-project-id])))))

(t/deftest profile-root-team-abort-keeps-default-removal-and-delete
  (let [profile (th/create-profile* 1)
        path {:profile-id (:id profile) :team-id (:default-team-id profile)
              :project-id (:default-project-id profile)}
        job (atom nil)]
    (mark :profile (:id profile))
    (t/is (= {:deleted true} (:result (execute (submit :purge-project (profile-params path :project))))))
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit (fn [cfg event]
                      (real-audit-submit cfg event)
                      (th/db-update! :job {:status "aborted"} {:id @job}))]
      (reset! job (submit :purge-team (profile-params path :team)))
      (t/is (= "aborted" (:status (execute @job))))
      (t/is (empty? (th/db-query :job-event {:job-id @job :kind "end"})))
      (t/is (nil? (:default-team-id
                   (th/db-get :profile {:id (:id profile)} {::db/remove-deleted false}))))
      (t/is (nil? (th/db-get :team {:id (:team-id path)})))
      (t/is (= 1 (count (th/db-query :audit-log {:name "hard-delete-objects"})))))))

(t/deftest profile-root-restored-is-not-authorized
  (let [profile (th/create-profile* 1)
        path {:profile-id (:id profile) :team-id (:default-team-id profile)
              :project-id (:default-project-id profile)}]
    (mark :profile (:id profile))
    (th/db-update! :profile {:deleted-at nil} {:id (:id profile)})
    (t/is (= {:deleted false} (:result (execute (submit :purge-team (profile-params path :team))))))
    (t/is (some? (th/db-get :project {:id (:project-id path)})))))

(t/deftest profile-root-team-with-fonts-submits-font-jobs
  (let [profile (th/create-profile* 1)
        team (th/create-team* 2 {:profile-id (:id profile)})
        path {:profile-id (:id profile) :team-id (:id team) :project-id (:default-project-id team)}
        font-id (uuid/next)]
    (th/db-force-delete :project {:id (:project-id path)})
    (th/db-insert! :team-font-variant {:id font-id :team-id (:team-id path) :font-id (uuid/next)
                                       :font-family "Fixture" :font-weight 400 :font-style "normal"})
    (mark :profile (:id profile))
    (t/is (waiting? (execute (submit :purge-team (profile-params path :team)))))
    (let [row (first (th/db-exec! ["SELECT params FROM job WHERE name = 'purge-team-font'"]))
          job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-team-font)]
      (t/is (= (assoc (profile-params path :team) :font-variant-id font-id)
               (jobs/decode-params job-def (db/decode-json-pgobject (:params row))))))))

(t/deftest project-lease-loss-preserves-child-writes-and-recovers-the-same-row
  (let [{:keys [profile-id project-id file-id] :as path} (make-branch)
        input    (params path :project :project)
        schedule purge/schedule-children]
    (th/create-file* 2 {:profile-id profile-id :project-id project-id})
    (th/create-file* 3 {:profile-id profile-id :project-id project-id})
    (mark :project project-id)
    (let [id (submit :purge-project input)]
      (with-redefs [purge/schedule-children
                    (fn [cfg parent child params]
                      (schedule cfg parent child params)
                      (t/is (empty? (th/db-query :job {:name "purge-file"})))
                      (t/is (nil? (jobs/claim th/*system* {:tenant (cf/get :tenant) :queue :maintenance})))
                      (th/db-exec! ["UPDATE job SET lease_until = clock_timestamp() - interval '1 second' WHERE id = ?" id]))]
        (t/is (= "running" (:status (execute id)))))
      (t/is (= 3 (count (th/db-query :job {:name "purge-file"}))))
      (jobs/reconcile-expired th/*system* (cf/get :tenant))
      (let [parent (resume id)]
        (t/is (= id (:id parent)))
        (t/is (waiting? parent))
        (t/is (= 2 (:attempt-no parent))))
      (t/is (= 3 (count (th/db-query :job {:name "purge-file"}))))
      (t/is (some? (get-new-job :file file-id))))))

(t/deftest restored-team-completes-the-waiting-job-without-deleting
  (let [{:keys [team-id project-id] :as path} (make-branch)
        input (params path :team :team)]
    (mark :team team-id)
    (let [id (submit :purge-team input)]
      (t/is (waiting? (execute id)))
      (th/db-update! :team {:deleted-at nil} {:id team-id})
      (t/is (= {:deleted false} (:result (resume id))))
      (t/is (= {:deleted false} (:result (execute (:id (get-new-job :project project-id))))))
      (t/is (some? (th/db-get :team {:id team-id})))
      (t/is (some? (th/db-get :project {:id project-id}))))))

(defn- create-font
  [team-id]
  (let [id (uuid/next)]
    (th/db-insert! :team-font-variant {:id id :team-id team-id :font-id (uuid/next)
                                       :font-family "Fixture" :font-weight 400 :font-style "normal"})
    id))

(defn- get-new-child-jobs
  []
  (th/db-exec! ["SELECT id, name, params FROM job WHERE status = 'new'
                  AND name IN ('purge-project', 'purge-team-font')"]))

(t/deftest reason-team-lost-attempt-preserves-both-child-families
  (let [profile  (th/create-profile* 1)
        team-id  (:id (th/create-team* 1 {:profile-id (:id profile)}))
        _        (create-font team-id)
        input    (params {:team-id team-id} :team :team)
        schedule purge/schedule-children]
    (mark :team team-id)
    (let [id (submit :purge-team input)]
      (with-redefs [purge/schedule-children
                    (fn [cfg parent child params]
                      (let [result (schedule cfg parent child params)]
                        (t/is (empty? (get-new-child-jobs)))
                        (th/db-exec! ["UPDATE job SET lease_until = clock_timestamp() WHERE id = ?" id])
                        result))]
        (t/is (= "running" (:status (execute id)))))
      (let [children (get-new-child-jobs)]
        (t/is (= {"purge-project" 1 "purge-team-font" 1} (frequencies (map :name children))))
        (jobs/reconcile-expired th/*system* (cf/get :tenant))
        (let [row (resume id)]
          (t/is (= [id 2] ((juxt :id :attempt-no) row)))
          (t/is (waiting? row)))
        (t/is (= (set (map :id children)) (set (map :id (get-new-child-jobs)))))))))

(t/deftest reason-team-locked-font-does-not-prevent-project-admission
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))
        font-id (create-font team-id)
        input (params {:team-id team-id} :team :team)]
    (mark :team team-id)
    (let [job (submit :purge-team input)]
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/exec-one! cfg ["SELECT id FROM team_font_variant WHERE id = ? FOR UPDATE" font-id])
                    (t/is (waiting? (execute job)))
                    (t/is (= #{"purge-project" "purge-team-font"}
                             (into #{} (map :name) (get-new-child-jobs))))
                    (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false}))))))))

(t/deftest reason-team-schedules-all-projects-and-fonts-in-one-pass
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 1 {:profile-id (:id profile)})
        team-id (:id team)
        projects (into [(:default-project-id team)]
                       (map #(:id (th/create-project* % {:profile-id (:id profile) :team-id team-id})))
                       (range 1 10))
        fonts (mapv (fn [_] (create-font team-id)) (range 10))
        input (params {:team-id team-id} :team :team)]
    (mark :team team-id)
    (let [id       (submit :purge-team input)
          parent   (execute id)
          children (into #{} (map :id) (get-new-child-jobs))]
      (t/is (waiting? parent))
      (t/is (= 20 (count children)))
      (t/is (every? #(get-new-job :project %) projects))
      (t/is (every? #(get-new-job :team-font-variant %) fonts))
      (dotimes [n (inc (:max-retries parent))]
        (let [attempt (resume id)]
          (t/is (waiting? attempt))
          (t/is (= (+ n 2) (:attempt-no attempt)))
          (t/is (= (:params parent) (:params attempt)))))
      (t/is (= children (into #{} (map :id) (get-new-child-jobs)))))))

(t/deftest reason-team-does-not-treat-locked-font-as-absent
  (let [team-id (make-empty-team)
        font-id (create-font team-id)
        input (params {:team-id team-id} :team :team)]
    (mark :team team-id)
    (let [job (submit :purge-team input)]
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/exec-one! cfg ["SELECT id FROM team_font_variant WHERE id = ? FOR UPDATE" font-id])
                    (t/is (waiting? (execute job)))
                    (t/is (= ["purge-team-font"] (mapv :name (get-new-child-jobs)))))))))

(t/deftest moved-projects-waiting-job-keeps-the-old-path-until-it-completes
  (let [{:keys [profile-id team-id project-id file-id] :as path} (make-branch)
        new-team (:id (th/create-team* 2 {:profile-id profile-id}))
        input-a  (params path :team :team)
        input-b  (params {:team-id new-team} :team :team)]
    (mark :team team-id)
    (t/is (waiting? (execute (submit :purge-team input-a))))
    (let [old-project (:id (get-new-job :project project-id))
          old-attempt (execute old-project)
          old-file    (:id (get-new-job :file file-id))]
      (t/is (waiting? old-attempt))
      (th/db-update! :project {:team-id new-team} {:id project-id})
      (t/is (nil? (:deleted-at (th/db-get :project {:id project-id}))))
      (mark :team new-team)
      (let [team-job (submit :purge-team input-b)]
        (t/is (waiting? (execute team-job)))
        (t/is (nil? (get-new-job :project project-id)))
        (t/is (= (:params old-attempt) (:params (jobs/get-job th/*system* old-project))))
        (t/is (= {:deleted false} (:result (resume old-project))))
        (t/is (= {:deleted false} (:result (execute old-file))))
        (t/is (some? (th/db-get :file {:id file-id})))
        (t/is (waiting? (resume team-job)))
        (let [project (:id (get-new-job :project project-id))]
          (t/is (not= old-project project))
          (t/is (waiting? (execute project)))
          (t/is (= {:deleted true} (:result (execute (:id (get-new-job :file file-id))))))
          (t/is (= {:deleted true} (:result (resume project)))))))))

(t/deftest a-waiting-team-pass-and-a-child-attempt-can-contend-without-double-deleting
  (let [profile   (th/create-profile* 1)
        team      (th/create-team* 1 {:profile-id (:id profile)})
        team-id   (:id team)
        project   (:default-project-id team)
        input     (params {:team-id team-id} :team :team)
        held      (promise)
        release   (promise)
        schedule  purge/schedule-children]
    (mark :team team-id)
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit real-audit-submit]
      (let [parent (submit :purge-team input)]
        (t/is (waiting? (execute parent)))
        (let [child (:id (get-new-job :project project))]
          (with-redefs [purge/schedule-children
                        (fn [cfg parent child params]
                          (when (= :project child)
                            (deliver held true)
                            (when-not (= true (deref release 10000 ::timeout))
                              (throw (ex-info "Team lock release timed out" {}))))
                          (schedule cfg parent child params))]
            (let [worker (future (resume parent))]
              (try
                (t/is (= true (deref held 10000 ::timeout)))
                (let [blocked (execute child)]
                  (t/is (= "retry" (:status blocked)))
                  (t/is (= 1 (:retry-num blocked))))
                (finally (deliver release true)))
              (t/is (waiting? (deref worker 10000 ::timeout)))))
          (t/is (= {:deleted true} (:result (resume child))))
          (t/is (= {:deleted true} (:result (resume parent))))
          (let [events (map #(db/decode-transit-pgobject (:props %))
                            (th/db-query :audit-log {:name "hard-delete-objects"}))]
            (t/is (= [[project]] (keep #(get-in % [:objects :project-ids]) events)))
            (t/is (= [[team-id]] (keep #(get-in % [:objects :team-ids]) events)))))))))
