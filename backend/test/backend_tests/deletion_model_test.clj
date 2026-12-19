;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.deletion-model-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.deletion-model :as model]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(t/deftest profile-deletion-and-restore-visibility-roll-back-with-the-caller
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:default-team-id profile)]
    (db/tx-run! (assoc th/*system* ::db/rollback true)
                (fn [cfg]
                  (db/update! cfg :profile {:deleted-at (ct/now)} {:id id})
                  (t/is (model/profile-root-hidden-team? cfg team-id))))
    (t/is (not (model/profile-root-hidden-team? th/*system* team-id)))
    (th/db-update! :profile {:deleted-at (ct/now)} {:id id})
    (db/tx-run! (assoc th/*system* ::db/rollback true)
                (fn [cfg]
                  (db/update! cfg :profile {:deleted-at nil} {:id id})
                  (t/is (not (model/profile-root-hidden-team? cfg team-id)))))
    (t/is (model/profile-root-hidden-team? th/*system* team-id))))

(t/deftest deleted-profile-hides-sole-owned-teams
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)]
    (t/is (not (model/profile-root-hidden-team? th/*system* team-id)))
    (th/db-update! :profile {:deleted-at (ct/now)} {:id (:id profile)})
    (t/is (= #{team-id}
             (model/get-profile-root-hidden-team-ids th/*system* [team-id (uuid/next)])))
    (t/is (model/profile-root-hidden-team? th/*system* team-id))
    (t/is (empty? (model/get-profile-root-hidden-team-ids th/*system* [])))))

(t/deftest lock-team-visibility-requires-a-live-team
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)]
    (t/is (= team-id (db/tx-run! th/*system*
                                 (fn [{:keys [::db/conn]}]
                                   (:id (model/lock-team-visibility conn team-id))))))
    (th/db-update! :team {:deleted-at (ct/now)} {:id team-id})
    (t/is (nil? (db/tx-run! th/*system*
                            (fn [{:keys [::db/conn]}]
                              (model/lock-team-visibility conn team-id)))))))

(t/deftest lock-team-visibility-holds-the-team-lock
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (t/is (= team-id (:id (model/lock-team-visibility conn team-id))))
                  (let [attempt (future
                                  (try
                                    (db/tx-run! th/*system*
                                                #(db/exec-one! % ["SELECT id FROM team WHERE id = ? FOR UPDATE NOWAIT" team-id]))
                                    :unblocked
                                    (catch java.sql.SQLException e
                                      (.getSQLState e))))]
                    (t/is (= "55P03" (deref attempt 5000 ::timeout))))))))

(t/deftest restoring-profile-reveals-its-team
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id (:id profile)})
    (t/is (model/profile-root-hidden-team? th/*system* team-id))
    (th/db-update! :profile {:deleted-at nil} {:id (:id profile)})
    (t/is (not (model/profile-root-hidden-team? th/*system* team-id)))))

(t/deftest shared-team-visibility-tracks-current-membership
  (let [owner   (th/create-profile* 1)
        member  (th/create-profile* 2)
        team-id (:default-team-id owner)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id (:id owner)})
    (t/is (model/profile-root-hidden-team? th/*system* team-id))
    (th/create-team-role* {:team-id team-id :profile-id (:id member) :role :editor})
    (t/is (not (model/profile-root-hidden-team? th/*system* team-id)))
    (db/exec-one! th/*system* ["DELETE FROM team_profile_rel WHERE team_id = ? AND profile_id = ?"
                               team-id (:id member)])
    (t/is (model/profile-root-hidden-team? th/*system* team-id))))

(t/deftest deleted-non-owner-does-not-hide-team
  (let [owner   (th/create-profile* 1)
        member  (th/create-profile* 2)
        team-id (:default-team-id owner)]
    (th/create-team-role* {:team-id team-id :profile-id (:id member) :role :editor})
    (th/db-update! :profile {:deleted-at (ct/now)} {:id (:id member)})
    (t/is (not (model/profile-root-hidden-team? th/*system* team-id)))
    (db/exec-one! th/*system* ["DELETE FROM team_profile_rel WHERE team_id = ? AND profile_id = ?"
                               team-id (:id owner)])
    (t/is (not (model/profile-root-hidden-team? th/*system* team-id)))))
