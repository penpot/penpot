;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.save-publication-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.files.migrations :as fmg]
   [app.common.files.validate :as val]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.save.attempt :as attempt]
   [app.features.save.evidence :as evidence]
   [app.features.save.identity :as sid]
   [app.main :as main]
   [app.msgbus :as mbus]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.files-update :as fu]
   [app.setup :as-alias setup]
   [app.util.blob :as blob]
   [app.util.cache :as cache]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [backend-tests.save-equivalence :as eq]
   [clojure.test :as t]))

(def ^:dynamic *probe* nil)

(defn- stamp
  [file]
  (let [ids (fdata/get-used-pointer-ids (:data file))]
    (swap! *probe* update :tokens
           #(merge (into {} (map (fn [id] [id (uuid/next)])) ids) %))
    {:identity (:identity @*probe*) :context "reader"
     :dependencies (select-keys (:tokens @*probe*) ids)}))

(def provider
  (reify sid/Provider
    (identify-base [_ cfg file]
      (swap! *probe* assoc :base (:revn file) :store (::evidence/store cfg))
      (stamp file))
    (identify-write [_ cfg file result]
      (swap! *probe* assoc :identity (uuid/next) :write result
             :requests (:req-count (cache/stats (::evidence/store cfg)))
             :fragments (fdata/get-used-pointer-ids (:data file)))
      ((:adjust @*probe* identity) (stamp file)))))

(defn init
  [run]
  (let [resolver cfeat/get-enabled-features]
    (th/init-config
     #(with-redefs [cfeat/get-enabled-features resolver
                    main/system-config (assoc-in main/system-config [::rpc/methods ::sid/provider] provider)]
        (binding [cf/flags (conj (eq/strict-flags cf/flags)
                                 :feature-fdata-pointer-map :feature-fdata-objects-map)]
          (th/init-system run))))))

(defn with-probe
  [run]
  (binding [*probe* (atom {:identity (uuid/next)})]
    (run)))

(t/use-fixtures :once init)
(t/use-fixtures :each th/database-reset with-probe thi/test-fixture)

(def page (th/mk-uuid "page"))
(def rect (th/mk-uuid "rect"))

(defn change
  [attr value]
  {:type :mod-obj :page-id page :id rect :operations [{:type :set :attr attr :val value}]})

(def ^:private rename-rect (change :name "Saved"))
(def ^:private broken (change :frame-id (th/mk-uuid "missing")))

(defn request
  [& extra]
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :page-id page})
        params  {::th/type :update-file-v2 ::rpc/profile-id (:id profile)
                 :id (:id file) :session-id (uuid/next) :features cfeat/supported-features
                 :revn 0 :vern (:vern file)}
        seed    (th/editor-commit (into [(th/add-rect-change page rect)] extra))
        result  (th/command! (assoc params :commits [seed]))]
    (t/is (= 1 (get-in result [:result :saved-revn])))
    (assoc params :revn 1 :commits [(th/editor-commit [rename-rect] 1)])))

(defn save
  [params & disabled]
  (binding [cf/flags (apply disj (conj cf/flags :incremental-file-validation) disabled)]
    (let [out (th/command! params)]
      (t/is (nil? (:error out)))
      (:result out))))

(defn reload-file
  [params]
  (bfc/get-file th/*system* (:id params) :migrate? false))

(defn- replace-data
  [params transform]
  (let [file (bfc/get-file th/*system* (:id params) :realize? true)
        file (transform (vary-meta file assoc :current-page-id page))]
    (db/tx-run! th/*system* (fn [cfg] (fdata/with-tracked-pointers cfg (bfc/update-file! cfg file))))))

(defn lookup
  [params]
  (let [file    (reload-file params)
        changes (into [] (mapcat :changes) (:commits params))
        cfg     {::setup/props (::setup/props th/*system*) ::evidence/store (:store @*probe*)
                 ::sid/provider provider}]
    (binding [cf/flags (conj cf/flags :incremental-file-validation)]
      (evidence/get-evidence cfg file (val/get-affected-scope changes)))))

(defn check-cold-proof
  [params]
  (let [file    (reload-file params)
        changes (into [] (mapcat :changes) (:commits params))
        proof   (lookup params)]
    (t/is (= (fdata/get-used-pointer-ids (:data file)) (:fragments @*probe*)))
    (t/is (= {:written true :storage-object-id nil} (:write @*probe*)))
    (t/is (= (:revn file) (:revn proof)))
    (t/is (= #{page} (:tree proof)))
    (t/is (not (pmap/loaded? (get-in file [:data :pages-index page]))))
    (fdata/with-pointers th/*system*
      (val/validate-file-affected! file {(:id file) file} changes)
      (val/validate-file-schema-affected! file changes)
      (t/is (= "Saved" (get-in file [:data :pages-index page :objects rect :name]))))))

(t/deftest only-a-joint-success-can-publish-for-the-reloaded-write
  (let [params (request {:type :add-page :id (uuid/next) :name "Other"})
        checks (atom [])
        wrap   (fn [k f] (fn [& args] (swap! checks conj k) (apply f args)))]
    (with-redefs [val/validate-file-affected! (wrap :referential val/validate-file-affected!)
                  val/validate-file-schema-affected! (wrap :schema val/validate-file-schema-affected!)]
      (t/is (= 2 (:saved-revn (save params)))))
    (t/is (= [:referential :schema] @checks))
    (t/is (= 1 (:base @*probe*)))
    (check-cold-proof params)))

(t/deftest a-streamed-page-and-a-compacted-optional-attribute-round-trip
  (let [params (update-in (request) [:commits 0 :changes] conj (change :opacity 0.375))]
    (binding [cf/flags (conj cf/flags :file-page-encoding-v4)]
      (t/is (= 2 (:saved-revn (save params)))))
    (check-cold-proof params)
    (fdata/with-pointers th/*system*
      (t/is (= 0.375 (get-in (reload-file params) [:data :pages-index page :objects rect :opacity]))))))

(t/deftest a-numeric-type-change-during-compaction-prevents-publication
  (let [params (update-in (request) [:commits 0 :changes] conj (change :opacity (float 0.375)))]
    (t/is (= 2 (:saved-revn (save params))))
    (fdata/with-pointers th/*system*
      (t/is (double? (get-in (reload-file params) [:data :pages-index page :objects rect :opacity]))))
    (t/is (= 1 (:base @*probe*)))
    (t/is (nil? (:write @*probe*)))))

(t/deftest utf8-page-publishes-from-the-stored-representation
  (let [params (request)]
    (t/is (= 2 (:saved-revn (save params))))
    (check-cold-proof params)))

(t/deftest the-canonical-writer-does-not-enable-incremental-validation
  (let [params (request)
        _      (t/is (= 2 (:saved-revn (save params))))
        _      (t/is (some? (lookup params)))
        next   (assoc params :revn 2 :commits [(th/editor-commit [(change :name "Next")] 2)])
        checks (atom [])
        wrap   (fn [k f] (fn [& args] (swap! checks conj k) (apply f args)))]
    (with-redefs [val/validate-file-affected! (wrap :referential val/validate-file-affected!)
                  val/validate-file-schema-affected! (wrap :schema val/validate-file-schema-affected!)]
      (t/is (= 3 (:saved-revn (save next :incremental-file-validation)))))
    (t/is (= [:referential :schema] @checks))))

(t/deftest a-different-utf8-fragment-cannot-certify-the-live-validated-value
  (let [params (request)
        encode blob/encode]
    (binding [cf/flags (conj cf/flags :file-page-encoding-v4)]
      (with-redefs [blob/encode (fn
                                  ([data] (encode data nil))
                                  ([data opts]
                                   (let [data (cond-> data
                                                (:stream opts) (assoc-in [:objects rect :name] "Different on disk"))]
                                     (encode data opts))))]
        (t/is (= 2 (:saved-revn (save params))))))
    (t/is (nil? (:write @*probe*)))
    (fdata/with-pointers th/*system*
      (t/is (= "Different on disk" (get-in (reload-file params) [:data :pages-index page :objects rect :name]))))))

(t/deftest an-utf8-fragment-outside-the-proof-budget-still-saves
  (let [params (request)]
    (with-redefs-fn {#'attempt/page-proof-limit 1}
      #(t/is (= 2 (:saved-revn (save params)))))
    (t/is (nil? (:write @*probe*)))
    (t/is (nil? (lookup params)))))

(t/deftest stored-features-cannot-mask-a-different-effective-context
  (let [params (request)
        team   cfeat/get-team-enabled-features]
    (with-redefs [cfeat/get-team-enabled-features
                  (fn [flags row] (disj (team flags row) "fdata/pointer-map"))]
      (t/is (= 2 (:saved-revn (save params)))))
    (t/is (contains? (:features (reload-file params)) "fdata/pointer-map"))
    (t/is (nil? (:base @*probe*)))))

(t/deftest the-disabled-flag-never-asks-for-an-identity
  (t/is (= 2 (:saved-revn (save (request) :incremental-file-validation))))
  (t/is (nil? (:base @*probe*))))

(t/deftest legacy-updates-do-not-start-an-attempt
  (let [params (-> (request) (dissoc :commits) (assoc ::th/type :update-file :changes [rename-rect]))]
    (save params)
    (t/is (= 2 (:revn (reload-file params))))
    (t/is (nil? (:base @*probe*)))))

(t/deftest no-referential-validation-no-proof
  (t/is (= 2 (:saved-revn (save (request) :file-validation))))
  (t/is (nil? (:base @*probe*))))

(t/deftest no-schema-validation-no-proof
  (t/is (= 2 (:saved-revn (save (request) :file-schema-validation))))
  (t/is (nil? (:base @*probe*))))

(t/deftest soft-referential-validation-excludes-acquisition
  (binding [cf/flags (conj cf/flags :soft-file-validation)]
    (t/is (= 2 (:saved-revn (save (request))))))
  (t/is (nil? (:base @*probe*))))

(t/deftest soft-schema-validation-excludes-acquisition
  (binding [cf/flags (conj cf/flags :soft-file-schema-validation)]
    (t/is (= 2 (:saved-revn (save (request))))))
  (t/is (nil? (:base @*probe*))))

(t/deftest catch-up-excludes-acquisition
  (binding [cf/flags (conj cf/flags :file-catch-up)]
    (t/is (= 2 (:saved-revn (save (request))))))
  (t/is (nil? (:base @*probe*))))

(t/deftest skipped-validation-excludes-acquisition
  (t/is (= 2 (:saved-revn (save (assoc (request) :skip-validate true)))))
  (t/is (nil? (:base @*probe*))))

(t/deftest the-request-cannot-supply-an-identity-or-a-decision
  (let [params (assoc (request) :identity (uuid/next) :decision :both :incremental-file-validation true)]
    (t/is (th/ex-of-code? (:error (th/command! params)) :params-validation))
    (t/is (nil? (:base @*probe*)))))

(t/deftest partial-rejection-cannot-publish-the-prefix
  (let [params (update (request) :commits conj (th/editor-commit [broken] 1))
        result (save params)]
    (t/is (= 2 (:saved-revn result)))
    (t/is (some? (:rejected result)))
    (t/is (= 1 (:base @*probe*)))
    (t/is (nil? (:write @*probe*)))))

(t/deftest a-fully-rejected-edit-has-no-proof
  (let [params (assoc (request) :commits [(th/editor-commit [broken] 1)])
        result (save params)]
    (t/is (= [] (:written result)))
    (t/is (some? (:rejected result)))
    (t/is (nil? (:write @*probe*)))))

(t/deftest a-repair-does-not-certify-the-reapplied-edit
  (let [params (request)]
    (replace-data params #(assoc-in % [:data :pages-index page :objects rect :frame-id] (uuid/next)))
    (t/is (some? (:repair (save params))))
    (t/is (nil? (:write @*probe*)))))

(t/deftest a-failed-write-result-does-not-schedule-publication
  (let [params  (request)
        persist fu/persist-file!]
    (with-redefs [fu/persist-file! (fn [cfg file] (assoc (persist cfg file) :written false))]
      (t/is (= 2 (:saved-revn (save params)))))
    (t/is (nil? (:write @*probe*)))
    (t/is (nil? (lookup params)))))

(t/deftest an-unconfirmed-fragment-excludes-the-whole-write
  (let [params (request)
        upsert fdata/upsert!]
    (with-redefs [fdata/upsert! (fn [cfg row]
                                  (cond-> (upsert cfg row)
                                    (= "fragment" (:type row)) (assoc :written false)))]
      (t/is (= 2 (:saved-revn (save params)))))
    (t/is (= 1 (:base @*probe*)))
    (t/is (nil? (:write @*probe*)))))

(t/deftest stale-storage-pointer-aborts-the-real-upsert
  (let [params  (request)
        persist fu/persist-file!]
    (binding [cf/flags (conj cf/flags :incremental-file-validation)]
      (with-redefs [fu/persist-file! (fn [cfg file] (persist cfg (assoc file :storage-object-id (uuid/next))))]
        (t/is (th/ex-of-code? (:error (th/command! params)) :stale-file-data-pointer))))
    (t/is (= 1 (:revn (reload-file params))))
    (t/is (nil? (:write @*probe*)))))

(t/deftest a-late-failure-discards-the-queued-proof
  (let [params (request)]
    (binding [cf/flags (conj cf/flags :incremental-file-validation)]
      (with-redefs-fn {#'fu/get-update-file-v2-result (fn [& _] (throw (java.io.IOException. "rollback")))}
        #(t/is (some? (:error (th/command! params))))))
    (t/is (true? (get-in @*probe* [:write :written])))
    (t/is (= (:requests @*probe*) (:req-count (cache/stats (:store @*probe*)))))
    (t/is (= 1 (:revn (reload-file params))))
    (t/is (= 2 (:saved-revn (save params))))
    (check-cold-proof params)))

(t/deftest a-collected-local-image-needs-no-relink-but-still-excludes-publication
  (let [params (request)
        id     (uuid/next)
        _      (th/db-insert! :storage-object {:id id :size 100 :backend "test"})
        image  (th/create-file-media-object* {:file-id (:id params) :media-id id :mtype "image/jpeg"})
        fill   {:fill-opacity 1 :fill-image (select-keys image [:id :width :height :mtype])}
        result (save (update-in params [:commits 0 :changes] conj (change :fills [fill])))]
    (t/is (= 2 (:saved-revn result)))
    (t/is (nil? (:media-relinked result)))
    (t/is (nil? (:write @*probe*)))))

(t/deftest an-unresolved-external-copy-is-not-local-evidence
  (let [params  (request)
        library (-> (thf/sample-file :lib :page-label :source)
                    (tho/add-simple-component :component :main :leaf))]
    (replace-data params #(thc/instantiate-component % :component :copy :library library))
    (t/is (= 2 (:saved-revn (save params))))
    (t/is (= 1 (:base @*probe*)))
    (t/is (nil? (:write @*probe*)))))

(t/deftest a-main-edit-keeps-a-valid-instant-after-fressian
  (let [params (request)
        now    (java.time.Instant/parse "2026-01-02T03:04:05.123456Z")]
    (replace-data params #(tho/add-simple-component % :component :main :leaf))
    (let [change (assoc (change :opacity 0.37) :id (thi/id :leaf))
          params (update-in params [:commits 0 :changes] conj change)]
      (binding [ct/*clock* (ct/fixed-clock now)]
        (t/is (= 2 (:saved-revn (save params)))))
      (check-cold-proof params)
      (fdata/with-pointers th/*system*
        (let [saved (get-in (reload-file params) [:data :components (thi/id :component) :modified-at])]
          (t/is (ct/inst? saved))
          (t/is (= (inst-ms now) (inst-ms saved))))))))

(t/deftest cold-component-order-is-not-guessed
  (let [params (request)]
    (replace-data params #(tho/add-simple-component % :component :main :leaf))
    (let [params (assoc-in params [:commits 0 :changes 0 :component-id] (thi/id :component))]
      (t/is (= 2 (:saved-revn (save params))))
      (t/is (nil? (:write @*probe*))))))

(t/deftest a-migration-during-save-does-not-certify-the-new-state
  (let [params (request)
        read   fu/get-file]
    (with-redefs [fu/get-file (fn [cfg id]
                                (update (read cfg id) :migrations disj (last fmg/available-migrations)))]
      (t/is (= 2 (:saved-revn (save params)))))
    (t/is (nil? (:write @*probe*)))))

(t/deftest normalization-cannot-hide-a-wrong-file-id
  (let [params (request)
        read   fu/get-file]
    (with-redefs [fu/get-file (fn [cfg id]
                                (update (read cfg id) :data
                                        #(blob/encode (assoc (blob/decode %) :id (uuid/next)))))]
      (t/is (= 2 (:saved-revn (save params)))))
    (t/is (= (:id params) (get-in (reload-file params) [:data :id])))
    (t/is (nil? (:write @*probe*)))))

(t/deftest a-changed-reader-context-invalidates-the-output
  (let [params (request)]
    (swap! *probe* assoc :adjust #(assoc % :context "different"))
    (t/is (= 2 (:saved-revn (save params))))
    (t/is (true? (get-in @*probe* [:write :written])))
    (t/is (= (:requests @*probe*) (:req-count (cache/stats (:store @*probe*)))))))

(t/deftest an-untouched-fragment-must-keep-its-original-token
  (let [other  (uuid/next)
        params (request {:type :add-page :id other :name "Other"})
        id     (pmap/get-id (get-in (reload-file params) [:data :pages-index other]))]
    (swap! *probe* assoc :adjust #(assoc-in % [:dependencies id] (uuid/next)))
    (t/is (= 2 (:saved-revn (save params))))
    (t/is (contains? (:fragments @*probe*) id))
    (t/is (= (:requests @*probe*) (:req-count (cache/stats (:store @*probe*)))))))

(t/deftest a-modified-fragment-must-receive-a-new-token
  (let [params (request)
        old    (pmap/get-id (get-in (reload-file params) [:data :pages-index page]))]
    (swap! *probe* assoc :adjust
           (fn [stamp]
             (let [id (first (keys (:dependencies stamp)))]
               (assoc-in stamp [:dependencies id] (get-in @*probe* [:tokens old])))))
    (t/is (= 2 (:saved-revn (save params))))
    (t/is (not (contains? (:fragments @*probe*) old)))
    (t/is (= (:requests @*probe*) (:req-count (cache/stats (:store @*probe*)))))))

(t/deftest two-different-writes-cannot-share-a-new-fragment-token
  (let [other  (uuid/next)
        params (request {:type :add-page :id other :name "Other"})
        params (update-in params [:commits 0 :changes] conj {:type :mod-page :id other :name "Renamed"})]
    (swap! *probe* assoc :adjust
           #(update % :dependencies update-vals (constantly "duplicate")))
    (t/is (= 2 (:saved-revn (save params))))
    (t/is (true? (get-in @*probe* [:write :written])))
    (t/is (= (:requests @*probe*) (:req-count (cache/stats (:store @*probe*)))))))

(t/deftest a-page-replaced-during-packing-is-not-the-validated-page
  (let [params (request)
        wrap   fdata/enable-objects-map]
    (with-redefs [fdata/enable-objects-map
                  (fn [file]
                    (assoc-in (wrap file) [:data :pages-index page :name] "Repacked"))]
      (t/is (= 2 (:saved-revn (save params)))))
    (fdata/with-pointers th/*system*
      (t/is (= "Repacked" (get-in (reload-file params) [:data :pages-index page :name]))))
    (t/is (nil? (:write @*probe*)))))

(t/deftest the-eighth-key-can-change-the-cold-page-order
  (let [ids           (repeatedly 7 uuid/next)
        params        (apply request (map #(hash-map :type :add-page :id % :name "Other") ids))
        params        (update-in params [:commits 0 :changes] conj (assoc rename-rect :page-id (first ids)))
        redo          @#'fu/apply-redo-changes
        order         (atom nil)
        reverse-index (fn [pages]
                        (let [index (into (array-map) (reverse pages))]
                          (reset! order (vec (keys index)))
                          index))]
    (with-redefs-fn {#'fu/apply-redo-changes
                     (fn [& args]
                       (update-in (apply redo args) [:data :pages-index] reverse-index))}
      #(t/is (= 2 (:saved-revn (save params)))))
    (t/is (= 8 (count @order)))
    (t/is (not= @order (vec (keys (get-in (reload-file params) [:data :pages-index])))))
    (t/is (nil? (:write @*probe*)))))

(defn- nested-save
  [cfg params store]
  (binding [cf/flags (conj cf/flags :incremental-file-validation)]
    (db/tx-run! (assoc cfg ::sid/provider provider ::evidence/store store)
                #'fu/update-file (#'fu/commit-params params) :v2)))

(t/deftest a-nested-save-publishes-only-at-the-owning-commit
  (let [params (request)
        store  (evidence/create-store)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (nested-save cfg params store)
                  (t/is (true? (get-in @*probe* [:write :written])))
                  (t/is (= 1 (:req-count (cache/stats store))))))
    (check-cold-proof params)))

(t/deftest a-rollback-only-owner-discards-the-nested-publication
  (let [params (request)
        store  (evidence/create-store)]
    (db/tx-run! (assoc th/*system* ::db/rollback true) #(nested-save % params store))
    (t/is (true? (get-in @*probe* [:write :written])))
    (t/is (= 1 (:req-count (cache/stats store))))
    (t/is (= 1 (:revn (reload-file params))))))

(t/deftest an-independent-save-survives-an-outer-rollback
  (let [params (request)
        store  (evidence/create-store)]
    (db/tx-run! (assoc th/*system* ::db/rollback true)
                (fn [_]
                  (nested-save th/*system* params store)
                  (t/is (= 2 (:req-count (cache/stats store))))))
    (check-cold-proof params)))

(t/deftest cache-failure-cannot-suppress-the-commit-notification
  (let [params  (request)
        events  (atom [])
        publish mbus/pub!
        store   (reify cache/ICache
                  (get [_ _] nil)
                  (get [_ _ _]
                    (swap! events conj :failure)
                    (throw (ex-info "Cache unavailable" {})))
                  cache/ICacheStats
                  (stats [_] {:req-count 0}))]
    (with-redefs [mbus/pub! (fn [bus & {:keys [message] :as args}]
                              (when (= (:id params) (:file-id message))
                                (swap! events conj (:type message)))
                              (apply publish bus (mapcat identity args)))]
      (nested-save th/*system* params store))
    (t/is (= 2 (:revn (reload-file params))))
    (t/is (= [:failure :file-change] @events))
    (t/is (nil? (lookup params)))))
