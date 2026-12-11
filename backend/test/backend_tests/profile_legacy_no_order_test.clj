;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.profile-legacy-no-order-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-model :as deletion-model]
   [app.features.deletion-order :as orders]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- get-row [table id]
  (th/db-get table {:id id} {::db/remove-deleted false}))

(defn- mark-due [id]
  (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id id}))

(defn- verify-handoff []
  (let [profile    (th/create-profile* 1)
        id         (:id profile)
        team-id    (:default-team-id profile)
        project-id (:default-project-id profile)
        team       (th/create-team* 2 {:profile-id id})
        earlier    (ct/in-past "2h")]
    (mark-due id)
    (th/db-update! :team {:deleted-at earlier} {:id (:id team)})
    (let [deadline (:deleted-at (get-row :team (:id team)))]
      (t/is (= {:deleted true} (th/run-legacy-purge :profile id)))
      (t/is (nil? (get-row :profile id)))
      (let [handoff (th/db-get :profile-purge-target {:profile-id id :team-id team-id})
            other   (th/db-get :profile-purge-target {:profile-id id :team-id (:id team)})
            order   (orders/get-deletion-order th/*system* :team team-id)]
        (t/is (= project-id (:default-project-id handoff)))
        (t/is (= id (:root-id order)))
        (t/is (= (:generation order) (:generation handoff) (:generation other)))
        (t/is (= deadline (:deleted-at (get-row :team (:id team)))))
        (t/is (some? (:deleted-at (get-row :project project-id))))))))

(t/deftest legacy-handoff-with-generations-enabled
  (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
    (verify-handoff)))

(t/deftest legacy-handoff-with-generations-disabled
  (with-redefs [cf/flags (disj cf/flags :deletion-generations)]
    (verify-handoff)))

(t/deftest legacy-purge-detaches-owned-job
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        job-id  (th/create-job* :export-binfile {:profile-id id})]
    (mark-due id)
    (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
      (t/is (= {:deleted true} (th/run-legacy-purge :profile id))))
    (t/is (nil? (get-row :profile id)))
    (t/is (nil? (:profile-id (get-row :job job-id))))
    (t/is (true? (:is-user-job (get-row :job job-id))))))

(t/deftest shared-owned-team-blocks-handoff
  (let [profile (th/create-profile* 1)
        other   (th/create-profile* 2)
        id      (:id profile)
        team-id (:default-team-id profile)]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id other) :can-edit true})
    (mark-due id)
    (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
      (t/is (= {:deleted false :blocked "owned-team-has-participants"} (th/run-legacy-purge :profile id))))
    (t/is (some? (get-row :profile id)))
    (t/is (nil? (:deleted-at (get-row :team team-id))))
    (t/is (empty? (th/db-query :profile-purge-target {:profile-id id})))))

(t/deftest lost-default-ownership-blocks-handoff
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:default-team-id profile)]
    (mark-due id)
    (th/db-update! :team-profile-rel {:is-owner false} {:team-id team-id :profile-id id})
    (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
      (t/is (= {:deleted false :blocked "unverified-defaults"} (th/run-legacy-purge :profile id))))
    (t/is (some? (get-row :profile id)))
    (t/is (nil? (:deleted-at (get-row :team team-id))))
    (t/is (empty? (th/db-query :profile-purge-target {:profile-id id})))))

(t/deftest independent-marked-team-keeps-its-order
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:id (th/create-team* 2 {:profile-id id}))
        order   {:root-type :team :root-id team-id :generation (uuid/next)}]
    (mark-due id)
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (orders/record-order th/*system* :team team-id order)
    (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
      (t/is (= {:deleted true} (th/run-legacy-purge :profile id))))
    (t/is (= (:generation order) (:generation (orders/get-deletion-order th/*system* :team team-id))))
    (t/is (nil? (th/db-get :profile-purge-target {:profile-id id :team-id team-id})))))

(t/deftest legacy-profile-preserves-root-only-default-team
  (let [{:keys [id default-team-id default-project-id]} (th/create-profile* 1)
        file (:id (th/create-file* 1 {:profile-id id :project-id default-project-id}))]
    (mark-due id)
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/update! cfg :team {:deleted-at (ct/in-past "1h")} {:id default-team-id})
                  (deletion-model/record cfg :team default-team-id)))
    (with-redefs [cf/flags #{}]
      (t/is (= {:deleted true} (th/run-legacy-purge :profile id))))
    (t/is (nil? (get-row :profile id)))
    (t/is (deletion-model/registered? th/*system* :team default-team-id))
    (t/is (nil? (orders/get-deletion-order th/*system* :team default-team-id)))
    (t/is (nil? (orders/get-deletion-order th/*system* :project default-project-id)))
    (t/is (nil? (th/db-get :profile-purge-target {:profile-id id :team-id default-team-id})))
    (t/is (nil? (:deleted-at (get-row :project default-project-id))))
    (t/is (nil? (:deleted-at (get-row :file file))))))

(t/deftest legacy-profile-handoff-excludes-independent-root-only-team
  (let [{:keys [id default-team-id]} (th/create-profile* 1)
        team-id (:id (th/create-team* 2 {:profile-id id}))
        project-id (:id (th/create-project* 2 {:profile-id id :team-id team-id}))]
    (mark-due id)
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/update! cfg :team {:deleted-at (ct/in-past "1h")} {:id team-id})
                  (deletion-model/record cfg :team team-id)))
    (with-redefs [cf/flags #{}]
      (t/is (= {:deleted true} (th/run-legacy-purge :profile id))))
    (t/is (some? (th/db-get :profile-purge-target {:profile-id id :team-id default-team-id})))
    (t/is (nil? (th/db-get :profile-purge-target {:profile-id id :team-id team-id})))
    (t/is (nil? (orders/get-deletion-order th/*system* :team team-id)))
    (t/is (nil? (:deleted-at (get-row :project project-id))))
    (t/is (deletion-model/registered? th/*system* :team team-id))))

(t/deftest handoff-holds-ownership-lock-through-profile-delete
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:default-team-id profile)
        delete  db/delete!
        state   (atom nil)]
    (mark-due id)
    (with-redefs [cf/flags (conj cf/flags :deletion-generations)
                  db/delete! (fn [cfg table where & opts]
                               (when (and (= :profile table) (= {:id id} where))
                                 (reset! state
                                         (try
                                           (db/tx-run! th/*system*
                                                       #(db/exec-one! %
                                                                      ["SELECT 1 FROM team_profile_rel WHERE team_id = ? AND profile_id = ? FOR UPDATE NOWAIT"
                                                                       team-id id]))
                                           (catch java.sql.SQLException cause
                                             (.getSQLState cause)))))
                               (apply delete cfg table where opts))]
      (t/is (= {:deleted true} (th/run-legacy-purge :profile id))))
    (t/is (= "55P03" @state))
    (t/is (some? (th/db-get :profile-purge-target {:profile-id id :team-id team-id})))))

(t/deftest future-and-restored-profiles-are-not-processed
  (let [future   (th/create-profile* 1)
        restored (th/create-profile* 2)]
    (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id (:id future)})
    (mark-due (:id restored))
    (th/db-update! :profile {:deleted-at nil} {:id (:id restored)})
    (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
      (t/is (= {:deleted false} (th/run-legacy-purge :profile (:id future))))
      (t/is (= {:deleted false} (th/run-legacy-purge :profile (:id restored)))))
    (t/is (some? (get-row :profile (:id future))))
    (t/is (some? (get-row :profile (:id restored))))))

(t/deftest root-only-marker-blocks-legacy-handoff
  (let [profile (th/create-profile* 1)
        id      (:id profile)]
    (mark-due id)
    (deletion-model/record th/*system* :profile id)
    (with-redefs [cf/flags (conj (disj cf/flags :root-only-deletion) :deletion-generations)]
      (t/is (= {:deleted false :blocked "root-only-profile"} (th/run-legacy-purge :profile id))))
    (t/is (some? (get-row :profile id)))
    (t/is (nil? (:deleted-at (get-row :team (:default-team-id profile)))))))

(t/deftest foreign-profile-order-blocks-handoff
  (let [profile (th/create-profile* 1)
        id      (:id profile)]
    (mark-due id)
    (orders/record-order th/*system* :profile id
                         {:root-type :team :root-id (uuid/next) :generation (uuid/next)})
    (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
      (t/is (= {:deleted false} (th/run-legacy-purge :profile id))))
    (t/is (some? (get-row :profile id)))
    (t/is (empty? (th/db-query :profile-purge-target {:profile-id id})))))

(t/deftest failed-profile-delete-rolls-back-legacy-handoff
  (let [profile      (th/create-profile* 1)
        id           (:id profile)
        team-id      (:default-team-id profile)
        delete       db/delete!
        handoff-seen (atom false)]
    (mark-due id)
    (with-redefs [cf/flags (conj cf/flags :deletion-generations)
                  db/delete! (fn [cfg table where & opts]
                               (if (and (= :profile table) (= {:id id} where))
                                 (do (reset! handoff-seen
                                             (some? (db/get* cfg :profile-purge-target {:team-id team-id})))
                                     (throw (ex-info "rollback" {})))
                                 (apply delete cfg table where opts)))]
      (t/is (nil? (th/run-legacy-purge :profile id))))
    (t/is @handoff-seen)
    (t/is (some? (get-row :profile id)))
    (t/is (nil? (:deleted-at (get-row :team team-id))))
    (t/is (nil? (orders/get-deletion-order th/*system* :team team-id)))
    (t/is (empty? (th/db-query :profile-purge-target {:profile-id id})))))
