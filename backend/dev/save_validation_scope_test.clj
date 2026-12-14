;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-scope-test
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.v3 :as v3]
   [app.common.files.changes :as cpc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.changes-merge :as mch]
   [app.common.files.validate :as val]
   [app.common.fressian :as fres]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes.transforms :as gst]
   [app.common.logic.libraries :as cll]
   [app.common.logic.shapes :as cls]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.variants :as thv]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.types.component :as ctk]
   [app.common.types.file :as ctf]
   [app.common.types.objects-map :as omap]
   [app.common.types.page :as ctp]
   [app.common.types.shape :as cts]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [app.features.fdata :as fdata]
   [app.rpc.commands.files-update :as save]
   [app.storage.tmp :as tmp]
   [app.util.blob :as blob]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.test :as t]
   [save-validation-d-test :as dt]
   [save-validation-delta :as delta]
   [save-validation-encoding :as encoding]
   [save-validation-equivalence :as eq]
   [save-validation-experiment :as exp]
   [save-validation-extended :as ext]
   [save-validation-extended-screen :as screen]
   [save-validation-extended-test :as et]
   [save-validation-incremental-test :as it]
   [save-validation-linked-screen :as linked-screen]
   [save-validation-objects :as objects-writer]
   [save-validation-relations-test :as rt]
   [save-validation-scope :as scope]))

(t/use-fixtures :each thi/test-fixture
  (fn [run] (with-redefs [ext/hooks scope/hooks] (run))))

(def ^:private page @#'eq/page-id)
(def ^:private other (uuid/next))
(def ^:private leaf @#'eq/rect-b)

(t/deftest every-reported-family-has-a-policy
  (t/is (= val/error-codes (into #{} cat (vals scope/findings))))
  (t/is (= #{:missing-tokens-status} (:full-file-only scope/findings)))
  (t/is (= [:map-of :map-of :and] (mapv first [ctf/schema:pages-index ctp/schema:objects cts/schema:shape])))
  (t/is (= ctp/schema:page (last ctf/schema:pages-index)))
  (t/is (= cts/schema:shape (last ctp/schema:objects))))

(t/deftest plugin-writes-are-not-referential-checks
  (t/is (= {:pages #{} :components #{} :schema #{page}}
           (scope/selection [{:type :set-plugin-data :object-type :shape :page-id page}]))))

(t/deftest restoring-selects-a-component-and-its-page-but-not-page-schema
  (t/is (= {:pages #{page} :components #{leaf} :schema #{}}
           (scope/selection [{:type :restore-component :id leaf :page-id page}]))))

(t/deftest the-embedded-page-wins
  (t/is (= {:pages #{other} :components #{} :schema #{other}}
           (scope/selection [{:type :add-page :id page :page {:id other}}]))))

(t/deftest file-only-and-unrecognized-are-distinct
  (t/is (= #{} (:schema (scope/selection [{:type :set-token}]))))
  (t/is (nil? (:schema (scope/selection [{:type :future}])))))

(t/deftest the-control-visits-real-pages-before-component-records
  (let [calls   (volatile! [])
        data    {:pages-index (array-map other {:id other} page {:id page})
                 :components {leaf {:id leaf}}}
        changes [{:type :mod-page :id page} {:type :mod-page :id other}
                 {:type :mod-component :id leaf} {:type :mod-component :id (uuid/next)}]]
    (with-redefs-fn {#'val/check-page (fn [_ p _] (vswap! calls conj (:id p)))
                     #'val/check-component (fn [c _] (vswap! calls conj (:id c)))
                     #'val/check-objects-only-variant-boards (fn [c _] (vswap! calls conj [:board (:id c)]))}
      #(val/validate-file-affected {:data data :features #{"components/v2"}} {} changes))
    (t/is (= [other page leaf [:board leaf]] @calls))
    (t/is (= {:pages [other page] :components [leaf]}
             (scope/visit-order data (scope/selection changes))))))

(t/deftest obligations-depend-on-effects-not-the-request
  (let [change {:type :mod-obj :page-id page :id leaf}
        edits  {leaf #{:opacity :token-values}}
        rules  (scope/obligations edits)]
    (t/is (= (scope/selection [change]) (scope/selection [change change])))
    (t/is (= {:schema #{leaf}} rules))
    (t/is (= #{leaf} (:touched (scope/obligations {leaf #{:opacity :touched}}))))
    (t/is (= #{leaf} (:unknown (scope/obligations {leaf #{:future}}))))))

(t/deftest admission-bounds-operations-and-changes
  (let [change {:type :mod-obj :operations (vec (repeat 32 {:type :set}))}]
    (t/is (scope/bounded? (vec (repeat 1024 change))))
    (t/is (not (scope/bounded? (vec (repeat 1025 change)))))
    (t/is (not (scope/bounded? [(update change :operations conj {:type :set})])))))

(defn- opacity
  [id]
  (#'eq/set-attr page id :opacity 0.25))

(t/deftest mixed-shape-types-and-assign-share-the-local-path
  (let [ids     (mapv #(uuid/custom 15 %) (range 5))
        changes (-> (mapv #(#'rt/add %1 %2 uuid/zero) [:circle :path :bool :group :text] ids)
                    (assoc-in [2 :obj :bool-type] :union))
        state   (#'et/setup #(cpc/process-changes % changes))
        path    (second ids)]
    (#'et/check-hit state [(mapv opacity (conj ids leaf))
                           [{:type :mod-obj :page-id page :id path
                             :operations [{:type :assign :value {:name "Curve"}}]}]])))

(defn- frame-decodes
  [n]
  (let [state   (#'et/setup #(#'rt/prepare % n 0))
        decode  transit/decode-str
        counter (volatile! 0)
        outcome (with-redefs [transit/decode-str (fn [s & [opts]]
                                                   (let [v (decode s opts)]
                                                     (when (cts/shape? v) (vswap! counter inc))
                                                     v))]
                  (#'et/attempt (first state) (second state) [[(opacity @#'rt/frame)]]))]
    (t/is (= :both (:path outcome)))
    (t/is (not-any? #{:index :orphans :ref :schema :preload} (:events outcome)))
    @counter))

(t/deftest frame-style-does-not-visit-the-subtree
  (t/is (= (frame-decodes 8) (frame-decodes 64))))

(t/deftest incompatible-rules-keep-the-preload-and-reacquire
  (let [[params proof] (#'et/setup)
        result         (#'et/attempt params (assoc proof :rules :incremental-v10)
                                     [[(opacity leaf)] [(opacity @#'eq/rect-a)]])]
    (t/is (= [:preload :ref :schema] (filter #{:preload :ref :schema} (:events result))))
    (t/is (= :incremental-scope-v3 (get-in result [:proof :rules])))))

(t/deftest changed-input (et/the-main-digest-must-match-the-bytes-the-save-actually-read))
(t/deftest early-read (et/a-fragment-loaded-before-the-first-stamp-cannot-supply-evidence))
(t/deftest retained-write (et/renewal-cannot-certify-a-retained-fragment-changed-after-validation))
(t/deftest invalid-final-schema (et/an-unexplained-final-write-restores-the-deferred-preload))
(t/deftest failed-application (et/invalid-suffix-retains-the-valid-prefix))

(defn- check-abort
  [bindings]
  (let [[params proof] (#'et/setup)
        issued         (volatile! nil)
        events         (volatile! [])
        hooks          (scope/hooks (#'it/observe events) proof issued (volatile! nil))
        calls          (volatile! 0)
        result         (with-redefs-fn (assoc (bindings hooks) #'save/send-notifications
                                              (fn [& _] (vswap! calls inc)))
                         #(th/command! params))]
    (t/is (some? (:error result)))
    (t/is (not-any? #{:prefix} @events))
    (t/is (zero? @calls))
    (t/is (nil? @issued))
    (t/is (= 1 (get-in (#'eq/get-state (:id params)) [:stored :revn])))))

(t/deftest selector-bugs-are-not-edit-errors
  (check-abort #(assoc % #'delta/detect-batch (fn [& _] (throw (IllegalStateException. "Selector"))))))

(t/deftest rollback-discards-the-certificate
  (check-abort (fn [hooks]
                 (assoc hooks #'save/persist-file!
                        (fn [cfg file]
                          ((get hooks #'save/persist-file!) cfg file)
                          (throw (java.io.IOException. "Rollback")))))))

(defn- check-media
  [broken]
  (let [profile (#'eq/create-profile)
        image   (#'eq/create-image profile)
        id      (#'eq/seed-file profile {:broken-frame broken})
        result  (#'et/attempt (#'dt/request profile id 0 "Save") nil [[(#'eq/fill image)]])]
    (t/is (= 1 (get-in result [:result :saved-revn])))
    (t/is (= broken (some? (get-in result [:result :repair]))))
    (t/is (nil? (:proof result)))
    (t/is (= 1 (count (th/db-query :file-media-object {:file-id id}))))))

(t/deftest relinking-without-repair (check-media false))
(t/deftest relinking-after-repair (check-media true))

(t/deftest a-proven-local-save-matches-a-fresh-ordinary-rpc
  (let [profile (#'eq/create-profile)
        acquire (blob/encode [(th/editor-commit [(opacity leaf)] 0)])
        edit    (blob/encode [(th/editor-commit [(opacity @#'eq/rect-a)] 1)])
        path    (volatile! nil)
        run     (fn [candidate]
                  (let [id     (#'eq/seed-file profile {})
                        proof  (volatile! nil)
                        hooks  (fn [base] (if candidate (scope/hooks {} base proof path) {}))
                        save   (fn [payload] (#'eq/observe-save profile id payload {:observe-publication true}
                                                                (hooks @proof)))]
                    (save acquire)
                    (save edit)))
        control (run false)
        hit     (run true)]
    (t/is (= :both @path))
    (t/is (= [2] (mapv :revn (:notifications hit))))
    (t/is (= control hit))))

(defn- get-data
  [[params]]
  (get-in (#'eq/get-state (:id params)) [:stored :data]))

(t/deftest full-delete-batch-removes-two-siblings
  (let [state (#'et/setup)
        data  (get-data state)
        p     (get-in data [:pages-index page])
        edits (second (cls/generate-delete-shapes (pcb/empty-changes nil page) data p (:objects p)
                                                  #{leaf @#'eq/rect-a} {}))]
    (t/is (= 2 (count (filter #(= :del-obj (:type %)) (:redo-changes edits)))))
    (#'et/check-hit state [(:redo-changes edits)])))

(t/deftest inserts-and-reorder-share-the-parent-check
  (let [a (uuid/next)
        b (uuid/next)]
    (#'et/check-hit (#'et/setup) [[(th/add-rect-change page a) (th/add-rect-change page b)]
                                  [{:type :reorder-children :page-id page :parent-id uuid/zero
                                    :shapes [b leaf a @#'eq/rect-a]}]])))

(t/deftest moving-a-group-updates-descendant-frames
  (let [state   (#'et/setup #(cpc/process-changes (#'rt/prepare % 2 0)
                                                  [(#'rt/add :frame other uuid/zero)]))
        data    (get-data state)
        p       (get-in data [:pages-index page])
        objects (:objects p)
        edits   (-> (pcb/empty-changes nil page)
                    (pcb/with-page p)
                    (pcb/with-objects objects)
                    (pcb/with-library-data data)
                    (cls/generate-move-shapes-into-frame other [@#'rt/source] objects false))]
    (#'et/check-hit state [(:redo-changes edits)])
    (t/is (= other (get-in (get-data state) [:pages-index page :objects leaf :frame-id])))))

(t/deftest a-move-between-groups-preserves-intact-siblings
  (#'et/check-hit (#'et/setup #(#'rt/prepare % 128 0))
                  [[(assoc @#'rt/move :shapes [leaf (uuid/custom 11 0)])]]))

(t/deftest a-parent-can-orphan-an-unchanged-child
  (let [[params proof] (#'et/setup)
        result         (#'et/attempt params proof [[(#'eq/set-attr page uuid/zero :shapes [leaf])]])]
    (t/is (some #{:ref} (:events result)))
    (t/is (some? (get-in result [:result :rejected])))))

(t/deftest disconnected-cycle (et/a-disconnected-cycle-cannot-supply-a-tree-proof))
(t/deftest wrong-frame (et/a-transfer-with-the-wrong-frame-keeps-the-ordinary-error))
(t/deftest inbound-copy-reference (et/deleting-the-main-keeps-ordinary-diagnostics))

(t/deftest duplicate-and-missing-edges-cannot-be-certified
  (let [state  (#'et/setup #(#'rt/prepare % 2 0))
        data   (get-data state)
        path   [:pages-index page :objects]
        before (get-in data path)
        check  #(scope/tree? before % #{leaf @#'rt/source} (volatile! #{}))]
    (t/is (not (check (update-in before [@#'rt/source :shapes] conj leaf))))
    (t/is (not (check (assoc-in before [leaf :parent-id] (uuid/next)))))
    (t/is (not (check (assoc-in before [leaf :id] (uuid/next)))))
    (t/is (not (check (assoc-in before [leaf :parent-id] leaf))))
    (t/is (not (check (dissoc before uuid/zero))))))

(t/deftest tree-work-is-bounded-before-entering-recursive-validators
  (let [root  (:obj (#'rt/add :frame uuid/zero uuid/zero))
        ids   (mapv #(uuid/custom 81 %) (range 4097))
        group (fn [parent id] [id {:id id :type :group :parent-id parent}])
        tree  (into {uuid/zero root} (map group (cons uuid/zero ids) ids))]
    (t/is (#'scope/ordinary-path? tree (ids 62) (volatile! #{})))
    (t/is (not (#'scope/ordinary-path? tree (ids 63) (volatile! #{}))))
    (t/is (#'scope/ordinary-path? tree uuid/zero (volatile! (set (take 1023 ids)))))
    (t/is (not (#'scope/ordinary-path? tree uuid/zero (volatile! (set (take 1024 ids))))))
    (t/is (= 4096 (count (#'scope/child-ids {:shapes (pop ids)}))))
    (t/is (nil? (#'scope/child-ids {:shapes ids})))))

(defn- with-other
  [data]
  (cpc/process-changes data [{:type :add-page :id other :name "Other"}
                             (assoc (#'rt/add :text leaf uuid/zero) :page-id other)
                             (#'eq/set-attr other leaf :position-data [])
                             {:type :mod-obj :page-id other :id leaf
                              :operations [{:type :set-token-values :values {:opacity 0.8}}]}]))

(defn- advance
  [[params proof] batches route]
  (let [result (#'et/attempt params proof batches)]
    (t/is (= route (:path result)))
    (t/is (= (inc (:revn params)) (get-in result [:proof :revn]) (get-in result [:result :saved-revn])))
    (if (= route :both)
      (t/is (not-any? #{:ref :schema :index :preload :prefix} (:events result)))
      (t/is (= [:ref :schema] (#'it/checks result))))
    [(update params :revn inc) (:proof result)]))

(t/deftest token-status-and-two-pages-share-one-certificate
  (let [state   (#'et/setup with-other)
        data    (get-data state)
        status  (-> (pcb/empty-changes nil page)
                    (pcb/with-library-data data)
                    (pcb/set-tokens-status (ctos/make-tokens-status :active-set-ids #{leaf}))
                    :redo-changes)
        edits   [status [(opacity leaf) (#'eq/set-attr page leaf :applied-tokens {:opacity "alpha"})]
                 [(assoc (opacity leaf) :page-id other)
                  (#'eq/set-attr other leaf :applied-tokens {:opacity "alpha"})
                  (#'eq/set-attr other leaf :position-data nil)]]
        next    (advance state [[(#'eq/set-attr page leaf :name "A")]
                                [(#'eq/set-attr other leaf :name "B")]] :stale)
        result  (advance next edits :both)
        saved   (get-data result)
        text    (get-in saved [:pages-index other :objects leaf])]
    (t/is (= #{"alpha"} (set (vals (:applied-tokens text)))))
    (t/is (= {} (:token-values text)))
    (t/is (nil? (:position-data text)))
    (t/is (= #{leaf} (ctos/get-active-set-ids (:tokens-status saved))))
    (advance result [[(opacity leaf) (#'eq/set-attr other leaf :opacity 0.4)]] :both)))

(t/deftest schema-only-does-not-certify-the-other-tree
  (let [plugin {:type :set-plugin-data :page-id other :object-type :shape :object-id leaf
                :namespace "scope" :key "field" :value "v"}
        state  (advance (#'et/setup with-other) [[(opacity leaf) plugin]] :stale)]
    (t/is (= #{page} (get-in state [1 :scope :pages])))
    (advance state [[(opacity leaf)] [(assoc (opacity leaf) :page-id other)]] :stale)))

(t/deftest invalid-second-page-still-reaches-the-ordinary-schema
  (let [edits          [[(opacity leaf) (assoc (opacity leaf) :page-id other)]]
        [params proof] (advance (#'et/setup with-other) edits :stale)
        process        @#'save/apply-redo-changes
        damage         (fn [& args] (assoc-in (apply process args) [:data :pages-index other :name] 7))
        result         (with-redefs-fn {#'save/apply-redo-changes damage}
                         #(#'et/attempt params proof edits))]
    (t/is (= [:ref :schema] (take 2 (#'it/checks result))))
    (t/is (some? (get-in result [:result :rejected])))
    (t/is (nil? (:proof result)))))

(t/deftest grid-reorder-checks-the-frame-and-child-layout
  (let [state   (#'et/setup #(#'rt/prepare % 1 0))
        objects (get-in (get-data state) [:pages-index page :objects])
        frame   @#'rt/frame
        ids     (:shapes (get objects frame))
        cells   (into {} (map-indexed (fn [i id]
                                        [id {:id id :row 1 :column (inc i) :row-span 1
                                             :column-span 1 :shapes [id]}]) ids))
        edits   (-> (pcb/empty-changes nil page)
                    (pcb/with-objects objects)
                    (pcb/update-shapes [frame] #(assoc % :layout :grid :layout-grid-dir :row
                                                       :layout-grid-cells cells))
                    (pcb/update-shapes ids #(assoc % :layout-item-h-sizing :fill))
                    (pcb/reorder-grid-children [frame])
                    :redo-changes)]
    (t/is (= :reorder-children (:type (peek edits))))
    (t/is (= (reverse ids) (:shapes (peek edits))))
    (#'et/check-hit state [edits])))

(t/deftest envelope-projection-cannot-hide-missing-objects-or-invalid-page-keys
  (let [valid {:id page :name "Page" :objects (omap/wrap {})}]
    (t/is (#'scope/valid-envelope? page valid))
    (t/is (not (#'scope/valid-envelope? page (dissoc valid :objects))))
    (t/is (not (#'scope/valid-envelope? "invalid" (assoc valid :id "invalid"))))
    (t/is (not (#'scope/valid-envelope? page (assoc valid :name 42))))))

(t/deftest changed-component-selection-requires-ordinary-validation
  (let [state (#'et/setup #'rt/with-copy)
        id    (thi/id :component)
        edits [[(opacity leaf) {:type :mod-component :id id :name (get-in (get-data state) [:components id :name])}]]
        next  (advance state edits :stale)]
    (t/is (= [id] (get-in next [1 :order :components])))))

(t/deftest direct-sync (et/synchronizing-a-moved-leaf-updates-the-copy-group))
(t/deftest shared-registration (et/synchronizing-two-siblings-registers-their-group-once))
(t/deftest main-and-copy (et/editing-a-main-and-syncing-the-copy-preserves-both-commits))
(t/deftest nested-head (et/syncing-a-main-can-also-correct-a-stale-frame-shadow))
(t/deftest touched-override (et/changing-an-override-in-a-copy-preserves-its-reference))
(t/deftest invalid-touched (et/a-copy-with-invalid-text-touched-still-gets-the-ordinary-error))
(t/deftest invalid-timestamp (et/invalid-component-time-restores-both-checks))
(t/deftest hidden-record-write (et/a-main-timestamp-cannot-hide-a-change-to-the-component))
(t/deftest damaged-registration (et/registration-cannot-hide-a-derived-write-to-a-copy-link))

(defn- as-file
  [data id]
  (with-meta {:id (:id data) :data data} {:current-page-id id}))

(t/deftest mixed-sync-across-pages-keeps-the-entire-generated-redo
  (let [prepare (fn [data]
                  (:data (thc/instantiate-component (as-file (#'et/with-group-copy (with-other data)) other)
                                                    :component :second)))
        state   (advance (#'et/setup prepare) [[(opacity leaf) (assoc (opacity leaf) :page-id other)]] :stale)
        data    (get-data state)
        id      (:id data)
        main    (-> (pcb/empty-changes nil page)
                    (cls/generate-update-shapes [(thi/id :child)]
                                                #(-> (gst/move % (gpt/point 10 20))
                                                     (assoc :opacity 0.37 :shadow @#'et/shadow))
                                                (get-in data [:pages-index page :objects]) {})
                    :redo-changes)
        edited  (as-file (cpc/process-changes data main) page)
        sync    (-> (pcb/empty-changes nil)
                    (cll/generate-sync-file-changes nil :components id (thi/id :component) id {id edited} id)
                    :redo-changes
                    mch/merge-reg-objects)]
    (t/is (= #{page other} (set (map :page-id sync))))
    (t/is (some #(= :reg-objects (:type %)) sync))
    (binding [ct/*clock* (ct/fixed-clock (java.time.Instant/ofEpochMilli (inst-ms (ct/now))))]
      (#'et/check-hit state [main sync]))))

(defn- flat-copy
  [data]
  (:data (-> (as-file data page)
             (tho/add-frame :main)
             (tho/add-rect :child :parent-label :main)
             (tho/add-rect :sibling :parent-label :main)
             (thc/make-component :component :main)
             (thc/instantiate-component :component :copy))))

(defn- reorder
  [state label]
  (let [id (thi/id label)]
    {:type :reorder-children :page-id page :parent-id id :allow-altering-copies true
     :shapes (vec (reverse (get-in (get-data state) [:pages-index page :objects id :shapes])))}))

(t/deftest copy-reorder-runs-the-original-subtree-check
  (let [state (#'et/setup flat-copy)
        edit  (reorder state :copy)
        calls (volatile! [])
        check @#'val/check-shape]
    (with-redefs-fn {#'val/check-shape (fn [id & args] (vswap! calls conj id) (apply check id args))}
      #(#'et/check-hit state [[edit]]))
    (t/is (= (cons (thi/id :copy) (:shapes edit)) @calls))))

(t/deftest reordering-the-main-cannot-assume-its-readers-were-written
  (let [[params proof :as state] (#'et/setup flat-copy)
        result                   (#'et/attempt params proof [[(reorder state :main)]])]
    (t/is (= [:ref :schema] (#'it/checks result)))
    (t/is (nil? (:proof result)))))

(t/deftest duplicate-slots-affect-an-unwritten-parent
  (let [[params proof :as state] (#'et/setup flat-copy)
        slot                     (ctk/build-swap-slot-group other)
        edits                    (mapv #(#'eq/set-attr page % :touched #{slot}) (:shapes (reorder state :copy)))
        result                   (#'et/attempt params proof [edits])]
    (t/is (some #{:ref} (:events result)))
    (t/is (some #(= :duplicate-slot (:code %)) (get-in result [:result :rejected :error :details])))))

(defn- with-variants
  [data]
  (:data (thv/add-variant (as-file data page) :board :c1 :m1 :c2 :m2)))

(t/deftest variant-member-name-still-needs-the-board
  (let [[params proof] (#'et/setup with-variants)
        result         (#'et/attempt params proof [[(#'eq/set-attr page (thi/id :m1) :name "Other")]])]
    (t/is (some #{:ref} (:events result)))
    (t/is (nil? (:proof result)))))

(t/deftest unrelated-leaf-edges-preserve-variant-visits
  (let [base  (#'et/setup #(with-variants (#'rt/prepare % 1 0)))
        add   (th/add-rect-change page other)
        move  {:type :mov-objects :page-id page :parent-id @#'rt/frame :shapes [other]}
        del   {:type :del-obj :page-id page :id other}]
    (t/is (true? (get-in base [1 :variants])))
    (-> base
        (#'et/check-hit [[add]])
        (#'et/check-hit [[move]])
        (#'et/check-hit [[del]]))))

(t/deftest reordering-retained-branches-is-not-an-ordinary-leaf-insertion
  (let [[params proof :as state] (#'et/setup with-variants)
        ids                      (get-in (get-data state) [:pages-index page :objects uuid/zero :shapes])
        reorder                  {:type :reorder-children :page-id page :parent-id uuid/zero
                                  :shapes (conj (vec (reverse ids)) other)}
        result                   (#'et/attempt params proof [[(th/add-rect-change page other) reorder]])]
    (t/is (= [:ref :schema] (#'it/checks result)))
    (t/is (nil? (:proof result)))))

(t/deftest moving-an-ancestor-may-reorder-whole-variant-boards
  (let [prepare        (fn [data]
                         (-> (with-variants (#'rt/prepare data 1 0))
                             (cpc/process-changes [{:type :mov-objects :page-id page :parent-id @#'rt/source
                                                    :shapes [(thi/id :board)]}])))
        [params proof] (#'et/setup prepare)
        result         (#'et/attempt params proof [[(assoc @#'rt/move :shapes [@#'rt/source])]])]
    (t/is (= [:ref :schema] (#'it/checks result)))
    (t/is (nil? (:proof result)))))

(t/deftest structural-changes-with-selected-component-records-stay-ordinary
  (let [state          (#'et/setup with-variants)
        id             (thi/id :c1)
        record         (assoc (select-keys (get-in (get-data state) [:components id])
                                           [:id :variant-id :variant-properties])
                              :type :mod-component)
        [params proof] (advance state [[(opacity leaf) record]] :stale)
        result         (#'et/attempt params proof [[(th/add-rect-change page other) record]])]
    (t/is (= [id] (get-in proof [:order :components])))
    (t/is (= :effect (:path result)))
    (t/is (= [:ref :schema] (#'it/checks result)))
    (t/is (= 3 (get-in result [:result :saved-revn])))
    (t/is (nil? (:proof result)))))

(t/deftest a-deleted-main-is-not-a-live-subtree
  (let [prepare        #(cpc/process-changes (flat-copy %)
                                             [{:type :del-component :id (thi/id :component)}
                                              {:type :del-obj :page-id page :id (thi/id :main)}])
        [params proof :as state] (#'et/setup prepare)
        result                   (#'et/attempt params proof [[(reorder state :copy)]])]
    (t/is (true? (get-in (get-data state) [:components (thi/id :component) :deleted])))
    (t/is (= [:ref :schema] (#'it/checks result)))
    (t/is (nil? (:proof result)))))

(t/deftest bound-the-last-match-before-starting-a-main-search
  (let [ids       (mapv #(uuid/custom 12 %) (range 1024))
        component {:main-instance-id other :main-instance-page page}
        head      {:id leaf :component-id leaf :component-file page :parent-id uuid/zero
                   :component-root true :shape-ref other :shapes [(ids 0) (ids 1)]}
        objects   (into {other {:id other :main-instance true :shapes (subvec ids 2)} leaf head}
                        (map (fn [id] [id {:id id}])) ids)
        p         {:id page :objects objects}
        data      {:components {leaf component} :pages-index {page p}}
        file      {:id page :data data}]
    (t/is (= (peek ids) (:id (ctf/get-component-shape data component (peek ids)))))
    (with-redefs-fn {#'val/check-shape (fn [& _] (throw (AssertionError. "Unbounded search")))}
      #(t/is (not (#'scope/copy-order? file p objects #{leaf} {leaf #{:shapes}} (volatile! 0)))))))

(defn- linked
  [target]
  (let [profile (#'eq/create-profile)
        library (#'eq/seed-file profile {})
        id      (#'eq/seed-file profile {})
        link    {:file-id id :library-file-id library}]
    (#'dt/replace-data library flat-copy)
    (let [source (bfc/get-file th/*system* library :realize? true)]
      (#'dt/replace-data id #(:data (thc/instantiate-component (as-file (with-other %) target)
                                                               :component :external :library source))))
    [(#'dt/request profile id 0 "Local") link]))

(t/deftest linked-import-fragments-consumer-and-library-before-the-first-save
  (let [[params link] (linked page)
        output        (tmp/tempfile :suffix ".penpot")]
    (#'dt/replace-data (:id params) #(:data (tho/add-frame (as-file % page) :ordinary)))
    (th/db-insert! :file-library-rel link)
    (v3/export-files! (bfc/export-cfg th/*system* {:file-ids #{(:id params)}
                                                   :export-type :include-libraries
                                                   :output (io/output-stream output)}))
    (let [profile  (#'eq/create-profile)
          ids      (linked-screen/import-bundle profile output)
          links    (bfc/get-files-rels th/*system* ids)
          consumer (:file-id (first links))]
      (t/is (= 2 (count ids)))
      (t/is (= 1 (count links)))
      (t/is (= 3 (reduce + (map #(count (:pages (linked-screen/inspect-file %))) ids))))
      (fdata/with-pointers th/*system*
        (doseq [id ids]
          (let [data (:data (bfc/get-file th/*system* id :migrate? false))]
            (t/is (every? pmap/pointer-map? (vals (:pages-index data))))
            (t/is (every? #(omap/objects-map? (:objects %)) (vals (:pages-index data))))
            (when (:components data)
              (t/is (pmap/pointer-map? (:components data))))))
        (let [file    (bfc/get-file th/*system* consumer :migrate? false)
              head    (assoc (select-keys file [:id :revn :vern]) :profile-id (:id profile))
              target  (first (filter #(some :component-file (vals (:objects %)))
                                     (vals (get-in file [:data :pages-index]))))
              edit    (linked-screen/get-edit (:id target) (:objects target))
              writer  (java.io.StringWriter.)]
          (#'screen/run-case writer head (:id target) {:page :linked :scope "scope-verify" :new true}
                             [:opacity edit])
          (let [row (edn/read-string (str writer))]
            (t/is (= :both (:path row)))
            (t/is (= 1 (:library-mains row)))
            (t/is (= 1 (:library-decodes row)))
            (t/is (pos? (:library-fragments row)))))))))

(t/deftest unselected-external-copy-never-loads-the-library
  (let [[params link] (linked other)
        get-file      bfc/get-file
        resolve-libs  bfc/get-resolved-file-libraries
        load-file     (fn [cfg id & args]
                        (t/is (not= id (:library-file-id link)))
                        (apply get-file cfg id args))]
    (th/db-insert! :file-library-rel link)
    (with-redefs [bfc/get-file load-file
                  bfc/get-resolved-file-libraries
                  (fn [cfg file]
                    (let [libs (resolve-libs cfg file)]
                      (t/is (contains? libs (:library-file-id link)))
                      libs))]
      (-> [params nil]
          (advance [[(opacity leaf)]] :new)
          (advance [[(#'eq/set-attr page leaf :opacity 0.7)]] :both)))))

(defn- active-library
  []
  (let [[params link] (linked page)]
    (th/db-insert! :file-library-rel link)
    [(advance [params nil] [[(opacity leaf)]] :new) link]))

(defn- trace-library
  [library run]
  (let [resolve-data fdata/resolve-file-data
        decode       blob/decode
        rows         (volatile! {})
        decoded      (volatile! [])]
    (with-redefs [fdata/resolve-file-data
                  (fn [cfg row]
                    (let [{:keys [id file-id data] :as file} (resolve-data cfg row)]
                      (when (= library (or file-id id))
                        (vswap! rows assoc data (if file-id id :main)))
                      file))
                  blob/decode
                  (fn [data & opts]
                    (when-let [id (get @rows data)]
                      (vswap! decoded conj id))
                    (apply decode data opts))]
      {:result (run) :reads (frequencies (vals @rows)) :decoded @decoded})))

(t/deftest matching-library-fragments-are-read-but-not-decoded
  (let [[[params proof] link] (active-library)
        library               (:library-file-id link)
        expected              (mapv #(or (second %) :main) (:library-reads proof))
        trace                 (trace-library library #(#'et/attempt params proof [[(#'eq/set-attr page leaf :opacity 0.8)]]))]
    (t/is (< 1 (count expected)))
    (t/is (= :both (get-in trace [:result :path])))
    (t/is (= (frequencies expected) (:reads trace)))
    (t/is (= [:main] (:decoded trace)))))

(t/deftest a-library-fragment-read-failure-still-aborts-the-save
  (let [[[params proof] link] (active-library)
        resolve-data          fdata/resolve-file-data
        result                (with-redefs [fdata/resolve-file-data
                                            (fn [cfg row]
                                              (when (= (:library-file-id link) (:file-id row))
                                                (throw (java.io.IOException. "Fragment unavailable")))
                                              (resolve-data cfg row))]
                                (#'et/attempt params proof [[(opacity leaf)]]))]
    (t/is (some? (:error result)))
    (t/is (nil? (:proof result)))
    (t/is (= 1 (:revn (bfc/get-file th/*system* (:id params)))))))

(t/deftest different-fragment-bytes-still-reach-the-decoder
  (let [[[params proof] link] (active-library)
        resolve-data          fdata/resolve-file-data
        corrupt               (byte-array 1)
        decode                blob/decode
        attempted             (volatile! false)
        result                (with-redefs [fdata/resolve-file-data
                                            (fn [cfg row]
                                              (cond-> (resolve-data cfg row)
                                                (= (:library-file-id link) (:file-id row))
                                                (assoc :data corrupt)))
                                            blob/decode
                                            (fn [data & opts]
                                              (when (identical? corrupt data) (vreset! attempted true))
                                              (apply decode data opts))]
                                (#'et/attempt params proof [[(opacity leaf)]]))]
    (t/is @attempted)
    (t/is (some? (:error result)))
    (t/is (nil? (:proof result)))
    (t/is (= 1 (:revn (bfc/get-file th/*system* (:id params)))))))

(t/deftest repeated-edits-recheck-the-actual-library-without-walking-the-copy
  (let [[state link] (active-library)
        library      (:library-file-id link)
        get-file     bfc/get-file
        loads        (volatile! [])]
    (with-redefs [bfc/get-file (fn [cfg id & args]
                                 (when (= library id) (vswap! loads conj id))
                                 (apply get-file cfg id args))
                  ctf/find-ref-shape (fn [& _] (throw (AssertionError. "Unexpected copy walk")))]
      (-> state
          (#'et/check-hit [[(#'eq/set-attr page leaf :hidden true)] [(opacity @#'eq/rect-a)]])
          (#'et/check-hit [[(#'eq/set-attr page leaf :opacity 0.8)]])))
    (t/is (= [library library] @loads))))

(t/deftest library-changes-at-the-same-revision-restore-preload-and-both-validators
  (let [[[params proof] link] (active-library)
        id                    (:library-file-id link)
        revn                  (:revn (bfc/get-file th/*system* id))]
    (#'dt/replace-data id #(assoc-in % [:pages-index page :name] "Changed"))
    (t/is (= revn (:revn (bfc/get-file th/*system* id))))
    (let [result (#'et/attempt params proof [[(opacity leaf)] [(opacity @#'eq/rect-a)]])]
      (t/is (= :external (:path result)))
      (t/is (= [:preload :ref :schema] (filter #{:preload :ref :schema} (:events result))))
      (t/is (= 2 (get-in result [:result :saved-revn])))
      (t/is (nil? (:proof result))))))

(t/deftest a-changed-library-fragment-cannot-inherit-the-main-digest
  (let [[[params proof] link] (active-library)
        id                    (:library-file-id link)
        resolve-data          fdata/resolve-file-data
        changed               (volatile! false)
        result                (with-redefs [fdata/resolve-file-data
                                            (fn [cfg row]
                                              (let [file (resolve-data cfg row)]
                                                (if (and (= id (:file-id row))
                                                         (= page (:id (blob/decode (:data file)))))
                                                  (do (vreset! changed true)
                                                      (update file :data #(blob/encode (assoc (blob/decode %) :name "Changed"))))
                                                  file)))]
                                (#'et/attempt params proof [[(opacity leaf)]]))]
    (t/is @changed)
    (t/is (= :external (:path result)))
    (t/is (= [:ref :schema] (#'it/checks result)))
    (t/is (nil? (:proof result)))))

(t/deftest removing-a-used-link-requires-new-evidence
  (let [[state link] (active-library)]
    (th/db-delete! :file-library-rel link)
    (let [next (advance state [[(opacity leaf)]] :stale)]
      (t/is (= #{(:library-file-id link)} (:absent-libraries (second next))))
      (advance next [[(#'eq/set-attr page leaf :hidden true)]] :both))))

(t/deftest active-libraries-do-not-authorize-a-different-copy-walk
  (let [[[params proof]] (active-library)
        result           (#'et/attempt params proof [[(th/add-rect-change page other)]])]
    (t/is (= :effect (:path result)))
    (t/is (= [:ref :schema] (#'it/checks result)))
    (t/is (some #{:reference} (:events result)))
    (t/is (nil? (:proof result)))))

(t/deftest a-component-removed-after-link-resolution-still-reaches-the-control
  (let [[[params proof] link] (active-library)
        resolve-libs          bfc/get-resolved-file-libraries
        result                (with-redefs [bfc/get-resolved-file-libraries
                                            (fn [cfg file]
                                              (let [libs (resolve-libs cfg file)]
                                                (#'dt/replace-data (:library-file-id link)
                                                                   #(update % :components dissoc (thi/id :component)))
                                                libs))]
                                (#'et/attempt params proof [[(opacity leaf)]]))]
    (t/is (some #{:ref} (:events result)))
    (t/is (or (get-in result [:result :repair]) (get-in result [:result :rejected])))
    (t/is (nil? (:proof result)))))

(t/deftest an-external-fragment-must-follow-its-own-main
  (let [main     [other nil "main"]
        fragment [other leaf "fragment"]]
    (t/is (#'scope/complete-reads? [main fragment] #{other}))
    (t/is (not (#'scope/complete-reads? [fragment main] #{other})))
    (t/is (not (#'scope/complete-reads? [main fragment main] #{other})))
    (t/is (not (#'scope/complete-reads? [main fragment] #{other page})))))

(t/deftest an-overflowing-library-trace-is-not-a-shorter-proof
  (let [reads (volatile! [])
        row   {:backend "db" :file-id other :data (byte-array 1)}]
    (#'scope/observe-reads page reads
                           #(doseq [n (range 66)]
                              (fdata/resolve-file-data {} (assoc row :id (uuid/custom 1 n)))))
    (t/is (nil? @reads))
    (t/is (not (#'scope/complete-reads? @reads #{})))))

(t/deftest active-library-work-is-included-in-the-timed-sample
  (let [[[params proof]] (active-library)
        head             (assoc params :profile-id (:app.rpc/profile-id params))
        request          (#'screen/request head [[(#'eq/set-attr page leaf :opacity 0.8)]])
        sample           (#'screen/sample request proof :both)]
    (t/is (contains? (:stages sample) :libraries))))

(t/deftest a-library-read-failure-must-not-become-a-hit-or-a-rejected-edit
  (let [[[params proof] link] (active-library)
        get-file              bfc/get-file
        result                (with-redefs [bfc/get-file
                                            (fn [cfg id & args]
                                              (when (= id (:library-file-id link))
                                                (throw (java.io.IOException. "Library unavailable")))
                                              (apply get-file cfg id args))]
                                (#'et/attempt params proof [[(opacity leaf)]]))]
    (t/is (some? (:error result)))
    (t/is (nil? (:proof result)))
    (t/is (= 1 (:revn (bfc/get-file th/*system* (:id params)))))))

(t/deftest an-unlinked-copy-can-reuse-only-a-still-missing-library
  (let [[params link] (linked page)
        state         (advance [params nil] [[(opacity leaf)]] :new)
        [next proof]  (advance state [[(#'eq/set-attr page leaf :hidden true)] [(opacity leaf)]] :both)]
    (t/is (= #{(:library-file-id link)} (:absent-libraries proof)))
    (th/db-insert! :file-library-rel link)
    (let [result (#'et/attempt next proof [[(opacity leaf)] [(opacity @#'eq/rect-a)]])]
      (t/is (= [:preload :ref :schema] (filter #{:preload :ref :schema} (:events result))))
      (t/is (some #{:reference} (:events result)))
      (t/is (seq (:library-reads (:proof result)))))))

(t/deftest unrelated-links-preserve-absence-but-an-indirect-link-invalidates-it
  (let [[params link] (linked page)
        middle        (#'eq/seed-file (#'eq/create-profile) {})
        state         (advance [params nil] [[(opacity leaf)]] :new)]
    (th/db-insert! :file-library-rel (assoc link :library-file-id middle))
    (let [[next proof] (advance state [[(#'eq/set-attr page leaf :opacity 0.6)]] :both)]
      (th/db-insert! :file-library-rel (assoc link :file-id middle))
      (let [result (#'et/attempt next proof [[(opacity leaf)]])]
        (t/is (= [:ref :schema] (#'it/checks result)))
        (t/is (seq (:library-reads (:proof result))))))))

(t/deftest an-old-independent-stamp-cannot-stand-in-for-an-absence-set
  (let [[params proof] (#'et/setup)
        old            (-> proof (dissoc :absent-libraries) (assoc :rules :incremental-scope-v1 :independent true))]
    (advance [params old] [[(opacity leaf)]] :stale)))

(t/deftest a-linked-copy-still-reads-the-resolved-library-after-unlink
  (let [[base link]    (linked page)
        [params proof] (advance [base nil] [[(opacity leaf)]] :new)
        library        (:library-file-id link)
        resolve-libs   bfc/get-resolved-file-libraries
        get-file       bfc/get-file
        loads          (volatile! 0)]
    (th/db-insert! :file-library-rel link)
    (#'dt/replace-data library #(update-in % [:components] dissoc (thi/id :component)))
    (let [result (with-redefs [bfc/get-resolved-file-libraries
                               (fn [cfg file]
                                 (let [libs (resolve-libs cfg file)]
                                   (t/is (contains? libs library))
                                   (th/db-delete! :file-library-rel link)
                                   libs))
                               bfc/get-file
                               (fn [cfg id & args]
                                 (when (= id library) (vswap! loads inc))
                                 (apply get-file cfg id args))]
                   (#'et/attempt params proof [[(opacity leaf)]]))]
      (t/is (pos? @loads))
      (t/is (some #{:ref} (:events result)))
      (t/is (nil? (:proof result))))))

(t/deftest a-new-external-head-invalidates-the-local-proof
  (let [[params proof] (#'et/setup #'et/with-stale-shadow)
        library        (#'eq/seed-file (#'eq/create-profile) {})
        change         (#'eq/set-attr page (thi/id :panel) :component-file library)
        result         (#'et/attempt params proof [[change]])]
    (t/is (some #{:ref} (:events result)))
    (t/is (nil? (:proof result)))))

(t/deftest differential-sequence-preserves-retries-and-publication
  (let [broken (#'eq/set-attr page @#'eq/rect-a :frame-id @#'eq/missing-id)
        both   [(opacity leaf) (assoc (opacity leaf) :page-id other)]]
    (eq/check-scope-sequence
     scope/hooks with-other
     [{:path :new :edits [[(opacity leaf)]]}
      {:path :hit :edits [[(#'eq/set-attr page leaf :hidden true)]]}
      {:path :hit :edits [[broken] [(#'eq/set-attr page @#'eq/rect-a :frame-id uuid/zero)
                                    (#'eq/set-attr page leaf :name "Saved")]]}
      {:path :stale :edits [both]}
      {:path :hit :edits [[(opacity leaf) (#'eq/set-attr other leaf :opacity 0.78)]]}
      {:path :stale :edits [[(opacity leaf)]]}
      {:path :effect :accepted 1 :edits [[(#'eq/set-attr page leaf :name "Prefix")] [broken]]}
      {:path :stale :edits [[(opacity leaf)]]}
      {:path :effect :accepted 0 :edits [[broken]]}
      {:path :stale :broken-frame true :repair true :edits [[(opacity leaf)]]}
      {:path :stale :broken-frame true :invalid-page true :accepted 0
       :code :referential-integrity :codes [:frame-not-found] :edits [[(opacity leaf)]]}])))

(t/deftest differential-media-relink-includes-its-system-commit
  (let [image (#'eq/create-image (#'eq/create-profile))]
    (eq/check-scope-sequence scope/hooks identity
                             [{:path :ineligible :broken-frame true :image image :edits [[(#'eq/fill image)]]}])))

(t/deftest scope-only-times-new-verified-cases
  (t/is (= [:verify] (screen/scope-order "scope-verify" true)))
  (t/is (= [:verify] (screen/scope-order "scope" false)))
  (t/is (= [:verify :both :original :original :both] (screen/scope-order "scope" true)))
  (t/is (thrown? Exception (screen/scope-order "groups" true))))

(t/deftest fragment-replay-compares-with-decoded-incremental-saves
  (let [[[params proof] link] (active-library)
        head                  (assoc params :profile-id (:app.rpc/profile-id params))
        request               (#'screen/request head [[(#'eq/set-attr page leaf :opacity 0.8)]])
        trace                 (trace-library (:library-file-id link) #(#'screen/sample request proof :decoded))]
    (t/is (= (mapv #(or (second %) :main) (:library-reads proof)) (:decoded trace)))
    (t/is (contains? (:stages (:result trace)) :libraries))
    (t/is (= [:verify :both :decoded :decoded :both] (screen/scope-order "fragment-replay" true)))
    (t/is (= [:verify] (screen/scope-order "fragment-replay" false)))))

(defn- samples
  [a b]
  (mapv (fn [v ms] {:variant v :rpc-ms ms})
        [:verify :both :original :original :both] [nil a 100 100 b]))

(t/deftest the-threshold-applies-to-each-pair
  (t/is (screen/accepted? (samples 90 90)))
  (t/is (not (screen/accepted? (samples 20 90.001))))
  (t/is (not (screen/accepted? (pop (samples 20 20)))))
  (t/is (not (screen/accepted? (assoc-in (samples 20 20) [0 :variant] :delegated)))))

(t/deftest fragment-replay-requires-two-gains-against-the-same-control
  (let [rows (-> (samples 90 90)
                 (assoc-in [2 :variant] :decoded)
                 (assoc-in [3 :variant] :decoded))]
    (t/is (screen/accepted? rows))
    (t/is (not (screen/accepted? (assoc-in rows [1 :rpc-ms] 91))))
    (t/is (not (screen/accepted? (assoc-in rows [3 :variant] :original))))))

(t/deftest streamed-v4-keeps-the-header-and-the-exact-fressian-payload
  (let [page     {:objects (omap/wrap {leaf {:id leaf :name "Example"}})
                  :bytes (byte-array 400000)}
        _        (.nextBytes (java.util.Random. 42) (:bytes page))
        expected (fres/encode page)
        encoded  (with-redefs [fres/encode (fn [_] (throw (AssertionError. "Full raw buffer")))]
                   (encoding/encode-page 1 page))
        header   (java.nio.ByteBuffer/wrap encoded)
        actual   (byte-array (alength ^bytes expected))
        size     (com.github.luben.zstd.Zstd/decompressByteArray
                  actual 0 (alength actual) encoded 6 (- (alength ^bytes encoded) 6))
        decoded  (blob/decode-bounded encoded size)]
    (t/is (= 4 (.getShort header)))
    (t/is (= size (.getInt header) (alength ^bytes expected) (:uncompressed-size decoded)))
    (t/is (java.util.Arrays/equals ^bytes expected ^bytes actual))
    (t/is (omap/objects-map? (get-in decoded [:data :objects])))
    (t/is (= "Example" (get-in decoded [:data :objects leaf :name])))
    (t/is (thrown? Exception (blob/decode-bounded encoded (dec size))))))

(t/deftest streamed-v4-flushes-a-short-final-block
  (let [data {:objects (omap/create) :name "Small"}]
    (t/is (= "Small" (:name (blob/decode (encoding/encode-page 1 data)))))))

(t/deftest default-level-stream-keeps-the-v4-reader
  (let [page  {:objects (omap/wrap {leaf {:id leaf :name "Original"}})}
        work  (volatile! {})
        mode  (encoding/modes "stream-default")
        hooks (encoding/hooks {} (volatile! :persist) work :both mode)
        data  (exp/probe hooks #(blob/encode page {:version 4}))]
    (t/is (= [:verify :both :stock-v4 :stock-v4 :both] (screen/scope-order "stream-default" true)))
    (t/is (= [:verify] (screen/scope-order "stream-default-verify" true)))
    (t/is (= :stream-default (:encoder @work)))
    (t/is (= "Original" (get-in (blob/decode data) [:objects leaf :name])))
    (t/is (= (alength ^bytes (fres/encode page)) (:raw-bytes @work)))))

(t/deftest page-encoder-does-not-replace-main-revision-or-other-version-writes
  (let [data  {:objects (omap/create)}
        stage (volatile! :other)
        work  (volatile! {})]
    (exp/probe (encoding/hooks {} stage work :both :stream)
               (fn []
                 (blob/encode data {:version 4})
                 (vreset! stage :persist)
                 (blob/encode {:pages-index {}} {:version 4})
                 (blob/encode data {:version 5})
                 (t/is (empty? @work))
                 (blob/encode data {:version 4})
                 (t/is (= :stream (:encoder @work)))))))

(t/deftest failed-page-encoding-rolls-back-the-revision
  (let [[params proof] (#'et/setup)
        id             (:id params)
        state          (#'eq/get-state id)
        history        (#'eq/get-history id)
        head           (assoc params :profile-id (:app.rpc/profile-id params))
        request        (#'screen/request head [[(opacity leaf)]])
        attempted      (volatile! false)]
    (with-redefs [encoding/encode-page (fn [_ _]
                                         (vreset! attempted true)
                                         (throw (java.io.IOException. "Encoding failed")))]
      (t/is (thrown? Exception (#'screen/sample request proof :both "persist-v4"))))
    (t/is @attempted)
    (t/is (= state (#'eq/get-state id)))
    (t/is (= history (#'eq/get-history id)))))

(t/deftest page-encoding-compares-only-incremental-saves
  (let [rows (-> (samples 90 90)
                 (assoc-in [2 :variant] :stock-v4)
                 (assoc-in [3 :variant] :stock-v4))]
    (t/is (= (mapv :variant rows) (screen/scope-order "persist-v4" true)))
    (t/is (= [:verify] (screen/scope-order "persist-verify" true)))
    (t/is (screen/accepted? rows))
    (t/is (not (screen/accepted? (assoc-in rows [4 :rpc-ms] 91))))))

(t/deftest streamed-page-saves-survive-a-stock-read-and-reset
  (let [[params] (#'et/setup)
        head     (assoc params :profile-id (:app.rpc/profile-id params))
        writer   (java.io.StringWriter.)
        edit     (opacity leaf)
        reset    (assoc-in edit [:operations 0 :val] 0.9)]
    (#'screen/run-case writer head page {:page :fixture :scope "persist-v4" :new true}
                       [:opacity {:forward [[edit]] :reset [reset]}])
    (let [rows (mapv edn/read-string (line-seq (java.io.BufferedReader. (java.io.StringReader. (str writer)))))]
      (t/is (= [:verify :both :stock-v4 :stock-v4 :both] (mapv :variant rows)))
      (t/is (= [:stream :stream :stock :stock :stream] (mapv :encoder rows)))
      (t/is (every? #(pos? (:page-bytes %)) rows))
      (t/is (apply = (map :raw-bytes rows)))
      (t/is (not (contains? (first rows) :gc-count)))
      (t/is (every? #(and (contains? % :gc-count) (contains? % :gc-ms)) (next rows)))
      (t/is (contains? (peek rows) :accepted)))))

(defn- check-objects-bytes
  [strings]
  (let [data    (into {} (map-indexed (fn [i s] [(uuid/custom 1 i) s])) strings)
        page    {:name "Fixture" :objects (omap/from-data data) :after [:key :key]}
        encoded (with-redefs [transit/decode-str (fn [& _] (throw (AssertionError. "Cold shape decoded")))]
                  (objects-writer/encode page))]
    (t/is (java.util.Arrays/equals ^bytes (fres/encode page) ^bytes encoded))
    (t/is (= data (omap/get-data (:objects (fres/decode encoded)))))))

(t/deftest objects-writer-keeps-string-boundaries
  (check-objects-bytes (mapv #(apply str (repeat % "x")) [0 1 7 8 63 64 65535 65536 65537 131073])))

(t/deftest objects-writer-preserves-non-ascii-and-unpaired-surrogates
  (check-objects-bytes ["escaped \"text\"" "control \u0000" "accent \u00e9" "glyph \u03bb"
                        "pair \ud83d\ude00" "unpaired \ud83d" "unpaired \ude00" "literal ?"]))

(t/deftest objects-writer-keeps-the-hash-map-order-and-pending-writes
  (let [ids     (mapv #(uuid/custom 32 %) (range 512))
        objects (omap/wrap (into {} (map (fn [id] [id {:id id :name "Initial"}])) ids))
        edit    #(-> objects (assoc leaf {:id leaf :name "Added"}) (dissoc (ids 3))
                     (assoc (ids 7) {:id (ids 7) :name "Changed"}))
        page    #(array-map :first (ids 7) :objects (edit) :last (ids 7))
        encoded (objects-writer/encode (page))]
    (t/is (java.util.Arrays/equals ^bytes (fres/encode (page)) ^bytes encoded))
    (t/is (= "Changed" (get-in (fres/decode encoded) [:objects (ids 7) :name])))))

(t/deftest objects-writer-verifies-v4-bytes-before-timing
  (let [[params proof] (#'et/setup)
        head           (assoc params :profile-id (:app.rpc/profile-id params))
        request        (#'screen/request head [[(opacity leaf)]])]
    (t/is (= [:verify :both :stock-v4 :stock-v4 :both] (screen/scope-order "objects-v4" true)))
    (t/is (= [:verify] (screen/scope-order "objects-verify" true)))
    (t/is (= :objects (:encoder (#'screen/sample request proof :verify "objects-verify"))))))

(t/deftest objects-verification-refuses-a-different-readable-page
  (let [data  {:name "Original" :objects (omap/create)}
        hooks (encoding/hooks {} (volatile! :persist) (volatile! {}) :verify :objects)]
    (with-redefs [objects-writer/encode #(fres/encode (assoc % :name "Changed"))]
      (t/is (thrown-with-msg? Exception #"changed v4 bytes"
                              (exp/probe hooks #(blob/encode data {:version 4})))))))

(t/deftest combined-writer-streams-without-materializing-a-raw-page
  (let [data  {:objects (omap/wrap {leaf {:id leaf :name "Example"}})}
        work  (volatile! {})
        hooks (encoding/hooks {} (volatile! :persist) work :both (encoding/modes "objects-stream"))
        fail  (fn [_] (throw (AssertionError. "Full raw buffer")))
        blob  (with-redefs [objects-writer/encode fail fres/encode fail fres/writer fail]
                (exp/probe hooks #(blob/encode data {:version 4})))]
    (t/is (= :objects-stream (:encoder @work)))
    (t/is (= [:verify :both :stock-v4 :stock-v4 :both] (screen/scope-order "objects-stream" true)))
    (t/is (= [:verify] (screen/scope-order "objects-stream-verify" true)))
    (t/is (= "Example" (get-in (blob/decode blob) [:objects leaf :name])))))

(t/deftest combined-verification-compares-against-the-default-stream
  (let [page  {:objects (omap/create) :name "Original"}
        hooks (encoding/hooks {} (volatile! :persist) (volatile! {}) :verify :objects-stream)]
    (with-redefs [objects-writer/write-page (fn [out data]
                                              (fres/write! (fres/writer out) (assoc data :name "Changed")))]
      (t/is (thrown-with-msg? Exception #"changed v4 bytes"
                              (exp/probe hooks #(blob/encode page {:version 4})))))))

(t/deftest combined-writer-keeps-concurrent-pages-independent
  (let [barrier (java.util.concurrent.CyclicBarrier. 4)
        pages   (mapv (fn [n]
                        {:name (str "Page " n)
                         :objects (omap/from-data
                                   (into {} (map (fn [i]
                                                   [(uuid/custom n i)
                                                    (str n "-" i "-" (if (odd? i) "\u03bb" "a")
                                                         (.repeat "x" 8192))]))
                                         (range 40)))})
                      (range 4))
        jobs    (mapv (fn [page]
                        (future
                          (.await barrier 10 java.util.concurrent.TimeUnit/SECONDS)
                          (encoding/encode-combined page)))
                      pages)]
    (doseq [[page job] (map vector pages jobs)]
      (let [result @job]
        (t/is (java.util.Arrays/equals ^bytes (encoding/encode-page 0 page) ^bytes result))
        (t/is (= (update page :objects omap/get-data)
                 (update (blob/decode result) :objects omap/get-data)))))))

(t/deftest an-incomplete-reset-on-a-different-page-is-visible
  (let [data    (get-data (#'et/setup with-other))
        damaged (assoc-in data [:pages-index other :objects leaf :name] "Damaged")
        read    #(#'exp/comparable-data {:data %} #{page other})]
    (t/is (not= (read data) (read damaged)))
    (t/is (thrown? Exception (screen/check-reset (read data) (read damaged))))))

(t/deftest scope-verification-is-untimed-and-reacquires-on-both-pages
  (let [[params] (#'et/setup with-other)
        head     (assoc params :profile-id (:app.rpc/profile-id params))
        writer   (java.io.StringWriter.)
        edits    [(opacity leaf) (assoc (opacity leaf) :page-id other)]
        reset    (mapv #(assoc-in % [:operations 0 :val] 0.9) edits)]
    (#'screen/run-case writer head page {:page :fixture :scope "scope-verify" :new true}
                       [:mixed {:forward (mapv vector edits) :reset reset}])
    (let [row (edn/read-string (str writer))]
      (t/is (= :verify (:variant row)))
      (t/is (= :both (:path row)))
      (t/is (pos? (:inspected row)))
      (t/is (pos? (get-in row [:by-stage :apply] 0)))
      (t/is (not (contains? row :rpc-ms))))))

(t/deftest native-frame-selection-keeps-the-descendants
  (let [state   (#'et/setup #(#'rt/prepare % 3 0))
        objects (get-in (get-data state) [:pages-index page :objects])
        edit    (#'screen/get-frame-edit page objects)]
    (t/is (= 9 (:descendants edit)))
    (t/is (= [@#'rt/frame] (:ids edit)))
    (#'et/check-hit state (:forward edit))))

(t/deftest an-unproven-screen-case-still-compares-the-persisted-forward-edit
  (let [[params link] (linked page)
        _             (th/db-insert! :file-library-rel link)
        resolve-libs  bfc/get-resolved-file-libraries
        head          (assoc params :profile-id (:app.rpc/profile-id params))
        writer        (java.io.StringWriter.)
        reset         [(#'eq/set-attr page leaf :opacity 0.9)]
        final         (with-redefs [bfc/get-resolved-file-libraries
                                    (fn [cfg file]
                                      (let [libs (resolve-libs cfg file)]
                                        ;; A main read before validation cannot supply evidence.
                                        (get libs (:library-file-id link))
                                        libs))]
                        (#'screen/run-case writer head page {:page :fixture :scope "scope" :new true}
                                           [:mixed {:forward [[(opacity leaf)]] :reset reset}]))
        row           (edn/read-string (str writer))]
    (t/is (= 4 (:revn final)))
    (t/is (= :delegated (:variant row)))
    (t/is (= :external (:reason row)))
    (t/is (pos? (get-in row [:by-stage :referential] 0)))
    (t/is (not (contains? row :rpc-ms)))))

(t/deftest an-invalid-file-field-alone-restores-the-ordinary-schema
  (let [[params proof] (#'et/setup)
        process        @#'save/apply-redo-changes
        damage         (fn [& args] (assoc-in (apply process args) [:data :tokens-status] "invalid"))
        result         (with-redefs-fn {#'save/apply-redo-changes damage}
                         #(#'et/attempt params proof [[(opacity leaf)]]))]
    (t/is (= [:ref :schema] (take 2 (#'it/checks result))))
    (t/is (some? (get-in result [:result :rejected])))
    (t/is (nil? (:proof result)))))
