;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.project-modified-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.rpc :as-alias rpc]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- create-context
  []
  (let [id      (uuid/next)
        profile (th/create-profile* id {:is-active true})
        file    (th/create-file* id {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})]
    {:profile-id (:id profile)
     :team-id (:default-team-id profile)
     :project-id (:default-project-id profile)
     :file-id (:id file)
     :page-id (first (:pages (:data file)))}))

(defn- save
  [{:keys [profile-id file-id page-id]}]
  (th/command! {::th/type :update-file-v2
                ::rpc/profile-id profile-id
                :id file-id
                :session-id (uuid/next)
                :revn 0
                :vern 0
                :features (cfeat/get-enabled-features cf/flags)
                :commits [(th/editor-commit [{:type :mod-page :id page-id :name "Updated"}])]}))

(t/deftest save-does-not-wait-for-project-row
  (let [{:keys [project-id file-id] :as ctx} (create-context)
        before  (:modified-at (th/db-get :project {:id project-id}))
        locked  (promise)
        release (promise)
        holder  (future
                  (db/tx-run! th/*system*
                              (fn [{:keys [::db/conn]}]
                                (db/exec-one! conn ["SELECT id FROM project WHERE id = ? FOR UPDATE" project-id])
                                (deliver locked true)
                                @release)))]
    (try
      (t/is (= true (deref locked 10000 :timeout)))
      (let [result (deref (future (save ctx)) 10000 :timeout)]
        (t/is (not= :timeout result))
        (t/is (th/success? result))
        (t/is (= 1 (:revn (th/db-get :file {:id file-id})))))
      (finally
        (deliver release true)
        @holder))
    (t/is (= before (:modified-at (th/db-get :project {:id project-id}))))))

(t/deftest save-may-finish-after-project-deletion
  (let [{:keys [project-id file-id] :as ctx} (create-context)
        checked         (promise)
        release         (promise)
        before          (ct/minus (ct/now) (ct/duration {:minutes 1}))
        deleted-at      (ct/now)
        get-permissions bfc/get-file-permissions-for-path]
    (th/db-update! :project {:modified-at before} {:id project-id})
    (with-redefs [bfc/get-file-permissions-for-path
                  (fn [& args]
                    (let [result (apply get-permissions args)]
                      (deliver checked true)
                      @release
                      result))]
      (let [writer (future (save ctx))]
        (try
          (t/is (= true (deref checked 10000 :timeout)))
          (th/db-update! :project {:deleted-at deleted-at} {:id project-id})
          (deliver release true)
          (let [result (deref writer 10000 :timeout)]
            (t/is (not= :timeout result))
            (t/is (th/success? result))
            (t/is (= 1 (:revn (th/db-get :file {:id file-id})))))
          (finally (deliver release true) @writer))))
    (let [project (th/db-get :project {:id project-id} {::db/remove-deleted false})]
      (t/is (= (inst-ms before) (inst-ms (:modified-at project))))
      (t/is (= (inst-ms deleted-at) (inst-ms (:deleted-at project)))))))

(t/deftest save-rejects-a-project-deleted-before-the-check
  (let [{:keys [project-id file-id] :as ctx} (create-context)]
    (th/db-update! :project {:deleted-at (ct/now)} {:id project-id})
    (t/is (some? (:error (save ctx))))
    (t/is (zero? (:revn (th/db-get :file {:id file-id}))))))

(t/deftest save-may-finish-after-project-move
  (let [{:keys [project-id profile-id file-id] :as ctx} (create-context)
        destination (:id (th/create-team* 2 {:profile-id profile-id}))
        checked (promise)
        release (promise)
        get-permissions bfc/get-file-permissions-for-path]
    (with-redefs [bfc/get-file-permissions-for-path
                  (fn [& args]
                    (let [result (apply get-permissions args)]
                      (deliver checked true)
                      @release
                      result))]
      (let [writer (future (save ctx))]
        (try
          (t/is (= true (deref checked 10000 :timeout)))
          (th/db-update! :project {:team-id destination} {:id project-id})
          (deliver release true)
          (let [result (deref writer 10000 :timeout)]
            (t/is (not= :timeout result))
            (t/is (th/success? result))
            (t/is (= 1 (:revn (th/db-get :file {:id file-id}))))
            (t/is (= destination (:team-id (th/db-get :project {:id project-id})))))
          (finally (deliver release true) @writer))))))

(t/deftest save-may-finish-after-permission-revocation
  (let [{:keys [profile-id project-id file-id] :as ctx} (create-context)
        checked (promise)
        release (promise)
        get-permissions bfc/get-file-permissions-for-path]
    (with-redefs [bfc/get-file-permissions-for-path
                  (fn [& args]
                    (let [result (apply get-permissions args)]
                      (deliver checked true)
                      @release
                      result))]
      (let [writer (future (save ctx))]
        (try
          (t/is (= true (deref checked 10000 :timeout)))
          (let [team-id (:team-id (th/db-get :project {:id project-id}))
                flags {:is-owner false :is-admin false :can-edit false}]
            (th/db-update! :team-profile-rel flags {:team-id team-id :profile-id profile-id})
            (th/db-update! :project-profile-rel flags {:project-id project-id :profile-id profile-id})
            (th/db-update! :file-profile-rel flags {:file-id file-id :profile-id profile-id}))
          (deliver release true)
          (let [result (deref writer 10000 :timeout)]
            (t/is (not= :timeout result))
            (t/is (th/success? result))
            (t/is (= 1 (:revn (th/db-get :file {:id file-id}))))
            (t/is (some? (:error (save ctx)))))
          (finally (deliver release true) @writer))))))

(t/deftest file-creation-does-not-decrease-project-timestamp
  (let [{:keys [profile-id project-id]} (create-context)
        future-time (ct/plus (ct/now) (ct/duration {:minutes 1}))]
    (th/db-update! :project {:modified-at future-time} {:id project-id})
    (th/create-file* 2 {:profile-id profile-id :project-id project-id})
    (t/is (= (inst-ms future-time)
             (inst-ms (:modified-at (th/db-get :project {:id project-id})))))))

(t/deftest move-files-does-not-decrease-project-timestamps
  (let [{:keys [profile-id project-id file-id]} (create-context)
        team-id (:team-id (th/db-get :project {:id project-id}))
        destination (:id (th/create-project* 2 {:profile-id profile-id :team-id team-id}))
        future-time (ct/plus (ct/now) (ct/duration {:minutes 1}))]
    (th/db-update! :project {:modified-at future-time} {:id project-id})
    (th/db-update! :project {:modified-at future-time} {:id destination})
    (let [result (th/command! {::th/type :move-files
                               ::rpc/profile-id profile-id
                               :project-id destination
                               :ids #{file-id}})]
      (t/is (th/success? result))
      (t/is (= destination (:project-id (th/db-get :file {:id file-id}))))
      (t/is (= (inst-ms future-time)
               (inst-ms (:modified-at (th/db-get :project {:id project-id})))))
      (t/is (< (inst-ms future-time)
               (inst-ms (:modified-at (th/db-get :project {:id destination}))))))))
