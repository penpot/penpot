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
   [app.db :as db]
   [app.features.file-lifecycle :as lifecycle]
   [app.rpc :as rpc]
   [app.rpc.commands.management :as mgmt]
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
  [parent]
  (let [{:keys [file-id project-id team-id]} (create-file-path)
        id       (if (= parent :project) project-id team-id)
        original bfc/get-file
        loads    (atom 0)]
    (th/db-update! parent {:deleted-at (ct/now)} {:id id})
    (with-redefs [bfc/get-file (fn [& args]
                                 (swap! loads inc)
                                 (apply original args))]
      (t/is (false? (th/run-legacy-file-gc {:file-id file-id})))
      (t/is (zero? @loads))
      (t/is (false? (:has-media-trimmed (th/db-get :file {:id file-id})))))))

(t/deftest live-path-is-trimmed
  (let [{:keys [file-id]} (create-file-path)]
    (t/is (true? (th/run-legacy-file-gc {:file-id file-id})))
    (t/is (true? (:has-media-trimmed (th/db-get :file {:id file-id}))))))

(t/deftest deleted-project-path-is-skipped
  (assert-deleted-parent-skipped :project))

(t/deftest deleted-team-path-is-skipped
  (assert-deleted-parent-skipped :team))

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
    (t/is (false? (th/run-legacy-file-gc {:file-id (:id file)})))
    (t/is (false? (:has-media-trimmed (th/db-get :file {:id (:id file)}))))))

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
    (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))
    (th/db-update! :file {:has-media-trimmed false} {:id (:id file)})
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id (:id owner)})
    (let [loaded (atom false)]
      (with-redefs [bfc/get-file (fn [& _] (reset! loaded true))]
        (t/is (false? (th/run-legacy-file-gc {:file-id (:id file)}))))
      (t/is (false? @loaded)))
    (t/is (false? (:has-media-trimmed (th/db-get :file {:id (:id file)}))))))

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

(t/deftest stale-revision-is-skipped
  (let [{:keys [file-id]} (create-file-path)
        revn (:revn (th/db-get :file {:id file-id}))]
    (th/db-update! :file {:revn (inc revn)} {:id file-id})
    (t/is (false? (th/run-legacy-file-gc {:file-id file-id :revn revn})))
    (t/is (false? (:has-media-trimmed (th/db-get :file {:id file-id}))))))

(t/deftest busy-team-is-retryable
  (let [{:keys [file-id team-id]} (create-file-path)]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/exec-one! conn ["SELECT id FROM team WHERE id = ? FOR SHARE" team-id])
                  (assert-retryable-gc file-id)))))

(t/deftest advisory-lock-alone-does-not-block-repair
  (let [{:keys [file-id team-id]} (create-file-path)]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (lifecycle/lock-team-library-links conn team-id)
                  (t/is (true? (th/run-legacy-file-gc {:file-id file-id})))))
    (t/is (true? (:has-media-trimmed (th/db-get :file {:id file-id}))))))

(t/deftest migration-excludes-library-writers-in-other-projects
  (let [profile    (th/create-profile* 1)
        owner      {:profile-id (:id profile)}
        source     (assoc owner :team-id (:default-team-id profile))
        dest       (th/create-team* 2 owner)
        project-b  (th/create-project* 2 source)
        project-c  (th/create-project* 3 source)
        a          (:id (th/create-file* 1 (assoc owner :project-id (:default-project-id profile))))
        b          (:id (th/create-file* 2 (assoc owner :project-id (:id project-b) :is-shared true)))
        c          (:id (th/create-file* 3 (assoc owner :project-id (:id project-c) :is-shared true)))
        relation   {:file-id b :library-file-id c}
        params     {::rpc/profile-id (:id profile) :file-id b :library-id c}
        link       #(th/command-raw! (assoc params ::th/type :link-file-to-library))
        unlink     #(th/command-raw! (assoc params ::th/type :unlink-file-from-library))
        move       #(db/tx-run! th/*system* mgmt/move-project
                                (assoc owner :project-id (:id project-c) :team-id (:id dest)))
        resolve-fn bfc/get-resolved-file-libraries
        loaded     (atom nil)]
    (th/link-file-to-library* {:file-id a :library-id b})
    (th/link-file-to-library* {:file-id b :library-id c})
    (th/db-delete! :file-migration {:file-id a :name "0045-convert-component-overrides"})
    (with-redefs [bfc/get-resolved-file-libraries
                  (fn [cfg file]
                    (let [libs (resolve-fn cfg file)]
                      (when (= a (:id file))
                        (t/is (thrown? SQLTransientException (link)))
                        (t/is (thrown? SQLTransientException (unlink)))
                        (t/is (thrown? SQLTransientException (move)))
                        (reset! loaded (:id (get libs c))))
                      libs))]
      (t/is (true? (th/run-legacy-file-gc {:file-id a}))))
    (t/is (= c @loaded))
    (t/is (some? (th/db-get :file-library-rel relation)))
    (t/is (= (:team-id source) (:team-id (th/db-get :project {:id (:id project-c)}))))
    (unlink)
    (t/is (nil? (th/db-get :file-library-rel relation)))
    (move)
    (t/is (= (:id dest) (:team-id (th/db-get :project {:id (:id project-c)}))))))

(defn- update-file
  [profile-id file-id changes]
  (let [result (th/command! {::th/type :update-file-v2
                             ::rpc/profile-id profile-id
                             :id file-id
                             :session-id (uuid/random)
                             :revn 0 :vern 0
                             :features cfeat/supported-features
                             :commits [(th/editor-commit changes)]})]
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
