;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.srepl-main-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-model :as deletion-model]
   [app.features.deletion-order :as deletion-order]
   [app.features.file-snapshots :as fsnap]
   [app.jobs :as jobs]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.files :as files]
   [app.srepl.cli :as cli]
   [app.srepl.main :as srepl]
   [app.system :as sys]
   [backend-tests.helpers :as th]
   [clojure.string :as str]
   [clojure.test :as t]
   [mockery.core :refer [with-mocks]]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

;; --- HELPERS

(defn- capture-submissions!
  "Runs `f` with `jobs/submit` replaced by a collector, and returns the option
  maps it was called with, in order."
  [f]
  (let [submitted (atom [])]
    (with-redefs [jobs/submit (fn [_cfg opts]
                                (swap! submitted conj opts)
                                (get-in opts [::jobs/params :id]))]
      (f))
    @submitted))

(defn- params-of
  [submitted]
  (mapv ::jobs/params submitted))

(defn- create-deleted-profile!
  [i deleted-at]
  (let [profile (th/create-profile* i)]
    (th/db-update! :profile {:deleted-at deleted-at} {:id (:id profile)})
    profile))

(defn- create-snapshot-test-file
  [profile i]
  (:id (th/create-file* i {:profile-id (:id profile)
                           :project-id (:default-project-id profile)})))

(defn- get-file-head
  [cfg file-id]
  (let [{:keys [revn vern data]} (bfc/get-file cfg file-id :realize? true :read-only? true)
        page-id                 (first (:pages data))]
    {:revn revn :vern vern :page-name (get-in data [:pages-index page-id :name])}))

(defn- save-page-name
  [profile file-id page-name]
  (let [{:keys [revn vern data]} (bfc/get-file th/*system* file-id)
        page-id                 (first (:pages data))
        out                     (binding [cf/flags (disj cf/flags :auto-file-snapshot)]
                                  (th/command! {::th/type :update-file-v2
                                                ::rpc/profile-id (:id profile)
                                                :id file-id
                                                :session-id (uuid/next)
                                                :revn revn
                                                :vern vern
                                                :features cfeat/supported-features
                                                :commits [(th/editor-commit [{:type :mod-page
                                                                              :id page-id
                                                                              :name page-name}]
                                                                            revn)]}))
        revision                (last (get-in out [:result :written]))]
    (t/is (th/success? out))
    (t/is (uuid? (:id revision)))
    revision))

(defn- create-snapshot
  [file-id opts]
  (db/tx-run! th/*system*
              (fn [cfg]
                (let [file (bfc/get-file cfg file-id :lock-for-update? true)]
                  (fsnap/create! cfg file opts)))))

(defn- snapshot-rpc
  [method profile file-id & {:as params}]
  (th/command! (assoc params
                      ::th/type method
                      ::rpc/profile-id (:id profile)
                      :file-id file-id)))

(defn- get-restore-error
  [f]
  (try
    (f)
    nil
    (catch clojure.lang.ExceptionInfo cause
      (ex-data cause))))

;; --- TESTS

(t/deftest single-file-restore-requires-a-snapshot-id
  (with-redefs [sys/system th/*system*]
    (let [profile (th/create-profile* 1)
          file-id (create-snapshot-test-file profile 1)
          label   "Shared label"
          change  (save-page-name profile file-id "Administrative copy")
          admin   (srepl/take-file-snapshot! :file-id file-id :label label)
          _       (save-page-name profile file-id "Manual version")
          manual  (snapshot-rpc :create-file-snapshot profile file-id :label label)
          _       (save-page-name profile file-id "Automatic version")
          auto    (create-snapshot file-id {:label label :created-by "system"})
          _       (save-page-name profile file-id "Current version")
          before  (get-file-head th/*system* file-id)]
      (t/is (th/success? manual))
      (t/is (= :edit (:kind change)))
      (t/is (= (:revn admin) (:revn change)))
      (t/is (not= (:id admin) (:id change)))

      (t/testing "a matching label cannot stand in for a snapshot ID"
        (doseq [[error opts] [[:invalid-snapshot-id {:label label}]
                              [:invalid-snapshot-id {:label label :id "not-a-uuid"}]
                              [:snapshot-not-found {:label label :id (uuid/next)}]
                              [:snapshot-not-found {:label label :id (:id change)}]]]
          (t/is (= error (:code (get-restore-error #(srepl/restore-file-snapshot! file-id opts)))))
          (t/is (= before (get-file-head th/*system* file-id)))))

      (t/testing "the exact ID selects any available snapshot even if several share the label"
        (doseq [[id page-name] [[(:id admin) "Administrative copy"]
                                [(get-in manual [:result :id]) "Manual version"]
                                [(:id auto) "Automatic version"]]]
          (let [previous-revn (:revn (get-file-head th/*system* file-id))]
            (srepl/restore-file-snapshot! (str file-id) :id (str id))
            (let [head (get-file-head th/*system* file-id)]
              (t/is (= page-name (:page-name head)))
              (t/is (= (inc previous-revn) (:revn head))))))))))

(t/deftest legacy-admin-backups-are-listed-in-srepl-but-not-exposed-by-public-rpcs
  (with-redefs [sys/system th/*system*]
    (let [profile  (th/create-profile* 1)
          file-id  (create-snapshot-test-file profile 1)
          legacy   (create-snapshot file-id {:label "Legacy administrative backup"
                                             :created-by "admin"})
          _        (save-page-name profile file-id "After legacy")
          operator (srepl/take-file-snapshot! :file-id file-id :label "Operator backup")
          _        (save-page-name profile file-id "Manual version")
          manual   (snapshot-rpc :create-file-snapshot profile file-id :label "User version")
          _        (save-page-name profile file-id "Automatic version")
          auto     (create-snapshot file-id {:label "Automatic backup" :created-by "system"})
          _        (save-page-name profile file-id "Current version")
          expired  (create-snapshot file-id {:label "Expired backup" :created-by "admin"
                                             :deleted-at (ct/in-past {:hours 1})})
          output   (with-out-str (srepl/list-file-snapshots! file-id))
          listed   (snapshot-rpc :get-file-snapshots profile file-id)
          before   (get-file-head th/*system* file-id)]
      (t/is (th/success? manual))
      (t/is (th/success? listed))
      (t/is (= "system" (:created-by operator)))
      (t/is (nil? (:deleted-at (th/db-get :file-change {:file-id file-id :id (:id operator)}
                                          {::db/remove-deleted false}))))
      (t/is (= #{(get-in manual [:result :id]) (:id auto) (:id operator)}
               (into #{} (map :id) (:result listed))))
      (doseq [snapshot [legacy operator (:result manual) auto]]
        (t/is (str/includes? output (str (:id snapshot)))))
      (t/is (not (str/includes? output (str (:id expired)))))
      (doseq [method [:get-file-snapshot :restore-file-snapshot]]
        (let [out (snapshot-rpc method profile file-id :id (:id legacy))]
          (t/is (= :snapshot-not-found (th/ex-code (:error out))))))
      (t/is (= :snapshot-not-found
               (:code (get-restore-error #(srepl/restore-file-snapshot! file-id :id (:id expired))))))
      (t/is (= before (get-file-head th/*system* file-id))))))

(t/deftest a-single-file-operator-backup-is-idempotent
  (with-redefs [sys/system th/*system*]
    (let [profile (th/create-profile* 1)
          file-id (create-snapshot-test-file profile 1)
          first   (srepl/take-file-snapshot! :file-id file-id :label "Before maintenance")
          second  (srepl/take-file-snapshot! :file-id file-id :label "Before maintenance")]
      (t/is (= :created (:snapshot-result first)))
      (t/is (= :existing (:snapshot-result second)))
      (t/is (= (:id first) (:id second)))
      (t/is (= "Before maintenance" (:label second))))))

(t/deftest parse-emails
  (t/is (= ["some@example.com"]
           (srepl/parse-emails "some@example.com")))

  (t/is (= ["some@example.com" "other@example.com"]
           (srepl/parse-emails "some@example.com,other@example.com")))

  (t/is (= ["some@example.com" "other@example.com"]
           (srepl/parse-emails " some@example.com , other@example.com ,")))

  (t/is (= ["some@example.com" "other@example.com"]
           (srepl/parse-emails ["some@example.com" "other@example.com"])))

  (t/is (= [] (srepl/parse-emails ",")))

  (t/is (thrown? clojure.lang.ExceptionInfo
                 (srepl/parse-emails 42))))

(t/deftest cascade-enqueues-one-delete-object-job-per-deleted-row
  (let [deleted   (create-deleted-profile! 991 (ct/in-past {:days 30}))
        _         (th/create-profile* 992)
        submitted (capture-submissions!
                   #(#'srepl/submit-deleted-cascade
                     th/*system* {:table "profile" :object :profile}))]

    (t/testing "only the soft-deleted row is processed"
      (t/is (= 1 (count submitted))))

    (t/testing "the enqueued job is a delete-object for that row"
      (let [opts (first submitted)]
        (t/is (= :delete-object (::jobs/name opts)))
        (t/is (= {:object :profile :id (:id deleted)}
                 (select-keys (::jobs/params opts) [:object :id])))))

    (t/testing "the date is the row's own, not now"
      (t/is (ct/is-before? (:deleted-at (::jobs/params (first submitted)))
                           (ct/in-past {:days 29}))))

    (t/testing "label is the row id and dedupe is on"
      (t/is (= (str (:id deleted)) (::jobs/label (first submitted))))
      (t/is (true? (::jobs/dedupe (first submitted)))))))

(t/deftest cascade-honours-limit-and-ids
  (let [p1 (create-deleted-profile! 993 (ct/in-past {:days 10}))
        _  (create-deleted-profile! 994 (ct/in-past {:days 9}))
        _  (create-deleted-profile! 995 (ct/in-past {:days 8}))]

    (t/testing "limit bounds how many rows are read"
      (let [submitted (capture-submissions!
                       #(#'srepl/submit-deleted-cascade
                         th/*system* {:table "profile" :object :profile :limit 2}))]
        (t/is (= 2 (count submitted)))))

    (t/testing "ids restricts the run to the given rows"
      (let [submitted (capture-submissions!
                       #(#'srepl/submit-deleted-cascade
                         th/*system* {:table "profile" :object :profile :ids [(:id p1)]}))]
        (t/is (= [{:object :profile :id (:id p1)}]
                 (mapv #(select-keys % [:object :id]) (params-of submitted))))))))

(t/deftest cascade-dry-run-counts-without-enqueueing
  (let [_         (create-deleted-profile! 996 (ct/in-past {:days 10}))
        submitted (atom [])
        result    (with-redefs [jobs/submit (fn [_cfg opts] (swap! submitted conj opts))]
                    (#'srepl/submit-deleted-cascade
                     th/*system* {:table "profile" :object :profile :dry-run? true}))]

    (t/is (= 1 (:found result)))
    (t/is (= 0 (:submitted result)))
    (t/is (empty? @submitted))))

(t/deftest cascade-counts-only-the-submits-that-happen
  ;; `::jobs/dedupe` returns nil when a not-started job already covers the
  ;; row, so a second pass finds it but enqueues nothing.
  (let [profile    (create-deleted-profile! 998 (ct/in-past {:days 10}))
        first-run  (#'srepl/submit-deleted-cascade
                    th/*system* {:table "profile" :object :profile})
        second-run (#'srepl/submit-deleted-cascade
                    th/*system* {:table "profile" :object :profile})
        dry-run    (#'srepl/submit-deleted-cascade
                    th/*system* {:table "profile" :object :profile :dry-run? true})]
    (t/is (= 1 (:found first-run)))
    (t/is (= 1 (:submitted first-run)))
    (t/testing "the second pass finds the row but dedupe drops the submit"
      (t/is (= 1 (:found second-run)))
      (t/is (= 0 (:submitted second-run))))
    (t/testing "dry-run still counts without enqueueing"
      (t/is (= 1 (:found dry-run)))
      (t/is (= 0 (:submitted dry-run))))
    (t/is (= 1 (count (th/db-query :job {:label (str (:id profile))}))))))

(t/deftest public-helpers-read-their-own-table
  (let [profile (th/create-profile* 997)
        team    (th/create-team* 997 {:profile-id (:id profile)})
        project (th/create-project* 997 {:profile-id (:id profile)
                                         :team-id (:id team)})
        file    (th/create-file* 997 {:profile-id (:id profile)
                                      :project-id (:id project)})
        old     (ct/in-past {:days 10})]

    (th/db-update! :profile {:deleted-at old} {:id (:id profile)})
    (th/db-update! :team {:deleted-at old} {:id (:id team)})
    (th/db-update! :project {:deleted-at old} {:id (:id project)})
    (th/db-update! :file {:deleted-at old} {:id (:id file)})

    (with-redefs [sys/system th/*system*]
      (let [ids (fn [submitted] (into #{} (map :id (params-of submitted))))]

        (t/testing "profiles helper"
          (let [submitted (capture-submissions! #(srepl/process-deleted-profiles-cascade))]
            (t/is (contains? (ids submitted) (:id profile)))))

        (t/testing "teams helper"
          (let [submitted (capture-submissions! #(srepl/process-deleted-teams-cascade))]
            (t/is (contains? (ids submitted) (:id team)))))

        (t/testing "projects helper"
          (let [submitted (capture-submissions! #(srepl/process-deleted-projects-cascade))]
            (t/is (contains? (ids submitted) (:id project)))))

        (t/testing "files helper"
          (let [submitted (capture-submissions! #(srepl/process-deleted-files-cascade))]
            (t/is (contains? (ids submitted) (:id file)))))

        (t/testing "the helpers accept options"
          (let [submitted (capture-submissions!
                           #(srepl/process-deleted-files-cascade :ids [(:id file)]))]
            (t/is (= [{:object :file :id (:id file)}]
                     (mapv #(select-keys % [:object :id]) (params-of submitted))))))))))

(t/deftest delete-profile-emits-identifiable-audit-event
  ;; SREPL has no actor, so the event profile stays zero; the subject id in
  ;; props is what makes the row attributable. Both insert and cascade are
  ;; mocked, so this has no side effects.
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}
               wrk-mock {:target 'app.tasks.delete-object/execute-delete-object :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})]
      (with-redefs [sys/system th/*system*]
        (srepl/delete-profile! (str (:id profile))))
      (let [events (->> (:call-args-list @audit-mock)
                        (map second))]
        (t/is (= 1 (count events)))
        (let [event (first events)]
          (t/is (= "delete-profile" (:name event)))
          (t/is (= "action" (:type event)))
          ;; No actor on SREPL calls; insert defaults the missing profile
          ;; to the zero one.
          (t/is (nil? (:profile-id event)))
          (t/is (= (:id profile) (get-in event [:props :id]))))))))

(t/deftest delete-file-carries-its-team
  ;; The SREPL event must carry its team, so a consumer can key on it
  ;; without joining production tables.
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}
               wrk-mock {:target 'app.tasks.delete-object/execute-delete-object :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})
          team-id (:default-team-id profile)
          proj    (th/create-project* 1 {:profile-id (:id profile) :team-id team-id})
          file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id proj)})]
      (with-redefs [sys/system th/*system*]
        (srepl/delete-file! (str (:id file))))
      (let [event (-> @audit-mock :call-args-list first second)]
        (t/is (= "delete-file" (:name event)))
        (t/is (= team-id (get-in event [:props :team-id])))))))

(t/deftest restore-file-carries-its-team
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})
          proj    (th/create-project* 1 {:profile-id (:id profile)
                                         :team-id (:default-team-id profile)})
          file    (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:id proj)})]
      (with-redefs [sys/system th/*system*]
        (srepl/restore-file! (str (:id file))))
      (let [event (-> @audit-mock :call-args-list first second)]
        (t/is (= "restore-file" (:name event)))
        (t/is (= (:default-team-id profile) (get-in event [:props :team-id])))))))

(t/deftest administrative-project-restore-keeps-a-separate-file-deletion
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        opts    {:profile-id (:id profile) :project-id (:id project)}
        cover   (th/create-file* 1 opts)
        icons   (th/create-file* 2 opts)
        get-row #(db/get* th/*system* :file {:id %} {::db/remove-deleted false})]
    (with-redefs [sys/system th/*system*
                  cf/flags (conj cf/flags :deletion-generations)]
      (srepl/delete-file! (:id icons))
      (let [marked (:deleted-at (get-row (:id icons)))]
        (t/is (nil? (:error (th/command! {::th/type :delete-project
                                          ::rpc/profile-id (:id profile)
                                          :id (:id project)}))))
        (th/run-pending-jobs)
        (t/is (nil? (:deleted-at (get-row (:id cover)))))
        (t/is (= :restored (srepl/restore-project! (:id project))))
        (t/is (nil? (:deleted-at (get-row (:id cover)))))
        (t/is (some? marked))
        (t/is (= marked (:deleted-at (get-row (:id icons)))))))))

(t/deftest administrative-file-restore-is-blocked-by-an-expired-team
  (let [profile    (th/create-profile* 1)
        team-id    (:default-team-id profile)
        project-id (:default-project-id profile)
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))
        at         (ct/now)]
    (th/db-update! :team {:deleted-at at} {:id team-id})
    (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id file-id})
    (with-redefs [sys/system th/*system*]
      (t/is (th/ex-of-code? (try (srepl/restore-file! file-id)
                                 (catch clojure.lang.ExceptionInfo cause cause))
                            :restore-deadline-expired)))
    (t/is (some? (:deleted-at (th/db-get :file {:id file-id} {::db/remove-deleted false}))))))

(t/deftest administrative-team-restore-checks-each-teams-deadline
  (let [profile     (th/create-profile* 1)
        owner-id    (:id profile)
        team-id     (:default-team-id profile)
        independent (:id (th/create-team* 2 {:profile-id owner-id}))
        at          (ct/now)]
    (th/db-update! :profile {:deleted-at at} {:id owner-id})
    (th/db-update! :team {:deleted-at at} {:id team-id})
    (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id independent})
    (with-redefs [sys/system th/*system*]
      (t/is (th/ex-of-code? (try (srepl/restore-team! team-id)
                                 (catch clojure.lang.ExceptionInfo cause cause))
                            :restore-deadline-expired))
      (t/is (= :restored (srepl/restore-team! independent))))
    (t/is (some? (:deleted-at (th/db-get :team {:id team-id} {::db/remove-deleted false}))))))

(t/deftest administrative-project-restore-rejects-its-own-expired-deadline
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        at         (ct/now)]
    (th/db-update! :project {:deleted-at at} {:id project-id})
    (with-redefs [sys/system th/*system*]
      (t/is (th/ex-of-code? (try (srepl/restore-project! project-id)
                                 (catch clojure.lang.ExceptionInfo cause cause))
                            :restore-deadline-expired)))
    (t/is (some? (:deleted-at (th/db-get :project {:id project-id} {::db/remove-deleted false}))))))

(t/deftest legacy-project-cascade-and-restore-do-not-reopen-an-expired-file
  (let [profile    (th/create-profile* 1)
        project-id (:id (th/create-project* 1 {:profile-id (:id profile)
                                               :team-id (:default-team-id profile)}))
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))
        expired    (ct/truncate (ct/in-past "1h") :micros)]
    (th/db-update! :file {:deleted-at expired} {:id file-id})
    (th/run-task! :delete-object {:object :project :id project-id :deleted-at (ct/in-future "1h")})
    (with-redefs [sys/system th/*system*]
      (t/is (= :restored (srepl/restore-project! project-id))))
    (t/is (some? (th/db-get :project {:id project-id})))
    (t/is (= expired (:deleted-at (th/db-get :file {:id file-id} {::db/remove-deleted false}))))))

(t/deftest administrative-profile-restore-rejects-an-expired-profile
  (let [profile (th/create-profile* 1)
        owner-id (:id profile)
        team-id (:default-team-id profile)
        at      (ct/now)]
    (th/db-update! :profile {:deleted-at at} {:id owner-id})
    (th/db-update! :team {:deleted-at at} {:id team-id})
    (with-redefs [sys/system th/*system*]
      (t/is (th/ex-of-code? (try (srepl/restore-profile! owner-id)
                                 (catch clojure.lang.ExceptionInfo cause cause))
                            :restore-deadline-expired)))
    (t/is (some? (:deleted-at (th/db-get :profile {:id owner-id} {::db/remove-deleted false}))))
    (t/is (some? (:deleted-at (th/db-get :team {:id team-id} {::db/remove-deleted false}))))))

(t/deftest restore-team-carries-its-team
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})
          team    (th/create-team* 3 {:profile-id (:id profile)})]
      (with-redefs [sys/system th/*system*]
        (srepl/restore-team! (str (:id team))))
      (let [event (-> @audit-mock :call-args-list first second)]
        (t/is (= "restore-team" (:name event)))
        (t/is (= (:id team) (get-in event [:props :team-id])))))))

(t/deftest delete-team-emits-identifiable-audit-event
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}
               wrk-mock {:target 'app.tasks.delete-object/execute-delete-object :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})
          team    (th/create-team* 95 {:profile-id (:id profile)})]
      (with-redefs [sys/system th/*system*]
        (srepl/delete-team! (str (:id team))))
      (let [events (->> (:call-args-list @audit-mock)
                        (map second))]
        (t/is (= 1 (count events)))
        (let [event (first events)]
          (t/is (= "delete-team" (:name event)))
          (t/is (= "action" (:type event)))
          (t/is (= (:id team) (get-in event [:props :id])))
          (t/is (= "explicit call to delete-team!"
                   (get-in event [:context :cause]))))))))

(t/deftest restore-profile-emits-identifiable-audit-event
  ;; SREPL has no actor, so the event profile stays zero; the subject id in
  ;; props is what makes the row attributable.
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}
               wrk-mock {:target 'app.jobs/invoke :return nil}]
    (with-redefs [sys/system th/*system*]
      (let [profile (th/create-profile* 1 {:is-active true})]
        ;; The restore path only runs for a soft-deleted profile; a direct
        ;; stamp is enough here, the cascade has its own test below.
        (th/db-exec! ["UPDATE profile SET deleted_at = ? WHERE id = ?"
                      (ct/in-future "1h") (:id profile)])
        (t/is (= :restored (srepl/restore-profile! (str (:id profile)))))
        (let [events (->> (:call-args-list @audit-mock)
                          (map second))]
          (t/is (= 1 (count events)))
          (let [event (first events)]
            (t/is (= "restore-profile" (:name event)))
            (t/is (= "action" (:type event)))
            ;; No actor on SREPL calls; insert defaults the missing profile
            ;; to the zero one.
            (t/is (nil? (:profile-id event)))
            (t/is (= (:id profile) (get-in event [:props :id])))))))))

(t/deftest restore-profile-is-idempotent-and-keeps-separately-deleted-content
  ;; A second restore on an active profile is a no-op. Running the cascade
  ;; over live teams would un-delete a font variant deleted on its own.
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})
          team    (:default-team-id profile)
          variant (uuid/next)]
      (th/db-insert! :team-font-variant
                     {:id variant
                      :team-id team
                      :profile-id (:id profile)
                      :font-id (uuid/next)
                      :font-family "somefont"
                      :font-weight 400
                      :font-style "normal"
                      :deleted-at (ct/in-past {:days 1})})
      (with-redefs [sys/system th/*system*]
        (t/is (= :already-active (srepl/restore-profile! (str (:id profile)))))
        (t/is (= :already-active (srepl/restore-profile! (str (:id profile))))))
      (t/is (some? (:deleted-at (th/db-get :team-font-variant
                                           {:id variant}
                                           {::db/remove-deleted false}))))
      (t/is (empty? (:call-args-list @audit-mock))))))

(t/deftest restore-profile-restores-only-the-teams-the-cascade-took
  ;; The profile cascade stamps its live owned teams with the profile's own
  ;; instant; restoring the profile brings back exactly those, not a team the
  ;; owner had already deleted on its own.
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}]
    (let [profile   (th/create-profile* 1 {:is-active true})
          owned     (:default-team-id profile)
          unrelated (:id (th/create-team* 2 {:profile-id (:id profile)}))]
      ;; A team owned by the profile, deleted on its own long before.
      (th/db-exec! ["UPDATE team SET deleted_at = ? WHERE id = ?"
                    (ct/in-past {:days 30}) unrelated])
      ;; The real cascade marks the profile and its live owned teams.
      (th/run-task! :delete-object {:object :profile
                                    :id (:id profile)
                                    :deleted-at (ct/in-future "1h")})
      (t/is (some? (:deleted-at (th/db-get :profile {:id (:id profile)}
                                           {::db/remove-deleted false}))))
      (t/is (some? (:deleted-at (th/db-get :team {:id owned}
                                           {::db/remove-deleted false}))))
      (with-redefs [sys/system th/*system*]
        (srepl/restore-profile! (str (:id profile))))
      (t/is (nil? (:deleted-at (th/db-get :profile {:id (:id profile)}
                                          {::db/remove-deleted false}))))
      (t/is (nil? (:deleted-at (th/db-get :team {:id owned}
                                          {::db/remove-deleted false}))))
      (t/is (some? (:deleted-at (th/db-get :team {:id unrelated}
                                           {::db/remove-deleted false}))))
      (let [event (-> @audit-mock :call-args-list first second)]
        (t/is (= "restore-profile" (:name event)))
        (t/is (= [owned] (get-in event [:props :team-ids])))))))

(t/deftest update-profile-email-changes-email
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}]
    (with-redefs [sys/system th/*system*]
      (let [profile (th/create-profile* 1 {:is-active true})
            result  (srepl/update-profile-email!
                     :email (:email profile)
                     :new-email "corrected@example.com")]
        (t/is (= :updated result))
        (t/is (= "corrected@example.com"
                 (:email (th/db-get :profile {:id (:id profile)}))))
        (let [event (->> (:call-args-list @audit-mock)
                         (map second)
                         first)]
          (t/is (= "update-profile-email" (:name event)))
          (t/is (= "action" (:type event)))
          (t/is (= (:id profile) (get-in event [:props :id])))
          (t/is (= (:email profile) (get-in event [:props :email])))
          (t/is (= "corrected@example.com"
                   (get-in event [:props :new-email]))))))))

(t/deftest update-profile-email-rejects-collision
  (with-redefs [sys/system th/*system*]
    (let [profile1 (th/create-profile* 1 {:is-active true})
          profile2 (th/create-profile* 2 {:is-active true})
          error    (try
                     (srepl/update-profile-email!
                      :email (:email profile1)
                      :new-email (:email profile2))
                     (catch Throwable e e))]
      (t/is (th/ex-of-code? error :email-already-exists))
      (t/is (= (:email profile1)
               (:email (th/db-get :profile {:id (:id profile1)})))))))

(t/deftest update-profile-email-unchanged-when-same
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}]
    (with-redefs [sys/system th/*system*]
      (let [profile (th/create-profile* 1 {:is-active true})
            result  (srepl/update-profile-email!
                     :email (:email profile)
                     :new-email (:email profile))]
        (t/is (= :unchanged result))
        (t/is (empty? (:call-args-list @audit-mock)))))))

(t/deftest update-profile-email-not-found
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}]
    (with-redefs [sys/system th/*system*]
      (let [error (try
                    (srepl/update-profile-email!
                     :email "missing@example.com"
                     :new-email "corrected@example.com")
                    (catch Throwable e e))]
        (t/is (th/ex-of-code? error :profile-not-found))
        (t/is (= :not-found (:type (ex-data error))))
        (t/is (empty? (:call-args-list @audit-mock)))))))

(t/deftest clear-email-complaint-reports-deletes-and-unmutes
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}]
    (with-redefs [sys/system th/*system*]
      (let [profile (th/create-profile* 1 {:is-active true :is-muted true
                                           :email "bounced@example.com"})
            _       (th/create-complaint-for th/*system*
                                             {:id (:id profile) :type :bounce})
            _       (th/create-complaint-for th/*system*
                                             {:id (:id profile) :type :complaint})
            _       (th/create-global-complaint-for th/*system*
                                                    {:email (:email profile)
                                                     :type :bounce})
            _       (th/create-global-complaint-for th/*system*
                                                    {:email (:email profile)
                                                     :type :complaint})
            result  (srepl/clear-email-complaint-reports! (:email profile))]
        (t/is (= :cleared result))
        (t/is (empty? (th/db-query :global-complaint-report
                                   {:email (:email profile)})))
        (t/is (empty? (th/db-query :profile-complaint-report
                                   {:profile-id (:id profile)})))
        (t/is (false? (:is-muted (th/db-get :profile {:id (:id profile)}))))
        (let [event (->> (:call-args-list @audit-mock)
                         (map second)
                         first)]
          (t/is (= "clear-email-complaint-reports" (:name event)))
          (t/is (= "action" (:type event)))
          (t/is (= (:id profile) (get-in event [:props :id])))
          (t/is (= (:email profile) (get-in event [:props :email]))))))))

(t/deftest clear-email-complaint-reports-without-profile
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}]
    (with-redefs [sys/system th/*system*]
      (let [email "orphan-bounce@example.com"
            _     (th/create-global-complaint-for th/*system*
                                                  {:email email :type :bounce})
            result (srepl/clear-email-complaint-reports! email)]
        (t/is (= :cleared result))
        (t/is (empty? (th/db-query :global-complaint-report {:email email})))
        (let [event (->> (:call-args-list @audit-mock)
                         (map second)
                         first)]
          (t/is (= "clear-email-complaint-reports" (:name event)))
          (t/is (= email (get-in event [:props :email])))
          (t/is (nil? (get-in event [:props :id]))))))))

(defn- get-deleted-at
  [table id]
  (:deleted-at (th/db-get table {:id id} {::db/remove-deleted false})))

(defn- mark-root-only
  [object id deadline]
  (db/tx-run! th/*system*
              (fn [cfg]
                (db/update! cfg object {:deleted-at deadline} {:id id})
                (deletion-model/record cfg object id))))

(t/deftest file-restore-clears-only-matching-descendant-marks
  (let [profile   (th/create-profile* 1)
        file      (create-snapshot-test-file profile 1)
        matching  (create-snapshot file {:label "Matching" :created-by "system"})
        _         (save-page-name profile file "Next revision")
        different (create-snapshot file {:label "Different" :created-by "system"})
        deadline  (ct/truncate (ct/in-future "1h") :micros)
        other     (ct/truncate (ct/in-future "2h") :micros)]
    (th/db-update! :file-change {:deleted-at deadline} {:id (:id matching)})
    (th/db-update! :file-change {:deleted-at other} {:id (:id different)})
    (mark-root-only :file file deadline)
    (with-redefs [sys/system th/*system*]
      (t/is (= :restored (srepl/restore-file! file))))
    (t/is (nil? (get-deleted-at :file file)))
    (t/is (nil? (get-deleted-at :file-change (:id matching))))
    (t/is (= other (get-deleted-at :file-change (:id different))))
    (t/is (not (deletion-model/registered? th/*system* :file file)))))

(t/deftest project-restore-prunes-differently-marked-files
  (let [profile   (th/create-profile* 1)
        project   (:default-project-id profile)
        opts      {:profile-id (:id profile) :project-id project}
        matching  (:id (th/create-file* 1 opts))
        different (:id (th/create-file* 2 opts))
        deadline  (ct/truncate (ct/in-future "1h") :micros)
        other     (ct/truncate (ct/in-future "2h") :micros)]
    (mark-root-only :project project deadline)
    (mark-root-only :file matching deadline)
    (mark-root-only :file different other)
    (with-redefs [sys/system th/*system*]
      (t/is (= :restored (srepl/restore-project! project))))
    (t/is (nil? (get-deleted-at :file matching)))
    (t/is (not (deletion-model/registered? th/*system* :file matching)))
    (t/is (= other (get-deleted-at :file different)))
    (t/is (deletion-model/registered? th/*system* :file different))))

(t/deftest team-restore-traverses-live-projects-and-preserves-other-branches
  (let [profile   (th/create-profile* 1)
        team      (:default-team-id profile)
        live      (:default-project-id profile)
        blocked   (:id (th/create-project* 2 {:profile-id (:id profile) :team-id team}))
        matching  (:id (th/create-file* 1 {:profile-id (:id profile) :project-id live}))
        hidden    (:id (th/create-file* 2 {:profile-id (:id profile) :project-id blocked}))
        font      (uuid/next)
        other-font (uuid/next)
        deadline  (ct/truncate (ct/in-future "1h") :micros)
        other     (ct/truncate (ct/in-future "2h") :micros)
        variant   {:team-id team :profile-id (:id profile) :font-id (uuid/next)
                   :font-family "Test" :font-weight 400 :font-style "normal"}]
    (th/db-insert! :team-font-variant (assoc variant :id font :deleted-at deadline))
    (th/db-insert! :team-font-variant (assoc variant :id other-font :deleted-at other))
    (mark-root-only :team team deadline)
    (mark-root-only :project blocked other)
    (mark-root-only :file matching deadline)
    (mark-root-only :file hidden deadline)
    (with-redefs [sys/system th/*system*]
      (t/is (= :restored (srepl/restore-team! team))))
    (t/is (nil? (get-deleted-at :file matching)))
    (t/is (= deadline (get-deleted-at :file hidden)))
    (t/is (deletion-model/registered? th/*system* :file hidden))
    (t/is (= other (get-deleted-at :project blocked)))
    (t/is (nil? (get-deleted-at :team-font-variant font)))
    (t/is (= other (get-deleted-at :team-font-variant other-font)))))

(t/deftest profile-restore-traverses-shared-owned-teams-but-not-foreign-teams
  (let [profile  (th/create-profile* 1)
        other    (th/create-profile* 2)
        team     (:default-team-id profile)
        shared   (:id (th/create-team* 2 {:profile-id (:id profile)}))
        foreign  (:default-team-id other)
        project  (:default-project-id profile)
        file     (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project}))
        shared-project (:id (th/create-project* 3 {:profile-id (:id profile) :team-id shared}))
        shared-file (:id (th/create-file* 3 {:profile-id (:id profile) :project-id shared-project}))
        deadline (ct/truncate (ct/in-future "1h") :micros)]
    (th/db-insert! :team-profile-rel {:team-id shared :profile-id (:id other)})
    (th/db-insert! :team-profile-rel {:team-id foreign :profile-id (:id profile)})
    (mark-root-only :profile (:id profile) deadline)
    (th/db-update! :team {:deleted-at deadline} {:id shared})
    (th/db-update! :project {:deleted-at deadline} {:id shared-project})
    (th/db-update! :file {:deleted-at deadline} {:id shared-file})
    (mark-root-only :team foreign deadline)
    (mark-root-only :file file deadline)
    (with-redefs [sys/system th/*system*]
      (t/is (= :restored (srepl/restore-profile! (:id profile)))))
    (t/is (nil? (get-deleted-at :file file)))
    (t/is (nil? (get-deleted-at :team team)))
    (t/is (nil? (get-deleted-at :team shared)))
    (t/is (nil? (get-deleted-at :project shared-project)))
    (t/is (nil? (get-deleted-at :file shared-file)))
    (t/is (= deadline (get-deleted-at :team foreign)))
    (t/is (not (deletion-model/registered? th/*system* :team shared)))
    (t/is (deletion-model/registered? th/*system* :team foreign))))

(t/deftest profile-restore-retires-legacy-orders-only-on-restored-branches
  (let [profile  (th/create-profile* 1)
        team     (:default-team-id profile)
        project  (:default-project-id profile)
        blocked  (:id (th/create-project* 2 {:profile-id (:id profile) :team-id team}))
        deadline (ct/truncate (ct/in-future "1h") :micros)
        other    (ct/truncate (ct/in-future "2h") :micros)
        order    {:generation (uuid/next) :root-type :profile :root-id (:id profile)}]
    (th/db-update! :profile {:deleted-at deadline} {:id (:id profile)})
    (th/db-update! :team {:deleted-at deadline} {:id team})
    (th/db-update! :project {:deleted-at deadline} {:id project})
    (th/db-update! :project {:deleted-at other} {:id blocked})
    (db/tx-run! th/*system*
                (fn [cfg]
                  (deletion-order/record-order cfg :profile (:id profile) order)
                  (deletion-order/record-order cfg :team team order)
                  (deletion-order/record-order cfg :project project order)
                  (deletion-order/record-order cfg :project blocked order)))
    (with-redefs [sys/system th/*system*]
      (t/is (= :restored (srepl/restore-profile! (:id profile)))))
    (t/is (nil? (deletion-order/get-deletion-order th/*system* :profile (:id profile))))
    (t/is (nil? (deletion-order/get-deletion-order th/*system* :team team)))
    (t/is (nil? (deletion-order/get-deletion-order th/*system* :project project)))
    (t/is (some? (deletion-order/get-deletion-order th/*system* :project blocked)))
    (t/is (= other (get-deleted-at :project blocked)))))

(t/deftest profile-restore-locks-file-and-font-storage-together
  (let [profile  (th/create-profile* 1)
        team-a   (:default-team-id profile)
        team-b   (:id (th/create-team* 2 {:profile-id (:id profile)}))
        project-a (:default-project-id profile)
        project-b (:id (th/create-project* 2 {:profile-id (:id profile) :team-id team-b}))
        file-a   (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-a}))
        file-b   (:id (th/create-file* 2 {:profile-id (:id profile) :project-id project-b}))
        blob-a   (uuid/next)
        blob-b   (uuid/next)
        font-a   (uuid/next)
        font-b   (uuid/next)
        hidden   (uuid/next)
        change   (uuid/next)
        deadline (ct/truncate (ct/in-future "1h") :micros)
        other    (ct/truncate (ct/in-future "2h") :micros)
        exec-one db/exec-one!
        locks    (atom [])]
    (doseq [id [blob-a blob-b font-a font-b hidden]]
      (th/db-insert! :storage-object {:id id :size 10 :backend "test" :deleted-at deadline}))
    (th/db-insert! :file-thumbnail {:file-id file-a :revn 1 :media-id blob-a :deleted-at deadline})
    (th/db-insert! :file-thumbnail {:file-id file-b :revn 1 :media-id blob-b :deleted-at deadline})
    (th/db-insert! :file-change {:id change :file-id file-a :kind 1 :label "Hidden" :deleted-at other})
    (th/db-insert! :file-data {:id change :file-id file-a :type "snapshot"
                               :deleted-at deadline :storage-object-id hidden})
    (doseq [[team blob] [[team-a font-a] [team-b font-b]]]
      (th/db-insert! :team-font-variant {:id (uuid/next) :team-id team :profile-id (:id profile)
                                         :font-id (uuid/next) :font-family "Test"
                                         :font-weight 400 :font-style "normal"
                                         :woff1-file-id blob :deleted-at deadline}))
    (th/db-update! :profile {:deleted-at deadline} {:id (:id profile)})
    (doseq [team [team-a team-b]]
      (th/db-update! :team {:deleted-at deadline} {:id team}))
    (doseq [file [file-a file-b]]
      (th/db-update! :file {:deleted-at deadline} {:id file}))
    (with-redefs [sys/system th/*system*
                  db/exec-one! (fn [conn query & args]
                                 (when (str/includes? (first query) "FOR UPDATE OF so")
                                   (swap! locks conj (first query)))
                                 (exec-one conn query (first args)))]
      (t/is (= :restored (srepl/restore-profile! (:id profile)))))
    (t/is (= 1 (count @locks)))
    (t/is (str/includes? (first @locks) "ORDER BY so.id"))
    (doseq [id [blob-a blob-b font-a font-b]]
      (t/is (nil? (get-deleted-at :storage-object id))))
    (t/is (= deadline (get-deleted-at :storage-object hidden)))))

(t/deftest team-restore-rolls-back-storage-and-descendant-marks
  (let [profile  (th/create-profile* 1)
        team     (:default-team-id profile)
        deadline (ct/truncate (ct/in-future "1h") :micros)
        blob     (uuid/next)
        variant  (uuid/next)
        restore  files/restore-matching-file-marks]
    (th/db-insert! :storage-object {:id blob :size 10 :backend "test" :deleted-at deadline})
    (th/db-insert! :team-font-variant {:id variant :team-id team :profile-id (:id profile)
                                       :font-id (uuid/next) :font-family "Test"
                                       :font-weight 400 :font-style "normal"
                                       :woff1-file-id blob :deleted-at deadline})
    (mark-root-only :team team deadline)
    (with-redefs [sys/system th/*system*
                  files/restore-matching-file-marks (fn [& args]
                                                      (apply restore args)
                                                      (throw (ex-info "rollback" {})))]
      (t/is (thrown? clojure.lang.ExceptionInfo (srepl/restore-team! team))))
    (t/is (= deadline (get-deleted-at :storage-object blob)))
    (t/is (= deadline (get-deleted-at :team-font-variant variant)))
    (t/is (= deadline (get-deleted-at :team team)))
    (t/is (deletion-model/registered? th/*system* :team team))))

(t/deftest legacy-project-restore-clears-matching-root-only-file
  (let [profile  (th/create-profile* 1)
        project  (:default-project-id profile)
        opts     {:profile-id (:id profile) :project-id project}
        child    (:id (th/create-file* 1 opts))
        sibling  (:id (th/create-file* 2 opts))
        deadline (ct/truncate (ct/in-future "1h") :micros)]
    (th/db-update! :project {:deleted-at deadline} {:id project})
    (th/db-update! :file {:deleted-at deadline} {:id sibling})
    (mark-root-only :file child deadline)
    (with-redefs [sys/system th/*system*
                  cf/flags (-> cf/flags (conj :root-only-deletion) (disj :deletion-generations))]
      (t/is (= :restored (srepl/restore-project! project))))
    (t/is (nil? (get-deleted-at :project project)))
    (t/is (nil? (get-deleted-at :file sibling)))
    (t/is (nil? (get-deleted-at :file child)))
    (t/is (not (deletion-model/registered? th/*system* :file child)))))

(t/deftest legacy-team-restore-clears-matching-root-only-project
  (let [profile  (th/create-profile* 1)
        team     (:default-team-id profile)
        child    (:default-project-id profile)
        sibling  (:id (th/create-project* 2 {:profile-id (:id profile) :team-id team}))
        deadline (ct/truncate (ct/in-future "1h") :micros)]
    (th/db-update! :team {:deleted-at deadline} {:id team})
    (th/db-update! :project {:deleted-at deadline} {:id sibling})
    (mark-root-only :project child deadline)
    (with-redefs [sys/system th/*system*
                  cf/flags (disj cf/flags :root-only-deletion :deletion-generations)]
      (t/is (= :restored (srepl/restore-team! team))))
    (t/is (nil? (get-deleted-at :team team)))
    (t/is (nil? (get-deleted-at :project sibling)))
    (t/is (nil? (get-deleted-at :project child)))
    (t/is (not (deletion-model/registered? th/*system* :project child)))))

(t/deftest legacy-profile-restore-audits-matching-root-only-team
  (let [profile  (th/create-profile* 1)
        id       (:id profile)
        child    (:default-team-id profile)
        sibling  (:id (th/create-team* 2 {:profile-id id}))
        deadline (ct/truncate (ct/in-future "1h") :micros)]
    (th/db-update! :profile {:deleted-at deadline} {:id id})
    (th/db-update! :team {:deleted-at deadline} {:id sibling})
    (mark-root-only :team child deadline)
    (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}]
      (with-redefs [sys/system th/*system*
                    cf/flags (-> cf/flags (conj :root-only-deletion) (disj :deletion-generations))]
        (t/is (= :restored (srepl/restore-profile! id))))
      (t/is (= #{child sibling} (set (get-in (second (first (:call-args-list @audit-mock)))
                                             [:props :team-ids])))))
    (t/is (nil? (get-deleted-at :profile id)))
    (t/is (nil? (get-deleted-at :team sibling)))
    (t/is (nil? (get-deleted-at :team child)))
    (t/is (not (deletion-model/registered? th/*system* :team child)))))

(t/deftest generation-project-restore-clears-matching-root-only-file-with-old-order
  (let [profile    (th/create-profile* 1)
        project    (:default-project-id profile)
        file       (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project}))
        deadline   (ct/truncate (ct/in-future "1h") :micros)
        order      {:generation (uuid/next) :root-type :project :root-id project}]
    (th/db-update! :project {:deleted-at deadline} {:id project})
    (mark-root-only :file file deadline)
    (db/tx-run! th/*system*
                (fn [cfg]
                  (deletion-order/record-order cfg :project project order)
                  (deletion-order/record-order cfg :file file order)))
    (with-redefs [sys/system th/*system*
                  cf/flags (conj cf/flags :deletion-generations :root-only-deletion)]
      (t/is (= :restored (srepl/restore-project! project))))
    (t/is (nil? (get-deleted-at :file file)))
    (t/is (not (deletion-model/registered? th/*system* :file file)))))

(t/deftest root-only-profile-restore-audits-matching-team
  (let [profile  (th/create-profile* 1)
        id       (:id profile)
        team     (:default-team-id profile)
        deadline (ct/truncate (ct/in-future "1h") :micros)]
    (th/db-update! :team {:deleted-at deadline} {:id team})
    (mark-root-only :profile id deadline)
    (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}]
      (with-redefs [sys/system th/*system*
                    cf/flags (conj cf/flags :root-only-deletion)]
        (t/is (= :restored (srepl/restore-profile! id))))
      (t/is (= [team] (get-in (second (first (:call-args-list @audit-mock)))
                              [:props :team-ids]))))
    (t/is (nil? (get-deleted-at :team team)))
    (t/is (not (deletion-model/registered? th/*system* :profile id)))))

(defn- check-root-only
  [object id restore child child-id]
  (let [child-deadline (ct/truncate (ct/in-future "2h") :micros)
        deadline       (ct/in-future "1h")]
    (th/db-update! child {:deleted-at child-deadline} {:id child-id})
    (with-redefs [sys/system th/*system*
                  cf/flags (conj cf/flags :root-only-deletion)]
      (#'srepl/delete-now th/*system* object id deadline)
      (t/is (deletion-model/registered? th/*system* object id))
      (t/is (= child-deadline (get-deleted-at child child-id)))
      (t/is (= {:found 0 :submitted 0}
               (#'srepl/submit-deleted-cascade th/*system*
                                               {:table (name object) :object object
                                                :ids [id] :dry-run? true}))))
    (with-redefs [sys/system th/*system*
                  cf/flags (disj cf/flags :root-only-deletion)]
      (t/is (= :restored (restore id)))
      (t/is (nil? (get-deleted-at object id)))
      (t/is (= child-deadline (get-deleted-at child child-id)))
      (t/is (not (deletion-model/registered? th/*system* object id))))))

(t/deftest root-only-project-restore-keeps-file-mark
  (let [profile (th/create-profile* 1)
        project (:default-project-id profile)
        file    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project}))]
    (check-root-only :project project srepl/restore-project! :file file)))

(t/deftest root-only-team-restore-keeps-project-mark
  (let [profile (th/create-profile* 1)]
    (check-root-only :team (:default-team-id profile) srepl/restore-team!
                     :project (:default-project-id profile))))

(t/deftest root-only-profile-restore-keeps-team-mark
  (let [profile (th/create-profile* 1)]
    (check-root-only :profile (:id profile) srepl/restore-profile!
                     :team (:default-team-id profile))))

(t/deftest root-only-file-restore-clears-marker
  (let [profile (th/create-profile* 1)
        file    (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (with-redefs [sys/system th/*system*
                  cf/flags (conj cf/flags :root-only-deletion)]
      (#'srepl/delete-now th/*system* :file file (ct/in-future "1h"))
      (t/is (deletion-model/registered? th/*system* :file file)))
    (with-redefs [sys/system th/*system*
                  cf/flags (disj cf/flags :root-only-deletion)]
      (t/is (= :restored (srepl/restore-file! file)))
      (t/is (nil? (get-deleted-at :file file)))
      (t/is (not (deletion-model/registered? th/*system* :file file))))))

(t/deftest legacy-mark-is-not-converted-on-redelete
  (let [profile (th/create-profile* 1)
        id      (:id profile)]
    (th/db-update! :profile {:deleted-at (ct/in-future "2h")} {:id id})
    (with-redefs [cf/flags (-> cf/flags (conj :root-only-deletion) (disj :deletion-generations))
                  app.tasks.delete-object/execute-delete-object (fn [_ _])]
      (#'srepl/delete-now th/*system* :profile id (ct/in-future "1h")))
    (t/is (not (deletion-model/registered? th/*system* :profile id)))))

(t/deftest legacy-redelete-with-generations-keeps-earlier-deadline
  (let [profile  (th/create-profile* 1)
        id       (:id profile)
        deadline (ct/truncate (ct/in-future "1h") :micros)]
    (th/db-update! :profile {:deleted-at deadline} {:id id})
    (with-redefs [cf/flags (conj cf/flags :deletion-generations)
                  app.tasks.delete-object/execute-delete-object (fn [_ _])]
      (#'srepl/delete-now th/*system* :profile id (ct/in-future "2h")))
    (t/is (= deadline (get-deleted-at :profile id)))
    (t/is (not (deletion-model/registered? th/*system* :profile id)))))

(t/deftest root-only-mark-rolls-back-with-transaction
  (let [profile (th/create-profile* 1)
        id      (:id profile)]
    (with-redefs [cf/flags (conj cf/flags :root-only-deletion)]
      (t/is (thrown? Exception
                     (db/tx-run! th/*system*
                                 (fn [cfg]
                                   (#'srepl/delete-now cfg :profile id (ct/in-future "1h"))
                                   (throw (ex-info "rollback" {})))))))
    (t/is (nil? (get-deleted-at :profile id)))
    (t/is (not (deletion-model/registered? th/*system* :profile id)))))

(t/deftest root-only-redelete-keeps-earlier-deadline-and-never-replays
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        first-at (ct/truncate (ct/in-future "1h") :micros)]
    (with-redefs [cf/flags (conj cf/flags :root-only-deletion)]
      (#'srepl/delete-now th/*system* :profile id first-at)
      (#'srepl/delete-now th/*system* :profile id (ct/in-future "2h")))
    (with-redefs [cf/flags (disj cf/flags :root-only-deletion)]
      (#'srepl/delete-now th/*system* :profile id (ct/in-future "3h"))
      (t/is (= first-at (get-deleted-at :profile id)))
      (t/is (empty? (capture-submissions!
                     #(#'srepl/submit-deleted-cascade
                       th/*system* {:table "profile" :object :profile :ids [id]})))))))

(t/deftest root-only-restore-rolls-back-and-readmits-after-restore
  (let [profile (th/create-profile* 1)
        id      (:id profile)]
    (with-redefs [sys/system th/*system*
                  cf/flags (conj cf/flags :root-only-deletion)]
      (#'srepl/delete-now th/*system* :profile id (ct/in-future "1h"))
      (t/is (thrown? Exception
                     (db/tx-run! th/*system*
                                 (fn [cfg]
                                   (with-redefs [sys/system cfg]
                                     (srepl/restore-profile! id))
                                   (throw (ex-info "rollback" {}))))))
      (t/is (some? (get-deleted-at :profile id)))
      (t/is (deletion-model/registered? th/*system* :profile id))
      (t/is (= :restored (srepl/restore-profile! id)))
      (#'srepl/delete-now th/*system* :profile id (ct/in-future "1h"))
      (t/is (deletion-model/registered? th/*system* :profile id)))))

(t/deftest new-deletion-is-root-only-without-the-old-flag
  (let [profile (th/create-profile* 1)
        id      (:id profile)]
    (with-redefs [cf/flags (disj cf/flags :root-only-deletion :deletion-generations)]
      (#'srepl/delete-now th/*system* :profile id (ct/in-future "1h")))
    (t/is (nil? (get-deleted-at :team (:default-team-id profile))))
    (t/is (deletion-model/registered? th/*system* :profile id))))

(t/deftest bulk-email-deletion-records-root
  (let [profile (th/create-profile* 1)]
    (with-redefs [sys/system th/*system*
                  cf/flags (conj cf/flags :root-only-deletion)]
      (t/is (= [(:id profile)] (:deleted (srepl/delete-profiles-by-email! (:email profile)))))
      (t/is (deletion-model/registered? th/*system* :profile (:id profile)))
      (t/is (nil? (get-deleted-at :team (:default-team-id profile)))))))

(t/deftest bulk-file-deletion-records-root
  (let [profile (th/create-profile* 1)
        file    (java.io.File/createTempFile "srepl-profiles-" ".txt")]
    (try
      (spit file (str (:email profile) "\n"))
      (with-redefs [cf/flags (conj cf/flags :root-only-deletion)]
        (t/is (= {:deleted 1 :total 1}
                 (srepl/delete-profiles-in-bulk! th/*system* (.getPath file))))
        (t/is (deletion-model/registered? th/*system* :profile (:id profile)))
        (t/is (nil? (get-deleted-at :team (:default-team-id profile)))))
      (finally
        (.delete file)))))

(t/deftest cli-soft-delete-records-only-a-new-root
  (let [profile (th/create-profile* 1)]
    (with-redefs-fn {#'cli/get-current-system (constantly th/*system*)
                     #'cf/flags (conj cf/flags :root-only-deletion)}
      (fn []
        (t/is (true? (cli/exec {:cmd "delete-profile" :params {:email (:email profile) :soft true}})))
        (t/is (deletion-model/registered? th/*system* :profile (:id profile)))
        (t/is (nil? (get-deleted-at :team (:default-team-id profile))))
        (t/is (false? (cli/exec {:cmd "delete-profile" :params {:email (:email profile) :soft true}})))))))

(t/deftest cli-hard-delete-retires-root-marker
  (let [profile (th/create-profile* 1)
        id      (:id profile)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/exec-one! cfg ["SET LOCAL rules.deletion_protection TO off"])
                  (deletion-model/record cfg :profile id)
                  (with-redefs-fn {#'cli/get-current-system (constantly cfg)}
                    (fn []
                      (t/is (true? (cli/exec {:cmd "delete-profile" :params {:email (:email profile)}})))))
                  (t/is (not (deletion-model/registered? cfg :profile id)))
                  (t/is (nil? (db/get* cfg :profile {:id id} {::db/remove-deleted false})))))))
