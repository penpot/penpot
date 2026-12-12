;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.root-only-default-purge-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-model :as model]
   [app.features.deletion-order :as orders]
   [app.features.profile-purge :as profile-purge]
   [app.jobs :as jobs]
   [app.main :as main]
   [app.tasks.purge-continuation :as continuation]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- mark [object id]
  (db/tx-run! th/*system*
              (fn [cfg]
                (db/update! cfg object {:deleted-at (ct/in-past "1h")} {:id id})
                (model/record cfg object id))))

(defn- execute [name]
  (let [row (first (th/db-query :job {:name name :status "new"}))]
    (t/is (some? row))
    (:result (#'runner/execute-job th/*system* row))))

(defn- resume [object id]
  (th/db-exec! ["UPDATE purge_continuation SET next_attempt_at = clock_timestamp() - interval '1 second'
                 WHERE object_type = ? AND object_id = ?" (name object) id])
  ;; Discovery and continuation share a durable fairness queue. Run any
  ;; earlier discovery turns rather than bypassing them in the test.
  (loop [remaining 4]
    (let [turn (:object-type (db/exec-one! th/*system* ["SELECT object_type FROM purge_discovery_cursor
                                                          WHERE waiting_at IS NOT NULL
                                                            AND heartbeat_at > clock_timestamp() - interval '5 minutes'
                                                          ORDER BY waiting_at, object_type LIMIT 1"]))]
      (when (and (pos? remaining) turn (not= turn "continuation"))
        (th/run-task! (keyword (str turn "-purge-scheduler")) {})
        (recur (dec remaining)))))
  (t/is (pos? (:admitted (continuation/run-pass th/*system*)))))

(defn- branch []
  (let [profile (th/create-profile* 1)
        team (th/create-team* 1 {:profile-id (:id profile)})
        project (th/create-project* 1 {:profile-id (:id profile) :team-id (:id team)})
        file (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})]
    {:profile (:id profile) :team (:id team) :project (:id project) :file (:id file)}))

(t/deftest cron-is-always-enabled
  (with-redefs [cf/flags #{}]
    (let [entries (set (map :job (main/worker-cron-entries)))]
      (t/is (every? entries [:file-purge-scheduler :project-purge-scheduler
                             :team-purge-scheduler :profile-purge-scheduler :purge-continuation])))))

(t/deftest file-root-without-flags
  (let [{:keys [file]} (branch)]
    (mark :file file)
    (with-redefs [cf/flags #{}]
      (t/is (= {:admitted 1} (th/run-task! :file-purge-scheduler {})))
      (t/is (= {:deleted true} (execute "purge-file")))
      (t/is (nil? (th/db-get :file {:id file} {::db/remove-deleted false}))))))

(t/deftest project-root-without-flags
  (let [{:keys [project file]} (branch)]
    (mark :project project)
    (with-redefs [cf/flags #{}]
      (t/is (= {:admitted 1} (th/run-task! :project-purge-scheduler {})))
      (t/is (:waiting (execute "purge-project")))
      (t/is (= {:deleted true} (execute "purge-file")))
      (resume :project project)
      (t/is (= {:deleted true} (execute "purge-project")))
      (t/is (nil? (th/db-get :file {:id file} {::db/remove-deleted false}))))))

(t/deftest team-root-with-font-without-flags
  (let [{:keys [team project]} (branch)
        font (uuid/next)]
    (doseq [{:keys [id]} (th/db-exec! ["SELECT id FROM project WHERE team_id = ? AND id <> ?" team project])]
      (th/db-force-delete :project {:id id}))
    (th/db-insert! :team-font-variant {:id font :team-id team :font-id (uuid/next)
                                       :font-family "Fixture" :font-weight 400 :font-style "normal"})
    (mark :team team)
    (with-redefs [cf/flags #{}]
      (t/is (= {:admitted 1} (th/run-task! :team-purge-scheduler {})))
      (t/is (:waiting (execute "purge-team")))
      (t/is (= {:deleted true} (execute "purge-team-font-variant")))
      (t/is (:waiting (execute "purge-project")))
      (t/is (= {:deleted true} (execute "purge-file")))
      (resume :project project)
      (t/is (= {:deleted true} (execute "purge-project")))
      (resume :team team)
      (t/is (= {:deleted true} (execute "purge-team")))
      (t/is (nil? (th/db-get :team-font-variant {:id font} {::db/remove-deleted false}))))))

(t/deftest profile-root-without-flags
  (let [{:keys [id default-team-id]} (th/create-profile* 1)
        active (th/create-job* :export-binfile {:profile-id id})]
    (mark :profile id)
    (with-redefs [cf/flags #{}]
      (t/is (= {:admitted 1} (th/run-task! :profile-purge-scheduler {})))
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (db/tx-run! th/*system*
                                 #(profile-purge/check-job-admission (::db/conn %) id))))
      (t/is (:waiting (execute "purge-profile")))
      (t/is (:waiting (execute "purge-team")))
      (t/is (= {:deleted true} (execute "purge-project")))
      (resume :team default-team-id)
      (t/is (= {:deleted true} (execute "purge-team")))
      (resume :profile id)
      (t/is (= {:deleted true} (execute "purge-profile")))
      (t/is (nil? (:profile-id (jobs/get-job th/*system* active)))))))

(t/deftest legacy-generation-discovery-works-without-flags
  (let [{:keys [project]} (branch)
        generation (uuid/next)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/update! cfg :project {:deleted-at (ct/in-past "1h")} {:id project})
                  (orders/record-order cfg :project project {:generation generation :root-type :project :root-id project})
                  (orders/record-propagation cfg :project project generation)))
    (with-redefs [cf/flags #{}]
      (t/is (= {:admitted 1} (th/run-task! :project-purge-scheduler {})))
      (t/is (= 1 (count (th/db-query :job {:name "purge-project"})))))))

(t/deftest active-legacy-job-defers-root-discovery
  (let [{:keys [file]} (branch)]
    (mark :file file)
    (with-redefs [cf/flags #{}]
      (jobs/submit th/*system* {::jobs/name :purge-file ::jobs/queue :purge
                                ::jobs/params {:file-id file :generation (uuid/next)}})
      (t/is (= {:admitted 0} (th/run-task! :file-purge-scheduler {})))
      (t/is (= 1 (count (th/db-query :job {:name "purge-file" :status "new"})))))))

(t/deftest locked-root-is-deferred-without-flags
  (let [{:keys [project]} (branch)
        locked (promise)
        release (promise)]
    (mark :project project)
    (let [holder (future
                   (db/tx-run! th/*system*
                               (fn [cfg]
                                 (db/exec-one! cfg ["SELECT id FROM project WHERE id = ? FOR UPDATE" project])
                                 (deliver locked true)
                                 @release)))]
      (try
        (t/is (= true (deref locked 10000 ::timeout)))
        (with-redefs [cf/flags #{}]
          (t/is (= {:admitted 0} (th/run-task! :project-purge-scheduler {}))))
        (finally
          (deliver release true)
          @holder)))
    (with-redefs [cf/flags #{}]
      (t/is (= {:admitted 1} (th/run-task! :project-purge-scheduler {}))))))

(defn- mark-legacy [object id propagated]
  (let [generation (uuid/next)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/update! cfg object {:deleted-at (ct/in-past "1h")} {:id id})
                  (orders/record-order cfg object id {:root-type object :root-id id :generation generation})
                  (when propagated
                    (orders/record-propagation cfg object id generation))))
    generation))

(defn- submit-legacy [object id generation]
  (jobs/submit th/*system* {::jobs/name (keyword (str "purge-" (name object)))
                            ::jobs/queue :purge
                            ::jobs/params {(keyword (str (name object) "-id")) id
                                           :generation generation}}))

(t/deftest queued-legacy-file-survives-flag-switch
  (let [{:keys [file]} (branch)
        generation (mark-legacy :file file true)]
    (submit-legacy :file file generation)
    (with-redefs [cf/flags #{}]
      (t/is (= {:deleted true} (execute "purge-file")))
      (t/is (nil? (th/db-get :file {:id file} {::db/remove-deleted false}))))))

(t/deftest queued-legacy-project-survives-flag-switch
  (let [{:keys [project file]} (branch)
        generation (mark-legacy :project project true)]
    (submit-legacy :project project generation)
    (with-redefs [cf/flags #{}]
      (t/is (:waiting (execute "purge-project")))
      (t/is (= {:deleted true} (execute "purge-file")))
      (resume :project project)
      (t/is (= {:deleted true} (execute "purge-project")))
      (t/is (nil? (th/db-get :file {:id file} {::db/remove-deleted false}))))))

(t/deftest queued-legacy-team-with-font-survives-flag-switch
  (let [{:keys [team project]} (branch)
        font (uuid/next)
        generation (mark-legacy :team team true)]
    (doseq [{:keys [id]} (th/db-exec! ["SELECT id FROM project WHERE team_id = ? AND id <> ?" team project])]
      (th/db-force-delete :project {:id id}))
    (th/db-insert! :team-font-variant {:id font :team-id team :font-id (uuid/next)
                                       :font-family "Fixture" :font-weight 400 :font-style "normal"})
    (submit-legacy :team team generation)
    (with-redefs [cf/flags #{}]
      (t/is (:waiting (execute "purge-team")))
      (t/is (= {:deleted true} (execute "purge-team-font-variant")))
      (t/is (:waiting (execute "purge-project")))
      (t/is (= {:deleted true} (execute "purge-file")))
      (resume :project project)
      (t/is (= {:deleted true} (execute "purge-project")))
      (resume :team team)
      (t/is (= {:deleted true} (execute "purge-team")))
      (t/is (nil? (th/db-get :team-font-variant {:id font} {::db/remove-deleted false}))))))

(t/deftest queued-legacy-profile-handoff-survives-flag-switch
  (let [{:keys [id default-team-id]} (th/create-profile* 1)
        generation (mark-legacy :profile id false)]
    (submit-legacy :profile id generation)
    (with-redefs [cf/flags #{}]
      (t/is (= {:deleted true} (execute "purge-profile")))
      (t/is (= generation (:generation (th/db-get :profile-purge-target {:team-id default-team-id}))))
      (t/is (= {:admitted 1} (th/run-task! :team-purge-scheduler {})))
      (t/is (:waiting (execute "purge-team")))
      (t/is (= {:deleted true} (execute "purge-project")))
      (resume :team default-team-id)
      (t/is (= {:deleted true} (execute "purge-team")))
      (t/is (nil? (th/db-get :team {:id default-team-id} {::db/remove-deleted false}))))))

(t/deftest stale-legacy-generation-is-not-authority
  (let [{:keys [project file]} (branch)
        generation (mark-legacy :project project true)]
    (submit-legacy :project project generation)
    (mark-legacy :project project true)
    (with-redefs [cf/flags #{}]
      (t/is (= {:deleted false} (execute "purge-project")))
      (t/is (some? (th/db-get :file {:id file} {::db/remove-deleted false})))
      (t/is (empty? (th/db-query :job {:name "purge-file"}))))))

(t/deftest legacy-file-job-cannot-delete-a-root-only-replacement
  (let [{:keys [file]} (branch)
        generation (mark-legacy :file file true)]
    (submit-legacy :file file generation)
    (mark :file file)
    (with-redefs [cf/flags #{}]
      (t/is (= {:deleted false} (execute "purge-file")))
      (t/is (some? (th/db-get :file {:id file} {::db/remove-deleted false})))
      (t/is (model/registered? th/*system* :file file)))))

(t/deftest legacy-team-job-cannot-delete-a-root-only-replacement
  (let [{:keys [team project]} (branch)
        generation (mark-legacy :team team true)]
    (submit-legacy :team team generation)
    (mark :team team)
    (with-redefs [cf/flags #{}]
      (t/is (= {:deleted false} (execute "purge-team")))
      (t/is (some? (th/db-get :project {:id project} {::db/remove-deleted false})))
      (t/is (empty? (th/db-query :job {:name "purge-project"}))))))

(t/deftest root-only-profile-keeps-independent-legacy-team-order
  (let [{:keys [id default-team-id]} (th/create-profile* 1)
        generation (mark-legacy :team default-team-id true)]
    (mark :profile id)
    (with-redefs [cf/flags #{}]
      (t/is (= {:admitted 1} (th/run-task! :profile-purge-scheduler {})))
      (t/is (:waiting (execute "purge-profile")))
      (t/is (= generation (:generation (orders/get-deletion-order th/*system* :team default-team-id))))
      (t/is (nil? (th/db-get :profile-purge-target {:profile-id id :team-id default-team-id})))
      (t/is (:waiting (execute "purge-team")))
      (t/is (= {:deleted true} (execute "purge-project")))
      (resume :team default-team-id)
      (t/is (= {:deleted true} (execute "purge-team")))
      (resume :profile id)
      (t/is (= {:deleted true} (execute "purge-profile"))))))
