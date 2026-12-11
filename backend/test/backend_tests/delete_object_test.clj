;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.delete-object-test
  (:require
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-order :as deletion-order]
   [app.jobs :as jobs]
   [app.rpc :as-alias rpc]
   [app.tasks.delete-object :as delete-object]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [mockery.core :refer [with-mocks]]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- submitted-events
  [audit-mock]
  (->> (:call-args-list @audit-mock)
       (map second)))

(defn- cascade-events
  [audit-mock]
  (filter #(= "delete-object-with-cascade" (:name %))
          (submitted-events audit-mock)))

(defn- get-delete-job-def
  []
  (jobs/get-job-def (jobs/get-defs th/*system*) :delete-object))

(t/deftest legacy-deletion-params-preserve-snapshot-and-file-relations
  (let [job-def    (get-delete-job-def)
        deleted-at (ct/now)
        snapshot   {:object :snapshot :id (uuid/next) :file-id (uuid/next) :deleted-at deleted-at}
        file       {:object :file :id (uuid/next) :file-ids [(uuid/next)] :deleted-at deleted-at}]
    (t/is (= snapshot (jobs/validate-params job-def (jobs/decode-params job-def (db/json snapshot)))))
    (t/is (= file (jobs/validate-params job-def (jobs/decode-params job-def (db/json file)))))))

(t/deftest generated-deletion-params-decode-without-a-timestamp
  (let [job-def (get-delete-job-def)
        params  {:object :project :id (uuid/next) :generation (uuid/next)}
        decoded (jobs/decode-params job-def (db/json params))]
    (t/is (= params (jobs/validate-params job-def decoded)))
    (t/is (false? (sm/validate @#'delete-object/schema:legacy-delete-object-params decoded)))))

(t/deftest generated-deletion-params-cannot-fall-back-to-legacy
  (let [job-def (get-delete-job-def)
        params  {:object :file :id (uuid/next) :deleted-at (ct/now) :generation nil}
        params  (jobs/decode-params job-def (db/json params))]
    (t/is (false? ((::jobs/validator job-def) params)))))

(t/deftest generated-deletion-params-reject-a-legacy-timestamp
  (let [job-def (get-delete-job-def)
        params  {:object :file :id (uuid/next) :generation (uuid/next) :deleted-at (ct/now)}]
    (t/is (false? ((::jobs/validator job-def) params)))))

(t/deftest snapshot-deletion-does-not-accept-generations
  (let [job-def (get-delete-job-def)
        params  {:object :snapshot :id (uuid/next) :generation (uuid/next)}]
    (t/is (false? ((::jobs/validator job-def) params)))))

(t/deftest generated-deletion-is-not-executed-by-the-legacy-handler
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared true})
        file-id  (:id file)
        params   {:object :file :id file-id :generation (uuid/next)}
        error    (try (th/run-task! :delete-object params)
                      (catch Throwable cause cause))]
    (t/is (th/ex-of-code? error :deletion-generation-not-enabled))
    (t/is (true? (:is-shared (th/db-get :file {:id file-id}))))))

(t/deftest deletion-order-reads-persisted-lineage-without-inferring-it
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        team-id    (:default-team-id profile)
        generation (uuid/next)]
    (th/run-task! :delete-object {:object :project :id project-id :deleted-at (ct/now)})
    (t/is (nil? (deletion-order/get-deletion-order th/*system* :project project-id)))
    (th/db-insert! :object-deletion-order {:object-type "project"
                                           :object-id project-id
                                           :generation generation
                                           :root-type "team"
                                           :root-id team-id})
    (t/is (= {:generation generation :root-type :team :root-id team-id}
             (deletion-order/get-deletion-order th/*system* :project project-id)))
    (t/is (nil? (deletion-order/get-deletion-order th/*system* :team project-id)))))

(defn- get-pending-deletes
  []
  (let [job-def (get-delete-job-def)]
    (into {} (map (juxt :id #(jobs/decode-params job-def (:params %))))
          (th/db-query :job {:name "delete-object" :status "new"}))))

(defn- submit-restore-in-trash
  [profile file-ids]
  (th/command! {::th/type :restore-deleted-team-files
                ::rpc/profile-id (:id profile)
                :team-id (:default-team-id profile)
                :ids file-ids}))

(defn- get-pending-restore
  []
  (first (th/db-query :job {:name "restore-deleted-team-files" :status "new"})))

(defn- run-restore
  [{:keys [id] :as job}]
  (th/db-update! :job {:status "running"} {:id id})
  (jobs/invoke (assoc th/*system*
                      ::jobs/name :restore-deleted-team-files
                      ::jobs/params (:params job)
                      ::jobs/context (jobs/make-context job))))

(defn- restore-files-in-trash
  [profile file-ids]
  (let [out (submit-restore-in-trash profile file-ids)]
    (t/is (nil? (:error out)))
    (run-restore (get-pending-restore))
    (t/is (= [:end file-ids] (last (th/consume-sse (:result out)))))))

(t/deftest deleting-a-file-enqueues-the-recorded-generation
  (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
    (let [profile (th/create-profile* 1)
          file    (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)})
          out     (th/command! {::th/type :delete-file
                                ::rpc/profile-id (:id profile)
                                :id (:id file)})
          [params] (vals (get-pending-deletes))
          order   (deletion-order/get-deletion-order th/*system* :file (:id file))]
      (t/is (nil? (:error out)))
      (t/is (some? (:deleted-at (th/db-get :file {:id (:id file)} {::db/remove-deleted false}))))
      (t/is (uuid? (:generation order)))
      (t/is (= {:object :file :id (:id file) :generation (:generation order)} params))
      (t/is (= [:file (:id file)] ((juxt :root-type :root-id) order))))))

(t/deftest a-failed-delete-submission-rolls-back-the-new-generation
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    (with-redefs [cf/flags (conj cf/flags :deletion-generations)
                  jobs/submit (fn [& _] (throw (ex-info "Submission failed" {:type :internal})))]
      (let [out (th/command! {::th/type :delete-file
                              ::rpc/profile-id (:id profile)
                              :id (:id file)})]
        (t/is (th/ex-of-type? (:error out) :internal))))
    (t/is (nil? (:deleted-at (th/db-get :file {:id (:id file)} {::db/remove-deleted false}))))
    (t/is (nil? (deletion-order/get-deletion-order th/*system* :file (:id file))))
    (t/is (empty? (get-pending-deletes)))))

(t/deftest retrying-the-current-generation-does-not-repeat-the-cascade
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
      (let [profile    (th/create-profile* 1)
            project    (th/create-project* 1 {:profile-id (:id profile)
                                              :team-id (:default-team-id profile)})
            file       (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
            out        (th/command! {::th/type :delete-project
                                     ::rpc/profile-id (:id profile)
                                     :id (:id project)})
            [params]   (vals (get-pending-deletes))]
        (t/is (nil? (:error out)))
        (th/run-task! :delete-object params)
        (th/run-task! :delete-object params)
        (let [order (deletion-order/get-deletion-order th/*system* :file (:id file))]
          (t/is (= (:generation params) (:generation order)))
          (t/is (= [:project (:id project)] ((juxt :root-type :root-id) order)))
          (t/is (some? (:propagated-at order))))
        (t/is (= 1 (count (cascade-events audit-mock))))))))

(t/deftest a-matching-deadline-does-not-prove-legacy-authority
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))
        at         (ct/inst "2026-10-31T00:00:00.123456Z")]
    (th/db-update! :project {:deleted-at at} {:id project-id})
    (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
      (th/run-task! :delete-object {:object :project :id project-id :deleted-at at}))
    (t/is (nil? (:deleted-at (th/db-get :file {:id file-id} {::db/remove-deleted false}))))
    (t/is (nil? (deletion-order/get-deletion-order th/*system* :project project-id)))))

(t/deftest permanent-project-delete-advances-its-previously-marked-files
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        project (th/create-project* 1 {:profile-id (:id profile) :team-id team-id})
        cover   (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
        get-row #(th/db-get %1 {:id %2} {::db/remove-deleted false})]
    (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
      (t/is (nil? (:error (th/command! {::th/type :delete-project
                                        ::rpc/profile-id (:id profile)
                                        :id (:id project)}))))
      (let [[old-id old-params] (first (get-pending-deletes))]
        (th/run-task! :delete-object old-params)
        (let [before (:deleted-at (get-row :file (:id cover)))
              out    (th/command! {::th/type :permanently-delete-team-files
                                   ::rpc/profile-id (:id profile)
                                   :team-id team-id
                                   :ids #{}
                                   :project-ids #{(:id project)}})]
          (t/is (nil? (:error out)))
          (t/is (= [:end #{}] (last (th/consume-sse (:result out)))))
          (let [[params] (vals (dissoc (get-pending-deletes) old-id))]
            (th/run-task! :delete-object old-params)
            (t/is (= before (:deleted-at (get-row :file (:id cover)))))
            (th/run-task! :delete-object params)
            (let [after (:deleted-at (get-row :file (:id cover)))]
              (t/is (= (:deleted-at (get-row :project (:id project))) after))
              (t/is (ct/is-before? after before)))))))))

(t/deftest team-cascade-absorbs-into-a-file-with-an-independent-order
  (let [profile   (th/create-profile* 1)
        team      (th/create-team* 1 {:profile-id (:id profile)})
        project   (th/create-project* 1 {:profile-id (:id profile) :team-id (:id team)})
        options   {:profile-id (:id profile) :project-id (:id project)}
        library   (th/create-file* 1 (assoc options :is-shared true))
        survivor  (th/create-file* 2 options)
        deadline  (ct/plus (ct/now) (ct/duration "48h"))
        get-row   #(th/db-get :file {:id %} {::db/remove-deleted false})]
    (th/link-file-to-library* {:file-id (:id survivor) :library-id (:id library)})
    (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
      (let [independent (db/tx-run! th/*system*
                                    (fn [cfg]
                                      (db/update! cfg :file {:deleted-at deadline} {:id (:id survivor)})
                                      (deletion-order/admit-delete cfg :file (:id survivor) deadline)))
            revision    (:revn (get-row (:id survivor)))
            out         (th/command! {::th/type :delete-team
                                      ::rpc/profile-id (:id profile)
                                      :id (:id team)})
            params      (first (vals (get-pending-deletes)))]
        (t/is (nil? (:error out)))
        (th/run-task! :delete-object params)
        (t/is (= (:generation independent)
                 (:generation (deletion-order/get-deletion-order th/*system* :file (:id survivor)))))
        (t/is (> (:revn (get-row (:id survivor))) revision))
        (t/is (empty? (th/db-query :file-library-rel {:file-id (:id survivor)
                                                      :library-file-id (:id library)})))))))

(t/deftest collector-defers-a-file-that-still-needs-soft-cascade
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        file-id (:id file)
        at      (ct/minus (ct/now) (ct/duration "48h"))]
    (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
      (let [params (db/tx-run! th/*system*
                               (fn [cfg]
                                 (db/update! cfg :file {:deleted-at at} {:id file-id})
                                 (deletion-order/admit-delete cfg :file file-id at)))]
        (th/run-legacy-objects-gc {})
        (t/is (some? (th/db-get :file {:id file-id} {::db/remove-deleted false})))
        (th/run-task! :delete-object params)
        (th/run-legacy-objects-gc {})
        (t/is (nil? (db/get* th/*system* :file {:id file-id} {::db/remove-deleted false})))
        (t/is (nil? (deletion-order/get-deletion-order th/*system* :file file-id)))))))

(t/deftest delayed-file-delete-does-not-undo-restore
  (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
    (let [profile (th/create-profile* 1)
          file    (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)})
          out     (th/command! {::th/type :delete-file
                                ::rpc/profile-id (:id profile)
                                :id (:id file)})
          params  (first (vals (get-pending-deletes)))]
      (t/is (nil? (:error out)))
      (restore-files-in-trash profile #{(:id file)})
      (th/run-task! :delete-object params)
      (t/is (nil? (:deleted-at (th/db-get :file {:id (:id file)}
                                          {::db/remove-deleted false})))))))

(t/deftest deleting-again-at-the-same-time-does-not-reauthorize-the-old-job
  (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
    (binding [ct/*clock* (ct/fixed-clock (ct/inst "2026-10-31T00:00:00Z"))]
      (let [profile (th/create-profile* 1)
            file    (th/create-file* 1 {:profile-id (:id profile)
                                        :project-id (:default-project-id profile)
                                        :is-shared true})
            request {::th/type :delete-file
                     ::rpc/profile-id (:id profile)
                     :id (:id file)}
            get-row #(th/db-get :file {:id (:id file)} {::db/remove-deleted false})]
        (t/is (nil? (:error (th/command! request))))
        (let [[job-id old-params] (first (get-pending-deletes))]
          (restore-files-in-trash profile #{(:id file)})
          (t/is (nil? (:error (th/command! request))))
          (let [current-params (first (vals (dissoc (get-pending-deletes) job-id)))]
            (t/is (not= (:generation old-params) (:generation current-params)))
            (th/run-task! :delete-object old-params)
            (t/is (true? (:is-shared (get-row))))
            (th/run-task! :delete-object current-params)
            (t/is (false? (:is-shared (get-row))))))))))

(t/deftest partial-project-restore-keeps-unselected-files-deleted-before-the-job
  (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
    (let [profile (th/create-profile* 1)
          project (th/create-project* 1 {:profile-id (:id profile)
                                         :team-id (:default-team-id profile)})
          options {:profile-id (:id profile) :project-id (:id project)}
          file    (th/create-file* 1 options)
          sibling (th/create-file* 2 options)
          out     (th/command! {::th/type :delete-project
                                ::rpc/profile-id (:id profile)
                                :id (:id project)})
          params  (first (vals (get-pending-deletes)))
          get-row #(th/db-get %1 {:id %2} {::db/remove-deleted false})]
      (t/is (nil? (:error out)))
      (restore-files-in-trash profile #{(:id file)})
      (t/is (some? (:deleted-at (get-row :file (:id sibling)))))
      (th/run-task! :delete-object params)
      (t/is (nil? (:deleted-at (get-row :project (:id project)))))
      (t/is (nil? (:deleted-at (get-row :file (:id file)))))
      (t/is (some? (:deleted-at (get-row :file (:id sibling))))))))

(t/deftest partial-restore-finishes-without-a-stream-and-preserves-legacy-trash
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        options {:profile-id (:id profile) :project-id (:id project)}
        cover   (th/create-file* 1 options)
        icons   (th/create-file* 2 options)
        notes   (th/create-file* 3 options)
        at      (.truncatedTo (ct/in-future "24h") java.time.temporal.ChronoUnit/MICROS)
        earlier (ct/minus at (ct/duration "1h"))
        get-row #(th/db-get %1 {:id %2} {::db/remove-deleted false})]
    (th/db-update! :project {:deleted-at at} {:id (:id project)})
    (th/db-update! :file {:deleted-at earlier} {:id (:id notes)})
    (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
      (let [out (submit-restore-in-trash profile #{(:id cover)})
            job (get-pending-restore)]
        (t/is (nil? (:error out)))
        (t/is (some? job))
        (t/is (= at (:deleted-at (get-row :project (:id project)))))
        ;; The stream never opens. The job can still finish independently.
        (t/is (= #{(:id cover)} (run-restore job)))
        (t/is (= "completed" (:status (jobs/get-job th/*system* (:id job)))))
        (t/is (= #{(:id cover)} (:result (jobs/get-job th/*system* (:id job)))))
        (t/is (nil? (:deleted-at (get-row :project (:id project)))))
        (t/is (nil? (:deleted-at (get-row :file (:id cover)))))
        (t/is (= at (:deleted-at (get-row :file (:id icons)))))
        (t/is (= earlier (:deleted-at (get-row :file (:id notes)))))
        (t/is (empty? (get-pending-deletes)))
        (let [follow-ups (th/db-query :job {:name "propagate-restore-file-deletions" :status "new"})
              order      (deletion-order/get-deletion-order th/*system* :file (:id icons))]
          (t/is (= 1 (count follow-ups)))
          (t/is (= (:id job) (:generation order)))
          (t/is (nil? (:propagated-at order)))
          (th/run-task! :propagate-restore-file-deletions (:params (first follow-ups)))
          (t/is (some? (:propagated-at (deletion-order/get-deletion-order th/*system* :file (:id icons))))))
        (t/is (nil? (deletion-order/get-deletion-order th/*system* :file (:id notes))))))))

(t/deftest a-queued-restore-cannot-clear-a-newer-deletion-order
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        file-id (:id file)]
    (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
      (t/is (nil? (:error (th/command! {::th/type :delete-file
                                        ::rpc/profile-id (:id profile)
                                        :id file-id}))))
      (t/is (nil? (:error (submit-restore-in-trash profile #{file-id}))))
      (let [job     (get-pending-restore)
            at      (:deleted-at (th/db-get :file {:id file-id} {::db/remove-deleted false}))
            current (db/tx-run! th/*system*
                                (fn [cfg]
                                  ;; Admit a second deletion at exactly the
                                  ;; same stored deadline.
                                  (db/update! cfg :file {:deleted-at at} {:id file-id})
                                  (deletion-order/admit-delete cfg :file file-id at)))
            error   (try (run-restore job)
                         (catch Throwable cause cause))]
        (t/is (th/ex-of-code? error :restore-scope-changed))
        (t/is (= at (:deleted-at (th/db-get :file {:id file-id} {::db/remove-deleted false}))))
        (t/is (= (:generation current)
                 (:generation (deletion-order/get-deletion-order th/*system* :file file-id))))))))

(t/deftest partial-restore-still-works-if-the-same-project-deletion-propagates-first
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        opts    {:profile-id (:id profile) :project-id (:id project)}
        cover   (th/create-file* 1 opts)
        icons   (th/create-file* 2 opts)]
    (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
      (t/is (nil? (:error (th/command! {::th/type :delete-project
                                        ::rpc/profile-id (:id profile)
                                        :id (:id project)}))))
      (let [out (submit-restore-in-trash profile #{(:id cover)})]
        (t/is (nil? (:error out)))
        (th/run-task! :delete-object (first (vals (get-pending-deletes))))
        (run-restore (get-pending-restore))
        (t/is (= [:end #{(:id cover)}] (last (th/consume-sse (:result out)))))
        (t/is (some? (db/get* th/*system* :file {:id (:id cover)})))
        (t/is (nil? (db/get* th/*system* :file {:id (:id icons)})))))))

(t/deftest delete-object-team-cascade-emits-event
  ;; The cascade marks the team, its projects and their files; the event
  ;; carries every affected id so a projection can follow without reading
  ;; production tables.
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config (conj cf/flags :nexus)
      (let [profile    (th/create-profile* 1 {:is-active true})
            team       (th/create-team* 91 {:profile-id (:id profile)})
            project    (th/create-project* 91 {:profile-id (:id profile)
                                               :team-id (:id team)})
            file       (th/create-file* 91 {:profile-id (:id profile)
                                            :project-id (:id project)})
            deleted-at (ct/now)]
        (th/run-task! :delete-object {:object :team
                                      :id (:id team)
                                      :deleted-at deleted-at})
        (t/is (some? (:deleted-at (th/db-get :team {:id (:id team)}
                                             {::db/remove-deleted false}))))
        (t/is (some? (:deleted-at (th/db-get :project {:id (:id project)}
                                             {::db/remove-deleted false}))))
        (t/is (some? (:deleted-at (th/db-get :file {:id (:id file)}
                                             {::db/remove-deleted false}))))
        (let [events (cascade-events audit-mock)]
          (t/is (= 1 (count events)))
          (t/is (= "action" (:type (first events))))
          (let [props (:props (first events))]
            (t/is (= "team" (name (:object props))))
            (t/is (= (:id team) (:id props)))
            (t/is (= deleted-at (:deleted-at props)))
            ;; Flat team ids identify related teams; affected objects
            ;; live under `:objects`.
            (t/is (= #{:object :id :deleted-at :team-ids :objects}
                     (set (keys props))))
            ;; Flat team ids for team-keyed consumers, next to the
            ;; per-entity cascade breakdown.
            (t/is (= #{(:id team)} (set (:team-ids props))))
            (t/is (= #{(:id team)} (set (get-in props [:objects :team-ids]))))
            (t/is (= #{(:default-project-id team) (:id project)}
                     (set (get-in props [:objects :project-ids]))))
            (t/is (= #{(:id file)} (set (get-in props [:objects :file-ids]))))))))))

(t/deftest delete-object-file-cascade-emits-event
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config (conj cf/flags :nexus)
      (let [profile    (th/create-profile* 1 {:is-active true})
            team       (th/create-team* 92 {:profile-id (:id profile)})
            project    (th/create-project* 92 {:profile-id (:id profile)
                                               :team-id (:id team)})
            file       (th/create-file* 92 {:profile-id (:id profile)
                                            :project-id (:id project)})]
        (t/is (th/success? (th/command! {::th/type :delete-file
                                         ::rpc/profile-id (:id profile)
                                         :id (:id file)})))
        (th/run-pending-jobs)
        (let [events (cascade-events audit-mock)]
          (t/is (= 1 (count events)))
          (t/is (= "action" (:type (first events))))
          (let [props (:props (first events))]
            (t/is (= "file" (name (:object props))))
            (t/is (= (:id file) (:id props)))
            (t/is (= [] (get-in props [:objects :team-ids])))
            (t/is (= [] (get-in props [:objects :project-ids])))
            (t/is (= [(:id file)] (get-in props [:objects :file-ids])))
            (t/is (= #{(:id team)} (set (:team-ids props))))))))))

(defn- get-deadline
  [table where]
  (:deleted-at (th/db-get table where {::db/remove-deleted false})))

(t/deftest queued-file-deletion-matches-a-legacy-timestamp
  (let [profile   (th/create-profile* 1 {:is-active true})
        file-id   (:id (th/create-file* 1 {:profile-id (:id profile)
                                           :project-id (:default-project-id profile)}))
        requested (ct/inst "2025-10-31T00:00:00.123456789Z")
        main      {:file-id file-id :id file-id}]
    ;; The old purge RPC queued the original timestamp rather than the
    ;; value stored by PostgreSQL, which has microsecond precision.
    (th/db-update! :file {:deleted-at requested} {:id file-id})
    (jobs/submit th/*system* {::jobs/name :delete-object
                              ::jobs/params {:object :file :id file-id :deleted-at requested}})
    (let [deadline (get-deadline :file {:id file-id})]
      (t/is (not= requested deadline))
      (th/run-pending-jobs)
      (t/testing "the trash dates the file, not its main payload"
        (t/is (= deadline (get-deadline :file {:id file-id})))
        (t/is (nil? (get-deadline :file-data main)))))))

(t/deftest queued-project-deletion-matches-a-legacy-timestamp
  (let [profile   (th/create-profile* 1)
        project   (th/create-project* 1 {:profile-id (:id profile)
                                         :team-id (:default-team-id profile)})
        file      (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
        requested (ct/inst "2025-10-31T00:00:00.123456789Z")]
    (th/db-update! :project {:deleted-at requested} {:id (:id project)})
    (jobs/submit th/*system* {::jobs/name :delete-object
                              ::jobs/params {:object :project :id (:id project) :deleted-at requested}})
    (let [deadline (get-deadline :project {:id (:id project)})]
      (t/is (not= requested deadline))
      (th/run-pending-jobs)
      (t/is (= deadline (get-deadline :file {:id (:id file)}))))))

(t/deftest project-cascade-leaves-the-children-schedules-alone
  (let [profile  (th/create-profile* 1 {:is-active true})
        project  (th/create-project* 1 {:profile-id (:id profile)
                                        :team-id (:default-team-id profile)})
        file-id  (:id (th/create-file* 1 {:profile-id (:id profile)
                                          :project-id (:id project)}))
        revision {:file-id file-id :id (uuid/next)}
        legacy   {:file-id file-id :id (uuid/next)}
        snapshot {:file-id file-id :id (uuid/next)}
        manual   {:file-id file-id :id (uuid/next)}
        now      (ct/inst "2025-10-31T00:00:00Z")
        earlier  (ct/plus now (ct/duration {:days 1}))
        old-date (ct/plus now (ct/duration {:hours 1}))
        snap-date (ct/plus now (ct/duration {:days 2}))]
    (th/db-insert! :file-change (assoc revision :revn 1 :kind 2 :updated-at now))
    (th/db-insert! :file-data (assoc revision :type "revision"))
    (th/db-insert! :file-change (assoc legacy :revn 2 :kind 2 :deleted-at old-date))
    (th/db-insert! :file-change (assoc snapshot :kind 1 :label "System" :deleted-at snap-date))
    (th/db-insert! :file-data (assoc snapshot :type "snapshot" :deleted-at snap-date))
    (th/db-insert! :file-change (assoc manual :kind 1 :label "Manual" :revn 2))
    (th/db-insert! :file-data (assoc manual :type "snapshot"))
    (th/db-update! :file {:deleted-at earlier} {:id file-id})
    (binding [ct/*clock* (ct/fixed-clock now)]
      (t/is (th/success? (th/command! {::th/type :delete-project
                                       ::rpc/profile-id (:id profile)
                                       :id (:id project)})))
      (t/is (ct/is-after? (get-deadline :project {:id (:id project)}) earlier))
      (t/is (nil? (get-deadline :file-change revision)))
      (t/is (nil? (get-deadline :file-data revision))))
    (let [job-time (ct/plus now (ct/duration {:minutes 1}))]
      (binding [ct/*clock* (ct/fixed-clock job-time)]
        (th/run-pending-jobs))
      (t/is (= earlier (get-deadline :file {:id file-id})))
      (t/testing "the cascade dates the file and leaves every child alone"
        (t/is (nil? (get-deadline :file-change revision)))
        (t/is (nil? (get-deadline :file-data revision)))
        (t/is (= now (:updated-at (th/db-get :file-change revision {::db/remove-deleted false}))))
        (t/is (= old-date (get-deadline :file-change legacy)))
        (t/is (= snap-date (get-deadline :file-change snapshot)))
        (t/is (= snap-date (get-deadline :file-data snapshot)))
        (t/is (nil? (get-deadline :file-change manual)))
        (t/is (nil? (get-deadline :file-data manual)))))
    (binding [ct/*clock* (ct/fixed-clock (ct/plus now (ct/duration {:hours 2})))]
      (let [out (th/command! {::th/type :permanently-delete-team-files
                              ::rpc/profile-id (:id profile)
                              :team-id (:default-team-id profile)
                              :ids #{file-id}})]
        (t/is (th/success? out))
        (th/consume-sse (:result out)))
      (th/run-pending-jobs)
      (t/testing "the purge dates the file and leaves its children alone too"
        (t/is (= (ct/now) (get-deadline :file {:id file-id})))
        (t/is (nil? (get-deadline :file-change revision)))
        (t/is (nil? (get-deadline :file-data revision)))
        (t/is (= snap-date (get-deadline :file-change snapshot))))
      (th/run-legacy-objects-gc {})
      (t/testing "the collector takes the children with the expired file"
        (t/is (nil? (th/db-get :file-change {:id (:id revision)} {::db/remove-deleted false})))
        (t/is (nil? (th/db-get :file-data {:file-id file-id :id (:id revision)}
                               {::db/remove-deleted false})))
        (t/is (nil? (th/db-get :file-change {:id (:id manual)} {::db/remove-deleted false})))
        (t/is (nil? (th/db-get :file {:id file-id} {::db/remove-deleted false})))))))

(t/deftest delete-object-missing-row-emits-nothing
  ;; A cascade over an unknown id marks nothing, so there is nothing to report.
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config (conj cf/flags :nexus)
      (th/run-task! :delete-object {:object :team
                                    :id (uuid/next)
                                    :deleted-at (ct/now)})
      (t/is (empty? (:call-args-list @audit-mock))))))

(t/deftest delete-object-snapshot-emits-nothing
  ;; Snapshots have no projection table; their cascade stays silent.
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config (conj cf/flags :nexus)
      (th/run-task! :delete-object {:object :snapshot
                                    :id (uuid/next)
                                    :file-id (uuid/next)
                                    :deleted-at (ct/now)})
      (t/is (empty? (:call-args-list @audit-mock))))))
