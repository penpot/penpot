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
   [app.features.profile-purge :as profile-purge]
   [app.jobs :as jobs]
   [app.main :as main]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- mark [object id]
  (th/db-update! object {:deleted-at (ct/in-past "1h")} {:id id}))

(defn- execute-next [name]
  (let [row (first (th/db-query :job {:name name :status "new"}))]
    (t/is (some? row))
    (th/execute-job th/*system* row)))

(defn- execute [name]
  (:result (execute-next name)))

(defn- resume [job]
  (t/is (= "retry" (:status job)))
  (t/is (zero? (:retry-num job)))
  (th/db-exec! ["UPDATE job SET scheduled_at = clock_timestamp() WHERE id = ?" (:id job)])
  (:result (th/execute-job th/*system* job)))

(defn- branch []
  (let [profile (th/create-profile* 1)
        team (th/create-team* 1 {:profile-id (:id profile)})
        project (th/create-project* 1 {:profile-id (:id profile) :team-id (:id team)})
        file (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})]
    {:profile (:id profile) :team (:id team) :project (:id project) :file (:id file)}))

(t/deftest cron-is-always-enabled
  (with-redefs [cf/flags #{}]
    (let [entries (set (map :job (main/worker-cron-entries)))]
      (t/is (every? entries [:purge-file-scheduler :purge-project-scheduler :purge-team-scheduler
                             :purge-profile-scheduler :purge-team-font-variant-scheduler])))))

(t/deftest file-root-without-flags
  (let [{:keys [file]} (branch)]
    (mark :file file)
    (with-redefs [cf/flags #{}]
      (t/is (= {:admitted 1} (th/run-task! :purge-file-scheduler {})))
      (t/is (= {:deleted true} (execute "purge-file")))
      (t/is (nil? (th/db-get :file {:id file} {::db/remove-deleted false}))))))

(t/deftest project-root-without-flags
  (let [{:keys [project file]} (branch)]
    (mark :project project)
    (with-redefs [cf/flags #{}]
      (t/is (= {:admitted 1} (th/run-task! :purge-project-scheduler {})))
      (let [job (execute-next "purge-project")]
        (t/is (= {:deleted true} (execute "purge-file")))
        (t/is (= {:deleted true} (resume job))))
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
      (t/is (= {:admitted 1} (th/run-task! :purge-team-scheduler {})))
      (let [team-job (execute-next "purge-team")]
        (t/is (= {:deleted true} (execute "purge-team-font-variant")))
        (let [project-job (execute-next "purge-project")]
          (t/is (= {:deleted true} (execute "purge-file")))
          (t/is (= {:deleted true} (resume project-job))))
        (t/is (= {:deleted true} (resume team-job))))
      (t/is (nil? (th/db-get :team-font-variant {:id font} {::db/remove-deleted false}))))))

(t/deftest profile-root-without-flags
  (let [{:keys [id]} (th/create-profile* 1)
        active (th/create-job* :export-binfile {:profile-id id})]
    (mark :profile id)
    (with-redefs [cf/flags #{}]
      (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler {})))
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (db/tx-run! th/*system*
                                 #(profile-purge/check-job-admission (::db/conn %) id))))
      (let [profile-job (execute-next "purge-profile")
            team-job    (execute-next "purge-team")]
        (t/is (= {:deleted true} (execute "purge-project")))
        (t/is (= {:deleted true} (resume team-job)))
        (t/is (= {:deleted true} (resume profile-job))))
      (t/is (nil? (:profile-id (jobs/get-job th/*system* active)))))))

(t/deftest marked-project-discovery-works-without-flags
  (let [{:keys [project]} (branch)]
    (mark :project project)
    (with-redefs [cf/flags #{}]
      (t/is (= {:admitted 1} (th/run-task! :purge-project-scheduler {})))
      (t/is (= 1 (count (th/db-query :job {:name "purge-project"})))))))

(t/deftest active-exclusive-job-defers-root-discovery
  (let [{:keys [file]} (branch)]
    (mark :file file)
    (with-redefs [cf/flags #{}]
      (jobs/submit th/*system* {::jobs/name :purge-file ::jobs/queue :purge
                                ::jobs/label (str "file:" file) ::jobs/skip-if-active true
                                ::jobs/params {:file-id file :legacy true}})
      (t/is (= {:admitted 0} (th/run-task! :purge-file-scheduler {})))
      (t/is (= 1 (count (th/db-query :job {:name "purge-file" :status "new"})))))))

(t/deftest locked-root-is-scheduled-but-execution-retries-without-flags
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
          (t/is (= {:admitted 1} (th/run-task! :purge-project-scheduler {})))
          (let [row (execute-next "purge-project")]
            (t/is (= "retry" (:status row)))
            (t/is (= 1 (:retry-num row)))))
        (finally
          (deliver release true)
          @holder)))
    (with-redefs [cf/flags #{}]
      (t/is (= {:admitted 0} (th/run-task! :purge-project-scheduler {}))))))

(defn- submit-legacy [object id]
  (jobs/submit th/*system* {::jobs/name (keyword (str "purge-" (name object)))
                            ::jobs/queue :purge
                            ::jobs/params {(keyword (str (name object) "-id")) id
                                           :legacy true}}))

(t/deftest queued-legacy-file-does-not-delete-after-flag-switch
  (let [{:keys [file]} (branch)]
    (mark :file file)
    (submit-legacy :file file)
    (with-redefs [cf/flags #{}]
      (t/is (= {:deleted false} (execute "purge-file")))
      (t/is (some? (th/db-get :file {:id file} {::db/remove-deleted false}))))))

(t/deftest queued-legacy-project-does-not-delete-after-flag-switch
  (let [{:keys [project file]} (branch)]
    (mark :project project)
    (submit-legacy :project project)
    (with-redefs [cf/flags #{}]
      (t/is (= {:deleted false} (execute "purge-project")))
      (t/is (some? (th/db-get :file {:id file} {::db/remove-deleted false})))
      (t/is (empty? (th/db-query :job {:name "purge-file"}))))))

(t/deftest queued-legacy-team-with-font-does-not-delete-after-flag-switch
  (let [{:keys [team project]} (branch)
        font (uuid/next)]
    (mark :team team)
    (doseq [{:keys [id]} (th/db-exec! ["SELECT id FROM project WHERE team_id = ? AND id <> ?" team project])]
      (th/db-force-delete :project {:id id}))
    (th/db-insert! :team-font-variant {:id font :team-id team :font-id (uuid/next)
                                       :font-family "Fixture" :font-weight 400 :font-style "normal"})
    (submit-legacy :team team)
    (with-redefs [cf/flags #{}]
      (t/is (= {:deleted false} (execute "purge-team")))
      (t/is (some? (th/db-get :project {:id project} {::db/remove-deleted false})))
      (t/is (some? (th/db-get :team-font-variant {:id font} {::db/remove-deleted false})))
      (t/is (empty? (th/db-query :job {:name "purge-project"}))))))

(t/deftest queued-legacy-profile-does-not-delete-after-flag-switch
  (let [{:keys [id default-team-id]} (th/create-profile* 1)]
    (mark :profile id)
    (submit-legacy :profile id)
    (with-redefs [cf/flags #{}]
      (t/is (= {:deleted false} (execute "purge-profile")))
      (t/is (some? (th/db-get :profile {:id id} {::db/remove-deleted false})))
      (t/is (some? (th/db-get :team {:id default-team-id} {::db/remove-deleted false}))))))

(t/deftest restored-project-is-not-authority
  (let [{:keys [project file]} (branch)]
    (mark :project project)
    (jobs/submit th/*system* {::jobs/name :purge-project ::jobs/queue :purge
                              ::jobs/params {:project-id project
                                             :reason {:version 1 :root {:type :project :id project}}}})
    (th/db-update! :project {:deleted-at nil} {:id project})
    (with-redefs [cf/flags #{}]
      (t/is (= {:deleted false} (execute "purge-project")))
      (t/is (some? (th/db-get :file {:id file} {::db/remove-deleted false})))
      (t/is (empty? (th/db-query :job {:name "purge-file"}))))))

(t/deftest legacy-file-job-cannot-delete-a-current-mark
  (let [{:keys [file]} (branch)]
    (submit-legacy :file file)
    (mark :file file)
    (with-redefs [cf/flags #{}]
      (t/is (= {:deleted false} (execute "purge-file")))
      (t/is (some? (th/db-get :file {:id file} {::db/remove-deleted false}))))))

(t/deftest legacy-team-job-cannot-delete-a-current-mark
  (let [{:keys [team project]} (branch)]
    (submit-legacy :team team)
    (mark :team team)
    (with-redefs [cf/flags #{}]
      (t/is (= {:deleted false} (execute "purge-team")))
      (t/is (some? (th/db-get :project {:id project} {::db/remove-deleted false})))
      (t/is (empty? (th/db-query :job {:name "purge-project"}))))))

(t/deftest profile-purge-includes-a-team-with-a-later-deadline
  (let [{:keys [id default-team-id]} (th/create-profile* 1)]
    (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id default-team-id})
    (mark :profile id)
    (with-redefs [cf/flags #{}]
      (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler {})))
      (let [profile-job (execute-next "purge-profile")
            team-job    (execute-next "purge-team")]
        (t/is (some? (:deleted-at (th/db-get :team {:id default-team-id} {::db/remove-deleted false}))))
        (t/is (= {:deleted true} (execute "purge-project")))
        (t/is (= {:deleted true} (resume team-job)))
        (t/is (= {:deleted true} (resume profile-job)))))))
