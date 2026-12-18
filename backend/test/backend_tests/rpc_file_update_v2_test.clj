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
   [app.common.features :as cfeat]
   [app.common.files.revision-commits :as rc]
   [app.common.files.revision-replay :as replay]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.features.file-revisions :as frev]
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
  [{:keys [profile-id file-id]} type values]
  (merge {::th/type type
          ::rpc/profile-id profile-id
          :id file-id
          :session-id (uuid/next)
          :revn 0
          :vern 0
          :features cfeat/supported-features}
         values))

(defn- save
  ([ctx values] (save ctx :update-file-v2 values))
  ([ctx type values]
   (th/command! (params ctx type values))))

(defn- break-parent
  "A change that leaves the shape pointing to a parent that does not exist."
  [page-id id]
  {:type :mod-obj
   :page-id page-id
   :id id
   :operations [{:type :set :attr :parent-id :val (uuid/next)}]})

(defn- get-file-changes
  [{:keys [file-id]}]
  (->> (th/db-query :file-change {:file-id file-id} {:order-by [:revn]})
       (filter :changes)
       (mapv #(update % :changes blob/decode))))

(defn- delete-boundary
  [file-id]
  (db/exec! th/*system*
            ["UPDATE file_data SET metadata = metadata - 'catch-up-boundary' WHERE file_id = ? AND id = ?"
             file-id file-id]))

(defn- mdata-of
  [type]
  (first (get-in th/*system* [:app.rpc/methods type])))

(defn- assert-no-save
  [{:keys [file-id] :as ctx}]
  (t/is (empty? (get-file-changes ctx)))
  (t/is (empty? (th/db-query :file-data {:file-id file-id :type "revision"})))
  (t/is (= 0 (:revn (th/db-get :file {:id file-id})))))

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

(t/deftest rejects-resolved-file-context-before-prefix-selection
  (request-with-invalid-commit #(assoc % :changes [{:type :patch-file-context :version 9}])))

(t/deftest legacy-writer-cannot-set-file-context
  (let [ctx   (create-file)
        patch {:type :patch-file-context :version 9}]
    (assert-params-error (save ctx :update-file {:changes [patch] :skip-validate true}))
    (assert-params-error (save ctx :update-file {:changes-with-metadata [{:changes [patch]}]}))
    (assert-no-save ctx)))

(defn- token-change
  [page-id shape-id]
  {:type :mod-obj :page-id page-id :id shape-id
   :operations [{:type :patch-applied-tokens :set {:fill "brand.primary"}}]})

(t/deftest legacy-writer-never-accepts-token-patches
  (let [{:keys [page-id] :as ctx} (create-file)
        changes [(token-change page-id (uuid/next))]
        group   {:commit-id (uuid/next) :changes changes}]
    (assert-params-error (save ctx :update-file {:changes changes}))
    (assert-params-error (save ctx :update-file {:changes-with-metadata [group] :skip-validate true}))
    (assert-no-save ctx)))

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
      (assert-params-error (save ctx :update-file {:skip-validate true
                                                   :changes-with-metadata [prefix {:changes [invalid]}]})))
    (t/is (empty? @messages))
    (assert-no-save ctx)))

(t/deftest update-file-v2-no-longer-accepts-a-version-announcement
  (let [{:keys [page-id] :as ctx} (create-file)
        rename  (th/editor-commit [{:type :mod-page :id page-id :name "Legacy"}])]
    (assert-params-error (save ctx {:changes-version 1 :commits [rename]}))
    (assert-no-save ctx)
    (t/is (= 1 (get-in (save ctx {:commits [rename]}) [:result :saved-revn])))))

(t/deftest v1-acknowledges-a-write-without-reading-corrupt-legacy-history
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        legacy {:type :mod-page :id page-id :name "Legacy"}
        out    (save ctx :update-file {:changes [legacy]})
        row    (first (get-file-changes ctx))]
    (t/is (= {:revn 0 :reload true :lagged []} (:result out)))
    (th/db-update! :file-change {:changes (byte-array [0 99 0 0 0 0])} {:file-id file-id :id (:id row)})
    (let [out (save ctx :update-file {:changes []})]
      (t/is (= {:revn 1 :reload true :lagged []} (:result out)))
      (t/is (= 2 (:revn (th/db-get :file {:id file-id})))))))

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

(t/deftest filtered-team-projection-shares-the-id-but-not-the-full-edit
  (do
    (let [{:keys [file-id page-id team-id profile-id] :as ctx} (create-file :is-shared true)
          id       (uuid/next)
          add      (th/editor-commit [(th/add-rect-change page-id id)])
          rename   {:type :mod-obj :page-id page-id :id id
                    :operations [{:type :set :attr :name :val "Shared"}]}
          changes  [{:type :mod-page :id page-id :name "Private"} rename]
          messages (atom {})]
      (t/is (= 1 (get-in (save ctx {:commits [add]}) [:result :saved-revn])))
      (let [out     (with-redefs [mbus/pub! (fn [_ & {:keys [topic message]}]
                                              (swap! messages assoc topic message))]
                      (save ctx {:revn 1 :commits [(th/editor-commit changes 1)]}))
            row-id  (get-in out [:result :written 0 :id])
            file    (@messages file-id)
            library (@messages team-id)]
        (t/is (uuid? row-id))
        (t/is (= [row-id] (:revision-ids file) (:revision-ids library)))
        (t/is (= 2 (:revn file) (:revn library)))
        (t/is (= [:file-change true changes] ((juxt :type :library-change :changes) file)))
        (t/is (= {:type :library-change :file-id file-id :profile-id profile-id
                  :session-id (:session-id file) :vern 0 :revn 2 :revision-ids [row-id]
                  :changes [rename]}
                 (dissoc library :modified-at)))))))

(t/deftest a-token-patch-is-an-edit-not-a-replay-certificate
  (let [{:keys [page-id profile-id file-id] :as ctx} (create-file)
        id       (uuid/next)
        changes  [(th/add-rect-change page-id id) (token-change page-id id)]
        request  {:commits [(th/editor-commit changes)]}
        next     {:commits [(th/editor-commit [{:type :mod-page :id page-id :name "Next"}])]}
        messages (atom [])]
    (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (swap! messages conj message))]
      (let [out  (th/command! (with-meta (params ctx :update-file-v2 request)
                                {:app.http/request (th/make-dummy-request :headers {"accept" "application/json"})}))
            row  (first (get-file-changes ctx))
            file (th/command-raw! {::th/type :get-file ::rpc/profile-id profile-id :id file-id})]
        (t/is (= 1 (get-in out [:result :saved-revn])))
        (t/is (= {:fill "brand.primary"} (get-in file [:data :pages-index page-id :objects id :applied-tokens])))
        (t/is (= changes (:changes row)))
        (t/is (= [changes] (mapv :changes @messages)))
        (t/is (not (contains? (first @messages) :changes-version)))
        (t/is (nil? (-> (th/db-get :file-data {:file-id file-id :id (:id row)}) :metadata db/decode-json-pgobject)))
        (t/is (= [1]
                 (mapv :revn (get-in (th/command! (with-meta (params ctx :update-file-v2 next)
                                                    {:app.http/request (th/make-dummy-request :headers {"accept" "application/json"})}))
                                     [:result :recovery :required]))))
        (t/is (= [1 2] (mapv :revn (get-in (save ctx next)
                                           [:result :recovery :required]))))))))

(t/deftest open-editor-values-are-not-instructions
  (let [{:keys [page-id] :as ctx} (create-file)
        id       (uuid/next)
        patch    {:type :patch-file-context :version 10}
        changes  [(th/add-rect-change page-id id)
                  {:type :mod-obj :page-id page-id :id id :historical-key patch
                   :operations [{:type :set :attr :custom-value :val patch}
                                {:type :assign :value {:custom-data patch}}]}
                  {:type :set-plugin-data :object-type :file :namespace :plugin
                   :key "test" :value "{\"type\":\"patch-file-context\"}"}]
        out      (save ctx {:commits [(th/editor-commit changes)]})]
    (t/is (= 1 (get-in out [:result :saved-revn])))
    (t/is (= changes (:changes (first (get-file-changes ctx)))))))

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
  (let [{:keys [page-id] :as ctx} (create-file)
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
              :recovery {:mode :none}
              :saved-revn 1
              :edit-matches-request true}
             (:result out)))
    (t/is (uuid? (:id row)))
    (t/is (not= (:id row) (:commit-id group)))
    (t/is (= redo (:changes row)))))

(t/deftest stores-the-shape-validation-marker-without-broadcasting-it
  (let [{:keys [file-id team-id page-id] :as ctx} (create-file :is-shared true)
        edit     (th/add-rect-change page-id (uuid/next))
        validate {:type :validate-shapes :page-id page-id :shape-ids [] :context "test"}
        changes  [edit validate]
        events   (atom [])
        out      (with-redefs [mbus/pub! (fn [_ & {:keys [topic message]}]
                                           (swap! events conj [topic message]))]
                   (save ctx {:commits [(th/editor-commit changes)]}))
        row      (first (get-file-changes ctx))
        payload  (th/db-get :file-data {:file-id file-id :id (:id row)})
        topics   (into {}
                       (keep (fn [[topic {:keys [type changes]}]]
                               (when (#{:file-change :library-change} type)
                                 [[topic type] changes])))
                       @events)]
    (t/is (th/success? out))
    (t/is (true? (get-in out [:result :edit-matches-request])))
    (t/is (= changes (:changes row)))
    (t/is (= changes (get-in (blob/decode (:data payload)) [:commits 0 :redo-changes])))
    (t/is (= {[file-id :file-change] [edit]
              [team-id :library-change] [edit]}
             topics))))

(t/deftest a-json-response-includes-the-complete-normalized-edit
  (let [{:keys [page-id] :as ctx} (create-file)
        group   (th/editor-commit [{:type :mod-page :id page-id :name "Requested"}])
        written [{:type :mod-page :id page-id :name "Normalized by the server"}]
        process @#'files-update/process-changes-and-validate
        out     (with-redefs [files-update/process-changes-and-validate
                              (fn [cfg file _ commits skip-validate]
                                (process cfg file written (assoc-in commits [0 :redo-changes] written)
                                         skip-validate))]
                  (th/command! (with-meta (params ctx :update-file-v2 {:commits [group]})
                                 {:app.http/request (th/make-dummy-request :headers {"accept" "application/json"})})))]
    (t/is (nil? (:error out)))
    (t/is (false? (get-in out [:result :edit-matches-request])))
    (t/is (= {:mode :none} (get-in out [:result :recovery])))
    (t/is (= 1 (get-in out [:result :saved-revn])))
    (t/is (= [{:type :patch-entry :section :pages-index :id page-id :op :modify
               :set {:name "Normalized by the server"}}]
             (get-in out [:result :effective-row :changes])))))

(t/deftest negotiated-normalization-confirms-a-different-edit-with-its-exact-result
  (let [{:keys [page-id] :as ctx} (create-file)
        group   (th/editor-commit [{:type :mod-page :id page-id :name "Requested"}])
        written [{:type :mod-page :id page-id :name "Normalized"}]
        process @#'files-update/process-changes-and-validate
        out     (with-redefs [files-update/process-changes-and-validate
                              (fn [cfg file _ commits skip-validate]
                                (process cfg file written (assoc-in commits [0 :redo-changes] written)
                                         skip-validate))]
                  (save ctx {:commits [group]}))
        row     (first (get-file-changes ctx))]
    (t/is (th/success? out))
    (t/is (= {:revn 0 :vern 0 :saved-revn 1 :written [{:revn 1 :id (:id row) :kind :edit}]
              :recovery {:mode :none} :edit-matches-request false
              :effective-row {:revn 1 :id (:id row) :vern 0 :changes (:changes row)}}
             (:result out)))
    (t/is (= [{:type :patch-entry :section :pages-index :id page-id :op :modify :set {:name "Normalized"}}]
             (:changes row)))))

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
        [validation & redo] (get-in canonical [:commits 0 :redo-changes])]
    (t/is (= 1 (:saved-revn result)))
    (t/is (= (vec corrupt) (vec (:changes (th/db-get :file-change where)))))
    (t/is (= marker validation))
    (t/is (= {:id (:id row) :revn 1 :vern 0 :changes (vec redo)}
             (:effective-row result)))
    (t/is (replay/valid-resolved-projection? (vec redo)))))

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
    (t/is (= {:revn 0 :vern 0 :saved-revn 1 :recovery {:mode :reload} :received-at received-at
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
    (th/db-insert! :file-change {:file-id file-id :revn 1 :kind fchanges/snapshot-kind :label "Snapshot"})
    (th/db-update! :file-change {:changes nil} {:file-id file-id :id (:id row)})
    (t/is (some? (:storage-object-id (th/db-get :file-data {:file-id file-id :id (:id row)}))))
    (with-redefs [fdata/get-inline-revision-bytes (fn [& _] (throw (AssertionError. "Unexpected payload read")))
                  fdata/get-offloaded-revision-bytes (fn [& _] (throw (AssertionError. "Unexpected payload read")))
                  sto/get-object-bytes-bounded (fn [& _] (throw (AssertionError. "Unexpected download")))
                  blob/decode-bounded (fn [& _] (throw (AssertionError. "Unexpected decoding")))]
      (let [out (binding [cf/flags (disj cf/flags :file-catch-up)]
                  (save ctx {:commits [(group "Second")]}))]
        (t/is (nil? (:error out)))
        (t/is (= (assoc recent :mode :wait) (get-in out [:result :recovery])))
        (t/is (not (contains? (:result out) :lagged)))
        (let [second-row (-> out :result :written peek (select-keys [:id :revn]))
              out        (binding [cf/flags (conj cf/flags :file-catch-up)]
                           (save ctx {:revn 1 :commits [(group "Third")]}))]
          (t/is (nil? (:error out)))
          (t/is (= {:mode :catch-up :since 1 :until 2 :required [second-row]}
                   (get-in out [:result :recovery])))
          (t/is (= 3 (get-in out [:result :saved-revn])))
          (t/is (not (contains? (:result out) :lagged))))))))

(t/deftest save-recovery-requires-the-catch-up-boundary
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        group (fn [name] (th/editor-commit [{:type :mod-page :id page-id :name name}]))]
    (save ctx {:commits [(group "First")]})
    (delete-boundary file-id)
    (binding [cf/flags (conj cf/flags :file-catch-up)]
      (let [out (save ctx {:commits [(group "Second")]})]
        (t/is (= 2 (get-in out [:result :saved-revn])))
        (t/is (= :reload (get-in out [:result :recovery :mode])))))))

(t/deftest save-recovery-rejects-a-boundary-from-another-vern
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        group (fn [name] (th/editor-commit [{:type :mod-page :id page-id :name name}]))]
    (save ctx {:commits [(group "First")]})
    (th/db-update! :file {:vern 11} {:id file-id})
    (binding [cf/flags (conj cf/flags :file-catch-up)]
      (let [out (save ctx {:vern 11 :commits [(group "Second")]})]
        (t/is (= 2 (get-in out [:result :saved-revn])))
        (t/is (= :reload (get-in out [:result :recovery :mode])))))))

(t/deftest identifies-all-predecessors-even-when-one-is-too-old-for-catch-up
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
            (t/is (= 4 (get-in out [:result :saved-revn])))))))))

(t/deftest save-recovery-uses-kind-to-distinguish-revisions-from-snapshots
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        group    (fn [name] (th/editor-commit [{:type :mod-page :id page-id :name name}]))
        revision (-> (save ctx {:commits [(group "First")]}) :result :written peek)]
    ;; An old snapshot can have no label and share a revn with a revision.
    (th/db-insert! :file-change {:file-id file-id :id (uuid/next)
                                 :revn 1 :kind fchanges/snapshot-kind})
    (binding [cf/flags (disj cf/flags :file-catch-up)]
      (t/testing "the unlabeled snapshot does not invalidate the proof"
        (let [out (save ctx {:commits [(group "Second")]})]
          (t/is (= {:mode :wait :since 0 :until 1 :required [(select-keys revision [:id :revn])]}
                   (get-in out [:result :recovery])))
          (t/is (= 2 (get-in out [:result :saved-revn])))))
      (th/db-delete! :file-change {:file-id file-id :id (:id revision)})
      (t/testing "neither the snapshot nor a later revision fills the gap"
        (let [out (save ctx {:commits [(group "Third")]})]
          (t/is (= {:mode :reload} (get-in out [:result :recovery])))
          (t/is (= 3 (get-in out [:result :saved-revn]))))))))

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
        (t/is (= 2 (get-in out [:result :saved-revn]) (:revn (th/db-get :file {:id file-id}))))))))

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
    (t/is (= 2 (:saved-revn result) (:revn (th/db-get :file {:id file-id}))))
    (t/is (= date (:received-at result)))
    (t/is (not (contains? result :effective-row)))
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
      (t/is (= 3 (get-in out [:result :saved-revn])))
      (t/is (ct/inst? (get-in out [:result :received-at])))
      (t/is (= {:mode :reload} (get-in out [:result :recovery]))))))

(t/deftest oversized-backlog-does-not-read-history-in-either-save-rpc
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        rename-page (fn [name] [{:type :mod-page :id page-id :name name}])
        v2-redo     (rename-page "Saved by v2")
        v1-redo     (rename-page "Saved by v1")
        total       600
        exec        db/exec!]
    (th/db-exec! ["INSERT INTO file_change (file_id, session_id, revn, kind, changes)
                   SELECT ?, ?, n, ?, ? FROM generate_series(1, ?) AS n"
                  file-id (uuid/next) fchanges/revision-kind (byte-array [0 99 0 0 0 0]) total])
    (th/db-update! :file {:revn total} {:id file-id})
    (binding [cf/flags (disj cf/flags :file-catch-up)]
      (with-redefs [db/exec! (fn [conn [sql :as query] & opts]
                               (when (= sql @#'files-update/sql:revisions-for-save-recovery)
                                 (throw (AssertionError. "Unexpected predecessor query")))
                               (apply exec conn query opts))]
        (let [v2 (:result (save ctx {:revn 0 :commits [(th/editor-commit v2-redo)]}))]
          (t/is (= {:mode :reload} (:recovery v2)))
          (t/is (= (inc total) (:saved-revn v2)))
          (t/is (not (contains? v2 :lagged))))
        (let [v1 (:result (save ctx :update-file {:revn 0 :changes v1-redo}))]
          (t/is (= {:revn (inc total) :reload true :lagged []} v1))
          (t/is (= (+ total 2) (:revn (th/db-get :file {:id file-id})))))))))

(t/deftest with-128-predecessors-the-post-proves-the-range-but-does-not-offer-catch-up
  (let [{:keys [file-id page-id] :as ctx} (create-file)]
    (th/db-exec! ["INSERT INTO file_change (file_id, session_id, revn, kind, changes)
                   SELECT ?, ?, n, ?, ? FROM generate_series(1, 128) AS n"
                  file-id (uuid/next) fchanges/revision-kind (blob/encode [])])
    (th/db-update! :file {:revn 128} {:id file-id})
    (let [out (binding [cf/flags (conj cf/flags :file-catch-up)]
                (save ctx {:commits [(th/editor-commit [{:type :mod-page :id page-id :name "Saved"}])]}))
          recovery (get-in out [:result :recovery])]
      (t/is (= 129 (get-in out [:result :saved-revn])))
      (t/is (= {:mode :reload :since 0 :until 128} (dissoc recovery :required)))
      (t/is (= (range 1 129) (map :revn (:required recovery))))
      (t/is (every? uuid? (map :id (:required recovery)))))))

(t/deftest saves-the-commits-before-the-first-invalid-one
  (let [{:keys [page-id] :as ctx} (create-file)
        shape-a  (uuid/next)
        shape-c  (uuid/next)
        commit-1 (th/editor-commit [(th/add-rect-change page-id shape-a)])
        commit-2 (th/editor-commit [(break-parent page-id shape-a)])
        commit-3 (th/editor-commit [(th/add-rect-change page-id shape-c)])
        out      (save ctx {:commits [commit-1 commit-2 commit-3]})]

    (t/is (nil? (:error out)))

    (t/testing "the response names the rejected commits and the failure"
      (let [rejected (-> out :result :rejected)]
        (t/is (= [(:commit-id commit-2) (:commit-id commit-3)] (:commit-ids rejected)))
        (t/is (= (:commit-id commit-2) (:failed-commit-id rejected)))
        (t/is (= :validation (-> rejected :error :type)))
        (t/is (= :referential-integrity (-> rejected :error :code)))))

    (t/testing "the change log holds the accepted commit only"
      (let [rows (get-file-changes ctx)]
        (t/is (= 1 (count rows)))
        (t/is (= [{:id (:id (first rows)) :revn 1 :kind :edit}]
                 (get-in out [:result :written])))
        (t/is (= 1 (:revn (first rows))))
        (t/is (= (:changes (first rows)) (get-in out [:result :effective-row :changes])))))))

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
                (params ctx :update-file-v2
                        {:commits [(th/editor-commit redo)]}))]

    (t/testing "the audit log, the webhooks and the telemetry see one event"
      (t/is (= "update-file" (::audit/name (meta result)))))

    (t/testing "the event keeps the props the command replaces"
      (t/is (some? (::audit/replace-props (meta result)))))))

(t/deftest declares-the-same-limits-as-the-old-command
  (t/testing "the concurrency limiter is shared, so both commands queue together"
    (t/is (= (::climit/id (mdata-of :update-file))
             (::climit/id (mdata-of :update-file-v2)))))

  (t/testing "the rate limiter keeps one bucket and one counter per profile"
    (t/is (= "update-file" (::rlimit/method (mdata-of :update-file-v2))))))
