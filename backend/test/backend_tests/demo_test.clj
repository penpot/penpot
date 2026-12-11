;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.demo-test
  (:require
   [app.common.time :as ct]
   [app.db :as db]
   [app.features.deletion-model :as model]
   [app.jobs :as jobs]
   [app.rpc.commands.profile :as profile]
   [app.tasks.demo-purge :as demo-purge]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [integrant.core :as ig]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(t/deftest demo-profile-created-without-deleted-at
  (let [profile (th/create-profile* 999 {:is-demo true})]
    (t/is (true? (:is-demo profile)))
    (t/is (nil? (:deleted-at profile)))
    (t/is (some? (:id profile)))))

(t/deftest get-profile-finds-demo-user-without-override
  (let [profile (th/create-profile* 998 {:is-demo true})
        found   (db/run! th/*pool*
                         (fn [{:keys [::db/conn]}]
                           (profile/get-profile conn (:id profile))))]
    (t/is (some? found))
    (t/is (= (:id profile) (:id found)))))

(t/deftest demo-purge-handler-marks-only-profile
  (let [profile (th/create-profile* 996 {:is-demo true})
        handler (ig/init-key :app.tasks.demo-purge/job-def {::db/pool th/*pool*})]
    ((::jobs/handler handler) nil {:profile-id (:id profile)})
    (t/is (some? (:deleted-at (th/db-get :profile {:id (:id profile)} {::db/remove-deleted false}))))
    (t/is (model/registered? th/*system* :profile (:id profile)))
    (t/is (nil? (:deleted-at (th/db-get :team {:id (:default-team-id profile)} {::db/remove-deleted false}))))
    (t/is (empty? (th/db-query :job {:name "delete-object"})))))

(t/deftest job-handler-uses-its-closed-cfg
  "The handler is [context params]: the job-def keeps the dependencies it
  closed over at init time, so it still reaches the database through its
  own pool and needs nothing from the caller."
  (let [profile  (th/create-profile* 997 {:is-demo true})
        cfg      {::db/pool th/*pool*}
        handler  (ig/init-key :app.tasks.demo-purge/job-def cfg)
        execute  demo-purge/execute-demo-purge
        received (atom nil)]
    (with-redefs [demo-purge/execute-demo-purge
                  (fn [closed-cfg params]
                    (reset! received closed-cfg)
                    (execute closed-cfg params))]
      ((::jobs/handler handler) nil {:profile-id (:id profile)}))
    (t/is (identical? cfg @received))
    (t/is (some? (:deleted-at (th/db-get :profile {:id (:id profile)} {::db/remove-deleted false}))))
    (t/is (model/registered? th/*system* :profile (:id profile)))))

(t/deftest demo-purge-retains-legacy-deletion
  (let [profile (th/create-profile* 995 {:is-demo true})
        handler (ig/init-key :app.tasks.demo-purge/job-def th/*system*)
        deleted-at (ct/in-past "1h")]
    (th/db-update! :profile {:deleted-at deleted-at} {:id (:id profile)})
    ((::jobs/handler handler) nil {:profile-id (:id profile)})
    (t/is (not (model/registered? th/*system* :profile (:id profile))))
    (t/is (= 1 (count (th/db-query :job {:name "delete-object" :status "new"}))))
    (th/run-pending-jobs)
    (t/is (some? (:deleted-at (th/db-get :team {:id (:default-team-id profile)} {::db/remove-deleted false}))))))
