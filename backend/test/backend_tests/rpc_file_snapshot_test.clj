;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-file-snapshot-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.features :as cfeat]
   [app.common.files.defaults :as cfd]
   [app.common.files.migrations :as fmg]
   [app.common.pprint :as pp]
   [app.common.thumbnails :as thc]
   [app.common.time :as ct]
   [app.common.types.objects-map :as omap]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.db.sql :as sql]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.features.file-snapshots :as fsnap]
   [app.http :as http]
   [app.http.errors :as errors]
   [app.http.middleware :as mw]
   [app.http.session :as session]
   [app.msgbus :as mbus]
   [app.rpc :as rpc]
   [app.srepl.helpers :as srepl]
   [app.storage :as sto]
   [app.storage.impl :as-alias stimpl]
   [app.util.blob :as blob]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [clojure.set :as set]
   [clojure.test :as t]
   [cuerdas.core :as str]
   [datoteka.io :as io]
   [yetti.response :as yres])
  (:import
   java.nio.file.AccessDeniedException
   java.nio.file.Files
   java.nio.file.Path
   java.util.concurrent.TimeoutException))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- post-rpc
  [method profile-id params]
  (let [handler (mw/wrap-errors (rpc/make-rpc-handler (:app.rpc/methods th/*system*)) errors/handle)
        request (-> (th/make-dummy-request {:method :post})
                    (assoc :path-params {:method-name (name method)}
                           :params params
                           ::session/profile-id profile-id))]
    (handler request)))

(defn- update-file!
  [& {:keys [profile-id file-id changes revn] :or {revn 0}}]
  (let [params {::th/type :update-file
                ::rpc/profile-id profile-id
                :id file-id
                :session-id (uuid/random)
                :revn revn
                :vern 0
                :features cfeat/supported-features
                :changes changes}
        out    (th/command! params)]
    ;; (th/print-result! out)
    (t/is (nil? (:error out)))
    (:result out)))

(t/deftest saving-the-same-version-reuses-the-manual-snapshot
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        request {::th/type :create-file-snapshot
                 ::rpc/profile-id (:id profile)
                 :file-id (:id file)
                 :reuse-existing true
                 :label "Original"}
        first   (th/command! request)
        again   (th/command! (assoc request :label "Another name"))
        old     (th/command! (dissoc request :reuse-existing))]
    (t/is (th/success? first))
    (t/is (th/success? again))
    (t/is (= :created (get-in first [:result :snapshot-result])))
    (t/is (= :existing (get-in again [:result :snapshot-result])))
    (t/is (= (get-in first [:result :id]) (get-in again [:result :id])))
    (t/is (= "Original" (get-in again [:result :label])))
    (t/is (not (contains? (:result again) :data)))
    (t/is (= :snapshot-reload-required (th/ex-code (:error old))))
    (t/is (= 1 (count (th/db-query :file-change {:file-id (:id file)}))))
    (t/is (= 1 (count (th/db-query :file-data {:file-id (:id file) :type "snapshot"}))))))

(t/deftest saving-a-version-promotes-an-equivalent-automatic-snapshot
  (let [profile   (th/create-profile* 1)
        file      (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)})
        file-id   (:id file)
        automatic (binding [cf/config (assoc cf/config :file-data-backend "storage")]
                    (db/tx-run! th/*system*
                                (fn [cfg]
                                  (fsnap/create! cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                                 {:profile-id (:id profile)
                                                  :label "internal/snapshot/0"
                                                  :created-by "system"}))))
        out       (th/command! {::th/type :create-file-snapshot
                                ::rpc/profile-id (:id profile)
                                :file-id file-id
                                :reuse-existing true
                                :label "Named version"})
        row-key   {:file-id file-id :id (:id automatic)}]
    (t/is (th/success? out))
    (t/is (= {:id (:id automatic) :label "Named version" :snapshot-result :promoted
              :profile-id (:id profile) :created-by "user"}
             (select-keys (:result out) [:id :label :snapshot-result :profile-id :created-by])))
    (t/is (= 1 (count (th/db-query :file-change {:file-id file-id}))))
    (t/is (nil? (:deleted-at (th/db-get :file-change row-key {::db/remove-deleted false}))))
    (let [payload (th/db-get :file-data row-key {::db/remove-deleted false})]
      (t/is (nil? (:deleted-at payload)))
      (t/is (= "storage" (:backend payload)))
      (t/is (uuid? (:storage-object-id payload))))))

(t/deftest saving-a-version-promotes-an-operator-backup
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        backup  (db/tx-run! th/*system*
                            (fn [cfg]
                              (fsnap/create! cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                             {:profile-id (:id profile)
                                              :label "Before maintenance"
                                              :created-by "system"})))
        out     (th/command! {::th/type :create-file-snapshot
                              ::rpc/profile-id (:id profile)
                              :file-id file-id
                              :reuse-existing true
                              :label "Named version"})]
    (t/is (th/success? out))
    (t/is (= {:id (:id backup) :label "Named version" :snapshot-result :promoted
              :created-by "user"}
             (select-keys (:result out) [:id :label :snapshot-result :created-by])))))

(t/deftest saving-a-version-promotes-a-legacy-admin-backup
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        backup  (db/tx-run! th/*system*
                            (fn [cfg]
                              (fsnap/create! cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                             {:profile-id (:id profile)
                                              :label "Legacy backup"
                                              :created-by "admin"})))
        out     (th/command! {::th/type :create-file-snapshot
                              ::rpc/profile-id (:id profile)
                              :file-id file-id
                              :reuse-existing true
                              :label "Named version"})]
    (t/is (th/success? out))
    (t/is (= {:id (:id backup) :label "Named version" :snapshot-result :promoted
              :created-by "user"}
             (select-keys (:result out) [:id :label :snapshot-result :created-by])))))

(t/deftest an-operator-backup-keeps-a-user-version
  (let [profile   (th/create-profile* 1)
        file-id   (:id (th/create-file* 1 {:profile-id (:id profile)
                                           :project-id (:default-project-id profile)}))
        user-snap (:result (th/command! {::th/type :create-file-snapshot
                                         ::rpc/profile-id (:id profile)
                                         :file-id file-id
                                         :label "User version"}))
        backup    (db/tx-run! th/*system*
                              (fn [cfg]
                                (fsnap/create! cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                               {:profile-id (:id profile)
                                                :label "Operator version"
                                                :created-by "system"})))]
    (t/is (= :existing (:snapshot-result backup)))
    (let [row (th/db-get :file-change {:file-id file-id :id (:id user-snap)}
                         {::db/remove-deleted false})]
      (t/is (= "user" (:created-by row)))
      (t/is (= "User version" (:label row))))))

(t/deftest an-operator-backup-conflicts-with-another-label-on-the-same-revision
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        create  (fn [label]
                  (db/tx-run! th/*system*
                              (fn [cfg]
                                (fsnap/create! cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                               {:profile-id (:id profile)
                                                :label label
                                                :created-by "system"}))))]
    (create "First backup")
    (t/is (= :snapshot-version-conflict
             (try
               (create "Second backup")
               (catch clojure.lang.ExceptionInfo cause
                 (:code (ex-data cause))))))))

(t/deftest promoting-an-automatic-snapshot-transfers-the-right-to-lock-it
  (let [owner       (th/create-profile* 1)
        editor      (th/create-profile* 2)
        team        (th/create-team* 1 {:profile-id (:id owner)})
        project     (th/create-project* 1 {:profile-id (:id owner) :team-id (:id team)})
        file-id     (:id (th/create-file* 1 {:profile-id (:id owner) :project-id (:id project)}))
        automatic   (db/tx-run! th/*system*
                                (fn [cfg]
                                  (fsnap/create! cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                                 {:profile-id (:id owner)
                                                  :label "internal/snapshot/0"})))
        snapshot-id (:id automatic)
        row-key     {:file-id file-id :id snapshot-id}
        lock        (assoc row-key ::th/type :lock-file-snapshot)]
    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id editor)
                           :role :editor})
    (t/is (= (:id owner) (:profile-id (th/db-get :file-change row-key {::db/remove-deleted false}))))
    (let [out (th/command! {::th/type :create-file-snapshot
                            ::rpc/profile-id (:id editor)
                            :file-id file-id
                            :label "Promoted version"
                            :reuse-existing true})]
      (t/is (th/success? out))
      (t/is (= {:id snapshot-id :profile-id (:id editor) :snapshot-result :promoted}
               (select-keys (:result out) [:id :profile-id :snapshot-result]))))
    (let [error (:error (th/command! (assoc lock ::rpc/profile-id (:id owner))))]
      (t/is (= :only-creator-can-lock (th/ex-code error)))
      (t/is (= (:id editor) (:creator-id (ex-data error)))))
    (let [out (th/command! (assoc lock ::rpc/profile-id (:id editor)))]
      (t/is (th/success? out))
      (t/is (true? (:result out))))
    (let [row (th/db-get :file-change row-key)]
      (t/is (= (:profile-id row) (:locked-by row) (:id editor))))))

(t/deftest saving-a-version-does-not-promote-an-expired-automatic-snapshot
  (binding [ct/*clock* (ct/fixed-clock (ct/now))]
    (let [profile   (th/create-profile* 1)
          file-id   (:id (th/create-file* 1 {:profile-id (:id profile)
                                             :project-id (:default-project-id profile)}))
          automatic (db/tx-run! th/*system*
                                (fn [cfg]
                                  (fsnap/create! cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                                 {:profile-id (:id profile)
                                                  :label "internal/snapshot/0"
                                                  :deleted-at (ct/in-future "1h")})))
          get-rows  (fn []
                      (th/db-exec! ["SELECT to_jsonb(c)::text AS snapshot, to_jsonb(d)::text AS payload
                                       FROM file_change AS c
                                       JOIN file_data AS d USING (file_id, id)
                                      WHERE c.file_id = ? AND d.type = 'snapshot'
                                      ORDER BY c.id" file-id]))
          before    (get-rows)]
      (t/is (= 1 (count before)))
      (binding [ct/*clock* (ct/fixed-clock (ct/in-future "2h"))]
        (t/is (nil? (fsnap/get-snapshot th/*system* file-id (:id automatic))))
        (let [out (th/command! {::th/type :create-file-snapshot
                                ::rpc/profile-id (:id profile)
                                :file-id file-id
                                :label "Try to promote an expired copy"
                                :reuse-existing true})]
          (t/is (= :snapshot-version-conflict (th/ex-code (:error out))))
          (t/is (nil? (:result out)))))
      (t/is (= before (get-rows))))))

(t/deftest snapshot-promotion-keeps-the-payload-locked-against-gc
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        snapshot (db/tx-run! th/*system*
                             (fn [cfg]
                               (fsnap/create! cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                              {:label "internal/snapshot/0"
                                               :deleted-at (ct/in-future {:hours 1})})))
        load-snapshot @#'fsnap/load-snapshot
        gc-result     (atom nil)
        out           (with-redefs [fsnap/load-snapshot
                                    (fn [& args]
                                      ;; This read starts after both rows are locked.
                                      (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:days 2}))]
                                        (reset! gc-result (th/run-task! :objects-gc {})))
                                      (apply load-snapshot args))]
                        (th/command! {::th/type :create-file-snapshot
                                      ::rpc/profile-id (:id profile)
                                      :file-id file-id
                                      :reuse-existing true
                                      :label "Keep this copy"}))]
    (t/is (zero? (:processed @gc-result)))
    (t/is (th/success? out))
    (t/is (= :promoted (get-in out [:result :snapshot-result])))
    (t/is (= (:id snapshot) (get-in out [:result :id])))
    (t/is (some? (fsnap/get-snapshot th/*system* file-id (:id snapshot))))))

(t/deftest concurrent-version-requests-reuse-one-copy
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        request {::th/type :create-file-snapshot
                 ::rpc/profile-id (:id profile)
                 :file-id file-id
                 :reuse-existing true}
        start   (promise)
        save    (fn [label]
                  @start
                  (th/command! (assoc request :label label)))
        a       (future (save "first name"))
        b       (future (save "second name"))]
    (deliver start true)
    (let [a (deref a 10000 ::timeout)
          b (deref b 10000 ::timeout)]
      (t/is (th/success? a))
      (t/is (th/success? b))
      (t/is (= #{:created :existing} (into #{} (map #(get-in % [:result :snapshot-result])) [a b])))
      (t/is (= (get-in a [:result :id]) (get-in b [:result :id])))
      (t/is (= (get-in a [:result :label]) (get-in b [:result :label])))
      (t/is (= 1 (count (th/db-query :file-data {:file-id file-id :type "snapshot"})))))))

(t/deftest a-deleted-snapshot-is-not-recreated-on-the-same-revision
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        request {::th/type :create-file-snapshot
                 ::rpc/profile-id (:id profile)
                 :file-id file-id
                 :reuse-existing true
                 :label "Named"}
        snapshot-id (get-in (th/command! request) [:result :id])
        deletion    (th/command! {::th/type :delete-file-snapshot
                                  ::rpc/profile-id (:id profile)
                                  :file-id file-id
                                  :id snapshot-id})
        retry       (th/command! request)]
    (t/is (th/success? deletion))
    (t/is (= :snapshot-version-conflict (th/ex-code (:error retry))))
    (th/run-pending-jobs)
    (t/is (some? (:deleted-at (th/db-get :file-change {:file-id file-id :id snapshot-id}
                                         {::db/remove-deleted false}))))
    (t/is (= 1 (count (th/db-query :file-change {:file-id file-id} {::db/remove-deleted false}))))))

(defn- await-snapshot-race
  [operation]
  (let [result (deref operation 15000 ::timeout)]
    (when (= ::timeout result)
      (throw (ex-info "Timed out waiting for the snapshot deletion race" {})))
    result))

(defn- save-during-snapshot-deletion
  [row-key request delete-snapshot]
  (let [locked     (promise)
        release    (promise)
        save-pid   (promise)
        update-row db/update!
        create     fsnap/create!
        get-pid    (fn [cfg] (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"])))]
    (with-redefs [db/update!
                  (fn [cfg table params where & opts]
                    (let [result (apply update-row cfg table params where opts)]
                      (when (and (= :file-change table)
                                 (= (assoc row-key :kind fchanges/snapshot-kind) where)
                                 (some? (:deleted-at params)))
                        ;; Both the RPC and its job mark this row first.
                        (t/is (= 1 (db/get-update-count result)))
                        (t/is (nil? (:deleted-at (db/get* cfg :file-data row-key {::db/remove-deleted false}))))
                        (deliver locked (get-pid cfg))
                        (await-snapshot-race release))
                      result))
                  fsnap/create!
                  (fn [cfg file & params]
                    (db/exec! cfg ["SET LOCAL lock_timeout TO '15s'"])
                    (deliver save-pid (get-pid cfg))
                    (apply create cfg file params))]
      (let [deletion (future (delete-snapshot))
            save     (future
                       (await-snapshot-race locked)
                       (th/command! request))]
        (try
          (let [blocker (await-snapshot-race locked)
                waiter  (await-snapshot-race save-pid)]
            (t/is (not= blocker waiter))
            (t/is (th/wait-for
                   #(:blocked (db/exec-one! th/*system*
                                            ["SELECT ? = ANY(pg_blocking_pids(?)) AS blocked"
                                             blocker waiter])))))
          (finally
            ;; The saving connection cannot finish while deletion holds the lock.
            (deliver release true)
            (try
              (await-snapshot-race deletion)
              (finally
                (let [out (await-snapshot-race save)]
                  (t/is (= :snapshot-version-conflict (th/ex-code (:error out))))
                  (t/is (nil? (:result out))))))))
        (await-snapshot-race deletion)))))

(t/deftest saving-a-version-races-with-the-delete-rpc-and-its-job
  (binding [ct/*clock* (ct/fixed-clock (ct/truncate (ct/now) :millis))]
    (let [profile     (th/create-profile* 1)
          file-id     (:id (th/create-file* 1 {:profile-id (:id profile)
                                               :project-id (:default-project-id profile)}))
          request     {::th/type :create-file-snapshot
                       ::rpc/profile-id (:id profile)
                       :file-id file-id
                       :label "Named version"
                       :reuse-existing true}
          created     (th/command! request)
          snapshot-id (get-in created [:result :id])
          row-key     {:file-id file-id :id snapshot-id}
          opts        {::db/remove-deleted false}
          delete-rpc  #(th/command! (assoc row-key
                                           ::th/type :delete-file-snapshot
                                           ::rpc/profile-id (:id profile)))]
      (t/is (= :created (get-in created [:result :snapshot-result])))
      (let [deleted  (save-during-snapshot-deletion row-key request delete-rpc)
            deadline (:deleted-at (th/db-get :file-change row-key opts))]
        (t/is (th/success? deleted))
        (t/is (true? (:result deleted)))
        (t/is (some? deadline))
        (t/is (nil? (:deleted-at (th/db-get :file-data row-key opts))))

        (save-during-snapshot-deletion row-key request th/run-pending-jobs)
        (let [later (th/command! request)]
          (t/is (= :snapshot-version-conflict (th/ex-code (:error later))))
          (t/is (nil? (:result later))))
        (let [snapshots (th/db-query :file-change {:file-id file-id} opts)
              payloads  (th/db-query :file-data {:file-id file-id :type "snapshot"} opts)]
          (t/is (= [snapshot-id] (mapv :id snapshots) (mapv :id payloads)))
          (t/is (= [deadline] (mapv :deleted-at snapshots) (mapv :deleted-at payloads))))))))

(t/deftest saving-a-version-does-not-reuse-a-copy-without-its-payload
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        request {::th/type :create-file-snapshot
                 ::rpc/profile-id (:id profile)
                 :file-id file-id
                 :reuse-existing true
                 :label "Original"}
        saved   (:result (th/command! request))]
    (t/is (uuid? (:id saved)))
    (th/db-force-delete :file-data {:file-id file-id :id (:id saved)})
    (t/is (= :snapshot-version-conflict (th/ex-code (:error (th/command! request)))))
    (t/is (= [(:id saved)] (mapv :id (th/db-query :file-change {:file-id file-id}))))))

(t/deftest an-explicit-team-backup-is-idempotent-and-restorable-by-label
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        file-id (:id file)
        page-id (first (get-in file [:data :pages]))]
    (let [first  (db/tx-run! th/*system* srepl/take-team-snapshot! team-id "Before maintenance")
          second (db/tx-run! th/*system* srepl/take-team-snapshot! team-id "Before maintenance")]
      (t/is (= 1 (count (:created first))))
      (t/is (zero? (count (:created second))))
      (t/is (= 1 (count (:existing second)))))
    (t/is (= ["system"] (mapv :created-by (th/db-query :file-change {:file-id file-id}))))
    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :changes [{:type :mod-page :id page-id :name "After backup"}])
    (t/is (= 1 (db/tx-run! th/*system* srepl/restore-team-snapshot! team-id "Before maintenance")))
    (t/is (not= "After backup"
                (get-in (bfc/get-file th/*system* file-id :realize? true) [:data :pages-index page-id :name])))))

(defn- create-snapshot-context
  [options]
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        params  {:file-id (:id file) ::rpc/profile-id (:id profile)}
        snap    (fsnap/create! th/*system* (bfc/get-file th/*system* (:id file))
                               (merge {:profile-id (:id profile) :created-by "user"}
                                      options))]
    [(assoc params :id (:id snap)) snap]))

(defn- search-snapshots
  [file-id label]
  (db/run! th/*system*
           (fn [{:keys [::db/conn]}]
             (srepl/search-file-snapshots conn [file-id] label))))

(t/deftest unnamed-snapshot-is-listed-with-an-empty-label
  (let [[params snap] (create-snapshot-context {:label "Version"})
        where         (select-keys params [:file-id :id])
        list-versions #(th/command! (assoc (dissoc params :id) ::th/type :get-file-snapshots))]
    (th/db-update! :file-change {:label nil} where)

    (let [{:keys [error result]} (list-versions)]
      (t/is (nil? error))
      (t/is (= [{:id (:id snap) :label ""}] (mapv #(select-keys % [:id :label]) result)))
      (t/is (not (contains? (first result) :kind))))
    (let [[row :as rows] (fsnap/get-visible-snapshots th/*system* (:file-id snap))]
      (t/is (= 1 (count rows)))
      (t/is (= (:id snap) (:id row)))
      (t/is (nil? (:label row))))
    (t/is (nil? (:label (th/db-get :file-change where))))
    (t/is (empty? (search-snapshots (:file-id snap) "")))))

(t/deftest unnamed-snapshot-can-be-renamed-but-not-to-an-empty-label
  (let [[params _] (create-snapshot-context {:label "Version"})
        where      (select-keys params [:file-id :id])
        rename     #(th/command! (assoc params ::th/type :update-file-snapshot :label %))]
    (th/db-update! :file-change {:label nil} where)
    (t/is (not (th/success? (rename ""))))
    (t/is (nil? (:label (th/db-get :file-change where))))
    (t/is (true? (:result (rename "New name"))))
    (t/is (= "New name" (:label (th/db-get :file-change where))))))

(t/deftest snapshot-search-skips-a-newer-revision-with-the-same-label
  (let [[params snap] (create-snapshot-context {:label "Version"})
        file-id       (:file-id params)
        revision      (th/db-insert! :file-change {:file-id file-id
                                                   :kind fchanges/revision-kind
                                                   :label "Version"
                                                   :created-by "user"
                                                   :created-at (ct/in-future "1h")})]
    (t/is (= [{:file-id file-id :id (:id snap)}]
             (search-snapshots file-id "Version")))
    (t/is (= [(:id snap)]
             (->> (th/command! (assoc (dissoc params :id) ::th/type :get-file-snapshots))
                  :result
                  (mapv :id))))
    (t/is (th/ex-of-code?
           (:error (th/command! (assoc params ::th/type :get-file-snapshot :id (:id revision))))
           :snapshot-not-found))))

(defn- restore-and-get-message
  [params]
  (let [messages (atom [])
        result   (with-redefs [mbus/pub! (fn [_ & {:keys [message]}]
                                           (swap! messages conj message))]
                   (th/command! (assoc params ::th/type :restore-file-snapshot)))]
    (t/is (nil? (:error result)))
    (first (filter #(= :file-restored (:type %)) @messages))))

(t/deftest restoring-an-unnamed-user-snapshot-notifies-peers-with-its-date
  (let [[params _] (create-snapshot-context {:label "Version"})
        where      (select-keys params [:file-id :id])]
    (th/db-update! :file-change {:label nil} where)
    (t/is (th/success? (th/command! (assoc params ::th/type :get-file-snapshot))))
    (let [row (th/db-get :file-change where)
          msg (restore-and-get-message params)]
      (t/is (= (:created-at row) (:created-at msg)))
      (t/is (not (contains? msg :label)))
      (t/is (nil? (:label (th/db-get :file-change where)))))))

(t/deftest restoring-a-system-snapshot-notifies-peers-without-its-label
  (let [[params _] (create-snapshot-context {:created-by "system" :label "System version"})
        msg        (restore-and-get-message params)]
    (t/is (ct/inst? (:created-at msg)))
    (t/is (not (contains? msg :label)))))

(t/deftest deleting-a-snapshot-marks-its-payload-even-without-history
  (let [[params _] (create-snapshot-context {:label "Version"})
        where      (select-keys params [:file-id :id])
        deleted-at (ct/inst (inst-ms (ct/in-future "1h")))]
    (th/db-force-delete :file-change where)
    (th/run-task! :delete-object (assoc where :object :snapshot :deleted-at deleted-at))
    (t/is (= deleted-at (:deleted-at (th/db-get :file-data where {::db/remove-deleted false}))))))

(t/deftest snapshots-crud
  (let [profile (th/create-profile* 1 {:is-active true})
        team-id (:default-team-id profile)
        proj-id (:default-project-id profile)

        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id proj-id
                                    :is-shared false})
        snapshot-id (volatile! nil)]

    (t/testing "create snapshot"
      (let [params {::th/type :create-file-snapshot
                    ::rpc/profile-id (:id profile)
                    :file-id (:id file)
                    :label "label1"}
            out    (th/command! params)]
        ;; (th/print-result! out)

        (t/is (nil? (:error out)))
        (let [result (:result out)]
          (t/is (= "label1" (:label result)))
          (t/is (uuid? (:id result)))
          (vswap! snapshot-id (constantly (:id result))))))

    (t/testing "list snapshots"
      (let [params {::th/type :get-file-snapshots
                    ::rpc/profile-id (:id profile)
                    :file-id (:id file)}
            out    (th/command! params)]
        ;; (th/print-result! out)
        (t/is (nil? (:error out)))
        (let [[row :as result] (:result out)]
          (t/is (= 1 (count result)))
          (t/is (= "label1" (:label row)))
          (t/is (uuid? (:id row)))
          (t/is (= @snapshot-id (:id row)))
          (t/is (= 0 (:revn row)))
          (t/is (= (:id profile) (:profile-id row))))))

    (t/testing "update snapshot with file-id"
      (let [params {::th/type :update-file-snapshot
                    ::rpc/profile-id (:id profile)
                    :file-id (:id file)
                    :id @snapshot-id
                    :label "label1-updated"}
            out    (th/command! params)]
        ;; (th/print-result! out)
        (t/is (nil? (:error out)))
        (t/is (true? (:result out)))
        (t/is (= "label1-updated"
                 (:label (th/db-get :file-change {:id @snapshot-id}))))))

    (t/testing "restore snapshot"
      (let [params {::th/type :restore-file-snapshot
                    ::rpc/profile-id (:id profile)
                    :file-id (:id file)
                    :id @snapshot-id}
            calls  (atom [])
            out    (with-redefs [mbus/pub! (fn [_cfg & {:keys [message]}]
                                             (swap! calls conj message))]
                     (th/command! params))
            sent   (first (filter #(= :file-restored (:type %)) @calls))]

        ;; (th/print-result! out)
        (t/is (nil? (:error out)))
        (t/is (nil? (:result out)))
        ;; Peers learn who restored which version, named by the label the
        ;; snapshot has now (the previous block renamed it)
        (t/is (= (:id profile) (:profile-id sent)))
        (t/is (= "label1-updated" (:label sent)))
        (t/is (ct/inst? (:created-at sent))))

      (let [[row :as rows]
            (th/db-query :file-change
                         {:file-id (:id file)}
                         {:order-by [:created-at]})]

        (t/is (= 1 (count rows)))
        (t/is (= @snapshot-id (:id row)))
        (t/is (= "user" (:created-by row)))))

    (t/testing "delete snapshot"
      (let [automatic (db/tx-run! th/*system*
                                  (fn [cfg]
                                    (let [file (bfc/get-file cfg (:id file) :lock-for-update? true)]
                                      (fsnap/create! cfg file {:profile-id (:id profile)}))))]

        (t/testing "delete user created snapshot"
          (let [params {::th/type :delete-file-snapshot
                        ::rpc/profile-id (:id profile)
                        :file-id (:id file)
                        :id @snapshot-id}
                out    (th/command! params)]

            ;; (th/print-result! out)
            (t/is (nil? (:error out)))
            (t/is (true? (:result out)))))

        (t/testing "delete system created snapshot"
          (let [params {::th/type :delete-file-snapshot
                        ::rpc/profile-id (:id profile)
                        :file-id (:id file)
                        :id (:id automatic)}
                out    (th/command! params)]

            ;; (th/print-result! out)
            (let [error (:error out)
                  data  (ex-data error)]
              (t/is (th/ex-info? error))
              (t/is (= (:type data) :validation))
              (t/is (= (:code data) :system-snapshots-cant-be-deleted)))))

        ;; this will run pending task triggered by deleting user snapshot
        (th/run-pending-jobs)

        (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:days 8}))]
          (let [res (th/run-task! :objects-gc {})]
            ;; delete 2 snapshots and 2 file data entries
            (t/is (= 4 (:processed res)))))))))

(t/deftest snapshot-preview-resolves-fragments
  ;; Regression test (R1): previewing an automatic snapshot of a
  ;; pointer-mapped file must return plain data, not pointer
  ;; placeholders the preview UI cannot render.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        page-id (first (get-in file [:data :pages]))
        shape-id (uuid/random)]

    ;; An update at revn 0 takes an automatic (system) snapshot of the
    ;; pre-change state; with pointer-map that snapshot shares fragments
    ;; with the live file.
    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes [{:type :add-obj
                             :page-id page-id
                             :id shape-id
                             :parent-id uuid/zero
                             :frame-id uuid/zero
                             :components-v2 true
                             :obj (cts/setup-shape
                                   {:id shape-id
                                    :name "rect"
                                    :frame-id uuid/zero
                                    :parent-id uuid/zero
                                    :type :rect})}])

    ;; Single labeled snapshot here, but order explicitly so a
    ;; future edit adding more snapshots cannot pick the wrong one.
    (let [snap-id (->> (th/db-query :file-change {:file-id file-id} {:order-by [:created-at]})
                       (filter #(= fchanges/snapshot-kind (:kind %)))
                       (first)
                       (:id))
          _       (t/is (uuid? snap-id))
          out     (th/command! {::th/type :get-file-snapshot
                                ::rpc/profile-id (:id profile)
                                :file-id file-id
                                :id snap-id
                                :features cfeat/supported-features})]
      (t/is (nil? (:error out)))
      (let [data (get-in (:result out) [:data])]
        (t/is (map? data))
        (t/is (empty? (fdata/get-used-pointer-ids data)))))))

(defn- live-fragment-ids
  [file-id]
  (into #{}
        (comp (filter #(nil? (:deleted-at %)))
              (map :id))
        (th/db-query :file-data {:file-id file-id :type "fragment"})))

(t/deftest user-snapshot-shares-fragments
  ;; User-pinned versions share fragment rows like automatic snapshots
  ;; instead of storing a materialized copy.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        page-id (first (get-in file [:data :pages]))
        before  (live-fragment-ids file-id)
        out     (th/command! {::th/type :create-file-snapshot
                              ::rpc/profile-id (:id profile)
                              :file-id file-id
                              :label "v1"})
        _       (t/is (nil? (:error out)))
        snap-id (:id (:result out))]

    ;; No new fragment rows: the version reuses the live ones.
    (t/is (uuid? snap-id))
    (t/is (= before (live-fragment-ids file-id)))

    ;; The version pointers are a subset of the live pointers.
    (let [live (fdata/get-used-pointer-ids
                (:data (bfc/get-file th/*system* file-id)))
          snap (fdata/get-used-pointer-ids
                (:data (fsnap/get-snapshot th/*system* file-id snap-id)))]
      (t/is (pos? (count snap)))
      (t/is (every? #(contains? live %) snap)))

    (let [shape-id (uuid/random)]

      ;; Modify the file, then restore the version and compare resolved
      ;; content with the version preview (both materialized).
      (update-file! :profile-id (:id profile)
                    :file-id file-id
                    :revn 0
                    :changes [{:type :add-obj
                               :page-id page-id
                               :id shape-id
                               :parent-id uuid/zero
                               :frame-id uuid/zero
                               :components-v2 true
                               :obj (cts/setup-shape
                                     {:id shape-id
                                      :name "rect"
                                      :frame-id uuid/zero
                                      :parent-id uuid/zero
                                      :type :rect})}]))
    (let [preview-out (th/command! {::th/type :get-file-snapshot
                                    ::rpc/profile-id (:id profile)
                                    :file-id file-id
                                    :id snap-id
                                    :features cfeat/supported-features})
          _           (t/is (nil? (:error preview-out)))
          preview     (:result preview-out)
          restore-out (th/command! {::th/type :restore-file-snapshot
                                    ::rpc/profile-id (:id profile)
                                    :file-id file-id
                                    :id snap-id})
          _           (t/is (nil? (:error restore-out)))
          live        (:data (bfc/get-file th/*system* file-id :realize? true))
          ;; The preview resolves pointers but keeps objects-maps
          ;; encoded; realize them too so both sides are plain data.
          preview-data (:data (fdata/realize-objects
                               nil {:data (:data preview)}))]
      (t/is (= preview-data live)))))

(t/deftest user-snapshot-of-file-needing-migration-shares-fragments
  ;; A file with pending migrations is migrated on read before the snapshot
  ;; is taken. The read keeps the pointers of the pages the migration does
  ;; not change, so the snapshot shares those fragments with the live file
  ;; like any other snapshot instead of storing a materialized copy.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)]
    (th/db-update! :file {:version (dec (:version file))} {:id file-id})
    (let [out     (th/command! {::th/type :create-file-snapshot
                                ::rpc/profile-id (:id profile)
                                :file-id file-id
                                :label "v1"})
          _       (t/is (nil? (:error out)))
          snap-id (:id (:result out))
          snap    (fsnap/get-snapshot th/*system* file-id snap-id)]
      (t/is (uuid? snap-id))
      (let [snap-pointers (fdata/get-used-pointer-ids (:data snap))
            live-pointers (fdata/get-used-pointer-ids
                           (:data (bfc/get-file th/*system* file-id)))]
        (t/is (seq snap-pointers))
        (t/is (every? live-pointers snap-pointers)))
      ;; ...while preview keeps working on the migrated content.
      (let [preview (th/command! {::th/type :get-file-snapshot
                                  ::rpc/profile-id (:id profile)
                                  :file-id file-id
                                  :id snap-id
                                  :features cfeat/supported-features})]
        (t/is (nil? (:error preview)))
        (t/is (map? (get-in preview [:result :data])))))))

(t/deftest snapshots-locking
  (let [profile-1 (th/create-profile* 1 {:is-active true})
        profile-2 (th/create-profile* 2 {:is-active true})

        team
        (th/create-team* 1 {:profile-id (:id profile-1)})

        project
        (th/create-project* 1 {:profile-id (:id profile-1)
                               :team-id (:id team)})

        file
        (th/create-file* 1 {:profile-id (:id profile-1)
                            :project-id (:id project)
                            :is-shared false})

        snapshot
        (let [params {::th/type :create-file-snapshot
                      ::rpc/profile-id (:id profile-1)
                      :file-id (:id file)
                      :label "label1"}
              out    (th/command! params)]
          ;; (th/print-result! out)

          (t/is (nil? (:error out)))
          (:result out))]

    ;; Add the secont profile to the team
    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id profile-2)
                           :role :admin})

    (t/testing "lock snapshot"
      (let [params {::th/type :lock-file-snapshot
                    ::rpc/profile-id (:id profile-1)
                    :file-id (:id file)
                    :id (:id snapshot)}
            out    (th/command! params)]
        ;; (th/print-result! out)
        (t/is (nil? (:error out)))
        (t/is (true? (:result out)))

        (let [snapshot (th/db-get :file-change {:id (:id snapshot)} {::db/remove-deleted false})]
          (t/is (= (:id profile-1) (:locked-by snapshot))))))

    (t/testing "delete locked snapshot"
      (let [params {::th/type :delete-file-snapshot
                    ::rpc/profile-id (:id profile-2)
                    :file-id (:id file)
                    :id (:id snapshot)}
            out    (th/command! params)]

        ;; (th/print-result! out)
        (let [error (:error out)
              data  (ex-data error)]
          (t/is (th/ex-info? error))
          (t/is (= (:type data) :validation))
          (t/is (= (:code data) :snapshot-is-locked)))))

    (t/testing "unlock snapshot"
      (let [params {::th/type :unlock-file-snapshot
                    ::rpc/profile-id (:id profile-1)
                    :file-id (:id file)
                    :id (:id snapshot)}
            out    (th/command! params)]
        ;; (th/print-result! out)
        (t/is (nil? (:error out)))
        (t/is (true? (:result out)))

        (let [snapshot (th/db-get :file-change {:id (:id snapshot)})]
          (t/is (= nil (:locked-by snapshot))))))

    (t/testing "delete locked snapshot"
      (let [params {::th/type :delete-file-snapshot
                    ::rpc/profile-id (:id profile-2)
                    :file-id (:id file)
                    :id (:id snapshot)}
            out    (th/command! params)]

        ;; (th/print-result! out)
        (t/is (nil? (:error out)))
        (t/is (true? (:result out)))))))

(t/deftest snapshot-creation-reads-the-file-row-for-update
  ;; The read inherits the caller's lock, and the migration-on-read path may
  ;; re-read the same row with FOR UPDATE. A shared lock would be an upgrade,
  ;; and two concurrent readers can deadlock there. The read of the command
  ;; takes the exclusive lock.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        [out sqls] (th/read-recording-sql
                    #(th/command! {::th/type :create-file-snapshot
                                   ::rpc/profile-id (:id profile)
                                   :file-id (:id file)
                                   :label "pinned"}))]
    (t/is (nil? (:error out)))
    (t/is (uuid? (get-in out [:result :id])))
    (t/is (= [(str bfc/sql:get-minimal-file " FOR UPDATE of f")
              bfc/sql:get-file]
             sqls))))

(t/deftest snapshot-creation-serializes-with-file-gc
  ;; A user snapshot shares fragment rows with the live file, so its
  ;; creation must serialize with a concurrent :file-gc pass (which
  ;; takes FOR UPDATE + SKIP LOCKED on the file row): creation holds
  ;; FOR UPDATE, the GC skips locked files instead of racing it.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)]

    (t/testing "gc skips a file locked for update"
      (db/tx-run! th/*system*
                  (fn [cfg]
                    ;; Hold FOR UPDATE to commit, like create-file-snapshot does.
                    (bfc/get-file cfg file-id :lock-for-update? true)
                    ;; The GC uses SKIP LOCKED on a different connection, so it
                    ;; must skip instead of blocking or marking.
                    (t/is (not (th/run-legacy-file-gc {:file-id file-id}))))))

    (t/testing "creation cannot slip between gc scan and mark"
      ;; Deterministic interleaving: pause the GC right after its
      ;; snapshot scan, then create a snapshot. With the FOR UPDATE lock
      ;; the creation waits at the read and sees post-GC fragment ids;
      ;; without it, it reads pre-GC ids and pins a fragment the pass
      ;; is about to mark.
      (let [orig-reduce      @#'fsnap/reduce-snapshots
            orig-create      @#'fsnap/create!
            scan-started     (promise)
            release-scan     (promise)
            reached-insert   (promise)
            do-create        (fn []
                               (th/command! {::th/type :create-file-snapshot
                                             ::rpc/profile-id (:id profile)
                                             :file-id file-id
                                             :label "pinned"}))]
        (with-redefs [fsnap/reduce-snapshots
                      (fn [cfg file-id xform f init]
                        (deliver scan-started true)
                        @release-scan
                        (orig-reduce cfg file-id xform f init))
                      fsnap/create!
                      (fn [& args]
                        (deliver reached-insert true)
                        (apply orig-create args))]
          (let [gc-done (future (th/run-legacy-file-gc {:file-id file-id}))]
            (t/is (= true (deref scan-started 10000 ::timeout)))
            (let [created (future (do-create))]
              ;; The creation must not reach the insert while the GC
              ;; pass holds the file row: with FOR UPDATE it waits at the
              ;; read instead of snapshotting pre-GC fragment ids.
              (t/is (= ::timeout (deref reached-insert 10000 ::timeout)))
              (deliver release-scan true)
              (t/is (some? (deref gc-done 30000 ::timeout)))
              (let [out (deref created 30000 ::timeout)]
                (t/is (not= ::timeout out))
                (t/is (nil? (:error out)))
                (t/is (uuid? (get-in out [:result :id])))))))))

    (t/testing "snapshot taken around gc still resolves"
      ;; The racing pass marks nothing (the file is unchanged, so
      ;; reattach keeps every id), therefore there is nothing to purge;
      ;; the snapshot keeps resolving afterwards.
      (t/is (zero? (:processed (th/run-task! :objects-gc {}))))
      (t/is (true? (th/run-legacy-file-gc {:file-id file-id})))
      ;; The pinned snapshot (not an arbitrary autosnapshot: those may
      ;; reference fragments an earlier pass already marked) must keep
      ;; resolving after another GC cycle.
      (let [snap-id (->> (th/db-query :file-change {:file-id file-id} {:order-by [:created-at]})
                         (filter #(= "pinned" (:label %)))
                         (first)
                         (:id))
            out     (th/command! {::th/type :get-file-snapshot
                                  ::rpc/profile-id (:id profile)
                                  :file-id file-id
                                  :id snap-id
                                  :features cfeat/supported-features})]
        (t/is (uuid? snap-id))
        (t/is (nil? (:error out)))
        (t/is (empty? (fdata/get-used-pointer-ids
                       (get-in out [:result :data]))))))))

(defn- pause-before-restore-lock
  [restore between-read-and-lock]
  (let [entered (promise)
        release (promise)
        restore-original fsnap/restore!]
    (with-redefs [fsnap/restore!
                  (fn [& args]
                    (deliver entered true)
                    (when-not (deref release 10000 false)
                      (throw (ex-info "timed out waiting to acquire the restore lock" {})))
                    (apply restore-original args))]
      (let [pending (future (restore))]
        (try
          (when-not (deref entered 10000 false)
            (throw (ex-info "timed out waiting for restore" {})))
          (between-read-and-lock)
          (finally
            (deliver release true)))
        (deref pending 10000 ::timeout)))))

(t/deftest restore-does-not-overwrite-a-save-that-landed-after-reading-the-head
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        page-id (first (get-in file [:data :pages]))
        snap-id (:id (:result (th/command! {::th/type :create-file-snapshot
                                            ::rpc/profile-id (:id profile)
                                            :file-id file-id
                                            :label "v1"})))
        restore #(post-rpc :restore-file-snapshot (:id profile) {:file-id file-id :id snap-id})
        messages (atom [])
        get-head #(bfc/get-file th/*system* file-id :realize? true)]
    (with-redefs [mbus/pub! (fn [_ & {:keys [message]}]
                              (swap! messages conj message))]
      (let [saved (atom nil)
            out   (pause-before-restore-lock
                   restore
                   (fn []
                     (update-file! :profile-id (:id profile)
                                   :file-id file-id
                                   :changes [{:type :mod-page :id page-id :name "Concurrent edit"}])
                     (reset! saved (select-keys (get-head) [:revn :vern :data]))))]
        (t/is (= 409 (::yres/status out)))
        (t/is (= :file-modified (get-in out [::yres/body :code])))
        (t/is (not-any? #(= :file-restored (:type %)) @messages))
        (t/is (= @saved (select-keys (get-head) [:revn :vern :data])))
        (t/is (= "Concurrent edit" (get-in @saved [:data :pages-index page-id :name]))))

      (t/is (= 204 (::yres/status (restore))))
      (t/is (= 1 (count (filter #(= :file-restored (:type %)) @messages))))
      (t/is (= [snap-id] (mapv :id (th/db-query :file-data {:file-id file-id :type "snapshot"}))))
      (t/is (= 2 (:revn (get-head)))))))

(t/deftest restore-does-not-write-a-file-marked-for-deletion-after-reading-the-head
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        snap-id (:id (:result (th/command! {::th/type :create-file-snapshot
                                            ::rpc/profile-id (:id profile)
                                            :file-id file-id})))
        request {::th/type :restore-file-snapshot
                 ::rpc/profile-id (:id profile)
                 :file-id file-id
                 :id snap-id}
        messages (atom [])
        deleted-at (ct/now)
        out (with-redefs [mbus/pub! (fn [_ & {:keys [message]}]
                                      (swap! messages conj message))]
              (pause-before-restore-lock
               #(th/command! request)
               #(th/db-update! :file {:deleted-at deleted-at} {:id file-id})))
        row (th/db-get :file {:id file-id} {::db/remove-deleted false})]
    (t/is (= :object-not-found (th/ex-code (:error out))))
    (t/is (some? (:deleted-at row)))
    (t/is (zero? (:revn row)))
    (t/is (not-any? #(= :file-restored (:type %)) @messages))))

(t/deftest restore-rejects-a-file-locked-by-another-transaction
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        snap-id (:id (:result (th/command! {::th/type :create-file-snapshot
                                            ::rpc/profile-id (:id profile)
                                            :file-id file-id})))
        request {::th/type :restore-file-snapshot
                 ::rpc/profile-id (:id profile)
                 :file-id file-id
                 :id snap-id}
        result (db/tx-run! th/*system*
                           (fn [cfg]
                             (db/exec-one! cfg ["SELECT id FROM file WHERE id = ? FOR UPDATE" file-id])
                             (deref (future (th/command! request)) 10000 ::timeout)))]
    (t/is (= :file-locked (th/ex-code (:error result))))))

(defn- create-stored-snapshot
  []
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        request {:file-id file-id :label "Stored version" :reuse-existing true}
        result  (binding [cf/config (assoc cf/config :file-data-backend "storage")]
                  (::yres/body (post-rpc :create-file-snapshot (:id profile) request)))
        row-key {:file-id file-id :id (:id result)}
        payload (th/db-get :file-data row-key)
        storage (::sto/storage th/*system*)
        object  (sto/get-object storage (:storage-object-id payload))]
    {:request request
     :profile-id (:id profile)
     :row-key row-key
     :object object
     :path (sto/get-object-path storage object)}))

(t/deftest saving-a-version-with-missing-filesystem-bytes-reports-a-conflict
  (let [{:keys [request profile-id row-key object path]} (create-stored-snapshot)
        get-rows (fn []
                   [(-> (th/db-get :file-change row-key)
                        (update :features db/decode-pgarray #{})
                        (update :migrations db/decode-pgarray []))
                    (th/db-get :file-data row-key)
                    (th/db-get :storage-object {:id (:id object)})])
        before   (get-rows)
        _        (Files/delete ^Path path)
        response (post-rpc :create-file-snapshot profile-id request)
        error    (::yres/body response)]
    (t/is (= 409 (::yres/status response)))
    (t/is (= #{:type :code :hint :file-id :revn} (set (keys error))))
    (t/is (= :snapshot-version-conflict (:code error)))
    (t/is (= before (get-rows)))
    (t/is (= [(:id row-key)] (mapv :id (th/db-query :file-change {:file-id (:file-id row-key)}))))

    (t/testing "the older client does not receive an ID for the occupied slot"
      (let [response (post-rpc :create-file-snapshot profile-id (dissoc request :reuse-existing))]
        (t/is (= 409 (::yres/status response)))
        (t/is (= :snapshot-reload-required (get-in response [::yres/body :code])))
        (t/is (nil? (get-in response [::yres/body :id])))))

    (t/testing "preview and restore still fail when the snapshot cannot be read"
      (let [params   (assoc row-key :features cfeat/supported-features)
            preview  (th/command! (assoc params ::th/type :get-file-snapshot ::rpc/profile-id profile-id))
            restore  (post-rpc :restore-file-snapshot profile-id row-key)]
        (t/is (some? (:error preview)))
        (t/is (= 500 (::yres/status restore)))
        (t/is (zero? (:revn (th/db-get :file {:id (:file-id row-key)}))))))))

(t/deftest saving-a-version-keeps-nonmissing-storage-errors
  (let [{:keys [request profile-id path]} (create-stored-snapshot)
        input-stream io/input-stream
        get-bytes    sto/get-object-bytes]
    (t/testing "a denied filesystem read is not an absent object"
      (with-redefs [io/input-stream (fn [input & opts]
                                      (if (= path input)
                                        (throw (AccessDeniedException. "snapshot test object"))
                                        (apply input-stream input opts)))]
        (let [response (post-rpc :create-file-snapshot profile-id request)]
          (t/is (= 500 (::yres/status response)))
          (t/is (not= :snapshot-version-conflict (get-in response [::yres/body :code]))))))
    (t/testing "a timeout is not an absent object"
      (with-redefs [sto/get-object-bytes (fn [storage object]
                                           (if (= "file-data" (:bucket (meta object)))
                                             (throw (TimeoutException. "snapshot read timed out"))
                                             (get-bytes storage object)))]
        (let [response (post-rpc :create-file-snapshot profile-id request)]
          (t/is (= 500 (::yres/status response)))
          (t/is (not= :snapshot-version-conflict (get-in response [::yres/body :code]))))))))

(defn- create-version-with-stored-fragment
  [shared?]
  (let [profile     (th/create-profile* 1)
        file        (th/create-file* 1 {:profile-id (:id profile)
                                        :project-id (:default-project-id profile)})
        file-id     (:id file)
        page-id     (first (get-in file [:data :pages]))
        page-path   [:data :pages-index page-id]
        save        #(post-rpc :create-file-snapshot (:id profile) {:file-id file-id :reuse-existing true})
        snapshot-id (get-in (save) [::yres/body :id])
        pointer-id  (db/tx-run! th/*system*
                                (fn [cfg]
                                  (let [file        (bfc/get-file cfg file-id :lock-for-update? true)
                                        snapshot    (fsnap/get-snapshot cfg file-id snapshot-id)
                                        pointer     (get-in snapshot page-path)
                                        original-id (pmap/get-id pointer)
                                        original    {:file-id file-id :id original-id}
                                        fragment    (db/get cfg :file-data original)
                                        stored-id   (if shared? original-id (uuid/next))
                                        object-id   (fdata/upload-file-data cfg (assoc fragment :id stored-id))
                                        attrs       {:backend "storage" :storage-object-id object-id :data nil}]
                                    (t/is (= original-id (pmap/get-id (get-in file page-path))))
                                    (if shared?
                                      (db/update! cfg :file-data attrs original)
                                      (db/insert! cfg :file-data
                                                  (merge attrs
                                                         {:id stored-id :file-id file-id :type "fragment"
                                                          :metadata (:metadata fragment)})))
                                    (when-not shared?
                                      (let [data (:data (assoc-in snapshot page-path
                                                                  (pmap/create stored-id (meta pointer))))]
                                        (fdata/upsert! cfg {:id snapshot-id
                                                            :file-id file-id
                                                            :type "snapshot"
                                                            :backend "db"
                                                            :storage-object-id nil
                                                            :data (blob/encode data)})))
                                    stored-id)))
        fragment    (th/db-get :file-data {:file-id file-id :id pointer-id})
        storage     (::sto/storage th/*system*)
        object      (sto/get-object storage (:storage-object-id fragment))
        file        (bfc/get-file th/*system* file-id)
        snapshot    (fsnap/get-snapshot th/*system* file-id snapshot-id)]
    (t/is (= "storage" (:backend fragment)))
    (t/is (= :fs (:backend object)))
    (t/is (= pointer-id (pmap/get-id (get-in snapshot page-path))))
    (t/is (= shared? (= pointer-id (pmap/get-id (get-in file page-path)))))
    (t/is (= (:revn file) (:revn snapshot)))
    (t/is (= {:id snapshot-id :snapshot-result :existing}
             (select-keys (::yres/body (save)) [:id :snapshot-result])))
    {:file-id file-id
     :object-id (:id object)
     :path (sto/get-object-path storage object)
     :save save}))

(defn- get-version-storage-rows
  [file-id object-id]
  ;; JSON text compares the actual arrays and bytea values instead of JDBC
  ;; wrapper identities. Include all file_data rows, including the fragment.
  [(th/db-exec-one! ["SELECT to_jsonb(f)::text AS data FROM file f WHERE f.id = ?" file-id])
   (th/db-exec! ["SELECT to_jsonb(c)::text AS data FROM file_change c WHERE c.file_id = ? ORDER BY c.id" file-id])
   (th/db-exec! ["SELECT to_jsonb(fd)::text AS data FROM file_data fd WHERE fd.file_id = ? ORDER BY fd.id" file-id])
   (th/db-exec-one! ["SELECT to_jsonb(o)::text AS data FROM storage_object o WHERE o.id = ?" object-id])])

(t/deftest saving-a-version-preserves-a-read-error-on-a-shared-fragment
  (let [{:keys [file-id object-id path save]} (create-version-with-stored-fragment true)
        before (get-version-storage-rows file-id object-id)]
    (Files/delete ^Path path)
    (let [cause (try (bfc/get-file th/*system* file-id :realize? true)
                     (catch clojure.lang.ExceptionInfo cause cause))
          response (save)]
      (t/is (= ::stimpl/object-bytes-not-found (:code (ex-data cause))))
      (t/is (= 500 (::yres/status response)))
      (t/is (= {:type :server-error :code ::stimpl/object-bytes-not-found}
               (select-keys (::yres/body response) [:type :code])))
      (t/is (= before (get-version-storage-rows file-id object-id))))))

(t/deftest saving-a-version-distinguishes-a-missing-snapshot-only-fragment
  (let [{:keys [file-id object-id path save]} (create-version-with-stored-fragment false)
        before    (get-version-storage-rows file-id object-id)
        get-bytes sto/get-object-bytes]
    (t/testing "other read errors are not treated as absence"
      (with-redefs [sto/get-object-bytes (fn [storage object]
                                           (if (= object-id (:id object))
                                             (ex/raise :type :internal :code :fixture-storage-read-error)
                                             (get-bytes storage object)))]
        (let [response (save)]
          (t/is (= 500 (::yres/status response)))
          (t/is (= :fixture-storage-read-error (get-in response [::yres/body :code]))))))

    (Files/delete ^Path path)
    (t/is (map? (:data (bfc/get-file th/*system* file-id :realize? true))))
    (let [response (save)
          error    (::yres/body response)]
      (t/is (= 409 (::yres/status response)))
      (t/is (= :snapshot-version-conflict (:code error)))
      (t/is (= #{:type :code :hint :file-id :revn} (set (keys error))))
      (t/is (= before (get-version-storage-rows file-id object-id))))))

(defn- create-restore-fixture
  []
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        out     (th/command! {::th/type :create-file-snapshot
                              ::rpc/profile-id (:id profile)
                              :file-id (:id file)
                              :label "Restore target"})]
    (t/is (uuid? (get-in out [:result :id])))
    [file {::th/type :restore-file-snapshot
           ::rpc/profile-id (:id profile)
           :file-id (:id file)
           :id (get-in out [:result :id])}]))

(defn- transaction-blocked?
  [cfg pid operation]
  (let [deadline (+ (System/nanoTime) 10000000000)]
    (loop []
      (cond
        (:blocked (db/exec-one! cfg ["SELECT EXISTS (
                                      SELECT 1 FROM pg_locks
                                       WHERE NOT granted
                                         AND ?::integer = ANY(pg_blocking_pids(pid))
                                    ) AS blocked" pid]))
        true

        (or (realized? operation) (> (System/nanoTime) deadline))
        false

        :else
        (recur)))))

(defn- get-live-content
  [file-id]
  (-> (bfc/get-file th/*system* file-id :migrate? false :realize? true)
      (select-keys [:data :revn :vern])))

(defn- create-fragmented-restore-fixture
  []
  (let [[file params] (create-restore-fixture)
        file-id  (:id file)
        snapshot (fsnap/get-snapshot th/*system* file-id (:id params))
        page-id  (first (get-in snapshot [:data :pages]))
        pointer  (get-in snapshot [:data :pages-index page-id])]
    (t/is (pmap/pointer-map? pointer))
    (update-file! :profile-id (::rpc/profile-id params)
                  :file-id file-id
                  :changes [{:type :mod-page :id page-id :name "Current page"}])
    (let [id     (pmap/get-id pointer)
          live   (bfc/get-file th/*system* file-id :migrate? false)
          before (get-live-content file-id)]
      (t/is (not (contains? (fdata/get-used-pointer-ids (:data live)) id)))
      {:params params
       :snapshot snapshot
       :fragment {:file-id file-id :id id}
       :before before})))

(defn- check-rejected-restore
  [{:keys [params before]}]
  (let [file-id (:file-id params)
        row     {:file-id file-id :id file-id}
        prior   (th/db-get :file-data row)
        sent    (atom [])
        out     (with-redefs [mbus/pub! (fn [_ & {:keys [message]}]
                                          (swap! sent conj message))]
                  (th/command! params))
        current (th/db-get :file-data row)
        backups (th/db-query :file-change {:file-id file-id
                                           :revn (:revn before)
                                           :kind fchanges/snapshot-kind}
                             {::db/remove-deleted false})
        file    (th/db-get :file {:id file-id})]
    (t/is (some? (:error out)))
    (t/is (empty? (filter #(= :file-restored (:type %)) @sent)))
    (t/is (= (select-keys before [:revn :vern]) (select-keys file [:revn :vern])))
    (t/is (= (:storage-object-id prior) (:storage-object-id current)))
    (t/is (= (seq (:data prior)) (seq (:data current))))
    (t/is (empty? backups))
    (:error out)))

(t/deftest restore-rejects-a-missing-snapshot-fragment
  (let [{:keys [fragment] :as fixture} (create-fragmented-restore-fixture)]
    (th/db-force-delete :file-data fragment)
    (check-rejected-restore fixture)))

(t/deftest restore-rejects-a-marked-snapshot-fragment
  (let [{:keys [fragment] :as fixture} (create-fragmented-restore-fixture)]
    (th/db-update! :file-data {:deleted-at (ct/in-future {:days 1})} fragment)
    (check-rejected-restore fixture)
    (t/is (some? (:deleted-at (th/db-get :file-data fragment {::db/remove-deleted false}))))))

(t/deftest restore-rejects-a-snapshot-fragment-without-content
  (let [{:keys [fragment] :as fixture} (create-fragmented-restore-fixture)]
    (th/db-update! :file-data {:data (blob/encode nil)} fragment)
    (check-rejected-restore fixture)))

(t/deftest restore-rejects-a-snapshot-fragment-that-cannot-be-decoded
  (let [{:keys [fragment] :as fixture} (create-fragmented-restore-fixture)]
    (th/db-update! :file-data {:data (byte-array [0 0 0 0 0 0])} fragment)
    (check-rejected-restore fixture)))

(t/deftest restore-rejects-a-snapshot-fragment-with-the-wrong-type
  (let [{:keys [fragment] :as fixture} (create-fragmented-restore-fixture)]
    (th/db-update! :file-data {:type "snapshot"} fragment)
    (check-rejected-restore fixture)))

(t/deftest restore-rejects-a-snapshot-pointer-without-file-id
  (let [{:keys [params snapshot fragment] :as fixture} (create-fragmented-restore-fixture)
        page-id  (first (get-in snapshot [:data :pages]))
        data     (assoc-in (:data snapshot) [:pages-index page-id]
                           (pmap/->PointerMap (:id fragment) {} {} false false))]
    (th/db-update! :file-data {:data (blob/encode data)}
                   {:file-id (:file-id params) :id (:id params)})
    (t/is (th/ex-of-code? (check-rejected-restore fixture) :pointer-without-file-id))))

(t/deftest restore-rejects-a-snapshot-pointer-owned-by-another-file
  (let [{:keys [params snapshot fragment] :as fixture} (create-fragmented-restore-fixture)
        page-id (first (get-in snapshot [:data :pages]))
        pointer (th/fragment-pointer (uuid/random) (:id fragment) page-id)
        data    (assoc-in (:data snapshot) [:pages-index page-id] pointer)]
    (th/db-update! :file-data {:data (blob/encode data)}
                   {:file-id (:file-id params) :id (:id params)})
    (t/is (th/ex-of-code? (check-rejected-restore fixture) :foreign-snapshot-fragment))))

(t/deftest restore-rejects-an-expired-snapshot-payload
  (let [{:keys [params] :as fixture} (create-fragmented-restore-fixture)]
    (th/db-update! :file-data {:deleted-at (ct/in-past {:days 1})}
                   {:file-id (:file-id params) :id (:id params)})
    (t/is (th/ex-of-code? (check-rejected-restore fixture) :snapshot-without-data))))

(t/deftest restore-rejects-an-unreadable-snapshot-fragment-in-storage
  (let [{:keys [params fragment] :as fixture} (create-fragmented-restore-fixture)
        result  (th/run-task! :offload-file-data {:file-id (:file-id params)})
        row     (th/db-get :file-data fragment)
        storage (::sto/storage th/*system*)
        object  (sto/get-object storage (:storage-object-id row))]
    (t/is (pos? (:offloaded result)))
    (t/is (= "storage" (:backend row)))
    (Files/delete ^Path (sto/get-object-path storage object))
    (check-rejected-restore fixture)))

(t/deftest restore-rejects-a-snapshot-without-a-payload
  (let [{:keys [params] :as fixture} (create-fragmented-restore-fixture)]
    (th/db-force-delete :file-data {:file-id (:file-id params) :id (:id params)})
    (t/is (th/ex-of-code? (check-rejected-restore fixture) :snapshot-without-data))))

(t/deftest restore-accepts-a-legacy-snapshot-payload
  (let [{:keys [params snapshot]} (create-fragmented-restore-fixture)
        file-id (:file-id params)
        where   {:file-id file-id :id (:id params)}
        data    (:data (fdata/realize th/*system* snapshot))]
    (th/db-update! :file-change {:data (blob/encode data)} where)
    (th/db-force-delete :file-data where)
    (t/is (nil? (:error (th/command! params))))
    (t/is (= data (:data (get-live-content file-id))))))

(t/deftest restore-keeps-the-snapshot-locked-through-publication
  (let [{:keys [params]} (create-fragmented-restore-fixture)
        file-id        (:file-id params)
        system-version (fsnap/create! th/*system* (bfc/get-file th/*system* file-id)
                                      {:label "System version"})
        snapshot       {:file-id file-id :id (:id system-version)}
        update-file    bfc/update-file!
        publishing     (promise)
        resume-restore (promise)]
    (t/is (some? (:deleted-at system-version)))
    (with-redefs [bfc/update-file!
                  (fn [& args]
                    (deliver publishing true)
                    (when (= ::timeout (deref resume-restore 30000 ::timeout))
                      (throw (ex-info "Timed out waiting for snapshot GC" {})))
                    (apply update-file args))]
      (let [restore (future (th/command! (assoc params :id (:id system-version))))]
        (try
          (when (t/is (= true (deref publishing 10000 ::timeout)))
            (th/run-task! :objects-gc {:skip-delay true})
            (t/is (some? (th/db-get :file-data snapshot {::db/remove-deleted false})))
            (t/is (some? (th/db-get :file-change snapshot {::db/remove-deleted false}))))
          (finally
            (deliver resume-restore true)
            (let [out (deref restore 10000 ::timeout)]
              (t/is (map? out))
              (t/is (nil? (:error out))))))))
    (t/is (pos? (:processed (th/run-task! :objects-gc {:skip-delay true}))))
    (t/is (nil? (th/db-get :file-data snapshot {::db/remove-deleted false})))
    (t/is (nil? (th/db-get :file-change snapshot {::db/remove-deleted false})))
    (t/is (map? (:data (get-live-content file-id))))))

(defn- create-system-restore-fixture
  []
  (let [[file params] (create-restore-fixture)
        file-id  (:id file)
        profile  (::rpc/profile-id params)
        page-id  (first (get-in file [:data :pages]))
        _        (update-file! :profile-id profile
                               :file-id file-id
                               :changes [{:type :mod-page :id page-id :name "System version"}])
        snapshot (db/tx-run! th/*system*
                             (fn [cfg]
                               (fsnap/create! cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                              {:profile-id profile
                                               :created-by "system"
                                               :label "System version"
                                               :deleted-at (ct/in-future {:hours 1})})))
        restore  (assoc params :id (:id snapshot))]
    {:where {:file-id file-id :id (:id snapshot)}
     :restore restore
     :pin (assoc restore ::th/type :update-file-snapshot :label "Pinned version")}))

(defn- snapshot-retention-state
  [where]
  (let [opts {::db/remove-deleted false}]
    {:history (select-keys (th/db-get :file-change where opts)
                           [:label :created-by :deleted-at :updated-at])
     :payload (select-keys (th/db-get :file-data where opts)
                           [:deleted-at :modified-at])}))

(t/deftest pin-and-restore-of-the-same-snapshot-do-not-deadlock
  (let [{:keys [where restore pin]} (create-system-restore-fixture)
        exec-one   db/exec-one!
        locked     (promise)
        resume     (promise)]
    (with-redefs [db/exec-one!
                  (fn [cfg [sql file-id snapshot-id :as query] & opts]
                    ;; The restore has acquired file_change but has not
                    ;; yet attempted to lock the file_data payload.
                    (when (and (= (:file-id where) file-id)
                               (= (:id where) snapshot-id)
                               (str/starts-with? sql "SELECT type, deleted_at FROM file_data")
                               (not (realized? locked)))
                      (deliver locked (:pid (exec-one cfg ["SELECT pg_backend_pid() AS pid"])))
                      (when (= ::timeout (deref resume 30000 ::timeout))
                        (throw (ex-info "Timed out waiting for the concurrent pin" {}))))
                    (apply exec-one cfg query opts))]
      (let [restored   (future (th/command! restore))
            pin-result (volatile! nil)]
        (try
          (let [pid (deref locked 10000 ::timeout)]
            (when (t/is (integer? pid))
              (let [pinned (future (th/command! pin))]
                (vreset! pin-result pinned)
                (t/is (transaction-blocked? th/*system* pid pinned)))))
          (finally
            (deliver resume true)
            (let [out (deref restored 10000 ::timeout)]
              (t/is (map? out))
              (t/is (nil? (:error out))))
            (when-let [pinned @pin-result]
              (let [out (deref pinned 10000 ::timeout)]
                (t/is (nil? (:error out)))
                (t/is (true? (:result out)))))))))
    (t/is (= "Pinned version" (get-in (snapshot-retention-state where) [:history :label])))))

(t/deftest pin-rechecks-expiry-after-the-file-lock
  (let [now    (ct/inst "2026-12-03T14:00:00Z")
        clock  (atom now)]
    (with-redefs [ct/now (fn [] @clock)]
      (let [{:keys [where pin]} (create-system-restore-fixture)
            before (snapshot-retention-state where)
            expiry (get-in before [:history :deleted-at])
            pinned (db/tx-run! th/*system*
                               (fn [cfg]
                                 (bfc/get-file cfg (:file-id where)
                                               :load-data? false
                                               :load-migrations? false
                                               :lock-for-update? true)
                                 (let [pid    (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"]))
                                       result (future (th/command! pin))]
                                   (t/is (transaction-blocked? cfg pid result))
                                   (reset! clock expiry)
                                   result)))
            out    (deref pinned 10000 ::timeout)]
        (t/is (th/ex-of-code? (:error out) :snapshot-not-found))
        (t/is (= before (snapshot-retention-state where)))
        (th/run-task! :objects-gc {})
        (t/is (nil? (th/db-get :file-change where {::db/remove-deleted false})))
        (t/is (nil? (th/db-get :file-data where {::db/remove-deleted false})))))))

(t/deftest pin-rejects-a-snapshot-whose-payload-was-purged
  (let [{:keys [where pin]} (create-system-restore-fixture)
        opts   {::db/remove-deleted false}
        before (snapshot-retention-state where)]
    ;; A live snapshot can lose its payload first: objects-gc skips the
    ;; locked history row but not the separately eligible data row.
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/exec-one! cfg ["SELECT id FROM file_change WHERE file_id = ? AND id = ? FOR SHARE"
                                     (:file-id where) (:id where)])
                  (th/run-task! :objects-gc {:skip-delay true})))
    (t/is (nil? (th/db-get :file-data where opts)))
    (t/is (th/ex-of-code? (:error (th/command! pin)) :snapshot-without-data))
    (t/is (= (:history before) (:history (snapshot-retention-state where))))))

(t/deftest pin-keeps-a-live-snapshot-after-its-original-expiry
  (binding [ct/*clock* (ct/fixed-clock (ct/inst "2026-12-03T14:00:00Z"))]
    (let [{:keys [where restore pin]} (create-system-restore-fixture)
          before   (snapshot-retention-state where)
          pin-time (ct/in-future {:minutes 30})]
      (binding [ct/*clock* (ct/fixed-clock pin-time)]
        (t/is (true? (:result (th/command! pin)))))
      (binding [ct/*clock* (ct/fixed-clock (get-in before [:history :deleted-at]))]
        (th/run-task! :objects-gc {})
        (let [{:keys [history payload]} (snapshot-retention-state where)]
          (t/is (= "user" (:created-by history)))
          (t/is (= pin-time (:updated-at history)))
          (t/is (nil? (:deleted-at history)))
          (t/is (nil? (:deleted-at payload))))
        (t/is (some? (:data (fsnap/get-snapshot th/*system* (:file-id where) (:id where)))))
        (t/is (nil? (:error (th/command! restore))))))))

(t/deftest pin-can-share-the-file-lock
  (let [{:keys [where pin]} (create-system-restore-fixture)
        result (db/tx-run! th/*system*
                           (fn [cfg]
                             (bfc/get-file cfg (:file-id where)
                                           :load-data? false
                                           :load-migrations? false
                                           :lock-for-share? true)
                             (let [pinned (future (th/command! pin))]
                               (t/is (true? (:result (deref pinned 10000 ::timeout))))
                               pinned)))]
    (t/is (true? (:result (deref result 10000 ::timeout))))))

(t/deftest pin-rejects-an-unreadable-snapshot-payload-in-storage
  (let [[file restore] (create-restore-fixture)
        where   {:file-id (:id file) :id (:id restore)}
        pin     (assoc restore ::th/type :update-file-snapshot :label "Pinned version")
        result  (th/run-task! :offload-file-data {:file-id (:id file)})
        row     (th/db-get :file-data where)
        storage (::sto/storage th/*system*)
        object  (sto/get-object storage (:storage-object-id row))
        before  (snapshot-retention-state where)]
    (t/is (pos? (:offloaded result)))
    (t/is (= "storage" (:backend row)))
    (Files/delete ^Path (sto/get-object-path storage object))
    (t/is (th/ex-of-code? (:error (th/command! pin)) ::stimpl/object-bytes-not-found))
    (t/is (= before (snapshot-retention-state where)))))

(t/deftest pin-keeps-a-legacy-snapshot-readable
  (let [{:keys [where pin]} (create-system-restore-fixture)
        data (:data (fdata/realize th/*system*
                                   (fsnap/get-snapshot th/*system* (:file-id where) (:id where))))]
    (th/db-update! :file-change {:data (blob/encode data)} where)
    (th/db-force-delete :file-data where)
    (t/is (true? (:result (th/command! pin))))
    (t/is (= "Pinned version" (get-in (snapshot-retention-state where) [:history :label])))
    (t/is (= data (:data (fsnap/get-snapshot th/*system* (:file-id where) (:id where)))))))

(t/deftest snapshot-preview-applies-pending-migrations
  ;; A snapshot taken while a migration was pending stores the old
  ;; format. The preview must apply the pending migration in memory
  ;; (the same pure step a normal read runs) instead of handing the old
  ;; format to the UI, and must not persist anything: the stored
  ;; version keeps its data so restoring it re-migrates on next read.
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared false})
        file-id  (:id file)
        page-id  (first (get-in file [:data :pages]))
        shape-id (uuid/random)]

    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes [{:type :add-obj
                             :page-id page-id
                             :id shape-id
                             :parent-id uuid/zero
                             :frame-id uuid/zero
                             :components-v2 true
                             :obj (-> (cts/setup-shape {:id shape-id
                                                        :name "rect"
                                                        :frame-id uuid/zero
                                                        :parent-id uuid/zero
                                                        :type :rect})
                                      (assoc :applied-tokens {:stroke-width "token"}))}])

    ;; Force the 0031 migration on the next save.
    (th/db-delete! :file-migration {:file-id file-id
                                    :name "0031-migrate-stroke-width-token-attr"})

    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 1
                  :changes [{:type :add-page :name "b" :id (uuid/random)}])

    (let [snapshot (->> (th/db-query :file-change {:file-id file-id})
                        (filter #(and (= fchanges/snapshot-kind (:kind %))
                                      (= 1 (:revn %))))
                        (first))
          snapshot-id (:id snapshot)
          stored      (fdata/realize th/*system*
                                     (assoc (fsnap/get-snapshot th/*system* file-id snapshot-id)
                                            :id file-id))
          out         (th/command! {::th/type :get-file-snapshot
                                    ::rpc/profile-id (:id profile)
                                    :file-id file-id
                                    :id snapshot-id
                                    :features cfeat/supported-features})]

      (t/is (uuid? snapshot-id))

      ;; The stored version keeps the old format and the pending
      ;; migration: the preview must not touch the stored row.
      (t/is (not (contains? (set (:migrations stored))
                            "0031-migrate-stroke-width-token-attr")))
      (t/is (= {:stroke-width "token"}
               (get-in stored [:data :pages-index page-id
                               :objects shape-id :applied-tokens])))

      ;; The preview migrates it in memory.
      (t/is (nil? (:error out)))
      (t/is (= file-id (get-in out [:result :data :id])))
      (let [tokens (get-in out [:result :data :pages-index page-id
                                :objects shape-id :applied-tokens])]
        (t/is (not (contains? tokens :stroke-width)))
        (t/is (contains? tokens :stroke-width-top))
        (t/is (contains? tokens :stroke-width-bottom)))

      ;; The migration branch materializes the pointers only: the objects
      ;; keep the `ObjectsMap` structure, like in an already-migrated
      ;; snapshot.
      (t/is (omap/objects-map?
             (get-in out [:result :data :pages-index page-id :objects])))

      ;; The preview declared the migrated set in the payload.
      (t/is (contains? (set (get-in out [:result :migrations]))
                       "0031-migrate-stroke-width-token-attr")))

    ;; Nothing was persisted by the preview.
    (let [snapshot-id (:id (->> (th/db-query :file-change {:file-id file-id})
                                (filter #(and (= fchanges/snapshot-kind (:kind %))
                                              (= 1 (:revn %))))
                                (first)))
          stored      (fdata/realize th/*system*
                                     (assoc (fsnap/get-snapshot th/*system* file-id snapshot-id)
                                            :id file-id))]
      (t/is (= {:stroke-width "token"}
               (get-in stored [:data :pages-index page-id
                               :objects shape-id :applied-tokens]))))))

(t/deftest saving-a-version-does-not-reuse-the-state-from-before-a-read-time-migration
  (let [profile   (th/create-profile* 1)
        file      (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)})
        file-id   (:id file)
        page-id   (first (get-in file [:data :pages]))
        shape-id  (uuid/next)
        migration "0031-migrate-stroke-width-token-attr"
        token-key [:data :pages-index page-id :objects shape-id :applied-tokens]]
    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :changes [{:type :add-obj :page-id page-id :id shape-id
                             :parent-id uuid/zero :frame-id uuid/zero :components-v2 true
                             :obj (assoc (cts/setup-shape {:id shape-id :name "Rect" :type :rect
                                                           :parent-id uuid/zero :frame-id uuid/zero})
                                         :applied-tokens {:stroke-width "token"})}])
    (th/db-delete! :file-migration {:file-id file-id :name migration})
    (let [snapshot (db/tx-run! th/*system*
                               (fn [cfg]
                                 (let [old (bfc/get-file cfg file-id :migrate? false :lock-for-update? true)]
                                   (fsnap/create! cfg old {:created-by "system"
                                                           :label "internal/snapshot/1"}))))
          _        (bfc/get-file th/*system* file-id)
          result   (th/command! {::th/type :create-file-snapshot
                                 ::rpc/profile-id (:id profile)
                                 :file-id file-id
                                 :label "After migration"
                                 :reuse-existing true})
          live     (bfc/get-file th/*system* file-id :realize? true :migrate? false)
          original (->> (fsnap/get-snapshot th/*system* file-id (:id snapshot))
                        (#(assoc % :id file-id))
                        (fdata/realize th/*system*))]
      ;; Until revision accounting covers read-time migrations, the same
      ;; revision number can denote two states.
      (t/is (= (:revn snapshot) (:revn live) 1))
      (t/is (= {:stroke-width "token"} (get-in original token-key)))
      (t/is (contains? (get-in live token-key) :stroke-width-top))
      (t/is (= :snapshot-version-conflict (th/ex-code (:error result))))
      (t/is (= {:label "internal/snapshot/1" :created-by "system"}
               (select-keys original [:label :created-by]))))))

(t/deftest snapshot-preview-keeps-objects-map-for-any-client
  ;; `fdata/objects-map` is not negotiated: the preview materializes the
  ;; pointers but the pages keep the `ObjectsMap` structure, whatever the
  ;; client declares. Converting it here would rewrite the page map.
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared false})
        file-id  (:id file)
        page-id  (first (get-in file [:data :pages]))
        shape-id (uuid/random)
        _        (update-file! :profile-id (:id profile)
                               :file-id file-id
                               :revn 0
                               :changes [{:type :add-obj
                                          :page-id page-id
                                          :id shape-id
                                          :parent-id uuid/zero
                                          :frame-id uuid/zero
                                          :components-v2 true
                                          :obj (cts/setup-shape
                                                {:id shape-id
                                                 :name "rect"
                                                 :frame-id uuid/zero
                                                 :parent-id uuid/zero
                                                 :type :rect})}])

        snapshot-id (:id (:result (th/command! {::th/type :create-file-snapshot
                                                ::rpc/profile-id (:id profile)
                                                :file-id file-id
                                                :label "v1"})))
        without-feature (th/command! {::th/type :get-file-snapshot
                                      ::rpc/profile-id (:id profile)
                                      :file-id file-id
                                      :id snapshot-id
                                      :features (disj cfeat/supported-features
                                                      "fdata/objects-map")})]

    (t/is (nil? (:error without-feature)))
    (t/is (omap/objects-map?
           (get-in without-feature [:result :data :pages-index page-id :objects])))))

(t/deftest snapshot-preview-migrates-legacy-snapshots-without-migrations
  ;; Snapshots written before the `migrations` column existed (SQL
  ;; migration 0140) store NULL and the format version of their time.
  ;; The decoder must hand an ordered set (a vector would make
  ;; `need-migration?` compare indexes), and the preview must
  ;; regenerate the applied set from the stored version, migrate the
  ;; data in memory and leave the row untouched.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        snap-id (:id (:result (th/command! {::th/type :create-file-snapshot
                                            ::rpc/profile-id (:id profile)
                                            :file-id file-id
                                            :label "legacy"})))]

    (t/is (d/ordered-set? (:migrations (fsnap/get-snapshot th/*system* file-id snap-id))))

    ;; Turn the version into a pre-0140 snapshot: no applied set and an
    ;; old format version.
    (th/db-exec! ["UPDATE file_change SET migrations = NULL, version = 60 WHERE id = ?"
                  snap-id])

    (let [stored (fsnap/get-snapshot th/*system* file-id snap-id)
          out    (th/command! {::th/type :get-file-snapshot
                               ::rpc/profile-id (:id profile)
                               :file-id file-id
                               :id snap-id
                               :features cfeat/supported-features})
          result (:result out)]

      (t/is (nil? (:migrations stored)))
      (t/is (= 60 (:version stored)))

      (t/is (nil? (:error out)))
      (t/is (d/ordered-set? (:migrations result)))
      ;; The preview regenerates everything the stored version lacks
      ;; instead of trusting the absent applied set.
      (t/is (= cfd/version (:version result)))
      (t/is (= (into #{} fmg/available-migrations)
               (set (:migrations result))))
      (t/is (set/subset? (into #{} (fmg/generate-migrations-from-version cfd/version))
                         (set (:migrations result))))

      ;; Nothing is persisted.
      (let [stored (fsnap/get-snapshot th/*system* file-id snap-id)]
        (t/is (nil? (:migrations stored)))
        (t/is (= 60 (:version stored)))))))
(t/deftest snapshots-require-file-id
  ;; Since version 2.20 the snapshot commands require the `file-id`
  ;; parameter, so partition pruning can always be applied on the
  ;; `file_change` table.
  (let [profile (th/create-profile* 1 {:is-active true})
        team-id (:default-team-id profile)
        proj-id (:default-project-id profile)

        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id proj-id
                                    :is-shared false})

        snapshot
        (let [params {::th/type :create-file-snapshot
                      ::rpc/profile-id (:id profile)
                      :file-id (:id file)
                      :label "label1"}
              out    (th/command! params)]
          ;; (th/print-result! out)

          (t/is (nil? (:error out)))
          (:result out))]

    (doseq [type [:update-file-snapshot :lock-file-snapshot
                  :unlock-file-snapshot :delete-file-snapshot]]
      (let [params (merge {::th/type type
                           ::rpc/profile-id (:id profile)
                           :id (:id snapshot)}
                          (when (= type :update-file-snapshot)
                            {:label "label2"}))
            out    (th/command! params)]

        (t/testing (str (name type) " without file-id")
          (t/is (th/ex-of-code? (:error out) :params-validation)))))))

(t/deftest snapshots-reject-a-file-id-that-does-not-match
  ;; The snapshot commands filter by `file_id` so that, once `file_change` is
  ;; hash-partitioned by it, the lookup prunes to a single partition. Sending
  ;; a `file-id` of another file must not find nor touch the snapshot.
  (let [profile  (th/create-profile* 1 {:is-active true})
        file-a   (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared false})
        file-b   (th/create-file* 2 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared false})

        snapshot (-> (th/command! {::th/type :create-file-snapshot
                                   ::rpc/profile-id (:id profile)
                                   :file-id (:id file-a)
                                   :label "label1"})
                     :result)]

    (doseq [type [:update-file-snapshot :lock-file-snapshot
                  :unlock-file-snapshot :delete-file-snapshot]]
      (let [params (merge {::th/type type
                           ::rpc/profile-id (:id profile)
                           :file-id (:id file-b)
                           :id (:id snapshot)}
                          (when (= type :update-file-snapshot)
                            {:label "label2"}))
            out    (th/command! params)]

        (t/testing (name type)
          (t/is (th/ex-info? (:error out)))
          (t/is (= :not-found (:type (ex-data (:error out)))))
          (t/is (= :snapshot-not-found (:code (ex-data (:error out)))))
          (t/is (= "label1"
                   (:label (th/db-get :file-change {:id (:id snapshot)}
                                      {::db/remove-deleted false})))
                "the snapshot of file-a stays intact"))))))

(t/deftest file-change-mutations-maintain-updated-at
  ;; `updated_at` is the per-row watermark used by the online partitioning
  ;; copy of `file_change` (hash partitioning by file_id): every mutation
  ;; must bump it, otherwise the copy misses the row. Lock, unlock and the
  ;; soft-delete used to leave it stale.
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared false})

        snapshot
        (let [params {::th/type :create-file-snapshot
                      ::rpc/profile-id (:id profile)
                      :file-id (:id file)
                      :label "label1"}
              out    (th/command! params)]
          ;; (th/print-result! out)

          (t/is (nil? (:error out)))
          (:result out))

        stale-at #inst "2020-01-01T00:00:00.000Z"]

    (doseq [type [:lock-file-snapshot :unlock-file-snapshot
                  :update-file-snapshot :delete-file-snapshot]]
      (t/testing (name type)
        ;; make the row look old, so the mutation has to bump it
        (th/db-update! :file-change {:updated-at stale-at}
                       {:id (:id snapshot)}
                       {::db/remove-deleted false})

        (let [params (cond-> {::th/type type
                              ::rpc/profile-id (:id profile)
                              :file-id (:id file)
                              :id (:id snapshot)}
                       (= :update-file-snapshot type)
                       (assoc :label "renamed"))
              out    (th/command! params)
              row    (th/db-get :file-change {:id (:id snapshot)}
                                {::db/remove-deleted false})]

          (t/is (nil? (:error out)))
          (t/is (true? (:result out)))
          (t/is (pos? (- (inst-ms (:updated-at row)) (inst-ms stale-at)))
                "updated_at must be bumped by the mutation")
          (t/is (<= (inst-ms (:updated-at row)) (inst-ms (ct/now)))
                "updated_at must not be in the future")
          (t/is (<= (- (inst-ms (ct/now)) (inst-ms (:updated-at row))) 60000)
                "updated_at must be the moment of the mutation")
          (when (= type :delete-file-snapshot)
            (t/is (< (inst-ms (:updated-at row)) (inst-ms (:deleted-at row)))
                  "the soft delete must not stamp updated_at with the future deleted_at")))))

    (t/testing "the deleted snapshot is marked as deleted"
      (t/is (some? (:deleted-at (th/db-get :file-change {:id (:id snapshot)}
                                           {::db/remove-deleted false})))))

    ;; process the delete-object job enqueued by the snapshot delete
    (th/run-pending-jobs)))

(t/deftest unknown-snapshot-is-reported-as-not-found
  ;; The error points at the id that was not found: the snapshots are looked
  ;; up by id, not by label. Both commands that resolve a snapshot report it
  ;; the same way.
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})

        params  {::rpc/profile-id (:id profile)
                 :file-id (:id file)
                 :id (uuid/random)}]

    (doseq [type [:restore-file-snapshot :get-file-snapshot]]
      (t/testing (name type)
        (let [out (th/command! (assoc params ::th/type type))]

          (t/is (th/ex-of-code? (:error out) :snapshot-not-found))
          (t/is (= "unable to find snapshot with the provided id"
                   (:hint (ex-data (:error out))))))))))

(t/deftest revision-and-snapshot-carry-different-content
  ;; A revision is the delta of a save: it carries the changes and nothing
  ;; else. A snapshot is the state of the file at a point: it carries the
  ;; features and the migrations.
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        page-id (uuid/random)]

    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :revn 0
     :changes
     [{:type :add-page
       :name "test"
       :id page-id}])

    (t/testing "the revision carries the changes and not the features"
      (let [rows     (th/db-query :file-change {:file-id (:id file)})
            revision (first (filter #(= fchanges/revision-kind (:kind %)) rows))]

        (t/is (some? revision))
        (t/is (nil? (:deleted-at revision)))
        (t/is (some? (:changes revision)))
        (t/is (nil? (:features revision)))

        (t/testing "the live revision cannot be previewed as a snapshot"
          (let [out (th/command! {::th/type :get-file-snapshot
                                  ::rpc/profile-id (:id profile)
                                  :file-id (:id file)
                                  :id (:id revision)})]
            (t/is (= :snapshot-not-found (:code (ex-data (:error out)))))))))

    (t/testing "the snapshot carries the migrations and the features"
      (let [out (th/command! {::th/type :create-file-snapshot
                              ::rpc/profile-id (:id profile)
                              :file-id (:id file)
                              :label "label1"})]

        (t/is (nil? (:error out)))

        (let [snapshot (th/db-get :file-change {:id (get-in out [:result :id])})]
          (t/is (= "label1" (:label snapshot)))
          (t/is (some? (:migrations snapshot)))
          (t/is (some? (:features snapshot))))))))

(t/deftest file-change-rows-have-a-kind
  ;; The kind tells the two kinds of rows of `file_change` apart: a snapshot
  ;; (1) and a revision (2). The values are the contract with the database.
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        page-id (uuid/random)]

    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :revn 0
     :changes
     [{:type :add-page
       :name "test"
       :id page-id}])

    (t/testing "the revision is a revision"
      (let [rows     (th/db-query :file-change {:file-id (:id file)})
            revision (first (filter :changes rows))]

        (t/is (some? revision))
        (t/is (= 2 (:kind revision)))))

    (t/testing "the snapshot is a snapshot"
      (let [out (th/command! {::th/type :create-file-snapshot
                              ::rpc/profile-id (:id profile)
                              :file-id (:id file)
                              :label "label1"})]

        (t/is (nil? (:error out)))

        (let [snapshot (th/db-get :file-change {:id (get-in out [:result :id])})]
          (t/is (= 1 (:kind snapshot))))))))
