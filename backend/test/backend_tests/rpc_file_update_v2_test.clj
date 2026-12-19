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
   [app.common.features :as cfeat]
   [app.common.files.revision-commits :as rc]
   [app.common.time :as ct]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.file-changes :as fchanges]
   [app.loggers.audit :as audit]
   [app.msgbus :as mbus]
   [app.rpc :as-alias rpc]
   [app.rpc.climit :as-alias climit]
   [app.rpc.commands.files-update :as files-update]
   [app.rpc.rlimit :as-alias rlimit]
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
  ([] (create-file false))
  ([shared]
   (let [profile (th/create-profile* 1)
         file    (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared shared})]
     {:profile-id (:id profile)
      :file-id    (:id file)
      :team-id    (:default-team-id profile)
      :page-id    (-> file :data :pages first)})))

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
    (t/is (= 1 (get-in saved [:result :saved-revn])))
    ;; Check the shape schema without the separate referential check.
    (with-redefs [cf/flags (disj cf/flags :file-validation)]
      (let [edit (assoc modify :operations [{:type :set :attr :component-file :val nil}])
            out  (save ctx {:revn 1 :commits [(th/editor-commit [edit] 1)]})]
        (t/is (= :data-validation (get-in out [:result :rejected :error :code])))
        (t/is (= 1 (:revn (th/db-get :file {:id file-id}))))
        (t/is (= [1] (mapv :revn (get-file-changes ctx))))
        (t/is (= 1 (count (th/db-query :file-data {:file-id file-id :type "revision"}))))))
    (let [edit  (assoc modify :operations [{:type :set :attr :blocked :val true}])
          out   (save ctx {:revn 1 :commits [(th/editor-commit [edit] 1)]})
          file  (bfc/get-file th/*system* file-id :realize? true)
          shape (get-in file [:data :pages-index page-id :objects shape-id])]
      (t/is (= 2 (get-in out [:result :saved-revn])))
      (t/is (true? (:blocked shape)))
      (t/is (= link (select-keys shape [:component-id :component-file]))))))

(t/deftest requires-base-revn
  (request-with-invalid-commit #(dissoc % :base-revn)))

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
                                        (apply exec conn query opts))
                             files-update/get-lagged-changes
                             (fn [& _] (throw (ex-info "Unexpected lagged changes" {})))]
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

(t/deftest update-file-v2-mirrors-the-persisted-head-to-main
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        commit (th/editor-commit [{:type :mod-page :id page-id :name "Renamed"}])]
    (th/db-update! :file {:vern 11} {:id file-id})
    (let [out  (save ctx {:vern 11 :commits [commit]})
          file (th/db-get :file {:id file-id})
          main (th/db-get :file-branch {:file-id file-id :id uuid/zero})]
      (t/is (th/success? out))
      (t/is (= 1 (:revn file)))
      (t/is (= (select-keys file [:revn :vern])
               (select-keys main [:revn :vern]))))))

(t/deftest stores-the-shape-validation-marker-without-broadcasting-it
  (let [{:keys [file-id team-id page-id] :as ctx} (create-file true)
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

(t/deftest reports-when-the-written-edit-differs-from-the-request
  (let [{:keys [page-id] :as ctx} (create-file)
        group   (th/editor-commit [{:type :mod-page :id page-id :name "Requested"}])
        written [{:type :mod-page :id page-id :name "Normalized by the server"}]
        process @#'files-update/process-changes-and-validate
        out     (with-redefs [files-update/process-changes-and-validate
                              (fn [cfg file _ commits skip-validate]
                                (process cfg file written (assoc-in commits [0 :redo-changes] written)
                                         skip-validate))]
                  (save ctx {:commits [group]}))]
    (t/is (nil? (:error out)))
    (t/is (false? (get-in out [:result :edit-matches-request])))
    (t/is (= {:mode :none} (get-in out [:result :recovery])))
    (t/is (= written (:changes (first (get-file-changes ctx)))))))

(t/deftest v2-proves-recent-predecessors-without-reading-their-redo
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        group   (fn [name] (th/editor-commit [{:type :mod-page :id page-id :name name}]))
        first   (:result (save ctx {:commits [(group "First")]}))
        row     (-> first :written peek (select-keys [:id :revn]))
        recent  {:since 0 :until 1 :required [row]}]
    (th/insert-history {:file-id file-id :revn 1 :kind fchanges/snapshot-kind :label "Snapshot"})
    (th/db-update! :file-change {:changes (byte-array 10)} {:file-id file-id :id (:id row)})
    (with-redefs [files-update/get-lagged-changes
                  (fn [& _] (throw (ex-info "Unexpected lagged changes" {})))]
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
    (th/insert-history {:file-id file-id :revn 1 :kind fchanges/snapshot-kind})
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

(t/deftest save-recovery-proves-only-default-branch-predecessors
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        commit    (fn [name] (th/editor-commit [{:type :mod-page :id page-id :name name}]))
        branch-id (uuid/next)
        first-out (save ctx {:commits [(commit "First edit")]})
        revision  (-> first-out :result :written peek (select-keys [:id :revn]))]
    (t/is (= 1 (get-in first-out [:result :saved-revn])))
    (th/db-insert! :file-branch {:file-id file-id :id branch-id :name "Other" :revn 1 :vern 0})
    (th/insert-history {:file-id file-id :branch-id branch-id
                        :revn 1 :kind fchanges/revision-kind})
    (let [out (binding [cf/flags (disj cf/flags :file-catch-up)]
                (save ctx {:commits [(commit "Second edit")]}))]
      (t/is (= {:mode :wait :since 0 :until 1 :required [revision]}
               (get-in out [:result :recovery])))
      (t/is (= 2 (get-in out [:result :saved-revn]))))))

(t/deftest save-recovery-does-not-fill-a-default-branch-gap-with-another-branch
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        commit    (fn [name] (th/editor-commit [{:type :mod-page :id page-id :name name}]))
        branch-id (uuid/next)
        first-out (save ctx {:commits [(commit "First edit")]})
        revision  (-> first-out :result :written peek)]
    (t/is (= 1 (get-in first-out [:result :saved-revn])))
    (th/db-insert! :file-branch {:file-id file-id :id branch-id :name "Other" :revn 1 :vern 0})
    (th/db-update! :file-change {:branch-id branch-id} {:file-id file-id :id (:id revision)})
    (let [out (binding [cf/flags (disj cf/flags :file-catch-up)]
                (save ctx {:commits [(commit "Second edit")]}))]
      (t/is (= {:mode :reload} (get-in out [:result :recovery])))
      (t/is (= 2 (get-in out [:result :saved-revn]))))))

(t/deftest oversized-backlog-does-not-read-history-in-v2-but-v1-still-returns-it
  (let [{:keys [file-id page-id] :as ctx} (create-file)
        rename-page (fn [name] [{:type :mod-page :id page-id :name name}])
        old-first   (rename-page "Historical first revision")
        old-second  (rename-page "Historical second revision")
        old         (rename-page "Historical")
        v2-redo     (rename-page "Saved by v2")
        v1-redo     (rename-page "Saved by v1")
        total       600
        now         (ct/now)
        exec        db/exec!
        ;; Revision 2 predates revision 1; the rest follow revision order.
        history     (th/db-exec!
                     ["WITH history AS (
                          INSERT INTO file_change (file_id, session_id, revn, created_at, kind, changes)
                       SELECT ?, ?, n, now() - interval '48 hours'
                                      + (CASE n WHEN 1 THEN 2 WHEN 2 THEN 1 ELSE n END) * interval '1 millisecond',
                              ?, CASE n WHEN 1 THEN ?::bytea WHEN 2 THEN ?::bytea ELSE ?::bytea END
                         FROM generate_series(1, ?) AS n
                        RETURNING file_id, id, revn
                       ), payload AS (
                         INSERT INTO file_data (file_id, id, type, backend, data)
                         SELECT file_id, id, 'revision', 'db',
                                CASE revn WHEN 1 THEN ?::bytea WHEN 2 THEN ?::bytea ELSE ?::bytea END
                           FROM history
                       )
                       SELECT id, revn FROM history"
                      file-id (uuid/next) fchanges/revision-kind
                      (blob/encode old-first) (blob/encode old-second) (blob/encode old) total
                      (blob/encode (th/revision-payload old-first))
                      (blob/encode (th/revision-payload old-second))
                      (blob/encode (th/revision-payload old))])
        history-ids (into {} (map (juxt :revn :id)) history)]
    (th/db-update! :file {:revn total} {:id file-id})
    (binding [cf/flags (disj cf/flags :file-catch-up)]
      (let [v2-out (binding [ct/*clock* (ct/fixed-clock now)]
                     (with-redefs [db/exec! (fn [conn [sql :as query] & opts]
                                              (when (= sql @#'files-update/sql:revisions-for-save-recovery)
                                                (throw (ex-info "Unexpected predecessor query" {})))
                                              (apply exec conn query opts))
                                   files-update/get-lagged-changes
                                   (fn [& _] (throw (ex-info "Unexpected lagged changes" {})))]
                       (save ctx {:revn 0 :commits [(th/editor-commit v2-redo)]})))
            v2     (:result v2-out)]
        (t/is (nil? (:error v2-out)))
        (t/is (= {:mode :reload} (:recovery v2)))
        (t/is (= (inc total) (:saved-revn v2)))
        (t/is (not (contains? v2 :lagged)))

        (let [out  (binding [ct/*clock* (ct/fixed-clock (ct/plus now 1))]
                     (save ctx :update-file {:revn 0 :changes v1-redo}))
              rows (get-in out [:result :lagged])]
          (t/is (nil? (:error out)))
          (t/is (= #{:revn :lagged} (set (keys (:result out)))))
          (t/is (= (concat [2 1] (range 3 (+ total 3))) (map :revn rows)))
          (t/is (= [[(history-ids 2) old-second] [(history-ids 1) old-first]]
                   (mapv (juxt :id :changes) (take 2 rows))))
          (t/is (= (repeat (- total 2) old) (map :changes (take (- total 2) (drop 2 rows)))))
          (t/is (= [v2-redo v1-redo] (mapv :changes (drop total rows))))
          (t/is (= [{:id (get-in rows [total :id]) :revn (inc total) :kind :edit}]
                   (:written v2))))))))

(t/deftest with-128-predecessors-the-post-proves-the-range-but-does-not-offer-catch-up
  (let [{:keys [file-id page-id] :as ctx} (create-file)]
    (th/db-exec! ["WITH history AS (
                     INSERT INTO file_change (file_id, session_id, revn, kind)
                     SELECT ?, ?, n, ? FROM generate_series(1, 128) AS n
                     RETURNING file_id, id
                   )
                   INSERT INTO file_data (file_id, id, type, backend, data)
                   SELECT file_id, id, 'revision', 'db', ? FROM history"
                  file-id (uuid/next) fchanges/revision-kind (blob/encode (th/revision-payload []))])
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
        (t/is (= {:revn 0 :vern 0 :saved-revn 1 :recovery {:mode :none}
                  :written [{:id (:id (first rows)) :revn 1 :kind :edit}]}
                 (dissoc (:result out) :rejected)))
        (t/is (= 1 (:revn (first rows))))
        (t/is (= (:changes commit-1) (:changes (first rows))))))))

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
