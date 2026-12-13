;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-incremental-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.files.changes :as cpc]
   [app.common.files.validate :as cfv]
   [app.common.schema :as sm]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.variants :as thv]
   [app.common.transit :as transit]
   [app.common.types.file :as ctf]
   [app.common.types.objects-map :as omap]
   [app.common.types.shape :as cts]
   [app.common.types.tokens-lib :as ctob]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-snapshots :as fsnap]
   [app.rpc.commands.files-update :as save]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [clojure.core.protocols :as cp]
   [clojure.test :as t]
   [save-validation-d :as d]
   [save-validation-d-test :as dt]
   [save-validation-equivalence :as eq]
   [save-validation-incremental :as incv]))

(t/use-fixtures :each thi/test-fixture)

(defn- make-file
  []
  (-> (thf/sample-file :file :page-label :page)
      (tho/add-rect :leaf)
      (tho/add-rect :sibling)))

(defn- plugin-change
  []
  {:type :set-plugin-data :object-type :shape :object-id (thi/id :leaf)
   :page-id (thi/id :page) :namespace :plugin :key "key" :value "value"})

(defn- edit
  [file changes]
  (update file :data cpc/process-changes changes))

(t/deftest plugin-write-is-absent-from-object-candidates
  (let [file    (make-file)
        changes [(plugin-change)]
        edited  (edit file changes)
        before  (:objects (thf/current-page file))
        after   (:objects (thf/current-page edited))]
    (t/is (nil? (get-in before [(thi/id :leaf) :plugin-data])))
    (t/is (= "value" (get-in after [(thi/id :leaf) :plugin-data :plugin "key"])))
    (t/is (= #{} (cpc/get-candidate-object-ids before after (thi/id :page) changes)))))

(t/deftest comparator-detects-an-omitted-plugin-write-despite-identical-validation
  (let [input   (blob/encode (make-file))
        rename  (#'eq/set-attr (thi/id :page) (thi/id :sibling) :name "Edited")
        changes [rename (plugin-change)]
        observe (fn [applied]
                  (let [file (edit (blob/decode input) applied)]
                    {:data (:data file)
                     :referential (cfv/validate-file-affected! file {} changes)
                     :schema (some? (cfv/validate-file-schema-affected! file changes))}))]
    (t/is (= #{:data} (#'eq/differences (observe changes) (observe [rename]))))))

(t/deftest opacity-also-invalidates-resolved-token-values
  (let [file    (make-file)
        page    (thi/id :page)
        leaf    (thi/id :leaf)
        base    (edit file [{:type :mod-obj :page-id page :id leaf
                             :operations [{:type :set-token-values :values {:fill "#ff0000"}}]}])
        changes [(#'eq/set-attr page leaf :opacity 0.5)]
        edited  (edit base changes)
        path    [:data :pages-index page :objects leaf]]
    (t/is (= {:fill "#ff0000"} (:token-values (get-in base path))))
    (t/is (= (assoc (get-in base path) :opacity 0.5 :token-values {}) (get-in edited path)))
    (#'eq/check-validator edited changes nil)))

(t/deftest rename-exposes-preexisting-damage-on-another-leaf
  (let [file    (make-file)
        page    (thi/id :page)
        sibling (thi/id :sibling)
        base    (edit file [(#'eq/set-attr page sibling :frame-id (uuid/next))])
        changes [(#'eq/set-attr page (thi/id :leaf) :name "Edited")]
        edited  (edit base changes)]
    (t/is (= [sibling] (mapv :shape-id (cfv/validate-file-affected base {} changes))))
    (#'eq/check-validator edited changes [:frame-not-found] :repair true)))

(t/deftest missing-rectangle-width-fails-both-checks
  (let [file    (make-file)
        page    (thi/id :page)
        changes [(#'eq/set-attr page (thi/id :leaf) :name "Edited")]
        ;; A normal :mod-obj on the malformed sibling would fail in process-operations.
        base    (assoc-in file [:data :pages-index page :objects (thi/id :sibling) :width] nil)]
    (#'eq/check-validator (edit base changes) changes [:invalid-geometry] :schema-error true)))

(t/deftest moving-a-malformed-leaf-still-needs-the-final-schema-check
  (let [file    (tho/add-frame (make-file) :target)
        page    (thi/id :page)
        leaf    (thi/id :leaf)
        target  (thi/id :target)
        path    [:data :pages-index page :objects leaf]
        base    (assoc-in file (conj path :width) nil)
        changes [{:type :mov-objects :page-id page :parent-id target :shapes [leaf]}]
        edited  (edit base changes)]
    (t/is (= target (:parent-id (get-in edited path))))
    (#'eq/check-validator edited changes [:invalid-geometry] :schema-error true)))

(t/deftest copy-text-overrides-require-the-content-group
  (let [file    (-> (thf/sample-file :file :page-label :page)
                    (tho/add-simple-component-with-copy :component :main :child :copy))
        changes [(#'eq/set-attr (thi/id :page) (thi/id :copy) :touched #{:text-content-text})]]
    (#'eq/check-validator (edit file changes) changes [:invalid-text-touched])))

(t/deftest same-name-write-has-no-net-effect
  (let [file    (make-file)
        leaf    (thi/id :leaf)
        before  (:objects (thf/current-page file))
        changes [(#'eq/set-attr (thi/id :page) leaf :name (:name (get before leaf)))]
        edited  (edit file changes)
        after   (:objects (thf/current-page edited))]
    (t/is (= #{leaf} (cpc/get-candidate-object-ids before after (thi/id :page) changes)))
    (t/is (= (:data file) (:data edited)))
    (#'eq/check-validator edited changes nil)))

(t/deftest plugin-write-selects-the-page-only-for-schema
  (let [file    (make-file)
        page    (thi/id :page)
        base    (-> (edit file [(#'eq/set-attr page (thi/id :sibling) :frame-id (uuid/next))])
                    (assoc-in [:data :pages-index page :name] 42))
        changes [(plugin-change)]
        edited  (edit base changes)]
    (t/is (= [:frame-not-found] (mapv :code (cfv/validate-file edited {}))))
    (#'eq/check-validator edited changes nil :schema-error true)))

(t/deftest only-full-referential-validation-requires-tokens-status
  (let [file    (-> (make-file)
                    (assoc-in [:data :tokens-lib] (ctob/make-tokens-lib))
                    (update :data dissoc :tokens-status))
        changes [(#'eq/set-attr (thi/id :page) (thi/id :leaf) :name "Edited")]
        edited  (edit file changes)]
    (t/is (= [:missing-tokens-status] (mapv :code (cfv/validate-file edited {}))))
    (#'eq/check-validator edited changes nil)))

(t/deftest independent-validator-observations-start-with-cold-objects
  (let [file    (make-file)
        path    [:data :pages-index (thi/id :page) :objects]
        changes [(#'eq/set-attr (thi/id :page) (thi/id :leaf) :name "Edited")]
        edited  (update-in (edit file changes) path omap/wrap)
        observe (fn [validate]
                  (fn [current & args]
                    (let [objects (get-in current path)]
                      (t/is (omap/objects-map? objects))
                      (t/is (zero? (count (:cache (cp/datafy objects))))))
                    (apply validate current args)))]
    (binding [eq/*variants* {:original {}
                             :probe {#'cfv/validate-file-affected (observe cfv/validate-file-affected)
                                     #'cfv/validate-file-schema-affected! (observe cfv/validate-file-schema-affected!)}}]
      (#'eq/check-validator edited changes nil))))

;; The RPC cases share D's two-rectangle fixture, not its decision function.
(def ^:private page @#'eq/page-id)
(def ^:private leaf @#'eq/rect-b)
(def ^:private sibling @#'eq/rect-a)

(defn- observe
  [events]
  (let [wrap   (fn [event f]
                 (fn [& args]
                   (vswap! events conj event)
                   (apply f args)))
        schema cfv/validate-file-schema-affected!
        decode transit/decode-str]
    {#'cfv/validate-file-affected! (wrap :ref cfv/validate-file-affected!)
     #'cfv/build-children-sets (wrap :index @#'cfv/build-children-sets)
     #'cfv/get-orphan-shapes (wrap :orphans @#'cfv/get-orphan-shapes)
     #'ctf/resolve-component (wrap :component ctf/resolve-component)
     #'ctf/find-ref-shape (wrap :reference ctf/find-ref-shape)
     #'save/decode-objects (wrap :preload @#'save/decode-objects)
     #'save/apply-prefix (wrap :prefix @#'save/apply-prefix)
     #'save/preexisting-damage? (wrap :base @#'save/preexisting-damage?)
     #'save/repair-before-edit (wrap :repair @#'save/repair-before-edit)
     #'save/same-data? (wrap :whole-file @#'save/same-data?)
     #'cts/valid-shape? (wrap :shape cts/valid-shape?)
     #'cfv/validate-file-schema-affected!
     (fn [file changes]
       (vswap! events conj :schema)
       (with-redefs [transit/decode-str (wrap :decode decode)]
         (schema file changes)))}))

(defn- attempt
  [params proof & {:keys [bindings abort mode] :or {mode :ref}}]
  (let [issued  (volatile! nil)
        path    (volatile! nil)
        events  (volatile! [])
        hooks   (incv/hooks (merge (observe events) bindings) proof issued path mode)
        persist (get hooks #'save/persist-file!)
        hooks   (cond-> hooks
                  abort (assoc #'save/persist-file!
                               (fn [cfg file]
                                 (persist cfg file)
                                 (throw (java.io.IOException. "Abort after persistence")))))
        reply   (with-redefs-fn hooks #(th/command! params))]
    (assoc reply :path @path :proof @issued :events @events)))

(defn- checks
  [attempt]
  (filterv #{:ref :schema} (:events attempt)))

(defn- setup
  [& [prepare]]
  (let [profile (#'eq/create-profile)
        id      (#'eq/seed-file profile {})
        _       (when prepare (#'dt/replace-data id prepare))
        first   (attempt (#'dt/request profile id 0 "Strict") nil)]
    (t/is (= :new (:path first)))
    (t/is (= [:ref :schema] (checks first)))
    (t/is (= 1 (get-in first [:result :saved-revn]) (:revn (:proof first))))
    [(#'dt/request profile id 1 "Next") (:proof first)]))

(t/deftest proven-rename-keeps-schema-and-persists-only-the-requested-redo
  (let [[{:keys [id commits] :as params} proof] (setup)
        before                                 (#'eq/get-state id)
        {:keys [result path events] :as hit}   (attempt params proof)
        after                                  (#'eq/get-state id)
        row                                    (first (filter #(= 2 (:revn %)) (#'eq/get-history id)))]
    (t/is (= :ref path))
    (t/is (= [:schema] (checks hit)))
    (t/is (pos? (count (filter #{:decode} events))))
    (t/is (not-any? #{:index :orphans :component :reference :whole-file :preload} events))
    (t/is (= 1 (:revn result)))
    (t/is (= 2 (:saved-revn result) (get-in hit [:proof :revn])))
    (t/is (= (:id row) (get-in result [:written 0 :id])))
    (t/is (= (:changes (first commits)) (:changes row)))
    (t/is (= {:commits (mapv #'eq/stored-commit commits)} (:payload row)))
    (t/is (= (-> (:stored before)
                 (assoc :revn 2)
                 (assoc-in [:data :pages-index page :objects leaf :name] "Next"))
             (:stored after)))
    (t/is (= (inc (count (:fragments before))) (count (:fragments after))))
    (t/is (not= (:fragment proof) (get-in hit [:proof :fragment])))
    (t/is (= page (get-in hit [:proof :page])))
    (let [third (attempt (#'dt/request {:id (:app.rpc/profile-id params)} id 2 "Third") (:proof hit))]
      (t/is (= :ref (:path third)))
      (t/is (= 3 (get-in third [:result :saved-revn]))))))

(t/deftest a-proven-rename-never-decodes-the-same-ancestor-twice
  (let [[params proof] (setup)
        ids            (volatile! [])
        decode         transit/decode-str
        record         (fn [s & [opts]]
                         (let [value (decode s opts)]
                           (when (cts/shape? value)
                             (vswap! ids conj (:id value)))
                           value))
        outcome        (with-redefs [transit/decode-str record]
                         (attempt params proof))]
    (t/is (= :ref (:path outcome)))
    (t/is (= {uuid/zero 1 leaf 1 sibling 1} (frequencies @ids)))))

(defn- check-full
  [outcome]
  (t/is (= [:ref :schema] (checks outcome)))
  (t/is (some #{:index} (:events outcome)))
  (t/is (some #{:orphans} (:events outcome)))
  (t/is (nil? (:error outcome))))

(defn- check-stale
  [key value]
  (let [[params proof] (setup)
        outcome        (attempt params (assoc proof key value))]
    (t/is (contains? proof key))
    (t/is (= :stale (:path outcome)))
    (check-full outcome)
    (t/is (= 2 (get-in outcome [:proof :revn])))))

(t/deftest d-rules-cannot-certify-an-incremental-save (check-stale :rules :leaf-v1))
(t/deftest rename-only-rules-cannot-certify-the-new-policy (check-stale :rules :incremental-rename-v1))
(t/deftest another-file-is-not-a-valid-base (check-stale :id (uuid/next)))
(t/deftest proof-does-not-extend-to-another-page (check-stale :page (uuid/next)))
(t/deftest another-fragment-is-not-a-valid-base (check-stale :fragment (uuid/next)))
(t/deftest different-file-version-requires-both-checks (check-stale :version -1))
(t/deftest different-effective-features-require-both-checks (check-stale :features #{}))
(t/deftest different-restore-epoch-requires-both-checks (check-stale :vern -1))
(t/deftest different-main-digest-requires-both-checks (check-stale :main "different"))
(t/deftest assumed-proof-cannot-authorize-a-rename (check-stale :assumed true))

(t/deftest another-save-invalidates-the-base-even-with-the-same-client-cursor
  (let [[params proof] (setup)
        other          (th/command! (assoc-in params [:commits 0 :changes 0 :operations 0 :val] "Other"))
        outcome        (attempt params proof)]
    (t/is (= 2 (get-in other [:result :saved-revn])))
    (t/is (= :stale (:path outcome)))
    (check-full outcome)
    (t/is (= 3 (get-in outcome [:proof :revn])))))

(t/deftest a-new-row-version-with-the-same-fragment-id-invalidates-the-base
  (let [[params proof] (setup)]
    (th/db-exec! ["UPDATE file_data SET modified_at=now() WHERE file_id=? AND id=?"
                  (:id params) (:fragment proof)])
    (let [outcome (attempt params proof)]
      (t/is (= :stale (:path outcome)))
      (check-full outcome))))

(t/deftest a-marked-fragment-is-readable-but-cannot-authorize-a-rename
  (let [[params proof] (setup)]
    (th/db-exec! ["UPDATE file_data SET deleted_at=now() WHERE file_id=? AND id=?"
                  (:id params) (:fragment proof)])
    (let [outcome (attempt params proof)]
      (check-full outcome)
      (t/is (nil? (:proof outcome))))))

(t/deftest a-new-library-link-invalidates-the-absence-check
  (let [[params proof] (setup)
        library        (#'eq/seed-file (#'eq/create-profile) {})]
    (th/db-insert! :file-library-rel {:file-id (:id params) :library-file-id library})
    (let [outcome (attempt params proof)]
      (check-full outcome)
      (t/is (nil? (:proof outcome))))))

(defn- check-excluded-context
  [build]
  (let [profile (#'eq/create-profile)
        id      (#'eq/seed-file profile {})
        params  (#'dt/request profile id 1 "Edited")]
    (#'dt/replace-data id
                       (fn [data]
                         (:data (build (with-meta {:id id :data data} {:current-page-id page})))))
    (let [first   (attempt (#'dt/request profile id 0 "Strict") nil)
          outcome (attempt (assoc-in params [:commits 0 :changes 0 :id] (thi/id :child)) (:proof first) :mode :both)]
      (t/is (some? (:proof first)))
      (check-full outcome)
      (t/is (= :ineligible (:path outcome)))
      (t/is (nil? (:proof outcome))))))

(t/deftest a-leaf-under-a-main-is-not-ordinary
  (check-excluded-context #(tho/add-simple-component % :component :main :child)))

(t/deftest a-variant-child-cannot-use-the-ordinary-leaf-proof
  (check-excluded-context #(thv/add-variant-with-child % :board :c1 :main :c2 :other :child :other-child
                                                       :child1-params {:type :rect})))

(t/deftest a-pending-migration-requires-ordinary-validation
  (let [[params proof] (setup)]
    (th/db-update! :file {:version (dec (:version proof))} {:id (:id params)})
    (let [outcome (attempt params proof)]
      (check-full outcome)
      (t/is (= :unsupported (:path outcome)))
      (t/is (nil? (:proof outcome))))))

(t/deftest a-restored-snapshot-cannot-reuse-the-old-proof
  (let [[{:keys [id] :as params} proof] (setup)
        snapshot                        (db/tx-run! th/*system*
                                                    (fn [cfg]
                                                      (fsnap/create! cfg (bfc/get-file cfg id :lock-for-update? true))))
        vern                            (db/tx-run! th/*system* fsnap/restore! id (:id snapshot))
        outcome                         (attempt (assoc params :vern vern :revn 2) proof)]
    (check-full outcome)
    (t/is (= 3 (get-in outcome [:result :saved-revn])))))

(t/deftest missing-strict-schema-never-bypasses-referential-validation
  (let [[params proof] (setup)
        outcome        (binding [cf/flags (disj cf/flags :file-schema-validation)]
                         (attempt params proof))]
    (t/is (= [:ref] (checks outcome)))
    (t/is (= :unsupported (:path outcome)))
    (t/is (nil? (:proof outcome)))))

(t/deftest media-on-the-leaf-cannot-authorize-or-renew-evidence
  (let [[params proof] (setup)
        image          (#'eq/create-image (#'eq/create-profile))
        write          (th/command! (assoc-in params [:commits 0 :changes 0] (#'eq/fill image)))
        outcome        (attempt (assoc params :revn 2) proof)]
    (t/is (= 2 (get-in write [:result :saved-revn])))
    (check-full outcome)
    (t/is (nil? (:proof outcome)))))

(t/deftest same-revision-fragment-replacement-still-repairs-an-unrelated-shape
  (let [[params proof] (setup)]
    (#'dt/replace-data (:id params) #(assoc-in % [:pages-index page :objects sibling :frame-id] (uuid/next)))
    (let [outcome (attempt params proof)]
      (t/is (= :stale (:path outcome)))
      (t/is (some #{:repair} (:events outcome)))
      (t/is (= :before-edit (get-in outcome [:result :repair :position])))
      (t/is (= 2 (get-in outcome [:result :saved-revn])))
      (t/is (nil? (:proof outcome))))))

(t/deftest same-revision-schema-damage-still-rejects-with-preexisting-damage
  (let [[params proof] (setup)]
    (#'dt/replace-data (:id params) #(assoc-in % [:pages-index page :name] 42))
    (let [outcome (attempt params proof)]
      (t/is (= [:ref :schema :ref :schema] (checks outcome)))
      (t/is (true? (get-in outcome [:result :rejected :preexisting-damage])))
      (t/is (empty? (get-in outcome [:result :written])))
      (t/is (nil? (:proof outcome))))))

(defn- with-effect
  [transform]
  (let [[params proof] (setup)
        apply-redo     @#'save/apply-redo-changes
        altered        (fn [cfg file changes] (transform (apply-redo cfg file changes)))
        outcome        (attempt params proof :bindings {#'save/apply-redo-changes altered})]
    (t/is (= :effect (:path outcome)))
    (t/is (nil? (:proof outcome)))
    outcome))

(t/deftest another-name-is-not-the-requested-effect
  (check-full (with-effect #(assoc-in % [:data :pages-index page :objects leaf :name] "Different"))))

(t/deftest an-extra-attribute-on-the-same-shape-is-not-a-rename
  (check-full (with-effect #(assoc-in % [:data :pages-index page :objects leaf :opacity] 0.4))))

(t/deftest an-extra-non-page-write-must-run-both-checks
  (check-full (with-effect #(assoc-in % [:data :extra] nil))))

(t/deftest damage-introduced-by-a-derived-write-is-not-preexisting
  (let [outcome (with-effect #(assoc-in % [:data :pages-index page :objects sibling :frame-id] (uuid/next)))]
    (t/is (= [:ref :ref :schema] (checks outcome)))
    (t/is (some? (get-in outcome [:result :rejected])))
    (t/is (nil? (get-in outcome [:result :rejected :preexisting-damage])))))

(t/deftest setting-the-current-name-is-not-a-proven-rename
  (let [[params proof] (setup)
        outcome        (attempt (assoc-in params [:commits 0 :changes 0 :operations 0 :val] "Strict") proof)]
    (check-full outcome)
    (t/is (nil? (:proof outcome)))))

(t/deftest the-first-failed-application-leaves-the-base-check-untouched
  (let [[params proof] (setup)
        fail           (fn [& _] (throw (ex-info "Application failed" {:type :validation})))
        outcome        (attempt params proof :bindings {#'save/apply-redo-changes fail})]
    (t/is (= :retry (:path outcome)))
    (t/is (= [:base :ref :index :orphans :schema] (remove #{:decode} (:events outcome))))
    (t/is (some? (get-in outcome [:result :rejected])))
    (t/is (nil? (:proof outcome)))))

(t/deftest a-prefix-after-an-application-failure-still-runs-both-checks
  (let [[params proof] (setup)
        apply-redo     @#'save/apply-redo-changes
        fail           (fn [cfg file changes]
                         (if (next changes)
                           (throw (ex-info "Application failed" {:type :validation}))
                           (apply-redo cfg file changes)))
        suffix         (th/editor-commit [(#'eq/set-attr page sibling :name "Suffix")] 1)
        outcome        (attempt (update params :commits conj suffix) proof :bindings {#'save/apply-redo-changes fail})]
    (t/is (= [:preload :prefix :base] (filter #{:preload :prefix :base} (:events outcome))))
    (t/is (= [:ref :schema :ref :schema] (checks outcome)))
    (t/is (= 2 (get-in outcome [:result :saved-revn])))
    (t/is (some? (get-in outcome [:result :rejected])))
    (t/is (nil? (:proof outcome)))))

(defn- check-abort
  [options]
  (let [[params proof] (setup)
        before         (#'eq/get-state (:id params))
        outcome        (apply attempt params proof options)]
    (t/is (some? (:error outcome)))
    (t/is (nil? (:result outcome)))
    (t/is (nil? (:proof outcome)))
    (t/is (= before (#'eq/get-state (:id params))))
    (t/is (= 1 (count (#'eq/get-history (:id params)))))
    outcome))

(t/deftest sql-failure-during-evidence-read-aborts-the-request
  (let [fail (fn [& _] (throw (java.sql.SQLException. "Evidence unavailable")))]
    (check-abort [:bindings {#'d/get-evidence fail}])))

(t/deftest a-failed-page-read-is-not-a-rejected-edit
  (let [fail (fn [& _] (throw (java.io.IOException. "Page unavailable")))]
    (check-abort [:bindings {#'fdata/load-pointer fail}])))

(t/deftest persistence-must-confirm-the-write-before-publication
  (let [[params proof] (setup)
        persist        save/persist-file!
        unconfirmed    (fn [cfg file] (assoc (persist cfg file) :written false))
        outcome        (attempt params proof :bindings {#'save/persist-file! unconfirmed})]
    (t/is (= :ref (:path outcome)))
    (t/is (= 2 (get-in outcome [:result :saved-revn])))
    (t/is (nil? (:proof outcome)))))

(t/deftest rollback-after-a-hit-publishes-no-evidence
  (t/is (= :ref (:path (check-abort [:abort true])))))

(defn- set-leaf
  [attr value]
  (#'eq/set-attr page leaf attr value))

(defn- with-changes
  [params changes]
  (assoc-in params [:commits 0 :changes] changes))

(defn- check-local
  [mode changes & [prepare]]
  (let [[params proof] (setup prepare)
        id             (:id params)
        before         (:stored (#'eq/get-state id))
        outcome        (attempt (with-changes params changes) proof :mode mode)
        after          (:stored (#'eq/get-state id))]
    (t/is (= mode (:path outcome)))
    (t/is (= (if (= :ref mode) [:schema] []) (checks outcome)))
    (t/is (= 2 (get-in outcome [:result :saved-revn]) (get-in outcome [:proof :revn])))
    (t/is (= (-> before (update :revn inc) (update :data cpc/process-changes changes)) after))
    (t/is (not-any? #{:index :orphans :component :reference :whole-file :preload} (:events outcome)))
    (when (= :both mode)
      ;; The processor and the local check must each see every edited shape.
      (t/is (= (* 2 (count changes)) (count (filter #{:shape} (:events outcome))))))
    (get-in after [:data :pages-index page :objects])))

(t/deftest local-schema-checks-a-renamed-rectangle
  (t/is (= "New" (get-in (check-local :both [(set-leaf :name "New")]) [leaf :name]))))

(t/deftest unknown-modes-cannot-select-a-validation-path
  (t/is (thrown? clojure.lang.ExceptionInfo
                 (incv/hooks {} nil (volatile! nil) (volatile! nil) :unknown))))

(t/deftest opacity-can-add-an-optional-attribute-without-creating-token-values
  (let [shape (get (check-local :both [(set-leaf :opacity 0.25)]) leaf)]
    (t/is (= 0.25 (:opacity shape)))
    (t/is (not (contains? shape :token-values)))))

(t/deftest opacity-can-remove-an-optional-attribute
  (let [objects (check-local :both [(set-leaf :opacity nil)]
                             #(cpc/process-changes % [(set-leaf :opacity 0.3)]))]
    (t/is (not (contains? (get objects leaf) :opacity)))))

(defn- with-tokens
  [data]
  (cpc/process-changes data [{:type :mod-obj :page-id page :id leaf
                              :operations [{:type :set-token-values :values {:opacity 0.8 :fill "#ffffff"}}]}]))

(t/deftest both-modes-account-for-clearing-all-resolved-token-values
  (let [changes [(set-leaf :opacity 0.5)]
        ref     (check-local :ref changes with-tokens)
        both    (check-local :both changes with-tokens)]
    (t/is (= ref both))
    (t/is (= {} (get-in both [leaf :token-values])))))

(t/deftest opacity-keeps-an-already-empty-token-map
  (let [objects (check-local :both [(set-leaf :opacity 0.5)]
                             #(cpc/process-changes (with-tokens %) [(set-leaf :opacity 0.2)]))]
    (t/is (= {} (get-in objects [leaf :token-values])))))

(t/deftest a-rename-must-preserve-resolved-token-values
  (let [objects (check-local :both [(set-leaf :name "New")] with-tokens)]
    (t/is (= {:opacity 0.8 :fill "#ffffff"} (get-in objects [leaf :token-values])))))

(defn- two-renames
  []
  [(set-leaf :name "New") (#'eq/set-attr page sibling :name "Second")])

(t/deftest both-modes-validate-independent-renames-in-one-commit
  (let [ref  (check-local :ref (two-renames))
        both (check-local :both (two-renames))]
    (t/is (= ref both))
    (t/is (= ["New" "Second"] (mapv #(get-in both [% :name]) [leaf sibling])))))

(defn- check-delegation
  [changes]
  (let [[params proof] (setup)
        outcome        (attempt (with-changes params changes) proof :mode :both)]
    (check-full outcome)
    (t/is (= 2 (get-in outcome [:result :saved-revn])))
    (t/is (nil? (:proof outcome)))))

(t/deftest mixed-changes-delegate-as-one-batch
  (check-delegation [(set-leaf :opacity 0.3) (#'eq/set-attr page sibling :name "Other")]))

(t/deftest repeated-rename-targets-delegate-together
  (check-delegation [(set-leaf :name "Intermediate") (set-leaf :name "Final")]))

(t/deftest a-later-change-can-fix-a-temporarily-broken-frame
  (check-delegation [(set-leaf :frame-id (uuid/next)) (set-leaf :frame-id uuid/zero)]))

(t/deftest geometry-is-not-a-local-style-change
  (check-delegation [(set-leaf :width 20)]))

(t/deftest an-ignored-rename-invalidates-the-entire-batch
  (check-delegation [(set-leaf :name "New") (#'eq/set-attr page (uuid/next) :name "Absent")]))

(defn- check-extra-write
  [attr value]
  (let [[params proof] (setup)
        apply-redo     @#'save/apply-redo-changes
        altered        (fn [cfg file changes]
                         (assoc-in (apply-redo cfg file changes) [:data :pages-index page :objects leaf attr] value))
        outcome        (attempt (with-changes params [(set-leaf :opacity 0.25)]) proof
                                :mode :both :bindings {#'save/apply-redo-changes altered})]
    (check-full outcome)
    (t/is (nil? (:proof outcome)))))

(t/deftest a-touched-write-is-not-an-opacity-effect
  (check-extra-write :touched #{:fill-group}))

(t/deftest a-remote-synced-write-is-not-an-opacity-effect
  (check-extra-write :remote-synced true))

(t/deftest clearing-tokens-cannot-introduce-a-token-map
  (check-extra-write :token-values {}))

(t/deftest clearing-tokens-cannot-install-new-values
  (check-extra-write :token-values {:opacity 0.9}))

(t/deftest a-mismatched-internal-id-cannot-select-another-leafs-ancestry
  (let [[params proof] (setup)
        apply-redo     @#'save/apply-redo-changes
        altered        (fn [cfg file changes]
                         (assoc-in (apply-redo cfg file changes) [:data :pages-index page :objects leaf :id] sibling))
        outcome        (attempt params proof :mode :both :bindings {#'save/apply-redo-changes altered})]
    (t/is (= :ineligible (:path outcome)))
    (t/is (= :ref (first (checks outcome))))
    (t/is (nil? (:proof outcome)))))

(t/deftest an-invalid-opacity-is-still-rejected-by-the-processor
  (let [[params proof] (setup)
        params         (with-changes params [(set-leaf :opacity "invalid")])
        control        (th/command! params)
        outcome        (attempt params proof :mode :both)]
    (t/is (= :data-validation (get-in outcome [:result :rejected :error :code])))
    (t/is (= (get-in control [:result :rejected]) (get-in outcome [:result :rejected])))
    (t/is (= :retry (:path outcome)))
    (t/is (nil? (:proof outcome)))))

(defn- check-final-failure
  [damage code]
  (let [[params proof] (setup)
        params         (with-changes params [(set-leaf :opacity 0.5)])
        apply-redo     @#'save/apply-redo-changes
        altered        (fn [cfg file changes]
                         (update-in (apply-redo cfg file changes) [:data :pages-index page :objects leaf] damage))
        failures       (volatile! [])
        recover        @#'save/repair-or-reject
        observe        (fn [& args]
                         (let [cause (last args)
                               data  (ex-data cause)]
                           (vswap! failures conj [(class cause) (ex-message cause)
                                                  (select-keys data [:type :code :hint :details])
                                                  (mapv #(select-keys % [:path :in :type :value])
                                                        (get-in data [::sm/explain :errors]))]))
                         (apply recover args))
        bindings       {#'save/apply-redo-changes altered #'save/repair-or-reject observe}
        control        (with-redefs-fn bindings #(th/command! params))
        outcome        (with-redefs-fn bindings #(attempt params proof :mode :both))]
    (t/is (= 2 (count @failures)))
    (t/is (= (first @failures) (second @failures)))
    (t/is (= code (get-in outcome [:result :rejected :error :code])))
    (t/is (= (get-in control [:result :rejected]) (get-in outcome [:result :rejected])))
    (t/is (empty? (get-in outcome [:result :written])))
    (t/is (nil? (:proof outcome)))
    outcome))

(t/deftest an-invalid-final-shape-uses-ordinary-schema-diagnostics
  (let [outcome (check-final-failure #(assoc % :opacity "invalid") :data-validation)]
    (t/is (= :schema (:path outcome)))
    (t/is (= [:ref :schema :ref :schema] (checks outcome)))))

(t/deftest simultaneous-failures-keep-referential-priority
  (let [outcome (check-final-failure #(assoc % :opacity "invalid" :width nil) :referential-integrity)]
    (t/is (= [:ref :ref :schema] (checks outcome)))))

(defn- count-shape-decodes
  [n changes]
  (let [prepare        #(cpc/process-changes % (mapv (fn [i] (th/add-rect-change page (uuid/custom 42 i))) (range n)))
        [params proof] (setup prepare)
        decode         transit/decode-str
        calls          (volatile! 0)
        record         (fn [s & [opts]]
                         (let [value (decode s opts)]
                           (when (cts/shape? value) (vswap! calls inc))
                           value))
        outcome        (with-redefs [transit/decode-str record]
                         (attempt (with-changes params changes) proof :mode :both))]
    (t/is (= :both (:path outcome)))
    (t/is (= 2 (get-in outcome [:result :saved-revn])))
    @calls))

(t/deftest twice-as-many-untouched-siblings-do-not-increase-single-edit-decodes
  (let [changes [(set-leaf :name "New")]]
    (t/is (= 2 (count-shape-decodes 15 changes) (count-shape-decodes 31 changes)))))

(t/deftest twice-as-many-untouched-siblings-do-not-increase-multiple-edit-decodes
  (t/is (= 4 (count-shape-decodes 16 (two-renames)) (count-shape-decodes 32 (two-renames)))))
