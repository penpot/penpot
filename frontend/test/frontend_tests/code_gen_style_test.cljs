;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.code-gen-style-test
  "Regression tests for the inspect code-generation (HTML/CSS export).

  Each test guards against a concrete bug found in the CSS/HTML generation
  of layout children and text shapes."
  (:require
   ["react-dom/server" :as rds]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.uuid :as uuid]
   [app.main.ui.shapes.text.html-text :as html-text]
   [app.main.ui.shapes.text.styles :as sts]
   [app.util.code-gen.common :as cgc]
   [app.util.code-gen.markup-html :as html]
   [app.util.code-gen.style-css :as css]
   [app.util.color :as uc]
   [cljs.test :refer [deftest is testing] :include-macros true]
   [cuerdas.core :as str]
   [rumext.v2 :as mf]))

;; --- Builders ------------------------------------------------------------

(defn- pts
  "Rectangular point ring matching a x/y/w/h box."
  [x y w h]
  [(gpt/point x y)
   (gpt/point (+ x w) y)
   (gpt/point (+ x w) (+ y h))
   (gpt/point x (+ y h))])

(defn- frame
  [id & {:as extra}]
  (merge {:id id :name "Board" :type :frame
          :parent-id uuid/zero :frame-id uuid/zero
          :selrect (grc/make-rect 0 0 200 200)
          :points (pts 0 0 200 200)}
         extra))

(defn- grid-frame
  "A grid board with a single auto cell that holds `child-id`."
  [id child-id & {:as extra}]
  (let [cell-id (uuid/next)]
    (merge (frame id)
           {:name "Grid"
            :layout :grid
            :layout-grid-rows [{:type :flex :value 1}]
            :layout-grid-columns [{:type :flex :value 1}]
            :layout-grid-cells {cell-id {:id cell-id :row 1 :column 1
                                         :row-span 1 :column-span 1
                                         :position :auto
                                         :align-self :auto :justify-self :auto
                                         :shapes [child-id]}}}
           extra)))

(defn- child
  [id parent-id & {:as extra}]
  (merge {:id id :name "Child" :type :rect :parent-id parent-id
          :selrect (grc/make-rect 0 0 50 50)
          :points (pts 0 0 50 50)
          :transform (gmt/matrix)}
         extra))

(defn- objects [& shapes]
  (into {} (map (juxt :id identity)) shapes))

(def ^:private sample-margin
  {:m1 10 :m2 20 :m3 30 :m4 40})

;; --- Margins on layout children -----------------------------------------

(deftest grid-child-margins-use-logical-longhand
  (testing "margins of grid children map to logical longhand properties"
    (let [pid (uuid/next)
          cid (uuid/next)
          c   (child cid pid
                     :layout-item-margin sample-margin
                     :layout-item-margin-type :multiple)
          objs (objects (grid-frame pid cid) c)]
      (is (= "10px" (css/get-css-value objs c :margin-block-start)))
      (is (= "20px" (css/get-css-value objs c :margin-inline-end)))
      (is (= "30px" (css/get-css-value objs c :margin-block-end)))
      (is (= "40px" (css/get-css-value objs c :margin-inline-start))))))

(deftest grid-child-css-has-no-redundant-margin-shorthand
  (testing "the generated rule emits logical longhand margins, not a shorthand"
    (let [pid (uuid/next)
          cid (uuid/next)
          c   (child cid pid
                     :layout-item-margin sample-margin
                     :layout-item-margin-type :multiple)
          out (css/get-shape-css-selector (objects (grid-frame pid cid) c) c)]
      (is (str/includes? out "margin-block-start: 10px;"))
      (is (not (re-find #"margin:" out))
          "must not emit the `margin` shorthand alongside the longhand props"))))

(deftest wrapped-layout-child-margin-only-on-wrapper
  (testing "a rotated (wrapped) child keeps margins on the wrapper, not the inner element"
    (let [pid (uuid/next)
          cid (uuid/next)
          c   (child cid pid
                     :layout-item-margin {:m1 10 :m2 0 :m3 0 :m4 0}
                     :layout-item-margin-type :multiple
                     :transform (gmt/rotate-matrix 30))
          out (css/get-shape-css-selector (objects (grid-frame pid cid) c) c)
          ;; the inner element is the only rule carrying the transform matrix
          inner (->> (str/split out "}")
                     (filter #(str/includes? % "transform:"))
                     (first))]
      (is (str/includes? out "-wrapper {"))
      (is (str/includes? out "margin-block-start: 10px;")
          "margin is emitted (on the wrapper)")
      (is (some? inner))
      (is (not (str/includes? inner "margin"))
          "the inner transformed element must not double the margin"))))

(deftest absolute-positioned-child-has-no-margin
  (testing "absolutely positioned layout children drop their margin"
    (let [pid (uuid/next)
          cid (uuid/next)
          c   (child cid pid
                     :layout-item-margin sample-margin
                     :layout-item-margin-type :multiple
                     :layout-item-absolute true)
          objs (objects (grid-frame pid cid) c)]
      (is (nil? (css/get-css-value objs c :margin)))
      (is (nil? (css/get-css-value objs c :margin-block-start))))))

;; --- Grid fill sizing ----------------------------------------------------

(deftest grid-fill-child-stretches-instead-of-fixed-size
  (testing "fill-sized grid children rely on stretch instead of width/height: 100%"
    (let [pid (uuid/next)
          cid (uuid/next)
          c   (child cid pid
                     :layout-item-h-sizing :fill
                     :layout-item-v-sizing :fill)
          objs (objects (grid-frame pid cid) c)]
      (is (nil? (css/get-css-value objs c :width))
          "no explicit width: 100% that would overflow the cell with a margin")
      (is (nil? (css/get-css-value objs c :height)))
      (is (= "stretch" (css/get-css-value objs c :justify-self)))
      (is (= "stretch" (css/get-css-value objs c :align-self))))))

;; --- Absolute positioning vs parent border -------------------------------

(deftest absolute-position-discounts-parent-border
  (testing "absolute coords are measured from the padding box, so the parent border is discounted"
    (let [pid    (uuid/next)
          cid    (uuid/next)
          parent (frame pid :strokes [{:stroke-width 80
                                       :stroke-style :solid
                                       :stroke-color "#000000"
                                       :stroke-alignment :inner}])
          c      (child cid pid
                        :selrect (grc/make-rect 100 100 50 50)
                        :points (pts 100 100 50 50))
          objs   (objects parent c)]
      ;; left/top = 100 (shape) - 0 (parent) - 80 (border) = 20
      (is (= "20px" (css/get-css-value objs c :left)))
      (is (= "20px" (css/get-css-value objs c :top))))))

(deftest absolute-position-without-border-is-unchanged
  (testing "without a parent border the absolute coords are the raw offset"
    (let [pid  (uuid/next)
          cid  (uuid/next)
          c    (child cid pid
                      :selrect (grc/make-rect 100 100 50 50)
                      :points (pts 100 100 50 50))
          objs (objects (frame pid) c)]
      (is (= "100px" (css/get-css-value objs c :left)))
      (is (= "100px" (css/get-css-value objs c :top))))))

;; --- Text node markup ----------------------------------------------------

(def ^:private text-content
  {:type "root"
   :children [{:type "paragraph-set"
               :children [{:type "paragraph"
                           :children [{:text "Hello"
                                       :fills [{:fill-color "#000000" :fill-opacity 1}]}]}]}]})

(deftest text-markup-emits-node-id-classes
  (testing "generated text markup carries the $id classes the CSS rules target"
    (let [tid  (uuid/next)
          text {:id tid :name "Text" :type :text
                :parent-id uuid/zero :frame-id uuid/zero
                :selrect (grc/make-rect 0 0 100 20)
                :points (pts 0 0 100 20)
                :grow-type :fixed
                :content text-content}
          markup (html/generate-markup (objects text) [text])]
      (is (string? markup))
      (is (str/includes? markup "root-0")
          "the text nodes must expose their $id as a class for the CSS to apply")
      (is (str/includes? markup "root-0-paragraph-set-0-paragraph-0")))))

;; --- Text lists ----------------------------------------------------------

(defn- list-paragraph
  [text list-style-type]
  (cond-> {:type "paragraph"
           :children [{:text text
                       :font-size "20"
                       :fills [{:fill-color "#ff0000" :fill-opacity 1}]}]}
    (some? list-style-type)
    (assoc :list-style-type list-style-type)))

(defn- text-shape-with
  [paragraphs]
  {:id (uuid/next) :name "Text" :type :text
   :parent-id uuid/zero :frame-id uuid/zero
   :selrect (grc/make-rect 0 0 100 20)
   :points (pts 0 0 100 20)
   :grow-type :fixed
   :content {:type "root"
             :children [{:type "paragraph-set" :children paragraphs}]}})

(defn- block-tags
  "The p/ul/li tags of `markup`, in order."
  [markup]
  (->> (re-seq #"<(/?)(p|ul|li)[ >]" markup)
       (map (fn [[_ close tag]] (str close tag)))))

(deftest text-markup-groups-list-paragraphs-into-lists
  (let [text   (text-shape-with [(list-paragraph "a" nil)
                                 (list-paragraph "b" "disc")
                                 (list-paragraph "c" "disc")
                                 (list-paragraph "d" "none")
                                 (list-paragraph "e" "disc")])
        markup (html/generate-markup (objects text) [text])]
    (is (= ["p" "/p" "ul" "li" "/li" "li" "/li" "/ul" "p" "/p" "ul" "li" "/li" "/ul"]
           (block-tags markup)))
    (testing "list items keep the paragraph class and direction"
      (is (str/includes? markup "<li dir=\"auto\" class=\"root-0-paragraph-set-0-paragraph-1\">")))))

(deftest text-markup-without-lists-has-no-list-tags
  (let [text   (text-shape-with [(list-paragraph "a" nil) (list-paragraph "b" "none")])
        markup (html/generate-markup (objects text) [text])]
    (is (= ["p" "/p" "p" "/p"] (block-tags markup)))))

(deftest text-css-styles-list-items
  (let [text (text-shape-with [(list-paragraph "a" nil)
                               (list-paragraph "b" "disc")])
        css  (css/generate-text-css text)]
    (testing "the list item rule sets the list style"
      (is (re-find #"(?s)\.root-0-paragraph-set-0-paragraph-1 \{[^}]*list-style-type: disc;" css))
      (is (not (re-find #"(?s)\.root-0-paragraph-set-0-paragraph-0 \{[^}]*list-style-type" css))))
    (testing "the marker gets the first span's size and color"
      (is (re-find #"(?s)\.root-0-paragraph-set-0-paragraph-1::marker \{[^}]*font-size: 20px;[^}]*color: rgba\(255, 0, 0, 1\);" css)))
    (testing "the list drops the browser's spacing"
      (is (= 1 (count (re-seq #" ul \{" css))))
      (is (re-find #"(?s) ul \{\s*margin: 0;\s*padding: 0;\s*\}" css)))))

(deftest text-css-without-lists-has-no-list-rules
  (let [css (css/generate-text-css (text-shape-with [(list-paragraph "a" nil)]))]
    (is (not (str/includes? css "list-style")))
    (is (not (str/includes? css " ul {")))
    (is (not (str/includes? css "::marker")))))

(deftest rendered-text-keeps-paragraphs-for-lists
  (testing "outside code mode list paragraphs still render as <p>"
    (let [text   (text-shape-with [(list-paragraph "b" "disc")])
          markup (rds/renderToStaticMarkup
                  (mf/element html-text/text-shape* #js {:shape text :grow-type :fixed}))]
      (is (= ["p" "/p"] (block-tags markup))))))

(defn- marker-rule
  "The ::marker rule generated for a single list item made of `span`."
  [span]
  (let [css (css/generate-text-css
             (text-shape-with [{:type "paragraph"
                                :list-style-type "disc"
                                :children [span]}]))]
    (re-find #"(?s)::marker \{[^}]*\}" css)))

(deftest text-css-colors-the-marker-like-its-text
  (testing "a half-opaque fill keeps its opacity"
    (is (str/includes? (marker-rule {:text "a" :font-size "20"
                                     :fills [{:fill-color "#ff0000" :fill-opacity 0.5}]})
                       "color: rgba(255, 0, 0, 0.5);")))
  (testing "a gradient fill uses its first stop"
    (is (str/includes? (marker-rule {:text "a" :font-size "20"
                                     :fills [{:fill-color-gradient
                                              {:type :linear
                                               :start-x 0 :start-y 0 :end-x 1 :end-y 1 :width 1
                                               :stops [{:color "#00ff00" :opacity 0.8 :offset 0}
                                                       {:color "#0000ff" :opacity 1 :offset 1}]}}]})
                       "color: rgba(0, 255, 0, 0.8);")))
  (testing "a legacy span keeps its color on the node"
    (is (str/includes? (marker-rule {:text "a" :font-size "20"
                                     :fill-color "#0000ff" :fill-opacity 1})
                       "color: rgba(0, 0, 255, 1);")))
  (testing "a span without a font size falls back to the default"
    (is (str/includes? (marker-rule {:text "a"
                                     :fills [{:fill-color "#ff0000" :fill-opacity 1}]})
                       "font-size: 14px;"))))

(deftest text-markup-keeps-the-direction-of-list-items
  (let [text   (text-shape-with [(assoc (list-paragraph "a" "disc") :text-direction "rtl")])
        markup (html/generate-markup (objects text) [text])]
    (is (str/includes? markup "<li dir=\"rtl\""))))


;; --- Minimum and maximum sizes -------------------------------------------

(deftest layout-child-board-keeps-conflicting-min-and-max-sizes
  (testing "a board sized by its content keeps both its limits, the canvas then
            gives the minimum precedence as CSS does"
    (let [pid (uuid/next)
          cid (uuid/next)
          c   (frame cid
                     :parent-id pid
                     :frame-id pid
                     :layout :flex
                     :layout-item-h-sizing :auto
                     :layout-item-v-sizing :auto
                     :layout-item-min-w 200
                     :layout-item-max-w 60
                     :layout-item-min-h 80
                     :layout-item-max-h 30)
          objs (objects (frame pid :layout :flex :shapes [cid]) c)]
      (is (= "200px" (css/get-css-value objs c :min-width)))
      (is (= "60px" (css/get-css-value objs c :max-width)))
      (is (= "80px" (css/get-css-value objs c :min-height)))
      (is (= "30px" (css/get-css-value objs c :max-height))))))

;; --- Gradient fills -----------------------------------------------------

(def ^:private red-to-blue
  [{:color "#ff0000" :opacity 1 :offset 0}
   {:color "#0000ff" :opacity 1 :offset 1}])

(defn- linear-gradient
  [[start-x start-y] [end-x end-y] stops]
  {:type :linear :width 1
   :start-x start-x :start-y start-y
   :end-x end-x :end-y end-y
   :stops stops})

(defn- gradient-background
  "The CSS background of a `width` x `height` rect filled with a linear
  gradient from `start` to `end` (points relative to the shape box)."
  ([size start end]
   (gradient-background size start end red-to-blue))
  ([[width height] start end stops]
   (let [pid   (uuid/next)
         cid   (uuid/next)
         shape (child cid pid
                      :selrect (grc/make-rect 0 0 width height)
                      :points (pts 0 0 width height)
                      :fills [{:fill-color-gradient
                               (linear-gradient start end stops)}])]
     (css/get-css-value (objects (frame pid) shape) shape :background))))

(deftest gradient-css-keeps-the-angle-of-the-gradient
  (testing "a top to bottom gradient"
    (is (= "linear-gradient(180deg, rgba(255, 0, 0, 1) 0%,rgba(0, 0, 255, 1) 100%)"
           (gradient-background [200 100] [0.5 0] [0.5 1]))))
  (testing "a left to right gradient"
    (is (= "linear-gradient(90deg, rgba(255, 0, 0, 1) 0%,rgba(0, 0, 255, 1) 100%)"
           (gradient-background [100 100] [0 0.5] [1 0.5]))))
  (testing "a corner to corner gradient takes the proportion of the shape"
    (is (= "linear-gradient(116.57deg, rgba(255, 0, 0, 1) 0%,rgba(0, 0, 255, 1) 100%)"
           (gradient-background [200 100] [0 0] [1 1])))))

(deftest gradient-css-places-the-stops-between-the-gradient-points
  (is (= "linear-gradient(90deg, rgba(255, 0, 0, 1) 25%,rgba(0, 0, 255, 1) 75%)"
         (gradient-background [100 100] [0.25 0.5] [0.75 0.5]))))

(deftest gradient-css-sorts-the-stops
  (is (= "linear-gradient(90deg, rgba(255, 0, 0, 1) 0%,rgba(0, 0, 255, 1) 100%)"
         (gradient-background [100 100] [0 0.5] [1 0.5] (reverse red-to-blue)))))

(deftest gradient-css-without-points-goes-top-to-bottom
  (is (= "linear-gradient(180deg, rgba(255, 0, 0, 1) 0%,rgba(0, 0, 255, 1) 100%)"
         (uc/gradient->css {:type :linear :stops red-to-blue}
                           {:width 200 :height 100}))))

(deftest text-gradient-takes-the-proportion-of-the-text
  (let [shape {:type :text
               :selrect (grc/make-rect 0 0 200 100)}
        node  {:fills [{:fill-color-gradient
                        (linear-gradient [0 0] [1 1] red-to-blue)}]}
        style (sts/generate-text-styles shape node)]
    (is (= "linear-gradient(116.57deg, rgba(255, 0, 0, 1) 0%,rgba(0, 0, 255, 1) 100%)"
           (.-background style)))))

;; --- Radial gradient fills ----------------------------------------------

(defn- radial-gradient
  "A radial gradient centered on `center`, with one radius from `center` to
  `end` and the other one `width` times as long (relative to the box)."
  [[start-x start-y] [end-x end-y] width]
  {:type :radial :width width
   :start-x start-x :start-y start-y
   :end-x end-x :end-y end-y
   :stops red-to-blue})

(defn- radial-background
  "The CSS background of a `width` x `height` rect filled with `gradient`."
  [[width height] gradient]
  (let [pid   (uuid/next)
        cid   (uuid/next)
        shape (child cid pid
                     :selrect (grc/make-rect 0 0 width height)
                     :points (pts 0 0 width height)
                     :fills [{:fill-color-gradient gradient}])]
    (css/get-css-value (objects (frame pid) shape) shape :background)))

(deftest radial-gradient-css-fills-the-shape-by-default
  (is (= "radial-gradient(ellipse 50% 50% at 50% 50%, rgba(255, 0, 0, 1) 0%,rgba(0, 0, 255, 1) 100%)"
         (radial-background [200 100] (radial-gradient [0.5 0.5] [0.5 1] 1)))))

(deftest radial-gradient-css-keeps-the-center-and-the-size
  (is (= "radial-gradient(ellipse 12.5% 25% at 25% 25%, rgba(255, 0, 0, 1) 0%,rgba(0, 0, 255, 1) 100%)"
         (radial-background [200 100] (radial-gradient [0.25 0.25] [0.25 0.5] 0.5)))))

(deftest radial-gradient-css-keeps-a-horizontal-ellipse
  (is (= "radial-gradient(ellipse 50% 25% at 50% 50%, rgba(255, 0, 0, 1) 0%,rgba(0, 0, 255, 1) 100%)"
         (radial-background [100 100] (radial-gradient [0.5 0.5] [1 0.5] 0.5)))))

(deftest radial-gradient-css-turns-a-rotated-ellipse-to-the-closest-axis
  (is (= "radial-gradient(ellipse 31.62% 15.81% at 50% 50%, rgba(255, 0, 0, 1) 0%,rgba(0, 0, 255, 1) 100%)"
         (radial-background [100 100] (radial-gradient [0.5 0.5] [0.8 0.6] 0.5)))))

(deftest radial-gradient-css-keeps-a-negative-width-positive
  ;; The renderer reflects the ellipse, so its size is the same; a negative
  ;; CSS radius is invalid and the browser drops the whole background.
  (is (= "radial-gradient(ellipse 25% 50% at 50% 50%, rgba(255, 0, 0, 1) 0%,rgba(0, 0, 255, 1) 100%)"
         (radial-background [100 100] (radial-gradient [0.5 0.5] [0.5 1] -0.5)))))

(deftest radial-gradient-css-without-points-is-centered
  (is (= "radial-gradient(ellipse 50% 50% at 50% 50%, rgba(255, 0, 0, 1) 0%,rgba(0, 0, 255, 1) 100%)"
         (uc/gradient->css {:type :radial :stops red-to-blue}
                           {:width 200 :height 100}))))

;; --- Gradient strokes ---------------------------------------------------

(defn- stroked-shape
  [stroke & {:as attrs}]
  (let [pid   (uuid/next)
        cid   (uuid/next)
        shape (child cid pid
                     (merge {:selrect (grc/make-rect 0 0 100 100)
                             :points (pts 0 0 100 100)
                             :strokes [(merge {:stroke-width 2
                                               :stroke-style :solid
                                               :stroke-alignment :inner
                                               :stroke-opacity 1}
                                              stroke)]}
                            attrs))]
    [(objects (frame pid) shape) shape]))

(def ^:private gradient-stroke
  {:stroke-color-gradient (linear-gradient [0 0.5] [1 0.5] red-to-blue)})

(deftest gradient-stroke-css-uses-a-border-image
  (let [[objs shape] (stroked-shape {:stroke-color-gradient
                                     (linear-gradient [0 0.5] [1 0.5] red-to-blue)})]
    (is (= "2px solid transparent" (css/get-css-value objs shape :border)))
    (is (= "linear-gradient(90deg, rgba(255, 0, 0, 1) 0%,rgba(0, 0, 255, 1) 100%) 1"
           (css/get-css-value objs shape :border-image)))))

(deftest solid-stroke-css-has-no-border-image
  (let [[objs shape] (stroked-shape {:stroke-color "#ff0000"})]
    (is (nil? (css/get-css-value objs shape :border-image)))))

(deftest square-gradient-stroke-stays-in-css
  (let [[_ shape] (stroked-shape gradient-stroke)]
    (is (false? (cgc/svg-markup? shape)))))

(deftest rounded-gradient-stroke-goes-to-svg
  ;; `border-image` ignores `border-radius`: the corners would be square.
  (let [[_ shape] (stroked-shape gradient-stroke :r1 8 :r2 8 :r3 8 :r4 8)]
    (is (true? (cgc/svg-markup? shape)))))

(deftest ellipse-gradient-stroke-goes-to-svg
  (let [[_ shape] (stroked-shape gradient-stroke :type :circle)]
    (is (true? (cgc/svg-markup? shape)))))

(deftest dashed-gradient-stroke-goes-to-svg
  ;; `border-image` ignores `border-style`: the dashes would be a solid line.
  (let [[_ shape] (stroked-shape (assoc gradient-stroke :stroke-style :dashed))]
    (is (true? (cgc/svg-markup? shape)))))

(deftest rounded-solid-color-stroke-stays-in-css
  (let [[_ shape] (stroked-shape {:stroke-color "#ff0000"} :r1 8 :r2 8 :r3 8 :r4 8)]
    (is (false? (cgc/svg-markup? shape)))))

;; --- Border radius ------------------------------------------------------

(deftest bottom-corner-radii-are-not-swapped
  (testing "the bottom-left radius is end-start and bottom-right is end-end"
    (let [pid   (uuid/next)
          cid   (uuid/next)
          ;; r3 is the bottom-right corner, r4 the bottom-left one.
          shape (child cid pid :r1 10 :r2 20 :r3 40 :r4 30)
          objs  (objects (frame pid) shape)]
      (is (= "10px" (css/get-css-value objs shape :border-start-start-radius)))
      (is (= "20px" (css/get-css-value objs shape :border-start-end-radius)))
      (is (= "30px" (css/get-css-value objs shape :border-end-start-radius)))
      (is (= "40px" (css/get-css-value objs shape :border-end-end-radius))))))

(deftest ellipse-css-has-a-border-radius
  (testing "copied CSS for an ellipse keeps it round instead of square"
    (let [pid   (uuid/next)
          cid   (uuid/next)
          shape (child cid pid :type :circle)
          out   (css/get-shape-css-selector (objects (frame pid) shape) shape)]
      (is (str/includes? out "border-radius: 50%;")))))

(deftest rectangle-css-has-no-border-radius-shorthand
  (testing "a rectangle emits only the four corner properties"
    (let [pid   (uuid/next)
          cid   (uuid/next)
          shape (child cid pid :r1 10 :r2 20 :r3 40 :r4 30)
          out   (css/get-shape-css-selector (objects (frame pid) shape) shape)]
      (is (not (str/includes? out "border-radius:")))
      (is (str/includes? out "border-end-start-radius: 30px;"))
      (is (str/includes? out "border-end-end-radius: 40px;")))))
