;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-equivalence
  "S6 only. The isolated runner owns the test system and the strict flags."
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.files.changes :as cpc]
   [app.common.files.repair :as cfr]
   [app.common.files.validate :as cfv]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.time :as ct]
   [app.common.types.file :as ctf]
   [app.common.types.tokens-lib :as ctob]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.rpc :as-alias rpc]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [clojure.core.protocols :as cp]
   [clojure.set :as set]
   [clojure.test :as t]
   [clojure.walk :as walk])
  (:import
   java.io.IOException))

(def ^:dynamic *variants* {:original {} :aa {}})

(t/use-fixtures :each thi/test-fixture)

(defn- differences
  "Report the differing observations without printing whole files or schemas."
  [original candidate]
  (into #{} (filter #(not= (find original %) (find candidate %)))
        (concat (keys original) (keys candidate))))

(defn- compare-variants
  [run check-original]
  (t/is (= {} (:original *variants*)))
  (t/is (> (count *variants*) 1))
  (let [original (run {})]
    (check-original original)
    (doseq [[variant bindings] (dissoc *variants* :original)]
      (t/testing (name variant)
        (t/is (= #{} (differences original (run bindings))))))))

(defn- set-attr
  [page id attr value]
  {:type :mod-obj :page-id page :id id
   :operations [{:type :set :attr attr :val value}]})

;; Validator inputs are post-edit files. Encode once so a fresh decode keeps
;; all IDs (including those inside hints), timestamps and traversal order.
(defn- capture
  [f]
  (try
    {:value (f)}
    (catch clojure.lang.ExceptionInfo cause
      {:message (ex-message cause) :error (ex-data cause)})))

(defn- comparable-file
  "TokensLib has identity equality. Compare all three fields across decodes."
  [file]
  (cond-> file
    (ctob/tokens-lib? (get-in file [:data :tokens-lib]))
    (update-in [:data :tokens-lib] #(vector (type %) (cp/datafy %)))))

(defn- validate
  [input repair]
  ;; These are independent observations, not successive stages of one save.
  ;; A page walk must not populate the ObjectsMap cache for another check.
  (letfn [(observe [f]
            (apply f (blob/decode input)))
          (check-schema [file _ changes]
            (comparable-file (cfv/validate-file-schema-affected! file changes)))
          (run-repair [file libraries changes]
            (cfr/repair-file-until-valid
             file libraries
             (fn [current applied]
               (cfv/validate-file-affected current libraries (into applied changes)))))]
    (cond-> {:errors (observe cfv/validate-file-affected)
             :strict (capture #(observe cfv/validate-file-affected!))
             :schema (capture #(observe check-schema))}
      repair (assoc :repair (observe run-repair)))))

(defn- check-validator
  [file changes codes & {:keys [schema-error repair libraries] :or {libraries {}}}]
  (let [input (blob/encode [file libraries changes])
        run   (fn [bindings]
                (with-redefs-fn bindings #(validate input repair)))]
    (binding [ct/*clock* (ct/fixed-clock (ct/now))]
      (compare-variants
       run
       (fn [{:keys [errors strict schema] :as original}]
         (t/is (= codes (some->> errors (mapv :code))))
         (if errors
           (do
             (t/is (= :referential-integrity (get-in strict [:error :code])))
             (t/is (= errors (get-in strict [:error :details]))))
           (t/is (= {:value nil} strict)))
         (if schema-error
           (t/is (= :data-validation (get-in schema [:error :code])))
           (t/is (= {:value (comparable-file (first (blob/decode input)))} schema)))
         (when repair
           (t/is (seq (get-in original [:repair :changes])))
           (t/is (nil? (get-in original [:repair :errors])))))))))

(defn- damage
  [file changes]
  (thf/apply-changes file {:redo-changes changes} :validate? false))

(defn- broken-page
  []
  (let [file (thf/sample-file :file :page-label :page)]
    (damage file [(set-attr (thi/id :page) uuid/zero :shapes [(uuid/next)])])))

(t/deftest ignores-referential-damage-without-components-v2
  (let [file (update (broken-page) :features disj "components/v2")]
    (check-validator file [{:type :mod-page :id (thi/id :page) :name "Page"}] nil)))

(t/deftest empty-changes-skip-a-damaged-page
  (check-validator (broken-page) [] nil))

(t/deftest neither-validator-visits-an-untouched-damaged-page
  (let [file    (-> (broken-page)
                    (assoc-in [:data :pages-index (thi/id :page) :name] 42)
                    (thf/add-sample-page :other))
        changes [(th/add-rect-change (thi/id :other) (uuid/next))]]
    (check-validator (damage file changes) changes nil)))

(t/deftest schema-rejects-a-touched-page-with-an-invalid-name
  (let [file    (thf/sample-file :file :page-label :page)
        file    (assoc-in file [:data :pages-index (thi/id :page) :name] 42)
        changes [(th/add-rect-change (thi/id :page) (uuid/next))]]
    (check-validator (damage file changes) changes nil :schema-error true)))

(t/deftest new-page-uses-the-embedded-id-and-preserves-repeated-errors
  (let [file    (thf/sample-file :file)
        missing (uuid/next)
        page    (assoc-in (thf/sample-page :new) [:objects uuid/zero :shapes]
                          [missing missing (uuid/next)])
        changes [{:type :add-page :id (uuid/next) :page page}]]
    (check-validator (damage file changes) changes
                     [:duplicated-children :child-not-found :child-not-found :child-not-found])))

(t/deftest restoring-a-component-checks-both-its-page-and-its-missing-main
  (let [file      (-> (thf/sample-file :file :page-label :page)
                      (tho/add-simple-component :component :main :child))
        component (thi/id :component)
        page      (thi/id :page)
        deleted   (damage file [{:type :del-component :id component}
                                {:type :del-obj :id (thi/id :main) :page-id page}
                                (set-attr page uuid/zero :shapes [(uuid/next)])])
        changes   [{:type :restore-component :id component :page-id page}]]
    (check-validator (damage deleted changes) changes [:child-not-found :component-main-not-found])))

(t/deftest mixed-changes-check-the-page-before-the-component
  (let [file    (thf/sample-file :file :page-label :page)
        page    (thi/id :page)
        changes [{:type :add-component :id (uuid/next) :name "Missing" :path ""
                  :main-instance-id (uuid/next) :main-instance-page page}
                 (set-attr page uuid/zero :shapes [(uuid/next)])]]
    (check-validator (damage file changes) changes [:child-not-found :component-main-not-found])))

(t/deftest editing-a-copy-resolves-its-main-in-a-library
  (let [library (-> (thf/sample-file :library :page-label :source)
                    (tho/add-simple-component :component :main :child))
        file    (-> (thf/sample-file :file :page-label :page)
                    (thc/instantiate-component :component :copy :library library))
        changes [(set-attr (thi/id :page) (thi/id :copy) :name "Edited")]
        edited  (update file :data cpc/process-changes changes)]
    (check-validator edited changes nil :libraries {(:id library) library})))

(t/deftest editing-a-copy-finds-and-repairs-a-lost-main-on-another-page
  (let [file    (-> (thf/sample-file :file :page-label :page)
                    (tho/add-simple-component :component :main :child)
                    (thf/add-sample-page :other)
                    (thc/instantiate-component :component :copy)
                    (thc/update-component :component :main-instance-id (uuid/next)))
        changes [(set-attr (thi/id :other) (thi/id :copy) :name "Edited")]]
    (check-validator (damage file changes) changes [:ref-shape-not-found] :repair true)))

(defn- nested-copy
  []
  (-> (thf/sample-file :file :page-label :page)
      (tho/add-nested-component-with-copy :inner :main :child :outer :container :nested :copy)))

(defn- page-edit
  []
  [{:type :mod-page :id (thi/id :page) :name "Edited"}])

(t/deftest nested-copy-uses-the-outer-main-before-the-inner-component
  (check-validator (nested-copy) (page-edit) nil))

(t/deftest swapped-copy-finds-the-new-main-in-the-second-head
  (let [file (-> (nested-copy)
                 (tho/add-simple-component :third :other :leaf)
                 (tho/swap-component-in-first-child :copy :third))]
    (check-validator file (page-edit) nil)))

(t/deftest missing-swap-slot-uses-the-parent-reference-for-repair
  (let [file    (-> (nested-copy)
                    (tho/add-simple-component :third :other :leaf)
                    (tho/swap-component-in-first-child :copy :third))
        child   (first (get-in (thf/current-page file) [:objects (thi/id :copy) :shapes]))
        changes [(set-attr (thi/id :page) child :touched nil)]]
    (check-validator (damage file changes) changes [:missing-slot] :repair true)))

(t/deftest reordered-subheads-are-not-swaps
  (let [file    (-> (thf/sample-file :file :page-label :page)
                    (tho/add-simple-component :inner :main :child)
                    (tho/add-frame :container)
                    (thc/instantiate-component :inner :left :parent-label :container)
                    (thc/instantiate-component :inner :right :parent-label :container)
                    (thc/make-component :outer :container)
                    (thc/instantiate-component :outer :copy))
        ids     (get-in (thf/current-page file) [:objects (thi/id :copy) :shapes])
        changes [(set-attr (thi/id :page) (thi/id :copy) :shapes (vec (reverse ids)))]
        edited  (damage file changes)]
    (t/is (= (reverse ids) (get-in (thf/current-page edited) [:objects (thi/id :copy) :shapes])))
    (check-validator edited changes nil)))

(t/deftest detached-library-does-not-invent-a-component
  (let [library (-> (thf/sample-file :library :page-label :source)
                    (tho/add-simple-component :component :main :child))
        file    (-> (thf/sample-file :file :page-label :page)
                    (thc/instantiate-component :component :copy :library library))]
    (check-validator file (page-edit) nil)))

;; Observe the actual resolver inside the validator's descent. Synthetic deleted
;; components can share a target ID but return distinguishable shapes.
(defn- inspect-resolution
  [opts]
  (let [outer   (uuid/next)
        inner   (uuid/next)
        ref-id  (uuid/next)
        file-id (uuid/next)
        head    (fn [id parent]
                  {:id id :parent-id parent :frame-id parent :type :frame
                   :component-id id :component-file file-id :shape-ref ref-id})
        top     (assoc (head outer uuid/zero) :component-root true :shapes [inner])
        sub     (cond-> (head inner outer)
                  (:main opts) (assoc :main-instance true :shape-ref nil)
                  (:broken opts) (assoc :parent-id uuid/zero))
        root    {:id uuid/zero :parent-id uuid/zero :type :frame
                 :shapes (if (:orphan opts) [] [outer])}
        page    {:id (uuid/next) :objects {uuid/zero root outer top inner sub}}
        deleted (fn [id]
                  {:id id :deleted true :objects {ref-id {:id ref-id :source id}}})
        file    {:id file-id :features #{"components/v2"}
                 :data {:id file-id :pages [(:id page)] :pages-index {(:id page) page}
                        :components {outer (cond-> (deleted outer) (:miss opts) (assoc :objects {}))
                                     inner (deleted inner)}}}
        run     (fn [bindings]
                  (let [seen  (volatile! [])
                        probe (fn [shape f p]
                                (when (= inner (:id shape))
                                  (let [target (#'cfv/find-ref-shape* f p {} shape)
                                        parent (#'cfv/find-ref-shape* f p {} top)
                                        direct (ctf/find-ref-shape f p {} shape :include-deleted? true :with-context? true)]
                                    (vswap! seen conj [(:source target) (:source parent)
                                                       (:source direct) (get-in (meta direct) [:file :id])]))))]
                    (with-redefs-fn (assoc bindings #'cfv/check-geometry probe)
                      #(if (:single opts)
                         (cfv/validate-shape outer file page {})
                         (cfv/validate-file file {})))
                    {:seen @seen}))
        source  (cond (:main opts) nil (or (:miss opts) (:broken opts)) inner :else outer)
        result  [source (when-not (:miss opts) outer) source (when source file-id)]]
    ;; A child listed under the wrong parent is also checked as an orphan.
    (compare-variants run #(t/is (= (if (:broken opts) [result result] [result]) (:seen %))))))

(t/deftest deleted-outer-component-wins-over-a-nested-match
  (inspect-resolution {}))

(t/deftest nested-head-includes-itself-after-an-outer-miss
  (inspect-resolution {:miss true}))

(t/deftest nested-main-without-shape-ref-resolves-to-nil
  (inspect-resolution {:main true}))

(t/deftest wrong-declared-parent-invalidates-the-descent
  (inspect-resolution {:broken true}))

(t/deftest orphan-subtrees-use-declared-parents
  (inspect-resolution {:orphan true}))

(t/deftest individual-shape-validation-keeps-the-original-resolution
  (inspect-resolution {:single true}))

(t/deftest comparator-detects-altered-repair-arguments
  (let [file     (broken-page)
        original (validate (blob/encode [file {} (page-edit)]) false)
        altered  (assoc-in original [:errors 0 :args :child-id] (uuid/next))]
    (t/is (= :child-not-found (get-in original [:errors 0 :code])))
    (t/is (= #{:errors} (differences original altered)))))

;; The page and shape IDs are file-local. Keep them identical across saves;
;; only the owning file, revision, system commits and copied media get new IDs.
(def ^:private page-id (th/mk-uuid "s6-page"))
(def ^:private rect-a (th/mk-uuid "s6-a"))
(def ^:private rect-b (th/mk-uuid "s6-b"))
(def ^:private missing-id (th/mk-uuid "s6-missing"))

(defn- commit
  [& changes]
  (th/editor-commit changes))

(defn- create-file
  [profile]
  (th/create-file* (uuid/next)
                   {:name "S6"
                    :profile-id (:id profile)
                    :project-id (:default-project-id profile)
                    :page-id page-id
                    :features (conj (cfeat/get-enabled-features cf/flags)
                                    "fdata/pointer-map" "fdata/objects-map")}))

(defn- create-image
  [profile]
  (let [source  (create-file profile)
        storage (uuid/next)]
    (th/db-insert! :storage-object {:id storage :size 100 :backend "test"})
    (th/create-file-media-object* {:file-id (:id source) :media-id storage :mtype "image/jpeg"})))

(defn- fill
  [image]
  (set-attr page-id rect-b :fills
            [{:fill-opacity 1 :fill-image (select-keys image [:id :width :height :mtype])}]))

(defn- seed-file
  [profile {:keys [broken-frame invalid-page]}]
  (let [file-id (:id (create-file profile))
        file    (bfc/get-file th/*system* file-id :realize? true)
        seeded  (cond-> (thf/apply-changes file {:redo-changes [(th/add-rect-change page-id rect-a)
                                                                (th/add-rect-change page-id rect-b)]})
                  broken-frame (damage [(set-attr page-id rect-a :frame-id missing-id)])
                  ;; The change processor refuses non-string page names.
                  invalid-page (assoc-in [:data :pages-index page-id :name] 42))]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (fdata/with-tracked-pointers cfg
                    (bfc/update-file! cfg seeded))))
    file-id))

(defn- get-fragments
  [file-id]
  (into #{} (map :id)
        (th/db-query :file-data {:file-id file-id :type "fragment"} {::db/remove-deleted false})))

(defn- get-state
  [file-id]
  (let [file (bfc/get-file th/*system* file-id :migrate? false)]
    {:stored    (select-keys (fdata/realize th/*system* file) [:revn :vern :version :features :data])
     :pointers  (fdata/get-used-pointer-ids (:data file))
     :fragments (get-fragments file-id)}))

(defn- get-history
  [file-id]
  (let [opts     {::db/remove-deleted false}
        rows     (sort-by :revn (th/db-query :file-change {:file-id file-id} opts))
        payloads (th/db-query :file-data {:file-id file-id :type "revision"} opts)
        by-id    (into {} (map (juxt :id identity)) payloads)]
    (t/is (= (frequencies (map :id rows)) (frequencies (map :id payloads))))
    (t/is (= (mapv :created-at rows) (mapv (comp :created-at by-id :id) rows)))
    (t/is (every? (comp nil? :deleted-at) (concat rows payloads)))
    (mapv (fn [row]
            (-> (select-keys row [:id :kind :revn :session-id :profile-id :version :changes])
                (update :changes blob/decode)
                (assoc :payload (blob/decode (:data (by-id (:id row)))))))
          rows)))

(defn- normalize
  [{:keys [history media] :as observation} file-id]
  (let [row     (first history)
        commits (get-in row [:payload :commits])
        system  (into {} (keep (fn [{:keys [id tags]}]
                                 (when (#{[:derived/repair] [:derived/media-relink]} tags)
                                   [id (first tags)])))
                      commits)
        aliases (cond-> (assoc system file-id ::file)
                  row (assoc (:id row) ::revision)
                  (seq media) (assoc (:id (first media)) ::linked-image))]
    (t/is (every? uuid? (keys aliases)))
    (t/is (apply distinct? file-id (concat (map :id history) (map :id commits) (map :id media))))
    (walk/postwalk-replace aliases observation)))

(defn- save
  [profile commits {:keys [fail-read] :as opts} bindings]
  (let [file-id  (seed-file profile opts)
        before   (get-state file-id)
        params   {::th/type :update-file-v2
                  ::rpc/profile-id (:id profile)
                  :id file-id :revn 0 :vern 0
                  :session-id (th/mk-uuid "s6-session")
                  :features cfeat/supported-features
                  :commits (blob/decode commits)}
        bindings (cond-> bindings
                   fail-read (assoc #'fdata/load-pointer
                                    (fn [_ _ _] (throw (IOException. "S6 read failure")))))
        out      (with-redefs-fn bindings #(th/command! params))
        after    (get-state file-id)
        history  (get-history file-id)
        media    (th/db-query :file-media-object {:file-id file-id} {::db/remove-deleted false})
        new-ids  (set/difference (:fragments after) (:fragments before))
        live-ids (set/difference (:pointers after) (:pointers before))
        extra    (set/difference new-ids live-ids)
        pages    (mapv #(fdata/realize-entry (fdata/load-pointer th/*system* file-id %)) extra)
        error    (:error out)]
    (t/is (seq (:pointers before)))
    (t/is (set/subset? live-ids new-ids))
    (t/is (= (if (:image opts) 1 0) (count extra))
          "Only the repair with media relinking writes an extra fragment on this baseline")
    (when (:image opts)
      (let [fixes (get-in history [0 :payload :commits 0 :redo-changes])
            fixed (cpc/process-changes (get-in before [:stored :data]) fixes)]
        (t/is (= [(get-in fixed [:pages-index page-id])] pages)
              "The extra fragment is the repaired page before the edit, not a rejected edit")))
    (if (seq history)
      (t/is (= (cpc/process-changes (get-in before [:stored :data]) (:changes (first history)))
               (get-in after [:stored :data]))
            "Replaying the stored redo must recover exactly the persisted data")
      (t/is (= before after)))
    (normalize {:response (:result out)
                :error (when error [(class error) (ex-message error) (ex-data error)])
                :stored (:stored after)
                :new-live-fragments (count live-ids)
                :extra-pages pages
                :history history
                :media (mapv #(dissoc % :created-at :modified-at :updated-at) media)}
               file-id)))

(defn- stored-commit
  [{:keys [commit-id changes base-revn tags undo-group]}]
  {:id commit-id :redo-changes changes :base-revn base-revn :tags tags :undo-group undo-group})

(defn- check-rejection
  [rejected suffix damaged]
  (if (seq suffix)
    (do
      (t/is (= (mapv :commit-id suffix) (:commit-ids rejected)))
      (t/is (= (:commit-id (first suffix)) (:failed-commit-id rejected)))
      (t/is (= damaged (:preexisting-damage rejected)))
      (t/is (= :referential-integrity (get-in rejected [:error :code])))
      (t/is (= [{:code :frame-not-found :hint (str "Frame " missing-id " not found")
                 :file-id ::file :page-id page-id :shape-id rect-a}]
               (get-in rejected [:error :details]))))
    (t/is (nil? rejected))))

(defn- check-repaired-save
  [{:keys [response stored media]} entries edit image]
  (let [[fix _ relink] entries
        objects        (get-in stored [:data :pages-index page-id :objects])]
    (t/is (= [fix (stored-commit edit) relink] entries))
    (t/is (= [[:derived/repair] [:derived/media-relink]] (mapv :tags [fix relink])))
    (t/is (seq (:redo-changes fix)))
    (t/is (seq (:redo-changes relink)))
    (t/is (= {:position :before-edit :id ::revision :revn 1 :changes (:redo-changes fix)}
             (:repair response)))
    (t/is (true? (:media-relinked response)))
    (t/is (= (:media-id image) (:media-id (first media))))
    (t/is (= ::linked-image (get-in objects [rect-b :fills 0 :fill-image :id])))
    (t/is (= uuid/zero (get-in objects [rect-a :frame-id])))))

(defn- check-result
  [{:keys [response history error] :as original} commits accepted {:keys [image invalid-page]}]
  (let [row     (first history)
        entries (get-in row [:payload :commits])]
    (t/is (nil? error))
    (t/is (= {:revn 0 :vern 0 :recovery {:mode :none}}
             (select-keys response [:revn :vern :recovery])))
    (if row
      (do
        (t/is (= 1 (:saved-revn response) (:revn row)))
        (t/is (= [{:id ::revision :kind :edit :revn 1}] (:written response)))
        (t/is (= (:changes row) (into [] (mapcat :redo-changes) entries))))
      (do
        (t/is (= [] (:written response)))
        (t/is (not (contains? response :saved-revn)))))
    (check-rejection (:rejected response) (subvec commits accepted) invalid-page)
    (if image
      (check-repaired-save original entries (first commits) image)
      (do
        (t/is (nil? (:repair response)))
        (t/is (nil? (:media-relinked response)))
        (t/is (= (mapv stored-commit (subvec commits 0 accepted)) (vec entries)))))))

(defn- check-save
  [profile commits accepted opts]
  (t/is (every? cf/flags [:file-validation :file-schema-validation]))
  (t/is (not-any? cf/flags [:soft-file-validation :soft-file-schema-validation
                            :auto-file-snapshot :file-catch-up :redis-cache]))
  (compare-variants
   (partial save profile (blob/encode commits) opts)
   (fn [{:keys [response error stored history media new-live-fragments] :as original}]
     (t/is (= (if (pos? accepted) 1 0) (count history) (:revn stored) new-live-fragments))
     (t/is (= (if (:image opts) 1 0) (count media)))
     (if (:fail-read opts)
       (do
         (t/is (= [IOException "S6 read failure" nil] error))
         (t/is (nil? response)))
       (check-result original commits accepted opts)))))

(defn- create-profile
  []
  (th/create-profile* (uuid/next) {:is-active true}))

(t/deftest saves-a-complete-structural-edit
  (check-save (create-profile)
              [(commit (th/add-rect-change page-id (uuid/next)))
               (commit {:type :del-obj :id rect-a :page-id page-id})]
              2 {}))

(t/deftest only-the-accepted-prefix-contributes-fragments-and-media
  (let [profile (create-profile)
        image   (create-image profile)]
    (check-save profile
                [(commit (set-attr page-id rect-b :name "Accepted"))
                 (commit (fill image) (set-attr page-id rect-a :frame-id missing-id))
                 (commit (set-attr page-id rect-b :name "Rejected"))]
                1 {})))

(t/deftest rejects-every-commit-without-writing-anything
  (check-save (create-profile)
              [(commit (set-attr page-id rect-a :frame-id missing-id))
               (commit (set-attr page-id rect-b :name "Rejected"))]
              0 {}))

(t/deftest repairs-the-base-before-edit-and-relinks-media-last
  (let [profile (create-profile)
        image   (create-image profile)]
    (check-save profile [(commit (fill image))] 1 {:broken-frame true :image image})))

(t/deftest rejects-preexisting-damage-when-repair-cannot-fix-the-schema
  (check-save (create-profile) [(commit (set-attr page-id rect-b :name "Rejected"))]
              0 {:broken-frame true :invalid-page true}))

(t/deftest fragment-read-failure-fails-the-rpc-instead-of-rejecting-a-commit
  (check-save (create-profile) [(commit (set-attr page-id rect-b :name "Unreadable"))]
              0 {:fail-read true}))

(t/deftest the-last-commit-can-correct-the-first
  (check-save (create-profile)
              [(commit (set-attr page-id rect-a :frame-id missing-id))
               (commit (set-attr page-id rect-a :frame-id uuid/zero)
                       (set-attr page-id rect-b :name "Saved"))]
              2 {}))

(t/deftest comparator-detects-an-altered-stored-shape-despite-an-identical-response
  (let [input    (blob/encode [(commit (set-attr page-id rect-b :name "Saved"))])
        original (save (create-profile) input {} {})
        path     [:stored :data :pages-index page-id :objects rect-b :name]]
    (t/is (= "Saved" (get-in original path)))
    (t/is (= #{:stored} (differences original (assoc-in original path "Changed"))))))
