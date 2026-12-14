;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.save-components-test
  (:require
   [app.common.files.changes :as cpc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.changes-merge :as mch]
   [app.common.files.helpers :as cfh]
   [app.common.files.validate :as val]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes.transforms :as gst]
   [app.common.logic.libraries :as cll]
   [app.common.logic.shapes :as cls]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.variants :as thv]
   [app.common.time :as ct]
   [app.common.types.component :as ctk]
   [app.common.uuid :as uuid]
   [app.rpc.commands.files-update :as files-update]
   [backend-tests.helpers :as th]
   [backend-tests.save-scope-test :as st]
   [clojure.test :as t]))

(defn- without-shape-traces
  [run]
  ;; compare-children traces the final exhausted pair with pretty-uuid
  ;; on nil. Do not submit those trace messages to the async test logger.
  (with-redefs [cll/enabled-shape? (constantly false)]
    (run)))

(t/use-fixtures :each thi/test-fixture without-shape-traces)

(def ^:private shadow
  [{:id nil :style :drop-shadow :offset-x 2 :offset-y 3 :spread 1 :blur 4
    :hidden false :color {:color "#334455" :opacity 0.6}}])

(defn- base
  []
  (thf/sample-file :file :page-label :page))

(defn- grouped
  []
  (-> (base)
      (tho/add-frame :main)
      (tho/add-group :group :parent-label :main)
      (tho/add-rect :child :parent-label :group)
      (tho/add-rect :sibling :parent-label :group)
      (thc/make-component :component :main)
      (thc/instantiate-component :component :copy)))

(defn- flat
  ([] (flat 2))
  ([n]
   (let [labels (mapv #(keyword (str "rect-" %)) (range n))]
     (tho/add-component-with-many-children-and-copy (base) :component :main labels :copy))))

(defn- get-objects
  [file]
  (:objects (thf/get-page file :page)))

(defn- edit
  [id attr value]
  {:type :mod-obj :page-id (thi/id :page) :id id
   :operations [{:type :set :attr attr :val value}]})

(defn- get-main-edit
  [file labels modify]
  (:redo-changes (cls/generate-update-shapes (pcb/empty-changes nil (thi/id :page))
                                             (mapv thi/id labels) modify (get-objects file) {})))

(defn- get-sync
  [file main]
  (let [edited    (update file :data cpc/process-changes main)
        container (cfh/make-container (thf/get-page edited :page) :page)]
    (-> (pcb/empty-changes nil (:id container))
        (pcb/with-container container)
        (pcb/with-objects (:objects container))
        (cll/generate-sync-shape-direct edited {(:id edited) edited} container (thi/id :copy) false)
        :redo-changes
        mch/merge-reg-objects)))

(defn- sync-attempt
  [file main sync]
  ;; Use v2 normalization: preserve both commits and apply their redo once.
  (let [request (mapv th/editor-commit [main sync])
        params  (#'files-update/commit-params {:commits request})]
    (t/is (seq main))
    (t/is (seq sync))
    (t/is (= [main sync] (mapv :redo-changes (:commits params))))
    (t/is (= (into main sync) (:redo-changes params)))
    (st/attempt file (:redo-changes params))))

(defn- main-and-copy
  [file]
  (let [main (get-main-edit file [:child] #(assoc % :opacity 0.38))]
    (sync-attempt file main (get-sync file main))))

(defn- component-path
  []
  [:after :data :components (thi/id :component)])

(t/deftest editing-a-main-and-syncing-the-copy-keeps-the-derived-instant
  (let [file (grouped)
        now  (java.time.Instant/ofEpochMilli 1700000000123)]
    (binding [ct/*clock* (ct/fixed-clock now)]
      (let [state (main-and-copy file)]
        (t/is (= now (get-in state (conj (component-path) :modified-at))))
        (st/check state :both :ok)))))

(t/deftest a-timestamp-cannot-cover-another-component-field
  (let [state (main-and-copy (grouped))]
    (st/check (assoc-in state (conj (component-path) :name) "Changed")
              :ordinary [:invalid-main-instance-name])))

(t/deftest a-numeric-epoch-is-not-an-instant
  (let [state (main-and-copy (grouped))
        path  (conj (component-path) :modified-at)]
    (st/check (update-in state path inst-ms) :ordinary :data-validation)))

(t/deftest removing-the-timestamp-is-not-a-touch
  (let [file  (grouped)
        file  (assoc-in file [:data :components (thi/id :component) :modified-at] (ct/now))
        state (main-and-copy file)]
    (st/check (update-in state (component-path) dissoc :modified-at) :ordinary :ok)))

(t/deftest a-direct-sync-updates-the-copy-group
  (let [file  (grouped)
        main  (get-main-edit file [:child] #(gst/move % (gpt/point 20 30)))
        sync  (get-sync file main)
        state (st/attempt file sync)
        group (first (:shapes (get (get-objects file) (thi/id :copy))))]
    (t/is (= [:mod-obj :reg-objects] (mapv :type sync)))
    (t/is (not= (:points (get (get-objects (:before state)) group))
                (:points (get (get-objects (:after state)) group))))
    (st/check state :both :ok)))

(t/deftest a-registration-cannot-hide-a-changed-copy-reference
  (let [file  (grouped)
        main  (get-main-edit file [:child] #(assoc % :opacity 0.6))
        sync  (get-sync file main)
        state (st/attempt file sync)
        path  [:after :data :pages-index (thi/id :page) :objects (:id (first sync)) :shape-ref]]
    (t/is (= :reg-objects (:type (peek sync))))
    (t/is (= (thi/id :child) (get-in state path)))
    (st/check (assoc-in state path (thi/id :main)) :ordinary [:ref-shape-is-head])))

(t/deftest two-synchronized-siblings-register-the-shared-group-once
  (let [file  (grouped)
        main  (get-main-edit file [:child :sibling] #(gst/move % (gpt/point 20 30)))
        sync  (get-sync file main)
        group (first (:shapes (get (get-objects file) (thi/id :copy))))]
    (t/is (= [:mod-obj :mod-obj :reg-objects] (mapv :type sync)))
    (t/is (= 1 (count (filter #{group} (:shapes (peek sync))))))
    (st/check (sync-attempt file main sync) :both :ok)))

(t/deftest a-whole-file-sync-updates-two-pages
  (let [file   (-> (grouped)
                   (thf/add-sample-page :second)
                   (thc/instantiate-component :component :other))
        id     (:id file)
        main   (get-main-edit file [:child] #(-> (gst/move % (gpt/point 10 20))
                                                 (assoc :opacity 0.37 :shadow shadow)))
        edited (update file :data cpc/process-changes main)
        sync   (-> (pcb/empty-changes nil)
                   (cll/generate-sync-file-changes nil :components id (thi/id :component) id {id edited} id)
                   :redo-changes
                   mch/merge-reg-objects)]
    (t/is (= #{(thi/id :page) (thi/id :second)} (set (map :page-id sync))))
    (t/is (some #(= :reg-objects (:type %)) sync))
    (st/check (sync-attempt file main sync) :both :ok)))

(t/deftest a-sync-also-corrects-a-stale-nested-shadow
  (let [file   (-> (base)
                   (tho/add-simple-component :inner :source :nested :root-params {:shadow shadow})
                   (tho/add-frame :main)
                   (tho/add-rect :child :parent-label :main)
                   (thc/instantiate-component :inner :panel :parent-label :main)
                   (thc/make-component :component :main)
                   (thc/instantiate-component :component :copy))
        panel  (first (filter #(= (thi/id :panel) (:shape-ref %)) (vals (get-objects file))))
        stale  (edit (:id panel) :shadow (assoc-in shadow [0 :blur] 8))
        file   (update file :data cpc/process-changes [(assoc-in stale [:operations 0 :ignore-touched] true)])
        state  (main-and-copy file)
        result (get (get-objects (:after state)) (:id panel))]
    (t/is (= (thi/id :inner) (:component-id result)))
    (t/is (= shadow (:shadow result)))
    (st/check state :both :ok)))

(t/deftest an-override-keeps-the-reference
  (let [file  (flat)
        id    (first (:shapes (get (get-objects file) (thi/id :copy))))
        state (st/attempt file [(edit id :opacity 0.25)])
        shape (get (get-objects (:after state)) id)]
    (t/is (seq (:touched shape)))
    (t/is (= (:shape-ref (get (get-objects file) id)) (:shape-ref shape)))
    (st/check state :both :ok)))

(t/deftest duplicate-slots-affect-an-unwritten-parent
  (let [file (flat)
        ids  (:shapes (get (get-objects file) (thi/id :copy)))
        slot (ctk/build-swap-slot-group (uuid/next))
        edit (mapv #(edit % :touched #{slot}) ids)]
    (st/check (st/attempt file edit) :ordinary [:duplicate-slot :misplaced-slot :misplaced-slot])))

(defn- reorder
  [file label & [page]]
  (let [id      (thi/id label)
        page-id (thi/id (or page :page))
        ids     (get-in file [:data :pages-index page-id :objects id :shapes])]
    (t/is (< 1 (count ids)))
    {:type :reorder-children :page-id page-id :parent-id id :allow-altering-copies true
     :shapes (vec (reverse ids))}))

(defn- reorder-copy
  [file]
  (st/attempt file [(reorder file :copy)]))

(t/deftest a-flat-copy-runs-the-real-reference-search-through-the-last-match
  (let [file    (flat 30)
        state   (reorder-copy file)
        last-id (peek (:shapes (get (get-objects file) (thi/id :main))))
        lookup  cfh/get-child
        visits  (volatile! [])]
    (with-redefs [cfh/get-child (fn [objects id target]
                                  (when (= last-id target) (vswap! visits conj id))
                                  (lookup objects id target))]
      (t/is (= {:mode :both} (st/decide state))))
    (t/is (= (cons (thi/id :main) (:shapes (get (get-objects file) (thi/id :main)))) @visits))
    (t/is (= :ok (st/control (:after state) (:changes state))))))

(t/deftest repeated-searches-can-exhaust-the-budget-with-few-distinct-nodes
  (let [state (reorder-copy (flat 32))]
    (with-redefs [val/valid-local-checks? (fn [& _] (throw (AssertionError. "Unbounded traversal")))]
      (t/is (= :ordinary (:mode (st/decide state)))))
    (t/is (= :ok (st/control (:after state) (:changes state))))))

(t/deftest reordering-a-main-delegates
  (let [file (flat)]
    (st/check (st/attempt file [(reorder file :main)]) :ordinary :ok)))

(t/deftest a-copy-under-another-frame-is-not-a-top-level-copy
  (let [file (-> (flat)
                 (tho/add-frame :frame)
                 (thc/instantiate-component :component :nested :parent-label :frame))]
    (st/check (st/attempt file [(reorder file :nested)]) :ordinary :ok)))

(t/deftest a-non-flat-copy-cannot-use-the-leaf-search-bound
  (let [file (-> (base)
                 (tho/add-frame :main)
                 (tho/add-group :group :parent-label :main)
                 (tho/add-rect :leaf :parent-label :group)
                 (tho/add-rect :sibling :parent-label :main)
                 (thc/make-component :component :main)
                 (thc/instantiate-component :component :copy))]
    (st/check (reorder-copy file) :ordinary :ok)))

(t/deftest a-copy-on-a-different-page-from-its-main-delegates
  (let [file (-> (flat)
                 (thf/add-sample-page :other)
                 (thc/instantiate-component :component :second))]
    (st/check (st/attempt file [(reorder file :second :other)]) :ordinary :ok)))

(t/deftest only-one-copy-head-may-reorder-in-the-whole-attempt
  (let [file   (-> (flat)
                   (thf/add-sample-page :other)
                   (tho/add-component-with-many-children-and-copy :second :source [:one :two] :instance))
        second (reorder file :instance :other)]
    (st/check (st/attempt file [second]) :both :ok)
    (st/check (st/attempt file [(reorder file :copy) second]) :ordinary :ok)))

(t/deftest a-copy-with-a-deleted-main-delegates
  (let [file (flat)
        file (update file :data cpc/process-changes
                     [{:type :del-component :id (thi/id :component)}
                      {:type :del-obj :page-id (thi/id :page) :id (thi/id :main)}])]
    (t/is (true? (get-in file [:data :components (thi/id :component) :deleted])))
    (st/check (reorder-copy file) :ordinary :ok)))

(t/deftest another-head-change-is-not-a-reorder
  (let [file (flat)]
    (st/check (st/attempt file [(reorder file :copy) (edit (thi/id :copy) :opacity 0.3)]) :ordinary :ok)))

(t/deftest a-pass-with-variants-cannot-reorder-a-copy
  (let [file (-> (flat) (thv/add-variant :board :a :first :b :second))]
    (st/check (reorder-copy file) :ordinary :ok)))

(t/deftest a-copy-cannot-gain-a-second-reference-to-the-same-child
  (let [state (reorder-copy (flat))
        path  [:after :data :pages-index (thi/id :page) :objects (thi/id :copy) :shapes]]
    (st/check (update-in state path #(conj % (first %))) :ordinary [:duplicated-children])))
