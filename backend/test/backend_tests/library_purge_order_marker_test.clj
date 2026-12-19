;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.library-purge-order-marker-test
  (:require
   [app.common.time :as ct]
   [app.db :as db]
   [app.tasks.purge-authorization :as authorization]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(t/deftest team-root-authorizes-only-its-current-due-path
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        project-id (:default-project-id profile)
        params {:team-id team-id :project-id project-id
                :reason {:version 1 :root {:type :team :id team-id}}}]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn] :as cfg}]
                  (db/update! cfg :team {:deleted-at (ct/in-future "1h")} {:id team-id})
                  (t/is (nil? (authorization/get-locked-authorization conn :project params)))
                  (db/update! cfg :team {:deleted-at (ct/in-past "1h")} {:id team-id})
                  (t/is (= project-id (:project-id (authorization/get-locked-authorization conn :project params))))
                  (t/is (nil? (authorization/get-locked-authorization conn :project
                                                                      (assoc-in params [:reason :root :id] (java.util.UUID/randomUUID)))))))))

(t/deftest project-root-rechecks-its-deadline
  (let [profile (th/create-profile* 1)
        project-id (:default-project-id profile)
        params {:project-id project-id
                :reason {:version 1 :root {:type :project :id project-id}}}]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn] :as cfg}]
                  (db/update! cfg :project {:deleted-at (ct/in-past "1h")} {:id project-id})
                  (t/is (= project-id (:project-id (authorization/get-locked-authorization conn :project params))))
                  (db/update! cfg :project {:deleted-at nil} {:id project-id})
                  (t/is (nil? (authorization/get-locked-authorization conn :project params)))
                  (db/update! cfg :project {:deleted-at (ct/in-future "1h")} {:id project-id})
                  (t/is (nil? (authorization/get-locked-authorization conn :project params)))))))
