;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.save-scope-test
  (:require
   [app.common.data :as d]
   [app.common.files.changes :as cpc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.validate :as val]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes :as gsh]
   [app.common.logic.shapes :as cls]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.variants :as thv]
   [app.common.transit :as transit]
   [app.common.types.objects-map :as omap]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [app.features.fdata :as fdata]
   [app.features.save.scope :as scope]
   [app.features.save.tree :as tree]
   [app.util.blob :as blob]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(defn- sample
  []
  (-> (thf/sample-file :file :page-label :page)
      (tho/add-frame-with-child :frame :rect)
      (thf/add-sample-page :other)
      (tho/add-text :text "Before")))

(defn- edit
  [page shape attr value]
  {:type :mod-obj :page-id (thi/id page) :id (thi/id shape)
   :operations [{:type :set :attr attr :val value}]})

(defn- plugin
  []
  {:type :set-plugin-data :page-id (thi/id :other) :object-type :shape :object-id (thi/id :text)
   :namespace :test :key "key" :value "value"})

(defn- reread
  [file]
  (-> file
      (update :data fdata/process-pointers deref)
      (blob/encode {:version 4})
      (blob/decode)
      (fdata/enable-pointer-map)))

(defn- control
  [file changes]
  (let [file (reread file)]
    (try
      (val/validate-file-affected! file {(:id file) file} changes)
      (val/validate-file-schema-affected! file changes)
      :ok
      (catch clojure.lang.ExceptionInfo cause
        (let [{:keys [code details]} (ex-data cause)]
          (if (= :referential-integrity code) (mapv :code details) code))))))

(defn- get-proof
  [before changes]
  (let [file  (reread before)
        scope (val/get-affected-scope changes)]
    (val/validate-file-affected! file {(:id file) file} changes)
    (val/validate-file-schema-affected! file changes)
    (when-let [facts (tree/get-facts file scope)]
      (merge (select-keys before [:id :revn :vern :version :features])
             facts
             {:rules (:version val/affected-rules)
              :library-reads []
              :scope scope
              :order (val/get-affected-order (:data file) scope)}))))

(defn- apply-redo
  [file changes]
  (let [before (-> file fdata/enable-objects-map reread)
        proof  (get-proof before changes)
        after  (-> before
                   (update :revn inc)
                   (update :data #(d/without-nils (cpc/process-changes % changes))))]
    {:before before :after after :changes changes :proof proof}))

(defn- attempt
  [file changes]
  (let [state (apply-redo file changes)]
    (t/is (some? (:proof state)))
    state))

(defn- decide
  [{:keys [proof before after changes]}]
  (scope/decide proof before after {(:id before) before} changes))

(defn- check
  [{:keys [after changes] :as attempt} mode expected]
  ;; Encode the control only after the selector has seen the pending writes.
  (let [result (decide attempt)]
    (t/is (= mode (:mode result)))
    (if (= :both mode)
      (t/is (= {:mode :both} result))
      (do
        (t/is (= #{:mode :reason} (set (keys result))))
        (t/is (keyword? (:reason result)))))
    (t/is (= expected (control after changes)))))

(defn- style-attempt
  []
  (let [file (sample)]
    (attempt file [(edit :page :rect :opacity 0.5)])))

(defn- shape-path
  [page shape]
  [:after :data :pages-index (thi/id page) :objects (thi/id shape)])

(t/deftest mixed-local-edits-and-derived-token-reset
  (let [file    (sample)
        file    (assoc-in file [:data :pages-index (thi/id :page) :objects (thi/id :rect) :token-values]
                          {:opacity 0.8})
        assign  (assoc (edit :page :rect :name "After")
                       :operations [{:type :assign :value {:name "After" :opacity 0.5}}])
        changes [assign
                 (edit :page :frame :layout :flex)
                 (edit :page :rect :layout-item-h-sizing :fill)
                 (edit :page :rect :fills [{:fill-color "#abcdef" :fill-opacity 1}])
                 (edit :other :text :content (txt/change-text nil "After"))]
        attempt (attempt file changes)]
    (t/is (= {} (:token-values (get-in attempt (shape-path :page :rect)))))
    (check attempt :both :ok)))

(t/deftest generated-geometry-change-checks-the-final-shape
  (let [file    (sample)
        page    (thf/get-page file :page)
        changes (-> (pcb/empty-changes nil (:id page))
                    (pcb/with-objects (:objects page))
                    (pcb/update-shapes [(thi/id :rect)] #(gsh/move % (gpt/point 2 3)))
                    :redo-changes)]
    (t/is (seq changes))
    (check (attempt file changes) :both :ok)))

(t/deftest cancelled-name-writes-need-no-descendant-walk
  (let [file (sample)
        name (get-in file [:data :pages-index (thi/id :page) :objects (thi/id :frame) :name])]
    (check (attempt file [(edit :page :frame :name "Changed") (edit :page :frame :name name)]) :both :ok)))

(t/deftest frame-style-keeps-thousands-of-children-cold
  (let [file    (sample)
        path    [:data :pages-index (thi/id :page) :objects]
        frame   (thi/id :frame)
        rect    (get-in file (conj path (thi/id :rect)))
        ids     (mapv #(uuid/custom 81 %) (range 2048))
        file    (-> file
                    (update-in path into (map (fn [id] [id (assoc rect :id id)]) ids))
                    (update-in (conj path frame :shapes) into ids))
        state   (attempt file [(edit :page :frame :opacity 0.2)])
        decode  transit/decode-str
        decoded (volatile! [])]
    (with-redefs [transit/decode-str (fn [& args]
                                       (let [v (apply decode args)]
                                         (vswap! decoded conj (:id v))
                                         v))]
      (t/is (= {:mode :both} (decide state))))
    (t/is (every? #{frame} @decoded))
    (t/is (= :ok (control (:after state) (:changes state))))))

(t/deftest plugin-changes-can-select-only-page-schema
  (let [file (sample)]
    (check (attempt file [(edit :page :rect :hidden true) (plugin)]) :both :ok)))

(t/deftest page-and-non-page-projections-are-not-saved
  (let [file    (sample)
        changes [{:type :mod-page :id (thi/id :page) :name "Renamed"}
                 {:type :set-tokens-status :set-ids #{} :theme-ids #{}}
                 {:type :set-base-font-size :base-font-size "20"}
                 (edit :other :text :opacity 0.4)]
        state   (attempt file changes)
        tracked (pmap/create-tracked)]
    (binding [pmap/*tracked* tracked]
      (t/is (= {:mode :both} (decide state))))
    (t/is (empty? @tracked))
    (t/is (= 2 (count (get-in state [:after :data :pages-index]))))
    (t/is (some? (get-in state (shape-path :page :rect))))
    (t/is (= :ok (control (:after state) changes)))))

(t/deftest a-copy-can-change-a-normal-touched-group
  (let [file (-> (thf/sample-file :file :page-label :page)
                 (tho/add-minimal-component-with-copy :component :main :copy))]
    (check (attempt file [(edit :page :copy :touched #{:content-group :text-content-text})]) :both :ok)))

(t/deftest incoherent-copy-text-groups-require-the-ordinary-diagnostic
  (let [file (-> (thf/sample-file :file :page-label :page)
                 (tho/add-minimal-component-with-copy :component :main :copy))]
    (check (attempt file [(edit :page :copy :touched #{:text-content-text})])
           :ordinary [:invalid-text-touched])))

(t/deftest a-new-slot-can-affect-an-unmodified-sibling
  (let [file (sample)
        slot (keyword (str "swap-slot-" (uuid/next)))]
    (check (attempt file [(edit :page :rect :touched #{slot})]) :ordinary [:misplaced-slot])))

(t/deftest a-variant-main-name-depends-on-its-board
  (let [file (-> (thf/sample-file :file :page-label :page)
                 (thv/add-variant :board :a :main :b :other))]
    (check (attempt file [(edit :page :main :name "Changed")]) :ordinary [:variant-main-bad-name])))

(t/deftest invalid-final-geometry-delegates
  (check (assoc-in (style-attempt) (conj (shape-path :page :rect) :width) nil)
         :ordinary [:invalid-geometry]))

(t/deftest invalid-final-shape-schema-delegates
  (check (assoc-in (style-attempt) (conj (shape-path :page :rect) :opacity) "invalid")
         :ordinary :data-validation))

(t/deftest a-second-invalid-page-discards-the-first-result
  (let [file  (sample)
        state (attempt file [(edit :page :rect :opacity 0.4) (plugin)])]
    (check (assoc-in state [:after :data :pages-index (thi/id :other) :name] 42)
           :ordinary :data-validation)))

(t/deftest a-missing-object-container-cannot-be-projected-away
  (let [state (style-attempt)]
    (check (update-in state [:after :data :pages-index (thi/id :page)] dissoc :objects)
           :ordinary [:root-not-found])))

(t/deftest invalid-non-page-data-delegates
  (check (assoc-in (style-attempt) [:after :data :tokens-status] "invalid") :ordinary :data-validation))

(t/deftest a-page-outside-the-schema-selection-delegates-even-if-the-control-passes
  (check (assoc-in (style-attempt) (conj (shape-path :other :text) :opacity) 0.2) :ordinary :ok))

(t/deftest a-new-attribute-has-no-reviewed-reader
  (check (assoc-in (style-attempt) (conj (shape-path :page :rect) :future) true) :ordinary :ok))

(t/deftest a-new-shape-needs-a-tree-proof
  (let [file (sample)]
    (check (update (attempt file [(th/add-rect-change (thi/id :page) (uuid/next))])
                   :proof dissoc :tree) :ordinary :ok)))

(t/deftest a-changed-header-cannot-inherit-the-proof
  (check (update-in (style-attempt) [:after :vern] inc) :ordinary :ok))

(t/deftest an-unexpected-revision-delegates
  (check (update-in (style-attempt) [:after :revn] inc) :ordinary :ok))

(t/deftest a-different-scope-with-the-same-union-delegates
  (check (assoc-in (style-attempt) [:proof :scope :pages] #{}) :ordinary :ok))

(t/deftest a-different-visit-order-delegates
  (let [file  (sample)
        state (attempt file [(edit :page :rect :opacity 0.4) (edit :other :text :opacity 0.4)])]
    (check (update-in state [:proof :order :pages] #(vec (reverse %))) :ordinary :ok)))

(t/deftest a-different-rule-version-delegates
  (check (update-in (style-attempt) [:proof :rules] inc) :ordinary :ok))

(t/deftest no-evidence-is-not-an-empty-difference
  (check (dissoc (style-attempt) :proof) :ordinary :ok))

(t/deftest stale-scope-does-not-decode-candidates
  (let [state (style-attempt)
        path  [:before :data :pages-index (thi/id :page) :objects]
        state (-> state
                  (assoc-in [:proof :scope :pages] #{})
                  (update-in path omap/create))]
    (with-redefs [transit/decode-str (fn [& _] (throw (AssertionError. "Unnecessary candidate read")))]
      (t/is (= {:mode :ordinary :reason :scope} (decide state))))))

(t/deftest a-cold-component-index-is-not-loaded-to-compare-order
  (let [state  (style-attempt)
        id     (uuid/next)
        index  (pmap/create (uuid/next) {:file-id (get-in state [:before :id])})
        state  (-> state
                   (update :changes conj {:type :mod-component :id id})
                   (assoc-in [:proof :scope :components] #{id})
                   (assoc-in [:before :data :components] index)
                   (assoc-in [:after :data :components] index))]
    (t/is (= :ordinary (:mode (decide state))))
    (t/is (not (pmap/loaded? index)))))

(t/deftest fragment-failure-during-file-schema-is-not-a-local-finding
  (let [state (style-attempt)
        index (pmap/create (uuid/next) {:file-id (get-in state [:before :id])})
        state (-> state
                  (assoc-in [:before :data :components] index)
                  (assoc-in [:after :data :components] index)
                  (assoc-in [:after :data :options :base-font-size] "18"))]
    (binding [pmap/*load-fn* (fn [& _] (throw (ex-info "Fragment failed" {:code :data-validation})))]
      (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"Fragment failed" (decide state))))))

(t/deftest an-unreviewed-file-option-is-not-proven-by-an-open-schema
  (check (assoc-in (style-attempt) [:after :data :options :future] true) :ordinary :ok))

(t/deftest removing-an-unreviewed-option-also-delegates
  (let [file  (assoc-in (sample) [:data :options :future] true)
        state (attempt file [(edit :page :rect :name "Changed")])]
    (check (update-in state [:after :data :options] dissoc :future) :ordinary :ok)))

(t/deftest an-unreviewed-page-field-is-not-proven-by-an-open-schema
  (let [state (style-attempt)]
    (check (assoc-in state [:after :data :pages-index (thi/id :page) :future] true) :ordinary :ok)))

(t/deftest a-change-to-the-components-context-delegates
  (check (assoc-in (style-attempt) [:after :data :options :components-v2] false) :ordinary :ok))

(t/deftest a-changed-page-id-cannot-pass-the-projected-schema
  (let [state (style-attempt)]
    (check (assoc-in state [:after :data :pages-index (thi/id :page) :id] (uuid/next)) :ordinary :ok)))

(t/deftest a-changed-component-record-cannot-inherit-local-shape-checks
  (let [file  (-> (sample) (tho/add-minimal-component :component :main))
        state (attempt file [(edit :page :rect :opacity 0.4)])]
    (check (assoc-in state [:after :data :components (thi/id :component) :name] "Changed")
           :ordinary :ok)))

(t/deftest a-schema-only-selection-cannot-cover-a-reference-change
  (let [file  (sample)
        state (attempt file [(plugin)])]
    (check (assoc-in state (conj (shape-path :other :text) :shape-ref) (uuid/next)) :ordinary :ok)))

(defn- branches
  []
  (-> (thf/sample-file :file :page-label :page)
      (tho/add-frame :frame)
      (tho/add-group :source :parent-label :frame)
      (tho/add-rect :leaf :parent-label :source)
      (tho/add-group :target :parent-label :frame)
      (tho/add-frame :destination)))

(defn- move
  [shape parent]
  {:type :mov-objects :page-id (thi/id :page) :parent-id (thi/id parent) :shapes [(thi/id shape)]})

(t/deftest a-second-parent-with-the-same-internal-id-can-hide-an-inbound-link
  (let [file  (-> (branches)
                  (tho/add-group :alias :parent-label :frame)
                  (update-in [:data :pages-index (thi/id :page) :objects (thi/id :alias)]
                             assoc :id (thi/id :source) :shapes [(thi/id :leaf)]))
        state (apply-redo file [(move :leaf :target)])]
    (t/is (nil? (:proof state)))
    (check state :ordinary [:invalid-parent])))

(t/deftest move-between-groups
  (let [file (branches)]
    (check (attempt file [(move :leaf :target)]) :both :ok)))

(t/deftest inserting-and-reordering-at-the-root
  (let [file (sample)
        id   (uuid/next)
        page (thi/id :page)]
    (check (attempt file [(th/add-rect-change page id)
                          {:type :reorder-children :page-id page :parent-id uuid/zero
                           :shapes [id (thi/id :frame)]}]) :both :ok)))

(t/deftest delete-a-whole-branch
  (let [file  (branches)
        page  (thf/get-page file :page)
        edits (second (cls/generate-delete-shapes (pcb/empty-changes nil (:id page))
                                                  (:data file) page (:objects page)
                                                  #{(thi/id :source)} {}))]
    (check (attempt file (:redo-changes edits)) :both :ok)))

(defn- move-group
  []
  (let [file    (branches)
        page    (thf/get-page file :page)
        objects (:objects page)
        edits   (-> (pcb/empty-changes nil (:id page))
                    (pcb/with-page page)
                    (pcb/with-objects objects)
                    (pcb/with-library-data (:data file))
                    (cls/generate-move-shapes-into-frame (thi/id :destination) [(thi/id :source)] objects false))]
    (attempt file (:redo-changes edits))))

(t/deftest moving-a-group-updates-inherited-frames
  (let [state (move-group)]
    (t/is (= (thi/id :destination) (:frame-id (get-in state (shape-path :page :leaf)))))
    (check state :both :ok)))

(t/deftest frame-inheritance-stops-at-the-next-frame
  (let [file  (-> (branches)
                  (tho/add-frame-with-child :nested :rect :frame-params {:parent-label :source}))
        state (attempt file [(move :source :destination)])]
    (t/is (= (thi/id :destination) (:frame-id (get-in state (shape-path :page :nested)))))
    (t/is (= (thi/id :nested) (:frame-id (get-in state (shape-path :page :rect)))))
    (check state :both :ok)))

(t/deftest an-unchanged-child-cannot-keep-its-old-frame
  (let [state (move-group)]
    (check (assoc-in state (conj (shape-path :page :leaf) :frame-id) (thi/id :frame))
           :ordinary [:invalid-frame])))

(t/deftest the-new-frame-must-match-the-parent
  (let [file  (branches)
        state (attempt file [(move :leaf :target)])]
    (check (assoc-in state (conj (shape-path :page :leaf) :frame-id) uuid/zero)
           :ordinary [:invalid-frame])))

(t/deftest a-new-shape-needs-valid-geometry
  (let [file  (sample)
        id    (uuid/next)
        state (attempt file [(th/add-rect-change (thi/id :page) id)])]
    (check (assoc-in state [:after :data :pages-index (thi/id :page) :objects id :width] nil)
           :ordinary [:invalid-geometry])))

(t/deftest a-new-shape-cannot-introduce-a-copy-role
  (let [file  (sample)
        id    (uuid/next)
        state (attempt file [(th/add-rect-change (thi/id :page) id)])]
    (check (assoc-in state [:after :data :pages-index (thi/id :page) :objects id :shape-ref] (uuid/next))
           :ordinary [:not-head-copy-not-allowed])))

(t/deftest a-lost-edge-must-have-a-changed-backlink
  (let [file  (branches)
        state (attempt file [(edit :page :source :opacity 0.5)])]
    (check (assoc-in state (conj (shape-path :page :source) :shapes) [])
           :ordinary [:child-not-in-parent])))

(t/deftest a-backlink-change-cannot-leave-the-old-parent-untouched
  (let [file  (branches)
        state (attempt file [(move :leaf :target)])]
    (check (assoc-in state (conj (shape-path :page :source) :shapes) [(thi/id :leaf)])
           :ordinary [:invalid-parent])))

(t/deftest duplicate-children-do-not-count-as-one-edge
  (let [file  (branches)
        state (attempt file [(move :leaf :target)])]
    (check (update-in state (conj (shape-path :page :target) :shapes) conj (thi/id :leaf))
           :ordinary [:duplicated-children])))

(t/deftest a-move-cannot-disconnect-a-cycle
  (let [file  (branches)
        state (attempt file [(edit :page :frame :opacity 0.5)])
        state (-> state
                  (assoc-in (conj (shape-path :page :frame) :shapes) [(thi/id :target)])
                  (assoc-in (conj (shape-path :page :source) :parent-id) (thi/id :leaf))
                  (assoc-in (conj (shape-path :page :leaf) :shapes) [(thi/id :source)]))]
    (t/is (= :ordinary (:mode (decide state))))))

(t/deftest ordinary-leaf-changes-preserve-variant-visits
  (let [file  (-> (branches) (thv/add-variant :board :a :main :b :second))
        state (attempt file [(move :leaf :target)])]
    (t/is (true? (get-in state [:proof :variants])))
    (check state :both :ok)))

(t/deftest a-branch-move-with-variants-delegates
  (let [file (-> (branches) (thv/add-variant :board :a :main :b :second))]
    (check (attempt file [(move :source :target)]) :ordinary :ok)))

(t/deftest retained-branches-cannot-reorder-with-variants
  (let [file (-> (branches) (thv/add-variant :board :a :main :b :second))
        ids  (get-in file [:data :pages-index (thi/id :page) :objects uuid/zero :shapes])]
    (check (attempt file [{:type :reorder-children :page-id (thi/id :page) :parent-id uuid/zero
                           :shapes (vec (reverse ids))}]) :ordinary :ok)))

(t/deftest a-structural-change-with-active-library-reads-delegates
  (let [file (branches)]
    (check (assoc-in (attempt file [(move :leaf :target)]) [:proof :library-reads] [[(uuid/next) nil]])
           :ordinary :ok)))

(t/deftest a-structural-change-with-a-component-selection-delegates
  (let [file (branches)]
    (check (attempt file [(move :leaf :target) {:type :mod-component :id (uuid/next)}])
           :ordinary :ok)))

(t/deftest a-schema-only-page-cannot-inherit-the-other-pages-tree
  (let [file  (sample)
        state (attempt file [(edit :page :rect :opacity 0.4) (plugin)])
        state (update-in state [:after :data] cpc/process-changes
                         [(th/add-rect-change (thi/id :other) (uuid/next))])]
    (t/is (= #{(thi/id :page)} (get-in state [:proof :tree])))
    (check state :ordinary :ok)))
