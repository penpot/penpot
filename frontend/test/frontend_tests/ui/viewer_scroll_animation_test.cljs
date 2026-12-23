;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.viewer-scroll-animation-test
  (:require
   [app.common.geom.point :as gpt]
   [app.common.types.shape :as cts]
   [app.common.types.shape.interactions :as ctsi]
   [app.common.uuid :as uuid]
   [app.main.ui.viewer.scroll-animation :as scroll-animation]
   [cljs.test :as t :include-macros true]))

(def ^:private page-id (uuid/custom 1 1))
(def ^:private scene-id (uuid/custom 1 2))
(def ^:private end-id (uuid/custom 1 3))

(defn- make-board
  [id params]
  (cts/setup-shape (merge {:id id :name "Board" :type :frame
                           :x 0 :y 0 :width 400 :height 300}
                          params)))

(defn- make-objects
  []
  (let [scene       (make-board scene-id {:y 1000 :parent-id page-id})
        interaction (-> ctsi/default-interaction
                        (ctsi/set-event-type :while-scrolling scene)
                        (ctsi/set-destination end-id))]
    {page-id  (make-board page-id {:height 3000 :shapes [scene-id]})
     scene-id (assoc scene :interactions [interaction])
     end-id   (make-board end-id {:x 500})}))

(defn- get-ids
  [objects id]
  (map (juxt (comp :id :orig-frame) (comp :id :dest-frame))
       (scroll-animation/get-scenes objects (get objects id))))

(t/deftest the-boards-inside-the-page-can-animate
  (let [objects (make-objects)]
    (t/is (= [[scene-id end-id]] (get-ids objects page-id)))
    (t/is (= [[scene-id end-id]] (get-ids objects scene-id)))
    (t/is (empty? (get-ids objects end-id)))))

(t/deftest without-destination-there-is-nothing-to-animate
  (t/is (empty? (get-ids (dissoc (make-objects) end-id) page-id))))

(t/deftest the-destination-goes-over-the-origin
  (let [objects (make-objects)
        scene   (first (scroll-animation/get-scenes objects (get objects page-id)))]
    (t/is (= (gpt/point 0 1000)
             (scroll-animation/calc-position scene {:x 0 :y 0} {:x 500 :y 0})))
    ;; The viewport of a board with shadow starts before the board
    (t/is (= (gpt/point -10 990)
             (scroll-animation/calc-position scene {:x 0 :y 0} {:x 490 :y -10})))))
