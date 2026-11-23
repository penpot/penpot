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
   [app.features.file-snapshots :as fsnap]
   [app.jobs :as jobs]
   [app.rpc :as-alias rpc]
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

(t/deftest srepl-snapshot-restore-rejects-a-file-in-permanent-purge
  (with-redefs [sys/system th/*system*]
    (let [profile  (th/create-profile* 1)
          file-id  (create-snapshot-test-file profile 1)
          snapshot (create-snapshot file-id {:label "Operator backup" :created-by "system"})]
      (th/db-update! :file {:deleted-at (ct/now) :deletion-state "purging"} {:id file-id})
      (t/is (= :object-not-found
               (:code (get-restore-error #(srepl/restore-file-snapshot! file-id :id (:id snapshot))))))
      (t/is (= "purging" (:deletion-state (th/db-get :file {:id file-id} {::db/remove-deleted false})))))))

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

(t/deftest team-restore-chooses-available-admin-backups-and-rolls-back-by-default
  (with-redefs [sys/system th/*system*]
    (let [profile        (th/create-profile* 1)
          team-id        (:default-team-id profile)
          file-a         (create-snapshot-test-file profile 1)
          file-b         (create-snapshot-test-file profile 2)
          deleted-file   (create-snapshot-test-file profile 3)
          project        (th/create-project* 2 {:profile-id (:id profile) :team-id team-id})
          _              (th/create-file* 4 {:profile-id (:id profile) :project-id (:id project)})
          ;; Use the same precision in PostgreSQL and the application clock.
          deadline       (ct/inst (inst-ms (ct/now)))
          label          "Before maintenance"
          files          [file-a file-b]
          get-heads      #(mapv (partial get-file-head th/*system*) files)
          backed-up      (get-heads)]
      (th/db-update! :file {:deleted-at deadline} {:id deleted-file})
      (th/db-update! :project {:deleted-at deadline} {:id (:id project)})
      (binding [ct/*clock* (ct/fixed-clock (ct/minus deadline (ct/duration "2h")))]
        (srepl/take-file-snapshot! :file-id file-a :label label)
        (create-snapshot file-b {:label label :created-by "admin" :deleted-at deadline}))
      (save-page-name profile file-a "Newer manual state")
      (save-page-name profile file-b "Newer expired state")
      (binding [ct/*clock* (ct/fixed-clock (ct/minus deadline (ct/duration "1h")))]
        (t/is (th/success? (snapshot-rpc :create-file-snapshot profile file-a :label label)))
        (create-snapshot file-b {:label label :created-by "admin"
                                 :deleted-at (ct/in-future {:minutes 30})}))

      (let [before (get-heads)]
        (binding [ct/*clock* (ct/fixed-clock deadline)]
          (t/is (= 2 (srepl/restore-team-snapshot! (str team-id) label)))
          (t/is (= before (get-heads)))
          (t/is (= 2 (srepl/restore-team-snapshot! team-id label :rollback? false)))
          (let [after (get-heads)]
            (t/is (= (mapv :page-name backed-up) (mapv :page-name after)))
            (t/is (= (mapv (comp inc :revn) before) (mapv :revn after)))))))))

(t/deftest team-restore-rejects-missing-and-ambiguous-backups-before-restoring
  (with-redefs [sys/system th/*system*]
    (let [profile (th/create-profile* 1)
          team-id (:default-team-id profile)
          file-a  (create-snapshot-test-file profile 1)
          file-b  (create-snapshot-test-file profile 2)
          label   "Before maintenance"
          calls   (atom [])
          restore #(srepl/restore-team-snapshot! team-id label :rollback? false)]
      (srepl/take-file-snapshot! :file-id file-a :label label)
      (create-snapshot file-b {:label label :created-by "admin"
                               :deleted-at (ct/in-past {:hours 1})})
      (with-redefs [fsnap/restore! (fn [& args] (swap! calls conj args))]
        (let [error (get-restore-error restore)]
          (t/is (= :incomplete-team-snapshot (:code error)))
          (t/is (= [file-b] (:file-ids error))))
        (t/is (empty? @calls))

        (save-page-name profile file-a "Second administrative copy")
        (save-page-name profile file-b "Available administrative copy")
        (srepl/take-file-snapshot! :file-id file-a :label label)
        (srepl/take-file-snapshot! :file-id file-b :label label)
        (let [error (get-restore-error restore)]
          (t/is (= :ambiguous-team-snapshot (:code error)))
          (t/is (= [file-a] (:file-ids error))))
        (t/is (empty? @calls))))))

(t/deftest team-restore-rolls-back-earlier-files-if-a-later-payload-disappears
  (with-redefs [sys/system th/*system*]
    (let [profile   (th/create-profile* 1)
          team-id   (:default-team-id profile)
          files     [(create-snapshot-test-file profile 1)
                     (create-snapshot-test-file profile 2)]
          get-heads #(mapv (partial get-file-head th/*system*) files)
          original  (zipmap files (map :page-name (get-heads)))
          label     "Before maintenance"
          restore   fsnap/restore!
          restored  (volatile! nil)]
      (t/is (= 2 (count (:created (srepl/take-team-snapshot! team-id :label label :rollback? false)))))
      (doseq [file-id files]
        (save-page-name profile file-id "Edited after backup"))
      (let [before (get-heads)
            error  (with-redefs [fsnap/restore!
                                 (fn [cfg file-id snapshot-id & opts]
                                   (if-let [first-file @restored]
                                     (do
                                       (t/is (not= first-file file-id))
                                       (t/is (= (original first-file)
                                                (:page-name (get-file-head cfg first-file))))
                                       (t/is (= before (get-heads)))
                                       ;; Purge from a separate connection only after
                                       ;; selection and the first real restore.
                                       (th/db-force-delete :file-data {:file-id file-id :id snapshot-id})
                                       (apply restore cfg file-id snapshot-id opts))
                                     (let [result (apply restore cfg file-id snapshot-id opts)]
                                       (vreset! restored file-id)
                                       result)))]
                     (get-restore-error #(srepl/restore-team-snapshot! team-id label :rollback? false)))]
        (t/is (= :snapshot-without-data (:code error)))
        (t/is (= (set files) (set [@restored (:file-id error)])))
        (t/is (= before (get-heads)))))))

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
               wrk-mock {:target 'app.jobs/invoke :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})]
      (srepl/delete-profile! (str (:id profile)))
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
               wrk-mock {:target 'app.jobs/invoke :return nil}]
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
               wrk-mock {:target 'app.jobs/invoke :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})
          team    (th/create-team* 95 {:profile-id (:id profile)})]
      (srepl/delete-team! (str (:id team)))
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
                      (ct/now) (:id profile)])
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
                                    :deleted-at (ct/now)})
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
