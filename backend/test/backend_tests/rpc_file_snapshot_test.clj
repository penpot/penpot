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
   [app.common.files.revision-replay :as replay]
   [app.common.pprint :as pp]
   [app.common.schema :as sm]
   [app.common.thumbnails :as thc]
   [app.common.time :as ct]
   [app.common.types.file.revision :as revision]
   [app.common.types.objects-map :as omap]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.db.sql :as sql]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.features.file-migrations :as fmigr]
   [app.features.file-snapshots :as fsnap]
   [app.http :as http]
   [app.http.errors :as errors]
   [app.http.middleware :as mw]
   [app.http.session :as session]
   [app.msgbus :as mbus]
   [app.rpc :as rpc]
   [app.rpc.commands.files :as files]
   [app.rpc.commands.files-update :as files-update]
   [app.rpc.quotes :as quotes]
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
   java.sql.SQLException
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
(defn- await-snapshot-step
  [pending]
  (let [result (deref pending 10000 ::timeout)]
    (when (= result ::timeout)
      (throw (ex-info "Timed out waiting for snapshot or save" {})))
    result))

(defn- mark-parent-during-request
  [request table id wrap]
  (let [paused  (promise)
        release (promise)
        pause   (fn []
                  (when (deliver paused true)
                    (await-snapshot-step release)))]
    (with-redefs-fn
      (wrap pause)
      (fn []
        (let [pending (future (th/command! request))]
          (try
            (await-snapshot-step paused)
            (db/tx-run! th/*system*
                        (fn [cfg]
                          (db/exec-one! cfg ["SET LOCAL lock_timeout = '3s'"])
                          (db/update! cfg table {:deleted-at (ct/now)} {:id id})))
            (deliver release true)
            (await-snapshot-step pending)
            (finally
              (deliver release true)
              (await-snapshot-step pending))))))))

(defn- save-rect-request
  [profile file]
  {::th/type :update-file-v2
   ::rpc/profile-id (:id profile)
   :id (:id file)
   :session-id (uuid/random)
   :revn 0
   :vern 0
   :features cfeat/supported-features
   :commits [(th/editor-commit [(th/add-rect-change (first (get-in file [:data :pages])) (uuid/random))])]})

(defn- get-history-state
  [file-id]
  (into #{}
        (map #(select-keys % [:id :kind :revn :base-source-change-id :created-by :profile-id :label :deleted-at :updated-at]))
        (th/db-query :file-change {:file-id file-id} {::db/remove-deleted false})))

(t/deftest save-does-not-persist-after-project-deletion
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        file-id  (:id file)
        before   (set (map :id (th/db-query :file-data {:file-id file-id})))
        history  (get-history-state file-id)
        get-file files-update/get-file
        request  (save-rect-request profile file)
        out      (mark-parent-during-request
                  request :project (:project-id file)
                  (fn [pause]
                    {#'files-update/get-file (fn [cfg id]
                                               (let [file (get-file cfg id)]
                                                 (pause)
                                                 file))}))]
    (t/is (th/ex-of-type? (:error out) :not-found))
    (t/is (= 0 (:revn (th/db-get :file {:id file-id}))))
    (t/is (= history (get-history-state file-id)))
    (t/is (= before (set (map :id (th/db-query :file-data {:file-id file-id})))))))

(t/deftest save-succeeds-while-project-is-locked
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        request (save-rect-request profile file)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/get-by-id cfg :project (:project-id file) {::db/for-update true})
                  (let [pending (future (th/command! request))]
                    (try
                      (t/is (th/success? (await-snapshot-step pending)))
                      (finally
                        (future-cancel pending))))))
    (t/is (= 1 (:revn (th/db-get :file {:id (:id file)}))))
    (t/is (= #{0 1} (into #{} (map :revn) (th/db-query :file-change {:file-id (:id file) :kind 2}))))))

(t/deftest snapshot-creation-rechecks-team-after-initial-permission-check
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        history (get-history-state (:id file))
        check   files/check-edition-permissions!
        request {::th/type :create-file-snapshot
                 ::rpc/profile-id (:id profile)
                 :file-id (:id file)
                 :label "late"}
        out     (mark-parent-during-request
                 request :team (:default-team-id profile)
                 (fn [pause]
                   {#'files/check-edition-permissions! (fn [& args]
                                                         (let [result (apply check args)]
                                                           (pause)
                                                           result))}))]
    (t/is (th/ex-of-type? (:error out) :not-found))
    (t/is (= history (get-history-state (:id file))))))

(t/deftest snapshot-restore-does-not-write-after-team-deletion
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        file-id  (:id file)
        snapshot (th/command! {::th/type :create-file-snapshot
                               ::rpc/profile-id (:id profile)
                               :file-id file-id
                               :label "v1"})
        snap-id  (get-in snapshot [:result :id])
        history  (get-history-state file-id)
        get-file bfc/get-minimal-file
        request  {::th/type :restore-file-snapshot
                  ::rpc/profile-id (:id profile)
                  :file-id file-id
                  :id snap-id}
        out      (mark-parent-during-request
                  request :team (:default-team-id profile)
                  (fn [pause]
                    {#'bfc/get-minimal-file (fn [& args]
                                              (let [file (apply get-file args)]
                                                (pause)
                                                file))}))]
    (t/is (nil? (:error snapshot)))
    (t/is (th/ex-of-type? (:error out) :not-found))
    (t/is (= 0 (:revn (th/db-get :file {:id file-id}))))
    (t/is (= history (get-history-state file-id)))))

(t/deftest snapshot-restore-does-not-persist-if-project-is-deleted
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        file-id  (:id file)
        snapshot (th/command! {::th/type :create-file-snapshot
                               ::rpc/profile-id (:id profile)
                               :file-id file-id
                               :label "v1"})
        history  (get-history-state file-id)
        get-file bfc/get-minimal-file
        events   (atom [])
        request  {::th/type :restore-file-snapshot
                  ::rpc/profile-id (:id profile)
                  :file-id file-id
                  :id (get-in snapshot [:result :id])}
        out      (mark-parent-during-request
                  request :project (:project-id file)
                  (fn [pause]
                    {#'bfc/get-minimal-file (fn [& args]
                                              (let [result (apply get-file args)]
                                                (pause)
                                                result))
                     #'mbus/pub! (fn [_ & {:keys [message]}]
                                   (swap! events conj (:type message)))}))]
    (t/is (nil? (:error snapshot)))
    (t/is (th/ex-of-type? (:error out) :not-found))
    (t/is (= 0 (:revn (th/db-get :file {:id file-id}))))
    (t/is (not-any? #{:file-restored} @events))
    (t/is (= history (get-history-state file-id)))))

(def ^:private update-file! th/update-file!)

(defn- create-non-default-snapshot
  []
  (let [profile   (th/create-profile* 1)
        file-id   (:id (th/create-file* 1 {:profile-id (:id profile)
                                           :project-id (:default-project-id profile)}))
        branch-id (uuid/next)
        _         (th/db-update! :file {:revn 1} {:id file-id})
        snapshot  (db/tx-run! th/*system*
                              (fn [cfg]
                                (let [file (bfc/get-file cfg file-id :lock-for-update? true)]
                                  (fsnap/create cfg file {:profile-id (:id profile)
                                                          :created-by "user"
                                                          :label "Other branch version"}))))
        row-key   {:id (:id snapshot) :file-id file-id}]
    ;; Make a real snapshot and payload, then place its history row on the
    ;; synthetic branch. There is no public writer for that branch.
    (th/db-insert! :file-branch {:file-id file-id :id branch-id :name "draft"
                                 :revn (:revn snapshot) :vern 0 :created-at (ct/now)})
    (th/db-update! :file-change {:branch-id branch-id} row-key)
    {:snapshot snapshot :branch-id branch-id :profile-id (:id profile) :file-id file-id}))

(t/deftest a-non-default-snapshot-does-not-occupy-the-named-version-slot
  (let [{:keys [profile-id file-id snapshot branch-id]} (create-non-default-snapshot)
        created (th/command! {::th/type :create-file-snapshot
                              ::rpc/profile-id profile-id
                              :file-id file-id
                              :label "Main version"})
        result  (:result created)
        rows    (th/db-query :file-change {:file-id file-id :revn (:revn snapshot) :kind 1})]
    (t/is (th/success? created))
    (t/is (= :created (:snapshot-result result)))
    (t/is (not (contains? result :branch-id)))
    (t/is (= {branch-id (:id snapshot) uuid/zero (:id result)}
             (into {} (map (juxt :branch-id :id)) rows)))))

(t/deftest a-non-default-snapshot-does-not-occupy-the-automatic-snapshot-slot
  (let [{:keys [profile-id file-id snapshot branch-id]} (create-non-default-snapshot)]
    (binding [cf/flags (conj cf/flags :auto-file-snapshot)]
      (update-file! :profile-id profile-id :file-id file-id :revn (:revn snapshot)
                    :changes [{:type :add-page :id (uuid/next) :name "Next revision"}]))
    (let [rows (th/db-query :file-change {:file-id file-id :revn (:revn snapshot) :kind 1}
                            {::db/remove-deleted false})]
      (t/is (= {branch-id "user" uuid/zero "system"}
               (into {} (map (juxt :branch-id :created-by)) rows))))))

(t/deftest history-lists-only-default-branch-snapshots
  (let [{:keys [profile-id file-id]} (create-non-default-snapshot)
        params  {::rpc/profile-id profile-id :file-id file-id}
        created (th/command! (assoc params ::th/type :create-file-snapshot :label "Main version"))
        listed  (th/command! (assoc params ::th/type :get-file-snapshots))]
    (t/is (th/success? created))
    (t/is (th/success? listed))
    (t/is (= [(get-in created [:result :id])]
             (mapv :id (filter #(= 1 (:revn %)) (:result listed)))))
    (t/is (not (contains? (first (:result listed)) :branch-id)))))

(t/deftest history-uses-kind-to-create-list-and-reuse-snapshots
  (let [profile     (th/create-profile* 1)
        file        (th/create-file* 1 {:profile-id (:id profile)
                                        :project-id (:default-project-id profile)})
        file-id     (:id file)
        params      {::rpc/profile-id (:id profile) :file-id file-id}
        save        (assoc params ::th/type :create-file-snapshot :label "Version")
        _           (th/db-update! :file {:revn 1} {:id file-id})
        _           (th/insert-history {:file-id file-id :kind 2 :revn 1
                                        :label "Not a snapshot"})
        created     (th/command! save)
        snapshot-id (get-in created [:result :id])]
    (t/is (th/success? created))
    (t/is (= :created (get-in created [:result :snapshot-result])))
    (th/db-update! :file-change {:label nil} {:file-id file-id :id snapshot-id})
    (let [listed (th/command! (assoc params ::th/type :get-file-snapshots))
          reused (th/command! save)]
      (t/is (= [snapshot-id] (mapv :id (filter #(= 1 (:revn %)) (:result listed)))))
      (t/is (= {:id snapshot-id :snapshot-result :existing}
               (select-keys (:result reused) [:id :snapshot-result]))))))

(defn- check-non-default-snapshot-counts-toward-quota
  [config-key target]
  (let [{:keys [profile-id file-id snapshot]} (create-non-default-snapshot)
        _ (th/db-update! :file-change {:label nil} {:file-id file-id :id (:id snapshot)})
        out (binding [cf/config (assoc cf/config config-key 1)]
              (th/command! {::th/type :create-file-snapshot
                            ::rpc/profile-id profile-id
                            :file-id file-id
                            :label "Main version"}))]
    (t/is (= :max-quote-reached (th/ex-code (:error out))))
    (t/is (= target (:target (ex-data (:error out)))))))

(t/deftest unlabelled-non-default-snapshots-count-toward-the-file-quota
  (check-non-default-snapshot-counts-toward-quota :quotes-snapshots-per-file "snapshots-per-file"))

(t/deftest unlabelled-non-default-snapshots-count-toward-the-team-quota
  (check-non-default-snapshot-counts-toward-quota :quotes-snapshots-per-team "snapshots-per-team"))

(defn- check-non-default-snapshot-not-found
  [method & {:as args}]
  (let [{:keys [profile-id file-id snapshot]} (create-non-default-snapshot)
        row-key {:file-id file-id :id (:id snapshot)}
        params  (assoc row-key ::th/type method ::rpc/profile-id profile-id)
        ;; Make an unlock otherwise valid, just like the other mutations.
        _       (when (= method :unlock-file-snapshot)
                  (th/db-update! :file-change {:locked-by profile-id} row-key))
        fields  [:label :locked-by :deleted-at :updated-at :created-by]
        before  (select-keys (th/db-get :file-change row-key) fields)
        head    (th/db-get :file {:id file-id})
        out     (th/command! (merge params args))]
    (t/is (= [:not-found :snapshot-not-found]
             ((juxt :type :code) (ex-data (:error out)))))
    (t/is (= before (select-keys (th/db-get :file-change row-key {::db/remove-deleted false}) fields)))
    (t/is (= (select-keys head [:revn :vern])
             (select-keys (th/db-get :file {:id file-id}) [:revn :vern])))
    (t/is (empty? (th/db-query :job {:name "delete-object"})))))

(t/deftest history-cannot-preview-a-non-default-snapshot
  (check-non-default-snapshot-not-found :get-file-snapshot))

(t/deftest history-cannot-restore-a-non-default-snapshot
  (check-non-default-snapshot-not-found :restore-file-snapshot))

(t/deftest history-cannot-rename-a-non-default-snapshot
  (check-non-default-snapshot-not-found :update-file-snapshot :label "Renamed"))

(t/deftest history-cannot-lock-a-non-default-snapshot
  (check-non-default-snapshot-not-found :lock-file-snapshot))

(t/deftest history-cannot-unlock-a-non-default-snapshot
  (check-non-default-snapshot-not-found :unlock-file-snapshot))

(t/deftest history-cannot-delete-a-non-default-snapshot
  (check-non-default-snapshot-not-found :delete-file-snapshot))

(t/deftest file-maintenance-sees-marked-snapshots-on-other-branches
  (let [{:keys [profile-id file-id snapshot]} (create-non-default-snapshot)
        current    (th/command! {::th/type :create-file-snapshot
                                 ::rpc/profile-id profile-id
                                 :file-id file-id
                                 :label "Main version"})
        deleted-at (ct/truncate (ct/now) :millis)
        row-key    {:file-id file-id :id (:id snapshot)}]
    (t/is (th/success? current))
    (th/db-update! :file-change {:deleted-at deleted-at} row-key)
    (th/db-update! :file-data {:deleted-at deleted-at} row-key)
    (let [versions (db/tx-run! th/*system*
                               (fn [cfg]
                                 (fsnap/reduce-snapshots cfg file-id
                                                         (comp (filter #(= 1 (:revn %)))
                                                               (map (juxt :id :deleted-at (comp map? :data))))
                                                         conj [])))]
      (t/is (= #{[(get-in current [:result :id]) nil true]
                 [(:id snapshot) deleted-at true]}
               (set versions))))))

(t/deftest restore-rolls-back-when-the-history-write-fails
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true})
        request {::rpc/profile-id (:id profile) :file-id (:id file)}
        snap    (th/command! (assoc request ::th/type :create-file-snapshot :label "Original"))
        id      (get-in snap [:result :id])
        events  (atom [])
        before  (get-history-state (:id file))
        upsert  fdata/upsert!
        out     (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (swap! events conj message))
                              fdata/upsert! (fn [cfg row & opts]
                                              (let [result (apply upsert cfg row opts)]
                                                (when (= "revision" (:type row))
                                                  (throw (ex-info "history failed" {:code :history-failed})))
                                                result))]
                  (th/command! (assoc request ::th/type :restore-file-snapshot :id id)))]
    (t/is (= :history-failed (th/ex-code (:error out))))
    (t/is (empty? @events))
    (t/is (= before (get-history-state (:id file))))
    (t/is (= 1 (count (th/db-query :file-data {:file-id (:id file) :type "revision"}))))
    (t/is (= {:revn 0 :vern 0 :replay-base-revn 0 :replay-base-vern 0}
             (select-keys (th/db-get :file-branch {:file-id (:id file) :id uuid/zero})
                          [:revn :vern :replay-base-revn :replay-base-vern])))
    (t/is (= {:revn 0 :vern 0} (select-keys (th/db-get :file {:id (:id file)}) [:revn :vern])))))

(defn- create-restore-request
  [shared]
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared shared})
        request {::rpc/profile-id (:id profile) :file-id (:id file)}
        snap    (th/command! (assoc request ::th/type :create-file-snapshot :label "Original"))]
    (t/is (nil? (:error snap)))
    (assoc request ::th/type :restore-file-snapshot :id (get-in snap [:result :id])
           :team-id (:default-team-id profile))))

(t/deftest restore-publishes-after-committing-the-new-base
  (let [{:keys [file-id team-id id]} (create-restore-request true)
        events (atom [])]
    (with-redefs [mbus/pub! (fn [_ & {:keys [topic message]}]
                              (let [head    (th/db-get :file {:id file-id})
                                    base    (th/db-get :file-change {:file-id file-id :branch-id uuid/zero
                                                                     :kind fchanges/revision-kind :revn (:revn head)})
                                    payload (th/db-get :file-data {:file-id file-id :id (:id base)})]
                                (swap! events conj [topic message (select-keys head [:revn :vern])
                                                    (:base-source-change-id base)
                                                    (:vern base)
                                                    (fdata/decode-metadata (:metadata payload))
                                                    (:data payload)])))]
      (db/tx-run! th/*system* fsnap/restore file-id id))
    (let [head (select-keys (th/db-get :file {:id file-id}) [:revn :vern])]
      (t/is (= [[team-id (assoc head :type :library-restored :file-id file-id) head
                 id (:vern head) nil nil]]
               @events)))))

(t/deftest rolled-back-library-restore-does-not-publish
  (let [{:keys [file-id id]} (create-restore-request true)
        events (atom [])]
    (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (swap! events conj message))]
      (db/tx-run! (assoc th/*system* ::db/rollback true) fsnap/restore file-id id)
      (t/is (empty? @events)))
    (t/is (= {:revn 0 :vern 0} (select-keys (th/db-get :file {:id file-id}) [:revn :vern])))))

(t/deftest private-restore-publishes-only-the-file-notice
  (let [{:keys [file-id] :as request} (create-restore-request false)
        events (atom [])]
    (with-redefs [mbus/pub! (fn [_ & {:keys [topic message]}] (swap! events conj [topic (:type message)]))]
      (t/is (nil? (:error (th/command! (dissoc request :team-id))))))
    (t/is (= [[file-id :file-restored]] @events))))

(t/deftest saving-the-same-version-reuses-the-manual-snapshot
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        request {::th/type :create-file-snapshot
                 ::rpc/profile-id (:id profile)
                 :file-id (:id file)
                 :label "Original"}
        first   (th/command! request)
        again   (th/command! (assoc request :label "Another name"))]
    (t/is (th/success? first))
    (t/is (th/success? again))
    (t/is (= :promoted (get-in first [:result :snapshot-result])))
    (t/is (= :existing (get-in again [:result :snapshot-result])))
    (t/is (= (get-in first [:result :id]) (get-in again [:result :id])))
    (t/is (= "Original" (get-in again [:result :label])))
    (t/is (not (contains? (:result again) :data)))
    (t/is (= 1 (count (th/db-query :file-change {:file-id (:id file) :kind 1}))))
    (t/is (= 1 (count (th/db-query :file-data {:file-id (:id file) :type "snapshot"}))))))

(t/deftest reusing-a-version-does-not-check-a-full-quota
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        request {::th/type :create-file-snapshot
                 ::rpc/profile-id (:id profile)
                 :file-id (:id file)
                 :label "Original"}
        first   (th/command! request)]
    (t/is (th/success? first))
    (with-redefs [quotes/check! (fn [& _]
                                  (throw (ex-info "Quota is full" {})))]
      (let [again (th/command! (assoc request :label "Another name"))]
        (t/is (th/success? again))
        (t/is (= :existing (get-in again [:result :snapshot-result])))
        (t/is (= (get-in first [:result :id]) (get-in again [:result :id])))))))

(t/deftest saving-a-version-promotes-an-equivalent-automatic-snapshot
  (let [profile   (th/create-profile* 1)
        file      (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)})
        file-id   (:id file)
        _         (th/db-update! :file {:revn 1} {:id file-id})
        automatic (binding [cf/config (assoc cf/config :file-data-backend "storage")]
                    (db/tx-run! th/*system*
                                (fn [cfg]
                                  (fsnap/create cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                                {:profile-id (:id profile)
                                                 :label "internal/snapshot/1"
                                                 :created-by "system"}))))
        out       (th/command! {::th/type :create-file-snapshot
                                ::rpc/profile-id (:id profile)
                                :file-id file-id
                                :label "Named version"})
        row-key   {:file-id file-id :id (:id automatic)}]
    (t/is (th/success? out))
    (t/is (= {:id (:id automatic) :label "Named version" :snapshot-result :promoted
              :profile-id (:id profile) :created-by "user"}
             (select-keys (:result out) [:id :label :snapshot-result :profile-id :created-by])))
    (t/is (= 1 (count (th/db-query :file-change {:file-id file-id :kind 1 :revn 1}))))
    (t/is (nil? (:deleted-at (th/db-get :file-change row-key {::db/remove-deleted false}))))
    (let [payload (th/db-get :file-data row-key {::db/remove-deleted false})]
      (t/is (nil? (:deleted-at payload)))
      (t/is (= "storage" (:backend payload)))
      (t/is (uuid? (:storage-object-id payload))))))

(t/deftest saving-a-version-promotes-a-named-system-snapshot
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        _       (th/db-update! :file {:revn 1} {:id file-id})
        backup  (db/tx-run! th/*system*
                            (fn [cfg]
                              (fsnap/create cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                            {:profile-id (:id profile)
                                             :label "Before maintenance"
                                             :created-by "system"})))
        out     (th/command! {::th/type :create-file-snapshot
                              ::rpc/profile-id (:id profile)
                              :file-id file-id
                              :label "Named version"})]
    (t/is (th/success? out))
    (t/is (= {:id (:id backup) :label "Named version" :snapshot-result :promoted
              :created-by "user"}
             (select-keys (:result out) [:id :label :snapshot-result :created-by])))))

(t/deftest saving-a-version-promotes-a-legacy-admin-backup
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        _       (th/db-update! :file {:revn 1} {:id file-id})
        backup  (db/tx-run! th/*system*
                            (fn [cfg]
                              (fsnap/create cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                            {:profile-id (:id profile)
                                             :label "Legacy backup"
                                             :created-by "admin"})))
        out     (th/command! {::th/type :create-file-snapshot
                              ::rpc/profile-id (:id profile)
                              :file-id file-id
                              :label "Named version"})]
    (t/is (th/success? out))
    (t/is (= {:id (:id backup) :label "Named version" :snapshot-result :promoted
              :created-by "user"}
             (select-keys (:result out) [:id :label :snapshot-result :created-by])))))

(t/deftest history-does-not-expose-legacy-admin-snapshots
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        _       (th/db-update! :file {:revn 1} {:id file-id})
        backup  (db/tx-run! th/*system*
                            (fn [cfg]
                              (fsnap/create cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                            {:label "Legacy backup"
                                             :created-by "admin"})))
        params  {::rpc/profile-id (:id profile) :file-id file-id}
        listed  (th/command! (assoc params ::th/type :get-file-snapshots))
        preview (th/command! (assoc params ::th/type :get-file-snapshot :id (:id backup)))
        restore (th/command! (assoc params ::th/type :restore-file-snapshot :id (:id backup)))]
    (t/is (th/success? listed))
    (t/is (= [0] (mapv :revn (:result listed))))
    (t/is (th/ex-of-code? (:error preview) :snapshot-not-found))
    (t/is (th/ex-of-code? (:error restore) :snapshot-not-found))
    (t/is (= 1 (:revn (th/db-get :file {:id file-id}))))))

(t/deftest a-system-snapshot-keeps-a-user-version
  (let [profile   (th/create-profile* 1)
        file-id   (:id (th/create-file* 1 {:profile-id (:id profile)
                                           :project-id (:default-project-id profile)}))
        user-snap (:result (th/command! {::th/type :create-file-snapshot
                                         ::rpc/profile-id (:id profile)
                                         :file-id file-id
                                         :label "User version"}))
        backup    (db/tx-run! th/*system*
                              (fn [cfg]
                                (fsnap/create cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                              {:profile-id (:id profile)
                                               :label "System version"
                                               :created-by "system"})))]
    (t/is (= :existing (:snapshot-result backup)))
    (let [row (th/db-get :file-change {:file-id file-id :id (:id user-snap)}
                         {::db/remove-deleted false})]
      (t/is (= "user" (:created-by row)))
      (t/is (= "User version" (:label row))))))

(t/deftest a-system-snapshot-conflicts-with-another-label-on-the-same-revision
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        _       (th/db-update! :file {:revn 1} {:id file-id})
        create  (fn [label]
                  (db/tx-run! th/*system*
                              (fn [cfg]
                                (fsnap/create cfg (bfc/get-file cfg file-id :lock-for-update? true)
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
        _           (th/db-update! :file {:revn 1} {:id file-id})
        automatic   (db/tx-run! th/*system*
                                (fn [cfg]
                                  (fsnap/create cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                                {:profile-id (:id owner)
                                                 :label "internal/snapshot/1"})))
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
                            :label "Promoted version"})]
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
          _         (th/db-update! :file {:revn 1} {:id file-id})
          automatic (db/tx-run! th/*system*
                                (fn [cfg]
                                  (fsnap/create cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                                {:profile-id (:id profile)
                                                 :label "internal/snapshot/1"
                                                 :deleted-at (ct/in-future "1h")})))
          get-rows  (fn []
                      (th/db-exec! ["SELECT to_jsonb(c)::text AS snapshot, to_jsonb(d)::text AS payload
                                       FROM file_change AS c
                                       JOIN file_data AS d USING (file_id, id)
                                      WHERE c.file_id = ? AND c.revn = 1 AND d.type = 'snapshot'
                                      ORDER BY c.id" file-id]))
          before    (get-rows)]
      (t/is (= 1 (count before)))
      (binding [ct/*clock* (ct/fixed-clock (ct/in-future "2h"))]
        (t/is (nil? (fsnap/get-snapshot th/*system* file-id (:id automatic))))
        (let [out (th/command! {::th/type :create-file-snapshot
                                ::rpc/profile-id (:id profile)
                                :file-id file-id
                                :label "Try to promote an expired copy"})]
          (t/is (= :snapshot-version-conflict (th/ex-code (:error out))))
          (t/is (nil? (:result out)))))
      (t/is (= before (get-rows))))))

(t/deftest snapshot-promotion-keeps-the-payload-locked-against-gc
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        _       (th/db-update! :file {:revn 1} {:id file-id})
        snapshot (db/tx-run! th/*system*
                             (fn [cfg]
                               (fsnap/create cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                             {:label "internal/snapshot/1"
                                              :deleted-at (ct/in-future {:hours 1})})))
        load-snapshot @#'fsnap/load-snapshot
        gc-result     (atom nil)
        out           (with-redefs [fsnap/load-snapshot
                                    (fn [& args]
                                      ;; This read starts after both rows are locked.
                                      (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:days 2}))]
                                        (reset! gc-result (th/run-task! :file-history-gc)))
                                      (apply load-snapshot args))]
                        (th/command! {::th/type :create-file-snapshot
                                      ::rpc/profile-id (:id profile)
                                      :file-id file-id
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
                 :file-id file-id}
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
      (t/is (= #{:promoted :existing} (into #{} (map #(get-in % [:result :snapshot-result])) [a b])))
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
    (t/is (= 1 (count (th/db-query :file-change {:file-id file-id :kind 1} {::db/remove-deleted false}))))))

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
        get-file   bfc/get-file
        get-pid    (fn [cfg] (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"])))]
    (with-redefs [db/update!
                  (fn [cfg table params where & opts]
                    (let [result (apply update-row cfg table params where opts)]
                      (when (and (= :file-change table)
                                 (= row-key (select-keys where [:id :file-id]))
                                 (some? (:deleted-at params)))
                        (t/is (= 1 (db/get-update-count result)))
                        (t/is (nil? (:deleted-at (db/get* cfg :file-data row-key {::db/remove-deleted false}))))
                        (deliver locked (get-pid cfg))
                        (await-snapshot-race release))
                      result))
                  bfc/get-file
                  (fn [cfg file-id & params]
                    (db/exec! cfg ["SET LOCAL lock_timeout TO '15s'"])
                    (deliver save-pid (get-pid cfg))
                    (apply get-file cfg file-id params))]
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

(t/deftest saving-a-version-races-with-the-delete-rpc
  (binding [ct/*clock* (ct/fixed-clock (ct/truncate (ct/now) :millis))]
    (let [profile     (th/create-profile* 1)
          file-id     (:id (th/create-file* 1 {:profile-id (:id profile)
                                               :project-id (:default-project-id profile)}))
          request     {::th/type :create-file-snapshot
                       ::rpc/profile-id (:id profile)
                       :file-id file-id
                       :label "Named version"}
          created     (th/command! request)
          snapshot-id (get-in created [:result :id])
          row-key     {:file-id file-id :id snapshot-id}
          opts        {::db/remove-deleted false}
          delete-rpc  #(th/command! (assoc row-key
                                           ::th/type :delete-file-snapshot
                                           ::rpc/profile-id (:id profile)))]
      (t/is (= :promoted (get-in created [:result :snapshot-result])))
      (let [deleted  (save-during-snapshot-deletion row-key request delete-rpc)
            deadline (:deleted-at (th/db-get :file-change row-key opts))]
        (t/is (th/success? deleted))
        (t/is (true? (:result deleted)))
        (t/is (some? deadline))
        (t/is (nil? (:deleted-at (th/db-get :file-data row-key opts))))

        (let [later (th/command! request)]
          (t/is (= :snapshot-version-conflict (th/ex-code (:error later))))
          (t/is (nil? (:result later))))
        (let [snapshots (th/db-query :file-change {:file-id file-id :kind 1} opts)
              payloads  (th/db-query :file-data {:file-id file-id :type "snapshot"} opts)]
          (t/is (= [snapshot-id] (mapv :id snapshots) (mapv :id payloads)))
          (t/is (= [deadline] (mapv :deleted-at snapshots)))
          (t/is (= [nil] (mapv :deleted-at payloads))))))))

(t/deftest saving-a-version-does-not-reuse-a-copy-without-a-snapshot-payload
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        request {::th/type :create-file-snapshot
                 ::rpc/profile-id (:id profile)
                 :file-id file-id
                 :label "Original"}
        saved   (:result (th/command! request))]
    (t/is (uuid? (:id saved)))
    (th/db-update! :file-data {:type "revision"} {:file-id file-id :id (:id saved)})
    (t/is (= :snapshot-version-conflict (th/ex-code (:error (th/command! request)))))
    (t/is (= [(:id saved)] (mapv :id (th/db-query :file-change {:file-id file-id :kind 1}))))))

(t/deftest snapshots-crud
  (let [profile       (th/create-profile* 1 {:is-active true})
        file-id       (:id (th/create-file* 1 {:profile-id (:id profile)
                                               :project-id (:default-project-id profile)
                                               :is-shared false}))
        params        {::rpc/profile-id (:id profile) :file-id file-id}
        opts          {::db/remove-deleted false}
        initial-base  (th/db-get :file-change {:file-id file-id :branch-id uuid/zero :kind 2 :revn 0})
        created       (th/command! (assoc params ::th/type :create-file-snapshot :label "label1"))
        snapshot-id   (get-in created [:result :id])
        snapshot-key  {:file-id file-id :id snapshot-id}]

    (t/testing "create snapshot"
      (t/is (th/success? created))
      (t/is (= "label1" (get-in created [:result :label])))
      (t/is (uuid? snapshot-id))
      (t/is (= :promoted (get-in created [:result :snapshot-result])))
      (t/is (= snapshot-id (:base-source-change-id initial-base))))

    (t/testing "list snapshots"
      (let [out               (th/command! (assoc params ::th/type :get-file-snapshots))
            [row :as result] (:result out)]
        (t/is (th/success? out))
        (t/is (= 1 (count result)))
        (t/is (= "label1" (:label row)))
        (t/is (= snapshot-id (:id row)))
        (t/is (= 0 (:revn row)))
        (t/is (= (:id profile) (:profile-id row)))))

    (t/testing "update snapshot with file-id"
      (let [out (th/command! (assoc params ::th/type :update-file-snapshot
                                    :id snapshot-id
                                    :label "label1-updated"))]
        (t/is (th/success? out))
        (t/is (true? (:result out)))
        (t/is (= "label1-updated"
                 (:label (th/db-get :file-change snapshot-key))))))

    (t/testing "restore snapshot"
      (let [calls     (atom [])
            out       (with-redefs [mbus/pub! (fn [_cfg & {:keys [message]}]
                                                (swap! calls conj [message (th/db-get :file {:id file-id})]))]
                        (th/command! (assoc params ::th/type :restore-file-snapshot :id snapshot-id)))
            [[sent visible-head]] @calls]
        (t/is (th/success? out))
        (t/is (nil? (:result out)))
        ;; Peers learn who restored which version, named by the label the
        ;; snapshot has now (the previous block renamed it)
        (t/is (= (:id profile) (:profile-id sent)))
        (t/is (= "label1-updated" (:label sent)))
        (t/is (= 1 (:revn (th/db-get :file {:id file-id})) (:revn sent)))
        (t/is (ct/inst? (:created-at sent)))
        (t/is (= {:revn 1 :vern 1}
                 (select-keys sent [:revn :vern])
                 (select-keys visible-head [:revn :vern])))
        (t/is (= [:file-restored] (mapv (comp :type first) @calls)))))

    (let [restored-base (th/db-get :file-change {:file-id file-id :branch-id uuid/zero :kind 2 :revn 1})
          restored-key  {:file-id file-id :id (:id restored-base)}]
      (t/testing "restore appends a base revision pointing to the same user snapshot"
        (t/is (uuid? (:id restored-base)))
        (t/is (not= (:id initial-base) (:id restored-base)))
        (t/is (= snapshot-id (:base-source-change-id restored-base)))
        (t/is (= "revision" (:type (th/db-get :file-data restored-key))))
        (t/is (= "user" (:created-by (th/db-get :file-change snapshot-key))))
        (t/is (= #{(:id initial-base) snapshot-id (:id restored-base)}
                 (into #{} (map :id) (th/db-query :file-change {:file-id file-id} opts)))))

      (let [automatic     (db/tx-run! th/*system*
                                      (fn [cfg]
                                        (let [file (bfc/get-file cfg file-id :lock-for-update? true)]
                                          (fsnap/create cfg file {:profile-id (:id profile)}))))
            automatic-key {:file-id file-id :id (:id automatic)}
            expiry        (:deleted-at (th/db-get :file-change automatic-key opts))
            delete        #(th/command! (assoc params ::th/type :delete-file-snapshot :id %))]

        (t/testing "delete marks a user snapshot and removes it from the list"
          (let [out (delete snapshot-id)]
            (t/is (th/success? out))
            (t/is (true? (:result out))))
          (let [listed (th/command! (assoc params ::th/type :get-file-snapshots))]
            (t/is (th/success? listed))
            (t/is (= [(:id automatic)] (mapv :id (:result listed))))))

        (t/testing "delete rejects the system snapshot and leaves its expiry unchanged"
          (let [error (:error (delete (:id automatic)))]
            (t/is (th/ex-info? error))
            (t/is (th/ex-of-type? error :validation))
            (t/is (th/ex-of-code? error :system-snapshots-cant-be-deleted)))
          (t/is (ct/is-after? expiry (ct/now)))
          (t/is (= expiry (:deleted-at (th/db-get :file-change automatic-key opts))))
          (t/is (nil? (:deleted-at (th/db-get :file-data automatic-key opts)))))

        (let [marked (:deleted-at (th/db-get :file-change snapshot-key opts))
              cutoff (ct/plus (if (ct/is-after? marked expiry) marked expiry)
                              (ct/duration {:seconds 1}))]
          (t/is (ct/inst? marked))
          (t/is (nil? (:deleted-at (th/db-get :file-data snapshot-key opts))))
          (t/is (empty? (th/db-query :job {:name "delete-object"})))

          (t/testing "purge removes only the expired, unreferenced snapshot and its payload"
            (binding [ct/*clock* (ct/fixed-clock cutoff)]
              (t/is (= {:processed 1} (th/run-task! :file-history-gc))))
            (t/is (nil? (th/db-get :file-change automatic-key opts)))
            (t/is (nil? (th/db-get :file-data automatic-key opts)))
            (t/is (= marked (:deleted-at (th/db-get :file-change snapshot-key opts))))
            (t/is (= "snapshot" (:type (th/db-get :file-data snapshot-key opts))))
            (t/is (= snapshot-id
                     (:base-source-change-id (th/db-get :file-change restored-key opts))
                     (:base-source-change-id (th/db-get :file-change
                                                        {:file-id file-id :id (:id initial-base)} opts))))))))))

(t/deftest restore-mirrors-the-persisted-head-to-main-with-the-database-write-time
  (let [profile       (th/create-profile* 1)
        file          (th/create-file* 1 {:profile-id (:id profile)
                                          :project-id (:default-project-id profile)})
        file-id       (:id file)
        page-id       (first (get-in file [:data :pages]))
        params        {::rpc/profile-id (:id profile) :file-id file-id}
        snapshot      (th/command! (assoc params ::th/type :create-file-snapshot :label "Old version"))
        snapshot-id   (get-in snapshot [:result :id])
        snapshot-time (ct/inst "2020-01-01T00:00:00Z")]
    (t/is (th/success? snapshot))
    ;; Restore reads file_change.updated_at as the snapshot's modified_at.
    (th/db-update! :file-change {:created-at snapshot-time :updated-at snapshot-time}
                   {:file-id file-id :id snapshot-id})
    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :changes [{:type :mod-page :id page-id :name "Newer edit"}])
    (let [before   (:ts (th/db-exec-one! ["SELECT clock_timestamp() AS ts"]))
          out      (th/command! (assoc params ::th/type :restore-file-snapshot :id snapshot-id))
          after    (:ts (th/db-exec-one! ["SELECT clock_timestamp() AS ts"]))
          restored (th/db-get :file {:id file-id})
          main     (th/db-get :file-branch {:file-id file-id :id uuid/zero})]
      (t/is (th/success? out))
      (t/is (= 2 (:revn restored)))
      (t/is (= (select-keys restored [:revn :vern])
               (select-keys main [:revn :vern])))
      (t/is (= snapshot-time (:modified-at restored)))
      (t/is (ct/is-after-or-equal? (:modified-at main) before))
      (t/is (ct/is-before-or-equal? (:modified-at main) after)))))

(defn- get-version-rows
  [file-id snapshot-id]
  (th/db-exec-one! ["SELECT to_jsonb(c)::text AS snapshot, to_jsonb(d)::text AS payload
                       FROM file_change AS c JOIN file_data AS d USING (file_id, id)
                      WHERE c.file_id = ? AND c.id = ?"
                    file-id snapshot-id]))

(defn- get-delete-sqlstate
  [table row-key]
  (try
    (th/db-force-delete table row-key)
    nil
    (catch SQLException cause
      (.getSQLState cause))))

(defn- get-history-row
  [file-id id kind]
  (th/db-get :file-change {:file-id file-id :id id :branch-id uuid/zero :kind kind}
             {::db/remove-deleted false}))

(defn- get-history-payload
  [file-id id type]
  (th/db-get :file-data {:file-id file-id :id id :type type}
             {::db/remove-deleted false}))

(defn- read-history-content
  [cfg row]
  (->> row
       (fdata/resolve-file-data cfg)
       (fdata/decode-file-data cfg)
       :data))

(defn- replay-retained-range
  "Reconstruct the fixture from history alone, including expired sources."
  [cfg file-id base-id edit-ids]
  (let [base     (get-history-row file-id base-id fchanges/revision-kind)
        snapshot (get-history-row file-id (:base-source-change-id base) fchanges/snapshot-kind)
        source   (get-history-payload file-id (:id snapshot) "snapshot")
        state    (-> (select-keys base [:revn :vern :version])
                     (assoc :id file-id
                            :features (db/decode-pgarray (:features base) #{})
                            :migrations (:migrations (fmigr/decode-applied-migrations base))
                            :data (read-history-content cfg source))
                     (->> (fdata/realize cfg)))]
    (when-not (map? (:data state))
      (ex/raise :type :not-found :code :missing-history-source))
    (reduce (fn [states id]
              (let [previous (peek states)
                    row      (get-history-row file-id id fchanges/revision-kind)]
                (when-not (and (= (inc (:revn previous)) (:revn row))
                               (= (:vern previous) (:vern row))
                               (nil? (:base-source-change-id row)))
                  (ex/raise :type :not-found :code :history-gap :revision-id id))
                (let [payload (read-history-content cfg (get-history-payload file-id id "revision"))]
                  (when-not (and (revision/valid-payload? payload)
                                 (seq (:commits payload))
                                 (every? #(= (:revn previous) (:base-revn %)) (:commits payload)))
                    (ex/raise :type :not-found :code :history-gap :revision-id id))
                  (conj states (assoc (replay/apply-revision previous payload) :revn (:revn row))))))
            [state]
            edit-ids)))

(defn- get-replay-state
  [file]
  (-> (select-keys file [:data :revn :vern :version :features :migrations])
      (update :migrations vec)))

(t/deftest restore-wraps-the-live-vern-and-records-each-base
  (let [profile     (th/create-profile* 1)
        file-id     (:id (th/create-file* 1 {:profile-id (:id profile)
                                             :project-id (:default-project-id profile)}))
        params      {::rpc/profile-id (:id profile) :file-id file-id}
        snapshot    (th/db-get :file-change {:file-id file-id :revn 0 :kind 1})
        snapshot-id (:id snapshot)
        source      (get-version-rows file-id snapshot-id)
        restore     #(th/command! (assoc params ::th/type :restore-file-snapshot :id snapshot-id))
        branch      {:file-id file-id :id uuid/zero}]
    (t/is (th/success? (restore)))
    (t/is (= [1 1] ((juxt :revn :vern) (th/db-get :file {:id file-id}))))
    (th/db-update! :file {:vern (dec sm/max-safe-int)} {:id file-id})
    (doseq [[revn vern] [[2 sm/max-safe-int] [3 sm/min-safe-int] [4 (inc sm/min-safe-int)]]]
      (t/is (th/success? (restore)))
      (let [base    (th/db-get :file-change {:file-id file-id :revn revn :kind 2})
            payload (th/db-get :file-data {:file-id file-id :id (:id base)})
            main    (th/db-get :file-branch branch)]
        (t/is (= [revn vern] ((juxt :revn :vern) (th/db-get :file {:id file-id}))))
        (t/is (= [revn vern] ((juxt :revn :vern) main)))
        (t/is (= [revn vern] ((juxt :replay-base-revn :replay-base-vern) main)))
        (t/is (= snapshot-id (:base-source-change-id base)))
        (t/is (= vern (:vern base)))
        (t/is (nil? (:metadata payload)))
        (t/is (= ["revision" "db" nil nil]
                 ((juxt :type :backend :data :storage-object-id) payload)))))
    (t/is (= source (get-version-rows file-id snapshot-id)))))

(t/deftest restore-file-snapshot-does-not-accept-a-revision-as-the-source
  (let [profile   (th/create-profile* 1)
        file-id   (:id (th/create-file* 1 {:profile-id (:id profile)
                                           :project-id (:default-project-id profile)}))
        base      (th/db-get :file-change {:file-id file-id :revn 0 :kind 2})
        published (atom [])
        out       (with-redefs [mbus/pub! (fn [_ & {:keys [message]}]
                                            (swap! published conj message))]
                    (th/command! {::th/type :restore-file-snapshot
                                  ::rpc/profile-id (:id profile)
                                  :file-id file-id
                                  :id (:id base)}))
        main      (th/db-get :file-branch {:file-id file-id :id uuid/zero})]
    (t/is (th/ex-info? (:error out)))
    (t/is (= {:type :not-found :code :snapshot-not-found}
             (select-keys (ex-data (:error out)) [:type :code])))
    (t/is (= [0 0] ((juxt :revn :vern) main) ((juxt :replay-base-revn :replay-base-vern) main)))
    (t/is (nil? (th/db-get :file-change {:file-id file-id :revn 1 :kind 2})))
    (t/is (empty? @published))))

(t/deftest restore-records-and-retains-the-base-of-each-replacement
  (let [profile   (th/create-profile* 1)
        file      (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)})
        file-id   (:id file)
        page-id   (first (get-in file [:data :pages]))
        branch    {:file-id file-id :id uuid/zero}
        params    {::rpc/profile-id (:id profile) :file-id file-id}
        stored    #(bfc/get-file th/*system* file-id :migrate? false :read-only? true :realize? true)
        rev       #(th/db-get :file-change {:file-id file-id :branch-id uuid/zero
                                            :kind fchanges/revision-kind :revn %})
        save      (fn [revn vern name]
                    (binding [cf/flags (disj cf/flags :auto-file-snapshot)]
                      (th/command! {::th/type :update-file-v2
                                    ::rpc/profile-id (:id profile)
                                    :id file-id
                                    :session-id (uuid/next)
                                    :revn revn
                                    :vern vern
                                    :features cfeat/supported-features
                                    :commits [(th/editor-commit [{:type :mod-page :id page-id :name name}] revn)]})))
        snapshot  #(th/command! (assoc params ::th/type :create-file-snapshot :label %))
        restore   #(th/command! (assoc params ::th/type :restore-file-snapshot :id %))]
    (th/db-update! :file {:revn 29} {:id file-id})
    (t/is (th/success? (save 29 0 "Original source")))
    (let [s30     (snapshot "Source at 30")
          s30-id  (get-in s30 [:result :id])
          s30-key {:file-id file-id :id s30-id}
          source  (get-version-rows file-id s30-id)
          frag-id (-> (db/run! th/*system* read-history-content (get-history-payload file-id s30-id "snapshot"))
                      (get-in [:pages-index page-id])
                      (pmap/get-id))]
      (t/is (th/success? s30))
      (t/is (= 30 (get-in s30 [:result :revn])))
      (t/is (uuid? frag-id))
      (th/db-update! :file {:revn 41 :vern 811} {:id file-id})
      (t/is (th/success? (save 41 811 "State before restore")))

      (t/testing "the restore revision records the installed context and points to the unchanged source"
        (th/db-exec! ["UPDATE team SET features = array_remove(array_remove(features, 'fdata/pointer-map'),
                                                               'storage/pointer-map') WHERE id = ?"
                      (:default-team-id profile)])
        (let [out        (binding [cf/config (assoc cf/config :file-data-backend "storage")]
                           (with-redefs [cfeat/get-enabled-features
                                         (constantly (disj cfeat/supported-features "fdata/pointer-map"))]
                             (restore s30-id)))
              live       (bfc/get-file th/*system* file-id :migrate? false :read-only? true)
              base       (rev 43)
              base-data  (th/db-get :file-data {:file-id file-id :id (:id base)})
              migrations (:migrations (db/run! th/*system* fmigr/resolve-applied-migrations live))]
          (t/is (th/success? out))
          (t/is (= [43 812] ((juxt :revn :vern) live)))
          (t/is (= [43 812] ((juxt :replay-base-revn :replay-base-vern)
                             (th/db-get :file-branch branch))))
          (doseq [revn [42 43]]
            (t/is (nil? (th/db-get :file-change {:file-id file-id :branch-id uuid/zero
                                                 :kind fchanges/snapshot-kind :revn revn}
                                   {::db/remove-deleted false}))))
          (t/is (= source (get-version-rows file-id s30-id)))
          (t/is (= s30-id (:base-source-change-id base)))
          (t/is (= 812 (:vern base)))
          (t/is (= (:version live) (:version base)))
          (t/is (contains? (db/decode-pgarray (:features (th/db-get :file-change s30-key)) #{})
                           "fdata/pointer-map"))
          (t/is (not (contains? (:features live) "fdata/pointer-map")))
          (t/is (= (:features live) (db/decode-pgarray (:features base) #{})))
          (t/is (= (vec migrations) (db/decode-pgarray (:migrations base) [])))
          (t/is (every? nil? ((juxt :data :changes :deleted-at) base)))
          (t/is (= ["revision" "db" nil nil nil]
                   ((juxt :type :backend :data :storage-object-id :deleted-at) base-data)))
          (t/is (nil? (:metadata base-data)))))

      (let [r43-id  (:id (rev 43))
            base    (get-version-rows file-id r43-id)
            state43 (stored)
            ;; A no-op edit can persist the feature transition on its own.
            context (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map)]
                      (save 43 812 "Original source"))
            state44 (stored)
            r44-id  (:id (rev 44))
            edit    (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map)]
                      (save 44 812 "Later edit"))
            state45 (stored)
            r45-id  (:id (rev 45))
            control (snapshot "Unreferenced version at 45")
            s45-id  (get-in control [:result :id])
            s0-id   (:base-source-change-id (rev 0))]
        (t/is (th/success? context))
        (t/is (= {:revn 44 :written [] :accepted-no-effect true}
                 (select-keys (:result context) [:revn :written :accepted-no-effect])))
        (t/is (= (:data state43) (:data state44)))
        (t/is (contains? (:features state44) "fdata/pointer-map"))
        (t/is (th/success? edit))
        (t/is (= [{:id r45-id :revn 45 :kind :edit}] (get-in edit [:result :written])))
        (t/is (= [43 812] ((juxt :replay-base-revn :replay-base-vern) (th/db-get :file-branch branch))))
        (t/is (th/success? control))
        (t/is (= 45 (get-in control [:result :revn])))
        (t/is (th/success? (restore s0-id)))
        (t/is (= [46 813] ((juxt :revn :vern) (th/db-get :file {:id file-id}))))
        (t/is (= [46 813] ((juxt :replay-base-revn :replay-base-vern) (th/db-get :file-branch branch))))
        (t/is (= s0-id (:base-source-change-id (rev 46))))
        (t/is (= base (get-version-rows file-id r43-id)))

        (t/testing "file-history-gc retains an expired source but purges an unreferenced snapshot"
          (doseq [id [s30-id frag-id r44-id r45-id]]
            (t/is (uuid? (:storage-object-id (th/store-file-data-in-storage file-id id)))))
          (t/is (true? (:result (th/command! (assoc params ::th/type :delete-file-snapshot :id s30-id)))))
          (th/db-update! :file-change {:deleted-at (ct/in-past "1h")} s30-key)
          (th/db-update! :file-change {:deleted-at (ct/in-past "1h")} {:file-id file-id :id s45-id})
          (let [listed (th/command! (assoc params ::th/type :get-file-snapshots))]
            (t/is (th/success? listed))
            (t/is (not (some #{s30-id} (map :id (:result listed))))))
          (t/is (= :snapshot-not-found
                   (th/ex-code (:error (th/command! (assoc params ::th/type :get-file-snapshot :id s30-id))))))
          (t/is (= :snapshot-not-found (th/ex-code (:error (restore s30-id)))))
          (t/is (= {:processed 1} (th/run-task! :file-history-gc)))
          (t/is (some? (get-history-row file-id s30-id fchanges/snapshot-kind)))
          (t/is (nil? (get-history-row file-id s45-id fchanges/snapshot-kind)))
          (t/is (nil? (get-history-payload file-id s45-id "snapshot")))
          (t/is (= base (get-version-rows file-id r43-id)))
          (t/is (= "23503" (get-delete-sqlstate :file-change s30-key)))
          (t/is (= "23503" (get-delete-sqlstate :file-data s30-key))))

        (t/testing "materialized history is independent of main and incomplete chains fail"
          (let [replay-range (partial db/run! th/*system* replay-retained-range file-id r43-id)]
            (t/is (= (mapv get-replay-state [state43 state44 state45])
                     (mapv get-replay-state (replay-range [r44-id r45-id]))))
            (t/is (= :history-gap
                     (th/ex-code (ex/try! (replay-range [r45-id])))))
            (t/is (= :history-gap
                     (th/ex-code (ex/try! (replay-range [r44-id (uuid/next)])))))))))))

(defn- create-base-snapshot-fixture
  [adopt?]
  (let [profile    (th/create-profile* 1)
        profile-id (:id profile)
        file       (th/create-file* 1 {:profile-id profile-id :project-id (:default-project-id profile)})
        file-id    (:id file)
        page-id    (first (get-in file [:data :pages]))
        ordinary   (when adopt?
                     (th/delete-initial-file-base file-id)
                     (th/db-update! :file-branch {:replay-base-revn nil :replay-base-vern nil}
                                    {:file-id file-id :id uuid/zero})
                     (db/tx-run! th/*system*
                                 (fn [cfg]
                                   (fsnap/create cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                                 {:profile-id profile-id :label "Ordinary autosave"}))))]
    (when adopt?
      (binding [cf/flags (disj cf/flags :auto-file-snapshot)]
        (update-file! :profile-id profile-id
                      :file-id file-id
                      :changes [{:type :mod-page :id page-id :name "Adopted page"}])))
    (let [revn (if adopt? 1 0)
          row  (th/db-get :file-change {:file-id file-id :branch-id uuid/zero
                                        :kind fchanges/revision-kind :revn revn})]
      {:profile-id profile-id
       :team-id (:default-team-id profile)
       :file-id file-id
       :page-id page-id
       :revn revn
       :revision-id (:id row)
       :snapshot-id (:base-source-change-id row)
       :ordinary-id (:id ordinary)})))

(defn- check-base-snapshot-permissions
  [adopt?]
  (let [{:keys [profile-id team-id file-id snapshot-id ordinary-id revn]} (create-base-snapshot-fixture adopt?)
        reader-id (:id (th/create-profile* 2))
        other-id  (:id (th/create-profile* 3))
        params    {:file-id file-id :id snapshot-id}
        preview   (fn [who] (th/command! (assoc params ::rpc/profile-id who ::th/type :get-file-snapshot)))
        restore   (fn [who] (th/command! (assoc params ::rpc/profile-id who ::th/type :restore-file-snapshot)))]
    (th/create-team-role* {:team-id team-id :profile-id reader-id :role :viewer})
    (let [listed    (th/command! {::rpc/profile-id reader-id ::th/type :get-file-snapshots :file-id file-id})
          snapshots (into {} (map (juxt :id identity)) (:result listed))
          base      (get snapshots snapshot-id)]
      (t/is (th/success? listed))
      (t/is (= {:id snapshot-id :revn revn :created-by "system"}
               (select-keys base [:id :revn :created-by])))
      (t/is (nil? (:deleted-at base)))
      (when ordinary-id
        (t/is (= "system" (get-in snapshots [ordinary-id :created-by])))
        (t/is (some? (get-in snapshots [ordinary-id :deleted-at])))))
    (let [out  (preview reader-id)
          file (bfc/get-file th/*system* file-id :migrate? false :realize? true)]
      (t/is (th/success? out))
      (t/is (= (:data file) (:data (fdata/realize th/*system* (:result out))))))
    (t/is (= :object-not-found (th/ex-code (:error (preview other-id)))))
    (t/is (= :object-not-found (th/ex-code (:error (restore reader-id)))))
    (t/is (= revn (:revn (th/db-get :file {:id file-id}))))
    (t/is (th/success? (restore profile-id)))
    (let [row (th/db-get :file-change {:file-id file-id :branch-id uuid/zero
                                       :kind fchanges/revision-kind :revn (inc revn)})]
      (t/is (= snapshot-id (:base-source-change-id row)))
      (t/is (= "system" (:created-by (get-history-row file-id snapshot-id fchanges/snapshot-kind)))))))

(t/deftest genesis-is-a-non-expiring-autosave-with-normal-permissions
  (check-base-snapshot-permissions false))

(t/deftest adoption-is-a-non-expiring-autosave-with-normal-permissions
  (check-base-snapshot-permissions true))

(defn- check-base-snapshot-promotion
  [adopt?]
  (let [{:keys [profile-id file-id page-id snapshot-id revision-id revn]} (create-base-snapshot-fixture adopt?)
        content #(-> (get-history-payload file-id snapshot-id "snapshot")
                     (dissoc :modified-at)
                     (update :data vec))
        before  (content)
        request {::rpc/profile-id profile-id ::th/type :create-file-snapshot
                 :file-id file-id :label "Saved base"}]
    (binding [cf/config (assoc cf/config :quotes-snapshots-per-file 1)
              cf/flags (disj cf/flags :auto-file-snapshot)]
      (let [out (th/command! request)]
        (t/is (th/success? out))
        (t/is (= {:id snapshot-id :created-by "user" :snapshot-result :promoted}
                 (select-keys (:result out) [:id :created-by :snapshot-result]))))
      (t/is (seq (:data before)))
      (t/is (= before (content)))
      (t/is (= snapshot-id (:base-source-change-id (get-history-row file-id revision-id fchanges/revision-kind))))
      (t/is (= [snapshot-id]
               (mapv :id (th/db-query :file-change {:file-id file-id :kind fchanges/snapshot-kind :revn revn}))))
      (update-file! :profile-id profile-id :file-id file-id :revn revn
                    :changes [{:type :mod-page :id page-id :name "Change after promotion"}])
      (let [error (:error (th/command! (assoc request :label "Another version")))]
        (t/is (= :max-quote-reached (th/ex-code error)))
        (t/is (= "snapshots-per-file" (:target (ex-data error))))))))

(t/deftest saving-a-version-promotes-genesis-and-starts-counting-it
  (check-base-snapshot-promotion false))

(t/deftest saving-a-version-promotes-adoption-and-starts-counting-it
  (check-base-snapshot-promotion true))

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

    ;; The initial snapshot keeps the pre-change state and shares fragments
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

    (let [snap-id (:id (th/db-get :file-change {:file-id file-id :kind 1 :revn 0}))
          _       (t/is (uuid? snap-id))
          out     (th/command! {::th/type :get-file-snapshot
                                ::rpc/profile-id (:id profile)
                                :file-id file-id
                                :id snap-id
                                :features cfeat/supported-features})]
      (t/is (nil? (:error out)))
      (t/is (not (contains? (:result out) :branch-id)))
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
    (th/db-update! :file {:revn 1 :version (dec (:version file))} {:id file-id})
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
    (t/is (some (fn [[lock payload]]
                  (and (str/ends-with? lock "FOR UPDATE of f")
                       (not (str/includes? lock "JOIN file_data"))
                       (str/includes? payload "JOIN file_data")))
                (partition 2 1 sqls)))))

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
            orig-create      @#'fsnap/create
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
                      fsnap/create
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
      ;; The unchanged file keeps its fragment ids; the snapshot still resolves.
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
        get-original bfc/get-minimal-file]
    (with-redefs [bfc/get-minimal-file
                  (fn [& args]
                    (let [file (apply get-original args)]
                      (deliver entered true)
                      (when-not (deref release 10000 false)
                        (throw (ex-info "timed out waiting to acquire the restore lock" {})))
                      file))]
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
                                    :is-shared true})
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
                     (reset! messages [])
                     (reset! saved (select-keys (get-head) [:revn :vern :data]))))]
        (t/is (= 409 (::yres/status out)))
        (t/is (= :file-modified (get-in out [::yres/body :code])))
        (t/is (empty? @messages))
        (t/is (= @saved (select-keys (get-head) [:revn :vern :data])))
        (t/is (= "Concurrent edit" (get-in @saved [:data :pages-index page-id :name]))))

      (t/is (= 204 (::yres/status (restore))))
      (t/is (= {:file-restored 1 :library-restored 1} (frequencies (map :type @messages))))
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

(t/deftest restoring-a-system-snapshot-of-a-private-file-only-notifies-the-file
  (let [profile   (th/create-profile* 1)
        file      (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)
                                      :is-shared false})
        file-id   (:id file)
        before    (bfc/get-file th/*system* file-id :realize? true :read-only? true)
        page-id   (first (get-in before [:data :pages]))
        page-name (get-in before [:data :pages-index page-id :name])
        snapshot  (db/tx-run! th/*system*
                              (fn [cfg]
                                (fsnap/create cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                              {:created-by "system"})))
        params    {::rpc/profile-id (:id profile) :file-id file-id}
        listed    (th/command! (assoc params ::th/type :get-file-snapshots))
        published (atom [])]
    (t/is (th/success? listed))
    (t/is (= [(:id snapshot)] (mapv :id (:result listed))))
    (binding [cf/flags (disj cf/flags :auto-file-snapshot)]
      (update-file! :profile-id (:id profile) :file-id file-id
                    :changes [{:type :mod-page :id page-id :name "Before restore"}]))
    (let [out  (with-redefs [mbus/pub! (fn [_ & {:keys [topic message]}]
                                         (swap! published conj [topic (:type message)]))]
                 (th/command! (assoc params ::th/type :restore-file-snapshot :id (:id snapshot))))
          head (bfc/get-file th/*system* file-id :realize? true :read-only? true)]
      (t/is (th/success? out))
      (t/is (= 2 (:revn head)))
      (t/is (= page-name (get-in head [:data :pages-index page-id :name])))
      (t/is (= [[file-id :file-restored]] @published)))))

(t/deftest rolled-back-shared-restore-does-not-publish-to-file-or-team
  (let [profile   (th/create-profile* 1)
        file-id   (:id (th/create-file* 1 {:profile-id (:id profile)
                                           :project-id (:default-project-id profile)
                                           :is-shared true}))
        params    {::rpc/profile-id (:id profile) :file-id file-id}
        snapshot  (th/command! (assoc params ::th/type :create-file-snapshot :label "Shared version"))
        version   (get-history-row file-id (get-in snapshot [:result :id]) fchanges/snapshot-kind)
        branch    {:file-id file-id :id uuid/zero}
        base-slot {:file-id file-id :branch-id uuid/zero :kind 2 :revn 1}
        published (atom [])
        pending   (atom nil)
        restore   fsnap/restore
        out       (with-redefs [mbus/pub! (fn [_ & {:keys [message]}]
                                            (swap! published conj message))
                                fsnap/restore (fn [cfg & args]
                                                (let [restored (apply restore cfg args)
                                                      head (db/get cfg :file {:id file-id})
                                                      main (db/get cfg :file-branch branch)
                                                      base (db/get cfg :file-change base-slot)]
                                                  (reset! pending {:head [(:revn head) (:vern head)]
                                                                   :pair [(:replay-base-revn main) (:replay-base-vern main)]
                                                                   :snapshot (:base-source-change-id base)
                                                                   :revision (:id base)
                                                                   :revision-vern (:vern base)
                                                                   :restored restored})
                                                  ;; The deferred FK aborts at commit, after both
                                                  ;; notices have been registered.
                                                  (db/delete! cfg :file-data {:file-id file-id :id (:id base)})
                                                  restored))]
                    (th/command! (assoc params ::th/type :restore-file-snapshot
                                        :id (get-in snapshot [:result :id]))))]
    (t/is (= "23503" (some-> ^SQLException (:error out) .getSQLState)))
    (t/is (= [1 1] (:head @pending) (:pair @pending)))
    (t/is (= {:revn 1 :vern 1 :created-at (:created-at version)
              :created-by "user" :label "Shared version"}
             (:restored @pending)))
    (t/is (= 1 (:revision-vern @pending)))
    (t/is (= (get-in snapshot [:result :id]) (:snapshot @pending)))
    (t/is (= [0 0] ((juxt :revn :vern) (th/db-get :file {:id file-id}))))
    (let [main (th/db-get :file-branch branch)]
      (t/is (= [0 0] ((juxt :revn :vern) main)))
      (t/is (= [0 0] ((juxt :replay-base-revn :replay-base-vern) main))))
    (t/is (nil? (th/db-get :file-change base-slot)))
    (t/is (nil? (th/db-get :file-data {:file-id file-id :id (:revision @pending)})))
    (t/is (empty? @published))))

(defn- create-stored-snapshot
  []
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        _       (th/db-update! :file {:revn 1} {:id file-id})
        request {:file-id file-id :label "Stored version"}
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
    (t/is (= [(:id row-key)] (mapv :id (th/db-query :file-change {:file-id (:file-id row-key) :kind 1 :revn 1}))))

    (t/testing "preview and restore still fail when the snapshot cannot be read"
      (let [params   (assoc row-key :features cfeat/supported-features)
            preview  (th/command! (assoc params ::th/type :get-file-snapshot ::rpc/profile-id profile-id))
            restore  (post-rpc :restore-file-snapshot profile-id row-key)]
        (t/is (some? (:error preview)))
        (t/is (= 500 (::yres/status restore)))
        (t/is (= 1 (:revn (th/db-get :file {:id (:file-id row-key)}))))))))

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
        save        #(post-rpc :create-file-snapshot (:id profile) {:file-id file-id})
        snapshot-id (get-in (save) [::yres/body :id])
        pointer-id  (db/tx-run! th/*system*
                                (fn [cfg]
                                  (let [file        (bfc/get-file cfg file-id :lock-for-update? true)
                                        snapshot    (fsnap/get-snapshot cfg file-id snapshot-id)
                                        pointer     (get-in snapshot page-path)
                                        original-id (pmap/get-id pointer)
                                        fragment    (db/get cfg :file-data {:file-id file-id :id original-id})
                                        stored-id   (if shared? original-id (uuid/next))]
                                    (t/is (= original-id (pmap/get-id (get-in file page-path))))
                                    (fdata/upsert! cfg {:id stored-id
                                                        :file-id file-id
                                                        :type "fragment"
                                                        :backend "storage"
                                                        :storage-object-id nil
                                                        :data (:data fragment)})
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
          (t/is (= {:type :server-error :code :file-data-unreadable}
                   (::yres/body response))))))

    (Files/delete ^Path path)
    (t/is (map? (:data (bfc/get-file th/*system* file-id :realize? true))))
    (let [response (save)
          error    (::yres/body response)]
      (t/is (= 409 (::yres/status response)))
      (t/is (= :snapshot-version-conflict (:code error)))
      (t/is (= #{:type :code :hint :file-id :revn} (set (keys error))))
      (t/is (= before (get-version-storage-rows file-id object-id))))))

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

    ;; Automatic snapshots carry an expiry even while they are visible.
    (let [snapshot    (th/db-get :file-change {:file-id file-id :kind 1 :revn 1}
                                 {::db/remove-deleted false})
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
    (let [snapshot-id (:id (th/db-get :file-change {:file-id file-id :kind 1 :revn 1}
                                      {::db/remove-deleted false}))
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
                                   (fsnap/create cfg old {:created-by "system"
                                                          :label "internal/snapshot/1"}))))
          _        (bfc/get-file th/*system* file-id)
          result   (th/command! {::th/type :create-file-snapshot
                                 ::rpc/profile-id (:id profile)
                                 :file-id file-id
                                 :label "After migration"})
          live     (bfc/get-file th/*system* file-id :realize? true :migrate? false)
          original (->> (fsnap/get-snapshot th/*system* file-id (:id snapshot))
                        (#(assoc % :id file-id))
                        (fdata/realize th/*system*))]
      (t/is (= 1 (:revn snapshot)))
      (t/is (= 2 (:revn live)))
      (t/is (= {:stroke-width "token"} (get-in original token-key)))
      (t/is (contains? (get-in live token-key) :stroke-width-top))
      (t/is (= :created (get-in result [:result :snapshot-result])))
      (t/is (= :existing (get-in (th/command! {::th/type :create-file-snapshot
                                               ::rpc/profile-id (:id profile)
                                               :file-id file-id
                                               :label "After migration"})
                                 [:result :snapshot-result])))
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

    (t/testing "the snapshot deadline is stored only on its metadata"
      (t/is (some? (:deleted-at (th/db-get :file-change {:id (:id snapshot)}
                                           {::db/remove-deleted false}))))
      (let [payload (th/db-get :file-data {:file-id (:id file) :id (:id snapshot) :type "snapshot"}
                               {::db/remove-deleted false})]
        (t/is (some? payload))
        (t/is (nil? (:deleted-at payload)))))))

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
      (let [revision (th/db-get :file-change {:file-id (:id file) :kind 2 :revn 1})]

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
      (let [revision (th/db-get :file-change {:file-id (:id file) :kind 2 :revn 1})]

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
