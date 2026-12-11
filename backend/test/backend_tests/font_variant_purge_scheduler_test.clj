;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.font-variant-purge-scheduler-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-model :as model]
   [app.features.deletion-order :as orders]
   [app.jobs :as jobs]
   [app.tasks.purge-queue :as queue]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- create-font
  ([team-id]
   (create-font team-id (uuid/next)))
  ([team-id id]
   (:id (th/db-insert! :team-font-variant
                       {:id id :team-id team-id :font-id (uuid/next)
                        :font-family "Fixture" :font-weight 400 :font-style "normal"
                        :deleted-at (ct/in-past "1h")}))))

(defn- get-font
  [id]
  (th/db-get :team-font-variant {:id id} {::db/remove-deleted false}))

(defn- get-jobs
  []
  (th/db-query :job {:name "purge-team-font-variant"}))

(defn- get-font-target
  [job]
  (let [definition (jobs/get-job-def (jobs/get-defs th/*system*) :purge-team-font-variant)]
    (:font-variant-id (jobs/decode-params definition (:params job)))))

(defn- get-cursor-key
  []
  {:object-type (str "objects-gc-font-variant:" (cf/get :tenant))})

(t/deftest discovery-resumes-from-the-legacy-cursor-once-capacity-is-available
  (let [team-id  (:default-team-id (th/create-profile* 1))
        first-id (create-font team-id #uuid "00000000-0000-0000-0000-000000000001")
        next-id  (create-font team-id #uuid "00000000-0000-0000-0000-000000000002")
        cursor   (get-cursor-key)]
    (th/db-insert! :purge-discovery-cursor (assoc cursor :after-id first-id :after-at (ct/in-past "1h")))
    (with-redefs [queue/get-free-slots (constantly 0)]
      (t/is (= {:admitted 0} (th/run-task! :font-variant-purge-scheduler))))
    (t/is (empty? (get-jobs)))
    (t/is (= first-id (:after-id (th/db-get :purge-discovery-cursor cursor))))
    (t/is (= {:admitted 1} (th/run-task! :font-variant-purge-scheduler)))
    (t/is (= [next-id] (mapv get-font-target (get-jobs))))
    (t/is (every? get-font [first-id next-id]))))

(t/deftest even-a-future-team-order-owns-font-purge
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))
        font-id (create-font team-id)
        gen     (uuid/next)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/update! cfg :team {:deleted-at (ct/in-future "1h")} {:id team-id})
                  (orders/record-order cfg :team team-id {:generation gen :root-type :team :root-id team-id})
                  (orders/record-propagation cfg :team team-id gen)))
    (th/run-task! :font-variant-purge-scheduler)
    (t/is (empty? (get-jobs)))
    (t/is (some? (get-font font-id)))))

(t/deftest a-marked-legacy-default-team-does-not-enqueue-font-purge
  (let [team-id (:default-team-id (th/create-profile* 1))
        font-id (create-font team-id)]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/run-task! :font-variant-purge-scheduler)
    (t/is (empty? (get-jobs)))
    (t/is (some? (get-font font-id)))))

(t/deftest font-expiry-in-a-due-legacy-team-without-order-reaches-the-worker
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))
        font-id (create-font team-id)]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/run-task! :font-variant-purge-scheduler)
    (t/is (some? (get-font font-id)))
    (t/is (= [font-id] (mapv get-font-target (get-jobs))))
    (when-let [job (first (get-jobs))]
      (t/is (= {:deleted true} (:result (#'runner/execute-job th/*system* job)))))
    (t/is (nil? (get-font font-id)))))

(t/deftest discovery-does-not-lock-shared-team-membership-and-the-worker-rechecks
  (let [owner-id (:id (th/create-profile* 1))
        other-id (:id (th/create-profile* 2))
        team-id  (:id (th/create-team* 1 {:profile-id owner-id}))
        font-id  (create-font team-id)]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id other-id :is-owner false})
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/update! cfg :profile {:deleted-at (ct/in-past "1h")} {:id owner-id})
                  (model/record cfg :profile owner-id)))
    (db/tx-run! th/*system*
                (fn [cfg]
                  ;; Discovery sees the last committed membership even while
                  ;; another transaction holds write locks and removes it.
                  (db/exec-one! cfg ["SELECT id FROM team WHERE id = ? FOR UPDATE" team-id])
                  (db/delete! cfg :team-profile-rel {:team-id team-id :profile-id other-id})
                  (th/run-task! :font-variant-purge-scheduler)
                  (t/is (= [font-id] (mapv get-font-target (get-jobs))))))
    (when-let [job (first (get-jobs))]
      (t/is (= {:deleted false} (:result (#'runner/execute-job th/*system* job))))
      (t/is (some? (get-font font-id)))
      (th/run-task! :font-variant-purge-scheduler)
      (t/is (= [(:id job)] (mapv :id (get-jobs)))))))
