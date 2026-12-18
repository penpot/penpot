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
   [app.msgbus :as mbus]
   [app.rpc :as-alias rpc]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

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

(defn- legacy-group
  [{:keys [commit-id changes]}]
  {:commit-id commit-id :changes changes :hint-origin :workspace/rename})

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
  "The unlabeled rows are revisions, not snapshots."
  [file-id]
  (->> (th/db-query :file-change {:file-id file-id} {::db/remove-deleted false})
       (filter #(nil? (:label %)))))

(defn- revision-row
  [file-id revn]
  (->> (revision-rows file-id)
       (filter #(= revn (:revn %)))
       (first)))

(defn- payload-row
  [file-id revision-id]
  (th/db-get :file-data
             {:file-id file-id :id revision-id :type "revision"}
             {::db/remove-deleted false}))

(defn- get-payload
  [row]
  (blob/decode (:data (payload-row (:file-id row) (:id row)))))

(defn- assert-projection
  [row expected-redo]
  (let [projected (into [] (mapcat :redo-changes) (:commits (get-payload row)))]
    (t/is (= expected-redo projected (blob/decode (:changes row))))
    (t/is (= (vec (blob/encode expected-redo)) (vec (:changes row))))))

(defn- create-file
  [& {:as opts}]
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 (merge {:profile-id (:id profile)
                                           :project-id (:default-project-id profile)} opts))]
    [profile file]))

(defn- assert-no-revision
  [file-id]
  (t/is (empty? (revision-rows file-id)))
  (t/is (empty? (th/db-query :file-data {:file-id file-id :type "revision"}
                             {::db/remove-deleted false})))
  (t/is (= 0 (:revn (th/db-get :file {:id file-id})))))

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
        after    (-> before (update :revn inc) (assoc-in [:data :pages-index page-id :name] "Changed"))
        resolve  #(frev/resolve-edit {:revn (:revn after)} before %)]
    (t/is (= 0 (:replay-vern (resolve after))))
    (t/is (nil? (:replay-vern (resolve (update after :vern inc)))))
    (t/is (nil? (:replay-vern (resolve (assoc after :id (uuid/next))))))
    (t/is (nil? (:replay-vern (resolve (update after :revn inc)))))))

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

(t/deftest library-projections-distinguish-asset-fields-from-private-data
  (let [color {:type :patch-entry :section :colors :id (uuid/next) :op :modify :set {:name "Brand"}}
        shape {:type :patch-entry :component-id (uuid/next) :id (uuid/next) :op :modify
               :tokens {:set {:fill "Paint"}}}]
    (t/is (fchanges/library-safe? color))
    (t/is (fchanges/library-safe? shape))
    (t/is (not (fchanges/library-safe? (assoc color :section :pages-index))))
    (t/is (not (fchanges/library-safe? (assoc color :remove [:plugin-data]))))
    (t/is (not (fchanges/library-safe? (assoc color :op :create :value {:plugin-data {:private {}}}))))
    (t/is (not (fchanges/library-safe? (assoc (dissoc shape :component-id) :page-id (uuid/next)))))
    (t/is (not (fchanges/library-safe? (assoc shape :set {:plugin-data {:private {}}}))))
    (t/is (not (fchanges/library-safe? {:type :patch-file-context :version fmg/version})))
    (t/is (not (fchanges/library-safe? {:type :patch-data :set {:options {:secret "Private"}}})))
    (t/is (not (fchanges/library-safe? {:type :patch-data :set {:tokens-lib {:secret "Private"}}})))
    (t/is (not (fchanges/library-effect? {:type :patch-data :remove [:plugin-data]})))
    (t/is (not (fchanges/library-effect? (assoc color :section :pages-index))))
    (t/is (fchanges/library-effect? (assoc color :section :pages-index :op :replace)))
    (t/is (fchanges/library-effect? {:type :patch-data :sections {:pages-index :absent}}))
    (t/is (not (fchanges/library-safe? {:type :patch-data :sections {:pages-index :absent}})))))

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
      (t/is (= 2 (get-in out [:result :saved-revn])))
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
        saved          (revision-row file-id 2)]
    (t/is (th/success? out))
    (t/is (= {:revn 1 :saved-revn 2 :written [{:id (:id saved) :revn 2 :kind :edit}]}
             (select-keys (:result out) [:revn :saved-revn :written])))
    (t/is (replay/valid-resolved-projection? (blob/decode (:changes row))))
    (t/is (= [:derived/migration] (get-in (get-payload row) [:commits 0 :tags])))
    (t/is (not (contains? (get-in (get-payload row) [:commits 0]) :received-at)))
    (t/is (= [(stored-commit edit received-at)] (:commits (get-payload saved))))
    (let [legacy (update-file :update-file (:id profile) file-id {:changes []})]
      (t/is (= [] (get-in legacy [:result :lagged])))
      (t/is (true? (get-in legacy [:result :reload]))))))

(t/deftest stores-the-original-bases-and-commit-metadata-without-an-inverse
  (let [[profile file] (create-file)
        _              (update-file :update-file (:id profile) (:id file) {:changes []})
        commit-1       (assoc (add-page-commit (uuid/next) "one")
                              :undo-group (uuid/next) :tags rc/editor-tags)
        ;; The string is coerced as usual for RPC integers; this base is
        ;; newer than the cursor but not newer than the locked file.
        commit-2       (assoc (add-page-commit (uuid/next) "two") :base-revn "1")
        received-at    (ct/truncate (ct/now) :millis)
        out            (save-v2-at profile file received-at [commit-1 commit-2])
        revision       (revision-row (:id file) 2)
        payload        (payload-row (:id file) (:id revision))
        redo           (into (:changes commit-1) (:changes commit-2))]

    (t/is (nil? (:error out)))
    (t/is (some? revision))
    (t/is (some? payload))

    (t/testing "the payload shares the id of the revision and carries no date"
      (t/is (= (:id revision) (:id payload)))
      (t/is (nil? (:deleted-at revision)))
      (t/is (nil? (:deleted-at payload))))

    (t/is (= {:commits (mapv #(stored-commit % received-at) [commit-1 (assoc commit-2 :base-revn 1)])}
             (blob/decode (:data payload))))
    (assert-projection revision redo)))

(t/deftest migrating-save-rolls-back-both-steps-when-the-edit-write-fails
  (let [[profile file] (create-file)
        file-id        (:id file)
        marker         {:file-id file-id :name "0031-migrate-stroke-width-token-attr"}
        _              (th/db-delete! :file-migration marker)
        events         (atom [])
        insert         frev/insert-revision
        out            (with-redefs [mbus/pub! (fn [_ & args] (swap! events conj args))
                                     frev/insert-revision
                                     (fn [cfg row]
                                       (let [result (insert cfg row)]
                                         (when (= 2 (:revn row))
                                           (throw (ex-info "edit failed" {:code :edit-failed})))
                                         result))]
                         (update-file :update-file-v2 (:id profile) file-id
                                      {:commits [(add-page-commit (uuid/next) "Page")]}))]
    (t/is (= :edit-failed (th/ex-code (:error out))))
    (t/is (empty? @events))
    (t/is (empty? (th/db-query :file-migration marker)))
    (t/is (empty? (th/db-query :file-change {:file-id file-id})))
    (assert-no-revision file-id)))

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
    (t/is (= (:commit-id commit-3) (:failed-commit-id rejected)))
    (t/is (= :referential-integrity (get-in rejected [:error :code])))
    (t/is (= #{:commits :source-commits} (set (keys payload))))
    (t/is (= (mapv #(dissoc (stored-commit % received-at) :redo-changes) [commit-1 commit-2])
             (:source-commits payload)))
    (t/is (= [projection] (mapv :redo-changes (:commits payload))))
    (t/is (replay/valid-resolved-projection? projection))
    (t/is (= {:id (:id revision) :revn 1 :vern 0 :changes projection}
             (get-in out [:result :effective-row])))
    (t/is (= (:data (bfc/get-file th/*system* file-id :realize? true))
             (:data (replay/apply-revision before payload))))
    (t/is (every? #(not= (:id revision) (:commit-id %)) [commit-1 commit-2]))))

(t/deftest stores-all-commits-when-a-later-commit-corrects-an-earlier-one
  (let [[profile file] (create-file)
        file-id        (:id file)
        page-id        (first (get-in file [:data :pages]))
        shape-id       (uuid/next)
        commit-1       (th/editor-commit [(th/add-rect-change page-id shape-id)
                                          (set-parent page-id shape-id (uuid/next))])
        commit-2       (th/editor-commit [(set-parent page-id shape-id uuid/zero)])
        received-at    (ct/truncate (ct/now) :millis)
        out            (save-v2-at profile file received-at [commit-1 commit-2])
        revision       (revision-row file-id 1)]
    (t/is (th/success? out))
    (t/is (nil? (get-in out [:result :rejected])))
    (t/is (= {:commits (mapv #(stored-commit % received-at) [commit-1 commit-2])} (get-payload revision)))
    (assert-projection revision (into (:changes commit-1) (:changes commit-2)))))

(t/deftest two-commits-share-the-reception-time-and-replay-from-the-automatic-snapshot
  (let [[profile file] (create-file)
        file-id        (:id file)
        received-at    (ct/truncate (ct/now) :millis)
        color-id       (uuid/next)
        style-id       (uuid/next)
        color          {:id color-id :color "#123456" :name "Brand" :modified-at (ct/inst 1000)}
        style          (assoc (typography/make-typography {:id style-id}) :modified-at (ct/inst 1000))
        first-edit     (th/editor-commit [{:type :add-color :color color}])
        second-edit    (th/editor-commit [{:type :add-typography :typography style}])
        out            (binding [cf/flags (conj cf/flags :auto-file-snapshot)]
                         (save-v2-at profile file received-at [first-edit second-edit]))
        revision       (revision-row file-id 1)
        payload        (get-payload revision)
        snapshot-row   (th/db-get :file-change {:file-id file-id :revn 0 :kind fchanges/snapshot-kind}
                                  {::db/remove-deleted false})
        snapshot       (->> (fsnap/get-snapshot th/*system* file-id (:id snapshot-row))
                            (fdata/realize th/*system*))
        base           (assoc snapshot :id file-id :vern 0)
        saved          (bfc/get-file th/*system* file-id :realize? true)
        dates          (fn [file]
                         [(get-in file [:data :colors color-id :modified-at])
                          (get-in file [:data :typographies style-id :modified-at])])]
    (t/is (th/success? out))
    (t/is (= 0 (:revn snapshot)))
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
    (t/is (= 2 (get-in changed [:result :saved-revn])))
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
    (t/is (= (:commit-id commit-1) (:failed-commit-id rejected)))
    (t/is (= :referential-integrity (get-in rejected [:error :code])))
    (t/is (empty? @messages))
    (assert-no-revision file-id)))

(defn- assert-legacy-synthetic-commit
  [row redo]
  (let [payload (get-payload row)
        id      (-> payload :commits first :id)]
    (t/is (uuid? id))
    (t/is (not= (:id row) id))
    (t/is (= {:commits [(stored-commit {:commit-id id :changes redo})]} payload))
    (assert-projection row redo)
    id))

(t/deftest v1-flat-save-uses-one-synthetic-commit-without-an-inverse
  (let [[profile file] (create-file)
        page-id        (uuid/next)
        redo           [{:type :add-page :id page-id :name "page"}]
        out            (update-file :update-file (:id profile) (:id file)
                                    {:changes redo
                                     :undo-changes [{:type :del-page :id page-id}]})]
    (t/is (th/success? out))
    (assert-legacy-synthetic-commit (revision-row (:id file) 1) redo)))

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
      (t/is (nil? (get-in out [:result :saved-revn])))
      (t/is (not (contains? (:result out) :effective-row)))
      (t/is (empty? (th/db-query :file-migration marker)))
      (assert-no-revision file-id))))

(t/deftest v1-grouped-save-stores-the-ids-of-its-accepted-prefix
  (let [[profile file] (create-file)
        file-id        (:id file)
        page-id        (first (get-in file [:data :pages]))
        shape-id       (uuid/next)
        first-group    (legacy-group (th/editor-commit [(th/add-rect-change page-id shape-id)]))
        second-group   (legacy-group (add-page-commit (uuid/next) "second"))
        rejected-group (legacy-group (th/editor-commit [(set-parent page-id shape-id (uuid/next))]))
        out            (update-file :update-file (:id profile) file-id
                                    {:changes-with-metadata [first-group second-group rejected-group]})
        row            (revision-row file-id 1)
        redo           (into (:changes first-group) (:changes second-group))]
    (t/is (th/success? out))
    (t/is (= [(:commit-id rejected-group)] (get-in out [:result :rejected :commit-ids])))
    (t/is (true? (get-in out [:result :reload])))
    (t/is (= {:commits (mapv stored-commit [first-group second-group])} (get-payload row)))
    (t/is (= [] (get-in out [:result :lagged])))
    (assert-projection row redo)))

(t/deftest v1-groups-with-an-absent-id-use-one-synthetic-commit
  (let [[profile file] (create-file)
        file-id        (:id file)
        first-group    (legacy-group (add-page-commit (uuid/next) "first"))
        second-group   (dissoc (legacy-group (add-page-commit (uuid/next) "second")) :commit-id)
        out            (update-file :update-file (:id profile) file-id
                                    {:changes-with-metadata [first-group second-group]})
        redo           (into (:changes first-group) (:changes second-group))]
    (t/is (th/success? out))
    (t/is (not= (:commit-id first-group)
                (assert-legacy-synthetic-commit (revision-row file-id 1) redo)))))

(t/deftest v1-complete-empty-save-writes-one-synthetic-commit
  (let [[profile file] (create-file)
        file-id        (:id file)
        out            (update-file :update-file (:id profile) file-id {:changes []})]
    (t/is (th/success? out))
    (t/is (= [] (get-in out [:result :lagged])))
    (assert-legacy-synthetic-commit (revision-row file-id 1) [])))

(t/deftest v1-partial-save-with-no-accepted-redo-does-not-write
  (let [[profile file] (create-file)
        file-id        (:id file)
        page-id        (first (get-in file [:data :pages]))
        shape-id       (uuid/next)
        empty-group    (legacy-group (th/editor-commit []))
        rejected-group (legacy-group (th/editor-commit [(th/add-rect-change page-id shape-id)
                                                        (set-parent page-id shape-id (uuid/next))]))
        out            (update-file :update-file (:id profile) file-id
                                    {:changes-with-metadata [empty-group rejected-group]})]
    (t/is (th/success? out))
    (t/is (= [] (get-in out [:result :lagged])))
    (t/is (not (contains? (:result out) :reload)))
    (t/is (= [(:commit-id rejected-group)] (get-in out [:result :rejected :commit-ids])))
    (assert-no-revision file-id)))
