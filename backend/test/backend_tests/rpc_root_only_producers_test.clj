;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-root-only-producers-test
  (:require
   [app.common.flags :as flags]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-model :as deletion-model]
   [app.jobs :as jobs]
   [app.rpc :as-alias rpc]
   [app.rpc.management.nitrate :as nitrate]
   [app.tasks.demo-purge :as demo-purge]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- get-row [table id]
  (db/get* th/*pool* table {:id id} {::db/remove-deleted false}))

(t/deftest project-deletion-admits-root-only
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        calls   (atom [])]
    (binding [cf/flags (flags/parse flags/default)]
      (with-redefs [jobs/submit (fn [_ options] (swap! calls conj options))]
        (t/is (th/success? (th/command! {::th/type :delete-project
                                         ::rpc/profile-id (:id profile)
                                         :id (:id project)})))))
    (t/is (:deleted-at (get-row :project (:id project))))
    (t/is (deletion-model/registered? th/*pool* :project (:id project)))
    (t/is (empty? @calls))))

(t/deftest team-deletion-admits-root-only
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 1 {:profile-id (:id profile)})
        calls   (atom [])]
    (binding [cf/flags (disj cf/flags :root-only-deletion)]
      (with-redefs [jobs/submit (fn [_ options] (swap! calls conj options))]
        (t/is (th/success? (th/command! {::th/type :delete-team
                                         ::rpc/profile-id (:id profile)
                                         :id (:id team)})))))
    (t/is (:deleted-at (get-row :team (:id team))))
    (t/is (deletion-model/registered? th/*pool* :team (:id team)))
    (t/is (empty? @calls))))

(t/deftest profile-root-only-retry-preserves-the-mark
  (let [profile (th/create-profile* 1 {:is-active true})
        params  {::th/type :delete-profile ::rpc/profile-id (:id profile)}
        calls   (atom [])]
    (with-redefs [jobs/submit (fn [_ options] (swap! calls conj options))]
      (binding [cf/flags (conj cf/flags :root-only-deletion)]
        (t/is (th/success? (th/command-raw! params))))
      (let [deadline (:deleted-at (get-row :profile (:id profile)))]
        (binding [cf/flags (disj cf/flags :root-only-deletion)]
          (t/is (th/success? (th/command-raw! params))))
        (t/is (= deadline (:deleted-at (get-row :profile (:id profile)))))))
    (t/is (deletion-model/registered? th/*pool* :profile (:id profile)))
    (t/is (empty? @calls))))

(t/deftest demo-purge-does-not-convert-legacy-deletion
  (let [profile  (th/create-profile* 1 {:is-demo true})
        deadline (ct/now)
        calls    (atom [])]
    (th/db-update! :profile {:deleted-at deadline} {:id (:id profile)})
    (binding [cf/flags (conj (disj cf/flags :deletion-generations) :root-only-deletion)]
      (with-redefs [jobs/submit (fn [_ options] (swap! calls conj options))]
        (demo-purge/execute-demo-purge {::db/pool th/*pool*} {:profile-id (:id profile)})))
    (t/is (not (deletion-model/registered? th/*pool* :profile (:id profile))))
    (t/is (= 1 (count @calls)))
    (t/is (= (:deleted-at (get-row :profile (:id profile)))
             (get-in (first @calls) [::jobs/params :deleted-at])))))

(t/deftest demo-purge-admits-root-only-and-keeps-it-on-retry
  (let [profile (th/create-profile* 1 {:is-demo true})
        calls   (atom [])
        run     #(demo-purge/execute-demo-purge {::db/pool th/*pool*} {:profile-id (:id profile)})]
    (with-redefs [jobs/submit (fn [_ options] (swap! calls conj options))]
      (binding [cf/flags (conj cf/flags :root-only-deletion)] (run))
      (binding [cf/flags (disj cf/flags :root-only-deletion)] (run)))
    (t/is (:deleted-at (get-row :profile (:id profile))))
    (t/is (deletion-model/registered? th/*pool* :profile (:id profile)))
    (t/is (empty? @calls))))

(t/deftest profile-retry-does-not-convert-legacy-deletion
  (let [profile (th/create-profile* 1 {:is-active true})
        params  {::th/type :delete-profile ::rpc/profile-id (:id profile)}
        calls   (atom [])]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id (:id profile)})
    (with-redefs [jobs/submit (fn [_ options] (swap! calls conj options))]
      (binding [cf/flags (conj (disj cf/flags :deletion-generations) :root-only-deletion)]
        (t/is (th/success? (th/command-raw! params)))))
    (t/is (not (deletion-model/registered? th/*pool* :profile (:id profile))))
    (t/is (= 1 (count @calls)))))

(t/deftest nitrate-retains-model-for-existing-marks
  (let [profile (th/create-profile* 1)
        fresh   (th/create-team* 1 {:profile-id (:id profile)})
        legacy  (th/create-team* 2 {:profile-id (:id profile)})
        calls   (atom [])]
    (th/db-update! :team {:deleted-at (ct/now)} {:id (:id legacy)})
    (with-redefs [jobs/submit (fn [_ options] (swap! calls conj options))]
      (binding [cf/flags (conj (disj cf/flags :deletion-generations) :root-only-deletion)]
        (db/tx-run! {::db/pool th/*pool*}
                    #(#'nitrate/soft-delete-teams! % [(:id fresh) (:id legacy)])))
      (binding [cf/flags (disj cf/flags :root-only-deletion :deletion-generations)]
        (db/tx-run! {::db/pool th/*pool*}
                    #(#'nitrate/soft-delete-teams! % [(:id fresh)]))))
    (t/is (deletion-model/registered? th/*pool* :team (:id fresh)))
    (t/is (not (deletion-model/registered? th/*pool* :team (:id legacy))))
    (t/is (= [(:id legacy)] (mapv #(get-in % [::jobs/params :id]) @calls)))))
