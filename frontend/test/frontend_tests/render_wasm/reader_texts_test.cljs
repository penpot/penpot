;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.reader-texts-test
  "The readers lay out with the renderer the texts that their token
  correction leaves without position data."
  (:require
   [app.common.math :as mth]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.render-wasm.reader-texts :as rtx]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]))

(def ^:private stored-data
  [{:x 0 :y 19 :width 42 :height 19 :text "Hello"}])

(defn- page-objects
  "A hug board with a text whose font grew (no position data), a sibling,
  a fixed text without position data and a text that keeps its own."
  []
  (cthi/reset-idmap!)
  (-> (cthf/sample-file :file)
      (ctho/add-frame :board :x 0 :y 0 :width 52 :height 30
                      :layout :flex
                      :layout-flex-dir :row
                      :layout-item-h-sizing :auto
                      :layout-padding-type :multiple
                      :layout-padding {:p1 0 :p2 0 :p3 0 :p4 0}
                      :layout-gap {:row-gap 0 :column-gap 0})
      ;; The last child goes first
      (cths/add-sample-shape :sibling :parent-label :board :x 42 :y 0 :width 10 :height 10)
      (cths/add-sample-shape :grown :parent-label :board :type :text :grow-type :auto-width
                             :x 0 :y 0 :width 42 :height 19)
      (cths/add-sample-shape :fixed :type :text :grow-type :fixed
                             :x 0 :y 100 :width 50 :height 19)
      (cths/add-sample-shape :kept :type :text :grow-type :auto-width
                             :x 0 :y 200 :width 42 :height 19
                             :position-data stored-data)
      (cthf/current-page)
      :objects))

(defn- stub-renderer
  "Renderer that measures every text 82x38 and keeps in `calls` the shapes
  it is given."
  [calls]
  {:set-shapes    (fn [shapes _]
                    (swap! calls update :set conj shapes)
                    (rx/of shapes))
   :measure       (fn [shape]
                    (swap! calls update :measured conj (:id shape))
                    {:width 82 :height 38})
   :position-data (fn [{:keys [selrect]}]
                    [{:x 0 :y 0 :width (:width selrect) :height (:height selrect) :text "Hello"}])})

(t/deftest ^:async the-texts-without-position-data-are-laid-out
  (let [objects  (page-objects)
        calls    (atom {:set [] :measured []})
        objects' (await (async/->promise (rtx/layout-texts objects (stub-renderer calls))))
        grown    (get objects' (cthi/id :grown))
        fixed    (get objects' (cthi/id :fixed))]
    (t/testing "only the texts without position data are laid out"
      (t/is (= #{(cthi/id :grown) (cthi/id :fixed)}
               (into #{} (map :id) (first (:set @calls)))))
      (t/is (= [(cthi/id :grown)] (:measured @calls)) "fixed texts aren't measured")
      (t/is (= stored-data (get-in objects' [(cthi/id :kept) :position-data]))))

    (t/testing "a text that grows takes its measured size and its layout follows"
      (t/is (mth/close? 82 (get-in grown [:selrect :width])))
      (t/is (mth/close? 38 (get-in grown [:selrect :height])))
      (t/is (mth/close? 82 (:x (get objects' (cthi/id :sibling)))))
      (t/is (mth/close? 92 (:width (get objects' (cthi/id :board))))))

    (t/testing "the renderer is given the new size before the position data"
      (t/is (mth/close? 82 (->> (second (:set @calls))
                                (filter #(= (cthi/id :grown) (:id %)))
                                first :selrect :width)))
      (t/is (mth/close? 82 (-> grown :position-data first :width)))
      (t/is (mth/close? 50 (-> fixed :position-data first :width)) "fixed texts keep their box"))))

(t/deftest ^:async without-texts-to-lay-out-the-renderer-is-not-used
  (let [objects (-> (page-objects)
                    (update (cthi/id :grown) assoc :position-data stored-data)
                    (update (cthi/id :fixed) assoc :position-data stored-data))
        calls   (atom {:set [] :measured []})]
    (t/is (identical? objects (await (async/->promise (rtx/layout-texts objects (stub-renderer calls))))))
    (t/is (empty? (:set @calls)))
    (t/is (identical? objects (await (async/->promise (rtx/layout-reader-texts (js/Promise.resolve true) objects {})))))))

(t/deftest ^:async without-the-renderer-the-texts-keep-their-position-data
  (let [objects  (page-objects)
        objects' (await (async/->promise
                         (rtx/layout-reader-texts (js/Promise.resolve false)
                                                  objects
                                                  {(cthi/id :grown) stored-data})))]
    (t/is (= stored-data (get-in objects' [(cthi/id :grown) :position-data])))
    (t/is (= (get objects (cthi/id :fixed)) (get objects' (cthi/id :fixed))))
    (t/is (mth/close? 42 (get-in objects' [(cthi/id :grown) :selrect :width])))))

(t/deftest ^:async without-a-renderer-context-the-texts-keep-their-position-data
  (let [objects  (page-objects)
        objects' (await (async/->promise
                         (rtx/layout-reader-texts (js/Promise.resolve true)
                                                  objects
                                                  {(cthi/id :grown) stored-data}
                                                  (fn [_] (rx/of nil)))))]
    (t/is (= stored-data (get-in objects' [(cthi/id :grown) :position-data])))
    (t/is (= (get objects (cthi/id :fixed)) (get objects' (cthi/id :fixed))))))

(t/deftest ^:async the-layout-waits-for-the-fonts-of-the-texts
  (let [checks (atom 0)]
    (await (async/->promise (rtx/wait-for-fonts #(> (swap! checks inc) 2))))
    (t/is (= 3 @checks) "it waits while the fonts load")))

(t/deftest ^:async a-font-that-does-not-load-ends-the-wait
  (let [checks (atom 0)]
    (await (async/->promise (rtx/wait-for-fonts #(do (swap! checks inc) false) 60)))
    (t/is (<= 3 @checks) "it waits until the longest wait")))
