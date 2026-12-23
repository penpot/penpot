;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.types.shape-smart-animate-test
  (:require
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes :as gsh]
   [app.common.math :as mth]
   [app.common.types.modifiers :as ctm]
   [app.common.types.shape :as cts]
   [app.common.types.shape.interactions :as ctsi]
   [app.common.types.shape.smart-animate :as ctsa]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(def orig-id (uuid/custom 1 1))
(def dest-id (uuid/custom 1 2))

(defn- make-shape
  [id name type params]
  (cts/setup-shape (merge {:id id :name name :type type
                           :x 0 :y 0 :width 100 :height 50}
                          params)))

(defn- add-children
  [objects parent-id & shapes]
  (reduce (fn [objects shape]
            (-> objects
                (assoc (:id shape) (assoc shape :parent-id parent-id))
                (update-in [parent-id :shapes] (fnil conj []) (:id shape))))
          objects
          shapes))

(defn- make-boards
  []
  {orig-id (make-shape orig-id "Start" :frame {:width 400 :height 400})
   dest-id (make-shape dest-id "End" :frame {:width 400 :height 400})})

(defn- id
  [n]
  (uuid/custom 2 n))

(defn- rotate-shape
  [shape angle]
  (gsh/transform-shape shape (ctm/rotation-modifiers shape (gsh/shape->center shape) angle)))

(defn- calc-frames
  ([objects] (calc-frames objects (gpt/point 0 0)))
  ([objects offset]
   (ctsa/calc-frames (assoc (ctsa/match-shapes objects orig-id dest-id)
                            :orig-objects objects
                            :dest-objects objects
                            :offset offset)
                     [0 0.5 1])))

(defn- same-points?
  [expected actual]
  (and (= (count expected) (count actual))
       (every? true? (map #(gpt/close? %1 %2) expected actual))))

(defn- apply-matrix
  [shape matrix]
  (mapv #(gpt/transform % matrix) (:points shape)))

(defn- unit-matrix?
  [matrix]
  (gmt/m-equal matrix (gmt/matrix) 0.001))

;; --- Matching

(t/deftest boards-match-even-when-their-names-differ
  (let [result (ctsa/match-shapes (make-boards) orig-id dest-id)]
    (t/is (= [{:orig orig-id :dest dest-id :parent nil}] (:pairs result)))
    (t/is (empty? (:leaving result)))
    (t/is (empty? (:entering result)))))

(t/deftest layers-match-by-name
  (let [objects (-> (make-boards)
                    (add-children orig-id (make-shape (id 1) "Card" :rect {}))
                    (add-children dest-id (make-shape (id 2) "Card" :rect {})))
        result  (ctsa/match-shapes objects orig-id dest-id)]
    (t/is (= {:orig (id 1) :dest (id 2) :parent 0}
             (second (:pairs result))))))

(t/deftest repeated-names-match-in-order
  (let [objects (-> (make-boards)
                    (add-children orig-id
                                  (make-shape (id 1) "Dot" :rect {})
                                  (make-shape (id 2) "Dot" :rect {}))
                    (add-children dest-id
                                  (make-shape (id 3) "Dot" :rect {})
                                  (make-shape (id 4) "Dot" :rect {})
                                  (make-shape (id 5) "Dot" :rect {})))
        result  (ctsa/match-shapes objects orig-id dest-id)]
    (t/is (= [[(id 1) (id 3)] [(id 2) (id 4)]]
             (map (juxt :orig :dest) (rest (:pairs result)))))
    (t/is (= [{:id (id 5) :parent 0}] (:entering result)))))

(t/deftest layers-of-different-type-do-not-match
  (let [objects (-> (make-boards)
                    (add-children orig-id (make-shape (id 1) "Card" :rect {}))
                    (add-children dest-id (make-shape (id 2) "Card" :circle {})))
        result  (ctsa/match-shapes objects orig-id dest-id)]
    (t/is (= 1 (count (:pairs result))))
    (t/is (= [{:id (id 1) :parent 0}] (:leaving result)))
    (t/is (= [{:id (id 2) :parent 0}] (:entering result)))))

(t/deftest children-of-unmatched-layers-are-not-listed
  (let [objects (-> (make-boards)
                    (add-children orig-id (make-shape (id 1) "Menu" :group {}))
                    (add-children (id 1) (make-shape (id 2) "Item" :rect {}))
                    (add-children dest-id (make-shape (id 3) "Item" :rect {})))
        result  (ctsa/match-shapes objects orig-id dest-id)]
    (t/is (= 1 (count (:pairs result))))
    (t/is (= [{:id (id 1) :parent 0}] (:leaving result)))
    (t/is (= [{:id (id 3) :parent 0}] (:entering result)))))

(t/deftest nested-layers-match-inside-their-parents
  (let [objects (-> (make-boards)
                    (add-children orig-id (make-shape (id 1) "Menu" :group {}))
                    (add-children (id 1) (make-shape (id 2) "Item" :rect {}))
                    (add-children dest-id (make-shape (id 3) "Menu" :group {}))
                    (add-children (id 3) (make-shape (id 4) "Item" :rect {})))
        result  (ctsa/match-shapes objects orig-id dest-id)]
    (t/is (= [{:orig (id 1) :dest (id 3) :parent 0}
              {:orig (id 2) :dest (id 4) :parent 1}]
             (rest (:pairs result))))))

(defn- make-menus
  "Two boards with a menu that has an item in different places."
  [item-1 item-2]
  (-> (make-boards)
      (add-children orig-id (make-shape (id 1) "Menu" :group {:x 0 :y 0}))
      (add-children (id 1) (make-shape (id 2) "Item" :rect item-1))
      (add-children dest-id (make-shape (id 3) "Menu" :group {:x 200 :y 0}))
      (add-children (id 3) (make-shape (id 4) "Item" :rect item-2))))

(defn- collapse
  [objects]
  (ctsa/collapse-pairs objects (ctsa/match-shapes objects orig-id dest-id)))

(t/deftest a-group-that-only-moves-is-one-piece
  (let [objects (make-menus {:x 10 :y 10} {:x 210 :y 10})
        pairs   (:pairs (collapse objects))]
    (t/is (= [orig-id (id 1)] (map :orig pairs)))
    (t/is (true? (:whole (second pairs))))))

(t/deftest a-group-with-a-layer-that-moves-is-not-one-piece
  (let [objects (make-menus {:x 10 :y 10} {:x 220 :y 10})
        match   (ctsa/match-shapes objects orig-id dest-id)]
    (t/is (= match (ctsa/collapse-pairs objects match)))))

(t/deftest a-group-with-a-layer-that-changes-is-not-one-piece
  (let [objects (make-menus {:x 10 :y 10} {:x 210 :y 10 :opacity 0.5})
        match   (ctsa/match-shapes objects orig-id dest-id)]
    (t/is (= match (ctsa/collapse-pairs objects match)))))

(t/deftest the-layers-after-one-piece-keep-their-parent
  (let [objects (-> (make-menus {:x 10 :y 10} {:x 210 :y 10})
                    (add-children orig-id (make-shape (id 5) "List" :group {:x 0 :y 60}))
                    (add-children (id 5) (make-shape (id 6) "Row" :rect {:x 0 :y 60}))
                    (add-children dest-id (make-shape (id 7) "List" :group {:x 200 :y 60}))
                    (add-children (id 7) (make-shape (id 8) "Row" :rect {:x 230 :y 60}))
                    (add-children (id 7) (make-shape (id 9) "New" :rect {:x 200 :y 90})))
        {:keys [pairs entering]} (collapse objects)
        get-parent (fn [layer] (:orig (nth pairs (:parent layer))))]
    (t/is (= [orig-id (id 1) (id 5) (id 6)] (map :orig pairs)))
    (t/is (= (id 5) (get-parent (last pairs))))
    (t/is (= (id 5) (get-parent (first entering))))))

(t/deftest hidden-layers-are-ignored
  (let [objects (-> (make-boards)
                    (add-children orig-id (make-shape (id 1) "Card" :rect {:hidden true}))
                    (add-children dest-id (make-shape (id 2) "Card" :rect {})))
        result  (ctsa/match-shapes objects orig-id dest-id)]
    (t/is (= 1 (count (:pairs result))))
    (t/is (empty? (:leaving result)))
    (t/is (= [{:id (id 2) :parent 0}] (:entering result)))))

;; --- Appearance

(t/deftest moving-a-layer-keeps-its-appearance
  (t/is (ctsa/same-appearance? (make-shape (id 1) "Card" :rect {})
                               (make-shape (id 2) "Card" :rect {:x 90 :width 300}))))

(t/deftest changing-the-fill-changes-the-appearance
  (t/is (not (ctsa/same-appearance?
              (make-shape (id 1) "Card" :rect {:fills [{:fill-color "#ff0000" :fill-opacity 1}]})
              (make-shape (id 2) "Card" :rect {:fills [{:fill-color "#0000ff" :fill-opacity 1}]})))))

(t/deftest the-opacity-does-not-change-the-appearance
  (t/is (ctsa/same-appearance? (make-shape (id 1) "Card" :rect {:opacity 1})
                               (make-shape (id 2) "Card" :rect {:opacity 0.2}))))

(t/deftest resizing-round-corners-changes-the-appearance
  (let [radius {:r1 8 :r2 8 :r3 8 :r4 8}]
    (t/is (ctsa/same-appearance?
           (make-shape (id 1) "Card" :rect radius)
           (make-shape (id 2) "Card" :rect (assoc radius :x 90))))
    (t/is (not (ctsa/same-appearance?
                (make-shape (id 1) "Card" :rect radius)
                (make-shape (id 2) "Card" :rect (assoc radius :width 300)))))))

(t/deftest smart-animate-usage-is-detected
  (let [shape       (make-shape (id 1) "Button" :rect {})
        interaction (ctsi/set-animation-type ctsi/default-interaction :smart-animate)]
    (t/is (not (ctsa/uses-smart-animate? {(id 1) shape})))
    (t/is (ctsa/uses-smart-animate? {(id 1) (assoc shape :interactions [interaction])}))))

;; --- Movement

(t/deftest a-layer-starts-and-ends-in-its-own-place
  (let [orig    (make-shape (id 1) "Card" :rect {:x 10 :y 20})
        dest    (make-shape (id 2) "Card" :rect {:x 210 :y 120 :width 200 :height 150})
        objects (-> (make-boards) (add-children orig-id orig) (add-children dest-id dest))
        layer   (second (:pairs (calc-frames objects)))]
    (t/is (unit-matrix? (first (:orig layer))))
    (t/is (unit-matrix? (last (:dest layer))))
    (t/is (same-points? (:points orig) (apply-matrix dest (first (:dest layer)))))
    (t/is (same-points? (:points dest) (apply-matrix orig (last (:orig layer)))))))

(t/deftest both-layers-of-a-pair-share-the-place-halfway
  (let [orig    (make-shape (id 1) "Card" :rect {:x 0 :y 0 :width 100 :height 50})
        dest    (make-shape (id 2) "Card" :rect {:x 200 :y 100 :width 200 :height 150})
        objects (-> (make-boards) (add-children orig-id orig) (add-children dest-id dest))
        layer   (second (:pairs (calc-frames objects)))
        halfway [(gpt/point 100 50) (gpt/point 250 50)
                 (gpt/point 250 150) (gpt/point 100 150)]]
    (t/is (same-points? halfway (apply-matrix orig (nth (:orig layer) 1))))
    (t/is (same-points? halfway (apply-matrix dest (nth (:dest layer) 1))))))

(t/deftest a-rotated-layer-keeps-its-size-halfway
  (let [orig    (make-shape (id 1) "Card" :rect {:x 100 :y 100})
        dest    (rotate-shape (make-shape (id 2) "Card" :rect {:x 100 :y 100}) 90)
        objects (-> (make-boards) (add-children orig-id orig) (add-children dest-id dest))
        layer   (second (:pairs (calc-frames objects)))
        [p1 p2 p3] (apply-matrix orig (nth (:orig layer) 1))]
    (t/is (mth/close? 100 (gpt/distance p1 p2)))
    (t/is (mth/close? 50 (gpt/distance p2 p3)))
    (t/is (same-points? (:points dest) (apply-matrix orig (last (:orig layer)))))))

(t/deftest rotation-takes-the-shortest-way
  (let [base    (make-shape (id 1) "Card" :rect {:x 100 :y 100})
        orig    (rotate-shape base 350)
        dest    (rotate-shape (assoc base :id (id 2)) 10)
        objects (-> (make-boards) (add-children orig-id orig) (add-children dest-id dest))
        layer   (second (:pairs (calc-frames objects)))]
    (t/is (same-points? (:points base) (apply-matrix orig (nth (:orig layer) 1))))))

(t/deftest a-nested-layer-discounts-the-movement-of-its-parent
  (let [menu-1  (make-shape (id 1) "Menu" :group {:x 0 :y 0 :width 100 :height 100})
        item-1  (make-shape (id 2) "Item" :rect {:x 10 :y 10 :width 20 :height 20})
        menu-2  (make-shape (id 3) "Menu" :group {:x 100 :y 0 :width 200 :height 100})
        item-2  (make-shape (id 4) "Item" :rect {:x 150 :y 30 :width 20 :height 20})
        objects (-> (make-boards)
                    (add-children orig-id menu-1)
                    (add-children (id 1) item-1)
                    (add-children dest-id menu-2)
                    (add-children (id 3) item-2))
        [_ menu item] (:pairs (calc-frames objects))
        global  (gmt/multiply (nth (:dest menu) 1) (nth (:dest item) 1))]
    (t/is (same-points? [(gpt/point 80 20) (gpt/point 100 20)
                         (gpt/point 100 40) (gpt/point 80 40)]
                        (apply-matrix item-2 global)))))

(t/deftest a-layer-inside-one-that-rotates-describes-an-arc
  (let [center  (gpt/point 150 150)
        turn    (fn [shape]
                  (gsh/transform-shape shape (ctm/rotation-modifiers shape center 90)))
        wheel   (make-shape (id 1) "Wheel" :frame {:x 100 :y 100 :width 100 :height 100})
        name-1  (make-shape (id 2) "Name" :rect {:x 100 :y 140 :width 20 :height 20})
        objects (-> (make-boards)
                    (add-children orig-id wheel)
                    (add-children (id 1) name-1)
                    (add-children dest-id (turn (assoc wheel :id (id 3))))
                    (add-children (id 3) (turn (assoc name-1 :id (id 4)))))
        [_ parent child] (:pairs (calc-frames objects))
        global  (gmt/multiply (nth (:orig parent) 1) (nth (:orig child) 1))]
    (t/is (unit-matrix? (nth (:orig child) 1)))
    (t/is (mth/close? 40 (gpt/distance center (gpt/transform (gpt/point 110 150) global))))))

(t/deftest the-offset-places-the-origin-viewport
  (let [orig    (make-shape (id 1) "Card" :rect {:x 0 :y 0})
        dest    (make-shape (id 2) "Card" :rect {:x 0 :y 0})
        objects (-> (make-boards) (add-children orig-id orig) (add-children dest-id dest))
        ;; Both boards move by the offset, so the layer has nothing left to move
        [board layer] (:pairs (calc-frames objects (gpt/point 30 0)))]
    (t/is (gmt/m-equal (gmt/translate-matrix (gpt/point 30 0)) (first (:dest board)) 0.001))
    (t/is (gmt/m-equal (gmt/translate-matrix (gpt/point -30 0)) (last (:orig board)) 0.001))
    (t/is (every? unit-matrix? (:dest layer)))))

(t/deftest a-line-matches-another-line
  (let [orig    (make-shape (id 1) "Line" :rect {:width 100 :height 0})
        dest    (make-shape (id 2) "Line" :rect {:y 40 :width 200 :height 0})
        orig    (assoc-in orig [:selrect :height] 0)
        dest    (assoc-in dest [:selrect :height] 0)
        objects (-> (make-boards) (add-children orig-id orig) (add-children dest-id dest))
        layer   (second (:pairs (calc-frames objects)))]
    (t/is (gpt/close? (gpt/point 200 40)
                      (gpt/transform (gpt/point 100 0) (last (:orig layer)))))))

(t/deftest a-line-does-not-match-a-layer-with-height
  (let [orig    (assoc-in (make-shape (id 1) "Line" :rect {}) [:selrect :height] 0)
        dest    (make-shape (id 2) "Line" :rect {})
        objects (-> (make-boards) (add-children orig-id orig) (add-children dest-id dest))
        result  (ctsa/match-shapes objects orig-id dest-id)]
    (t/is (= [{:id (id 1) :parent 0}] (:leaving result)))
    (t/is (= [{:id (id 2) :parent 0}] (:entering result)))))

(defn- make-text
  [id font-size params]
  (make-shape id "Title" :text
              (merge {:content {:type "root"
                                :children [{:type "paragraph-set"
                                            :children [{:type "paragraph"
                                                        :children [{:text "Look"
                                                                    :font-size font-size}]}]}]}}
                     params)))

(t/deftest a-text-is-not-stretched-when-its-box-changes
  (let [orig    (make-text (id 1) "20" {:x 0 :y 0 :width 100 :height 20})
        dest    (make-text (id 2) "20" {:x 50 :y 60 :width 300 :height 20})
        objects (-> (make-boards) (add-children orig-id orig) (add-children dest-id dest))
        layer   (second (:pairs (calc-frames objects)))]
    (t/is (gmt/m-equal (gmt/translate-matrix (gpt/point 50 60)) (last (:orig layer)) 0.001))
    (t/is (gmt/m-equal (gmt/translate-matrix (gpt/point -50 -60)) (first (:dest layer)) 0.001))))

(t/deftest a-text-scales-with-its-font-size
  (let [orig    (make-text (id 1) "20" {:x 0 :y 0 :width 100 :height 20})
        dest    (make-text (id 2) "40" {:x 0 :y 0 :width 200 :height 40})
        objects (-> (make-boards) (add-children orig-id orig) (add-children dest-id dest))
        layer   (second (:pairs (calc-frames objects)))]
    (t/is (gmt/m-equal (gmt/scale-matrix (gpt/point 2 2)) (last (:orig layer)) 0.001))))

(defn- with-lines
  [shape lines]
  (assoc shape :position-data (mapv (fn [y] {:x 0 :y y}) lines)))

(t/deftest bigger-letters-have-the-same-appearance
  (let [orig (with-lines (make-text (id 1) "20" {}) [20])
        dest (with-lines (make-text (id 2) "40" {}) [40])]
    (t/is (true? (ctsa/same-appearance? orig dest)))))

(t/deftest bigger-letters-in-other-lines-change-the-appearance
  (let [orig (with-lines (make-text (id 1) "20" {}) [20])
        dest (with-lines (make-text (id 2) "40" {}) [40 80])]
    (t/is (false? (ctsa/same-appearance? orig dest)))))

(t/deftest a-group-with-bigger-letters-is-not-one-piece
  (let [text    (fn [n size] (with-lines (make-text (id n) size {:x 10 :y 10}) [20]))
        objects (-> (make-boards)
                    (add-children orig-id (make-shape (id 1) "Menu" :group {:x 0 :y 0}))
                    (add-children (id 1) (text 2 "20"))
                    (add-children dest-id (make-shape (id 3) "Menu" :group {:x 0 :y 0}))
                    (add-children (id 3) (text 4 "40")))
        match   (ctsa/match-shapes objects orig-id dest-id)]
    (t/is (= match (ctsa/collapse-pairs objects match)))))

(t/deftest an-entering-layer-is-not-deformed-by-its-parent
  (let [menu-1  (make-shape (id 1) "Menu" :group {:x 0 :y 0 :width 100 :height 100})
        menu-2  (make-shape (id 2) "Menu" :group {:x 0 :y 0 :width 200 :height 100})
        badge   (make-shape (id 3) "Badge" :rect {:x 90 :y 40 :width 20 :height 20})
        objects (-> (make-boards)
                    (add-children orig-id menu-1)
                    (add-children dest-id menu-2)
                    (add-children (id 2) badge))
        frames  (calc-frames objects)
        global  (gmt/multiply (first (:dest (second (:pairs frames))))
                              (first (first (:entering frames))))]
    (t/is (same-points? [(gpt/point 40 40) (gpt/point 60 40)
                         (gpt/point 60 60) (gpt/point 40 60)]
                        (apply-matrix badge global)))))

(t/deftest layers-without-pair-in-the-board-stay-in-their-place
  (let [old     (make-shape (id 1) "Old" :rect {:x 10 :y 10})
        new     (make-shape (id 2) "New" :rect {:x 60 :y 60})
        objects (-> (make-boards) (add-children orig-id old) (add-children dest-id new))
        ;; As if the page of the origin was scrolled
        {:keys [pairs leaving entering]} (calc-frames objects (gpt/point 0 -500))
        board   (first pairs)
        global  (fn [side layer index]
                  (gmt/multiply (nth (get board side) index) (nth layer index)))]
    (doseq [index [0 1 2]]
      (t/is (unit-matrix? (global :orig (first leaving) index)))
      (t/is (unit-matrix? (global :dest (first entering) index))))))

(t/deftest an-entering-layer-goes-with-a-parent-that-only-moves
  (let [menu-1  (make-shape (id 1) "Menu" :group {:x 0})
        menu-2  (make-shape (id 2) "Menu" :group {:x 80})
        objects (-> (make-boards)
                    (add-children orig-id menu-1)
                    (add-children dest-id menu-2)
                    (add-children (id 2) (make-shape (id 3) "Badge" :rect {})))]
    (t/is (every? unit-matrix? (first (:entering (calc-frames objects)))))))

;; --- Scroll

(defn- calc-scroll
  ([scroll] (calc-scroll scroll {}))
  ([scroll options]
   (ctsa/calc-scroll-progress
    (merge {:scroll-start :top :scroll-distance 400 :scroll-pin true}
           (select-keys options [:scroll-start :scroll-pin]))
    {:scroll scroll
     :viewport-height 800
     :board-top 1000
     :zoom (:zoom options 1)})))

(t/deftest nothing-moves-before-the-board-gets-to-the-top
  (t/is (= {:progress 0 :pin-offset 0} (calc-scroll 0)))
  (t/is (= {:progress 0 :pin-offset 0} (calc-scroll 1000))))

(t/deftest the-pinned-board-follows-the-scroll-while-it-moves
  (let [{:keys [progress pin-offset]} (calc-scroll 1200)]
    (t/is (mth/close? 0.5 progress))
    (t/is (mth/close? 200 pin-offset))))

(t/deftest the-board-stays-at-the-end-after-the-distance
  (t/is (= {:progress 1 :pin-offset 400} (calc-scroll 5000))))

(t/deftest without-pin-the-board-goes-away-with-the-page
  (t/is (= 0 (:pin-offset (calc-scroll 1200 {:scroll-pin false})))))

(t/deftest the-scroll-can-count-from-the-bottom-of-the-window
  (t/is (= 0 (:progress (calc-scroll 200 {:scroll-start :enter}))))
  (let [{:keys [progress pin-offset]} (calc-scroll 400 {:scroll-start :enter})]
    (t/is (mth/close? 0.5 progress))
    (t/is (= 0 pin-offset))))

(t/deftest the-distance-is-measured-in-the-design-and-not-in-the-screen
  (let [{:keys [progress pin-offset]} (calc-scroll 1100 {:zoom 0.5})]
    (t/is (mth/close? 0.5 progress))
    (t/is (mth/close? 200 pin-offset)))
  (t/is (mth/close? 0.25 (:progress (calc-scroll 1200 {:zoom 2})))))
