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
   [app.features.profile-purge :as profile-purge]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.tasks.purge-queue :as queue]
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
  (th/db-update! object {:deleted-at (ct/in-past "1h")} {:id id}))

(defn- submit
  [job params]
  (jobs/submit th/*system* {::jobs/name job ::jobs/queue :cron
                            ::jobs/replay-safe true ::jobs/params params}))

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

(defn- get-new-job
  [object id]
  (th/db-get :job {:name (str "purge-" (name object))
                   :status "new" :label (str (name object) ":" id)}))

(t/deftest project-enqueues-file-and-retains-the-same-job
  (let [{:keys [project-id file-id] :as path} (make-branch)
        input (params path :project :project)]
    (mark :project project-id)
    (with-redefs [cf/flags (flags)]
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
        (t/is (= [(:id child)] (mapv :id (th/db-query :job {:name "purge-file"}))))))))

(t/deftest unregistered-expired-project-authorizes-all-current-files
  (let [{:keys [profile-id project-id file-id] :as path} (make-branch)
        future-id                                        (:id (th/create-file* 2 {:profile-id profile-id :project-id project-id}))
        expired-id                                       (:id (th/create-file* 3 {:profile-id profile-id :project-id project-id}))
        future                                           (ct/truncate (ct/in-future "24h") :micros)
        input                                            (params path :project :project)]
    (th/db-update! :project {:deleted-at (ct/in-past "1h")} {:id project-id})
    (th/db-update! :file {:deleted-at future} {:id future-id})
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id expired-id})
    (with-redefs [cf/flags (flags)]
      (let [id (submit :purge-project input)]
        (t/is (waiting? (execute id)))
        (t/is (nil? (:deleted-at (th/db-get :file {:id file-id} {::db/remove-deleted false}))))
        (t/is (= future (:deleted-at (th/db-get :file {:id future-id} {::db/remove-deleted false}))))
        (doseq [file [file-id future-id expired-id]]
          (t/is (= {:deleted true} (:result (execute (:id (get-new-job :file file))))))
          (t/is (nil? (th/db-get :file {:id file} {::db/remove-deleted false}))))
        (t/is (= {:deleted true} (:result (resume id))))))))

(t/deftest team-enqueues-project-with-team-reason
  (let [{:keys [team-id project-id] :as path} (make-branch)
        input (params path :team :team)]
    (mark :team team-id)
    (with-redefs [cf/flags (flags)]
      (t/is (waiting? (execute (submit :purge-team input))))
      (let [rows (th/db-exec! ["SELECT params FROM job WHERE name = 'purge-project'"])
            job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-project)
            children (map #(jobs/decode-params job-def (db/decode-json-pgobject (:params %))) rows)]
        (t/is (some #{(assoc input :project-id project-id)} children)))
      (t/is (empty? (th/db-exec! ["SELECT id FROM job WHERE name = 'purge-team-font-variant'"]))))))

(t/deftest unregistered-expired-team-authorizes-future-project-and-font
  (let [{:keys [team-id project-id] :as path} (make-branch)
        font-id (uuid/next)
        input (params path :team :team)]
    (th/db-insert! :team-font-variant {:id font-id :team-id team-id :font-id (uuid/next)
                                       :font-family "Fixture" :font-weight 400 :font-style "normal"
                                       :deleted-at (ct/in-future "24h")})
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :project {:deleted-at (ct/in-future "24h")} {:id project-id})
    (with-redefs [cf/flags (flags)]
      (t/is (waiting? (execute (submit :purge-team input))))
      (t/is (waiting? (execute (:id (get-new-job :project project-id)))))
      (t/is (= {:deleted true} (:result (execute (:id (get-new-job :team-font-variant font-id))))))
      (t/is (nil? (th/db-get :team-font-variant {:id font-id} {::db/remove-deleted false}))))))

(t/deftest expired-team-authorizes-future-project
  (let [{:keys [team-id project-id] :as path} (make-branch)
        input (params path :team :project)]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :project {:deleted-at (ct/in-future "24h")} {:id project-id})
    (with-redefs [cf/flags (flags)]
      (t/is (waiting? (execute (submit :purge-project input)))))))

(t/deftest expired-team-schedules-its-children
  (let [{:keys [team-id] :as path} (make-branch)]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (with-redefs [cf/flags (flags)]
      (t/is (waiting? (execute (submit :purge-team (params path :team :team))))))))

(t/deftest expired-project-authorizes-future-file
  (let [{:keys [project-id file-id] :as path} (make-branch)
        input (assoc (params path :project :project) :file-id file-id)]
    (th/db-update! :project {:deleted-at (ct/in-past "1h")} {:id project-id})
    (th/db-update! :file {:deleted-at (ct/in-future "24h")} {:id file-id})
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted true} (:result (execute (submit :purge-file input)))))
      (t/is (nil? (th/db-get :file {:id file-id} {::db/remove-deleted false}))))))

(t/deftest expired-team-still-defers-project-referenced-by-another-profile
  (let [{:keys [team-id project-id file-id] :as path} (make-branch)
        other                                       (:id (th/create-profile* 2))]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :profile {:default-project-id project-id} {:id other})
    (with-redefs [cf/flags (flags)]
      (let [{:keys [status error]} (execute (submit :purge-project (params path :team :project)))]
        (t/is (= "retry" status))
        (t/is (= :project-purge-blocked (:code error)))
        (t/is (some? (th/db-get :project {:id project-id} {::db/remove-deleted false})))
        (t/is (nil? (get-new-job :file file-id)))))))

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
    (with-redefs [cf/flags (flags)]
      (t/is (waiting? (execute (submit :purge-project (params path :project :project)))))
      (t/is (some? (th/db-get :project {:id project-id} {::db/remove-deleted false}))))))

(t/deftest profile-reference-blocks-project-for-each-reason
  (let [{:keys [team-id project-id]} (make-branch)
        root {:type :team :id team-id}
        other (:id (th/create-profile* 2))]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :project {:deleted-at (ct/in-future "24h")} {:id project-id})
    (th/db-update! :profile {:default-project-id project-id} {:id other})
    (db/tx-run! th/*system*
                (fn [cfg]
                  (t/is (not (contains? (profile-purge/get-unblocked-ids cfg :project [project-id]) project-id)))
                  (t/is (not (contains? (profile-purge/get-unblocked-ids cfg :project [project-id]
                                                                         (assoc root :id (uuid/next)))
                                        project-id)))
                  (t/is (not (contains? (profile-purge/get-unblocked-ids cfg :project [project-id] root)
                                        project-id)))))))

(t/deftest expired-profile-does-not-authorize-a-shared-team
  (let [{:keys [profile-id team-id] :as path} (make-branch)
        other (:id (th/create-profile* 2))]
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id profile-id})
    (th/db-insert! :team-profile-rel {:profile-id other :team-id team-id})
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false} (:result (execute (submit :purge-team (params path :profile :team))))))
      (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false}))))))

(t/deftest restored-root-completes-the-waiting-job-without-deleting
  (let [{:keys [project-id file-id] :as path} (make-branch)
        input (params path :project :project)]
    (mark :project project-id)
    (with-redefs [cf/flags (flags)]
      (let [id (submit :purge-project input)]
        (t/is (waiting? (execute id)))
        (th/db-update! :project {:deleted-at nil} {:id project-id})
        (t/is (= {:deleted false} (:result (resume id))))
        (t/is (= {:deleted false} (:result (execute (:id (get-new-job :file file-id))))))
        (t/is (some? (th/db-get :project {:id project-id})))
        (t/is (some? (th/db-get :file {:id file-id})))))))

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

(t/deftest final-project-delete-and-duplicate-is-a-noop
  (let [{:keys [project-id file-id] :as path} (make-branch)
        input (params path :project :project)]
    (mark :project project-id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted true} (:result (execute (submit :purge-file (assoc input :file-id file-id))))))
      (t/is (= {:deleted true} (:result (execute (submit :purge-project input)))))
      (t/is (= {:deleted false} (:result (execute (submit :purge-project input)))))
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
      (t/is (waiting? (execute (submit :purge-team input))))
      (t/is (some? (th/db-get :team-font-variant {:id font-id})))
      (let [row (first (th/db-exec! ["SELECT params FROM job WHERE name = 'purge-team-font-variant'"]))
            job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-team-font-variant)]
        (t/is (= (assoc input :font-variant-id font-id)
                 (jobs/decode-params job-def (db/decode-json-pgobject (:params row)))))))))

(t/deftest moved-project-is-not-authorized-by-old-team
  (let [{:keys [team-id project-id] :as path} (make-branch)
        other (th/create-profile* 2)
        input (params path :team :project)]
    (mark :team team-id)
    (th/db-update! :project {:team-id (:default-team-id other)} {:id project-id})
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false} (:result (execute (submit :purge-project input)))))
      (t/is (some? (th/db-get :project {:id project-id} {::db/remove-deleted false}))))))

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

(t/deftest team-reason-project-admits-file
  (let [{:keys [team-id file-id] :as path} (make-branch)
        input (params path :team :project)]
    (mark :team team-id)
    (with-redefs [cf/flags (flags)]
      (t/is (waiting? (execute (submit :purge-project input))))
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
      (t/is (nil? (th/db-get :team {:id team-id} {::db/remove-deleted false}))))))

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
      (t/is (waiting? (execute (submit :purge-team (params path :profile :team)))))
      (t/is (waiting? (execute (:id (get-new-job :project project-id)))))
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
      (t/is (some? (th/db-get :profile {:id profile-id} {::db/remove-deleted false}))))))

(t/deftest profile-root-preserves-defaults-while-children-remain
  (let [{:keys [profile-id team-id project-id file-id] :as path} (make-branch)]
    (mark :profile profile-id)
    (with-redefs [cf/flags (conj (flags) :profile-purge-jobs)]
      (t/is (waiting? (execute (submit :purge-team (profile-params path :team)))))
      (t/is (waiting? (execute (:id (get-new-job :project project-id)))))
      (let [profile (th/db-get :profile {:id profile-id} {::db/remove-deleted false})]
        (t/is (not= team-id (:default-team-id profile)))
        (t/is (not= project-id (:default-project-id profile))))
      (t/is (some? (th/db-get :file {:id file-id})))
      (t/is (= 1 (count (th/db-exec! ["SELECT id FROM job WHERE name = 'purge-file'"])))))))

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
      (t/is (waiting? (execute (submit :purge-team (profile-params path :team)))))
      (t/is (waiting? (execute (:id (get-new-job :project (:project-id path))))))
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

(t/deftest profile-root-restored-is-not-authorized
  (let [profile (th/create-profile* 1)
        path {:profile-id (:id profile) :team-id (:default-team-id profile)
              :project-id (:default-project-id profile)}]
    (mark :profile (:id profile))
    (with-redefs [cf/flags (conj (flags) :profile-purge-jobs)]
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
      (t/is (waiting? (execute (submit :purge-team (profile-params path :team)))))
      (let [row (first (th/db-exec! ["SELECT params FROM job WHERE name = 'purge-team-font-variant'"]))
            job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-team-font-variant)]
        (t/is (= (assoc (profile-params path :team) :font-variant-id font-id)
                 (jobs/decode-params job-def (db/decode-json-pgobject (:params row)))))))))

(t/deftest project-lease-loss-rolls-back-child-writes-and-recovers-the-same-row
  (let [{:keys [profile-id project-id file-id] :as path} (make-branch)
        input    (params path :project :project)
        schedule queue/schedule-reason-children]
    (th/create-file* 2 {:profile-id profile-id :project-id project-id})
    (th/create-file* 3 {:profile-id profile-id :project-id project-id})
    (mark :project project-id)
    (let [id (submit :purge-project input)]
      (with-redefs [queue/schedule-reason-children
                    (fn [cfg parent child params]
                      (schedule cfg parent child params)
                      (t/is (empty? (th/db-query :job {:name "purge-file"})))
                      (t/is (nil? (jobs/claim th/*system* {:tenant (cf/get :tenant) :queue :cron})))
                      (th/db-exec! ["UPDATE job SET lease_until = clock_timestamp() - interval '1 second' WHERE id = ?" id]))]
        (t/is (= "interrupted" (:status (execute id)))))
      (t/is (empty? (th/db-query :job {:name "purge-file"})))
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
                  AND name IN ('purge-project', 'purge-team-font-variant')"]))

(t/deftest reason-team-lost-attempt-rolls-back-both-child-families
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))
        _ (create-font team-id)
        input (params {:team-id team-id} :team :team)
        write jobs/reschedule-with-write]
    (mark :team team-id)
    (with-redefs [jobs/reschedule-with-write
                  (fn [cfg id delay]
                    (th/db-exec! ["UPDATE job SET lease_until = clock_timestamp() - interval '1 second' WHERE id = ?" id])
                    (write cfg id delay))]
      (t/is (= "interrupted" (:status (execute (submit :purge-team input)))))
      (t/is (empty? (get-new-child-jobs))))))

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
                      (t/is (waiting? (execute job)))
                      (t/is (= #{"purge-project" "purge-team-font-variant"}
                               (into #{} (map :name) (get-new-child-jobs))))
                      (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false})))))))))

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
    (with-redefs [cf/flags (flags)]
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
        (t/is (= children (into #{} (map :id) (get-new-child-jobs))))))))

(t/deftest reason-team-does-not-treat-locked-font-as-absent
  (let [team-id (make-empty-team)
        font-id (create-font team-id)
        input (params {:team-id team-id} :team :team)]
    (mark :team team-id)
    (with-redefs [cf/flags (flags)]
      (let [job (submit :purge-team input)]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (db/exec-one! cfg ["SELECT id FROM team_font_variant WHERE id = ? FOR UPDATE" font-id])
                      (t/is (waiting? (execute job)))
                      (t/is (= ["purge-team-font-variant"] (mapv :name (get-new-child-jobs))))))))))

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
        schedule  queue/schedule-reason-children]
    (mark :team team-id)
    (th/with-audit-config (conj (flags) :nexus)
      [audit/submit real-audit-submit]
      (let [parent (submit :purge-team input)]
        (t/is (waiting? (execute parent)))
        (let [child (:id (get-new-job :project project))]
          (with-redefs [queue/schedule-reason-children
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
