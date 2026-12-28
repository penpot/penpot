;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-texts-test
  (:require
   [app.common.geom.rect :as grc]
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.test-helpers.texts :as cthtx]
   [app.common.transit :as transit]
   [app.common.types.modifiers :as ctm]
   [app.common.types.shape :as cts]
   [app.common.types.shape.text :as ctst]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [app.main.data.workspace.texts :as dwt]
   [app.main.data.workspace.texts-events :as dwte]
   [app.main.ui.workspace.shapes.text.viewport-texts-html :as vth]
   [app.render-wasm.api :as wasm.api]
   [app.util.text-editor :as ted]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each
  {:before (fn []
             (cthi/reset-idmap!)
             (thw/setup-wasm-mocks!))
   :after  (fn []
             (thw/teardown-wasm-mocks!))})

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- make-text-shape
  "Build a fully initialised text shape at the given position."
  [& {:keys [x y width height position-data]
      :or   {x 10 y 20 width 100 height 50}}]
  (cond-> (cts/setup-shape {:type   :text
                            :x      x
                            :y      y
                            :width  width
                            :height height})
    (some? position-data)
    (assoc :position-data position-data)))

(defn- make-degenerate-text-shape
  "Simulate a text shape decoded from the server via map->Rect (which bypasses
  make-rect's 0.01 minimum enforcement), giving it a zero-width / zero-height
  selrect.  This is the exact condition that triggered the original crash:
  change-dimensions-modifiers divided by sr-width (== 0), producing an Infinity
  scale factor that propagated through the transform pipeline until
  calculate-selrect / center->rect returned nil, and then gpt/point threw
  'invalid arguments (on pointer constructor)'."
  [& {:keys [x y width height]
      :or   {x 10 y 20 width 0 height 0}}]
  (-> (make-text-shape :x x :y y :width 100 :height 50)
      ;; Bypass make-rect by constructing the Rect record directly, the same
      ;; way decode-rect does during JSON deserialization from the backend.
      (assoc :selrect (grc/map->Rect {:x x :y y
                                      :width  width :height  height
                                      :x1 x :y1 y
                                      :x2 (+ x width) :y2 (+ y height)}))))

(defn- sample-position-data
  "Return a minimal position-data vector with the supplied coords."
  [x y]
  [{:x x :y y :width 80 :height 16 :fills [] :text "hello"}])

;; ---------------------------------------------------------------------------
;; Tests: nil / no-op guard
;; ---------------------------------------------------------------------------

(t/deftest apply-text-modifier-nil-modifier-returns-shape-unchanged
  (t/testing "nil text-modifier returns the original shape untouched"
    (let [shape  (make-text-shape)
          result (dwt/apply-text-modifier shape nil)]
      (t/is (= shape result)))))

(t/deftest apply-text-modifier-empty-map-no-keys-returns-shape-unchanged
  (t/testing "modifier with no recognised keys leaves shape unchanged"
    (let [shape    (make-text-shape)
          modifier {}
          result   (dwt/apply-text-modifier shape modifier)]
      (t/is (= (:selrect shape) (:selrect result)))
      (t/is (= (:width result) (:width shape)))
      (t/is (= (:height result) (:height shape))))))

;; ---------------------------------------------------------------------------
;; Tests: width modifier
;; ---------------------------------------------------------------------------

(t/deftest apply-text-modifier-width-changes-shape-width
  (t/testing "width modifier resizes the shape width"
    (let [shape    (make-text-shape :x 0 :y 0 :width 100 :height 50)
          modifier {:width 200}
          result   (dwt/apply-text-modifier shape modifier)]
      (t/is (= 200.0 (-> result :selrect :width))))))

(t/deftest apply-text-modifier-width-nil-skips-width-change
  (t/testing "nil :width in modifier does not alter the width"
    (let [shape    (make-text-shape :x 0 :y 0 :width 100 :height 50)
          modifier {:width nil}
          result   (dwt/apply-text-modifier shape modifier)]
      (t/is (= (-> shape :selrect :width) (-> result :selrect :width))))))

;; ---------------------------------------------------------------------------
;; Tests: height modifier
;; ---------------------------------------------------------------------------

(t/deftest apply-text-modifier-height-changes-shape-height
  (t/testing "height modifier resizes the shape height"
    (let [shape    (make-text-shape :x 0 :y 0 :width 100 :height 50)
          modifier {:height 120}
          result   (dwt/apply-text-modifier shape modifier)]
      (t/is (= 120.0 (-> result :selrect :height))))))

(t/deftest apply-text-modifier-height-nil-skips-height-change
  (t/testing "nil :height in modifier does not alter the height"
    (let [shape    (make-text-shape :x 0 :y 0 :width 100 :height 50)
          modifier {:height nil}
          result   (dwt/apply-text-modifier shape modifier)]
      (t/is (= (-> shape :selrect :height) (-> result :selrect :height))))))

;; ---------------------------------------------------------------------------
;; Tests: width + height together
;; ---------------------------------------------------------------------------

(t/deftest apply-text-modifier-width-and-height-both-applied
  (t/testing "both width and height are applied simultaneously"
    (let [shape    (make-text-shape :x 0 :y 0 :width 100 :height 50)
          modifier {:width 300 :height 80}
          result   (dwt/apply-text-modifier shape modifier)]
      (t/is (= 300.0 (-> result :selrect :width)))
      (t/is (= 80.0  (-> result :selrect :height))))))

;; ---------------------------------------------------------------------------
;; Tests: position-data modifier
;; ---------------------------------------------------------------------------

(t/deftest apply-text-modifier-position-data-is-set-on-shape
  (t/testing "position-data modifier replaces the position-data on shape"
    (let [pd       (sample-position-data 5 10)
          shape    (make-text-shape :x 0 :y 0 :width 100 :height 50)
          modifier {:position-data pd}
          result   (dwt/apply-text-modifier shape modifier)]
      (t/is (some? (:position-data result))))))

(t/deftest apply-text-modifier-position-data-nil-leaves-position-data-unchanged
  (t/testing "nil :position-data in modifier does not alter position-data"
    (let [pd       (sample-position-data 5 10)
          shape    (-> (make-text-shape :x 0 :y 0 :width 100 :height 50)
                       (assoc :position-data pd))
          modifier {:position-data nil}
          result   (dwt/apply-text-modifier shape modifier)]
      (t/is (= pd (:position-data result))))))

;; ---------------------------------------------------------------------------
;; Tests: position-data is translated by delta when shape moves
;; ---------------------------------------------------------------------------

(t/deftest apply-text-modifier-position-data-translated-on-resize
  (t/testing "position-data x/y is adjusted by the delta of the selrect origin"
    (let [pd       (sample-position-data 10 20)
          shape    (-> (make-text-shape :x 0 :y 0 :width 100 :height 50)
                       (assoc :position-data pd))
          ;; Only set position-data; no resize so no origin shift expected
          modifier {:position-data pd}
          result   (dwt/apply-text-modifier shape modifier)]
      ;; Delta should be zero (no dimension change), so coords stay the same
      (t/is (= 10.0 (-> result :position-data first :x)))
      (t/is (= 20.0 (-> result :position-data first :y))))))

(t/deftest apply-text-modifier-position-data-not-translated-when-nil
  (t/testing "nil position-data on result after modifier is left as nil"
    (let [shape    (make-text-shape :x 0 :y 0 :width 100 :height 50)
          modifier {:width 200}
          result   (dwt/apply-text-modifier shape modifier)]
      ;; shape had no position-data; modifier doesn't set one — stays nil
      (t/is (nil? (:position-data result))))))

;; ---------------------------------------------------------------------------
;; Tests: degenerate selrect (zero width or height decoded from the server)
;;
;; Root cause of the original crash:
;;   change-dimensions-modifiers divided by (:width selrect) or (:height selrect)
;;   which is 0 when the shape was decoded via map->Rect (bypassing make-rect's
;;   0.01 minimum), producing Infinity → transform pipeline returned nil selrect
;;   → gpt/point threw "invalid arguments (on pointer constructor)".
;; ---------------------------------------------------------------------------

(t/deftest apply-text-modifier-zero-width-selrect-does-not-throw
  (t/testing "width modifier on a shape with zero selrect width does not throw"
    ;; Simulates a shape received from the server whose selrect has width=0
    ;; (map->Rect bypasses the 0.01 floor of make-rect).
    (let [shape    (make-degenerate-text-shape :x 0 :y 0 :width 0 :height 50)
          modifier {:width 200}
          result   (dwt/apply-text-modifier shape modifier)]
      (t/is (some? result))
      (t/is (some? (:selrect result))))))

(t/deftest apply-text-modifier-zero-height-selrect-does-not-throw
  (t/testing "height modifier on a shape with zero selrect height does not throw"
    (let [shape    (make-degenerate-text-shape :x 0 :y 0 :width 100 :height 0)
          modifier {:height 80}
          result   (dwt/apply-text-modifier shape modifier)]
      (t/is (some? result))
      (t/is (some? (:selrect result))))))

(t/deftest apply-text-modifier-zero-width-and-height-selrect-does-not-throw
  (t/testing "both modifiers on a fully-degenerate selrect do not throw"
    (let [shape    (make-degenerate-text-shape :x 0 :y 0 :width 0 :height 0)
          modifier {:width 150 :height 60}
          result   (dwt/apply-text-modifier shape modifier)]
      (t/is (some? result))
      (t/is (some? (:selrect result))))))

(t/deftest apply-text-modifier-zero-width-selrect-result-has-correct-width
  (t/testing "applying width modifier to a zero-width shape yields the requested width"
    (let [shape    (make-degenerate-text-shape :x 0 :y 0 :width 0 :height 50)
          modifier {:width 200}
          result   (dwt/apply-text-modifier shape modifier)]
      (t/is (= 200.0 (-> result :selrect :width))))))

(t/deftest apply-text-modifier-zero-height-selrect-result-has-correct-height
  (t/testing "applying height modifier to a zero-height shape yields the requested height"
    (let [shape    (make-degenerate-text-shape :x 0 :y 0 :width 100 :height 0)
          modifier {:height 80}
          result   (dwt/apply-text-modifier shape modifier)]
      (t/is (= 80.0 (-> result :selrect :height))))))

(t/deftest apply-text-modifier-nil-modifier-on-degenerate-shape-returns-unchanged
  (t/testing "nil modifier on a zero-selrect shape returns the same shape"
    (let [shape  (make-degenerate-text-shape :x 0 :y 0 :width 0 :height 0)
          result (dwt/apply-text-modifier shape nil)]
      (t/is (identical? shape result)))))

;; ---------------------------------------------------------------------------
;; Tests: shape origin is preserved when there is no dimension change
;; ---------------------------------------------------------------------------

(t/deftest apply-text-modifier-selrect-origin-preserved-without-resize
  (t/testing "selrect x/y origin does not shift when no dimension changes"
    (let [shape    (make-text-shape :x 30 :y 40 :width 100 :height 50)
          modifier {:position-data (sample-position-data 30 40)}
          result   (dwt/apply-text-modifier shape modifier)]
      (t/is (= (-> shape :selrect :x) (-> result :selrect :x)))
      (t/is (= (-> shape :selrect :y) (-> result :selrect :y))))))

;; ---------------------------------------------------------------------------
;; Tests: returned shape is a proper map-like value
;; ---------------------------------------------------------------------------

(t/deftest apply-text-modifier-returns-shape-with-required-keys
  (t/testing "result always contains the core shape keys"
    (let [shape    (make-text-shape :x 0 :y 0 :width 100 :height 50)
          modifier {:width 200 :height 80}
          result   (dwt/apply-text-modifier shape modifier)]
      (t/is (some? (:id result)))
      (t/is (some? (:type result)))
      (t/is (some? (:selrect result))))))

(t/deftest apply-text-modifier-nil-modifier-returns-same-identity
  (t/testing "nil modifier returns the exact same shape object (identity)"
    (let [shape (make-text-shape)]
      (t/is (identical? shape (dwt/apply-text-modifier shape nil))))))

;; ---------------------------------------------------------------------------
;; Tests: delta-move computation does not throw on degenerate selrect
;;
;; The delta-move in apply-text-modifier calls gpt/point on both the
;; original and new shape selrects.  gpt/point throws when given a
;; non-point-like value (nil, or a map with non-finite :x/:y).  Using
;; ctm/safe-size-rect instead of raw (:selrect …) access ensures a valid
;; rect is always available for that computation.
;; ---------------------------------------------------------------------------

(t/deftest apply-text-modifier-position-data-with-degenerate-selrect-does-not-throw
  (t/testing "position-data modifier on a zero-selrect shape does not throw"
    (let [pd     (sample-position-data 5 10)
          shape  (make-degenerate-text-shape :x 0 :y 0 :width 0 :height 0)
          result (dwt/apply-text-modifier shape {:position-data pd})]
      (t/is (some? result))
      (t/is (= pd (:position-data result)))))

  (t/testing "width + position-data modifier on a zero-selrect shape does not throw"
    (let [pd     (sample-position-data 5 10)
          shape  (make-degenerate-text-shape :x 0 :y 0 :width 0 :height 0)
          result (dwt/apply-text-modifier shape {:width 200 :position-data pd})]
      (t/is (some? result))
      (t/is (some? (:selrect result))))))

;; ---------------------------------------------------------------------------
;; Tests: add-typography event normalises float line-height / letter-spacing
;;
;; These tests exercise the full add-typography event path in texts.cljs:
;; a text shape whose content nodes carry float line-height / letter-spacing
;; values (as produced by JS float arithmetic) must yield a typography entry
;; in the file with properly-rounded *string* values, not the raw floats.
;;
;; Root cause reproduced here: JS float arithmetic (e.g. 1.3 - 0.1) can
;; produce 1.2000000000000002 instead of 1.2.  Without the fix, that number
;; survives through add-typography unchanged, and (ctt/check-typography)
;; would throw because :line-height must be a :string.
;; With the fix (mth/precision + str), it is normalised to "1.2" before the
;; schema check runs.
;; ---------------------------------------------------------------------------

;; Scenario: the text editor saves its content after its shape is gone (a
;; rollback removed it while it was being edited). Proves: nothing is
;; committed for a shape that no longer exists.
(t/deftest updating-the-content-of-a-removed-text-commits-nothing
  (let [state  (-> @(ths/setup-store (cthf/sample-file :file1))
                   (assoc :features #{}))
        event  (dwt/update-text-shape-content (uuid/next) (txt/change-text nil "hello")
                                              :finalize? true)
        events (atom [])]
    (rx/subs! #(swap! events conj %) (ptk/watch event state (rx/subject)))
    (t/is (not-any? #(and (ptk/event? %)
                          (= :app.main.data.workspace.shapes/update-shapes (ptk/type %)))
                    @events))))

;; Scenario: finalize an auto-grow text edit on a component copy under
;; render-wasm/v1. Proves: content is committed and the auto-resize does
;; not mark :geometry-group (so later main font-size sync can still size
;; the box). See #12721.
(t/deftest finalize-auto-grow-copy-skips-geometry-touched
  (t/async
    done
    (let [file   (-> (cthf/sample-file :file1)
                     (ctho/add-frame-with-text :main-root :main-child "hello world")
                     (cthc/make-component :component1 :main-root)
                     (cthc/instantiate-component :component1 :copy-root
                                                 {:children-labels [:copy-child]}))
          copy   (cths/get-shape file :copy-child)
          copy-id (:id copy)
          store  (ths/setup-store file)
          mid    (txt/change-text (:content copy) "typing")
          final  (txt/change-text (:content copy) "changed")
          ;; Non-finalize first so session geom is stored; otherwise finalize
          ;; is treated as a no-op and skips the geometry commit path.
          events [(dwt/update-text-shape-content copy-id mid :finalize? false)
                  (dwt/update-text-shape-content copy-id final :finalize? true)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [file'  (ths/get-file-from-state new-state)
               copy'  (cths/get-shape file' :copy-child)
               text'  (get-in copy' [:content :children 0 :children 0 :children 0 :text])]
           (t/is (= "changed" text')
                 "finalize must commit the edited content")
           (t/is (not (contains? (:touched copy') :geometry-group))
                 "auto-grow finalize must not mark :geometry-group on a component copy")))))))

(defn- restyle-events
  "The events `update-text-with-function` emits for the text `text1` when the
   editor's selection restyle returns `result`."
  [result]
  (let [file   (-> (cthf/sample-file :file1)
                   (cths/add-sample-shape :text1 :type :text :x 0 :y 0))
        id     (:id (cths/get-shape file :text1))
        state  (-> @(ths/setup-store file)
                   (assoc :features #{"text-editor-wasm/v1"}))
        events (atom [])
        orig   wasm.api/apply-styles-to-selection]
    (set! wasm.api/apply-styles-to-selection (constantly (some-> result (update :shape-id #(or % id)))))
    (try
      (rx/subs! #(swap! events conj %)
                (ptk/watch (dwt/update-text-with-function id #(assoc % :fills [{:fill-color "#ff0000"}]))
                           state (rx/subject)))
      (finally
        (set! wasm.api/apply-styles-to-selection orig)))
    (map ptk/type @events)))

;; Scenario: a fill is set on letters selected in the WASM text editor.
;; Proves: only the selection's restyle is committed, not the whole text in the
;; new fill first (that state would sync to copies that own their letters).
(t/deftest restyling-a-selection-in-the-editor-commits-only-the-selection
  (let [types (restyle-events {:content (txt/change-text nil "hello") :fills []})]
    (t/is (not-any? #{:app.main.data.workspace.shapes/update-shapes} types))
    (t/is (some #{::dwt/update-text-shape-content} types))))

;; Scenario: a fill is set with no letters selected in the editor.
;; Proves: the whole text takes it.
(t/deftest restyling-without-a-selection-restyles-the-whole-text
  (let [types (restyle-events nil)]
    (t/is (some #{:app.main.data.workspace.shapes/update-shapes} types))
    (t/is (not-any? #{::dwt/update-text-shape-content} types))))

;; Scenario: a new text is left without typing anything, so it is deleted.
;; Proves: its editor state goes with it, so the workspace is no longer seen as
;; editing a text (tokens can be applied again).
(t/deftest leaving-an-empty-text-clears-its-editor-state
  (let [file   (-> (cthf/sample-file :file1)
                   (cths/add-sample-shape :text1 :type :text :x 0 :y 0))
        id     (:id (cths/get-shape file :text1))
        state  (-> @(ths/setup-store file)
                   (assoc-in [:workspace-editor-state id] (ted/create-editor-state)))
        events (atom [])]
    (rx/subs! #(swap! events conj %)
              (ptk/watch (dwt/finalize-editor-state id true) state (rx/subject)))
    (let [state' (reduce (fn [state event]
                           (if (satisfies? ptk/UpdateEvent event)
                             (ptk/update event state)
                             state))
                         state
                         @events)]
      (t/is (empty? (:workspace-editor-state state'))))))

(t/deftest add-typography-normalises-float-line-height
  (t/async
    done
    (let [;; Exact value reproduced from the issue: 1.3 - 0.1 in JS
          float-lh  1.2000000000000002
          content   (txt/change-text nil "hello" :line-height float-lh)
          file      (-> (cthf/sample-file :file1)
                        (cths/add-sample-shape :text1
                                               :type    :text
                                               :x 0 :y 0
                                               :content content))
          shape-id  (:id (cths/get-shape file :text1))
          file-id   (:id file)
          store     (ths/setup-store file)
          events    [;; Pre-select the text shape so add-typography can find it
                     (fn [state] (assoc-in state [:workspace-local :selected] #{shape-id}))
                     (dwte/add-typography file-id)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [file'        (ths/get-file-from-state new-state)
               typographies (vals (get-in file' [:data :typographies]))]
           (t/is (= 1 (count typographies))
                 "exactly one typography was added")
           (t/is (= "1.2" (:line-height (first typographies)))
                 "float line-height is normalised to 2-decimal string")))))))

(t/deftest add-typography-truncates-line-height-to-two-decimals
  (t/async
    done
    (let [;; A value with more than 2 decimal places: 1.234234234 → "1.23"
          long-lh   1.234234234
          content   (txt/change-text nil "hello" :line-height long-lh)
          file      (-> (cthf/sample-file :file1)
                        (cths/add-sample-shape :text1
                                               :type    :text
                                               :x 0 :y 0
                                               :content content))
          shape-id  (:id (cths/get-shape file :text1))
          file-id   (:id file)
          store     (ths/setup-store file)
          events    [(fn [state] (assoc-in state [:workspace-local :selected] #{shape-id}))
                     (dwte/add-typography file-id)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [file'        (ths/get-file-from-state new-state)
               typographies (vals (get-in file' [:data :typographies]))]
           (t/is (= 1 (count typographies))
                 "exactly one typography was added")
           (t/is (= "1.23" (:line-height (first typographies)))
                 "line-height with more than 2 decimals is truncated to 2")))))))

(t/deftest add-typography-normalises-float-letter-spacing
  (t/async
    done
    (let [;; Analogous imprecision for letter-spacing
          float-ls  0.10000000000000001
          content   (txt/change-text nil "hello" :letter-spacing float-ls)
          file      (-> (cthf/sample-file :file1)
                        (cths/add-sample-shape :text1
                                               :type    :text
                                               :x 0 :y 0
                                               :content content))
          shape-id  (:id (cths/get-shape file :text1))
          file-id   (:id file)
          store     (ths/setup-store file)
          events    [(fn [state] (assoc-in state [:workspace-local :selected] #{shape-id}))
                     (dwte/add-typography file-id)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [file'        (ths/get-file-from-state new-state)
               typographies (vals (get-in file' [:data :typographies]))]
           (t/is (= 1 (count typographies))
                 "exactly one typography was added")
           (t/is (= "0.1" (:letter-spacing (first typographies)))
                 "float letter-spacing is normalised to 2-decimal string")))))))

;; ---------------------------------------------------------------------------
;; Tests: add-typography must not create an asset from a deleted font
;;
;; A text shape can keep referencing a font-id that is no longer installed
;; (the font was removed, or belongs to an unavailable library). Creating a
;; typography from it would bake that broken font-id into a brand-new asset.
;; ---------------------------------------------------------------------------

(t/deftest add-typography-skips-shape-with-deleted-font
  (t/async
    done
    (let [content   (txt/change-text nil "hello" :font-id "deleted-font-id")
          file      (-> (cthf/sample-file :file1)
                        (cths/add-sample-shape :text1
                                               :type    :text
                                               :x 0 :y 0
                                               :content content))
          shape-id  (:id (cths/get-shape file :text1))
          file-id   (:id file)
          store     (ths/setup-store file)
          events    [(fn [state] (assoc-in state [:workspace-local :selected] #{shape-id}))
                     (dwte/add-typography file-id)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [file'        (ths/get-file-from-state new-state)
               typographies (vals (get-in file' [:data :typographies]))
               shape'       (cths/get-shape file' :text1)]
           (t/is (= 0 (count typographies))
                 "no typography was added for a shape with a deleted font")
           (t/is (nil? (:typography-ref-id shape'))
                 "the shape was not linked to a typography")))))))

;; ---------------------------------------------------------------------------
;; Tests: add-typography must not create an asset from two or more selected texts
;;
;; Deriving a typography from a specific text only makes sense for a single
;; shape; with several texts selected there is no one style to capture.
;; ---------------------------------------------------------------------------

(t/deftest add-typography-skips-multiple-selected-texts
  (t/async
    done
    (let [file      (-> (cthf/sample-file :file1)
                        (cths/add-sample-shape :text1
                                               :type    :text
                                               :x 0 :y 0
                                               :content (txt/change-text nil "hello"))
                        (cths/add-sample-shape :text2
                                               :type    :text
                                               :x 0 :y 100
                                               :content (txt/change-text nil "world")))
          shape-id-1 (:id (cths/get-shape file :text1))
          shape-id-2 (:id (cths/get-shape file :text2))
          file-id   (:id file)
          store     (ths/setup-store file)
          events    [(fn [state] (assoc-in state [:workspace-local :selected] #{shape-id-1 shape-id-2}))
                     (dwte/add-typography file-id)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [file'        (ths/get-file-from-state new-state)
               typographies (vals (get-in file' [:data :typographies]))]
           (t/is (= 0 (count typographies))
                 "no typography was added when two texts are selected")))))))

;; ---------------------------------------------------------------------------
;; Tests: save-default-font must not persist typography refs into the global default font
;;
;; Root cause of #10925: typography assets are file-specific references, but
;; save-default-font used to write :typography-ref-id / :typography-ref-file into the
;; session-global [:workspace-global :default-font]. That state survives a file
;; switch, and default-text-content bakes it into brand-new text shapes in
;; the other file, so they got a non-existent typography asset instead of the
;; default Penpot font. save-default-font now strips those two keys.
;; ---------------------------------------------------------------------------

(t/deftest save-font-strips-typography-refs-from-default-font
  (t/async
    done
    (let [file  (-> (cthf/sample-file :file1)
                    (cths/add-sample-shape :text1
                                           :type    :text
                                           :x 0 :y 0
                                           :content (txt/change-text nil "hello")))
          store (ths/setup-store file)
          attrs {:font-id "roboto"
                 :font-family "Roboto"
                 :font-variant-id "regular"
                 :font-size "14"
                 :typography-ref-id (uuid/next)
                 :typography-ref-file (:id file)}]
      (ths/run-store
       store done [(dwt/save-default-font attrs)]
       (fn [new-state]
         (let [default-font (get-in new-state [:workspace-global :default-font])]
           (t/is (some? default-font))
           (t/is (= "roboto" (:font-id default-font)))
           (t/is (nil? (:typography-ref-id default-font)))
           (t/is (nil? (:typography-ref-file default-font)))))))))

(t/deftest save-font-preserves-other-font-attrs
  (t/async
    done
    (let [store (ths/setup-store (cthf/sample-file :file1))
          attrs {:font-family "Open Sans"
                 :font-id "opensans"
                 :font-variant-id "regular"
                 :font-size "18"
                 :line-height "1.5"
                 :letter-spacing "0"
                 :typography-ref-id (uuid/next)
                 :typography-ref-file (uuid/next)}]
      (ths/run-store store done [(dwt/save-default-font attrs)]
                     (fn [new-state]
                       (let [default-font (get-in new-state [:workspace-global :default-font])]
                         (t/is (= "Open Sans" (:font-family default-font)))
                         (t/is (= "18" (:font-size default-font)))
                         (t/is (= "1.5" (:line-height default-font)))
                         (t/is (nil? (:typography-ref-id default-font)))
                         (t/is (nil? (:typography-ref-file default-font)))))))))

;; ---------------------------------------------------------------------------
;; Tests: fix-position with degenerate selrect
;; ---------------------------------------------------------------------------

(t/deftest fix-position-zero-width-selrect-does-not-throw
  (t/testing "fix-position on a shape with zero selrect width does not throw"
    (let [shape     (make-degenerate-text-shape :x 0 :y 0 :width 0 :height 50)
          modifiers (ctm/change-dimensions-modifiers shape :width 200 {:ignore-lock? true})
          shape'    (assoc shape :modifiers modifiers)
          result    (vth/fix-position shape')]
      (t/is (some? result))
      (t/is (some? (:selrect result))))))

(t/deftest fix-position-zero-height-selrect-does-not-throw
  (t/testing "fix-position on a shape with zero selrect height does not throw"
    (let [shape     (make-degenerate-text-shape :x 0 :y 0 :width 100 :height 0)
          modifiers (ctm/change-dimensions-modifiers shape :height 80 {:ignore-lock? true})
          shape'    (assoc shape :modifiers modifiers)
          result    (vth/fix-position shape')]
      (t/is (some? result))
      (t/is (some? (:selrect result))))))

(t/deftest fix-position-zero-width-and-height-selrect-does-not-throw
  (t/testing "fix-position on a fully degenerate selrect does not throw"
    (let [shape     (make-degenerate-text-shape :x 0 :y 0 :width 0 :height 0)
          modifiers (ctm/change-dimensions-modifiers shape :width 150 {:ignore-lock? true})
          shape'    (assoc shape :modifiers modifiers)
          result    (vth/fix-position shape')]
      (t/is (some? result))
      (t/is (some? (:selrect result))))))

;; ---------------------------------------------------------------------------
;; Tests: ensure-valid-text-content
;; ---------------------------------------------------------------------------

(t/deftest ensure-valid-text-content-empty-children-repaired
  (t/testing "root with empty :children vector is repaired to canonical tree"
    (let [broken  {:type         "root"
                   :vertical-align "top"
                   :children     []}
          fixed   (dwt/ensure-valid-text-content broken)]
      (t/is (= "root" (:type fixed)))
      (t/is (vector? (:children fixed)))
      (t/is (= 1 (count (:children fixed)))
            "exactly one paragraph-set is seeded")
      (t/is (= "paragraph-set" (get-in fixed [:children 0 :type])))
      (t/is (pos? (count (get-in fixed [:children 0 :children])))
            "paragraph-set has at least one paragraph")
      (t/is (= "" (get-in fixed [:children 0 :children 0 :children 0 :text]))
            "seeded span has empty text")
      (t/is (= "top" (:vertical-align fixed))
            "preserves the original :vertical-align"))))

(t/deftest ensure-valid-text-content-missing-children-repaired
  (t/testing "root with no :children key is repaired to canonical tree"
    (let [broken  {:type "root" :vertical-align "center"}
          fixed   (dwt/ensure-valid-text-content broken)]
      (t/is (vector? (:children fixed)))
      (t/is (pos? (count (:children fixed))))
      (t/is (= "center" (:vertical-align fixed))))))

(t/deftest ensure-valid-text-content-empty-paragraph-set-repaired
  (t/testing "paragraph-set with no paragraphs is repaired to canonical tree"
    (let [broken {:type     "root"
                  :children [{:type "paragraph-set" :children []}]}
          fixed  (dwt/ensure-valid-text-content broken)]
      (t/is (= "paragraph" (get-in fixed [:children 0 :children 0 :type])))
      (t/is (= "" (get-in fixed [:children 0 :children 0 :children 0 :text]))))))

(t/deftest ensure-valid-text-content-healthy-tree-unchanged
  (t/testing "a well-formed content is returned unchanged"
    (let [healthy {:type "root"
                   :children [{:type "paragraph-set"
                               :children [{:type "paragraph"
                                           :children [{:text "hello"}]}]}]}
          fixed   (dwt/ensure-valid-text-content healthy)]
      (t/is (= healthy fixed)))))

(t/deftest ensure-valid-text-content-nil-unchanged
  (t/testing "nil content is returned unchanged (no repair)"
    (t/is (nil? (dwt/ensure-valid-text-content nil)))))

(t/deftest ensure-valid-text-content-non-root-unchanged
  (t/testing "a non-root content (e.g. paragraph) is left alone"
    (let [node {:type "paragraph" :children []}]
      (t/is (= node (dwt/ensure-valid-text-content node))))))

;; ---------------------------------------------------------------------------
;; Tests: editor-shape-content (legacy editor commit)
;; ---------------------------------------------------------------------------

(t/deftest editor-shape-content-drops-nil-paragraph-attrs
  (t/testing "a nil :text-decoration left in the paragraph data is dropped"
    (let [exported {:type "root"
                    :children [{:type "paragraph-set"
                                :children [{:type "paragraph"
                                            :key "1gt0a"
                                            :font-family "sourcesanspro"
                                            :text-decoration nil
                                            :typography-ref-id nil
                                            :children [{:text "hello"
                                                        :font-family "sourcesanspro"}]}]}]}
          shape    {:content {:type "root" :vertical-align "center" :children []}}
          content  (dwt/editor-shape-content exported shape)
          para     (get-in content [:children 0 :children 0])]
      (t/is (ctst/valid-content? content))
      (t/is (not (contains? para :text-decoration)))
      (t/is (= "sourcesanspro" (:font-family para)))
      (t/is (= "center" (:vertical-align content))))))

;; ---------------------------------------------------------------------------
;; Tests: merge-live-text-dimensions (Design tab / edition outline)
;; ---------------------------------------------------------------------------

(t/deftest merge-live-text-dimensions-auto-width-uses-live-axes
  (t/testing "auto-width takes live width and height"
    (let [selrect {:width 0.01 :height 0.01}
          live    {:width 70 :height 17}
          result  (dwt/merge-live-text-dimensions {:grow-type :auto-width} selrect live)]
      (t/is (= 70 (:width result)))
      (t/is (= 17 (:height result))))))

(t/deftest merge-live-text-dimensions-auto-height-keeps-width
  (t/testing "auto-height keeps selrect width and takes live height"
    (let [selrect {:width 300 :height 40}
          live    {:width 120 :height 80}
          result  (dwt/merge-live-text-dimensions {:grow-type :auto-height} selrect live)]
      (t/is (= 300 (:width result)))
      (t/is (= 80 (:height result))))))

(t/deftest merge-live-text-dimensions-fixed-keeps-selrect
  (t/testing "fixed keeps both selrect axes"
    (let [selrect {:width 300 :height 60}
          live    {:width 90 :height 20}
          result  (dwt/merge-live-text-dimensions {:grow-type :fixed} selrect live)]
      (t/is (= 300 (:width result)))
      (t/is (= 60 (:height result))))))

(t/deftest merge-live-text-dimensions-keeps-fill-axes
  (t/testing "auto-width keeps the selrect size on the axes its layout fills"
    (let [selrect {:width 268 :height 300}
          live    {:width 70 :height 17}]
      (t/is (= {:width 268 :height 17}
               (dwt/merge-live-text-dimensions
                {:grow-type :auto-width :layout-item-h-sizing :fill}
                selrect live)))
      (t/is (= {:width 70 :height 300}
               (dwt/merge-live-text-dimensions
                {:grow-type :auto-width :layout-item-v-sizing :fill}
                selrect live)))))
  (t/testing "auto-height keeps the selrect height its layout fills"
    (let [selrect {:width 268 :height 300}
          live    {:width 120 :height 80}]
      (t/is (= {:width 268 :height 300}
               (dwt/merge-live-text-dimensions
                {:grow-type :auto-height :layout-item-v-sizing :fill}
                selrect live))))))

(t/deftest merge-live-text-dimensions-nil-live-falls-back
  (t/testing "nil live map falls back to selrect"
    (let [selrect {:width 50 :height 25}
          result  (dwt/merge-live-text-dimensions {:grow-type :auto-width} selrect nil)]
      (t/is (= 50 (:width result)))
      (t/is (= 25 (:height result)))))
  (t/testing "nil live axes fall back per axis"
    (let [selrect {:width 50 :height 25}
          result  (dwt/merge-live-text-dimensions {:grow-type :auto-width} selrect {:width nil :height nil})]
      (t/is (= 50 (:width result)))
      (t/is (= 25 (:height result)))))
  (t/testing "non-positive live axes do not wipe selrect"
    (let [selrect {:width 50 :height 25}
          result  (dwt/merge-live-text-dimensions {:grow-type :auto-width} selrect {:width 0 :height 0})]
      (t/is (= 50 (:width result)))
      (t/is (= 25 (:height result))))))

;; ---------------------------------------------------------------------------
;; copied-shapes->payload
;; ---------------------------------------------------------------------------

(defn- copied-text
  [id y & spans]
  {:id id
   :type :text
   :x 0
   :y y
   :content {:type "root"
             :children [{:type "paragraph-set"
                         :children [{:type "paragraph"
                                     :children (mapv #(hash-map :text %) spans)}]}]}})

(t/deftest copied-shapes-payload-joins-text-geometry
  (let [top-id    (uuid/next)
        bottom-id (uuid/next)
        origin    {:x 4 :y 2 :box {:width 100 :height 20}}
        data      {:file-id   (uuid/next)
                   :selected  #{bottom-id top-id}
                   :objects   {top-id    (copied-text top-id 0 "a" "b")
                               bottom-id (copied-text bottom-id 50 "c")}}]
    (t/testing "the origins follow the joined paragraphs, nil for texts without geometry"
      (t/is (= {:origins [[nil nil] [origin]]}
               (:geometry (#'dwt/copied-shapes->payload
                           (assoc data :text-geometry {bottom-id {:origins [[origin]]}}))))))
    (t/testing "a copy without geometry gives a payload without it"
      (t/is (not (contains? (#'dwt/copied-shapes->payload data) :geometry))))))

;; ---------------------------------------------------------------------------
;; unformatted-text
;; ---------------------------------------------------------------------------

(defn- copied-shapes-text
  "Clipboard text of a canvas copy of `shapes`, all selected."
  [& shapes]
  (transit/encode-str {:type     :copied-shapes
                       :file-id  (uuid/next)
                       :selected (into #{} (map :id) shapes)
                       :objects  (into {} (map (juxt :id identity)) shapes)}
                      {:type :json-verbose}))

(t/deftest unformatted-text-keeps-plain-text
  (t/is (= "Hello\nworld" (dwt/unformatted-text "Hello\nworld"))))

(t/deftest unformatted-text-takes-the-words-of-copied-texts
  (let [top    (copied-text (uuid/next) 0 "Hel" "lo")
        bottom (copied-text (uuid/next) 50 "world")]
    (t/is (= "Hello\nworld" (dwt/unformatted-text (copied-shapes-text bottom top))))))

(t/deftest unformatted-text-is-nil-for-copied-shapes-without-texts
  (let [text (copied-shapes-text {:id (uuid/next) :type :rect :x 0 :y 0})]
    (t/is (nil? (dwt/unformatted-text text)))))

(t/deftest paste-without-formatting-ignores-copied-shapes-without-texts
  (let [text (copied-shapes-text {:id (uuid/next) :type :rect :x 0 :y 0})]
    (t/is (nil? (#'dwt/clipboard->paste {} nil text true)))))

(t/deftest unformatted-text-keeps-invalid-json
  (t/is (= "{not json" (dwt/unformatted-text "{not json"))))

;; ---------------------------------------------------------------------------
;; same-styled-text?
;; ---------------------------------------------------------------------------

(defn- text-content
  "Text content of one paragraph holding `runs`, each a map with `:text`
  and its styles."
  [& runs]
  {:type "root"
   :children [{:type "paragraph-set"
               :children [{:type "paragraph"
                           :key (str (uuid/next))
                           :children (mapv #(assoc % :key (str (uuid/next))) runs)}]}]})

(t/deftest same-styled-text-ignores-node-keys-and-nil-styles
  (t/is (dwt/same-styled-text? (text-content {:text "Hello" :font-weight "400"})
                               (text-content {:text "Hello" :font-weight "400" :font-style nil}))))

(t/deftest same-styled-text-sees-a-style-change-on-the-same-text
  (t/is (not (dwt/same-styled-text? (text-content {:text "Hello" :font-weight "400"})
                                    (text-content {:text "Hello" :font-weight "700"})))))

(t/deftest same-styled-text-sees-a-text-change
  (t/is (not (dwt/same-styled-text? (text-content {:text "Hello" :font-weight "400"})
                                    (text-content {:text "Hello!" :font-weight "400"})))))

(defn- ^:async edit-text-named
  "The name of a text with `name` and the paragraphs of `text` after the
   editor commits \"changed\", asking to rename it after its text."
  [name text]
  (let [file    (-> (cthf/sample-file :file1)
                    (ctho/add-frame-with-text :frame :text "hello world"
                                              :child-params {:name name})
                    (cths/update-shape :text :content
                                       (cthtx/content (mapv (fn [line] [[line]]) (str/lines text)))))
        id      (:id (cths/get-shape file :text))
        content (txt/change-text (:content (cths/get-shape file :text)) "changed")
        state   (await (ths/run-store-promise
                        (ths/setup-store file)
                        [(dwt/update-text-shape-content id content :update-name? true :name "changed")
                         (dwt/update-text-shape-content id content :update-name? true :name "changed"
                                                        :finalize? true)]))]
    (:name (cths/get-shape (ths/get-file-from-state state) :text))))

;; Scenario: the editor commits new text in a text named after its old
;; text. Proves: the name follows the text.
(t/deftest ^:async editing-a-text-named-after-its-text-renames-it
  (t/is (= "changed" (await (edit-text-named "hello world" "hello world")))))

;; Scenario: the editor commits new text in a text of two paragraphs whose
;; name has the line break as it is. Proves: that name follows the text too.
(t/deftest ^:async editing-a-text-named-with-line-breaks-renames-it
  (doseq [name ["hello\nworld" "hello world"]]
    (t/is (= "changed" (await (edit-text-named name "hello\nworld"))))))

;; Scenario: the editor commits new text in a text the user named. Proves:
;; the text keeps its name.
(t/deftest ^:async editing-a-text-with-its-own-name-keeps-it
  (t/is (= "Message" (await (edit-text-named "Message" "hello world")))))

;; Scenario: a text with two paragraphs that no range write has decorated
;; yet. Proves: the letters of the second paragraph count from the start
;; of the text, so a range write there finds them.
(t/deftest range-info-counts-a-second-paragraph-from-the-text-start
  (let [content (txt/change-text (:content (cths/sample-shape :text :type :text)) "Hello\nworld")
        spans   (txt/node-seq txt/is-text-node? (dwt/decorate-range-info content))]
    (t/is (= [[0 5] [6 11]] (mapv (comp (juxt :start :end) meta) spans)))))

(t/deftest a-range-write-reaches-the-second-paragraph-of-a-new-text
  (let [content (txt/change-text (:content (cths/sample-shape :text :type :text)) "Hello\nworld")
        written (-> (dwt/decorate-range-info content)
                    (dwt/split-content-at 6)
                    (dwt/split-content-at 10)
                    (dwt/update-content-range 6 10 {:font-size "20"}))]
    (t/is (= [["Hello" "14"] ["worl" "20"] ["d" "14"]]
             (->> (txt/node-seq txt/is-text-node? written)
                  (mapv (juxt :text :font-size)))))))
