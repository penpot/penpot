;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns backend-tests.file-revision-test
  "The canonical commits stored for each revision written by a save.

  A revision keeps its metadata row in `file_change` and its content in a
  `file_data` row of type `revision` that shares the id and the deletion
  schedule. The payload holds the accepted commits without inverses.
  A resolved effect replaces flat redo for replay, never for attribution."
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.files.change-patches :as patches]
   [app.common.files.migrations :as fmg]
   [app.common.files.revision-commits :as rc]
   [app.common.files.revision-replay :as replay]
   [app.common.time :as ct]
   [app.common.types.file :as ctf]
   [app.common.types.shape :as cts]
   [app.common.types.tokens-lib :as tokens]
   [app.common.types.typography :as typography]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.features.file-revisions :as frev]
   [app.features.file-snapshots :as fsnap]
   [app.http.errors :as errors]
   [app.msgbus :as mbus]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.files-update :as files-update]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [yetti.response :as yres]))

(defn- with-validation
  [f]
  (with-redefs [cf/flags (conj cf/flags :file-validation :file-schema-validation)]
    (f)))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset with-validation)

(defn- update-file
  [type profile-id file-id params]
  (th/command! (merge {::th/type type
                       ::rpc/profile-id profile-id
                       :id file-id
                       :session-id (uuid/random)
                       :revn 0
                       :vern 0
                       :features cfeat/supported-features}
                      params)))

(defn- add-page-commit
  [page-id name]
  (th/editor-commit [{:type :add-page :id page-id :name name}]))

(defn- stored-commit
  ([commit] (stored-commit commit nil))
  ([{:keys [commit-id base-revn undo-group tags changes] :or {tags []}} received-at]
   (cond-> {:id commit-id :base-revn base-revn :undo-group undo-group :tags tags :redo-changes changes}
     received-at (assoc :received-at received-at))))

(defn- save-v2-at
  [profile file received-at commits]
  (binding [ct/*clock* (ct/fixed-clock received-at)]
    (update-file :update-file-v2 (:id profile) (:id file) {:commits commits})))

(defn- set-parent
  [page-id shape-id parent-id]
  {:type :mod-obj
   :page-id page-id
   :id shape-id
   :operations [{:type :set :attr :parent-id :val parent-id}]})

(defn- revision-rows
  [file-id]
  (th/db-query :file-change {:file-id file-id :branch-id uuid/zero :kind 2}
               {:order-by [:revn] ::db/remove-deleted false}))

(defn- revision-row
  [file-id revn]
  (th/db-get :file-change {:file-id file-id :branch-id uuid/zero :kind 2 :revn revn}
             {::db/remove-deleted false}))

(defn- payload-row
  [file-id revision-id]
  (th/db-get :file-data
             {:file-id file-id :id revision-id :type "revision"}
             {::db/remove-deleted false}))

(defn- get-payload
  [row]
  (blob/decode (:data (payload-row (:file-id row) (:id row)))))

(defn- assert-effect
  [base after row]
  (let [payload   (get-payload row)
        projected (blob/decode (:changes row))]
    (t/is (= [projected] (mapv :redo-changes (:commits payload))))
    (t/is (replay/valid-resolved-projection? projected))
    (t/is (patches/same-data? (:data after) (:data (replay/apply-revision base payload))))))

(defn- create-file
  [& {:as opts}]
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 (merge {:profile-id (:id profile)
                                           :project-id (:default-project-id profile)} opts))]
    [profile file]))

(defn- assert-no-revision
  [file-id]
  (let [revisions (revision-rows file-id)
        payloads  (th/db-query :file-data {:file-id file-id :type "revision"}
                               {::db/remove-deleted false})]
    (t/is (= [0] (mapv :revn revisions)))
    (t/is (= (mapv :id revisions) (mapv :id payloads)))
    (t/is (= 0 (:revn (th/db-get :file {:id file-id}))))))

(defn- get-save-state
  [{:keys [id project-id]}]
  {:file (update (th/db-get :file {:id id}) :features db/decode-pgarray [])
   :branch (th/db-get :file-branch {:file-id id :id uuid/zero})
   :migrations (th/db-exec! ["SELECT * FROM file_migration WHERE file_id = ? ORDER BY created_at, name" id])
   :payloads (mapv #(update % :data (fn [bytes] (some-> bytes vec)))
                   (th/db-exec! ["SELECT * FROM file_data WHERE file_id = ? ORDER BY id" id]))
   :history (mapv #(-> %
                       (update :changes (fn [bytes] (some-> bytes vec)))
                       (update :data (fn [bytes] (some-> bytes vec)))
                       (update :features db/decode-pgarray [])
                       (update :migrations db/decode-pgarray []))
                  (th/db-exec! ["SELECT * FROM file_change WHERE file_id = ? ORDER BY id" id]))
   :media (th/db-exec! ["SELECT * FROM file_media_object WHERE file_id = ? ORDER BY id" id])
   :pending (th/db-exec-one! ["SELECT * FROM project_modified_pending WHERE project_id = ?" project-id])})

(t/deftest invalid-internal-revision-aborts-the-save-without-exposing-the-payload
  (let [[profile file] (create-file)
        file-id        (:id file)
        commit         (add-page-commit (uuid/next) "Private page name")
        build-commit   @#'files-update/revision-commit
        messages       (atom [])
        out            (with-redefs-fn
                         {#'files-update/revision-commit (fn [params]
                                                           (assoc (build-commit params) :extra true))
                          #'mbus/pub! (fn [_ & {:keys [message]}]
                                        (swap! messages conj message))}
                         #(update-file :update-file-v2 (:id profile) file-id
                                       {:commits [commit]}))
        error          (:error out)]
    (t/is (= {:type :internal
              :code :invalid-revision-payload
              :hint "Invalid file revision payload"}
             (ex-data error)))
    (when error
      (let [response (errors/handle error {})]
        (t/is (= 500 (::yres/status response)))
        (t/is (= {:type :server-error
                  :code :invalid-revision-payload
                  :hint "Invalid file revision payload"}
                 (::yres/body response)))))
    (t/is (empty? @messages))
    (assert-no-revision file-id)))

(t/deftest prepare-transition-needs-an-exact-compatible-context
  (let [[_ file] (create-file)
        before   (bfc/get-file th/*system* (:id file) :realize? true)
        page-id  (first (get-in before [:data :pages]))
        after    (assoc-in before [:data :pages-index page-id :name] "Changed")
        prepare  #(frev/prepare-transition before % :derived/repair)
        row      (:row (prepare after))]
    (t/is (nil? (prepare before)))
    (t/is (not (contains? row :changes-version)))
    (t/is (= 0 (:replay-vern row)))
    (t/is (= :system (:origin row)))
    (t/is (true? (:repaired row)))
    (t/is (not (contains? row :library-change)))
    (t/is (= (:redo-changes row) (get-in row [:commits 0 :redo-changes])))
    (t/is (nil? (get-in (prepare (assoc after :version (inc fmg/version))) [:row :replay-vern])))
    (t/is (nil? (get-in (prepare (update after :features conj "unknown")) [:row :replay-vern])))
    (t/is (nil? (get-in (prepare (update after :migrations disj (last fmg/available-migrations)))
                        [:row :replay-vern])))
    (t/is (thrown? clojure.lang.ExceptionInfo (prepare (update after :vern inc))))
    (t/is (thrown? clojure.lang.ExceptionInfo (prepare (update after :revn inc))))
    (t/is (thrown? clojure.lang.ExceptionInfo (prepare (assoc after :id (uuid/next)))))
    (assert-no-revision (:id file))))

(t/deftest effective-edits-require-the-same-file-and-epoch
  (let [[_ file] (create-file)
        before   (bfc/get-file th/*system* (:id file) :realize? true)
        page-id  (first (get-in before [:data :pages]))
        after    (assoc-in before [:data :pages-index page-id :name] "Changed")
        resolve  #(frev/resolve-edit before %)]
    (t/is (nil? (resolve before)))
    (t/is (= 0 (:replay-vern (resolve after))))
    (t/is (thrown? clojure.lang.ExceptionInfo (resolve (update after :vern inc))))
    (t/is (thrown? clojure.lang.ExceptionInfo (resolve (assoc after :id (uuid/next)))))
    (t/is (thrown? clojure.lang.ExceptionInfo (resolve (update after :revn inc))))))

(t/deftest a-filtered-projection-cannot-borrow-the-file-proof
  (let [[_ file] (create-file)
        before   (bfc/get-file th/*system* (:id file) :realize? true)
        page-id  (first (get-in before [:data :pages]))
        after    (-> before
                     (assoc-in [:data :pages-index page-id :name] "Changed")
                     (assoc-in [:data :options :base-font-size] "17"))
        row      (:row (frev/prepare-transition before after :derived/repair))]
    (t/is (= 2 (count (:redo-changes row))))
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (db/tx-run! th/*system* frev/insert-revision (update row :redo-changes pop))))
    (assert-no-revision (:id file))))

(defn- assert-invalid-canonical-write
  [transform]
  (let [[_ file] (create-file)
        id       (:id file)
        before   (bfc/get-file th/*system* id :realize? true)
        after    (assoc-in before [:data :options :base-font-size] "17")
        {:keys [file row]} (frev/prepare-transition before after :derived/repair)
        row      (-> row
                     (dissoc :replay-vern :redo-changes)
                     (transform))]
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (db/tx-run! th/*system*
                               (fn [cfg]
                                 (bfc/get-file cfg id :lock-for-update? true :load-data? false)
                                 (fdata/with-tracked-pointers cfg (bfc/update-file! cfg file))
                                 (frev/insert-revision cfg row)))))
    (assert-no-revision id)))

(t/deftest writer-rejects-a-retired-type-even-without-a-replay-proof
  (assert-invalid-canonical-write
   #(update-in % [:commits 0 :redo-changes] conj {:type :revision/context :version fmg/version})))

(t/deftest writer-rejects-a-retired-nested-operation-without-a-replay-proof
  (assert-invalid-canonical-write
   #(update-in % [:commits 0 :redo-changes] conj
               {:type :mod-obj :page-id (uuid/next) :id (uuid/next)
                :operations [{:type :revision/operation}]})))

(t/deftest writer-rejects-an-executable-source-commit
  (assert-invalid-canonical-write #(assoc % :source-commits (:commits %))))

(t/deftest library-impact-distinguishes-asset-changes-from-file-metadata
  (let [color {:type :patch-entry :section :colors :id (uuid/next) :op :modify :set {:name "Brand"}}
        shape {:type :patch-entry :component-id (uuid/next) :id (uuid/next) :op :modify
               :tokens {:set {:fill "Paint"}}}]
    (t/is (fchanges/library-effect? color))
    (t/is (fchanges/library-effect? shape))
    (t/is (fchanges/library-effect? {:type :patch-file-context :version fmg/version}))
    (t/is (not (fchanges/library-effect? {:type :patch-data :remove [:plugin-data]})))
    (t/is (not (fchanges/library-effect? (assoc color :section :pages-index))))
    (t/is (fchanges/library-effect? (assoc color :section :pages-index :op :replace)))
    (t/is (fchanges/library-effect? {:type :patch-data :sections {:pages-index :absent}}))))

(t/deftest autonomous-history-fallback-never-overrides-a-base-mismatch
  (do
    (let [[_ file] (create-file)
          before   (bfc/get-file th/*system* (:id file) :realize? true)
          after    (assoc-in before [:data :options :base-font-size] "17")]
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (frev/transition before (update after :vern inc) :derived/repair))))))

(t/deftest document-supplement-reports-only-effective-fields
  (let [file   {:revn 4 :version 8 :features #{"old"} :backend "db" :modified-at (ct/now)
                :data {:options {:components-v2 true}}}
        before (frev/document-fields file)
        after  (assoc file :revn 5 :version 9 :features #{"new"} :storage-object-id (uuid/next))]
    (t/is (= {:set {:revn 5 :version 9 :features #{"new"} :backend "storage"}}
             (frev/document-attrs before after {:storage-object-id (uuid/next)})))
    (t/is (= {:set {:revn 5}}
             (frev/document-attrs before (assoc file :revn 5) nil)))))

(t/deftest save-replays-from-the-stored-id-and-features
  (let [[profile file] (create-file)
        file-id        (:id file)
        where          {:file-id file-id :id file-id}
        data           (-> (th/db-get :file-data where) :data blob/decode)
        wrong-id       (uuid/next)
        read-base      #(bfc/get-file th/*system* file-id :migrate? false :realize? true)
        edit           (add-page-commit (uuid/next) "normalized")]
    (th/db-update! :file-data {:data (blob/encode (assoc data :id wrong-id))} where)
    (th/db-exec! ["UPDATE file SET features = array_remove(features, 'fdata/pointer-map') WHERE id = ?" file-id])
    (let [before  (read-base)
          no-diff (fn [& _] (throw (ex-info "unexpected file diff" {})))
          out     (with-redefs [replay/derive-resolved no-diff replay/derive-changes no-diff]
                    (update-file :update-file-v2 (:id profile) file-id {:commits [edit]}))
          after   (read-base)
          applied (reduce replay/apply-revision before
                          (map #(get-payload (revision-row file-id %)) [1 2]))]
      (t/is (= wrong-id (get-in before [:data :id])))
      (t/is (= file-id (get-in after [:data :id])))
      (t/is (not= (:features before) (:features after)))
      (t/is (= 2 (-> out :result :written peek :revn)))
      (doseq [key [:data :features :migrations :version]]
        (t/is (= (get after key) (get applied key)))))))

(t/deftest save-records-a-pending-migration-before-the-edit
  (let [[profile file] (create-file)
        file-id        (:id file)
        migration      "0031-migrate-stroke-width-token-attr"
        _              (th/db-delete! :file-migration {:file-id file-id :name migration})
        edit           (add-page-commit (uuid/next) "after migration")
        received-at    (ct/truncate (ct/now) :millis)
        out            (save-v2-at profile file received-at [edit])
        row            (revision-row file-id 1)
        saved          (revision-row file-id 2)
        main           (th/db-get :file-branch {:file-id file-id :id uuid/zero})]
    (t/is (th/success? out))
    (t/is (= {:revn 1 :written [{:id (:id saved) :revn 2 :kind :edit}]}
             (select-keys (:result out) [:revn :written])))
    (t/is (= {:revn 2 :vern (:vern file)} (select-keys main [:revn :vern])))
    (t/is (= [uuid/zero uuid/zero] (mapv :branch-id [row saved])))
    (t/is (replay/valid-resolved-projection? (blob/decode (:changes row))))
    (t/is (= [:derived/migration] (get-in (get-payload row) [:commits 0 :tags])))
    (t/is (not (contains? (get-in (get-payload row) [:commits 0]) :received-at)))
    (t/is (= [(dissoc (stored-commit edit received-at) :redo-changes)]
             (:source-commits (get-payload saved))))))

(t/deftest stores-the-original-bases-and-commit-metadata-without-an-inverse
  (let [[profile file] (create-file)
        _              (update-file :update-file-v2 (:id profile) (:id file)
                                    {:commits [(add-page-commit (uuid/next) "initial")]})
        commit-1       (assoc (add-page-commit (uuid/next) "one")
                              :undo-group (uuid/next) :tags rc/editor-tags)
        ;; The string is coerced as usual for RPC integers; this base is
        ;; newer than the cursor but not newer than the locked file.
        commit-2       (assoc (add-page-commit (uuid/next) "two") :base-revn "1")
        base           (bfc/get-file th/*system* (:id file) :realize? true)
        received-at    (ct/truncate (ct/now) :millis)
        out            (save-v2-at profile file received-at [commit-1 commit-2])
        revision       (revision-row (:id file) 2)
        payload        (payload-row (:id file) (:id revision))]

    (t/is (nil? (:error out)))
    (t/is (= uuid/zero (:branch-id revision)))
    (t/is (some? payload))

    (t/testing "the payload shares the id of the revision and carries no date"
      (t/is (= (:id revision) (:id payload)))
      (t/is (nil? (:deleted-at revision)))
      (t/is (nil? (:deleted-at payload))))

    (t/is (= (mapv #(dissoc (stored-commit % received-at) :redo-changes)
                   [commit-1 (assoc commit-2 :base-revn 1)])
             (:source-commits (blob/decode (:data payload)))))
    (assert-effect base (bfc/get-file th/*system* (:id file) :realize? true) revision)))

(t/deftest migrating-save-rolls-back-both-steps-when-the-edit-write-fails
  (let [[profile file] (create-file)
        file-id        (:id file)
        marker         {:file-id file-id :name "0031-migrate-stroke-width-token-attr"}
        _              (th/db-delete! :file-migration marker)
        before         (get-save-state file)
        events         (atom [])
        insert         frev/insert-revision
        out            (with-redefs [mbus/pub! (fn [_ & args] (swap! events conj args))
                                     frev/insert-revision
                                     (fn [cfg row]
                                       (let [result (insert cfg row)]
                                         (when (= 2 (:revn row))
                                           (throw (ex-info "edit failed" {:code :edit-failed})))
                                         result))]
                         (binding [cf/flags (conj cf/flags :auto-file-snapshot)]
                           (update-file :update-file-v2 (:id profile) file-id
                                        {:commits [(add-page-commit (uuid/next) "Page")]})))]
    (t/is (= :edit-failed (th/ex-code (:error out))))
    (t/is (empty? @events))
    (t/is (empty? (th/db-query :file-migration marker)))
    (t/is (= [[1 0] [2 0]] (sort (map (juxt :kind :revn) (th/db-query :file-change {:file-id file-id})))))
    (t/is (= before (get-save-state file)))
    (assert-no-revision file-id)))

(t/deftest a-no-op-keeps-all-file-rows-and-does-not-invalidate-the-cache
  (let [[profile file] (create-file)
        before   (get-save-state file)
        base     (bfc/get-file th/*system* (:id file) :migrate? false :realize? true)
        page-id  (first (get-in base [:data :pages]))
        name     (get-in base [:data :pages-index page-id :name])
        edit     (th/editor-commit [{:type :mod-page :id page-id :name "Temporary"}
                                    {:type :mod-page :id page-id :name name}])
        events   (atom [])
        out      (with-redefs [mbus/pub! (fn [_ & args] (swap! events conj args))]
                   (with-redefs-fn
                     {#'files-update/invalidate-caches! (fn [& _] (throw (ex-info "cache invalidated" {})))}
                     #(binding [cf/flags (conj cf/flags :auto-file-snapshot :redis-cache)]
                        (save-v2-at profile file (ct/in-future {:hours 1}) [edit]))))]
    (t/is (= {:revn 0 :vern 0 :written [] :accepted-no-effect true :recovery {:mode :none}}
             (:result out)))
    (t/is (= before (get-save-state file)))
    (t/is (nil? (:pending before)))
    (t/is (empty? @events))))

(t/deftest a-context-only-migration-owns-the-write-and-ack-for-a-net-zero-edit
  (let [[profile file] (create-file)
        {:keys [id]} file
        marker         {:file-id id :name "0031-migrate-stroke-width-token-attr"}
        _              (th/db-delete! :file-migration marker)
        base           (bfc/get-file th/*system* id :migrate? false :realize? true)
        received-at    (ct/truncate (ct/in-future {:hours 1}) :millis)
        edit           (th/editor-commit [{:type :set-tokens-lib :tokens-lib nil}])
        events         (atom [])
        out            (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (swap! events conj message))]
                         (binding [cf/flags (conj cf/flags :auto-file-snapshot :file-catch-up)]
                           (save-v2-at profile file received-at [edit])))
        row            (revision-row id 1)
        after          (bfc/get-file th/*system* id :migrate? false :realize? true)
        branch         (th/db-get :file-branch {:file-id id :id uuid/zero})
        played         (replay/apply-revision base (get-payload row))]
    (t/is (= {:revn 1 :vern 0 :written [] :accepted-no-effect true
              :recovery {:mode :catch-up :since 0 :until 1 :required [(select-keys row [:id :revn])]}}
             (:result out)))
    (t/is (= 1 (:revn after) (:revn branch)))
    (t/is (= [0 0] ((juxt :replay-base-revn :replay-base-vern) branch)))
    (t/is (= [0 1] (mapv :revn (revision-rows id))))
    (t/is (= [0] (mapv :revn (th/db-query :file-change {:file-id id :kind fchanges/snapshot-kind}
                                          {::db/remove-deleted false}))))
    (t/is (= (:data base) (:data after) (:data played)))
    (t/is (= (vec (:migrations after)) (vec (:migrations played))))
    (t/is (= [:patch-file-context] (mapv :type (blob/decode (:changes row)))))
    (t/is (= [:system] (mapv :origin @events)))
    (t/is (= {:set {:revn 1 :migrations (vec (:migrations after)) :modified-at received-at}}
             (:document-attrs (first @events))))
    (t/is (= received-at (:modified-at after) (:modified-at (:pending (get-save-state file)))))))

(t/deftest a-failed-migration-only-save-rolls-back-its-whole-write
  (let [[profile file] (create-file)
        id             (:id file)
        marker         {:file-id id :name "0031-migrate-stroke-width-token-attr"}
        _              (th/db-delete! :file-migration marker)
        before         (get-save-state file)
        events         (atom [])
        record         bfc/record-transition
        edit           (th/editor-commit [{:type :set-tokens-lib :tokens-lib nil}])
        out            (with-redefs [mbus/pub! (fn [_ & args] (swap! events conj args))
                                     bfc/record-transition
                                     (fn [cfg step file written]
                                       (record cfg step file written)
                                       (t/is (empty? @events))
                                       (throw (ex-info "migration registration failed" {:code :migration-failed})))]
                         (binding [cf/flags (conj cf/flags :auto-file-snapshot)]
                           (save-v2-at profile file (ct/in-future {:hours 1}) [edit])))]
    (t/is (= :migration-failed (th/ex-code (:error out))))
    (t/is (= before (get-save-state file)))
    (t/is (empty? @events))))

(t/deftest stores-only-the-accepted-prefix-in-a-partial-save
  (let [[profile file] (create-file)
        file-id        (:id file)
        page-id        (first (get-in file [:data :pages]))
        shape-a        (uuid/next)
        shape-b        (uuid/next)
        commit-1       (assoc (th/editor-commit [(th/add-rect-change page-id shape-a)
                                                 (th/add-rect-change page-id shape-b)])
                              :tags [:derived/reflow] :undo-group (uuid/next))
        commit-2       (add-page-commit (uuid/next) "accepted page")
        commit-3       (th/editor-commit [(set-parent page-id shape-a (uuid/next))])
        ;; The same id on both sides of the cut must not affect the selection.
        commit-4       (assoc (add-page-commit (uuid/next) "rejected page")
                              :commit-id (:commit-id commit-1))
        before         (bfc/get-file th/*system* file-id :realize? true)
        received-at    (ct/truncate (ct/now) :millis)
        out            (save-v2-at profile file received-at [commit-1 commit-2 commit-3 commit-4])
        rejected       (-> out :result :rejected)
        revision       (revision-row file-id 1)
        payload        (get-payload revision)
        projection     (blob/decode (:changes revision))]
    (t/is (th/success? out))
    (t/is (= [(:commit-id commit-3) (:commit-id commit-4)] (:commit-ids rejected)))
    (t/is (= :referential-integrity (get-in rejected [:error :code])))
    (t/is (= #{:commits :source-commits} (set (keys payload))))
    (t/is (= (mapv #(dissoc (stored-commit % received-at) :redo-changes) [commit-1 commit-2])
             (:source-commits payload)))
    (t/is (= [projection] (mapv :redo-changes (:commits payload))))
    (t/is (replay/valid-resolved-projection? projection))
    (t/is (= {:id (:id revision) :revn 1 :position :replace-edit :changes projection}
             (get-in out [:result :repair])))
    (t/is (= (:data (bfc/get-file th/*system* file-id :realize? true))
             (:data (replay/apply-revision before payload))))
    (t/is (every? #(not= (:id revision) (:commit-id %)) [commit-1 commit-2]))))

(t/deftest stores-all-commits-when-a-later-commit-corrects-an-earlier-one
  (let [[profile file] (create-file)
        file-id        (:id file)
        page-id        (first (get-in file [:data :pages]))
        shape-id       (uuid/next)
        base           (bfc/get-file th/*system* file-id :realize? true)
        commit-1       (th/editor-commit [(th/add-rect-change page-id shape-id)
                                          (set-parent page-id shape-id (uuid/next))])
        commit-2       (th/editor-commit [(set-parent page-id shape-id uuid/zero)])
        received-at    (ct/truncate (ct/now) :millis)
        out            (save-v2-at profile file received-at [commit-1 commit-2])
        revision       (revision-row file-id 1)]
    (t/is (th/success? out))
    (t/is (nil? (get-in out [:result :rejected])))
    (t/is (= (mapv #(dissoc (stored-commit % received-at) :redo-changes) [commit-1 commit-2])
             (:source-commits (get-payload revision))))
    (assert-effect base (bfc/get-file th/*system* file-id :realize? true) revision)))

(t/deftest two-commits-share-the-reception-time-and-replay-from-the-automatic-snapshot
  (let [[profile file] (create-file)
        file-id        (:id file)
        base-revn      20
        _              (th/db-update! :file {:revn base-revn} {:id file-id})
        received-at    (ct/truncate (ct/now) :millis)
        color-id       (uuid/next)
        style-id       (uuid/next)
        color          {:id color-id :color "#123456" :name "Brand" :modified-at (ct/inst 1000)}
        style          (assoc (typography/make-typography {:id style-id}) :modified-at (ct/inst 1000))
        first-edit     (th/editor-commit [{:type :add-color :color color}] base-revn)
        second-edit    (th/editor-commit [{:type :add-typography :typography style}] base-revn)
        out            (binding [cf/flags (conj cf/flags :auto-file-snapshot)
                                 ct/*clock* (ct/fixed-clock received-at)]
                         (update-file :update-file-v2 (:id profile) file-id
                                      {:revn base-revn :commits [first-edit second-edit]}))
        revision       (revision-row file-id (inc base-revn))
        payload        (get-payload revision)
        snapshot-row   (th/db-get :file-change {:file-id file-id :revn base-revn :kind fchanges/snapshot-kind}
                                  {::db/remove-deleted false})
        snapshot       (->> (fsnap/get-snapshot th/*system* file-id (:id snapshot-row))
                            (fdata/realize th/*system*))
        base           (assoc snapshot :id file-id :vern 0)
        saved          (bfc/get-file th/*system* file-id :realize? true)
        dates          (fn [file]
                         [(get-in file [:data :colors color-id :modified-at])
                          (get-in file [:data :typographies style-id :modified-at])])]
    (t/is (th/success? out))
    (t/is (= base-revn (:revn snapshot)))
    (t/is (= [nil nil] (dates snapshot)))
    (t/is (= (mapv #(dissoc (stored-commit % received-at) :redo-changes) [first-edit second-edit])
             (:source-commits payload)))
    (t/is (= [received-at received-at] (dates saved)))
    (binding [ct/*clock* (ct/fixed-clock (ct/plus received-at 1000))]
      (let [canonical (replay/apply-revision base payload)]
        (t/is (= [received-at received-at] (dates canonical)))
        (t/is (patches/same-data? (:data saved) (:data canonical)))))))

(t/deftest a-partial-save-stamps-its-accepted-commit-before-the-file-lock
  (let [[profile file] (create-file)
        file-id        (:id file)
        page-id        (first (get-in file [:data :pages]))
        shape-id       (uuid/next)
        color-id       (uuid/next)
        token-set-id   (uuid/next)
        receipt        (.plusNanos ^java.time.Instant (ct/truncate (ct/now) :millis) 123456)
        received-at    (ct/truncate receipt :millis)
        after-lock     (ct/plus received-at 1000)
        wall-clock     (atom receipt)
        accepted       (th/editor-commit [(th/add-rect-change page-id shape-id)
                                          {:type :add-color :color {:id color-id :name "Accepted" :color "#112233"}}
                                          {:type :set-token-set :id token-set-id :attrs {:id token-set-id :name "Brand"}}])
        rejected       (th/editor-commit [(set-parent page-id shape-id (uuid/next))])
        lock           db/xact-lock!
        base           (bfc/get-file th/*system* file-id :realize? true)
        out            (with-redefs [ct/now (fn [] @wall-clock)
                                     db/xact-lock! (fn [conn id]
                                                     (let [result (lock conn id)]
                                                       (when (= file-id id)
                                                         (reset! wall-clock (.plusNanos ^java.time.Instant after-lock 654321)))
                                                       result))]
                         (update-file :update-file-v2 (:id profile) file-id {:commits [accepted rejected]}))
        revision       (revision-row file-id 1)
        payload        (get-payload revision)
        saved          (bfc/get-file th/*system* file-id :realize? true)
        read-file      (th/command-raw! {::th/type :get-file ::rpc/profile-id (:id profile) :id file-id})]
    (t/is (th/success? out))
    (t/is (= [(:commit-id rejected)] (get-in out [:result :rejected :commit-ids])))
    (t/is (= [(dissoc (stored-commit accepted received-at) :redo-changes)] (:source-commits payload)))
    (t/is (= after-lock (get-in saved [:data :colors color-id :modified-at])))
    (t/is (= received-at (-> (get-in saved [:data :tokens-lib])
                             (tokens/get-set token-set-id)
                             (tokens/get-modified-at))))
    (t/is (= after-lock (:created-at revision) (:modified-at saved) (:modified-at read-file)))
    (binding [ct/*clock* (ct/fixed-clock (ct/plus after-lock 1000))]
      (t/is (patches/same-data? (:data saved) (:data (replay/apply-revision base payload)))))))

(defn- library-resource-example
  [kind {:keys [id data]} asset-id shape-id]
  (let [page-id (first (:pages data))
        shape   {:id shape-id}]
    (case kind
      :color
      (let [color {:id asset-id :name "Ink" :color "#111111"}]
        {:create [{:type :add-color :color color}]
         :edit {:type :mod-color :color (assoc color :color "#222222")}
         :section :colors
         :ref-shape (assoc shape :type :rect :fills [{:fill-color "#111111" :fill-opacity 1
                                                      :fill-color-ref-id asset-id :fill-color-ref-file id}])})

      :typography
      (let [style (typography/make-typography {:id asset-id})]
        {:create [{:type :add-typography :typography style}]
         :edit {:type :mod-typography :typography (update style :name str " Updated")}
         :section :typographies
         :ref-shape (assoc shape :type :text :content {:text "Text" :typography-ref-id asset-id
                                                       :typography-ref-file id})})

      :component
      (let [main-id (uuid/next)
            main    (cts/setup-shape {:id main-id :name "Main" :type :frame
                                      :frame-id uuid/zero :parent-id uuid/zero :main-instance true
                                      :component-root true :component-id asset-id :component-file id})
            child   (-> (th/add-rect-change page-id shape-id)
                        (assoc :parent-id main-id :frame-id main-id)
                        (update :obj assoc :parent-id main-id :frame-id main-id))]
        {:create [{:type :add-obj :id main-id :page-id page-id :parent-id uuid/zero :frame-id uuid/zero :obj main}
                  child
                  {:type :add-component :id asset-id :name "Main" :path ""
                   :main-instance-id main-id :main-instance-page page-id}]
         :edit {:type :mod-obj :page-id page-id :id shape-id
                :operations [{:type :set :attr :opacity :val 0.5}]}
         :section :components
         :ref-shape (assoc shape :type :frame :component-id asset-id :component-file id)}))))

(defn- check-resource-clock-after-lock
  [kind]
  (let [[profile file] (create-file :is-shared true)
        file-id     (:id file)
        asset-id    (uuid/next)
        shape-id    (uuid/next)
        page-id     (uuid/next)
        initial     (ct/truncate (ct/now) :millis)
        receipt     (ct/plus initial 1000)
        synced-at   (ct/plus receipt 1000)
        effective   (ct/plus synced-at 1000)
        wall-clock  (atom receipt)
        lock        db/xact-lock!
        {:keys [create edit section ref-shape]} (library-resource-example kind file asset-id shape-id)
        seeded      (save-v2-at profile file initial [(th/editor-commit create)])
        base        (bfc/get-file th/*system* file-id :realize? true)
        consumer    {:id (uuid/next) :pages [page-id]
                     :pages-index {page-id {:id page-id :objects {shape-id ref-shape}}}}
        changed     (with-redefs [ct/now (fn [] @wall-clock)
                                  db/xact-lock! (fn [conn id]
                                                  (let [result (lock conn id)]
                                                    (when (= file-id id)
                                                      (reset! wall-clock effective))
                                                    result))]
                      (update-file :update-file-v2 (:id profile) file-id
                                   {:revn 1 :commits [(th/editor-commit [edit] 1)]}))
        current     (bfc/get-file th/*system* file-id :realize? true)
        payload     (get-payload (revision-row file-id 2))
        date-path   [:data section asset-id :modified-at]
        ;; The editor compares dates as epoch milliseconds via JS coercion.
        needs-sync  #(ctf/used-assets-changed-since consumer (update-in % date-path inst-ms)
                                                    (inst-ms synced-at))]
    (t/is (th/success? seeded))
    (t/is (= 2 (-> changed :result :written peek :revn)))
    (t/is (empty? (needs-sync base)))
    (t/is (ct/is-after? (:modified-at current) synced-at))
    (t/is (= [{:asset-type kind :asset-id asset-id}]
             (mapv #(select-keys % [:asset-type :asset-id])
                   (needs-sync current))))
    (t/is (= receipt (get-in payload [:source-commits 0 :received-at])))
    (t/is (= effective (get-in current date-path)))
    (binding [ct/*clock* (ct/fixed-clock (ct/plus effective 1000))]
      (t/is (patches/same-data? (:data current) (:data (replay/apply-revision base payload)))))))

(t/deftest a-library-color-edited-after-lock-wait-needs-sync
  (check-resource-clock-after-lock :color))

(t/deftest a-library-typography-edited-after-lock-wait-needs-sync
  (check-resource-clock-after-lock :typography))

(t/deftest a-library-component-touched-after-lock-wait-needs-sync
  (check-resource-clock-after-lock :component))

(t/deftest writes-no-revision-when-the-first-commit-is-rejected
  (let [[profile file] (create-file)
        file-id        (:id file)
        page-id        (first (get-in file [:data :pages]))
        shape-id       (uuid/next)
        commit-1       (th/editor-commit [(th/add-rect-change page-id shape-id)
                                          (set-parent page-id shape-id (uuid/next))])
        commit-2       (add-page-commit (uuid/next) "rejected page")
        messages       (atom [])
        out            (with-redefs [mbus/pub! (fn [_ & {:keys [message]}]
                                                 (swap! messages conj message))]
                         (update-file :update-file-v2 (:id profile) file-id
                                      {:commits [commit-1 commit-2]}))
        rejected       (-> out :result :rejected)]
    (t/is (th/success? out))
    (t/is (= [(:commit-id commit-1) (:commit-id commit-2)] (:commit-ids rejected)))
    (t/is (not (contains? (:result out) :accepted-no-effect)))
    (t/is (= :referential-integrity (get-in rejected [:error :code])))
    (t/is (empty? @messages))
    (assert-no-revision file-id)))

(t/deftest rejected-edit-does-not-commit-its-pending-migration
  (let [[profile file] (create-file)
        file-id        (:id file)
        page-id        (first (get-in file [:data :pages]))
        shape-id       (uuid/next)
        marker         {:file-id file-id :name "0031-migrate-stroke-width-token-attr"}
        edit           (th/editor-commit [(th/add-rect-change page-id shape-id)
                                          (set-parent page-id shape-id (uuid/next))])]
    (th/db-delete! :file-migration marker)
    (let [out (update-file :update-file-v2 (:id profile) file-id {:commits [edit]})]
      (t/is (th/success? out))
      (t/is (= [] (get-in out [:result :written])))
      (t/is (= 0 (get-in out [:result :revn])))
      (t/is (not (contains? (:result out) :repair)))
      (t/is (empty? (th/db-query :file-migration marker)))
      (assert-no-revision file-id))))
