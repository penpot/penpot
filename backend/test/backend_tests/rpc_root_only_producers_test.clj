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
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
        calls   (atom [])]
    (binding [cf/flags (flags/parse flags/default)]
      (with-redefs [jobs/submit (fn [_ options] (swap! calls conj options))]
        (t/is (th/success? (th/command! {::th/type :delete-project
                                         ::rpc/profile-id (:id profile)
                                         :id (:id project)})))))
    (t/is (:deleted-at (get-row :project (:id project))))
    (t/is (nil? (:deleted-at (get-row :file (:id file)))))
    (t/is (empty? @calls))))

(t/deftest team-deletion-admits-root-only
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 1 {:profile-id (:id profile)})
        project (th/create-project* 1 {:profile-id (:id profile) :team-id (:id team)})
        calls   (atom [])]
    (binding [cf/flags (disj cf/flags :root-only-deletion)]
      (with-redefs [jobs/submit (fn [_ options] (swap! calls conj options))]
        (t/is (th/success? (th/command! {::th/type :delete-team
                                         ::rpc/profile-id (:id profile)
                                         :id (:id team)})))))
    (t/is (:deleted-at (get-row :team (:id team))))
    (t/is (nil? (:deleted-at (get-row :project (:id project)))))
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
    (t/is (nil? (:deleted-at (get-row :team (:default-team-id profile)))))
    (t/is (empty? @calls))))

(t/deftest demo-purge-preserves-existing-deadline
  (let [profile  (th/create-profile* 1 {:is-demo true})
        deadline (ct/truncate (ct/now) :micros)
        calls    (atom [])]
    (th/db-update! :profile {:deleted-at deadline} {:id (:id profile)})
    (binding [cf/flags (conj (disj cf/flags :deletion-generations) :root-only-deletion)]
      (with-redefs [jobs/submit (fn [_ options] (swap! calls conj options))]
        (demo-purge/execute-demo-purge {::db/pool th/*pool*} {:profile-id (:id profile)})))
    (t/is (= deadline (:deleted-at (get-row :profile (:id profile)))))
    (t/is (nil? (:deleted-at (get-row :team (:default-team-id profile)))))
    (t/is (empty? @calls))))

(t/deftest demo-purge-admits-root-only-and-keeps-it-on-retry
  (let [profile (th/create-profile* 1 {:is-demo true})
        calls   (atom [])
        run     #(demo-purge/execute-demo-purge {::db/pool th/*pool*} {:profile-id (:id profile)})]
    (with-redefs [jobs/submit (fn [_ options] (swap! calls conj options))]
      (binding [cf/flags (conj cf/flags :root-only-deletion)] (run))
      (let [deadline (:deleted-at (get-row :profile (:id profile)))]
        (t/is (some? deadline))
        (binding [cf/flags (disj cf/flags :root-only-deletion)] (run))
        (t/is (= deadline (:deleted-at (get-row :profile (:id profile)))))))
    (t/is (nil? (:deleted-at (get-row :team (:default-team-id profile)))))
    (t/is (empty? @calls))))

(t/deftest profile-retry-preserves-existing-deadline
  (let [profile  (th/create-profile* 1 {:is-active true})
        params   {::th/type :delete-profile ::rpc/profile-id (:id profile)}
        deadline (ct/truncate (ct/now) :micros)
        calls    (atom [])]
    (th/db-update! :profile {:deleted-at deadline} {:id (:id profile)})
    (with-redefs [jobs/submit (fn [_ options] (swap! calls conj options))]
      (binding [cf/flags (conj (disj cf/flags :deletion-generations) :root-only-deletion)]
        (t/is (th/success? (th/command-raw! params)))))
    (t/is (= deadline (:deleted-at (get-row :profile (:id profile)))))
    (t/is (nil? (:deleted-at (get-row :team (:default-team-id profile)))))
    (t/is (empty? @calls))))

(t/deftest nitrate-preserves-existing-deadlines
  (let [profile  (th/create-profile* 1)
        fresh    (th/create-team* 1 {:profile-id (:id profile)})
        legacy   (th/create-team* 2 {:profile-id (:id profile)})
        deadline (ct/truncate (ct/now) :micros)
        calls    (atom [])]
    (th/db-update! :team {:deleted-at deadline} {:id (:id legacy)})
    (with-redefs [jobs/submit (fn [_ options] (swap! calls conj options))]
      (binding [cf/flags (conj (disj cf/flags :deletion-generations) :root-only-deletion)]
        (db/tx-run! {::db/pool th/*pool*}
                    #(#'nitrate/soft-delete-teams! % [(:id fresh) (:id legacy)])))
      (let [fresh-deadline (:deleted-at (get-row :team (:id fresh)))]
        (t/is (some? fresh-deadline))
        (binding [cf/flags (disj cf/flags :root-only-deletion :deletion-generations)]
          (db/tx-run! {::db/pool th/*pool*}
                      #(#'nitrate/soft-delete-teams! % [(:id fresh)])))
        (t/is (= fresh-deadline (:deleted-at (get-row :team (:id fresh)))))))
    (t/is (= deadline (:deleted-at (get-row :team (:id legacy)))))
    (t/is (empty? @calls))))
