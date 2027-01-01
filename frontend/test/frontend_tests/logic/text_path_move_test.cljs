;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC

(ns frontend-tests.logic.text-path-move-test
  "Moving a text on a curve must move its curve with its box."
  (:require
   [app.common.geom.point :as gpt]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.modifiers :as ctm]
   [app.common.types.path :as path]
   [app.common.types.shape :as cts]
   [app.common.types.text-path :as ctxp]
   [app.main.data.workspace.modifiers :as dwm]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]))

(t/use-fixtures :each
  {:before (fn []
             (cthi/reset-idmap!)
             (thw/setup-wasm-mocks!))
   :after  thw/teardown-wasm-mocks!})

(def ^:private arc
  [{:command :move-to :params {:x 10.0 :y 100.0}}
   {:command :curve-to :params {:c1x 40.0 :c1y 20.0 :c2x 160.0 :c2y 20.0 :x 190.0 :y 100.0}}])

(defn- text-on-path-file
  []
  (let [attrs (-> (cts/setup-shape {:type :text :x 0 :y 0 :width 50 :height 20})
                  (ctxp/attach arc)
                  (dissoc :id :parent-id :frame-id))]
    (cths/add-sample-shape (cthf/sample-file :file1) :text1 attrs)))

(t/deftest moving-a-text-on-path-moves-its-curve
  (t/async
    done
    (let [file       (text-on-path-file)
          text       (cths/get-shape file :text1)
          delta      (gpt/point 30 40)
          store      (ths/setup-store file)
          modif-tree (dwm/create-modif-tree [(:id text)] (ctm/move-modifiers delta))]
      (ths/run-store
       store done [(dwm/apply-wasm-modifiers modif-tree)]
       (fn [state]
         (let [text' (cths/get-shape (ths/get-file-from-state state) :text1)]
           (t/is (= (+ (:x text) 30) (:x text')))
           (t/is (= (path/move-content (get-in text [:text-path :content]) delta)
                    (get-in text' [:text-path :content])))))))))
