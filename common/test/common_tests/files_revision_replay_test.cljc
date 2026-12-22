;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files-revision-replay-test
  (:require
   [app.common.data :as d]
   [app.common.files.change-patches :as patches]
   [app.common.files.changes :as changes]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.changes-json :as codec]
   [app.common.files.migrations :as migrations]
   [app.common.files.revision-replay :as replay]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.rect :as grc]
   [app.common.json :as json]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.types.file :as ctf]
   [app.common.types.file.revision :as ctfr]
   [app.common.types.objects-map :as omap]
   [app.common.types.shape :as cts]
   [app.common.types.tokens-lib :as tokens]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(t/deftest transport-requires-the-readers-context
  (let [context {:type :patch-file-context :version migrations/version}
        valid?  replay/valid-resolved-projection?]
    (t/is (valid? [context]))
    (t/is (not (valid? [])))
    (t/is (not (valid? [(update context :version inc)])))
    (t/is (not (valid? [(assoc context :add-features ["unknown/feature"])])))
    (t/is (not (valid? [(assoc context :migrations ["unknown"])])))
    (t/is (not (valid? [context {:type :del-page :id (uuid/next)}])))
    (t/is (valid? [context {:type :mod-page :id (uuid/next) :name "Renamed"}]))))

(t/deftest a-materialized-effect-replays-the-written-values
  (let [id     (uuid/next)
        before {:data {:colors {id {:id id :color "#123456"}} :plugin-data nil}}
        after  {:data {:colors {id {:id id :color "#abcdef" :modified-at (ct/now)}}}}
        effect (replay/describe-effect before after)]
    (t/is (replay/valid-resolved-projection? effect))
    (t/is (replay/valid-effect-links? before after effect))
    (t/is (= after (changes/process-file-changes before effect :exact)))))

(t/deftest unchanged-objects-stay-encoded-during-effect-derivation-and-replay
  (let [page-id   (uuid/next)
        edited    (uuid/next)
        retained  (uuid/next)
        shape     {:id edited :name "Old"}
        encoded   (transit/encode-str {:id retained :name "Unchanged"})
        objects   (omap/from-data {edited (transit/encode-str shape) retained encoded})
        path      [:data :pages-index page-id :objects]
        before    (assoc-in {} path objects)
        after     (assoc-in before (conj path edited) (assoc shape :name "New"))
        changes   (replay/describe-effect before after)]
    (t/is (= [{:type :patch-entry :page-id page-id :id edited :op :modify :set {:name "New"}}] changes))
    (t/is (replay/projection-matches? before after changes))
    (t/is (= encoded (omap/get-encoded objects retained)
             (omap/get-encoded (get-in after path) retained)))))

(t/deftest materialized-link-check-refuses-an-inconsistent-final-link
  (let [page-id (uuid/next)
        child   (uuid/next)
        parent  (uuid/next)
        path    [:data :pages-index page-id :objects]
        before  (assoc-in {} path {parent {:id parent :shapes []}})
        after   (assoc-in before (conj path child) {:id child :parent-id parent})
        effect  (replay/describe-effect before after)]
    (t/is (not (replay/valid-effect-links? before after effect)))))

(defn- roundtrip
  [payload]
  (-> payload transit/encode-str transit/decode-str))

(defn- commit
  [redo]
  {:id (uuid/next) :tags [:derived/migration] :redo-changes redo})

(t/deftest a-media-repair-receipt-replays-in-migration-order-in-both-formats
  (let [receipt      "internal/procs/media-refs"
        before       (ctf/make-file {:name "Media repair" :migrations migrations/available-migrations})
        applied      (into (d/ordered-set) (cons receipt migrations/available-migrations))
        after        (assoc before :migrations applied)
        effect       (replay/describe-effect before after)
        json         (-> (codec/encode-changes effect)
                         (json/encode :key-fn json/write-camel-key)
                         (json/decode :key-fn json/read-kebab-key)
                         (codec/decode-changes))
        transit      (roundtrip effect)
        play         #(changes/process-file-changes before % :exact)
        from-json    (play json)
        from-transit (play transit)]
    (t/is (not (contains? migrations/available-migrations receipt)))
    (t/is (= [{:type :patch-file-context :migrations (vec applied)}] effect json transit))
    (t/is (every? replay/valid-resolved-projection? [json transit]))
    (t/is (not-any? changes/valid-editor-change? effect))
    (t/is (= (vec applied) (vec (:migrations from-json)) (vec (:migrations from-transit))))
    (t/is (= (dissoc before :migrations) (dissoc from-json :migrations) (dissoc from-transit :migrations)))
    (t/is (not (migrations/need-migration? from-json)))))

(t/deftest a-nearby-receipt-name-does-not-authorize-replay
  (let [migrations (conj (vec migrations/available-migrations) "internal/procs/media-refs-v2")
        patch      {:type :patch-file-context :migrations migrations}]
    (t/is (changes/valid-change? patch))
    (t/is (not (replay/valid-resolved-projection? [patch])))))

(t/deftest the-media-repair-receipt-does-not-replace-required-migrations
  (let [migrations (conj (pop (vec migrations/available-migrations)) "internal/procs/media-refs")
        patch      {:type :patch-file-context :migrations migrations}]
    (t/is (changes/valid-change? patch))
    (t/is (not (replay/valid-resolved-projection? [patch])))))

(t/deftest resolved-effect-keeps-vector-normalization-with-equal-elements
  (let [page-id (uuid/parse "00000000-0000-0000-0000-000000000001")
        child   (uuid/parse "00000000-0000-0000-0000-000000000002")
        path    [:data :pages-index page-id :objects uuid/zero :shapes]
        before  (assoc-in {} path (list child))
        after   (assoc-in before path [child])
        effect  (replay/describe-effect before after)
        played  (replay/apply-revision before (roundtrip {:commits [(commit effect)]}))]
    (t/is (= [{:type :patch-entry :page-id page-id :id uuid/zero :op :modify
               :set {:shapes [child]}}]
             effect))
    (t/is (not (vector? (get-in before path))))
    (t/is (vector? (get-in played path)))
    (t/is (= [child] (get-in played path)))
    (t/is (not (replay/projection-matches? before after [])))))

(t/deftest replay-compares-instants-with-the-precision-of-both-transports
  (let [instant (ct/inst "2026-12-20T00:00:00.123456789Z")
        wire    (ct/inst "2026-12-20T00:00:00.123Z")
        later   (ct/inst "2026-12-20T00:00:00.124Z")]
    (t/is (= wire (roundtrip instant)))
    (t/is (patches/same-data? {:modified-at instant} {:modified-at wire}))
    (t/is (not (patches/same-data? {:modified-at instant} {:modified-at later})))))

(t/deftest ordinary-optimistic-rename-matches-the-resolved-effect-in-both-formats
  (let [page-id (uuid/parse "00000000-0000-0000-0000-000000000001")
        id      (uuid/parse "00000000-0000-0000-0000-000000000002")
        path    [:data :pages-index page-id :objects id]
        base    (assoc-in {} path (cts/setup-shape {:id id :type :rect :name "Old"}))
        edit    [{:type :mod-obj :page-id page-id :id id
                  :operations [{:type :set :attr :name :val "New"}]}]
        after   (assoc-in base (conj path :name) "New")
        effect  (replay/describe-effect base after)
        json    (-> (codec/encode-changes effect)
                    (json/encode :key-fn json/write-camel-key)
                    (json/decode :key-fn json/read-kebab-key)
                    (codec/decode-changes))]
    (t/is (= [{:type :patch-entry :page-id page-id :id id :op :modify :set {:name "New"}}] effect))
    (t/is (= after
             (update base :data changes/process-changes edit)
             (changes/process-file-changes base json :exact)
             (replay/apply-revision base (roundtrip {:commits [(commit effect)]}))))))

(t/deftest legacy-25-replays-as-an-exact-shape-replacement
  (let [file    (ctf/make-file {:name "Shape representation"})
        page-id (first (get-in file [:data :pages]))
        id      (uuid/next)
        path    [:data :pages-index page-id :objects id]
        object  (-> (into {} (cts/setup-shape {:id id :type :rect}))
                    (update :selrect #(into {} %)))
        before  (assoc-in file path object)
        redo    (migrations/emit-migration (:data before) "legacy-25")
        payload (roundtrip {:commits [(commit redo)]})]
    (t/is (= [{:type :patch-entry :page-id page-id :id id :op :replace}]
             (mapv #(dissoc % :value) redo)))
    (t/is (every? changes/valid-change? redo))
    (t/is (not-any? changes/valid-editor-change? redo))
    (let [after  (replay/apply-revision before payload)
          result (get-in after path)]
      (t/is (cts/shape? result))
      (t/is (grc/rect? (:selrect result)))
      (t/is (= (get-in (migrations/migrate-data (:data before) "legacy-25") (rest path))
               result)))))

(t/deftest exact-entry-replacement-requires-an-existing-slot
  (let [page-id (uuid/next)
        id      (uuid/next)
        value   (cts/setup-shape {:id id :type :rect})
        file    {:data {:pages-index {page-id {:objects {uuid/zero {:shapes [id]}}}}}}
        change  {:type :patch-entry :page-id page-id :id id :op :replace :value value}
        path    [:data :pages-index page-id :objects id]]
    (t/is (changes/valid-change? change))
    (t/is (not (changes/valid-change? (assoc change :section :pages-index))))
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (changes/process-file-changes file [change] :exact)))
    (t/is (= value (get-in (changes/process-file-changes
                            (assoc-in file path nil) [change] :exact)
                           path)))))

(t/deftest revision-has-only-one-executable-redo
  (let [id       (uuid/next)
        envelope {:id (uuid/next) :base-revn 0 :undo-group nil :tags []}
        redo     [{:type :del-page :id id}]
        payload  {:commits [(assoc envelope :redo-changes redo)]
                  :source-commits [envelope]}]
    (t/is (ctfr/valid-payload? payload))
    (t/is (not (ctfr/valid-payload? (assoc-in payload [:source-commits 0 :redo-changes] redo))))
    (t/is (not (ctfr/valid-payload? (assoc-in payload [:commits 0 :redo-changes 0 :type] :revision/del-page))))
    (t/is (not (ctfr/valid-payload? (assoc-in payload [:replacement :vern] 1))))))

(t/deftest candidate-shapes-include-only-the-target-page
  (let [page-id (uuid/next)
        id      (uuid/next)
        before  {id {:id id}}
        change  {:type :patch-entry :page-id page-id :id id :op :delete}]
    (t/is (= #{id} (changes/get-candidate-object-ids before {} page-id [change])))
    (t/is (empty? (changes/get-candidate-object-ids before {} (uuid/next) [change])))))

(t/deftest data-cleanup-is-limited-to-explicit-nil-fields
  (let [file   {:data {:recent-colors nil :options {:preserve nil}}}
        change (pcb/patch-data {:remove-nil [:recent-colors]})]
    (t/is (= {:data {:options {:preserve nil}}}
             (changes/process-file-changes file [change] :exact)))
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (changes/process-file-changes (assoc-in file [:data :recent-colors] [])
                                                 [change] :exact)))
    (t/is (not (changes/valid-change? (assoc change :set {:recent-colors []}))))))

(t/deftest entry-creation-distinguishes-absent-and-null-records
  (let [id     (uuid/next)
        file   {:data {:colors {}}}
        value  {:id id :color "#123456"}
        target {:section :colors :id id}
        change (pcb/patch-entry target {:op :create :value value})]
    (t/is (= value (get-in (changes/process-file-changes file [change] :exact)
                           [:data :colors id])))
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (changes/process-file-changes (assoc-in file [:data :colors id] nil)
                                                 [change] :exact)))
    (t/is (not (changes/valid-change? (assoc change :value {:objects {}}))))))

(t/deftest explicit-nil-page-selector-addresses-the-historical-page
  (let [value  {:name "Corrected legacy entry"}
        file   {:data {:pages-index {nil {:objects {nil {}}}}
                       :components {nil {:objects {nil {:name "Untouched"}}}}}}
        target {:page-id nil :id nil}
        redo   [(pcb/patch-entry target {:op :replace :value value})
                (pcb/patch-entry target {:op :delete})]
        after  (changes/process-file-changes file redo :exact)]
    (t/is (= {} (get-in after [:data :pages-index nil :objects])))
    (t/is (= (get-in file [:data :components]) (get-in after [:data :components])))))

(t/deftest stored-component-objects-and-the-component-record-have-distinct-destinations
  (let [id    (uuid/next)
        shape (uuid/next)
        path  [:data :components id]
        file  {:data {:components {id {:id id :name "Component"
                                       :objects {shape {:id shape :name "Child"}}}}}}
        redo  [(pcb/patch-entry {:section :components :id id}
                                {:op :modify :set {:name "Button"}})
               (pcb/patch-entry {:component-id id :id shape}
                                {:op :modify :set {:name "Label"}})]
        after (changes/process-file-changes file redo :exact)]
    (t/is (= "Button" (get-in after (conj path :name))))
    (t/is (= "Label" (get-in after (into path [:objects shape :name]))))
    (t/is (not (changes/valid-change? (assoc-in (first redo) [:set :objects] {}))))))

(t/deftest change-and-operation-types-have-unqualified-dispatch-values
  (let [types (fn [schema] (mapv first (drop 2 schema)))
        change-types (types changes/schema:change)
        op-types     (types changes/schema:operation)]
    (t/is (= (count change-types) (count (set change-types))))
    (t/is (= (count op-types) (count (set op-types))))
    (t/is (every? simple-keyword? (concat change-types op-types)))))

(t/deftest full-page-replacement-checks-changed-links-before-delivery
  (let [file    (ctf/make-file {:name "Page links"})
        page-id (first (get-in file [:data :pages]))
        path    [:data :pages-index page-id]
        child   (uuid/next)
        page    (get-in file path)
        broken  (assoc-in page [:objects uuid/zero :shapes] [child])
        change  (pcb/patch-entry {:section :pages-index :id page-id}
                                 {:op :replace :value broken})]
    (t/is (= broken (get-in (replay/apply-changes file [change]) path)))
    (t/is (not (replay/projection-matches? file (assoc-in file path broken) [change])))))

(t/deftest replay-uses-each-commits-reception-time
  (let [id-a     (uuid/next)
        id-b     (uuid/next)
        before   {:data {:colors {id-a {:id id-a :name "Red" :color "#ff0000"}
                                  id-b {:id id-b :name "Blue" :color "#0000ff"}}}}
        date-a   (ct/inst 2000)
        date-b   (ct/inst 1000)
        payload  {:commits [(assoc (commit [{:type :mod-color
                                             :color {:id id-a :name "Red A" :color "#ff0000"}}])
                                   :received-at date-a)
                            (assoc (commit [{:type :mod-color
                                             :color {:id id-b :name "Blue B" :color "#0000ff"}}])
                                   :received-at date-b)]}
        result   (with-redefs [ct/now (constantly (ct/inst 3000))]
                   (replay/apply-revision before (roundtrip payload)))]
    (t/is (= date-a (get-in result [:data :colors id-a :modified-at])))
    (t/is (= date-b (get-in result [:data :colors id-b :modified-at])))))

(t/deftest replay-does-not-promote-legacy-color-timestamp-to-reception-time
  (let [id      (uuid/next)
        before  {:data {:colors {id {:id id :name "Red" :color "#ff0000"}}}}
        now     (ct/inst 3000)
        redo    {:type :mod-color
                 :color {:id id :name "Red A" :color "#ff0000" :modified-at (ct/inst 1000)}}
        result  (with-redefs [ct/now (constantly now)]
                  (replay/apply-revision before (roundtrip {:commits [(commit [redo])]})))]
    (t/is (= now (get-in result [:data :colors id :modified-at])))))

(defn- component-replay-fixture
  []
  (let [base     (ctf/make-file {:name "Components"})
        page-id  (first (get-in base [:data :pages]))
        shape-id (uuid/next)
        comp-id  (uuid/next)
        initial  (ct/inst 500)
        shape    (cts/setup-shape {:id shape-id :type :frame :name "Old"
                                   :parent-id uuid/zero :frame-id uuid/zero :main-instance true
                                   :component-root true :component-id comp-id :component-file (:id base)})
        path     [:data :components comp-id]
        file     (-> (changes/process-file-changes base [{:type :add-obj :page-id page-id
                                                          :id shape-id :obj shape
                                                          :parent-id uuid/zero :frame-id uuid/zero}])
                     (assoc-in path {:id comp-id :name "Old" :path "" :main-instance-id shape-id
                                     :main-instance-page page-id :modified-at initial}))
        touched  {:type :mod-obj :page-id page-id :id shape-id
                  :operations [{:type :set :attr :opacity :val 0.4}]}]
    {:file file :path path :comp-id comp-id :initial initial :touched touched}))

(defn- replay-commits
  [file commits]
  (with-redefs [ct/now (constantly (ct/inst 3000))]
    (replay/apply-revision file {:commits commits})))

(defn- check-grouped-component-replay
  [file path first-commit second-commit expected-date]
  (let [grouped  (replay-commits file [first-commit second-commit])
        separate (replay-commits (replay-commits file [first-commit]) [second-commit])
        result   (get-in grouped path)]
    (t/is (= (get-in separate path) result))
    (t/is (= expected-date (:modified-at result)))
    result))

(t/deftest replay-dates-components-in-redo-order-not-touched-order
  (let [{:keys [file path comp-id touched]} (component-replay-fixture)
        edited-at (ct/inst 2000)
        named-at  (ct/inst 1000)
        edited    (assoc (commit [touched]) :received-at edited-at)
        renamed   (assoc (commit [{:type :mod-component :id comp-id :name "New"}])
                         :received-at named-at)]
    (check-grouped-component-replay file path edited renamed named-at)
    (check-grouped-component-replay file path renamed edited edited-at)))

(t/deftest replay-keeps-a-component-touch-when-the-next-commit-adds-an-annotation
  (let [{:keys [file path comp-id touched]} (component-replay-fixture)
        edited-at (ct/inst 2000)
        edited    (assoc (commit [touched]) :received-at edited-at)
        changes   (-> (pcb/empty-changes nil)
                      (pcb/with-library-data (:data file))
                      (pcb/update-component comp-id #(assoc % :annotation "Note")))
        annotated (assoc (commit (:redo-changes changes)) :received-at (ct/inst 1000))
        result    (check-grouped-component-replay file path edited annotated edited-at)]
    (t/is (= "Note" (:annotation result)))))

(t/deftest replay-orders-a-component-touch-and-an-explicit-write-equal-to-the-base
  (let [{:keys [file path comp-id initial touched]} (component-replay-fixture)
        edited-at (ct/inst 2000)
        dated-at  (ct/inst 1000)
        edited    (assoc (commit [touched]) :received-at edited-at)
        dated     (assoc (commit [{:type :mod-component :id comp-id :modified-at initial}])
                         :received-at dated-at)]
    (check-grouped-component-replay file path edited dated dated-at)
    (check-grouped-component-replay file path dated edited edited-at)))

(t/deftest replay-orders-two-explicit-component-date-writes-by-redo-order
  (let [{:keys [file path comp-id]} (component-replay-fixture)
        first-at  (ct/inst 2000)
        second-at (ct/inst 1000)
        dated     (assoc (commit [{:type :mod-component :id comp-id :modified-at second-at}])
                         :received-at first-at)
        redated   (assoc (commit [{:type :mod-component :id comp-id :modified-at first-at}])
                         :received-at second-at)]
    (check-grouped-component-replay file path dated redated second-at)))

(t/deftest replay-preserves-a-date-forwarded-by-an-unstamped-component-annotation
  (let [{:keys [file path comp-id]} (component-replay-fixture)
        date   (ct/inst 1500)
        legacy (commit [{:type :mod-component :id comp-id :annotation "Old format"
                         :modified-at date}])
        result (get-in (replay-commits file [legacy]) path)]
    (t/is (= "Old format" (:annotation result)))
    (t/is (= date (:modified-at result)))))

(t/deftest replay-keeps-an-unstamped-component-date-write-in-a-dated-batch
  (let [{:keys [file path comp-id touched]} (component-replay-fixture)
        edited (assoc (commit [touched]) :received-at (ct/inst 2000))
        date   (ct/inst 1500)
        legacy (commit [{:type :mod-component :id comp-id :modified-at date}])
        result (get-in (replay-commits file [edited legacy]) path)]
    (t/is (= date (:modified-at result)))))

(t/deftest replay-dates-the-hidden-theme-from-the-activation-commit
  (let [date    (ct/inst 1000)
        file    {:data {}}
        item    {:type :set-tokens-status :theme-ids #{} :set-ids #{}}
        payload {:commits [(assoc (commit [item]) :received-at date)]}
        result  (with-redefs [ct/now (constantly (ct/inst 3000))]
                  (replay/apply-revision file (roundtrip payload)))
        theme   (tokens/get-theme (get-in result [:data :tokens-lib]) tokens/hidden-theme-id)]
    (t/is (= date (tokens/get-modified-at theme)))))

(t/deftest replay-dates-only-the-themes-affected-by-a-set-deletion
  (let [initial (ct/inst 1000)
        date    (ct/inst 2000)
        brand   (tokens/make-token-set :name "Brand" :modified-at initial)
        dark    (tokens/make-token-theme :name "Dark" :sets #{"Brand"} :modified-at initial)
        light   (tokens/make-token-theme :name "Light" :modified-at initial)
        lib     (-> (tokens/make-tokens-lib)
                    (tokens/add-set brand)
                    (tokens/add-theme dark)
                    (tokens/add-theme light))
        file    {:data {:tokens-lib lib}}
        item    {:type :set-token-set :id (tokens/get-id brand) :attrs nil}
        payload {:commits [(assoc (commit [item]) :received-at date)]}
        result  (with-redefs [ct/now (constantly (ct/inst 3000))]
                  (replay/apply-revision file payload))
        lib     (get-in result [:data :tokens-lib])]
    (t/is (= date (tokens/get-modified-at (tokens/get-theme lib (:id dark)))))
    (t/is (= initial (tokens/get-modified-at (tokens/get-theme lib (:id light)))))))

(t/deftest resolved-context-between-ordinary-batches
  (let [file    (ctf/make-file {:name "Mixed" :features #{"old"}})
        page-id (first (get-in file [:data :pages]))
        context {:type :patch-file-context :version 9 :migrations ["z" "a"]
                 :add-features ["new"] :remove-features ["old"]}
        items   [{:type :mod-page :id page-id :name "Before"}
                 context
                 {:type :mod-page :id page-id :name "After"}]
        result  (replay/apply-revision file (roundtrip {:commits [(commit items)]}))]
    (t/is (changes/valid-change? context))
    (t/is (not (changes/valid-change? (assoc context :revn 99))))
    (t/is (= (-> file
                 (assoc :version 9 :features #{"new"} :migrations (d/ordered-set "z" "a"))
                 (assoc-in [:data :pages-index page-id :name] "After"))
             result))
    (t/is (= ["z" "a"] (vec (:migrations result))))
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (changes/process-changes (:data file) [context] false)))
    (t/is (= (:data result) (changes/process-changes (:data file) (list (last items)) false)))))

(t/deftest retired-container-operations-are-not-readable
  (let [file    (ctf/make-file {:name "Legacy"})
        page-id (first (get-in file [:data :pages]))
        id      (uuid/next)
        items   [{:type :revision/patch-container :section :pages-index :id page-id
                  :put {id {:id id :name "Resolved"}} :remove []}
                 {:type :revision/context :version 6}]
        payload {:commits [(commit items)]}]
    (t/is (not-any? changes/valid-change? items))
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (replay/apply-revision file (roundtrip payload))))))

(t/deftest checked-replay-sees-the-candidate-left-by-the-preceding-change
  (let [file    (ctf/make-file {:name "Checked"})
        page-id (uuid/next)
        changes [{:type :add-page :id page-id :name "New"}
                 {:type :mod-page :id page-id :name "Renamed"}]
        valid?  (fn [data {:keys [id type]}]
                  (or (= type :add-page) (contains? (:pages-index data) id)))
        result  (changes/process-file-changes file changes :exact valid?)]
    (t/is (= "Renamed" (get-in result [:data :pages-index page-id :name])))))

(t/deftest checked-replay-does-not-return-a-partial-file
  (let [file    (ctf/make-file {:name "Checked"})
        page-id (first (get-in file [:data :pages]))
        changes [{:type :del-page :id page-id}
                 {:type :mod-page :id page-id :name "Missing"}]
        valid?  (fn [data {:keys [id]}] (contains? (:pages-index data) id))]
    (t/is (nil? (changes/process-file-changes file changes :exact valid?)))))

(defn- check-replay
  [before after]
  (let [redo    (replay/derive-resolved before after)
        payload (roundtrip {:commits [(commit redo)]})
        result  (replay/apply-revision before payload)]
    (t/is (vector? redo))
    (t/is (every? changes/valid-change? redo))
    (t/is (not-any? changes/valid-editor-change? redo))
    (t/is (= after (replay/apply-changes before redo)))
    (t/is (= after result))
    (t/is (= (vec (:migrations after)) (vec (:migrations result))))
    redo))

(t/deftest resolved-stroke-migration-preserves-concurrent-rename
  (let [file    (ctf/make-file {:name "Concurrent"})
        page-id (first (get-in file [:data :pages]))
        id      (uuid/next)
        path    [:data :pages-index page-id :objects id]
        shape   (assoc (cts/setup-shape {:id id :type :rect})
                       :applied-tokens {:stroke-width "old" :stroke-width-top "custom"})
        before  (assoc-in file path shape)
        after   (update before :data migrations/migrate-data "0031-migrate-stroke-width-token-attr")
        items   (patches/derive-objects {:page-id page-id} {id shape} {id (get-in after path)})
        rename  [{:type :mod-obj :page-id page-id :id id
                  :operations [{:type :set :attr :name :val "Peer"}]}]
        apply'  changes/process-file-changes
        result  (apply' (apply' before rename) (roundtrip items))]
    (t/is (= (apply' after rename) result))
    (t/is (= result (apply' result items)))
    (t/is (= #{:type :page-id :id :op :tokens} (set (keys (first items)))))
    (t/is (cts/shape? (get-in result path)))
    (t/is (= "custom" (get-in result (conj path :applied-tokens :stroke-width-top))))))

(t/deftest stroke-migration-emits-exact-token-key-changes
  (let [migration "0031-migrate-stroke-width-token-attr"
        file      (ctf/make-file {:name "Migration"})
        page-id   (first (get-in file [:data :pages]))
        shape-id  (uuid/next)
        comp-id   (uuid/next)
        shape     (assoc (cts/setup-shape {:id shape-id :type :rect})
                         :applied-tokens {:stroke-width "old" :stroke-width-top nil
                                          :fill "unrelated"}
                         :touched #{:fill-group})
        page-path [:data :pages-index page-id :objects shape-id]
        comp-path [:data :components comp-id :objects shape-id]
        before    (-> file (assoc-in page-path shape) (assoc-in comp-path shape))
        redo      (migrations/emit-migration (:data before) migration)
        result    (replay/apply-revision before (roundtrip {:commits [(commit redo)]}))
        expected  {:stroke-width-top nil :stroke-width-right "old"
                   :stroke-width-bottom "old" :stroke-width-left "old" :fill "unrelated"}]
    (t/is (= 2 (count redo)))
    (t/is (every? #(= :patch-entry (:type %)) redo))
    (t/is (= (assoc shape :applied-tokens expected) (get-in result page-path) (get-in result comp-path)))
    (t/is (= result (replay/apply-revision result {:commits [(commit redo)]})))
    (t/is (= [] (migrations/emit-migration (:data result) migration)))))

(t/deftest migration-runner-records-a-migration-with-no-content-effect
  (let [migration "0031-migrate-stroke-width-token-attr"
        file      (ctf/make-file {:name "Migration"})
        before    (assoc file :migrations (disj migrations/available-migrations migration))
        libs      (delay (throw (ex-info "unneeded libraries" {})))
        migrated  (migrations/migrate-file before libs)]
    (t/is (= [] (migrations/get-emitted-changes migrated)))
    (t/is (= #{migration} (set (::migrations/migrated (meta migrated)))))
    (t/is (= migrations/available-migrations (:migrations migrated)))
    (t/is (not (realized? libs)))))

(t/deftest migration-without-an-emitter-is-rejected
  (let [file (ctf/make-file {:name "Migration"})]
    (with-redefs [migrations/available-migrations (conj migrations/available-migrations "unknown-migration")]
      (t/is (thrown? #?(:clj Exception :cljs js/Error)
                     (migrations/migrate-file file nil))))))

(t/deftest legacy-migration-removes-only-nil-root-entries
  (let [migration "legacy-37"
        before    (-> (ctf/make-file {:name "Historical nil values"})
                      (update :data assoc :recent-colors nil :legacy-flag false)
                      (assoc-in [:data :options :missing] nil))
        expected  (update before :data dissoc :recent-colors)
        redo      (migrations/emit-migration (:data before) migration)
        payload   (roundtrip {:commits [(commit redo)]})]
    (t/is (= [{:type :patch-data :remove-nil [:recent-colors]}] redo))
    (t/is (= expected (replay/apply-revision before payload)))
    (t/is (= [] (migrations/emit-migration (:data expected) migration)))
    (t/is (replay/projection-matches? before expected redo))
    (t/is (not (replay/projection-matches? expected expected redo)))
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (replay/apply-revision before {:commits [(commit [(assoc (first redo) :path [:options])])]})))))

(t/deftest legacy-shape-and-matrix-migrations-compose-as-canonical-redo
  (let [typed     "legacy-25"
        matrices  "legacy-26"
        file      (ctf/make-file {:name "Historical shape type"})
        page-id   (first (get-in file [:data :pages]))
        shape-id  (uuid/next)
        path      [:data :pages-index page-id :objects shape-id]
        shape     (-> (into {} (cts/setup-shape {:id shape-id :type :rect}))
                      (update :selrect #(into {} %))
                      (dissoc :transform :transform-inverse))
        before    (-> file
                      (assoc :migrations (disj migrations/available-migrations typed matrices))
                      (assoc-in path shape))
        target    (migrations/migrate-file before nil)
        redo      (migrations/get-emitted-changes target)
        result    (replay/apply-revision before (roundtrip {:commits [(commit redo)]}))]
    (t/is (= [:patch-entry :patch-entry] (mapv :type redo)))
    (t/is (= [:replace :modify] (mapv :op redo)))
    (t/is (cts/shape? (get-in result path)))
    (t/is (= (gmt/matrix) (get-in result (conj path :transform)) (get-in result (conj path :transform-inverse))))
    (t/is (= (:data target) (:data result)))
    (t/is (= [] (migrations/emit-migration (:data result) matrices)))
    (t/is (= [] (migrations/emit-migration (:data result) "legacy-53")))
    (t/is (replay/valid-resolved-projection? redo))))

(t/deftest legacy-shadow-adjustment-is-not-rerun-by-replay
  (let [migration "legacy-67"
        file      (ctf/make-file {:name "Historical shadow order"})
        page-id   (first (get-in file [:data :pages]))
        shape-id  (uuid/next)
        path      [:data :pages-index page-id :objects shape-id]
        shadows   [{:id (uuid/next) :color {:color "#123456"}}
                   {:id (uuid/next) :color {:color "#abcdef"}}]
        before    (assoc-in file path (assoc (cts/setup-shape {:id shape-id :type :rect}) :shadow shadows))
        redo      (migrations/emit-migration (:data before) migration)
        payload   (roundtrip {:commits [(commit redo)]})
        result    (replay/apply-revision before payload)]
    (t/is (= (vec (reverse shadows)) (get-in result (conj path :shadow))))
    (t/is (= result (replay/apply-revision result payload)))))

(t/deftest historical-nil-object-is-removed-after-earlier-shape-migrations
  (let [typed     "legacy-25"
        matrices  "legacy-26"
        remove-id "0036-clear-nil-keys-in-objects"
        file      (ctf/make-file {:name "Nil historical object"})
        page-id   (first (get-in file [:data :pages]))
        path      [:data :pages-index page-id :objects]
        before    (-> file
                      (assoc :migrations (disj migrations/available-migrations typed matrices remove-id))
                      (assoc-in (conj path nil) nil))
        target    (migrations/migrate-file before nil)
        redo      (migrations/get-emitted-changes target)
        payload   (roundtrip {:commits [(commit redo)]})]
    (t/is (= (:data file) (:data target) (:data (replay/apply-revision before payload))))
    (t/is (= :patch-entry (:type (first redo))))
    (t/is (= {:page-id page-id :id nil :op :delete :type :patch-entry} (last redo)))))

(t/deftest historic-fields-compose-in-their-recorded-migration-order
  (let [ids      ["legacy-2" "legacy-5" "legacy-46" "legacy-59" "legacy-66"]
        file     (ctf/make-file {:name "Historical fields"})
        page-id  (first (get-in file [:data :pages]))
        shape-id (uuid/next)
        page     [:data :pages-index page-id :objects]
        path     (conj page shape-id)
        shape    (-> (cts/setup-shape {:id shape-id :type :rect
                                       :parent-id uuid/zero :frame-id uuid/zero})
                     (dissoc :r1 :r2 :r3 :r4)
                     (assoc :component-id (uuid/next) :thumbnail "stale"
                            :touched ["fill-group"] :rx 6))
        before   (-> file
                     (assoc :migrations (reduce disj migrations/available-migrations ids))
                     (assoc-in (conj page uuid/zero :shapes) (list shape-id))
                     (assoc-in path shape))
        after    (migrations/migrate-file before nil)
        redo      (migrations/get-emitted-changes after)
        payload  (roundtrip {:commits [(commit redo)]})
        result   (replay/apply-revision before payload)
        children (get-in result (conj page uuid/zero :shapes))]
    (t/is (= ids (vec (::migrations/migrated (meta after)))))
    (t/is (= 5 (count redo)))
    (t/is (= [shape-id] children))
    (t/is (vector? children))
    (t/is (= (-> shape
                 (assoc :component-file (:id file) :touched #{:fill-group}
                        :r1 6 :r2 6 :r3 6 :r4 6)
                 (dissoc :thumbnail))
             (get-in result path)))
    (t/is (= (:data after) (:data result)))
    (t/is (= result (replay/apply-revision result payload)))))

(t/deftest resolved-modification-never-creates-its-destination
  (let [page-id (uuid/next)
        id      (uuid/next)
        before  {id {:id id :name "Old" :hidden nil}}
        after   {id {:id id :name "New" :locked nil}}
        items   (patches/derive-objects {:page-id page-id} before after)
        page    {:pages-index {page-id {:objects {}}}}]
    (t/is (= {} (changes/process-changes {} items)))
    (t/is (= page (changes/process-changes page items)))
    (t/is (= after (get-in (changes/process-changes
                            (assoc-in page [:pages-index page-id :objects] before) items)
                           [:pages-index page-id :objects])))
    (t/is (not (patches/target-present? page (first items))))
    (t/is (= {} (changes/process-changes {} (patches/derive-objects {:component-id page-id} before after))))))

(t/deftest public-stroke-token-change-on-independent-shape
  (let [file     (ctf/make-file {:name "Public change"})
        page-id  (first (get-in file [:data :pages]))
        shape-id (uuid/next)
        path     [:data :pages-index page-id :objects shape-id]
        shape    (assoc (cts/setup-shape {:id shape-id :type :rect})
                        :applied-tokens {:stroke-width "old"})
        before   (assoc-in file path shape)
        after    (update before :data migrations/migrate-data "0031-migrate-stroke-width-token-attr")
        change   {:type :mod-obj :page-id page-id :id shape-id
                  :operations [{:type :set :attr :applied-tokens
                                :val (:applied-tokens (get-in after path))}]}
        payload  {:commits [{:redo-changes [change]}]}]
    (t/is (= after (replay/apply-revision before (roundtrip payload))))))

(t/deftest stroke-tokens-on-main-and-deleted-component
  (let [file         (ctf/make-file {:name "Tokens"})
        page-id      (first (get-in file [:data :pages]))
        component-id (uuid/next)
        shape-id     (uuid/next)
        shape        (-> (cts/setup-shape {:id shape-id :type :rect})
                         (assoc :applied-tokens {:stroke-width "old" :stroke-width-top "top"}))
        before       (-> file
                         (assoc-in [:data :pages-index page-id :objects shape-id]
                                   (assoc shape :main-instance true :component-id component-id))
                         (assoc-in [:data :components component-id]
                                   {:id component-id :modified-at (:created-at file)})
                         (assoc-in [:data :components (uuid/next)]
                                   {:deleted true :objects {shape-id shape}}))
        after        (update before :data migrations/migrate-data "0031-migrate-stroke-width-token-attr")
        redo         (check-replay before after)
        applied      (get-in after [:data :pages-index page-id :objects shape-id :applied-tokens])]
    (t/is (= "top" (:stroke-width-top applied)))
    (t/is (= "old" (:stroke-width-bottom applied)))
    (t/is (not (contains? applied :stroke-width)))
    (t/is (= [shape-id shape-id] (mapv :id redo)))
    (t/is (every? #(= :patch-entry (:type %)) redo))))

(t/deftest resolved-records-do-not-replace-other-fields
  (let [id     (uuid/next)
        path   [:data :colors id]
        before (assoc-in (ctf/make-file {:name "Records"}) path {:id id :name "Old" :opacity 1})
        after  (assoc-in before (conj path :name) "New")
        items  (check-replay before after)
        peer   #(assoc-in % (conj path :opacity) 0.5)]
    (t/is (= {:name "New"} (:set (first items))))
    (t/is (= (peer after) (changes/process-file-changes (peer before) items)))
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (replay/apply-changes (update-in before [:data :colors] dissoc id) items)))))

(t/deftest resolved-container-objects-presence
  (let [id     (uuid/next)
        path   [:data :components id :objects]
        before (assoc-in (ctf/make-file {:name "Components"}) [:data :components id] {:id id})
        empty' (assoc-in before path {})
        after  (assoc-in empty' (conj path (uuid/next)) {:name "Recovered"})]
    (check-replay before empty')
    (check-replay before after)
    (check-replay after before)
    (check-replay after (assoc-in before path nil))))

(t/deftest resolved-structural-repair-only-patches-parent
  (let [file    (ctf/make-file {:name "Repair"})
        page-id (first (get-in file [:data :pages]))
        id      (uuid/next)
        before  (assoc-in file [:data :pages-index page-id :objects id]
                          (cts/setup-shape {:type :rect :id id :parent-id uuid/zero}))
        after   (update before :data migrations/migrate-data "0032-fix-children-not-in-parent")
        items   (check-replay before after)]
    (t/is (= [uuid/zero] (mapv :id items)))
    (t/is (= {:shapes [id]} (:set (first items))))))

(t/deftest resolved-creation-refuses-conflicting-identities
  (let [file  (ctf/make-file {:name "Collision"})
        path  [:data :media (uuid/next)]
        after (assoc-in file path {:name "Image"})
        items (check-replay file after)]
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (changes/process-file-changes (assoc-in file path {:name "Peer"}) items)))))

(t/deftest nil-object-removal-and-ordered-migration-context
  (let [migration "0036-clear-nil-keys-in-objects"
        file      (ctf/make-file {:name "Trash" :migrations (disj migrations/available-migrations migration)})
        page-id   (first (get-in file [:data :pages]))
        before    (-> file
                      (assoc-in [:data :pages-index page-id :objects nil] nil)
                      (assoc-in [:data :components (uuid/next)]
                                {:deleted true :objects {nil {:points []}}}))
        after     (-> before
                      (update :data migrations/migrate-data migration)
                      (update :migrations conj migration))]
    (check-replay before after)))

(t/deftest legacy-migration-chain
  (let [file (ctf/make-file {:name "Legacy" :version 5})]
    (check-replay file (migrations/migrate-file file (delay {})))))

(t/deftest context-only-and-administrative-metadata
  (let [file (ctf/make-file {:name "Original" :migrations (d/ordered-set "a" "b")})]
    (t/is (= [] (replay/derive-changes file (assoc file :revn 3 :name "Other"))))
    (check-replay file (assoc file :features #{"fdata/path-data"}))
    (check-replay file (assoc file :migrations (d/ordered-set "b" "a")))))

(t/deftest section-presence-and-record-deletion
  (let [file   (ctf/make-file {:name "Assets"})
        before (update file :data assoc :version 5 :colors {(uuid/next) {:name "Old"}})
        after  (update before :data #(-> % (dissoc :version) (assoc :colors {} :tokens-source nil)))]
    (check-replay before after)))

(t/deftest token-library-roundtrip-does-not-create-another-change
  (let [file   (ctf/make-file {:name "Tokens"})
        lib    (binding [ct/*change-instant* (ct/inst 1000)] (tokens/make-tokens-lib))
        after  (assoc-in file [:data :tokens-lib] lib)
        items  (replay/derive-resolved file after)
        result (replay/apply-changes file (roundtrip items))]
    (t/is (tokens/tokens-lib? (get-in result [:data :tokens-lib])))
    (t/is (= [] (replay/derive-resolved after result)))))

(t/deftest resolved-set-deletion-keeps-the-historical-theme-dates
  (let [initial   (ct/inst 1000)
        saved-at  (ct/inst 2000)
        replay-ms 3000
        brand     (tokens/make-token-set :name "Brand" :modified-at initial)
        core      (tokens/make-token-set :name "Core" :modified-at initial)
        hidden    (tokens/make-hidden-theme :modified-at initial)
        dark      (tokens/make-token-theme :name "Dark" :sets #{"Core"} :modified-at initial)
        library   (tokens/make-tokens-lib)
        before    (-> library (tokens/add-set brand) (tokens/add-set core)
                      (tokens/add-theme hidden) (tokens/add-theme dark))
        ;; Older saves also dated themes that did not refer to the deleted set.
        saved     (-> library (tokens/add-set core)
                      (tokens/add-theme (assoc hidden :modified-at saved-at))
                      (tokens/add-theme (assoc dark :modified-at saved-at)))
        path      [:data :tokens-lib]
        file      (assoc-in (ctf/make-file {:name "Tokens"}) path before)
        effect    [{:type :patch-data :set {:tokens-lib saved}}]
        payload   (roundtrip {:commits [(commit effect)]})
        result    #?(:clj (binding [ct/*clock* (ct/fixed-clock replay-ms)]
                            (replay/apply-revision file payload))
                     :cljs (with-redefs [ct/now (constantly (ct/inst replay-ms))]
                             (replay/apply-revision file payload)))
        lib       (get-in result path)]
    (t/is (replay/valid-resolved-projection? (get-in payload [:commits 0 :redo-changes])))
    (t/is (= ["Core"] (vec (tokens/get-set-names lib))))
    (t/is (= #{"Core"} (:sets (tokens/get-theme lib (:id dark)))))
    (t/is (= [2000 2000] (mapv (comp inst-ms :modified-at) (tokens/get-themes lib))))
    (t/is (patches/same-data? (assoc (:data file) :tokens-lib saved) (:data result)))))

(t/deftest simultaneous-asset-and-container-changes
  (let [file    (ctf/make-file {:name "Assets"})
        page-id (first (get-in file [:data :pages]))
        id      (uuid/next)
        before  (assoc-in file [:data :colors id] {:name "Original"})
        after   (-> before
                    (assoc-in [:data :colors id :name] "Updated")
                    (assoc-in [:data :media (uuid/next)] {:name "Image"})
                    (assoc-in [:data :pages-index page-id :name] "New page name")
                    (assoc-in [:data :pages-index page-id :objects uuid/zero :name] "New root name"))]
    (check-replay before after)))

(t/deftest ordinary-and-internal-commits-in-order
  (let [file    (ctf/make-file {:name "Page"})
        page-id (first (get-in file [:data :pages]))
        rename  (fn [name] {:type :mod-page :id page-id :name name})
        first'  (assoc-in file [:data :pages-index page-id :name] "First")
        second' (assoc-in file [:data :pages-index page-id :name] "Second")
        public  {:redo-changes [(rename "First")]}
        system  (commit (replay/derive-changes first' second'))]
    (t/is (= first' (replay/apply-revision file {:commits [public]})))
    (t/is (= second' (replay/apply-revision file {:commits [public system]})))
    (t/is (= first' (replay/apply-revision file {:commits [system public]})))))

(t/deftest internal-repair-records-the-exact-operations
  (let [file    (ctf/make-file {:name "Repair"})
        page-id (first (get-in file [:data :pages]))
        first'  (assoc-in file [:data :pages-index page-id :objects nil] {})
        after   (-> first'
                    (update :data migrations/migrate-data "0036-clear-nil-keys-in-objects")
                    (assoc :features #{"components/v2"}))
        payload {:commits [(commit (replay/derive-changes first' after))]}]
    (t/is (= after (replay/apply-revision first' (roundtrip payload))))))

(t/deftest a-commit-without-effective-operations-preserves-the-base
  (let [file (ctf/make-file {:name "Unchanged"})]
    (t/is (= file (replay/apply-revision file (roundtrip {:commits [(commit [])]}))))))

(t/deftest unsupported-replay-fails-closed
  (let [file (ctf/make-file {:name "Unsupported"})]
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (replay/derive-resolved file (assoc-in file [:data :unknown] {}))))
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (replay/apply-changes file [{:type :revision/unknown}])))
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (replay/apply-revision file {:replacement {:vern 1 :snapshot-id (uuid/next)}})))
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (replay/apply-revision file {:commits [(commit [{:type :unknown}])]})))))

(t/deftest unresolved-pointer-is-not-a-replay-value
  (let [file  (ctf/make-file {:name "Pointer"})
        after (assoc-in file [:data :options :nested] (transit/->Pointer (uuid/next) nil))]
    (t/is (thrown? #?(:clj Exception :cljs js/Error)
                   (replay/derive-resolved file after)))))
