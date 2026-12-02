;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-remove-layout-wasm-test
  "Removing a layout clears the layout item data of its children and, with
  render-wasm, measures again the auto-grow texts that took a Fill size."
  (:require
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.main.data.workspace.shape-layout :as dwsl]
   [app.main.data.workspace.undo :as dwu]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]
   [frontend-tests.tokens.helpers.state :as tohs]))

;; The WASM mock measures every text at 100x20.

(t/use-fixtures :each
  {:before (fn []
             (cthi/reset-idmap!)
             (thw/setup-wasm-mocks!))
   :after  thw/teardown-wasm-mocks!})

(defn- add-text
  [file label grow-type attrs]
  (cths/add-sample-shape file label
                         (merge {:type :text
                                 :parent-label :board
                                 :grow-type grow-type
                                 :x 16 :y 0 :width 268 :height 40}
                                attrs)))

(defn- setup-file
  [layout-dir]
  (-> (cthf/sample-file :file1)
      (ctho/add-frame :board
                      :x 0 :y 0 :width 300 :height 300
                      :layout :flex
                      :layout-flex-dir layout-dir)
      (add-text :fill-width :auto-width {:layout-item-h-sizing :fill
                                         :layout-item-margin {:m1 4}
                                         :applied-tokens {:m1 "space.small"}})
      (add-text :fill-height :auto-height {:layout-item-v-sizing :fill})
      (add-text :fix-width :auto-width {:layout-item-h-sizing :fix})
      (add-text :fixed :fixed {:layout-item-h-sizing :fill})
      (cths/add-sample-shape :rect
                             :type :rect
                             :parent-label :board
                             :width 268 :height 40
                             :layout-item-h-sizing :fill)))

(t/deftest fill-auto-grow-text-ids-picks-the-texts-a-fill-axis-sizes
  (let [file    (setup-file :row)
        objects (:objects (cthf/current-page file))]
    (t/is (= #{(cthi/id :fill-width) (cthi/id :fill-height)}
             (set (#'dwsl/fill-auto-grow-text-ids objects [(cthi/id :board)]))))))

(defn- run-remove-layout
  "Removes the board layout, then runs `after` events, and checks the file."
  [after check]
  (t/async
    done
    (let [file  (setup-file :row)
          store (ths/setup-store file)]
      (ths/run-store
       store done (into [(tohs/watch-undo-stack)
                         (dwsl/remove-layout #{(cthi/id :board)})]
                        after)
       (fn [new-state]
         (check (ths/get-file-from-state new-state)))))))

(defn- size
  [file label]
  (let [{:keys [width height]} (cths/get-shape file label)]
    [width height]))

(t/deftest remove-layout-measures-fill-texts-again
  (run-remove-layout
   []
   (fn [file]
     (t/is (nil? (:layout (cths/get-shape file :board))))
     (t/is (= [100 20] (size file :fill-width))
           "the Fill auto-width text takes its measured size")
     (t/is (= [268 20] (size file :fill-height))
           "the Fill auto-height text takes its measured height")
     (t/is (= [268 40] (size file :fix-width))
           "a text without Fill is not resized")
     (t/is (= [268 40] (size file :fixed))
           "a fixed text is not resized")
     (t/is (= [268 40] (size file :rect))
           "other shapes are not resized"))))

(t/deftest remove-layout-clears-the-layout-item-data-of-children
  (run-remove-layout
   []
   (fn [file]
     (let [text (cths/get-shape file :fill-width)]
       (t/is (nil? (:layout-item-h-sizing text)))
       (t/is (nil? (:layout-item-margin text)))
       (t/is (nil? (get-in text [:applied-tokens :m1])))
       (t/is (nil? (:layout-item-h-sizing (cths/get-shape file :rect))))))))

(t/deftest remove-layout-is-undone-in-one-step
  (run-remove-layout
   [dwu/undo]
   (fn [file]
     (let [text (cths/get-shape file :fill-width)]
       (t/is (= :flex (:layout (cths/get-shape file :board))))
       (t/is (= :fill (:layout-item-h-sizing text)))
       (t/is (= "space.small" (get-in text [:applied-tokens :m1])))
       (t/is (= [268 40] (size file :fill-width)))
       (t/is (= [268 40] (size file :fill-height)))))))

(t/deftest remove-layout-is-redone-in-one-step
  (run-remove-layout
   [dwu/undo dwu/redo]
   (fn [file]
     (t/is (nil? (:layout (cths/get-shape file :board))))
     (t/is (nil? (:layout-item-h-sizing (cths/get-shape file :fill-width))))
     (t/is (= [100 20] (size file :fill-width)))
     (t/is (= [268 20] (size file :fill-height))))))

(t/deftest remove-layout-without-wasm-leaves-texts-alone
  (t/async
    done
    (let [file  (setup-file :row)
          store (ths/setup-store file {:renderer :svg})]
      (ths/run-store
       store done [(dwsl/remove-layout #{(cthi/id :board)})]
       (fn [new-state]
         (let [file' (ths/get-file-from-state new-state)]
           (t/is (nil? (:layout (cths/get-shape file' :board))))
           (t/is (= 268 (:width (cths/get-shape file' :fill-width))))
           (t/is (zero? (thw/call-count :get-text-dimensions))
                 "the SVG renderer does not measure through WASM")))))))
