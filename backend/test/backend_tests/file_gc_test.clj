;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.file-gc-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.time :as ct]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-model :as deletion-model]
   [app.features.library-purge :as libraries]
   [app.rpc :as rpc]
   [app.tasks.file-gc :as file-gc]
   [backend-tests.helpers :as th]
   [clojure.test :as t])
  (:import
   java.sql.SQLException
   java.sql.SQLTransientException))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- create-file-path
  []
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:id project)})]
    {:file-id (:id file) :project-id (:id project) :team-id (:default-team-id profile)}))

(defn- assert-deleted-parent-skipped
  [parent flags]
  (let [{:keys [file-id project-id team-id]} (create-file-path)
        id       (if (= parent :project) project-id team-id)
        original bfc/get-file
        loads    (atom 0)]
    (th/db-update! parent {:deleted-at (ct/now)} {:id id})
    (with-redefs [cf/flags flags
                  bfc/get-file (fn [& args]
                                 (swap! loads inc)
                                 (apply original args))]
      (t/is (false? (th/run-legacy-file-gc {:file-id file-id})))
      (t/is (zero? @loads))
      (t/is (false? (:has-media-trimmed (th/db-get :file {:id file-id})))))))

(t/deftest live-path-is-trimmed
  (let [{:keys [file-id]} (create-file-path)]
    (t/is (true? (th/run-legacy-file-gc {:file-id file-id})))
    (t/is (true? (:has-media-trimmed (th/db-get :file {:id file-id}))))))

(t/deftest deleted-project-with-preservation-disabled
  (assert-deleted-parent-skipped :project (disj cf/flags :preserve-deleted-libraries)))

(t/deftest deleted-team-with-preservation-disabled
  (assert-deleted-parent-skipped :team (disj cf/flags :preserve-deleted-libraries)))

(t/deftest deleted-project-with-preservation-enabled
  (assert-deleted-parent-skipped :project (conj cf/flags :preserve-deleted-libraries :root-only-deletion)))

(t/deftest deleted-team-with-preservation-enabled
  (assert-deleted-parent-skipped :team (conj cf/flags :preserve-deleted-libraries :root-only-deletion)))

(defn- lock-state
  [query id]
  (try
    (db/tx-run! th/*system* (fn [{:keys [::db/conn]}]
                              (db/exec-one! conn [query id])))
    nil
    (catch SQLException cause
      (.getSQLState cause))))

(t/deftest gc-locks-parents-before-loading-file
  (let [{:keys [file-id project-id team-id]} (create-file-path)
        original bfc/get-file
        observed (atom nil)]
    (with-redefs [bfc/get-file
                  (fn [& args]
                    (reset! observed
                            [(lock-state "SELECT id FROM project WHERE id = ? FOR UPDATE NOWAIT" project-id)
                             (lock-state "SELECT id FROM team WHERE id = ? FOR UPDATE NOWAIT" team-id)])
                    (apply original args))]
      (t/is (true? (th/run-legacy-file-gc {:file-id file-id}))))
    (t/is (= ["55P03" "55P03"] @observed))))

(t/deftest locked-file-is-skipped
  (let [{:keys [file-id]} (create-file-path)]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/exec-one! conn ["SELECT id FROM file WHERE id = ? FOR UPDATE" file-id])
                  (t/is (false? (th/run-legacy-file-gc {:file-id file-id})))))
    (t/is (false? (:has-media-trimmed (th/db-get :file {:id file-id}))))))

(defn- assert-retryable-gc
  [file-id]
  (t/is (thrown? SQLTransientException
                 (db/tx-run! th/*system*
                             (fn [cfg]
                               (file-gc/get-file cfg {:file-id file-id}))))))

(t/deftest busy-parent-is-retryable
  (let [{:keys [file-id project-id]} (create-file-path)]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/exec-one! conn ["SELECT id FROM project WHERE id = ? FOR UPDATE" project-id])
                  (assert-retryable-gc file-id)))
    (t/is (false? (:has-media-trimmed (th/db-get :file {:id file-id}))))))

(t/deftest root-only-deleted-sole-owner-protects-live-file
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    (th/db-update! :profile {:deleted-at (ct/in-future "24h")} {:id (:id profile)})
    (deletion-model/record th/*system* :profile (:id profile))
    (with-redefs [cf/flags (disj cf/flags :root-only-deletion)]
      (t/is (false? (th/run-legacy-file-gc {:file-id (:id file)})))
      (t/is (false? (:has-media-trimmed (th/db-get :file {:id (:id file)})))))))

(t/deftest busy-owner-profile-is-retryable
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/exec-one! conn ["SELECT id FROM profile WHERE id = ? FOR UPDATE" (:id profile)])
                  (assert-retryable-gc (:id file))))
    (t/is (false? (:has-media-trimmed (th/db-get :file {:id (:id file)}))))))

(t/deftest root-only-deleted-owner-does-not-hide-shared-team
  (let [owner  (th/create-profile* 1)
        member (th/create-profile* 2)
        file   (th/create-file* 1 {:profile-id (:id owner)
                                   :project-id (:default-project-id owner)})]
    (th/db-insert! :team-profile-rel {:team-id (:default-team-id owner)
                                      :profile-id (:id member)})
    (th/db-update! :profile {:deleted-at (ct/in-future "24h")} {:id (:id owner)})
    (deletion-model/record th/*system* :profile (:id owner))
    (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))))

(t/deftest gc-locks-membership-and-owner-before-loading
  (let [owner    (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id owner)
                                     :project-id (:default-project-id owner)})
        original bfc/get-file
        observed (atom nil)]
    (with-redefs [bfc/get-file
                  (fn [& args]
                    (reset! observed
                            [(lock-state "SELECT id FROM team WHERE id = ? FOR KEY SHARE NOWAIT"
                                         (:default-team-id owner))
                             (lock-state "SELECT id FROM team_profile_rel WHERE team_id = ? FOR UPDATE NOWAIT"
                                         (:default-team-id owner))
                             (lock-state "SELECT id FROM profile WHERE id = ? FOR UPDATE NOWAIT"
                                         (:id owner))])
                    (apply original args))]
      (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)}))))
    (t/is (= ["55P03" "55P03" "55P03"] @observed))))

(t/deftest busy-library-graph-is-retryable
  (let [{:keys [file-id team-id]} (create-file-path)]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (libraries/lock-team-graph conn team-id)
                  (assert-retryable-gc file-id)))
    (t/is (false? (:has-media-trimmed (th/db-get :file {:id file-id}))))))

(defn- update-file
  [profile-id file-id changes]
  (let [result (th/command! {::th/type :update-file
                             ::rpc/profile-id profile-id
                             :id file-id
                             :session-id (uuid/random)
                             :revn 0 :vern 0
                             :features cfeat/supported-features
                             :changes changes})]
    (t/is (nil? (:error result)))))

(defn- make-component-usage
  [page-id shape-id library-id component-id main?]
  {:type :add-obj :page-id page-id :id shape-id
   :parent-id uuid/zero :frame-id uuid/zero :components-v2 true
   :obj (cts/setup-shape {:id shape-id :name "Board" :frame-id uuid/zero
                          :parent-id uuid/zero :type :frame :main-instance main?
                          :component-root true :component-file library-id
                          :component-id component-id})})

(defn- assert-consumer-keeps-component
  [indirect? marked?]
  (let [profile    (th/create-profile* 1)
        profile-id (:id profile)
        project-id (:default-project-id profile)
        library    (th/create-file* 1 {:profile-id profile-id :project-id project-id :is-shared true})
        consumer   (th/create-file* 2 {:profile-id profile-id :project-id project-id})
        library-id (:id library)
        component  (uuid/random)
        master     (uuid/random)
        instance   (uuid/random)
        lib-page   (first (get-in library [:data :pages]))
        user-page  (first (get-in consumer [:data :pages]))]
    (if indirect?
      (let [middle (th/create-file* 3 {:profile-id profile-id :project-id project-id :is-shared true})]
        (th/link-file-to-library* {:file-id (:id middle) :library-id library-id})
        (th/link-file-to-library* {:file-id (:id consumer) :library-id (:id middle)}))
      (th/link-file-to-library* {:file-id (:id consumer) :library-id library-id}))
    (update-file profile-id library-id
                 [(make-component-usage lib-page master library-id component true)
                  {:type :add-component :path "" :name "Board" :main-instance-id master
                   :main-instance-page lib-page :id component :anotation nil}])
    (update-file profile-id (:id consumer)
                 [(make-component-usage user-page instance library-id component false)])
    (update-file profile-id library-id
                 [{:type :del-component :id component}
                  {:type :del-obj :page-id lib-page :id master :ignore-touched true}])
    (when marked?
      (th/db-update! :file {:deleted-at (ct/in-future "24h")} {:id (:id consumer)}))
    (t/is (true? (th/run-legacy-file-gc {:file-id library-id})))
    (let [file (bfc/get-file th/*system* library-id :realize? true :read-only? true)]
      (t/is (true? (get-in file [:data :components component :deleted]))))))

(t/deftest marked-direct-consumer-keeps-deleted-component
  (assert-consumer-keeps-component false true))

(t/deftest indirect-consumer-keeps-deleted-component
  (assert-consumer-keeps-component true false))

(t/deftest marked-indirect-consumer-keeps-deleted-component
  (assert-consumer-keeps-component true true))
