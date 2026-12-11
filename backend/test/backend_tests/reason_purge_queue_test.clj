;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.reason-purge-queue-test
  (:require
   [app.common.schema :as sm]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.migrations :as migrations]
   [app.tasks.purge-queue :as queue]
   [app.tasks.purge-reason :as reason]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private flags
  [:file-purge-jobs :project-purge-jobs :team-purge-jobs
   :profile-purge-jobs :deletion-generations :preserve-deleted-libraries])

(defn- get-params
  [profile]
  (let [project (:default-project-id profile)]
    {:project-id project
     :reason {:version 1 :root {:type :project :id project}}}))

(defn- schedule
  [params limit]
  (db/tx-run! th/*system* #(queue/schedule-reason-children % :project :file params limit)))

(defn- get-cursors
  []
  (db/exec! th/*system* ["SELECT * FROM reason_purge_scan_cursor"]))

(defn- get-cfg-with-schema
  [job-name schema]
  (let [defs (jobs/get-defs th/*system*)
        def  (assoc (get defs job-name)
                    ::jobs/schema schema
                    ::jobs/validator (sm/validator schema)
                    ::jobs/decoder (sm/decoder schema sm/json-transformer))]
    (assoc th/*system* ::jobs/defs (assoc defs job-name def))))

(defn- get-profile-params
  [profile]
  {:profile-id (:id profile) :reason {:version 1 :root {:type :profile :id (:id profile)}}})

(defn- schedule-profile-teams
  [cfg params limit]
  (db/tx-run! cfg
              (fn [{:keys [::db/conn] :as cfg}]
                (db/exec-one! conn ["SELECT id FROM profile WHERE id = ? FOR UPDATE" (:profile-id params)])
                (queue/schedule-reason-children cfg :profile :team params limit))))

(defn- get-admitted-team-ids
  []
  (set (map #(-> % :params db/decode-json-pgobject :team-id uuid/parse)
            (th/db-query :job {:name "purge-team"}))))

(defn- add-member
  [team-id profile-id]
  (th/db-insert! :team-profile-rel {:team-id team-id :profile-id profile-id}))

(t/deftest migrations-register-ownership-before-continuation-and-child-cursors
  (let [names (mapv :name migrations/migrations)
        index #(.indexOf names %)]
    (t/is (< -1 (index "0171-add-job-ownership")
             (index "0172-add-purge-continuations")
             (index "0173-add-reason-purge-scan-cursors")))))

(t/deftest reason-scopes-have-independent-cursors-and-active-targets
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:default-project-id profile)})
        params  (get-params profile)
        other   {:project-id (:project-id params)
                 :team-id (:default-team-id profile)
                 :reason {:version 1 :root {:type :team :id (:default-team-id profile)}}}]
    (with-redefs [cf/flags (into cf/flags flags)]
      (t/is (= {:scanned 1 :admitted 1} (schedule params 1)))
      (t/is (= {:scanned 1 :admitted 0} (schedule other 1)))
      (t/is (= 2 (count (get-cursors))))
      (let [job (first (th/db-query :job {:name "purge-file"}))]
        (t/is (= (:id file) (-> job :params db/decode-json-pgobject :file-id uuid/parse)))
        (db/update! th/*system* :job {:status "aborted"} {:id (:id job)}))
      (t/is (= {:scanned 1 :admitted 1} (schedule other 1))))))

(t/deftest full-queue-does-not-advance-the-cursor
  (let [profile (th/create-profile* 1)
        params  (get-params profile)]
    (th/create-file* 1 {:profile-id (:id profile) :project-id (:project-id params)})
    (dotimes [_ 32]
      (jobs/submit th/*system* {::jobs/name :purge-file ::jobs/queue :purge
                                ::jobs/params {:file-id (uuid/next) :generation (uuid/next)}}))
    (with-redefs [cf/flags (into cf/flags flags)]
      (t/is (= {:scanned 0 :admitted 0} (schedule params 1))))
    (t/is (empty? (get-cursors)))))

(t/deftest child-jobs-and-cursors-roll-back-together
  (let [profile (th/create-profile* 1)
        params  (get-params profile)]
    (th/create-file* 1 {:profile-id (:id profile) :project-id (:project-id params)})
    (with-redefs [cf/flags (into cf/flags flags)]
      (t/is (thrown? Exception
                     (db/tx-run! th/*system*
                                 (fn [cfg]
                                   (queue/schedule-reason-children cfg :project :file params 1)
                                   (throw (ex-info "rollback" {})))))))
    (t/is (empty? (get-cursors)))
    (t/is (empty? (th/db-query :job {:queue "purge"})))))

(t/deftest active-legacy-file-job-defers-a-reason-job
  (let [profile (th/create-profile* 1)
        params  (get-params profile)
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:project-id params)})
        legacy  {:file-id (:id file) :generation (uuid/next)}]
    (with-redefs [cf/flags (into cf/flags flags)]
      (db/tx-run! th/*system* #(queue/submit-file % legacy))
      (t/is (= {:scanned 1 :admitted 0} (schedule params 1)))
      (let [job (first (th/db-query :job {:name "purge-file"}))]
        (db/update! th/*system* :job {:status "aborted"} {:id (:id job)}))
      (t/is (= {:scanned 1 :admitted 1} (schedule params 1))))
    (t/is (= 2 (count (th/db-query :job {:name "purge-file"}))))))

(t/deftest cursor-wraps-past-active-children-after-restart
  (let [profile (th/create-profile* 1)
        params  (get-params profile)
        files   (mapv #(th/create-file* % {:profile-id (:id profile) :project-id (:project-id params)})
                      (range 3))]
    (with-redefs [cf/flags (into cf/flags flags)]
      (t/is (= {:scanned 1 :admitted 1} (schedule params 1)))
      (t/is (= {:scanned 1 :admitted 1} (schedule params 1)))
      (t/is (= {:scanned 1 :admitted 1} (schedule params 1)))
      (t/is (= {:scanned 1 :admitted 0} (schedule params 1))))
    (let [jobs (th/db-query :job {:name "purge-file"})]
      (t/is (= (set (map :id files))
               (set (map #(-> % :params db/decode-json-pgobject :file-id uuid/parse) jobs)))))))

(t/deftest final-parent-delete-can-retire-all-its-cursors
  (let [profile (th/create-profile* 1)
        params  (get-params profile)]
    (th/create-file* 1 {:profile-id (:id profile) :project-id (:project-id params)})
    (with-redefs [cf/flags (into cf/flags flags)]
      (schedule params 1))
    (t/is (= 1 (count (get-cursors))))
    (db/tx-run! th/*system* #(queue/forget-reason-cursors % :project (:project-id params)))
    (t/is (empty? (get-cursors)))))

(t/deftest team-discovery-preserves-reason-and-team-path
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        params  {:team-id team-id :reason {:version 1 :root {:type :team :id team-id}}}
        cfg     (get-cfg-with-schema :purge-project reason/schema:project-params)]
    (with-redefs [cf/flags (into cf/flags flags)]
      (t/is (= {:scanned 1 :admitted 1}
               (db/tx-run! cfg #(queue/schedule-reason-children % :team :project params 1)))))
    (let [row (first (th/db-query :job {:name "purge-project"}))
          payload (jobs/decode-params (get (::jobs/defs cfg) :purge-project) (:params row))]
      (t/is (= (assoc params :project-id (:default-project-id profile)) payload)))))

(t/deftest profile-discovery-preserves-reason-without-inventing-generation
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        params  {:profile-id id :reason {:version 1 :root {:type :profile :id id}}}
        cfg     (get-cfg-with-schema :purge-team reason/schema:team-params)]
    (with-redefs [cf/flags (into cf/flags flags)]
      (t/is (= {:scanned 1 :admitted 1}
               (db/tx-run! cfg #(queue/schedule-reason-children % :profile :team params 1)))))
    (let [row (first (th/db-query :job {:name "purge-team"}))
          payload (jobs/decode-params (get (::jobs/defs cfg) :purge-team) (:params row))]
      (t/is (= {:team-id (:default-team-id profile) :reason (:reason params)} payload)))))

(t/deftest profile-team-discovery-skips-shared-teams-before-pagination-and-wraps
  (let [owner     (th/create-profile* 1)
        member    (th/create-profile* 2)
        params    (get-profile-params owner)
        cfg       (get-cfg-with-schema :purge-team reason/schema:team-params)
        teams     (sort-by str (mapv #(:id (th/create-team* % {:profile-id (:id owner)})) (range 20)))
        shared    (set (take-nth 2 teams))
        eligible  (set (remove shared teams))]
    (add-member (:default-team-id owner) (:id member))
    (doseq [id shared] (add-member id (:id member)))
    (with-redefs [cf/flags (into cf/flags flags)]
      (t/is (= {:scanned 8 :admitted 8} (schedule-profile-teams cfg params 8)))
      (t/is (= {:scanned 2 :admitted 2} (schedule-profile-teams cfg params 8)))
      (t/is (= eligible (get-admitted-team-ids)))
      (t/is (= {:scanned 8 :admitted 0} (schedule-profile-teams cfg params 8))))))

(t/deftest profile-team-discovery-reflects-ownership-and-membership-changes
  (let [owner    (th/create-profile* 1)
        member   (th/create-profile* 2)
        team-id  (:default-team-id owner)
        params   (get-profile-params owner)
        cfg      (get-cfg-with-schema :purge-team reason/schema:team-params)]
    (add-member team-id (:id member))
    (with-redefs [cf/flags (into cf/flags flags)]
      (t/is (= {:scanned 0 :admitted 0} (schedule-profile-teams cfg params 8)))
      (db/delete! th/*system* :team-profile-rel {:team-id team-id :profile-id (:id member)})
      (db/update! th/*system* :team-profile-rel {:is-owner false} {:team-id team-id :profile-id (:id owner)})
      (t/is (= {:scanned 0 :admitted 0} (schedule-profile-teams cfg params 8)))
      (db/update! th/*system* :team-profile-rel {:is-owner true} {:team-id team-id :profile-id (:id owner)})
      (t/is (= {:scanned 1 :admitted 1} (schedule-profile-teams cfg params 8)))
      (t/is (= #{team-id} (get-admitted-team-ids)))
      (add-member team-id (:id member))
      (t/is (= {:scanned 0 :admitted 0} (schedule-profile-teams cfg params 8))))))

(t/deftest profile-team-discovery-respects-remaining-capacity
  (let [owner   (th/create-profile* 1)
        member  (th/create-profile* 2)
        params  (get-profile-params owner)
        team    (:id (th/create-team* 1 {:profile-id (:id owner)}))
        cfg     (get-cfg-with-schema :purge-team reason/schema:team-params)]
    (add-member (:default-team-id owner) (:id member))
    (dotimes [_ 31]
      (jobs/submit th/*system* {::jobs/name :purge-file ::jobs/queue :purge
                                ::jobs/params {:file-id (uuid/next) :generation (uuid/next)}}))
    (with-redefs [cf/flags (into cf/flags flags)]
      (t/is (= {:scanned 1 :admitted 1} (schedule-profile-teams cfg params 8)))
      (t/is (= #{team} (get-admitted-team-ids)))
      (t/is (= {:scanned 0 :admitted 0} (schedule-profile-teams cfg params 8))))))

(t/deftest team-font-discovery-preserves-reason
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        font-id (uuid/next)
        params  {:team-id team-id :reason {:version 1 :root {:type :team :id team-id}}}
        cfg     (get-cfg-with-schema :purge-team-font-variant reason/schema:font-variant-params)]
    (th/db-insert! :team-font-variant {:id font-id :team-id team-id :font-id (uuid/next)
                                       :font-family "Fixture" :font-weight 400 :font-style "normal"})
    (with-redefs [cf/flags (into cf/flags flags)]
      (t/is (= {:scanned 1 :admitted 1}
               (db/tx-run! cfg #(queue/schedule-reason-children % :team :team-font-variant params 1)))))
    (let [row (first (th/db-query :job {:name "purge-team-font-variant"}))
          payload (jobs/decode-params (get (::jobs/defs cfg) :purge-team-font-variant) (:params row))]
      (t/is (= (assoc params :font-variant-id font-id) payload)))))
