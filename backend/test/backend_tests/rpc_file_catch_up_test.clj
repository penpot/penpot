;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns backend-tests.rpc-file-catch-up-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.files.changes :as cpc]
   [app.common.files.migrations :as fmg]
   [app.common.schema :as sm]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.rpc :as-alias rpc]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [clojure.test :as t])
  (:import
   java.util.Base64
   java.util.Random))

(defn- with-catch-up
  [next]
  (binding [cf/flags (conj cf/flags :file-catch-up)]
    (next)))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset with-catch-up)

(defn- create-file
  [& {:keys [custom-project] :as options}]
  (let [profile    (th/create-profile* 1)
        project-id (if custom-project
                     (:id (th/create-project* 1 {:profile-id (:id profile)
                                                 :team-id (:default-team-id profile)}))
                     (:default-project-id profile))
        file       (th/create-file* 1 (merge {:profile-id (:id profile) :project-id project-id}
                                             (dissoc options :custom-project)))]
    {:profile-id (:id profile)
     :project-id project-id
     :file-id (:id file)
     :page-id (first (get-in file [:data :pages]))
     :shape-id (uuid/next)
     :session-id (uuid/next)}))

(defn- save
  [{:keys [file-id profile-id session-id vern] :or {vern 0}} revn changes]
  (th/command! {::th/type :update-file-v2
                ::rpc/profile-id profile-id
                :id file-id
                :session-id session-id
                :features cfeat/supported-features
                :revn revn
                :vern vern
                :commits [(th/editor-commit changes revn)]}))

(defn- rename-shape
  [{:keys [page-id shape-id]} name]
  [{:type :mod-obj :page-id page-id :id shape-id
    :operations [{:type :set :attr :name :val name}]}])

(defn- add-shape
  [{:keys [shape-id page-id] :as ctx}]
  (let [out (save ctx 0 [(th/add-rect-change page-id shape-id)])]
    (t/is (= 1 (-> out :result :written peek :revn)))))

(defn- get-file
  [{:keys [file-id profile-id]}]
  (let [out (th/command! {::th/type :get-file
                          ::rpc/profile-id profile-id
                          :id file-id})]
    (t/is (nil? (:error out)))
    (:result out)))

(defn- catch-up-params
  [{:keys [file-id profile-id]} since options]
  (merge {::th/type :get-file-changes
          ::rpc/profile-id profile-id
          :file-id file-id
          :since since
          :vern 0}
         options))

(defn- catch-up
  [ctx since & {:as options}]
  (th/command! (catch-up-params ctx since options)))

(defn- save-rename
  [ctx revn name]
  (let [out (save ctx revn (rename-shape ctx name))]
    (t/is (= (inc revn) (-> out :result :written peek :revn)))
    (-> out :result :written first :id)))

(defn- save-marked-rename
  [{:keys [file-id vern] :or {vern 0} :as ctx} revn name]
  (let [id (save-rename ctx revn name)]
    (th/mark-revision-for-catch-up file-id id vern)
    id))

(t/deftest replays-exactly-the-file-data-at-through
  (let [ctx   (create-file)
        _     (add-shape ctx)
        base  (get-file ctx)
        redo  (rename-shape ctx "Renamed")
        id    (save-marked-rename ctx 1 "Renamed")
        after (get-file ctx)
        later (save ctx 2 (rename-shape ctx "Later"))
        out   (th/command-raw! (catch-up-params ctx 1 {:until 2}))]
    (t/is (= 3 (-> later :result :written peek :revn)))
    (t/is (= {:head 3 :vern 0 :through 2
              :rows [{:id id
                      :revn 2 :session-id (:session-id ctx) :changes redo}]}
             out))
    (t/is (= (:data after)
             (reduce #(cpc/process-changes %1 (:changes %2)) (:data base) (:rows out))))
    (t/is (= "no-store" (get-in (meta out) [:app.http/headers "cache-control"])))))

(t/deftest confirms-only-the-exact-adjacent-row
  (let [ctx     (create-file)
        _       (add-shape ctx)
        _       (save-marked-rename ctx 1 "Remote")
        own-id  (save-marked-rename ctx 2 "Own")
        out     (:result (catch-up ctx "1" :until "2" :confirm-id (str own-id)))]
    (t/is (= [2] (mapv :revn (:rows out))))
    (t/is (= {:revn 3 :id own-id} (:confirmed-row out)))
    (t/is (= {:head 3 :vern 0 :reload true}
             (:result (catch-up ctx 1 :until 2 :confirm-id (uuid/next)))))
    (t/is (= {:head 3 :vern 0 :reload true}
             (:result (catch-up ctx 1 :until 1 :confirm-id own-id))))
    (t/is (= {:head 3 :vern 0 :reload true}
             (:result (catch-up ctx 1 :confirm-id own-id))))
    (t/is (th/ex-of-code? (:error (catch-up ctx 1 :until 2 :confirm-revn 3 :confirm-id own-id))
                          :params-validation))))

(t/deftest disabled-endpoint-never-answers-up-to-date
  (let [ctx (create-file)
        out (binding [cf/flags (disj cf/flags :file-catch-up)]
              (th/command-raw! (catch-up-params ctx 0 {})))]
    (t/is (= {:head 0 :vern 0 :reload true} out))
    (t/is (= "no-store" (get-in (meta out) [:app.http/headers "cache-control"])))))

(t/deftest a-missing-row-beyond-the-recovery-window-requires-reload
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (add-shape ctx)
        row-id (save-marked-rename ctx 1 "Older rename")
        _      (save-marked-rename ctx 2 "Newer rename")
        now    (ct/inst (inst-ms (ct/now)))
        cutoff (ct/minus now (ct/duration "24h"))
        where  {:file-id file-id :id row-id}]
    (with-redefs [ct/now (constantly now)]
      (th/db-update! :file-change {:created-at (ct/plus cutoff 1)} where)
      (t/is (= [2 3] (mapv :revn (get-in (catch-up ctx 1) [:result :rows]))))
      (th/db-update! :file-change {:created-at cutoff} where)
      (t/is (= [2 3] (mapv :revn (get-in (catch-up ctx 1) [:result :rows]))))
      (th/db-update! :file-change {:created-at (ct/minus cutoff 1)} where)
      (with-redefs [db/create-array (fn [& _] (throw (ex-info "Unexpected redo transfer" {})))]
        (t/is (= {:head 3 :vern 0 :reload true} (:result (catch-up ctx 1))))))))

(t/deftest a-missing-delta-outside-the-recovery-window-prevents-confirmation
  (let [{:keys [file-id] :as ctx} (create-file)
        now    (ct/inst (inst-ms (ct/now)))
        cutoff (ct/minus now (ct/duration "24h"))]
    (binding [ct/*clock* (ct/fixed-clock now)]
      (add-shape ctx)
      (let [remote-id (save-marked-rename ctx 1 "Remote")
            own-id    (save-marked-rename ctx 2 "Own")]
        (th/db-update! :file-change {:created-at (ct/plus cutoff 1)}
                       {:file-id file-id :id remote-id})
        (t/is (= {:revn 3 :id own-id}
                 (get-in (catch-up ctx 1 :until 2 :confirm-id own-id)
                         [:result :confirmed-row])))
        (binding [ct/*clock* (ct/fixed-clock (ct/plus now 2))]
          (with-redefs [db/create-array (fn [& _] (throw (ex-info "Unexpected redo transfer" {})))]
            (t/is (= {:head 3 :vern 0 :reload true}
                     (:result (catch-up ctx 1 :until 2 :confirm-id own-id))))))))))

(t/deftest a-live-confirmation-is-proved-even-if-it-is-older-than-the-missing-deltas
  (let [{:keys [file-id] :as ctx} (create-file)
        now (ct/inst (inst-ms (ct/now)))
        old (ct/minus now (ct/duration "25h"))]
    (binding [ct/*clock* (ct/fixed-clock now)]
      (add-shape ctx)
      (let [remote-id (save-marked-rename ctx 1 "Remote")
            own-id    (save-marked-rename ctx 2 "Own")
            where     {:file-id file-id :id own-id}
            confirmed {:revn 3 :id own-id}
            reload    {:head 3 :vern 0 :reload true}]
        (th/db-update! :file-change {:created-at old} where)
        (let [out (:result (catch-up ctx 1 :until 2 :confirm-id own-id))]
          (t/is (= [remote-id] (mapv :id (:rows out))))
          (t/is (= confirmed (:confirmed-row out))))
        (t/is (= {:head 3 :vern 0 :through 2 :rows [] :confirmed-row confirmed}
                 (:result (catch-up ctx 2 :until 2 :confirm-id own-id))))
        (t/is (= reload (:result (catch-up ctx 2))))
        (t/is (= reload (:result (catch-up ctx 2 :until 2 :confirm-id (uuid/next)))))

        (th/db-update! :file-change {:deleted-at old} where)
        (with-redefs [db/create-array (fn [& _] (throw (ex-info "Unexpected redo transfer" {})))]
          (t/is (= reload (:result (catch-up ctx 1 :until 2 :confirm-id own-id)))))))))

(t/deftest a-decode-failure-returns-reload-instead-of-a-partial-range
  (let [ctx    (create-file)
        _      (add-shape ctx)
        _      (save-marked-rename ctx 1 "First")
        _      (save-marked-rename ctx 2 "Second")
        calls  (atom 0)
        decode blob/decode-bounded]
    (with-redefs [blob/decode-bounded (fn [data limit]
                                        (if (= 2 (swap! calls inc))
                                          (throw (ex-info "blob too large" {:type :blob-too-large}))
                                          (decode data limit)))]
      (t/is (= {:head 3 :vern 0 :reload true}
               (:result (catch-up ctx 1))))
      (t/is (= 2 @calls)))))

(t/deftest a-confirmed-decode-failure-does-not-return-a-partial-range
  (let [ctx    (create-file)
        _      (add-shape ctx)
        _      (save-marked-rename ctx 1 "First")
        own-id (save-marked-rename ctx 2 "Second")
        calls  (atom 0)
        decode blob/decode-bounded]
    (with-redefs [blob/decode-bounded (fn [data limit]
                                        (if (= 2 (swap! calls inc))
                                          (throw (ex-info "blob too large" {:type :blob-too-large}))
                                          (decode data limit)))]
      (t/is (= {:head 3 :vern 0 :reload true}
               (:result (catch-up ctx 1 :until 2 :confirm-id own-id))))
      (t/is (= 2 @calls)))))

(t/deftest a-valid-empty-range-does-not-depend-on-the-age-of-the-file
  (let [{:keys [file-id] :as ctx} (create-file)
        old (ct/minus (ct/now) (ct/duration "48h"))]
    (th/db-update! :file {:created-at old :modified-at old} {:id file-id})
    (with-redefs [db/create-array (fn [& _] (throw (ex-info "Unexpected redo transfer" {})))]
      (t/is (= {:head 0 :vern 0 :through 0 :rows []} (:result (catch-up ctx 0)))))))

(t/deftest a-json-boundary-cannot-substitute-for-the-branch-base
  (let [{:keys [file-id] :as ctx} (create-file)]
    (t/is (= {:head 0 :vern 0 :through 0 :rows []} (:result (catch-up ctx 0))))
    (let [slot     {:file-id file-id :revn 0 :branch-id uuid/zero}
          revision (th/db-get :file-change (assoc slot :kind fchanges/revision-kind))
          snapshot (th/db-get :file-change (assoc slot :kind fchanges/snapshot-kind))]
      (th/db-force-delete :file-change {:file-id file-id :id (:id revision)})
      (th/db-force-delete :file-change {:file-id file-id :id (:id snapshot)})
      (th/db-force-delete :file-data {:file-id file-id :id (:id revision)})
      (th/db-force-delete :file-data {:file-id file-id :id (:id snapshot)}))
    (th/db-update! :file-branch {:replay-base-revn nil :replay-base-vern nil}
                   {:file-id file-id :id uuid/zero})
    (th/db-update! :file-data
                   {:metadata (db/json {:catch-up-boundary {:kind "genesis" :revn 0 :vern 0}})}
                   {:file-id file-id :id file-id})
    (t/is (= {:head 0 :vern 0 :reload true} (:result (catch-up ctx 0))))))

(t/deftest a-branch-base-from-another-vern-cannot-answer-up-to-date
  (let [{:keys [file-id] :as ctx} (create-file)]
    (th/db-update! :file {:vern 11} {:id file-id})
    (t/is (= {:head 0 :vern 11 :reload true} (:result (catch-up ctx 0 :vern 11))))))

(t/deftest authenticated-outsiders-cannot-read-the-head
  (let [ctx (create-file)
        stranger (:id (th/create-profile* 2))
        out (catch-up (assoc ctx :profile-id stranger) 0)]
    (t/is (nil? (:result out)))
    (t/is (th/ex-of-type? (:error out) :not-found))))

(t/deftest a-share-link-is-not-a-full-file-permission
  (let [{:keys [file-id profile-id page-id] :as ctx} (create-file)
        stranger (:id (th/create-profile* 2))
        share    (th/command! {::th/type :create-share-link
                               ::rpc/profile-id profile-id
                               :file-id file-id
                               :pages #{page-id}
                               :who-comment "all"
                               :who-inspect "all"})
        share-id (get-in share [:result :id])
        ctx      (assoc ctx :profile-id stranger)]
    (t/is (uuid? share-id))
    (t/is (th/ex-of-type? (:error (catch-up ctx 0)) :not-found))
    (t/is (th/ex-of-code? (:error (catch-up ctx 0 :share-id share-id)) :params-validation))))

(t/deftest deleted-files-do-not-reveal-their-head
  (let [{:keys [file-id profile-id] :as ctx} (create-file)
        deleted (th/command! {::th/type :delete-file
                              ::rpc/profile-id profile-id
                              :id file-id})]
    (t/is (nil? (:error deleted)))
    (let [out (catch-up ctx 0)]
      (t/is (nil? (:result out)))
      (t/is (th/ex-of-type? (:error out) :not-found)))))

(t/deftest a-deleted-project-hides-the-head-before-the-cascade-runs
  (let [{:keys [file-id profile-id project-id] :as ctx} (create-file :custom-project true)
        deleted (th/command! {::th/type :delete-project
                              ::rpc/profile-id profile-id
                              :id project-id})]
    (t/is (nil? (:error deleted)))
    (t/is (some? (th/db-get :file {:id file-id})))
    (let [out (catch-up ctx 0)]
      (t/is (nil? (:result out)))
      (t/is (th/ex-of-type? (:error out) :not-found)))))

(t/deftest rejects-invalid-cursors-and-vern
  (let [ctx (create-file)]
    (t/is (= {:head 0 :vern 0 :reload true} (:result (catch-up ctx 1))))
    (t/is (= {:head 0 :vern 0 :reload true} (:result (catch-up ctx 0 :until 1))))
    (t/is (= {:head 0 :vern 0 :reload true} (:result (catch-up ctx 1 :until 0))))
    (t/is (= {:head 0 :vern 0 :reload true} (:result (catch-up ctx 0 :vern 1))))
    (t/is (th/ex-of-code? (:error (catch-up ctx -1)) :params-validation))))

(t/deftest a-restored-file-needs-a-durable-boundary-for-that-vern
  (let [{:keys [file-id profile-id] :as ctx} (create-file)
        _        (add-shape ctx)
        snapshot (th/command! {::th/type :create-file-snapshot
                               ::rpc/profile-id profile-id
                               :file-id file-id
                               :label "before-restore"})
        snap-id  (get-in snapshot [:result :id])
        _        (save-rename ctx 1 "After snapshot")
        _        (t/is (uuid? snap-id))
        restored (th/command! {::th/type :restore-file-snapshot
                               ::rpc/profile-id profile-id
                               :file-id file-id
                               :id snap-id})
        _        (t/is (nil? (:error restored)))
        file     (th/db-get :file {:id file-id})
        vern     (:vern file)
        revn     (:revn file)]
    (t/is (pos? vern))
    (t/is (= 3 revn))
    (t/is (= {:head 3 :vern vern :reload true} (:result (catch-up ctx 2 :vern vern))))
    (t/is (= {:head 3 :vern vern :reload true} (:result (catch-up ctx 3 :vern 0))))
    (t/is (= {:head 3 :vern vern :reload true} (:result (catch-up ctx 2 :until 2 :vern vern))))
    (t/is (= {:head 3 :vern vern :through 3 :rows []}
             (:result (catch-up ctx 3 :vern vern))))

    (save-marked-rename (assoc ctx :vern vern) 3 "New epoch")
    (t/is (= [4] (mapv :revn (get-in (catch-up ctx 3 :vern vern) [:result :rows]))))))

(t/deftest recovery-cannot-cross-or-confirm-a-restore-with-the-same-vern
  (let [{:keys [file-id profile-id] :as ctx} (create-file)
        _          (add-shape ctx)
        snapshot   (th/command! {::th/type :create-file-snapshot
                                 ::rpc/profile-id profile-id
                                 :file-id file-id
                                 :label "Before restore"})
        edit-id    (save-rename ctx 1 "Later edit")
        vern       sm/min-safe-int
        ;; Give the old delta the new marker so only the replay base can
        ;; reject a request ending before the restore revision.
        _          (th/mark-revision-for-catch-up file-id edit-id vern)
        _          (th/db-update! :file {:vern sm/max-safe-int} {:id file-id})
        restored   (th/command! {::th/type :restore-file-snapshot
                                 ::rpc/profile-id profile-id
                                 :file-id file-id
                                 :id (get-in snapshot [:result :id])})
        base       (th/db-get :file-change {:file-id file-id :branch-id uuid/zero
                                            :kind fchanges/revision-kind :revn 3})
        reload     {:head 3 :vern vern :reload true}]
    (t/is (th/success? restored))
    (t/is (= (get-in snapshot [:result :id]) (:base-source-change-id base)))
    (t/is (= reload (:result (catch-up ctx 1 :until 2 :vern vern))))
    (t/is (= reload (:result (catch-up ctx 2 :until 2 :vern vern :confirm-id (:id base)))))
    (t/is (= {:head 3 :vern vern :through 3 :rows []} (:result (catch-up ctx 3 :vern vern))))

    (let [out (save (assoc ctx :vern vern) 2 (rename-shape ctx "Edited after restore"))]
      (t/is (th/success? out))
      (t/is (= {:mode :reload} (get-in out [:result :recovery])))
      (t/is (= 4 (get-in out [:result :written 0 :revn]))))))

(t/deftest a-pending-migration-prevents-replay
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (add-shape ctx)
        row-id (save-marked-rename ctx 1 "Before migration")
        reload {:head 2 :vern 0 :reload true}]
    (t/is (= [row-id] (mapv :id (get-in (catch-up ctx 1) [:result :rows]))))
    (th/db-delete! :file-migration {:file-id file-id :name (last fmg/available-migrations)})
    (t/is (= reload (:result (catch-up ctx 1))))))

(t/deftest saving-a-rename-normalizes-nil-plugin-data
  (let [{:keys [file-id] :as ctx} (create-file)
        _     (add-shape ctx)
        where {:file-id file-id :id file-id}
        data  (-> (th/db-get :file-data where) :data blob/decode (assoc :plugin-data nil))]
    (th/db-update! :file-data {:data (blob/encode data)} where)
    (t/is (contains? (:data (get-file ctx)) :plugin-data))
    (save-rename ctx 1 "With normalization")
    (t/is (not (contains? (:data (get-file ctx)) :plugin-data)))))

(t/deftest renaming-inside-a-main-instance-updates-the-component-clock
  (let [{:keys [file-id page-id] :as ctx} (create-file)]
    (thi/reset-idmap!)
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [file (-> (bfc/get-file cfg file-id :lock-for-update? true :realize? true)
                                 (with-meta {:current-page-id page-id})
                                 (tho/add-simple-component :component :main :child))]
                    (fdata/with-tracked-pointers cfg file-id
                      (bfc/update-file! cfg file)))))
    (let [before (get-in (get-file ctx) [:data :components (thi/id :component) :modified-at])]
      (save-rename (assoc ctx :shape-id (thi/id :child)) 0 "Renamed child in main")
      (t/is (not= before (get-in (get-file ctx) [:data :components (thi/id :component) :modified-at]))))))

(t/deftest gaps-and-unproved-rows-never-return-partial-deltas
  (let [{:keys [file-id] :as ctx} (create-file)
        _       (add-shape ctx)
        first   (save-marked-rename ctx 1 "First")
        second  (save-rename ctx 2 "Second")
        reload  {:head 3 :vern 0 :reload true}]
    (with-redefs [db/create-array (fn [& _] (throw (ex-info "Unexpected redo transfer" {})))]
      (t/is (= reload (:result (catch-up ctx 1))))
      (t/is (= reload (:result (catch-up ctx 1 :until 2 :confirm-id second)))))
    (th/mark-revision-for-catch-up file-id second 0)
    (t/is (= [first second] (mapv :id (get-in (catch-up ctx 1) [:result :rows]))))
    (with-redefs [db/create-array (fn [& _] (throw (ex-info "Unexpected redo transfer" {})))]
      (th/db-delete! :file-change {:file-id file-id :id first})
      (t/is (= reload (:result (catch-up ctx 1)))))))

(t/deftest catch-up-uses-kind-to-exclude-even-unlabeled-snapshots
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (add-shape ctx)
        remote (save-marked-rename ctx 1 "Remote")
        own-id (binding [cf/flags (disj cf/flags :auto-file-snapshot)]
                 (save-marked-rename ctx 2 "Own"))]
    (th/insert-history {:file-id file-id :revn 2 :kind fchanges/snapshot-kind})
    (th/insert-history {:file-id file-id :revn 3 :kind fchanges/snapshot-kind :label "Snapshot"})
    (t/is (= {:revn 3 :id own-id}
             (get-in (catch-up ctx 1 :until 2 :confirm-id own-id)
                     [:result :confirmed-row])))
    (t/is (= [[2 remote] [3 own-id]]
             (mapv (juxt :revn :id) (get-in (catch-up ctx 1) [:result :rows]))))
    (th/db-delete! :file-change {:file-id file-id :id remote})
    (with-redefs [db/create-array (fn [& _] (throw (ex-info "Unexpected redo transfer" {})))]
      (t/is (= {:head 3 :vern 0 :reload true} (:result (catch-up ctx 1)))))))

(t/deftest catch-up-replays-only-default-branch-revisions
  (let [{:keys [file-id session-id] :as ctx} (create-file)
        _         (add-shape ctx)
        main-id   (save-marked-rename ctx 1 "Default branch")
        where     {:file-id file-id :id main-id}
        revision  (th/db-get :file-change where)
        payload   (th/db-get :file-data where)
        branch-id (uuid/next)
        other-id  (uuid/next)]
    (th/db-insert! :file-branch {:file-id file-id :id branch-id :name "Other" :revn 0 :vern 0})
    (th/insert-history (assoc revision :id other-id :branch-id branch-id) payload)
    (t/is (= {:head 2 :vern 0 :through 2
              :rows [{:id main-id :revn 2 :session-id session-id
                      :changes (rename-shape ctx "Default branch")}]}
             (:result (catch-up ctx 1))))))

(t/deftest catch-up-does-not-fill-a-default-branch-gap-with-another-branch
  (let [{:keys [file-id] :as ctx} (create-file)
        _         (add-shape ctx)
        id        (save-marked-rename ctx 1 "Other branch")
        branch-id (uuid/next)]
    (t/is (= [id] (mapv :id (get-in (catch-up ctx 1) [:result :rows]))))
    (th/db-insert! :file-branch {:file-id file-id :id branch-id :name "Other" :revn 0 :vern 0})
    (th/db-update! :file-change {:branch-id branch-id} {:file-id file-id :id id})
    (t/is (= {:head 2 :vern 0 :reload true}
             (:result (catch-up ctx 1))))))

(t/deftest row-expiry-and-payload-eligibility-are-checked-independently
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (add-shape ctx)
        row-id (save-marked-rename ctx 1 "Renamed")
        where  {:file-id file-id :id row-id}
        reload {:head 2 :vern 0 :reload true}]
    (t/is (= [2] (mapv :revn (get-in (catch-up ctx 1) [:result :rows]))))

    (th/db-update! :file-change {:deleted-at (ct/minus (ct/now) (ct/duration "1h"))} where)
    (t/is (= reload (:result (catch-up ctx 1))))
    (th/db-update! :file-change {:deleted-at nil} where)

    (th/db-update! :file-data {:deleted-at (ct/minus (ct/now) (ct/duration "1h"))} where)
    (t/is (= reload (:result (catch-up ctx 1))))
    ;; A marker cannot make a payload of the wrong type eligible.
    (th/db-update! :file-data {:deleted-at nil :type "snapshot"} where)
    (t/is (= reload (:result (catch-up ctx 1))))
    (th/db-update! :file-data {:type "revision" :data nil} where)
    (t/is (= reload (:result (catch-up ctx 1))))))

(t/deftest an-ordinary-rename-does-not-prove-catch-up-even-with-the-flag-on
  (let [{:keys [file-id] :as ctx} (create-file)
        _        (add-shape ctx)
        row-id   (save-rename ctx 1 "Renamed")
        where    {:file-id file-id :id row-id}
        revision (th/db-get :file-change where)
        payload  (th/db-get :file-data where)]
    (t/is (= 0 (:vern revision)))
    (t/is (= "revision" (:type payload)))
    (t/is (not (contains? (fdata/decode-metadata (:metadata payload)) :catch-up-vern)))
    (t/is (= {:head 2 :vern 0 :reload true}
             (:result (catch-up ctx 1))
             (:result (catch-up ctx 1 :until 1 :confirm-id row-id))))))

(t/deftest recovery-excludes-a-base-with-an-ordinary-revision-as-its-source
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (add-shape ctx)
        source (th/db-get :file-change {:file-id file-id :branch-id uuid/zero
                                        :kind fchanges/revision-kind :revn 1})
        id     (save-marked-rename ctx 1 "Renamed")
        reload {:head 2 :vern 0 :reload true}]
    (t/is (= [id] (mapv :id (get-in (catch-up ctx 1) [:result :rows]))))
    ;; Leave the redo and the branch's replay base intact to test the origin
    ;; filter independently of the other catch-up checks.
    (th/db-update! :file-change {:base-source-change-id (:id source)} {:file-id file-id :id id})
    (t/is (= reload
             (:result (catch-up ctx 1))
             (:result (catch-up ctx 1 :until 1 :confirm-id id))))
    (let [out (save ctx 1 (rename-shape ctx "After base"))]
      (t/is (th/success? out))
      (t/is (= {:mode :reload} (get-in out [:result :recovery]))))))

(t/deftest storage-backed-payload-proves-eligibility-without-loading-its-bytes
  (let [{:keys [file-id] :as ctx} (create-file)
        _      (add-shape ctx)
        row-id (binding [cf/config (assoc cf/config :file-data-backend "storage")]
                 (save-marked-rename ctx 1 "Stored outside the database"))
        row    (th/db-get :file-data {:file-id file-id :id row-id} {::db/remove-deleted false})]
    (t/is (= "storage" (:backend row)))
    (t/is (uuid? (:storage-object-id row)))
    (t/is (nil? (:data row)))
    (with-redefs [fdata/resolve-file-data (fn [& _] (throw (ex-info "Unexpected payload read" {})))]
      (t/is (= [row-id] (mapv :id (get-in (catch-up ctx 1) [:result :rows])))))))

(t/deftest concurrent-gc-does-not-change-the-snapshot-of-the-range
  (let [{:keys [file-id] :as ctx} (create-file)
        _            (add-shape ctx)
        row-id       (save-marked-rename ctx 1 "Renamed")
        where        {:file-id file-id :id row-id}
        create-array db/create-array]
    (with-redefs [db/create-array
                  (fn [conn type values]
                    ;; The reader already checked the candidates and is about
                    ;; to read their redo. Delete the row from another connection.
                    (th/db-delete! :file-change where)
                    (th/db-delete! :file-data where)
                    (create-array conn type values))]
      (t/is (= [row-id] (mapv :id (get-in (catch-up ctx 1) [:result :rows])))))
    (t/is (= {:head 2 :vern 0 :reload true} (:result (catch-up ctx 1))))))

(t/deftest revision-budget-includes-the-confirmed-row
  (let [{:keys [file-id] :as ctx} (create-file)
        _        (add-shape ctx)
        row-id   (save-marked-rename ctx 1 "Latest")
        original (th/db-get :file-change {:file-id file-id :id row-id} {::db/remove-deleted false})
        payload  (th/db-get :file-data {:file-id file-id :id (:id original)} {::db/remove-deleted false})
        last-id  (uuid/next)]
    (doseq [revn (range 3 131)]
      (let [id (if (= 130 revn) last-id (uuid/next))]
        (th/insert-history (assoc original :id id :revn revn) payload)))
    (th/db-update! :file {:revn 130} {:id file-id})
    (t/is (= 128 (count (get-in (catch-up ctx 1 :until 129) [:result :rows]))))
    (t/is (= {:head 130 :vern 0 :reload true}
             (:result (catch-up ctx 1 :until 129 :confirm-id last-id))))
    (t/is (= {:head 130 :vern 0 :reload true} (:result (catch-up ctx 1))))))

(defn- noisy-name
  [seed]
  (let [data (byte-array (* 2 1024 1024))]
    (.nextBytes (Random. (long seed)) data)
    (.encodeToString (Base64/getEncoder) data)))

(defn- get-compressed-redo-size
  [file-id remote-id own-id]
  (:size (th/db-exec-one! ["SELECT sum(octet_length(changes)) AS size
                             FROM file_change WHERE file_id = ? AND id IN (?, ?)"
                           file-id remote-id own-id])))

(defn- assert-single-rename
  [ctx revn id name]
  (t/testing (str "revision " revn " fits alone")
    (let [{:keys [rows] :as result} (:result (catch-up ctx (dec revn) :until revn))]
      (t/is (= {:head 3 :vern 0 :through revn} (dissoc result :rows)))
      (t/is (= [{:revn revn :id id :session-id (:session-id ctx)}]
               (mapv #(dissoc % :changes) rows)))
      ;; Avoid printing multi-MiB names on failure.
      (t/is (true? (= (rename-shape ctx name) (:changes (first rows))))))))

(t/deftest the-compressed-budget-applies-to-all-rows-before-loading-redo
  (let [{:keys [file-id] :as ctx} (create-file)
        remote-name (noisy-name 1)
        own-name    (noisy-name 2)
        reload      {:head 3 :vern 0 :reload true}
        [remote-id own-id]
        (binding [cf/config (assoc cf/config :default-blob-version 5)]
          (add-shape ctx)
          [(save-marked-rename ctx 1 remote-name) (save-marked-rename ctx 2 own-name)])]
    (t/is (< (* 4 1024 1024) (get-compressed-redo-size file-id remote-id own-id)))
    (assert-single-rename ctx 2 remote-id remote-name)
    (assert-single-rename ctx 3 own-id own-name)
    (with-redefs [db/create-array (fn [& _] (throw (ex-info "Unexpected redo transfer" {})))]
      (t/is (= reload (:result (catch-up ctx 1))))
      (t/testing "the confirmation counts even though its delta is not returned"
        (t/is (= reload (:result (catch-up ctx 1 :until 2 :confirm-id own-id))))))))

(t/deftest v5-uncompressed-budget-is-cumulative
  (let [{:keys [file-id] :as ctx} (create-file)
        ;; Repetitive names fit the SQL budget but use more than 16 MiB
        ;; when both LZ4 frames are inflated.
        size        (* 9 1024 1024)
        remote-name (.repeat "a" size)
        own-name    (.repeat "b" size)
        reload      {:head 3 :vern 0 :reload true}
        [remote-id own-id]
        (binding [cf/config (assoc cf/config :default-blob-version 5)]
          (add-shape ctx)
          [(save-marked-rename ctx 1 remote-name) (save-marked-rename ctx 2 own-name)])]
    (t/is (<= (get-compressed-redo-size file-id remote-id own-id) (* 4 1024 1024)))
    (assert-single-rename ctx 2 remote-id remote-name)
    (assert-single-rename ctx 3 own-id own-name)
    (t/is (= reload (:result (catch-up ctx 1))))
    (t/testing "the confirmation counts even though its delta is not returned"
      (t/is (= reload (:result (catch-up ctx 1 :until 2 :confirm-id own-id)))))))
