;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.logic.scale-selected-test
  "Tests for the scale-selected event used by the scale sidebar panel."
  (:require
   [app.common.data :as d]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes :as gsh]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.modifiers :as ctm]
   [app.common.types.text :as txt]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.transforms :as dwt]
   [app.main.streams :as ms]
   [app.main.ui.workspace.sidebar.scale :as scale]
   [app.main.ui.workspace.viewport.selection :as sel]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]))

(def ^:private parse-factor
  @#'scale/parse-factor)

(def ^:private scale-input-operation
  @#'scale/scale-input-operation)

(def ^:private apply-preview-modifiers
  @#'scale/apply-preview-modifiers)

(def ^:private calculate-handlers
  @#'sel/calculate-handlers)

(def ^:private crop-resize-changes?
  @#'scale/crop-resize-changes?)

(t/use-fixtures :each
  {:before (fn []
             (cthi/reset-idmap!)
             (thw/setup-wasm-mocks!))
   :after thw/teardown-wasm-mocks!})

(defn- shape-rect
  [file label]
  (-> (cths/get-shape file label)
      :points
      grc/points->rect))

(defn- assert-rect
  [rect x y width height]
  (t/is (= x (:x rect)))
  (t/is (= y (:y rect)))
  (t/is (= width (:width rect)))
  (t/is (= height (:height rect))))

(t/deftest scale-sidebar-factor-starts-at-one-for-a-new-selection
  (doseq [selection [#{:shape}
                     #{:shape-1 :shape-2}]]
    (let [state (scale/scale-state-for-selection selection 100)]
      (t/is (= 1 (scale/selection-scale-factor state selection))
            (str "starts at 1x for selection " selection)))))

(t/deftest scale-sidebar-factor-resets-for-a-different-selection
  (let [state (scale/scale-state-for-selection #{:shape-1} 100)]
    (t/is (= 1 (scale/selection-scale-factor state #{:shape-1 :shape-2})))))

(t/deftest scale-sidebar-factor-is-one-without-a-usable-size
  (t/is (= 1 (scale/selection-scale-factor
              (scale/scale-state-for-selection #{:shape} nil)
              #{:shape})))
  (t/is (= 1 (scale/selection-scale-factor
              (scale/scale-state-for-selection #{:shape} 0)
              #{:shape}))))

(t/deftest scale-sidebar-captures-the-first-usable-size-as-baseline
  ;; The session started without a usable size: the first observed one
  ;; becomes the measured size without moving the factor.
  (let [state (scale/scale-state-for-selection #{:shape} nil)]
    (t/is (= 100 (get (scale/update-scale-state state #{:shape} 100 false false)
                      :base-size)))
    (t/is (= 1 (scale/selection-scale-factor
                (scale/update-scale-state state #{:shape} 100 false false)
                #{:shape})))))

(t/deftest scale-sidebar-factor-updates-after-canvas-resize
  (let [state (scale/scale-state-for-selection #{:shape} 100)
        after-resize (scale/update-scale-state state #{:shape} 150 false false)]
    (t/is (= 1.5 (scale/selection-scale-factor after-resize #{:shape})))
    ;; Each observed size is measured against the last one, so repeated
    ;; resizes accumulate instead of restarting from the first size.
    (t/is (= 2 (scale/selection-scale-factor
                (scale/update-scale-state after-resize #{:shape} 200 false false)
                #{:shape})))))

(t/deftest scale-sidebar-factor-ignores-crop-resizes
  ;; The crop resize (mod key on an image) changes the crop window and
  ;; keeps the picture in place, so the observed size must not move the
  ;; factor while the crop preview is up.
  (let [state        (scale/scale-state-for-selection #{:shape} 200)
        while-crop   (scale/update-scale-state state #{:shape} 150 true true)
        after-crop   (scale/update-scale-state while-crop #{:shape} 150 true true)
        ;; The crop commits: the preview is gone and the committed size
        ;; lands. The cropped window becomes the measured size and the
        ;; factor stays where it was.
        committed    (scale/update-scale-state while-crop #{:shape} 150 false false)
        ;; The commit can land while a preview is still being displayed,
        ;; for example the geometry preview the renderer has not cleared
        ;; yet: keep waiting.
        settling     (scale/update-scale-state while-crop #{:shape} 150 false true)
        settled      (scale/update-scale-state settling #{:shape} 150 false false)]
    (t/is (= 1 (scale/selection-scale-factor while-crop #{:shape})))
    (t/is (= 1 (scale/selection-scale-factor after-crop #{:shape})))
    (t/is (= 1 (scale/selection-scale-factor committed #{:shape})))
    (t/is (= 150 (get committed :base-size)))
    (t/is (= 1 (scale/selection-scale-factor settled #{:shape})))
    (t/is (= 150 (get settled :base-size)))))

(t/deftest scale-sidebar-measures-after-a-crop-from-the-cropped-window
  ;; After a crop, the next real resize is measured against the cropped
  ;; window, not against the size the crop started from.
  (let [state      (scale/scale-state-for-selection #{:shape} 200)
        while-crop (scale/update-scale-state state #{:shape} 150 true true)
        committed  (scale/update-scale-state while-crop #{:shape} 150 false false)
        scaled     (scale/update-scale-state committed #{:shape} 300 false false)]
    (t/is (= 2 (scale/selection-scale-factor scaled #{:shape})))))

(t/deftest scale-sidebar-detects-crop-resize-modifiers
  (let [crop-props (-> (ctm/empty)
                       (ctm/change-property :fills [])
                       :structure-parent)
        crop-fill-image (-> (ctm/empty)
                            (ctm/change-property :fill-image {})
                            :structure-parent)
        grow-type (-> (ctm/empty)
                      (ctm/change-property :grow-type :fixed)
                      :structure-parent)
        resize    (-> (ctm/empty)
                      (ctm/resize (gpt/point 2 2) (gpt/point 0 0))
                      :geometry-child)]
    (t/is (crop-resize-changes? crop-props))
    (t/is (crop-resize-changes? crop-fill-image))
    (t/is (not (crop-resize-changes? grow-type)))
    (t/is (not (crop-resize-changes? resize)))
    (t/is (not (crop-resize-changes? nil)))))

(t/deftest scale-sidebar-size-uses-live-resize-modifiers
  (let [file       (-> (cthf/sample-file :file1)
                       (ctho/add-rect :rect1 :x 0 :y 0 :width 100 :height 50))
        shape      (cths/get-shape file :rect1)
        resize     (ctm/resize-modifiers (gpt/point 2 2) (gpt/point 0 0))
        modifiers  {(:id shape) {:modifiers resize}}
        wasm-mtx   (ctm/modifiers->transform resize)
        normal     (apply-preview-modifiers [shape] modifiers {} false)
        wasm       (apply-preview-modifiers [shape] {} {(:id shape) wasm-mtx} true)]
    (t/is (= 200 (:width (gsh/shapes->rect normal))))
    (t/is (= 100 (:height (gsh/shapes->rect normal))))
    (t/is (= 200 (:width (gsh/shapes->rect wasm))))
    (t/is (= 100 (:height (gsh/shapes->rect wasm))))))

(t/deftest scale-sidebar-defaults-to-center-anchor-for-a-selection
  (t/is (= [:center :center]
           (scale/selection-anchor nil #{:shape})))
  (t/is (nil? (scale/selection-anchor nil #{}))))

(t/deftest scale-sidebar-uses-the-user-selected-anchor
  (let [selection #{:shape}
        state     {:selection selection :anchor [:left :top]}]
    (t/is (= [:left :top]
             (scale/selection-anchor state selection)))))

(t/deftest scale-sidebar-does-not-keep-the-anchor-between-selections
  (let [previous-selection #{:shape-1}
        current-selection  #{:shape-2}
        state              {:selection previous-selection :anchor [:left :top]}]
    (t/is (= [:center :center]
             (scale/selection-anchor state current-selection)))))

(t/deftest scale-sidebar-parses-custom-scale-factors
  (doseq [[value expected] [["1.5x" 1.5]
                            ["0,5x" 0.5]
                            [" 2 X " 2]]]
    (t/is (= expected (parse-factor value))
          (str "parses " value))))

(t/deftest scale-sidebar-rejects-invalid-custom-scale-factors
  (doseq [value ["0" "-1" "not a number"]]
    (t/is (nil? (parse-factor value))
          (str "rejects " value))))

(t/deftest scale-sidebar-does-not-scale-invalid-or-unchanged-input
  (t/is (nil? (scale-input-operation 1 "0")))
  (t/is (nil? (scale-input-operation 1 "not a number")))
  (t/is (nil? (scale-input-operation 1 "1x"))))

(t/deftest scale-sidebar-builds-an-operation-for-a-new-scale-factor
  (t/is (= 1.5 (scale-input-operation 1 "1.5x"))))

(t/deftest scale-selected-keeps-the-center-anchor-in-place
  (t/async
    done
    (let [file   (-> (cthf/sample-file :file1)
                     (ctho/add-rect :rect1
                                    :x 100 :y 100 :width 100 :height 50))
          rect   (cths/get-shape file :rect1)
          store  (ths/setup-store file)]

      (ths/run-store
       store done
       [(dws/select-shape (:id rect))
        (dwt/scale-selected 2 [:center :center])]
       (fn [state]
         (let [file' (ths/get-file-from-state state)]
           (assert-rect (shape-rect file' :rect1) 50 75 200 100)))))))

(t/deftest scale-selected-keeps-the-top-left-anchor-in-place
  (t/async
    done
    (let [file   (-> (cthf/sample-file :file1)
                     (ctho/add-rect :rect1
                                    :x 100 :y 100 :width 100 :height 50))
          rect   (cths/get-shape file :rect1)
          store  (ths/setup-store file)]

      (ths/run-store
       store done
       [(dws/select-shape (:id rect))
        (dwt/scale-selected 3 [:left :top])]
       (fn [state]
         (let [file' (ths/get-file-from-state state)]
           (assert-rect (shape-rect file' :rect1) 100 100 300 150)))))))

(t/deftest scale-selected-scales-strokes-and-text
  (t/async
    done
    (let [file   (-> (cthf/sample-file :file1)
                     (ctho/add-rect :rect1
                                    :x 0 :y 0 :width 100 :height 100
                                    :strokes [{:stroke-color "#000000"
                                               :stroke-opacity 1
                                               :stroke-width 2
                                               :stroke-alignment :inner}])
                     (ctho/add-text :text1 "Hello" :text-params {:x 200 :y 0}))
          rect   (cths/get-shape file :rect1)
          text   (cths/get-shape file :text1)
          store  (ths/setup-store file)]

      (ths/run-store
       store done
       [(dws/select-shapes (d/ordered-set (:id rect) (:id text)))
        (dwt/scale-selected 2 [:left :top])]
       (fn [state]
         (let [file'     (ths/get-file-from-state state)
               rect'     (cths/get-shape file' :rect1)
               text'     (cths/get-shape file' :text1)
               text-node (first (txt/node-seq txt/is-text-node? (:content text')))]

           (assert-rect (shape-rect file' :rect1) 0 0 200 200)
           (t/is (= 4 (get-in rect' [:strokes 0 :stroke-width]))
                 "stroke width scales with the selection")
           (t/is (= "28" (:font-size text-node))
                 "font size scales with the selection")))))))

(t/deftest scale-content-mode-keeps-the-resize-handles
  (let [selection (grc/make-rect 0 0 100 50)
        shape     {:type :rect}
        handlers  (js->clj (calculate-handlers selection shape 1 false true)
                           :keywordize-keys true)
        types     (set (map :type handlers))]
    (t/is (not (contains? types :rotation))
          "no rotation handles in scale content mode")
    (t/is (contains? types :resize-side)
          "side resize handles stay")
    (t/is (contains? types :resize-point)
          "corner resize handles stay")))

(t/deftest selection-keeps-rotation-handles-outside-scale-content-mode
  (let [selection (grc/make-rect 0 0 100 50)
        shape     {:type :rect}
        handlers  (js->clj (calculate-handlers selection shape 1 false false)
                           :keywordize-keys true)
        types     (frequencies (map :type handlers))]
    (t/is (= 4 (get types :rotation)) "four corner rotation handles")
    (t/is (pos? (get types :resize-side 0)) "side resize handles stay")
    (t/is (pos? (get types :resize-point 0)) "corner resize handles stay")))

(t/deftest scale-content-mode-blocks-rotation-from-the-canvas
  (t/async
    done
    (let [file  (-> (cthf/sample-file :file1)
                    (ctho/add-rect :rect1 :x 100 :y 200 :width 50 :height 50))
          rect  (cths/get-shape file :rect1)
          store (ths/setup-store file {:renderer :svg})]

      ;; Give the rotation gesture a live position so a regression would
      ;; start a real rotation instead of failing early.
      (rx/push! ms/mouse-position (gpt/point 120 220))

      (ths/run-store
       store done
       [(fn [state] (update state :workspace-layout conj :scale-text))
        (dwt/start-rotate [rect])]
       (fn [state]
         (t/is (nil? (get-in state [:workspace-local :transform]))
               "no rotate transform while the scale content mode is active")
         (t/is (empty? (:workspace-modifiers state))
               "no rotation preview while the scale content mode is active")
         (assert-rect (shape-rect (ths/get-file-from-state state) :rect1)
                      100 200 50 50)))

      (rx/push! ms/mouse-position nil))))

(t/deftest scale-selected-ignores-constraints-in-the-legacy-renderer
  (t/async
    done
    (let [file  (ctho/add-frame-with-child
                 (cthf/sample-file :file1) :frame1 :child1
                 :frame-params {:x 0 :y 0 :width 200 :height 200}
                 :child-params {:x 50 :y 50 :width 50 :height 50})
          frame (cths/get-shape file :frame1)
          store (ths/setup-store file {:renderer :svg})]

      (ths/run-store
       store done
       [(dws/select-shape (:id frame))
        (dwt/scale-selected 2 [:left :top])]
       (fn [state]
         (let [file' (ths/get-file-from-state state)]
           (assert-rect (shape-rect file' :frame1) 0 0 400 400)
           (assert-rect (shape-rect file' :child1) 100 100 100 100)))))))
