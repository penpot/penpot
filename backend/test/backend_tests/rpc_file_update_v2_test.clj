;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns backend-tests.rpc-file-update-v2-test
  "The `update-file-v2` request contract: one commit list where every commit
  carries forward changes and revision metadata, and the identity of the command
  it replaces (audit event name and limits)."
  (:require
   [app.binfile.common :as bfc]
   [app.common.exceptions :as ex]
   [app.common.features :as cfeat]
   [app.common.files.migrations :as fmg]
   [app.common.files.revision-commits :as rc]
   [app.common.files.revision-replay :as replay]
   [app.common.flags :as cflags]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.time :as ct]
   [app.common.types.component :as ctk]
   [app.common.types.container :as ctn]
   [app.common.types.file :as ctf]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.features.file-migrations :as fmigr]
   [app.features.file-revisions :as frev]
   [app.features.file-snapshots :as fsnap]
   [app.loggers.audit :as audit]
   [app.msgbus :as mbus]
   [app.rpc :as-alias rpc]
   [app.rpc.climit :as-alias climit]
   [app.rpc.commands.files-update :as files-update]
   [app.rpc.cond :as cond]
   [app.rpc.rlimit :as-alias rlimit]
   [app.storage :as sto]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(defn- with-validation
  [next]
  (with-redefs [cf/flags (conj cf/flags :file-validation :file-schema-validation)]
    (next)))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset with-validation)

(defn- create-file
  [& {:keys [is-shared] :or {is-shared false}}]
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared is-shared})]
    {:profile-id (:id profile)
     :file-id    (:id file)
     :team-id    (:default-team-id profile)
     :page-id    (-> file :data :pages first)}))

(defn- params
  [{:keys [profile-id file-id]} values]
  (merge {::th/type :update-file-v2
          ::rpc/profile-id profile-id
          :id file-id
          :session-id (uuid/next)
          :revn 0
          :vern 0
          :features cfeat/supported-features}
         values))

(defn- save
  [ctx values]
  (th/command! (params ctx values)))

(defn- break-parent
  "A change that leaves the shape pointing to a parent that does not exist."
  [page-id id]
  {:type :mod-obj
   :page-id page-id
   :id id
   :operations [{:type :set :attr :parent-id :val (uuid/next)}]})

(defn- get-file-changes
  [{:keys [file-id]}]
  (->> (th/db-query :file-change {:file-id file-id :kind fchanges/revision-kind} {:order-by [:revn]})
       (filter #(pos? (:revn %)))
       (mapv #(update % :changes (fn [changes] (some-> changes blob/decode))))))

(defn- get-revision-payload
  [file-id id]
  (-> (th/db-get :file-data {:file-id file-id :id id :type "revision"}) :data blob/decode))

(defn- mdata-of
  [type]
  (first (get-in th/*system* [:app.rpc/methods type])))

(defn- assert-no-save
  [{:keys [file-id] :as ctx}]
  (let [revisions (th/db-query :file-change {:file-id file-id :kind fchanges/revision-kind})
        payloads  (th/db-query :file-data {:file-id file-id :type "revision"})]
    (t/is (empty? (get-file-changes ctx)))
    (t/is (= [0] (mapv :revn revisions)))
    (t/is (= (mapv :id revisions) (mapv :id payloads)))
    (t/is (= 0 (:revn (th/db-get :file {:id file-id}))))))

(defn- assert-params-error
  [out]
  (t/is (= {:type :validation :code :params-validation}
           (select-keys (ex-data (:error out)) [:type :code]))))

(defn- request-with-invalid-commit
  [change-commit]
  (let [{:keys [page-id] :as ctx} (create-file)
        entry (th/editor-commit [{:type :mod-page :id page-id :name "rename"}])]
    (assert-params-error (save ctx {:commits [entry (change-commit entry)]}))
    (assert-no-save ctx)))

(defn- flow-commits
  [page-id]
  (let [board-id (uuid/next)
        add-flow (fn [destination]
                   (let [id (uuid/next)]
                     {:type :set-flow :page-id page-id :id id
                      :params {:id id :name "Flow" :starting-frame destination}}))]
    (mapv (comp th/editor-commit vector)
          [{:type :mod-page :id page-id :name "Renamed page"}
           (add-flow board-id)
           {:type :add-obj :page-id page-id :id board-id
            :parent-id uuid/zero :frame-id uuid/zero :components-v2 true
            :obj (cts/setup-shape {:id board-id :name "Board" :type :frame
                                   :frame-id uuid/zero :parent-id uuid/zero})}
           (add-flow (uuid/next))])))

(defn- assert-saved-flow-commits
  [{:keys [file-id] :as ctx} ack base commits]
  (let [[row :as rows] (get-file-changes ctx)
        payload      (get-revision-payload file-id (:id row))
        saved        (bfc/get-file th/*system* file-id :realize? true)]
    (t/is (= 1 (count rows)))
    (t/is (= 1 (:revn (th/db-get :file {:id file-id}))))
    (t/is (= [{:id (:id row) :revn 1 :kind :edit}] (:written ack)))
    (t/is (= (:data saved) (:data (replay/apply-revision base payload))))
    (t/is (= (:changes row) (get-in payload [:commits 0 :redo-changes])))
    (t/is (= (mapv :commit-id commits)
             (mapv :id (:source-commits payload))))))

(t/deftest complete-save-can-add-a-flow-before-its-board
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        commits (subvec (flow-commits page-id) 0 3)
        base    (bfc/get-file th/*system* file-id :realize? true)
        out     (save ctx {:commits commits})]
    (t/is (th/success? out))
    (t/is (nil? (get-in out [:result :rejected])))
    (assert-saved-flow-commits ctx (:result out) base commits)
    (let [{:keys [id params]} (-> commits second :changes first)
          page (get-in (bfc/get-file th/*system* file-id :realize? true) [:data :pages-index page-id])]
      (t/is (= params (get-in page [:flows id])))
      (t/is (= :frame (get-in page [:objects (:starting-frame params) :type]))))))

(t/deftest partial-save-can-miss-a-longer-valid-prefix
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        commits (flow-commits page-id)
        base    (bfc/get-file th/*system* file-id :realize? true)
        out     (save ctx {:commits commits})]
    (t/is (th/success? out))
    (t/is (= :invalid-flow-data (get-in out [:result :rejected :error :code])))
    (t/is (= (mapv :commit-id (subvec commits 1)) (get-in out [:result :rejected :commit-ids])))
    (assert-saved-flow-commits ctx (:result out) base (subvec commits 0 1))))

(t/deftest rejects-the-intermediate-v2-shape
  (request-with-invalid-commit #(select-keys % [:commit-id :changes])))

(t/deftest rejects-an-invalid-move-with-its-details
  (let [{:keys [page-id] :as ctx} (create-file)
        parent-id (uuid/next)
        shape-id  (uuid/next)
        commit    (th/editor-commit [{:type :mov-objects
                                      :page-id page-id
                                      :parent-id parent-id
                                      :shapes [shape-id]
                                      :index 0}])
        out       (save ctx {:commits [commit]})
        rejection (-> out :result :rejected)]
    (t/is (nil? (:error out)))
    (t/is (= [(:commit-id commit)] (:commit-ids rejection)))
    (t/is (= {:type :validation :code :invalid-move}
             (select-keys (:error rejection) [:type :code])))
    (t/is (= [{:code :invalid-move
               :hint "move cannot be applied"
               :page-id page-id
               :component-id nil
               :parent-id parent-id
               :shape-ids [shape-id]
               :reason :parent-not-found}]
             (get-in rejection [:error :details])))
    (assert-no-save ctx)))

(t/deftest validates-the-component-link-after-applying-a-partial-shape-edit
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        shape-id     (uuid/next)
        component-id (uuid/next)
        link         {:component-id component-id :component-file file-id}
        initial      [{:type :add-obj
                       :id shape-id
                       :page-id page-id
                       :frame-id uuid/zero
                       :parent-id uuid/zero
                       :obj (cts/setup-shape (assoc link :id shape-id
                                                    :type :frame :name "Component"
                                                    :frame-id uuid/zero :parent-id uuid/zero
                                                    :main-instance true :component-root true))}
                      {:type :add-component
                       :id component-id
                       :name "Component"
                       :path ""
                       :main-instance-id shape-id
                       :main-instance-page page-id}]
        saved        (save ctx {:commits [(th/editor-commit initial)]})
        modify       {:type :mod-obj :page-id page-id :id shape-id}]
    (t/is (= 1 (-> saved :result :written peek :revn)))
    ;; Check the shape schema without the separate referential check.
    (with-redefs [cf/flags (disj cf/flags :file-validation)]
      (let [edit (assoc modify :operations [{:type :set :attr :component-file :val nil}])
            out  (save ctx {:revn 1 :commits [(th/editor-commit [edit] 1)]})]
        (t/is (= :data-validation (get-in out [:result :rejected :error :code])))
        (t/is (= 1 (:revn (th/db-get :file {:id file-id}))))
        (t/is (= [1] (mapv :revn (get-file-changes ctx))))
        (t/is (= 2 (count (th/db-query :file-data {:file-id file-id :type "revision"}))))))
    (let [edit  (assoc modify :operations [{:type :set :attr :blocked :val true}])
          out   (save ctx {:revn 1 :commits [(th/editor-commit [edit] 1)]})
          file  (bfc/get-file th/*system* file-id :realize? true)
          shape (get-in file [:data :pages-index page-id :objects shape-id])]
      (t/is (= 2 (-> out :result :written peek :revn)))
      (t/is (true? (:blocked shape)))
      (t/is (= link (select-keys shape [:component-id :component-file]))))))

(defn- create-file-with-copy
  [missing-library-id?]
  (thi/reset-idmap!)
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        file (-> (bfc/get-file th/*system* file-id :realize? true)
                 (with-meta {:current-page-id page-id})
                 (tho/add-simple-component :icon :icon-main :icon-leaf)
                 (thc/instantiate-component :icon :icon-copy :children-labels [:copy-leaf])
                 ;; Seed legacy damage without using the RPC to admit it.
                 (cond-> missing-library-id? (ths/update-shape :icon-copy :component-file nil)))]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (fdata/with-tracked-pointers cfg
                    (bfc/update-file! cfg file))))
    ctx))

(defn- block-shape
  [page-id label]
  {:type :mod-obj
   :page-id page-id
   :id (thi/id label)
   :operations [{:type :set :attr :blocked :val true}]})

(t/deftest saves-edits-to-a-copy-head-and-its-descendant-with-a-proven-identity
  (let [{:keys [file-id page-id] :as ctx} (create-file-with-copy false)
        out     (save ctx {:commits [(th/editor-commit [(block-shape page-id :icon-copy)
                                                        (block-shape page-id :copy-leaf)])]})
        file    (bfc/get-file th/*system* file-id :realize? true)
        page    (get-in file [:data :pages-index page-id])
        objects (:objects page)
        head    (get objects (thi/id :icon-copy))
        leaf    (get objects (thi/id :copy-leaf))]
    (t/is (th/success? out))
    (t/is (= 1 (-> out :result :written peek :revn)))
    (t/is (true? (:blocked head)))
    (t/is (true? (:blocked leaf)))
    (t/is (ctk/instance-of? head file-id (thi/id :icon)))
    (t/is (not-any? #(contains? leaf %) [:component-id :component-file]))
    (t/is (= [head] (vec (ctn/get-parent-copy-heads objects leaf))))
    (t/is (= (thi/id :icon-leaf) (:id (ctf/find-content-ref-shape file page {} leaf))))))

(t/deftest default-flags-save-an-edit-to-a-legacy-copy-without-a-provable-library-id
  (let [{:keys [file-id page-id] :as ctx} (create-file-with-copy true)
        commits [(th/editor-commit [(block-shape page-id :copy-leaf)])]]
    (t/testing "enforced shape validation rejects the incomplete component identity"
      (with-redefs [cf/flags (conj (cflags/parse cflags/default) :file-schema-validation)]
        (let [out (save ctx {:commits commits})]
          (t/is (= :data-validation (get-in out [:result :rejected :error :code])))
          (assert-no-save ctx))))
    (t/testing "default flags accept an actual edit while preserving the incomplete link"
      (with-redefs [cf/flags (cflags/parse cflags/default)]
        (let [out     (save ctx {:commits commits})
              file    (bfc/get-file th/*system* file-id :realize? true)
              page    (get-in file [:data :pages-index page-id])
              objects (:objects page)
              head    (get objects (thi/id :icon-copy))
              leaf    (get objects (thi/id :copy-leaf))]
          (t/is (th/success? out))
          (t/is (nil? (get-in out [:result :rejected])))
          (t/is (= 1 (-> out :result :written peek :revn)))
          (t/is (true? (:blocked leaf)))
          (t/is (= (thi/id :icon-leaf) (:shape-ref leaf)))
          (t/is (= [head] (vec (ctn/get-parent-copy-heads objects leaf))))
          (t/is (= (thi/id :icon) (:component-id head)))
          (t/is (not (contains? head :component-file)))
          (t/is (nil? (ctf/find-content-ref-shape file page {} leaf))))))))

(t/deftest rejects-resolved-file-context-before-prefix-selection
  (request-with-invalid-commit #(assoc % :changes [{:type :patch-file-context :version 9}])))

(defn- token-change
  [page-id shape-id]
  {:type :mod-obj :page-id page-id :id shape-id
   :operations [{:type :patch-applied-tokens :set {:fill "brand.primary"}}]})

(t/deftest transit-request-cannot-skip-the-editor-boundary
  (let [{:keys [page-id] :as ctx} (create-file)
        id       (uuid/next)
        prefix   (th/editor-commit [(th/add-rect-change page-id id)])
        patch    {:type :patch-file-context :version 9}
        invalid  (assoc (token-change page-id id) :operations [patch])
        params   {:skip-validate true}
        messages (atom [])]
    (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (swap! messages conj message))]
      (assert-params-error (save ctx (assoc params :commits [prefix (th/editor-commit [invalid])])))
      (assert-params-error (save ctx (assoc params :commits [prefix (th/editor-commit [patch])])))
      (assert-params-error (save ctx (assoc params :commits [prefix] :source-commits [patch])))
      (let [out (save ctx {::th/type :update-file :skip-validate true
                           :changes-with-metadata [prefix {:changes [invalid]}]})]
        (t/is (th/ex-of-code? (:error out) :update-file-v2-required))))
    (t/is (empty? @messages))
    (assert-no-save ctx)))

(t/deftest update-file-v2-no-longer-accepts-a-version-announcement
  (let [{:keys [page-id] :as ctx} (create-file)
        rename  (th/editor-commit [{:type :mod-page :id page-id :name "Legacy"}])]
    (assert-params-error (save ctx {:changes-version 1 :commits [rename]}))
    (assert-no-save ctx)
    (t/is (= 1 (-> (save ctx {:commits [rename]}) :result :written peek :revn)))))

(t/deftest a-fresh-file-does-not-advertise-a-protocol-version
  (let [{:keys [profile-id file-id]} (create-file)
        params {::th/type :get-file ::rpc/profile-id profile-id :id file-id}
        json   (th/make-dummy-request :headers {"accept" "application/json"})]
    (binding [cond/*enabled* true
              cf/flags (disj cf/flags :file-catch-up)]
      (let [file  (th/command-raw! params)
            etag  (get-in (meta file) [:app.http/headers "etag"])
            match (th/command-raw! (assoc params ::cond/key etag))]
        (t/is (not (contains? file :changes-version)))
        (t/is (not (contains? file :storage-object-id)))
        (t/is (not (contains? (:metadata file) :catch-up-boundary)))
        (t/is (= {:yetti.response/status 304} (match nil)))
        (t/is (not (contains? (th/command-raw! (with-meta params {:app.http/request json}))
                              :changes-version)))))))

(t/deftest an-indivisible-mixed-effect-does-not-publish-a-partial-team-delta
  (do
    (let [{:keys [file-id page-id team-id] :as ctx} (create-file :is-shared true)
          id       (uuid/next)
          add      (th/editor-commit [(th/add-rect-change page-id id)])
          rename   {:type :mod-obj :page-id page-id :id id
                    :operations [{:type :set :attr :name :val "Shared"}]}
          changes  [{:type :mod-page :id page-id :name "Private"} rename]
          messages (atom {})]
      (t/is (= 1 (-> (save ctx {:commits [add]}) :result :written peek :revn)))
      (let [base    (bfc/get-file th/*system* file-id :realize? true)
            out     (with-redefs [mbus/pub! (fn [_ & {:keys [topic message]}]
                                              (swap! messages assoc topic message))]
                      (save ctx {:revn 1 :commits [(th/editor-commit changes 1)]}))
            row-id  (get-in out [:result :written 0 :id])
            file    (@messages file-id)
            library (@messages team-id)
            payload (get-revision-payload file-id row-id)]
        (t/is (uuid? row-id))
        (t/is (= [row-id] (:revision-ids file)))
        (t/is (= 2 (:revn file) (:revn library)))
        (t/is (= [:file-change true (get-in payload [:commits 0 :redo-changes])]
                 ((juxt :type :library-change :changes) file)))
        (t/is (= (:data (bfc/get-file th/*system* file-id :realize? true))
                 (:data (replay/apply-revision base payload))))
        (t/is (= {:type :library-revision :file-id file-id :session-id (:session-id file)
                  :vern 0 :revn 2}
                 library))))))

(t/deftest a-token-patch-publishes-the-exact-effect-not-the-submitted-operation
  (let [{:keys [page-id profile-id file-id] :as ctx} (create-file)
        base     (bfc/get-file th/*system* file-id :realize? true)
        id       (uuid/next)
        changes  [(th/add-rect-change page-id id) (token-change page-id id)]
        request  {:commits [(th/editor-commit changes)]}
        next     {:commits [(th/editor-commit [{:type :mod-page :id page-id :name "Next"}])]}
        messages (atom [])]
    (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (swap! messages conj message))]
      (let [out  (th/command! (with-meta (params ctx request)
                                {:app.http/request (th/make-dummy-request :headers {"accept" "application/json"})}))
            row  (first (get-file-changes ctx))
            data (th/db-get :file-data {:file-id file-id :id (:id row)})
            payload (blob/decode (:data data))
            file (fdata/realize th/*system*
                                (th/command-raw! {::th/type :get-file ::rpc/profile-id profile-id :id file-id}))]
        (t/is (= 1 (-> out :result :written peek :revn)))
        (t/is (= {:fill "brand.primary"} (get-in file [:data :pages-index page-id :objects id :applied-tokens])))
        (t/is (= (:changes row) (get-in payload [:commits 0 :redo-changes]) (:changes (first @messages))))
        (t/is (= (:data file) (:data (replay/apply-revision base payload))))
        (t/is (not (contains? (first @messages) :changes-version)))
        (t/is (= {:replay-vern 0} (db/decode-json-pgobject (:metadata data))))
        (t/is (= [1]
                 (mapv :revn (get-in (th/command! (with-meta (params ctx next)
                                                    {:app.http/request (th/make-dummy-request :headers {"accept" "application/json"})}))
                                     [:result :recovery :required]))))
        (t/is (= [1 2] (mapv :revn (get-in (save ctx next)
                                           [:result :recovery :required]))))))))

(t/deftest open-editor-values-are-not-instructions
  (let [{:keys [page-id file-id] :as ctx} (create-file)
        id       (uuid/next)
        patch    {:type :patch-file-context :version 10}
        changes  [(th/add-rect-change page-id id)
                  {:type :mod-obj :page-id page-id :id id :historical-key patch
                   :operations [{:type :set :attr :custom-value :val patch}
                                {:type :assign :value {:custom-data patch}}]}
                  {:type :set-plugin-data :object-type :file :namespace :plugin
                   :key "test" :value "{\"type\":\"patch-file-context\"}"}]
        out      (save ctx {:commits [(th/editor-commit changes)]})
        data     (:data (bfc/get-file th/*system* file-id :realize? true))
        shape    (get-in data [:pages-index page-id :objects id])]
    (t/is (= 1 (-> out :result :written peek :revn)))
    (t/is (= patch (:custom-value shape) (:custom-data shape)))
    (t/is (= "{\"type\":\"patch-file-context\"}" (get-in data [:plugin-data :plugin "test"])))))

(t/deftest requires-base-revn
  (request-with-invalid-commit #(dissoc % :base-revn)))

(t/deftest rejects-a-client-supplied-reception-time
  (request-with-invalid-commit #(assoc % :received-at (ct/inst 1000))))

(t/deftest rejects-a-negative-base-revn
  (request-with-invalid-commit #(assoc % :base-revn -1)))

(t/deftest rejects-a-fractional-base-revn
  (request-with-invalid-commit #(assoc % :base-revn 0.5)))

(t/deftest requires-undo-group-even-when-nil
  (request-with-invalid-commit #(dissoc % :undo-group)))

(t/deftest rejects-an-invalid-undo-group
  (request-with-invalid-commit #(assoc % :undo-group 1)))

(t/deftest requires-tags-even-when-empty
  (request-with-invalid-commit #(dissoc % :tags)))

(t/deftest rejects-tags-that-are-not-a-vector
  (request-with-invalid-commit #(assoc % :tags #{:derived/reflow})))

(t/deftest rejects-more-tags-than-the-vocabulary-allows
  (request-with-invalid-commit #(assoc % :tags (conj rc/editor-tags :derived/reflow))))

(t/deftest rejects-an-unknown-tag
  (request-with-invalid-commit #(assoc % :tags [:derived/unknown])))

(t/deftest rejects-a-system-tag
  (request-with-invalid-commit #(assoc % :tags [:derived/repair])))

(t/deftest rejects-a-repeated-tag
  (request-with-invalid-commit #(assoc % :tags [:derived/reflow :derived/reflow])))

(t/deftest rejects-the-entire-request-before-writing-team-features-if-a-base-is-in-the-future
  (let [{:keys [page-id team-id] :as ctx} (create-file)
        where     {:id team-id}
        feature   "design-tokens/v1"
        remaining (disj (db/decode-pgarray (:features (th/db-get :team where)) #{}) feature)
        _         (db/run! th/*system*
                           (fn [{:keys [::db/conn]}]
                             (db/update! conn :team {:features (db/create-array conn "text" remaining)} where)))
        entry     (th/editor-commit [{:type :mod-page :id page-id :name "rename"}])
        writes    (atom [])
        update-db db/update!
        out       (with-redefs [db/update! (fn [conn table changes criteria & opts]
                                             (when (and (= :team table) (= where criteria))
                                               (swap! writes conj changes))
                                             (apply update-db conn table changes criteria opts))]
                    (save ctx {:commits [entry (assoc entry :base-revn 1)]}))]
    (t/is (= {:type :validation :code :base-revn-conflict}
             (dissoc (ex-data (:error out)) :hint)))
    (t/is (empty? @writes))
    (t/is (= remaining (db/decode-pgarray (:features (th/db-get :team where)) #{})))
    (assert-no-save ctx)))

(t/deftest checks-the-vern-and-post-cursor-before-commit-bases
  (let [{:keys [page-id] :as ctx} (create-file)
        entry (th/editor-commit [{:type :mod-page :id page-id :name "rename"}] 1)]
    (t/is (= :vern-conflict (-> (save ctx {:vern 1 :commits [entry]}) :error ex-data :code)))
    (t/is (= :revn-conflict (-> (save ctx {:revn 1 :commits [entry]}) :error ex-data :code)))
    (assert-no-save ctx)))

(t/deftest rejects-the-shape-of-the-old-contract
  (let [ctx  (create-file)
        redo [{:type :add-page :id (uuid/next) :name "page"}]]
    (doseq [[key value] {:changes redo
                         :changes-with-metadata [{:changes redo}]
                         :undo-changes []
                         :origin :local}]
      (t/testing (str "rejects " key)
        (let [out (save ctx (assoc {:commits [(th/editor-commit redo)]} key value))]
          (t/is (th/ex-of-type? (:error out) :validation))
          (t/is (th/ex-of-code? (:error out) :params-validation)))))

    (assert-no-save ctx)))

(t/deftest rejects-legacy-mixed-and-invalid-commit-groups
  (let [ctx     (create-file)
        changes [{:type :add-page :id (uuid/next) :name "page"}]
        group   (th/editor-commit changes)]
    (doseq [[label invalid-group] [["legacy redo and undo"
                                    {:commit-id (:commit-id group) :redo-changes changes :undo-changes []}]
                                   ["extra redo" (assoc group :redo-changes changes)]
                                   ["extra undo" (assoc group :undo-changes [])]
                                   ["unknown key" (assoc group :origin :local)]
                                   ["missing commit ID" (dissoc group :commit-id)]
                                   ["invalid commit ID" (assoc group :commit-id 1)]
                                   ["missing changes" (dissoc group :changes)]
                                   ["empty changes" (assoc group :changes [])]
                                   ["changes must be a vector" (assoc group :changes (first changes))]
                                   ["invalid change" (assoc group :changes [{:type :mod-obj}])]]]
      (t/testing label
        (let [out (save ctx {:commits [invalid-group]})]
          (t/is (th/ex-of-type? (:error out) :validation))
          (t/is (th/ex-of-code? (:error out) :params-validation)))))

    (assert-no-save ctx)))

(t/deftest rejects-the-removed-repair-in-response-option
  (let [{:keys [page-id] :as ctx} (create-file)
        group (th/editor-commit [{:type :mod-page :id page-id :name "Edit"}])
        out   (save ctx {:commits [group] :repair-in-response true})]
    (t/is (th/ex-of-code? (:error out) :params-validation))
    (assert-no-save ctx)))

(t/deftest rejects-a-save-without-commits
  (let [ctx (create-file)
        out (save ctx {:commits []})]
    (t/is (th/ex-of-type? (:error out) :validation))
    (t/is (th/ex-of-code? (:error out) :params-validation))))

(t/deftest confirms-an-ordinary-save-without-returning-deltas
  (let [{:keys [page-id file-id] :as ctx} (create-file)
        base   (bfc/get-file th/*system* file-id :realize? true)
        redo   [(th/add-rect-change page-id (uuid/next))]
        group  (th/editor-commit redo)
        exec   db/exec!
        out    (with-redefs [db/exec! (fn [conn [sql :as query] & opts]
                                        (when (= sql @#'files-update/sql:revisions-for-save-recovery)
                                          (throw (ex-info "Unexpected predecessor query" {})))
                                        (apply exec conn query opts))]
                 (save ctx {:commits [group]}))
        row    (first (get-file-changes ctx))]
    (t/is (nil? (:error out)))
    (t/is (= {:revn 0 :vern 0
              :written [{:revn 1 :kind :edit :id (:id row)}]
              :recovery {:mode :none}}
             (:result out)))
    (t/is (uuid? (:id row)))
    (t/is (not= (:id row) (:commit-id group)))
    (t/is (= (:data (bfc/get-file th/*system* file-id :realize? true))
             (:data (replay/apply-revision base (get-revision-payload file-id (:id row))))))))

(t/deftest update-file-v2-mirrors-the-persisted-head-to-main
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        commit (th/editor-commit [{:type :mod-page :id page-id :name "Renamed"}])]
    (th/db-update! :file {:vern 11} {:id file-id})
    (let [out  (save ctx {:vern 11 :commits [commit]})
          file (th/db-get :file {:id file-id})
          main (th/db-get :file-branch {:file-id file-id :id uuid/zero})
          row  (first (get-file-changes ctx))]
      (t/is (th/success? out))
      (t/is (= [1 11]
               ((juxt :revn :vern) file)
               ((juxt :revn :vern) main)
               ((juxt :revn :vern) row))))))

(defn- get-history
  [file-id kind revn]
  (th/db-get :file-change {:file-id file-id :branch-id uuid/zero :kind kind :revn revn}
             {::db/remove-deleted false}))

(defn- get-branch-base
  [file-id]
  ((juxt :replay-base-revn :replay-base-vern)
   (th/db-get :file-branch {:file-id file-id :id uuid/zero})))

(defn- make-legacy-head
  [file-id revn vern]
  (th/delete-initial-file-base file-id)
  (th/db-update! :file-branch {:replay-base-revn nil :replay-base-vern nil}
                 {:file-id file-id :id uuid/zero})
  (th/db-update! :file {:revn revn :vern vern} {:id file-id}))

(t/deftest adopts-the-exact-accepted-state-of-a-legacy-file-and-keeps-the-save-ack
  (let [{:keys [file-id page-id profile-id] :as ctx} (create-file)
        old-shape  (uuid/next)
        new-shape  (uuid/next)
        _          (t/is (th/success? (save ctx {:commits [(th/editor-commit [(th/add-rect-change page-id old-shape)])]})))
        _          (make-legacy-head file-id 42 812)
        old        (th/command! {::th/type :create-file-snapshot
                                 ::rpc/profile-id profile-id
                                 :file-id file-id
                                 :label "Before adoption"})
        _          (t/is (th/success? old))
        old-key    {:file-id file-id :id (get-in old [:result :id])}
        old-bytes  (vec (:data (th/db-get :file-data old-key)))
        before     (bfc/get-file th/*system* file-id :migrate? false :realize? true)
        changes    [{:type :mod-page :id page-id :name "Accepted page"}
                    (th/add-rect-change page-id new-shape)]
        accepted   (th/editor-commit changes 42)
        rejected   (th/editor-commit [(break-parent page-id new-shape)] 42)
        session-id (uuid/next)
        request    {:revn 42 :vern 812 :session-id session-id :commits [accepted rejected]}
        published  (atom [])
        result     (with-redefs [mbus/pub! (fn [_ & {:keys [topic message]}]
                                             (let [head (th/db-get :file {:id file-id})
                                                   base (get-branch-base file-id)]
                                               (swap! published conj [topic message (:revn head) base])))]
                     (th/command-raw! (params ctx request)))
        revision   (get-history file-id fchanges/revision-kind 43)
        snapshot   (get-history file-id fchanges/snapshot-kind 43)
        r-data     (th/db-get :file-data {:file-id file-id :id (:id revision)})
        payload    (blob/decode (:data r-data))
        effect     (get-in payload [:commits 0 :redo-changes])
        s-data     (th/db-get :file-data {:file-id file-id :id (:id snapshot)})
        live       (bfc/get-file th/*system* file-id :migrate? false :realize? true)
        saved      (->> (fsnap/get-snapshot th/*system* file-id (:id snapshot))
                        (#(assoc % :id file-id))
                        (fdata/realize th/*system*))
        migrations (:migrations (db/run! th/*system* fmigr/resolve-applied-migrations live))]
    (t/testing "the ACK and delta describe this save, not a restore or a replay proof"
      (t/is (= {:revn 42 :vern 812 :written [{:id (:id revision) :revn 43 :kind :edit}]
                :recovery {:mode :none}
                :repair {:id (:id revision) :revn 43 :position :replace-edit :changes effect}}
               (dissoc result :rejected)))
      (t/is (= [(:commit-id rejected)] (get-in result [:rejected :commit-ids])))
      (t/is (= (:id revision) (get-in (meta result) [::audit/replace-props :file-change-id])))
      (let [[topic event head base] (first @published)]
        (t/is (= 1 (count @published)))
        (t/is (= [file-id 43 [43 812]] [topic head base]))
        (t/is (= {:type :file-change :profile-id profile-id :file-id file-id
                  :session-id session-id :revn 43 :vern 812 :revision-ids [(:id revision)]
                  :changes effect}
                 (select-keys event [:type :profile-id :file-id :session-id :revn :vern :revision-ids :changes])))))

    (t/testing "one executable edit leads to the exact same state as the retained snapshot"
      (t/is (= "Accepted page" (get-in live [:data :pages-index page-id :name])))
      (t/is (= uuid/zero (get-in live [:data :pages-index page-id :objects new-shape :parent-id])))
      (t/is (= (:data live) (:data saved) (:data (replay/apply-revision before payload))))
      (t/is (= (:version live) (:version snapshot) (:version revision)))
      (t/is (= (:features live)
               (db/decode-pgarray (:features snapshot) #{})
               (db/decode-pgarray (:features revision) #{})))
      (t/is (= (:migrations before) migrations))
      (t/is (= (vec migrations)
               (db/decode-pgarray (:migrations snapshot) [])
               (db/decode-pgarray (:migrations revision) [])))
      (t/is (= (:id snapshot) (:base-source-change-id revision)))
      (t/is (= 812 (:vern live) (:vern revision)))
      (t/is (nil? (:vern snapshot)))
      (t/is (= "system" (:created-by snapshot)))
      (t/is (= "snapshot" (:type s-data)))
      (t/is (every? nil? (map :deleted-at [snapshot s-data revision r-data])))
      (t/is (= ["revision" "db" nil]
               ((juxt :type :backend :storage-object-id) r-data)))
      (t/is (nil? (:data revision)))
      (t/is (not (contains? (fdata/decode-metadata (:metadata r-data)) :vern)))
      (t/is (replay/valid-resolved-projection? effect))
      (t/is (= effect (blob/decode (:changes revision))))
      (t/is (= [(:commit-id accepted)] (mapv :id (:source-commits payload))))
      (t/is (= [43] (->> (th/db-query :file-change {:file-id file-id :kind fchanges/revision-kind})
                         (keep #(when (> (:revn %) 42) (:revn %)))
                         vec)))
      (t/is (= old-bytes (vec (:data (th/db-get :file-data old-key)))))
      (t/is (= "Before adoption" (:label (th/db-get :file-change old-key)))))

    (t/testing "the next save retains redo without moving the base"
      (let [redo    [{:type :mod-page :id page-id :name "Second save"}]
            out     (save ctx {:revn 43 :vern 812 :commits [(th/editor-commit redo 43)]})
            next    (get-history file-id fchanges/revision-kind 44)
            payload (th/db-get :file-data {:file-id file-id :id (:id next)})]
        (t/is (th/success? out))
        (t/is (= {:revn 43 :vern 812 :written [{:id (:id next) :revn 44 :kind :edit}]
                  :recovery {:mode :none}}
                 (:result out)))
        (t/is (= [43 812] (get-branch-base file-id)))
        (t/is (nil? (get-history file-id fchanges/snapshot-kind 44)))
        (t/is (nil? (:base-source-change-id next)))
        (t/is (= 812 (:vern next)))
        (let [payload (blob/decode (:data payload))
              effect  (get-in payload [:commits 0 :redo-changes])
              after   (bfc/get-file th/*system* file-id :migrate? false :realize? true)]
          (t/is (replay/valid-resolved-projection? effect))
          (t/is (= effect (blob/decode (:changes next))))
          (t/is (= (:data after) (:data (replay/apply-revision live payload)))))))))

(t/deftest a-migrating-legacy-save-adopts-the-final-edit-not-the-migration
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        _          (make-legacy-head file-id 42 812)
        migration  (last fmg/available-migrations)
        _          (th/db-delete! :file-migration {:file-id file-id :name migration})
        before     (bfc/get-file th/*system* file-id :migrate? false :realize? true)
        change     {:type :mod-page :id page-id :name "Adopted after migration"}
        out        (save ctx {:revn 42 :vern 812 :commits [(th/editor-commit [change] 42)]})
        step       (get-history file-id fchanges/revision-kind 43)
        edit       (get-history file-id fchanges/revision-kind 44)
        snapshot   (get-history file-id fchanges/snapshot-kind 44)
        get-redo   (fn [id] (blob/decode (:data (th/db-get :file-data {:file-id file-id :id id}))))
        migrated   (replay/apply-revision before (get-redo (:id step)))
        edited     (replay/apply-revision migrated (get-redo (:id edit)))
        live       (bfc/get-file th/*system* file-id :migrate? false :realize? true)
        saved      (fdata/realize th/*system* (fsnap/get-snapshot th/*system* file-id (:id snapshot)))]
    (t/is (th/success? out))
    (t/is (= 43 (get-in out [:result :revn])))
    (t/is (= [{:id (:id edit) :revn 44 :kind :edit}] (get-in out [:result :written])))
    (t/is (nil? (:base-source-change-id step)))
    (t/is (= (:id snapshot) (:base-source-change-id edit)))
    (t/is (= 812 (:vern step) (:vern edit)))
    (t/is (= [44 812] (get-branch-base file-id)))
    (t/is (contains? (:migrations edited) migration))
    (t/is (= "Adopted after migration" (get-in saved [:data :pages-index page-id :name])))
    (t/is (= (:data live) (:data saved) (:data edited)))))

(t/deftest an-adopting-edit-keeps-its-redo-in-storage
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        _           (make-legacy-head file-id 42 812)
        before      (bfc/get-file th/*system* file-id :migrate? false :realize? true)
        storage-id  (uuid/next)
        _           (th/db-insert! :storage-object {:id storage-id :size 100 :backend "test"})
        image       (th/create-file-media-object* {:file-id file-id :media-id storage-id})
        shape-id    (uuid/next)
        edit        (assoc-in (th/add-rect-change page-id shape-id)
                              [:obj :fills]
                              [{:fill-opacity 1
                                :fill-image (select-keys image [:id :width :height :mtype])}])
        out         (save ctx {:revn 42 :vern 812 :commits [(th/editor-commit [edit] 42)]})
        row         (get-history file-id fchanges/revision-kind 43)
        snapshot-id (:base-source-change-id row)
        live        (bfc/get-file th/*system* file-id :migrate? false :realize? true)
        path        [:data :pages-index page-id :objects shape-id :fills 0 :fill-image :id]]
    (t/is (th/success? out))
    (t/is (nil? (get-in out [:result :rejected])))
    (t/is (uuid? snapshot-id))
    (t/is (uuid? (:storage-object-id (th/store-file-data-in-storage file-id (:id row)))))
    (let [stored   (th/db-get :file-data {:file-id file-id :id (:id row)})
          payload  (db/run! th/*system*
                            (fn [cfg]
                              (->> stored
                                   (fdata/resolve-file-data cfg)
                                   (fdata/decode-file-data cfg)
                                   :data)))
          replayed (replay/apply-revision before payload)
          snapshot (fdata/realize th/*system* (fsnap/get-snapshot th/*system* file-id snapshot-id))]
      (t/is (= ["storage" nil] ((juxt :backend :data) stored)))
      (t/is (= (:id image) (get-in live path) (get-in replayed path) (get-in snapshot path)))
      (t/is (= (:data live) (:data replayed) (:data snapshot))))))

(defn- get-payload-ids
  [cfg file-id]
  (into #{} (map :id)
        (db/query cfg :file-data {:file-id file-id} {::db/remove-deleted false})))

(t/deftest a-failed-legacy-adoption-rolls-back-the-entire-save
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        _           (make-legacy-head file-id 42 812)
        branch-key  {:file-id file-id :id uuid/zero}
        before      (bfc/get-file th/*system* file-id :migrate? false :realize? true)
        payload-ids (get-payload-ids th/*system* file-id)
        changes     [{:type :mod-page :id page-id :name "Rolled back"}]
        request     {:revn 42 :vern 812 :commits [(th/editor-commit changes 42)]}
        failure     (ex-info "Failed after recording the legacy base" {})
        published   (atom [])
        insert      frev/insert-revision
        out         (with-redefs [frev/insert-revision
                                  (fn [cfg row]
                                    (let [result (insert cfg row)]
                                      (when (and (= file-id (:file-id row)) (= 43 (:revn row)))
                                        (let [edit-key {:file-id file-id :id (:id row)}
                                              edit     (db/get* cfg :file-change edit-key)
                                              snap-key {:file-id file-id :id (:base-source-change-id edit)}
                                              snapshot (db/get* cfg :file-change snap-key)
                                              branch   (db/get* cfg :file-branch branch-key)
                                              live     (bfc/get-file cfg file-id :migrate? false :realize? true)]
                                          (t/is (= "Rolled back" (get-in live [:data :pages-index page-id :name])))
                                          (t/is (= [fchanges/revision-kind 43 812] ((juxt :kind :revn :vern) edit)))
                                          (t/is (= "revision" (:type (db/get* cfg :file-data edit-key))))
                                          (t/is (= [fchanges/snapshot-kind 43] ((juxt :kind :revn) snapshot)))
                                          (t/is (= "snapshot" (:type (db/get* cfg :file-data snap-key))))
                                          (t/is (= [43 812] ((juxt :replay-base-revn :replay-base-vern) branch))))
                                        (throw failure))
                                      result))
                                  mbus/pub! (fn [_ & {:keys [message]}]
                                              (swap! published conj message))]
                      (save ctx request))]
    (t/is (identical? failure (:error out)))
    (t/is (empty? @published))
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [live   (bfc/get-file cfg file-id :migrate? false :realize? true)
                        branch (db/get* cfg :file-branch branch-key)]
                    (t/is (= [42 812] ((juxt :revn :vern) live) ((juxt :revn :vern) branch)))
                    (t/is (= (:data before) (:data live)))
                    (t/is (= [nil nil] ((juxt :replay-base-revn :replay-base-vern) branch)))
                    (t/is (empty? (db/query cfg :file-change {:file-id file-id} {::db/remove-deleted false})))
                    (t/is (= payload-ids (get-payload-ids cfg file-id))))))))

(defn- await-adoption-race
  [operation stage]
  (let [result (deref operation 15000 ::timeout)]
    (when (= ::timeout result)
      (throw (ex-info "Timed out waiting for the legacy adoption race" {:stage stage})))
    result))

(defn- save-concurrently
  [first-request second-request]
  (let [file-id     (:id first-request)
        locked      (promise)
        release     (promise)
        waiting     (promise)
        update-row  db/update!
        lock-file   db/xact-lock!
        get-pid     (fn [cfg] (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"])))]
    (with-redefs [db/update!
                  (fn [cfg table changes where & opts]
                    (let [result (apply update-row cfg table changes where opts)]
                      (when (and (= :file-branch table)
                                 (= {:file-id file-id :id uuid/zero} where)
                                 (= 43 (:replay-base-revn changes)))
                        (deliver locked (get-pid cfg))
                        (await-adoption-race release :release-first-save))
                      result))
                  db/xact-lock!
                  (fn [conn id]
                    (when (= file-id id)
                      (db/exec! conn ["SET LOCAL lock_timeout TO '15s'"])
                      ;; The second request starts only after the first has written its base.
                      (when (realized? locked)
                        (deliver waiting (get-pid conn))))
                    (lock-file conn id))]
      (let [first-save  (future (th/command! first-request))
            second-save (future
                          (await-adoption-race locked :first-base-written)
                          (th/command! second-request))]
        (try
          (let [blocker (await-adoption-race locked :first-base-written)
                waiter  (await-adoption-race waiting :second-connection)]
            (t/is (not= blocker waiter))
            (t/is (th/wait-for
                   #(:blocked (db/exec-one! th/*system*
                                            ["SELECT ? = ANY(pg_blocking_pids(?)) AS blocked"
                                             blocker waiter])))))
          (finally
            (deliver release true)
            (try
              (await-adoption-race first-save :first-save-result)
              (finally
                (await-adoption-race second-save :second-save-result)))))
        [@first-save @second-save]))))

(t/deftest concurrent-legacy-saves-adopt-only-the-first-accepted-state
  (let [{:keys [file-id page-id team-id] :as ctx} (create-file)
        peer-id      (:id (th/create-profile* 2))
        _            (th/create-team-role* {:team-id team-id :profile-id peer-id :role :editor})
        _            (make-legacy-head file-id 42 812)
        shape-a      (uuid/next)
        shape-b      (uuid/next)
        commit-a     (th/editor-commit [(th/add-rect-change page-id shape-a)] 42)
        commit-b     (th/editor-commit [(th/add-rect-change page-id shape-b)] 42)
        cursor       {:revn 42 :vern 812}
        request-a    (params ctx (assoc cursor :commits [commit-a]))
        request-b    (params (assoc ctx :profile-id peer-id) (assoc cursor :commits [commit-b]))
        modified-at  (:modified-at (th/db-get :file {:id file-id}))
        [out-a out-b]
        ;; Only the new head, 44, is a multiple of four. Cadence uses the pre-save head.
        (binding [cf/config (assoc cf/config :auto-file-snapshot-every 4)
                  cf/flags (conj cf/flags :auto-file-snapshot)
                  ct/*clock* (ct/fixed-clock modified-at)]
          (save-concurrently request-a request-b))
        r43          (get-history file-id fchanges/revision-kind 43)
        s43          (get-history file-id fchanges/snapshot-kind 43)
        r44          (get-history file-id fchanges/revision-kind 44)
        snapshots    (th/db-query :file-change {:file-id file-id :kind fchanges/snapshot-kind}
                                  {::db/remove-deleted false})
        payload      (th/db-get :file-data {:file-id file-id :id (:id r44)})
        live         (bfc/get-file th/*system* file-id :migrate? false :realize? true)
        objects      (get-in live [:data :pages-index page-id :objects])]
    (t/is (th/success? out-a))
    (t/is (th/success? out-b))
    (t/is (= [{:id (:id r43) :revn 43 :kind :edit}] (get-in out-a [:result :written])))
    (t/is (= [{:id (:id r44) :revn 44 :kind :edit}] (get-in out-b [:result :written])))
    (t/is (uuid? (:id s43)))
    (t/is (= (:id s43) (:base-source-change-id r43)))
    (let [adopted (get-revision-payload file-id (:id r43))]
      (t/is (= [(:commit-id commit-a)] (mapv :id (:source-commits adopted))))
      (t/is (= (blob/decode (:changes r43)) (get-in adopted [:commits 0 :redo-changes]))))
    (t/is (nil? (:base-source-change-id r44)))
    (t/is (= 812 (:vern r43) (:vern r44)))
    (t/is (= [43] (mapv :revn snapshots)))
    (let [payload (blob/decode (:data payload))]
      (t/is (= [(:commit-id commit-b)] (mapv :id (:source-commits payload))))
      (t/is (= (blob/decode (:changes r44)) (get-in payload [:commits 0 :redo-changes]))))
    (t/is (= [43 812] (get-branch-base file-id)))
    (t/is (= [44 812] ((juxt :revn :vern) live)))
    (t/is (contains? objects shape-a))
    (t/is (contains? objects shape-b))))

(t/deftest a-legacy-read-and-a-fully-rejected-save-do-not-adopt-a-base
  (let [{:keys [file-id page-id profile-id] :as ctx} (create-file)
        _        (make-legacy-head file-id 42 812)
        read     (th/command! {::th/type :get-file ::rpc/profile-id profile-id :id file-id})
        change   {:type :mov-objects :page-id page-id :parent-id (uuid/next)
                  :shapes [(uuid/next)] :index 0}
        edit     (th/editor-commit [change] 42)
        messages (atom [])
        out      (with-redefs [mbus/pub! (fn [_ & {:keys [message]}]
                                           (swap! messages conj message))]
                   (save ctx {:revn 42 :vern 812 :commits [edit]}))]
    (t/is (th/success? read))
    (t/is (th/success? out))
    (t/is (= [] (get-in out [:result :written])))
    (t/is (= [(:commit-id edit)] (get-in out [:result :rejected :commit-ids])))
    (t/is (= 42 (:revn (th/db-get :file {:id file-id}))))
    (t/is (= [nil nil] (get-branch-base file-id)))
    (t/is (empty? (th/db-query :file-change {:file-id file-id} {::db/remove-deleted false})))
    (t/is (empty? @messages))))

(t/deftest a-legacy-adoption-keeps-the-repair-in-the-response-and-in-the-snapshot
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        damaged (uuid/next)
        edited  (uuid/next)
        _       (t/is (th/success? (save ctx {:commits [(th/editor-commit [(th/add-rect-change page-id damaged)
                                                                           (th/add-rect-change page-id edited)])]})))
        broken  {:type :mod-obj :page-id page-id :id damaged
                 :operations [{:type :set :attr :frame-id :val (uuid/next)}]}
        _       (binding [cf/flags (disj cf/flags :file-validation :file-schema-validation)]
                  (t/is (th/success? (save ctx {:revn 1 :commits [(th/editor-commit [broken] 1)]}))))
        _       (make-legacy-head file-id 42 812)
        rename  {:type :mod-obj :page-id page-id :id edited
                 :operations [{:type :set :attr :name :val "Edited during repair"}]}
        out     (save ctx {:revn 42 :vern 812 :commits [(th/editor-commit [rename] 42)]})
        base    (get-history file-id fchanges/revision-kind 43)
        payload (th/db-get :file-data {:file-id file-id :id (:id base)})
        repair  (get-in out [:result :repair])
        live    (bfc/get-file th/*system* file-id :migrate? false :realize? true)
        saved   (->> (fsnap/get-snapshot th/*system* file-id (:base-source-change-id base))
                     (#(assoc % :id file-id))
                     (fdata/realize th/*system*))]
    (t/is (th/success? out))
    (t/is (nil? (get-in out [:result :rejected])))
    (t/is (= {:id (:id base) :revn 43 :position :before-edit} (dissoc repair :changes)))
    (t/is (seq (:changes repair)))
    (t/is (= 812 (:vern base)))
    (t/is (some? (:data payload)))
    (t/is (seq (get-in (blob/decode (:data payload)) [:commits 0 :redo-changes])))
    (t/is (= (:data live) (:data saved)))
    (t/is (= uuid/zero (get-in saved [:data :pages-index page-id :objects damaged :frame-id])))
    (t/is (= "Edited during repair" (get-in saved [:data :pages-index page-id :objects edited :name])))))

(t/deftest an-occupied-snapshot-slot-defers-legacy-adoption-without-losing-the-save
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        _              (make-legacy-head file-id 42 812)
        deleted        (ct/minus (ct/now) (ct/duration "1h"))
        occupied       (th/insert-history {:file-id file-id :kind fchanges/snapshot-kind :revn 43
                                           :label "Occupied slot" :deleted-at deleted})
        occupied-key   {:file-id file-id :id (:id occupied) :type "snapshot"}
        occupied-bytes (:data (th/db-get :file-data occupied-key {::db/remove-deleted false}))
        before         (bfc/get-file th/*system* file-id :migrate? false :realize? true)
        changes        [{:type :mod-page :id page-id :name "Persisted despite occupied slot"}]
        out            (save ctx {:revn 42 :vern 812 :commits [(th/editor-commit changes 42)]})
        row            (get-history file-id fchanges/revision-kind 43)]
    (t/is (th/success? out))
    (t/is (= {:revn 42 :vern 812 :written [{:id (:id row) :revn 43 :kind :edit}]
              :recovery {:mode :none}}
             (:result out)))
    (t/is (= [nil nil] (get-branch-base file-id)))
    (t/is (= (:id occupied) (:id (get-history file-id fchanges/snapshot-kind 43))))
    (t/is (= "Occupied slot" (:label (get-history file-id fchanges/snapshot-kind 43))))
    (t/is (nil? (:base-source-change-id row)))
    (t/is (= 812 (:vern row)))
    (let [saved-bytes (:data (th/db-get :file-data occupied-key {::db/remove-deleted false}))]
      (t/is (bytes? occupied-bytes))
      (t/is (java.util.Arrays/equals ^bytes occupied-bytes ^bytes saved-bytes)))
    (let [payload (get-revision-payload file-id (:id row))]
      (t/is (= "Persisted despite occupied slot"
               (get-in (replay/apply-revision before payload) [:data :pages-index page-id :name]))))
    (let [out      (save ctx {:revn 43 :vern 812
                              :commits [(th/editor-commit [{:type :mod-page :id page-id :name "Adopt now"}] 43)]})
          snapshot (get-history file-id fchanges/snapshot-kind 44)
          revision (get-history file-id fchanges/revision-kind 44)]
      (t/is (th/success? out))
      (t/is (= [{:id (:id revision) :revn 44 :kind :edit}] (get-in out [:result :written])))
      (t/is (uuid? (:id snapshot)))
      (t/is (= (:id snapshot) (:base-source-change-id revision)))
      (t/is (= [44 812] (get-branch-base file-id))))))

(t/deftest a-save-after-adoption-cannot-prove-the-base-as-a-predecessor
  (let [{:keys [file-id page-id profile-id] :as ctx} (create-file)
        _       (make-legacy-head file-id 42 812)
        request {:revn 42 :vern 812
                 :commits [(th/editor-commit [{:type :mod-page :id page-id :name "Adopted"}] 42)]}
        first   (binding [cf/flags (conj cf/flags :file-catch-up)]
                  (save ctx request))
        r43     (get-in first [:result :written 0 :id])]
    (t/is (th/success? first))
    (binding [cf/flags (conj cf/flags :file-catch-up)]
      (let [catch-up {::th/type :get-file-changes ::rpc/profile-id profile-id
                      :file-id file-id :since 42 :vern 812}
            crossed  (th/command! catch-up)
            adjacent (th/command! (assoc catch-up :until 42 :expected-next-revision-id r43))
            current  (th/command! (assoc catch-up :since 43))]
        (t/is (= {:head 43 :vern 812 :status :unavailable :reason :base-mismatch}
                 (:result crossed) (:result adjacent)))
        (t/is (= {:head 43 :vern 812 :through 43 :rows []
                  :head-modified-at (:modified-at (th/db-get :file {:id file-id}))}
                 (:result current)))))
    (let [out (binding [cf/flags (conj cf/flags :file-catch-up)]
                (save ctx (assoc request :commits [(th/editor-commit [{:type :mod-page :id page-id :name "Later"}] 42)])))
          r44 (get-history file-id fchanges/revision-kind 44)]
      (t/is (th/success? out))
      (t/is (= {:revn 43 :vern 812 :written [{:id (:id r44) :revn 44 :kind :edit}]
                :recovery {:mode :reload}}
               (:result out)))
      (binding [cf/flags (conj cf/flags :file-catch-up)]
        (let [result (:result (th/command! {::th/type :get-file-changes ::rpc/profile-id profile-id
                                            :file-id file-id :since 43 :vern 812}))]
          (t/is (= [(select-keys r44 [:id :revn])] (mapv #(select-keys % [:id :revn]) (:rows result)))))))))

(t/deftest broadcasts-the-canonical-effect-without-the-shape-validation-marker
  (let [{:keys [file-id team-id page-id] :as ctx} (create-file :is-shared true)
        edit     (th/add-rect-change page-id (uuid/next))
        validate {:type :validate-shapes :page-id page-id :shape-ids [] :context "test"}
        changes  [edit validate]
        events   (atom [])
        commit   (th/editor-commit changes)
        out      (with-redefs [mbus/pub! (fn [_ & {:keys [topic message]}]
                                           (swap! events conj [topic message]))]
                   (save ctx {:commits [commit]}))
        row      (first (get-file-changes ctx))
        payload  (get-revision-payload file-id (:id row))
        redo     (get-in payload [:commits 0 :redo-changes])
        topics   (into {} @events)]
    (t/is (th/success? out))
    (t/is (= [(:commit-id commit)] (mapv :id (:source-commits payload))))
    (t/is (not-any? :redo-changes (:source-commits payload)))
    (t/is (replay/valid-resolved-projection? redo))
    (t/is (= redo (:changes row) (get-in topics [file-id :changes])))
    (t/is (= :library-revision (get-in topics [team-id :type])))
    (t/is (nil? (get-in topics [team-id :changes])))))

(t/deftest normalization-confirms-the-complete-effect
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        where   {:file-id file-id :id file-id}
        data    (-> (th/db-get :file-data where) :data blob/decode (assoc :plugin-data nil))
        _       (th/db-update! :file-data {:data (blob/encode data)} where)
        base    (bfc/get-file th/*system* file-id :migrate? false :realize? true)
        group   (th/editor-commit [{:type :mod-page :id page-id :name "Requested"}])
        out     (save ctx {:commits [group]})
        row     (first (get-file-changes ctx))]
    (t/is (th/success? out))
    (t/is (= {:revn 0 :vern 0 :written [{:revn 1 :id (:id row) :kind :edit}]
              :recovery {:mode :none}
              :repair {:revn 1 :id (:id row) :position :replace-edit :changes (:changes row)}}
             (:result out)))
    (t/is (= (:data (bfc/get-file th/*system* file-id :realize? true))
             (:data (replay/apply-revision base
                                           {:commits [{:redo-changes (:changes row)}]}))))))

(t/deftest author-proof-uses-the-canonical-revision-without-reading-either-column-or-storage
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        color     {:id (uuid/next) :name "Ink" :color "#101010"}
        marker    {:type :validate-shapes :page-id page-id :shape-ids [] :context "test"}
        commit    (th/editor-commit [{:type :add-color :color color} marker])
        encode    blob/encode
        corrupt   (byte-array [0 99 0 0 0 0])
        result    (binding [cf/config (assoc cf/config :file-data-backend "storage")]
                    (with-redefs [sto/get-object-bytes (fn [& _] (throw (AssertionError. "Unexpected Storage read")))
                                  sto/get-object-bytes-bounded (fn [& _] (throw (AssertionError. "Unexpected Storage read")))
                                  fdata/get-inline-revision-bytes (fn [& _] (throw (AssertionError. "Unexpected history read")))
                                  blob/encode (fn [value & opts]
                                                (if (replay/valid-resolved-projection? value)
                                                  corrupt
                                                  (apply encode value opts)))]
                      (:result (save ctx {:commits [commit]}))))
        row       (peek (:written result))
        where     {:file-id file-id :id (:id row)}
        payload   (th/db-get :file-data where)
        canonical (blob/decode (sto/get-object-bytes (sto/resolve th/*system*)
                                                     (sto/get-object (sto/resolve th/*system*)
                                                                     (:storage-object-id payload))))
        redo      (get-in canonical [:commits 0 :redo-changes])]
    (t/is (= 1 (-> result :written peek :revn)))
    (t/is (= (vec corrupt) (vec (:changes (th/db-get :file-change where)))))
    (t/is (not-any? #(= :validate-shapes (:type %)) redo))
    (t/is (= {:id (:id row) :revn 1 :position :replace-edit :changes redo}
             (:repair result)))
    (t/is (replay/valid-resolved-projection? redo))))

(defn- check-effective-row-limit
  []
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        id          (uuid/next)
        good        (th/editor-commit [(th/add-rect-change page-id id)])
        bad         (th/editor-commit [(break-parent page-id id)])
        received-at (ct/truncate (ct/now) :millis)
        events      (atom [])
        out         (binding [ct/*clock* (ct/fixed-clock received-at)]
                      (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (swap! events conj message))]
                        (save ctx {:commits [good bad]})))
        row         (first (get-file-changes ctx))
        payload     (blob/decode (:data (th/db-get :file-data {:file-id file-id :id (:id row)})))]
    (t/is (th/success? out))
    (t/is (= [(:commit-id bad)] (get-in out [:result :rejected :commit-ids])))
    (t/is (= {:revn 0 :vern 0 :recovery {:mode :reload} :received-at received-at
              :written [{:revn 1 :id (:id row) :kind :edit}]}
             (dissoc (:result out) :rejected)))
    (t/is (replay/valid-resolved-projection? (:changes row)))
    (t/is (= [[(:commit-id good) received-at nil]]
             (mapv (juxt :id :received-at :redo-changes) (:source-commits payload))))
    (t/is (= [(:changes row)] (mapv :redo-changes (:commits payload))))
    (t/is (= [[:file-invalidated (:session-id row)]] (mapv (juxt :type :session-id) @events)))))

(t/deftest oversized-encoded-effect-does-not-lose-the-save-acknowledgement
  (with-redefs [files-update/catch-up-redo-limit 1]
    (check-effective-row-limit)))

(t/deftest oversized-decoded-effect-does-not-lose-the-save-acknowledgement
  (with-redefs [files-update/catch-up-decoded-limit 1]
    (check-effective-row-limit)))

(t/deftest v2-proves-recent-predecessors-without-reading-their-redo
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        group   (fn [name] (th/editor-commit [{:type :mod-page :id page-id :name name}]))
        first   (binding [cf/config (assoc cf/config :file-data-backend "storage")
                          cf/flags (disj cf/flags :file-catch-up)]
                  (:result (save ctx {:commits [(group "First")]})))
        row     (-> first :written peek (select-keys [:id :revn]))
        recent  {:since 0 :until 1 :required [row]}]
    (th/insert-history {:file-id file-id :revn 1 :kind fchanges/snapshot-kind :label "Snapshot"})
    (th/db-update! :file-change {:changes (byte-array 10)} {:file-id file-id :id (:id row)})
    (t/is (some? (:storage-object-id (th/db-get :file-data {:file-id file-id :id (:id row)}))))
    (let [unexpected (fn [& _] (throw (AssertionError. "Unexpected history read")))
          decoded    (atom [])
          decode     blob/decode-bounded
          out        (binding [cf/flags (disj cf/flags :file-catch-up)]
                       (with-redefs [fdata/get-inline-revision-bytes unexpected
                                     fdata/get-offloaded-revision-bytes unexpected
                                     sto/get-object-bytes-bounded unexpected
                                     blob/decode-bounded (fn [bytes limit]
                                                           (let [result (decode bytes limit)]
                                                             (swap! decoded conj (:data result))
                                                             result))]
                         (save ctx {:commits [(group "Second")]})))]
      (t/is (th/success? out))
      (t/is (= 2 (-> out :result :written peek :revn)))
      (t/is (= (assoc recent :mode :wait) (get-in out [:result :recovery])))
      (t/is (= [(get-revision-payload file-id (-> out :result :written peek :id))] @decoded))
      (t/is (not (contains? (:result out) :lagged))))))

(t/deftest stale-grouped-save-keeps-the-peer-edit-and-its-own-commits
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        base     (bfc/get-file th/*system* file-id :realize? true)
        peer-id  (uuid/next)
        own-id   (uuid/next)
        peer     (th/editor-commit [(th/add-rect-change page-id peer-id)])
        rename   (th/editor-commit [{:type :mod-page :id page-id :name "Renamed"}])
        add      (th/editor-commit [(th/add-rect-change page-id own-id)])
        previous (:result (save ctx {:commits [peer]}))
        out      (binding [cf/flags (disj cf/flags :file-catch-up)]
                   (save ctx {:commits [rename add]}))
        rows     (get-file-changes ctx)
        stored   (bfc/get-file th/*system* file-id :realize? true)
        page     (get-in stored [:data :pages-index page-id])]
    (t/is (th/success? out))
    (t/is (= {:mode :wait :since 0 :until 1
              :required [(select-keys (first (:written previous)) [:id :revn])]}
             (get-in out [:result :recovery])))
    (t/is (= (:data stored)
             (:data (reduce replay/apply-revision base (map #(get-revision-payload file-id (:id %)) rows)))))
    (t/is (= [{:id (:id (peek rows)) :revn 2 :kind :edit}]
             (get-in out [:result :written])))
    (t/is (= "Renamed" (:name page)))
    (t/is (contains? (:objects page) peer-id))
    (t/is (contains? (:objects page) own-id))))

(t/deftest keeps-all-predecessor-ids-when-one-is-too-old-to-wait
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        group  (fn [name] (th/editor-commit [{:type :mod-page :id page-id :name name}]))
        now    (ct/inst (inst-ms (ct/now)))
        cutoff (ct/minus now (ct/duration "24h"))]
    (binding [cf/flags (conj cf/flags :file-catch-up)
              ct/*clock* (ct/fixed-clock now)]
      (let [a (-> (save ctx {:commits [(group "First")]}) :result :written peek)
            b (-> (save ctx {:revn 1 :commits [(group "Second")]}) :result :written peek)]
        (th/db-update! :file-change {:created-at cutoff} {:file-id file-id :id (:id a)})
        (let [out (save ctx {:commits [(group "Third")]})
              c   (-> out :result :written peek)]
          (t/is (= {:mode :catch-up :since 0 :until 2
                    :required (mapv #(select-keys % [:id :revn]) [a b])}
                   (get-in out [:result :recovery])))
          ;; The earliest timestamp isn't on the first logical revision.
          (th/db-update! :file-change {:created-at now} {:file-id file-id :id (:id a)})
          (th/db-update! :file-change {:created-at (ct/minus cutoff 1)} {:file-id file-id :id (:id b)})
          (let [out (save ctx {:commits [(group "Fourth")]})]
            (t/is (= {:mode :reload :since 0 :until 3
                      :required (mapv #(select-keys % [:id :revn]) [a b c])}
                     (get-in out [:result :recovery])))
            (t/is (= 4 (-> out :result :written peek :revn)))))))))

(t/deftest save-recovery-uses-kind-to-distinguish-revisions-from-snapshots
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        group    (fn [name] (th/editor-commit [{:type :mod-page :id page-id :name name}]))
        revision (-> (save ctx {:commits [(group "First")]}) :result :written peek)]
    ;; An old snapshot can have no label and share a revn with a revision.
    (th/insert-history {:file-id file-id :revn 1 :kind fchanges/snapshot-kind})
    (binding [cf/flags (disj cf/flags :file-catch-up)]
      (t/testing "the unlabeled snapshot does not invalidate the proof"
        (let [out (save ctx {:commits [(group "Second")]})]
          (t/is (= {:mode :wait :since 0 :until 1 :required [(select-keys revision [:id :revn])]}
                   (get-in out [:result :recovery])))
          (t/is (= 2 (-> out :result :written peek :revn)))))
      (th/db-delete! :file-change {:file-id file-id :id (:id revision)})
      (t/testing "neither the snapshot nor a later revision fills the gap"
        (let [out (save ctx {:commits [(group "Third")]})]
          (t/is (= {:mode :reload} (get-in out [:result :recovery])))
          (t/is (= 3 (-> out :result :written peek :revn))))))))

(t/deftest save-recovery-proves-only-default-branch-predecessors
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        commit    (fn [name] (th/editor-commit [{:type :mod-page :id page-id :name name}]))
        branch-id (uuid/next)
        first-out (save ctx {:commits [(commit "First edit")]})
        revision  (-> first-out :result :written peek (select-keys [:id :revn]))]
    (t/is (= 1 (:revn revision)))
    (th/db-insert! :file-branch {:file-id file-id :id branch-id :name "Other" :revn 1 :vern 0})
    (th/insert-history {:file-id file-id :branch-id branch-id
                        :revn 1 :kind fchanges/revision-kind})
    (let [out (binding [cf/flags (disj cf/flags :file-catch-up)]
                (save ctx {:commits [(commit "Second edit")]}))]
      (t/is (= {:mode :wait :since 0 :until 1 :required [revision]}
               (get-in out [:result :recovery])))
      (t/is (= 2 (-> out :result :written peek :revn))))))

(t/deftest save-recovery-does-not-fill-a-default-branch-gap-with-another-branch
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        commit    (fn [name] (th/editor-commit [{:type :mod-page :id page-id :name name}]))
        branch-id (uuid/next)
        first-out (save ctx {:commits [(commit "First edit")]})
        revision  (-> first-out :result :written peek)]
    (t/is (= 1 (:revn revision)))
    (th/db-insert! :file-branch {:file-id file-id :id branch-id :name "Other" :revn 1 :vern 0})
    (th/db-update! :file-change {:branch-id branch-id} {:file-id file-id :id (:id revision)})
    (let [out (binding [cf/flags (disj cf/flags :file-catch-up)]
                (save ctx {:commits [(commit "Second edit")]}))]
      (t/is (= {:mode :reload} (get-in out [:result :recovery])))
      (t/is (= 2 (-> out :result :written peek :revn))))))

(t/deftest scalar-predecessor-metadata-does-not-abort-a-save
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        group (fn [name] (th/editor-commit [{:type :mod-page :id page-id :name name}]))
        predecessor (-> (save ctx {:commits [(group "First")]}) :result :written peek)]
    (th/db-exec! ["UPDATE file_data SET metadata = '42'::jsonb WHERE file_id = ? AND id = ?"
                  file-id (:id predecessor)])
    (binding [cf/flags (disj cf/flags :file-catch-up)]
      (let [out (save ctx {:commits [(group "Second")]})]
        (t/is (th/success? out))
        (t/is (= {:mode :reload} (get-in out [:result :recovery])))
        (t/is (= 2 (-> out :result :written peek :revn) (:revn (th/db-get :file {:id file-id}))))))))

(defn- check-unproved-boundary
  [base]
  (binding [cf/flags (conj cf/flags :file-catch-up)]
    (let [{:keys [file-id page-id] :as ctx} (create-file)
          commit   (fn [name] (th/editor-commit [{:type :mod-page :id page-id :name name}]))
          written  (-> (save ctx {:commits [(commit "Peer")]}) :result :written peek)
          identity (select-keys written [:id :revn])]
      ;; Prevent this save from replacing the deliberately invalid base.
      (th/insert-history {:file-id file-id :revn 2 :kind fchanges/snapshot-kind})
      (th/db-update! :file-branch base {:file-id file-id :id uuid/zero})
      (let [out (save ctx {:commits [(commit "Local")]})]
        (t/is (th/success? out))
        (t/is (= 2 (-> out :result :written peek :revn)))
        (t/is (= {:mode :reload :since 0 :until 1 :required [identity]}
                 (get-in out [:result :recovery])))))))

(t/deftest save-recovery-requires-the-branch-base
  (check-unproved-boundary {:replay-base-revn nil :replay-base-vern nil}))

(t/deftest save-recovery-rejects-a-branch-base-from-another-vern
  (check-unproved-boundary {:replay-base-vern 1}))

(t/deftest a-dated-acknowledgement-requires-a-read-but-keeps-proven-predecessor-ids
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        predecessor (-> (save ctx {:commits [(th/editor-commit [{:type :mod-page :id page-id :name "Peer"}])]})
                        :result :written peek)
        color {:id (uuid/next) :name "Ink" :color "#101010"}
        date (ct/truncate (ct/now) :millis)
        out (binding [cf/flags (conj cf/flags :file-catch-up)
                      ct/*clock* (ct/fixed-clock date)]
              (with-redefs [files-update/catch-up-redo-limit 1
                            frev/decode-public-projection (fn [& _] (throw (AssertionError. "Unexpected payload decode")))
                            fdata/get-inline-revision-bytes (fn [& _] (throw (AssertionError. "Unexpected payload read")))
                            fdata/get-offloaded-revision-bytes (fn [& _] (throw (AssertionError. "Unexpected payload read")))]
                (save ctx {:commits [(th/editor-commit [{:type :add-color :color color}])]})))
        result (:result out)]
    (t/is (th/success? out))
    (t/is (= 2 (-> result :written peek :revn) (:revn (th/db-get :file {:id file-id}))))
    (t/is (= date (:received-at result)))
    (t/is (not (contains? result :repair)))
    (t/is (= {:mode :reload :since 0 :until 1 :required [(select-keys predecessor [:id :revn])]}
             (:recovery result)))))

(t/deftest a-dated-acknowledgement-does-not-return-a-partial-predecessor-proof
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        group (fn [name] (th/editor-commit [{:type :mod-page :id page-id :name name}]))
        first (-> (save ctx {:commits [(group "First")]}) :result :written peek)
        _     (save ctx {:revn 1 :commits [(group "Second")]})
        color {:id (uuid/next) :name "Ink" :color "#101010"}]
    (th/db-exec! ["UPDATE file_data SET metadata = '{\"requires-reload\":true}'::jsonb WHERE file_id = ? AND id = ?"
                  file-id (:id first)])
    (let [out (with-redefs [files-update/catch-up-redo-limit 1]
                (save ctx {:commits [(th/editor-commit [{:type :add-color :color color}])]}))]
      (t/is (th/success? out))
      (t/is (= 3 (-> out :result :written peek :revn)))
      (t/is (ct/inst? (get-in out [:result :received-at])))
      (t/is (= {:mode :reload} (get-in out [:result :recovery]))))))

(t/deftest oversized-backlog-does-not-read-history
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        rename-page (fn [name] [{:type :mod-page :id page-id :name name}])
        old         (rename-page "Historical")
        v2-redo     (rename-page "Saved by v2")
        total       600
        exec        db/exec!]
    (th/db-exec! ["WITH history AS (
                     INSERT INTO file_change (file_id, session_id, revn, kind, changes)
                     SELECT ?, ?, n, ?, ? FROM generate_series(1, ?) AS n
                     RETURNING file_id, id
                   )
                   INSERT INTO file_data (file_id, id, type, backend, data)
                   SELECT file_id, id, 'revision', 'db', ? FROM history"
                  file-id (uuid/next) fchanges/revision-kind (blob/encode old)
                  total (blob/encode (th/revision-payload old))])
    (th/db-update! :file {:revn total} {:id file-id})
    (binding [cf/flags (disj cf/flags :file-catch-up)]
      (let [v2-out (with-redefs [db/exec! (fn [conn [sql :as query] & opts]
                                            (when (= sql @#'files-update/sql:revisions-for-save-recovery)
                                              (throw (ex-info "Unexpected predecessor query" {})))
                                            (apply exec conn query opts))]
                     (save ctx {:revn 0 :commits [(th/editor-commit v2-redo)]}))
            v2     (:result v2-out)]
        (t/is (nil? (:error v2-out)))
        (t/is (= {:mode :reload} (:recovery v2)))
        (t/is (= (inc total) (-> v2 :written peek :revn)))
        (t/is (not (contains? v2 :lagged)))))))

(t/deftest save-recovery-offers-all-128-predecessors-without-counting-the-edit
  (let [{:keys [file-id page-id] :as ctx} (create-file)]
    (th/db-exec! ["WITH history AS (
                     INSERT INTO file_change (file_id, session_id, revn, kind, version)
                     SELECT ?, ?, n, ?, ? FROM generate_series(1, 128) AS n
                     RETURNING file_id, id
                   )
                   INSERT INTO file_data (file_id, id, type, backend, metadata, data)
                   SELECT file_id, id, 'revision', 'db', '{\"catch-up-vern\":0}'::jsonb, ? FROM history"
                  file-id (uuid/next) fchanges/revision-kind fmg/version
                  (blob/encode (th/revision-payload [{:type :mod-page :id page-id :name "Previous"}]))])
    (th/db-update! :file {:revn 128} {:id file-id})
    (let [out (binding [cf/flags (conj cf/flags :file-catch-up)]
                (save ctx {:commits [(th/editor-commit [{:type :mod-page :id page-id :name "Saved"}])]}))
          recovery (get-in out [:result :recovery])]
      (t/is (= 129 (-> out :result :written peek :revn)))
      (t/is (= {:mode :catch-up :since 0 :until 128} (dissoc recovery :required)))
      (t/is (= (range 1 129) (map :revn (:required recovery))))
      (t/is (every? uuid? (map :id (:required recovery)))))))

(t/deftest saves-the-commits-before-the-first-invalid-one
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        _        (th/db-update! :file {:vern -37} {:id file-id})
        shape-a  (uuid/next)
        shape-c  (uuid/next)
        commit-1 (th/editor-commit [(th/add-rect-change page-id shape-a)])
        commit-2 (th/editor-commit [(break-parent page-id shape-a)])
        commit-3 (th/editor-commit [(th/add-rect-change page-id shape-c)])
        out      (save ctx {:vern -37 :commits [commit-1 commit-2 commit-3]})]

    (t/is (nil? (:error out)))

    (t/testing "the response names the rejected commits and the failure"
      (let [rejected (-> out :result :rejected)]
        (t/is (= [(:commit-id commit-2) (:commit-id commit-3)] (:commit-ids rejected)))
        (t/is (not (contains? rejected :failed-commit-id)))
        (t/is (= :validation (-> rejected :error :type)))
        (t/is (= :referential-integrity (-> rejected :error :code)))))

    (t/testing "the change log holds the accepted commit only"
      (let [rows (get-file-changes ctx)]
        (t/is (= 1 (count rows)))
        (t/is (= {:revn 0 :vern -37 :recovery {:mode :none}
                  :written [{:id (:id (first rows)) :revn 1 :kind :edit}]}
                 (select-keys (:result out) [:revn :vern :recovery :written])))
        (t/is (= [1 -37] ((juxt :revn :vern) (first rows))))
        (t/is (= (:changes (first rows)) (get-in out [:result :repair :changes])))))))

(t/deftest rejects-a-commit-without-changes
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        shape-id (uuid/next)]
    (save ctx {:commits [(th/editor-commit [(th/add-rect-change page-id shape-id)])]})
    (let [out (save ctx {:commits [(th/editor-commit [])]})]
      (t/is (th/ex-of-type? (:error out) :validation))
      (t/is (th/ex-of-code? (:error out) :params-validation))
      (t/is (= 1 (:revn (th/db-get :file {:id file-id}))))
      (t/is (= 1 (count (get-file-changes ctx)))))))

(t/deftest keeps-the-audit-event-name-of-the-command-it-replaces
  (let [{:keys [page-id] :as ctx} (create-file)
        redo   [(th/add-rect-change page-id (uuid/next))]
        result (th/command-raw!
                (params ctx {:commits [(th/editor-commit redo)]}))]

    (t/testing "the audit log, the webhooks and the telemetry see one event"
      (t/is (= "update-file" (::audit/name (meta result)))))

    (t/testing "the event keeps the props the command replaces"
      (t/is (some? (::audit/replace-props (meta result)))))))

(t/deftest keeps-the-existing-save-limits
  (t/testing "the concurrency limiter uses the existing profile and global queues"
    (t/is (= [[:update-file/by-profile ::rpc/profile-id] [:update-file/global]]
             (::climit/id (mdata-of :update-file-v2)))))

  (t/testing "the rate limiter keeps one bucket and one counter per profile"
    (t/is (= "update-file" (::rlimit/method (mdata-of :update-file-v2))))))
