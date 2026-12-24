;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.types.container-test
  (:require
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.test-helpers.variants :as thv]
   [app.common.types.component :as ctk]
   [app.common.types.components-list :as ctkl]
   [app.common.types.container :as ctc]
   [app.common.types.path :as path]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- make-shape
  "Build a realistic shape using setup-shape, so it has proper geometric
  data (selrect, points, transform, …) and follows project data standards."
  [id & {:as attrs}]
  (cts/setup-shape (merge {:type :rect
                           :x 0
                           :y 0
                           :width 100
                           :height 100}
                          attrs
                          {:id id})))

(defn- objects-map
  "Build an objects map from a seq of shapes."
  [& shapes]
  (into {} (map (juxt :id identity) shapes)))

;; The sentinel root shape (uuid/zero) recognised by cfh/root?
(def root-id uuid/zero)

(defn- root-shape
  "Create the page-root frame shape (id = uuid/zero, type :frame)."
  []
  (cts/setup-shape {:id root-id
                    :type :frame
                    :x 0
                    :y 0
                    :width 100
                    :height 100}))

;; ---------------------------------------------------------------------------
;; Tests – base cases
;; ---------------------------------------------------------------------------

(t/deftest find-component-main-nil-shape
  (t/testing "returns nil when shape is nil"
    (t/is (nil? (ctc/find-component-main {} nil)))))

(t/deftest find-component-main-root-shape
  (t/testing "returns nil when shape is the page root (uuid/zero)"
    (let [root   (root-shape)
          objects (objects-map root)]
      (t/is (nil? (ctc/find-component-main objects root))))))

(t/deftest find-component-main-no-parent-id
  (t/testing "returns the shape itself when parent-id is nil (v1 component root)"
    (let [id    (uuid/next)
          ;; Simulate a v1 component root: setup-shape produces a full shape,
          ;; then we explicitly clear :parent-id to nil, which is how legacy
          ;; component roots appear in deserialized data.
          shape (assoc (make-shape id) :parent-id nil)
          objects (objects-map shape)]
      (t/is (= shape (ctc/find-component-main objects shape))))))

(t/deftest find-component-main-main-instance
  (t/testing "returns the shape when it is a main-instance"
    (let [parent-id (uuid/next)
          id        (uuid/next)
          parent    (make-shape parent-id)
          shape     (make-shape id :parent-id parent-id :main-instance true)
          objects   (objects-map parent shape)]
      (t/is (= shape (ctc/find-component-main objects shape))))))

(t/deftest find-component-main-instance-head-stops-when-only-direct-child
  (t/testing "returns nil when hitting an instance-head that is not main (only-direct-child? true)"
    (let [parent-id   (uuid/next)
          id          (uuid/next)
          ;; instance-head? ← has :component-id but NOT :main-instance
          shape       (make-shape id
                                  :parent-id parent-id
                                  :component-id (uuid/next))
          parent      (make-shape parent-id)
          objects     (objects-map parent shape)]
      (t/is (nil? (ctc/find-component-main objects shape true))))))

(t/deftest find-component-main-instance-root-stops-when-not-only-direct-child
  (t/testing "returns nil when hitting an instance-root and only-direct-child? is false"
    (let [parent-id   (uuid/next)
          id          (uuid/next)
          ;; instance-root? ← has :component-root true
          shape       (make-shape id
                                  :parent-id parent-id
                                  :component-id (uuid/next)
                                  :component-root true)
          parent      (make-shape parent-id)
          objects     (objects-map parent shape)]
      (t/is (nil? (ctc/find-component-main objects shape false))))))

(t/deftest find-component-main-walks-to-main-ancestor
  (t/testing "traverses ancestors and returns the first main-instance found"
    (let [gp-id    (uuid/next)
          p-id     (uuid/next)
          child-id (uuid/next)
          grandparent (make-shape gp-id :parent-id nil :main-instance true)
          parent      (make-shape p-id  :parent-id gp-id)
          child       (make-shape child-id :parent-id p-id)
          objects     (objects-map grandparent parent child)]
      (t/is (= grandparent (ctc/find-component-main objects child))))))

;; ---------------------------------------------------------------------------
;; Tests – cycle detection (the bug fix)
;; ---------------------------------------------------------------------------

(t/deftest find-component-main-direct-self-loop
  (t/testing "returns nil (no crash) when a shape's parent-id points to itself"
    (let [id    (uuid/next)
          ;; deliberately malformed: parent-id == id (self-loop)
          shape (make-shape id :parent-id id)
          objects (objects-map shape)]
      (t/is (nil? (ctc/find-component-main objects shape))))))

(t/deftest find-component-main-two-node-cycle
  (t/testing "returns nil (no crash) for a two-node circular reference A→B→A"
    (let [id-a  (uuid/next)
          id-b  (uuid/next)
          shape-a (make-shape id-a :parent-id id-b)
          shape-b (make-shape id-b :parent-id id-a)
          objects (objects-map shape-a shape-b)]
      (t/is (nil? (ctc/find-component-main objects shape-a))))))

(t/deftest find-component-main-multi-node-cycle
  (t/testing "returns nil (no crash) for a longer cycle A→B→C→A"
    (let [id-a  (uuid/next)
          id-b  (uuid/next)
          id-c  (uuid/next)
          shape-a (make-shape id-a :parent-id id-b)
          shape-b (make-shape id-b :parent-id id-c)
          shape-c (make-shape id-c :parent-id id-a)
          objects (objects-map shape-a shape-b shape-c)]
      (t/is (nil? (ctc/find-component-main objects shape-a))))))

(t/deftest find-component-main-only-direct-child-with-cycle
  (t/testing "cycle detection works correctly with only-direct-child? false as well"
    (let [id-a  (uuid/next)
          id-b  (uuid/next)
          shape-a (make-shape id-a :parent-id id-b)
          shape-b (make-shape id-b :parent-id id-a)
          objects (objects-map shape-a shape-b)]
      (t/is (nil? (ctc/find-component-main objects shape-a false))))))

(t/deftest get-variant-boundary-id-recognizes-container-main-and-nested
  (let [page-id      uuid/zero
        container-id (uuid/next)
        main-id      (uuid/next)
        nested-id    (uuid/next)
        outside-id   (uuid/next)
        container    (make-shape container-id
                                 :parent-id page-id
                                 :type :frame
                                 :is-variant-container true)
        main         (make-shape main-id
                                 :parent-id container-id
                                 :type :frame
                                 :variant-id container-id)
        nested       (make-shape nested-id :parent-id main-id)
        outside      (make-shape outside-id :parent-id page-id)
        objects      (objects-map container main nested outside)]
    (t/is (= main-id (ctc/get-variant-boundary-id objects nested)))
    (t/is (= main-id (ctc/get-variant-boundary-id objects main)))
    (t/is (= container-id (ctc/get-variant-boundary-id objects container)))
    (t/is (nil? (ctc/get-variant-boundary-id objects outside)))))

(t/deftest crosses-variant-set-boundary?
  (let [page-id       uuid/zero
        container-id  (uuid/next)
        main-id       (uuid/next)
        main-2-id     (uuid/next)
        nested-id     (uuid/next)
        nested-2-id   (uuid/next)
        outside-id    (uuid/next)
        other-set-id  (uuid/next)
        other-main-id (uuid/next)
        other-nest-id (uuid/next)
        container     (make-shape container-id
                                  :parent-id page-id
                                  :type :frame
                                  :is-variant-container true)
        main          (make-shape main-id
                                  :parent-id container-id
                                  :type :frame
                                  :variant-id container-id)
        main-2        (make-shape main-2-id
                                  :parent-id container-id
                                  :type :frame
                                  :variant-id container-id)
        nested        (make-shape nested-id :parent-id main-id)
        nested-2      (make-shape nested-2-id :parent-id main-2-id)
        outside       (make-shape outside-id :parent-id page-id)
        other-set     (make-shape other-set-id
                                  :parent-id page-id
                                  :type :frame
                                  :is-variant-container true)
        other-main    (make-shape other-main-id
                                  :parent-id other-set-id
                                  :type :frame
                                  :variant-id other-set-id)
        other-nested  (make-shape other-nest-id :parent-id other-main-id)
        objects       (objects-map container main main-2 nested nested-2
                                   outside other-set other-main other-nested)]
    (t/testing "nested child + outside crosses"
      (t/is (true? (ctc/crosses-variant-set-boundary?
                    objects [nested outside]))))
    (t/testing "main + outside crosses"
      (t/is (true? (ctc/crosses-variant-set-boundary?
                    objects [main outside]))))
    (t/testing "container + outside crosses"
      (t/is (true? (ctc/crosses-variant-set-boundary?
                    objects [container outside]))))
    (t/testing "nested children of two variants in the same set cross"
      (t/is (true? (ctc/crosses-variant-set-boundary?
                    objects [nested nested-2]))))
    (t/testing "nested children from two different sets cross"
      (t/is (true? (ctc/crosses-variant-set-boundary?
                    objects [nested other-nested]))))
    (t/testing "two outside shapes do not cross"
      (let [outside-2 (make-shape (uuid/next) :parent-id page-id)]
        (t/is (false? (ctc/crosses-variant-set-boundary?
                       (assoc objects (:id outside-2) outside-2)
                       [outside outside-2])))))
    (t/testing "nested only does not cross"
      (t/is (false? (ctc/crosses-variant-set-boundary? objects [nested]))))
    (t/testing "main + nested under that main do not cross"
      (t/is (false? (ctc/crosses-variant-set-boundary?
                     objects [main nested]))))
    (t/testing "two nested under the same main do not cross"
      (let [nested-b (make-shape (uuid/next) :parent-id main-id)]
        (t/is (false? (ctc/crosses-variant-set-boundary?
                       (assoc objects (:id nested-b) nested-b)
                       [nested nested-b])))))))

(t/deftest ids-for-structure-op
  (let [page-id      uuid/zero
        container-id (uuid/next)
        main-id      (uuid/next)
        main-2-id    (uuid/next)
        nested-id    (uuid/next)
        nested-2-id  (uuid/next)
        outside-id   (uuid/next)
        outside-2-id (uuid/next)
        container    (make-shape container-id
                                 :parent-id page-id
                                 :type :frame
                                 :is-variant-container true)
        main         (make-shape main-id
                                 :parent-id container-id
                                 :type :frame
                                 :variant-id container-id)
        main-2       (make-shape main-2-id
                                 :parent-id container-id
                                 :type :frame
                                 :variant-id container-id)
        nested       (make-shape nested-id :parent-id main-id)
        nested-2     (make-shape nested-2-id :parent-id main-id)
        outside      (make-shape outside-id :parent-id page-id)
        outside-2    (make-shape outside-2-id :parent-id page-id)
        objects      (objects-map container main main-2 nested nested-2
                                  outside outside-2)]
    (t/testing "container-only is refused"
      (t/is (= [] (vec (ctc/ids-for-structure-op objects [container-id])))))
    (t/testing "nested + outside is refused"
      (t/is (= [] (vec (ctc/ids-for-structure-op objects [nested-id outside-id])))))
    (t/testing "main + outside is refused"
      (t/is (= [] (vec (ctc/ids-for-structure-op objects [main-id outside-id])))))
    (t/testing "two mains cross and are refused"
      (t/is (= [] (vec (ctc/ids-for-structure-op objects [main-id main-2-id])))))
    (t/testing "single main is dropped to empty"
      (t/is (= [] (vec (ctc/ids-for-structure-op objects [main-id])))))
    (t/testing "main + nested under that main keeps only the nested"
      (t/is (= [nested-id]
               (vec (ctc/ids-for-structure-op objects [main-id nested-id])))))
    (t/testing "two nested under one main are both kept"
      (t/is (= [nested-id nested-2-id]
               (vec (ctc/ids-for-structure-op objects [nested-id nested-2-id])))))
    (t/testing "two ordinary outside shapes are both kept"
      (t/is (= [outside-id outside-2-id]
               (vec (ctc/ids-for-structure-op objects [outside-id outside-2-id])))))))

(t/deftest get-nesting-level-delta
  (let [page-id  uuid/zero
        head-id  (uuid/next)
        frame-id (uuid/next)
        sub-id   (uuid/next)
        head-2-id (uuid/next)
        plain-id (uuid/next)
        ;; copy head with a plain frame and a nested copy head inside
        head     (make-shape head-id
                             :parent-id page-id
                             :type :frame
                             :component-id (uuid/next)
                             :component-root true
                             :shape-ref (uuid/next))
        frame    (make-shape frame-id :parent-id head-id :type :frame :shape-ref (uuid/next))
        sub      (make-shape sub-id
                             :parent-id frame-id
                             :type :frame
                             :component-id (uuid/next)
                             :shape-ref (uuid/next))
        head-2   (make-shape head-2-id
                             :parent-id page-id
                             :type :frame
                             :component-id (uuid/next)
                             :component-root true
                             :shape-ref (uuid/next))
        plain    (make-shape plain-id :parent-id page-id)
        root     (root-shape)
        objects  (objects-map root head frame sub head-2 plain)]
    (t/testing "shape stays under the same copy head"
      (t/is (= 0 (ctc/get-nesting-level-delta objects sub frame))))
    (t/testing "shape leaves its copy head to the page"
      (t/is (= 1 (ctc/get-nesting-level-delta objects sub root))))
    (t/testing "shape moves to a different copy head"
      (t/is (= 1 (ctc/get-nesting-level-delta objects sub head-2))))
    (t/testing "shape outside any copy head goes inside one"
      (t/is (= 0 (ctc/get-nesting-level-delta objects plain frame))))))

;; ---------------------------------------------------------------------------
;; Tests – get-all-instance-roots
;; ---------------------------------------------------------------------------

(defn- make-tree
  "Build an objects map from a seq of [id parent-id attrs] triples. The
  :shapes of each parent are filled from the triples, in order. A nil
  parent-id means that the shape has no parent in the map."
  [specs]
  (let [children (reduce (fn [acc [id parent-id]]
                           (cond-> acc
                             (some? parent-id)
                             (update parent-id (fnil conj []) id)))
                         {}
                         specs)]
    (->> specs
         (map (fn [[id parent-id attrs]]
                (apply make-shape id
                       :parent-id parent-id
                       :shapes (get children id [])
                       (mapcat identity attrs))))
         (apply objects-map))))

(def ^:private root-attrs {:component-root true
                           :component-id   (uuid/next)})

(t/deftest get-all-instance-roots-empty-and-missing
  (t/testing "no ids returns an empty set"
    (t/is (= #{} (ctc/get-all-instance-roots {} []))))

  (t/testing "ids that are not in objects return an empty set"
    (t/is (= #{} (ctc/get-all-instance-roots {} [(uuid/next)])))))

(t/deftest get-all-instance-roots-no-roots
  (t/testing "returns an empty set when there is no instance root above or below"
    (let [[a b c] (repeatedly 3 uuid/next)
          objects (make-tree [[a root-id]
                              [b a]
                              [c b]])]
      (doseq [id [a b c]]
        (t/is (= #{} (ctc/get-all-instance-roots objects [id])))))))

(t/deftest get-all-instance-roots-self-is-root
  (t/testing "a shape that is an instance root returns itself"
    (let [[a] (repeatedly 1 uuid/next)
          objects (make-tree [[a root-id root-attrs]])]
      (t/is (= #{a} (ctc/get-all-instance-roots objects [a])))))

  (t/testing "does not look down when the shape itself is an instance root"
    (let [[a b] (repeatedly 2 uuid/next)
          objects (make-tree [[a root-id root-attrs]
                              [b a root-attrs]])]
      (t/is (= #{a} (ctc/get-all-instance-roots objects [a]))))))

(t/deftest get-all-instance-roots-ancestor-is-root
  (t/testing "finds the instance root among the ancestors"
    (let [[a b c d] (repeatedly 4 uuid/next)
          objects (make-tree [[a root-id root-attrs]
                              [b a]
                              [c b]
                              [d c]])]
      (doseq [id [b c d]]
        (t/is (= #{a} (ctc/get-all-instance-roots objects [id]))))))

  (t/testing "returns the nearest ancestor root when there are several"
    (let [[a b c d] (repeatedly 4 uuid/next)
          objects (make-tree [[a root-id root-attrs]
                              [b a root-attrs]
                              [c b]
                              [d c]])]
      (t/is (= #{b} (ctc/get-all-instance-roots objects [d])))))

  (t/testing "does not look down when an ancestor is an instance root"
    (let [[a b c d] (repeatedly 4 uuid/next)
          objects (make-tree [[a root-id root-attrs]
                              [b a]
                              [c b root-attrs]
                              [d b root-attrs]])]
      (t/is (= #{a} (ctc/get-all-instance-roots objects [b]))))))

(t/deftest get-all-instance-roots-descendant-roots
  (t/testing "finds an instance root below a shape without roots above"
    (let [[a b c] (repeatedly 3 uuid/next)
          objects (make-tree [[a root-id]
                              [b a]
                              [c b root-attrs]])]
      (t/is (= #{c} (ctc/get-all-instance-roots objects [a])))
      (t/is (= #{c} (ctc/get-all-instance-roots objects [b])))))

  (t/testing "finds a root that is a direct child of the starting shape"
    (let [[a b] (repeatedly 2 uuid/next)
          objects (make-tree [[a root-id]
                              [b a root-attrs]])]
      (t/is (= #{b} (ctc/get-all-instance-roots objects [a])))))

  (t/testing "finds roots in several branches"
    (let [[a b c d e f] (repeatedly 6 uuid/next)
          objects (make-tree [[a root-id]
                              [b a]
                              [c b root-attrs]
                              [d a root-attrs]
                              [e a]
                              [f e root-attrs]])]
      (t/is (= #{c d f} (ctc/get-all-instance-roots objects [a])))))

  (t/testing "skips the subtree of a found root and continues with the siblings"
    (let [[a b c d e f] (repeatedly 6 uuid/next)
          objects (make-tree [[a root-id]
                              [b a root-attrs]
                              [c b root-attrs] ; nested in b, must be skipped
                              [d c root-attrs] ; nested in c, must be skipped
                              [e a]
                              [f e root-attrs]])]
      (t/is (= #{b f} (ctc/get-all-instance-roots objects [a])))))

  (t/testing "skips a root nested in a non-root shape inside another root"
    (let [[a b c d] (repeatedly 4 uuid/next)
          objects (make-tree [[a root-id]
                              [b a root-attrs]
                              [c b]
                              [d c root-attrs]])]
      (t/is (= #{b} (ctc/get-all-instance-roots objects [a]))))))

(t/deftest get-all-instance-roots-page-root
  (t/testing "searching from the page root finds the top level instance roots"
    (let [[a b c d] (repeatedly 4 uuid/next)
          objects (assoc (make-tree [[a root-id root-attrs]
                                     [b a root-attrs]
                                     [c root-id]
                                     [d c root-attrs]])
                         root-id
                         (assoc (root-shape) :shapes [a c]))]
      (t/is (= #{a d} (ctc/get-all-instance-roots objects [root-id]))))))

(t/deftest get-all-instance-roots-several-ids
  (t/testing "returns the union of the roots of every id"
    (let [[a b c d e] (repeatedly 5 uuid/next)
          objects (make-tree [[a root-id root-attrs] ; root with up search
                              [b a]
                              [c root-id]            ; no root above
                              [d c root-attrs]       ; found down from c
                              [e root-id]])]         ; nothing
      (t/is (= #{a d} (ctc/get-all-instance-roots objects [b c e])))))

  (t/testing "ids that overlap in the same tree do not duplicate or lose roots"
    (let [[a b c d] (repeatedly 4 uuid/next)
          objects (make-tree [[a root-id]
                              [b a]
                              [c b root-attrs]
                              [d a root-attrs]])]
      (t/is (= #{c d} (ctc/get-all-instance-roots objects [a b c d])))
      (t/is (= #{c d} (ctc/get-all-instance-roots objects [b a d c])))
      (t/is (= #{c d} (ctc/get-all-instance-roots objects [a a])))))

  (t/testing "a shape below an already searched shape is not searched again"
    (let [[a b c d] (repeatedly 4 uuid/next)
          objects (make-tree [[a root-id]
                              [b a]
                              [c b root-attrs]
                              [d a root-attrs]])]
      (t/is (= #{c d} (ctc/get-all-instance-roots objects [a b])))
      (t/is (= #{c d} (ctc/get-all-instance-roots objects [b a])))))

  (t/testing "a child of a shape with a root above does not search down"
    (let [[a b c d] (repeatedly 4 uuid/next)
          objects (make-tree [[a root-id root-attrs]
                              [b a]
                              [c b root-attrs]
                              [d b]])]
      (t/is (= #{a} (ctc/get-all-instance-roots objects [b d])))
      (t/is (= #{a} (ctc/get-all-instance-roots objects [d b])))))

  (t/testing "siblings without a root above are both searched down"
    (let [[a b c d e] (repeatedly 5 uuid/next)
          objects (make-tree [[a root-id]
                              [b a]
                              [c b root-attrs]
                              [d a]
                              [e d root-attrs]])]
      (t/is (= #{c e} (ctc/get-all-instance-roots objects [b d])))
      (t/is (= #{c e} (ctc/get-all-instance-roots objects [c e])))))

  (t/testing "a shape inside a root and a shape outside any root"
    (let [[a b c d] (repeatedly 4 uuid/next)
          objects (make-tree [[a root-id root-attrs]
                              [b a]
                              [c root-id]
                              [d c]])]
      (t/is (= #{a} (ctc/get-all-instance-roots objects [b d]))))))

(t/deftest get-all-instance-roots-cycles
  (t/testing "does not loop on circular children references"
    (let [[a b] (repeatedly 2 uuid/next)
          objects (objects-map (make-shape a :shapes [b])
                               (make-shape b :shapes [a]))]
      (t/is (= #{} (ctc/get-all-instance-roots objects [a]))))))

;; ---------------------------------------------------------------------------
;; set-shape-attrs-ignoring-touched
;; ---------------------------------------------------------------------------

(defn- set-one-by-one
  [shape operations]
  (reduce (fn [shape {:keys [attr val ignore-geometry]}]
            (ctc/set-shape-attr shape attr val :ignore-touched true :ignore-geometry ignore-geometry))
          shape
          operations))

(t/deftest set-shape-attrs-ignoring-touched-is-set-shape-attr-for-each
  (let [shape (make-shape (uuid/next))
        cases [[{:attr :x :val 50} {:attr :name :val "Moved"}]
               [{:attr :name :val "Renamed"} {:attr :x :val 50 :ignore-geometry true}]
               [{:attr :name :val "Same"} {:attr :name :val "Renamed twice"}]
               [{:attr :x :val 0.2}]
               [{:attr :opacity :val 0.5} {:attr :hidden :val nil}]]]
    (doseq [operations cases]
      (let [expected (set-one-by-one shape operations)
            actual   (ctc/set-shape-attrs-ignoring-touched shape operations)]
        (t/is (= expected actual) (str operations))
        (t/is (= (::ctc/touched (meta expected)) (::ctc/touched (meta actual)))
              (str "the touched mark of " operations))))))

;; ---------------------------------------------------------------------------
;; Placement rules: where shapes may go when moved or pasted
;; ---------------------------------------------------------------------------

(defn- placement-file
  "A board with a frame, a group and a rect inside; components :c1 and :c2,
   a copy of :c1; and two variant containers, :v01 with mains :vm1 and :vm2,
   :v02 with mains :vm3 and :vm4."
  []
  (-> (thf/sample-file :file)
      (tho/add-frame :board)
      (tho/add-frame :inner :parent-label :board)
      (tho/add-group :group :parent-label :board)
      (tho/add-rect :rect :parent-label :board)
      (tho/add-simple-component :c1 :main1 :main1-child)
      (tho/add-simple-component :c2 :main2 :main2-child)
      (thc/instantiate-component :c1 :copy1 :children-labels [:copy1-child])
      (thv/add-variant :v01 :vc1 :vm1 :vc2 :vm2)
      (thv/add-variant :v02 :vc3 :vm3 :vc4 :vm4)))

(defn- page-objects
  [file]
  (:objects (thf/current-page file)))

(defn- label
  [id]
  (if (= id uuid/zero) :root (thi/label id)))

(defn- place
  "The labels of the parent and the frame that the shapes `labels` go to
   when moved, or pasted with `pasting?`, into `target`."
  [file target labels & {:keys [pasting? libraries objects]}]
  (let [objects  (or objects (page-objects file))
        children (map #(ths/get-shape file %) labels)]
    (mapv label (ctc/find-valid-parent-and-frame-ids
                 (thi/id target) objects children pasting?
                 (or libraries {(:id file) file})))))

(defn- delete-component
  [file component-label]
  (assoc-in file [:data :components (thi/id component-label) :deleted] true))

(t/deftest placement-of-plain-shapes
  (let [file (placement-file)]
    (t/is (= [:board :board] (place file :board [:main1])))
    (t/testing "inside a group the frame is the group's frame"
      (t/is (= [:group :board] (place file :group [:rect]))))
    (t/testing "the three-argument arity moves, without libraries"
      (t/is (= [:inner :inner]
               (mapv label (ctc/find-valid-parent-and-frame-ids
                            (thi/id :inner) (page-objects file)
                            [(ths/get-shape file :rect)])))))))

(t/deftest placement-inside-a-copy
  (let [file (placement-file)]
    (t/testing "nothing goes into a copy or a shape inside it"
      (t/is (= [:root :root] (place file :copy1 [:rect])))
      (t/is (= [:root :root] (place file :copy1-child [:rect]))))
    (t/testing "a shape may stay in the copy it already is in"
      (t/is (= [:copy1 :copy1] (place file :copy1 [:copy1-child]))))
    (t/testing "but a pasted one is a new shape"
      (t/is (= [:root :root] (place file :copy1 [:copy1-child] :pasting? true))))))

(t/deftest placement-of-a-main
  (let [file (placement-file)]
    (t/testing "a main is not moved into another main, nor inside one"
      (t/is (= [:root :root] (place file :main2 [:main1])))
      (t/is (= [:root :root] (place file :main2-child [:main1]))))
    (t/testing "a plain shape may go into a main"
      (t/is (= [:main2 :main2] (place file :main2 [:rect]))))
    (t/testing "a pasted main becomes a copy, so it may go into a main"
      (t/is (= [:main2 :main2] (place file :main2 [:main1] :pasting? true))))
    (t/testing "unless its component is deleted: then it is pasted as a main"
      (let [libraries {(:id file) (delete-component file :c1)}]
        (t/is (= [:root :root] (place file :main2 [:main1] :pasting? true :libraries libraries)))))
    (t/testing "a cut main, no longer in the page, follows the same rule"
      (let [objects   (dissoc (page-objects file) (thi/id :main1) (thi/id :main1-child))
            libraries {(:id file) (delete-component file :c1)}]
        (t/is (= [:main2 :main2] (place file :main2 [:main1] :pasting? true :objects objects)))
        (t/is (= [:root :root] (place file :main2 [:main1] :pasting? true
                                      :objects objects :libraries libraries)))))))

(t/deftest placement-of-a-variant-container
  (let [file (placement-file)]
    (t/is (= [:board :board] (place file :board [:v01])))
    (t/testing "not inside another variant container"
      (t/is (= [:root :root] (place file :v02 [:v01]))))
    (t/testing "not inside a main, even pasted"
      (t/is (= [:root :root] (place file :main2 [:v01] :pasting? true))))))

(t/deftest placement-inside-a-variant-container
  (let [file (placement-file)]
    (t/testing "only mains go into a variant container"
      (t/is (= [:root :root] (place file :v01 [:rect])))
      (t/is (= [:v01 :v01] (place file :v01 [:main1]))))
    (t/testing "a pasted variant does not go inside a sibling variant"
      (t/is (= [:v01 :v01] (place file :vm2 [:vm1] :pasting? true))))
    (t/testing "but it may go inside a variant of another container"
      (t/is (= [:vm3 :vm3] (place file :vm3 [:vm1] :pasting? true))))))

(t/deftest placement-that-makes-a-component-loop
  (let [file (placement-file)]
    (t/testing "a copy does not go inside its own main"
      (t/is (= [:root :root] (place file :main1 [:copy1] :pasting? true)))
      (t/is (= [:main2 :main2] (place file :main2 [:copy1] :pasting? true))))
    (t/testing "a copy does not go inside the main of a component its main holds, though it swapped it"
      (let [file (-> file
                     (tho/add-nested-component :n1 :nmain1 :nmain1-child :n2 :nmain2 :nested-head)
                     (thc/instantiate-component :n2 :ncopy2 :children-labels [:ncopy2-head])
                     (thc/component-swap :ncopy2-head :c2 :ncopy2-swapped))]
        (t/is (= [:root :root] (place file :nmain1 [:ncopy2])))
        (t/is (= [:board :board] (place file :board [:ncopy2])))))
    (t/testing "a main does not go inside itself, even pasted"
      (t/is (= [:root :root] (place file :main1-child [:main1])))
      (t/is (= [:root :root] (place file :main1-child [:main1] :pasting? true))))
    (t/testing "a plain shape inside its own child is let through (`relocate-shapes` drops it)"
      (t/is (= [:inner :inner] (place file :inner [:board]))))))

(t/deftest placement-with-a-validation-cache
  (let [file     (placement-file)
        objects  (page-objects file)
        children [(ths/get-shape file :main1)]
        libs     {(:id file) file}
        cache    (ctc/parent-validation-cache objects children libs)]
    (t/is (= [:root :root]
             (mapv label (ctc/find-valid-parent-and-frame-ids
                          (thi/id :main2) objects children false libs cache))))
    (t/is (= [:board :board]
             (mapv label (ctc/find-valid-parent-and-frame-ids
                          (thi/id :board) objects children false libs cache))))))

(t/deftest valid-shape-for-component
  (let [file    (placement-file)
        objects (page-objects file)
        valid?  #(ctc/valid-shape-for-component? objects (ths/get-shape file %))]
    (t/is (valid? :rect))
    (t/is (valid? :board))
    (t/testing "a main can't be inside another main"
      (t/is (not (valid? :main1-child))))
    (t/testing "a main can't hold another main"
      (t/is (not (valid? :v01))))
    (t/testing "a main can't be inside a copy"
      (t/is (not (valid? :copy1-child))))))

(t/deftest first-valid-parent
  (let [file    (placement-file)
        objects (page-objects file)
        first-valid #(label (:id (ctc/get-first-valid-parent objects (thi/id %))))]
    (t/is (= :rect (first-valid :rect)))
    (t/is (= :vm1 (first-valid :vm1)))
    (t/testing "copies and variant containers are skipped"
      (t/is (= :root (first-valid :copy1-child)))
      (t/is (= :root (first-valid :v01))))))

;; ---------------------------------------------------------------------------
;; Heads, containers and instances
;; ---------------------------------------------------------------------------

(t/deftest head-shape-of-nothing-and-of-the-root
  (let [objects (page-objects (placement-file))]
    (t/is (nil? (ctc/get-head-shape objects nil)))
    (t/is (nil? (ctc/get-head-shape objects (get objects uuid/zero))))
    (t/is (= [] (ctc/get-child-heads objects (uuid/next))))))

(t/deftest children-in-instance-stop-at-a-nested-copy
  (let [file    (-> (thf/sample-file :file)
                    (tho/add-nested-component :c1 :main1 :main1-child
                                              :c2 :main2 :nested-head))
        objects (page-objects file)
        labels  #(set (map (comp label :id) (ctc/get-children-in-instance objects (thi/id %))))]
    (t/is (= #{:main1 :main1-child} (labels :main1)))
    (t/is (= #{:main2} (labels :main2)))
    (t/is (= 2 (count (ctc/get-children-in-instance objects (thi/id :main1)))))))

(t/deftest copy-parent-above-a-plain-parent
  ;; a rect in a plain group inside a copy: the copy is two levels up
  (let [copy-id  (uuid/next)
        group-id (uuid/next)
        copy     (make-shape copy-id :type :frame :component-id (uuid/next)
                             :component-file (uuid/next) :component-root true
                             :shape-ref (uuid/next) :shapes [group-id])
        group    (make-shape group-id :type :group :parent-id copy-id :shapes [])
        rect     (make-shape (uuid/next) :parent-id group-id)
        objects  (objects-map copy group rect)]
    (t/is (ctc/has-any-copy-parent? objects group))
    (t/is (ctc/has-any-copy-parent? objects rect))))

(t/deftest nesting-level-delta-of-a-move-between-copies
  ;; :copy2-root          #--> [Component :component2]
  ;;     :copy-nested     @--> [Component :component1]
  ;;         :copy-rect
  (let [file    (tho/add-nested-component-with-copy (thf/sample-file :file1)
                                                    :component1 :main1-root :main1-child
                                                    :component2 :main2-root :nested-head
                                                    :copy2-root
                                                    :copy2-root-params {:children-labels [:copy-nested :copy-rect]})
        objects (:objects (thf/current-page file))
        delta   #(ctc/get-nesting-level-delta objects
                                              (ths/get-shape file :copy-rect)
                                              (get objects %))]
    (t/is (= 0 (delta (thi/id :copy-nested))))
    (t/is (= 1 (delta (thi/id :copy2-root))))
    (t/is (= 2 (delta uuid/zero)))))

(t/deftest container-of-a-component
  (let [file      (placement-file)
        container (ctc/get-container (:data file) :component (thi/id :c1))]
    (t/is (ctc/component? container))
    (t/is (not (ctc/page? container)))
    (t/is (= (thi/id :main1) (:main-instance-id container)))))

(t/deftest swap-keep-attrs-keep-auto-sizing-of-a-layout
  (let [shape (make-shape (uuid/next)
                          :type :frame
                          :layout :flex
                          :layout-item-h-sizing :auto
                          :layout-item-v-sizing :auto
                          :layout-item-margin {:m1 10})
        fixed (assoc shape
                     :layout-item-h-sizing :fix
                     :layout-item-v-sizing :fix)]
    (t/is (= [:auto :auto nil]
             ((juxt :layout-item-h-sizing :layout-item-v-sizing :layout-item-margin)
              (ctc/remove-swap-keep-attrs shape))))
    (t/is (= [nil nil]
             ((juxt :layout-item-h-sizing :layout-item-v-sizing)
              (ctc/remove-swap-keep-attrs fixed))))
    (t/testing "auto sizing out of a layout is not kept"
      (t/is (= [nil nil]
               ((juxt :layout-item-h-sizing :layout-item-v-sizing)
                (ctc/remove-swap-keep-attrs (dissoc shape :layout))))))))

(t/deftest component-instance-with-default-options
  (let [file      (placement-file)
        component (ctkl/get-component (:data file) (thi/id :c1))
        [root shapes] (ctc/make-component-instance (thf/current-page file) component
                                                   (:data file) (gpt/point 0 0))]
    (t/is (= (thi/id :c1) (:component-id root)))
    (t/is (:component-root root))
    (t/is (not (ctk/main-instance? root)))
    (t/is (= 2 (count shapes)))
    (t/testing "each shape references its main"
      (t/is (= #{(thi/id :main1) (thi/id :main1-child)} (set (map :shape-ref shapes)))))))

(t/deftest a-new-copy-starts-clean
  ;; the main of component2 nests a copy of component1, synced from a remote
  ;; main and touched; a new copy of component2 has neither mark
  (let [file  (-> (thf/sample-file :file)
                  (tho/add-nested-component :c1 :main1 :main1-child
                                            :c2 :main2 :nested-head)
                  (ths/update-shape :nested-head :remote-synced true)
                  (ths/update-shape :nested-head :touched #{:fill-group})
                  (thc/instantiate-component :c2 :copy2 :children-labels [:copy-nested-head]))
        shape (ths/get-shape file :copy-nested-head)]
    (t/is (nil? (:touched shape)))
    (t/is (nil? (:remote-synced shape)))))

(t/deftest a-change-of-the-shapes-of-a-deleted-component-marks-it-modified
  (let [component {:id (uuid/next) :name "C" :deleted true :modified-at 1
                   :objects {uuid/zero {:id uuid/zero :name "Old"}}}
        changed   (assoc-in component [:objects uuid/zero :name] "New")]
    (t/is (= #{:objects} (ctk/diff-components component changed)))
    (t/is (= #{} (ctk/diff-components component component)))))


(defn- copy-shape
  "A shape of a copy: one with a ref to its main."
  [& {:as attrs}]
  (assoc (make-shape (uuid/next) attrs) :shape-ref (uuid/next)))

(defn- touched-by
  [shape attr val]
  (:touched (ctc/set-shape-attr shape attr val)))

(t/deftest float-noise-in-a-transform-touches-nothing
  (let [shape (copy-shape)
        noisy (-> (gmt/matrix)
                  (assoc :a 1.0000000001 :b 1e-10))]
    (t/is (nil? (touched-by shape :transform noisy)))
    (t/is (nil? (touched-by shape :transform-inverse noisy)))
    (t/is (= #{:geometry-group}
             (touched-by shape :transform (gmt/rotate-matrix 30))))))

(t/deftest float-noise-in-a-path-touches-nothing
  (let [content (fn [x]
                  (path/content [{:command :move-to :params {:x 0 :y 0}}
                                 {:command :line-to :params {:x x :y 10}}]))
        shape   (copy-shape :type :path :content (content 10))]
    (t/is (nil? (touched-by shape :content (content 10.01))))
    (t/is (= #{:geometry-group}
             (touched-by shape :content (content 30))))))
