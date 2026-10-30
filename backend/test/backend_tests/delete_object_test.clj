;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.delete-object-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.rpc :as-alias rpc]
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
      (th/run-task! :objects-gc {})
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
