;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.tour-anchor-test
  (:require
   [app.common.geom.rect :as grc]
   [app.common.uuid :as uuid]
   [app.main.data.tours :as dt]
   [app.main.ui.workspace.tours.anchor :as anchor]
   [cljs.test :as t :include-macros true]))

;; A 1600x900 window with a side panel of 300 at each side

(def ^:private window (grc/make-rect 0 0 1600 900))
(def ^:private canvas (grc/make-rect 300 0 1000 900))
(def ^:private card (grc/make-rect 0 0 320 240))

(defn- place
  [placement anchor & {:as params}]
  (anchor/place-card (merge {:placement placement
                             :anchor anchor
                             :host (anchor/get-host anchor canvas nil)
                             :card card
                             :canvas canvas
                             :window window
                             :obstacles []}
                            params)))

(defn- get-card-rect
  [{:keys [x y]}]
  (grc/make-rect x y (:width card) (:height card)))

(defn- covers?
  [position rect]
  (some? (anchor/intersect-rects (get-card-rect position) rect)))

(defn- in-window?
  [position]
  (grc/contains-rect? window (get-card-rect position)))

(t/deftest a-file-anchor-names-the-card-of-that-file
  (let [home-id   (uuid/next)
        design-id (uuid/next)
        places    {:home   {:file-id home-id}
                   :design {:file-id design-id}}]
    (t/is (= (dt/get-file-mark home-id)
             (anchor/get-element-name {:file :home} places)))
    (t/is (= (dt/get-file-mark design-id)
             (anchor/get-element-name {:file :design} places)))
    (t/is (not= (dt/get-file-mark home-id) (dt/get-file-mark design-id)))
    (t/is (nil? (anchor/get-element-name {:file :unknown} places))
          "a place not known yet has no card")
    (t/is (= "stroke-section" (anchor/get-element-name {:element "stroke-section"} places)))
    (t/is (nil? (anchor/get-element-name {:shape :card} places)))
    (t/is (nil? (anchor/get-element-name nil places)))))

(t/deftest card-without-its-anchor-takes-the-corner-that-covers-the-least
  (let [canvas   (grc/make-rect 300 0 800 900)
        geometry {:has-anchor true
                  :window     (grc/make-rect 0 0 1400 900)
                  :canvas     canvas
                  :card       (grc/make-rect 0 0 350 300)}
        place    #(select-keys (anchor/get-position (assoc geometry :obstacles %)) [:x :y])]
    (t/is (= {:x 332 :y 568} (place nil)))
    (t/is (= {:x 718 :y 568} (place [(grc/make-rect 400 700 200 50)])))
    (t/is (= {:x 718 :y 32} (place [(grc/make-rect 400 700 600 50)])))))

(t/deftest card-stands-at-the-preferred-side
  (let [shape (grc/make-rect 760 400 80 60)]
    (t/testing "each side, at the same distance"
      (t/is (= 412 (:x (place :left shape))))
      (t/is (= 868 (:x (place :right shape))))
      (t/is (= 132 (:y (place :top shape))))
      (t/is (= 488 (:y (place :bottom shape)))))
    (t/testing "the side is the one asked for"
      (doseq [side [:left :right :top :bottom]]
        (t/is (= side (:side (place side shape))))
        (t/is (not (covers? (place side shape) shape)))))))

(t/deftest card-aligns-with-its-anchor
  (let [shape (grc/make-rect 760 400 80 60)]
    (doseq [side [:left :right]]
      (t/testing "centred by default"
        (t/is (= 310 (:y (place side shape))))
        (t/is (= 310 (:y (place side shape :align :center)))))
      (t/testing "above the anchor"
        (t/is (= 400 (+ 240 (:y (place side shape :align :end))))))
      (t/testing "below the anchor"
        (t/is (= 460 (:y (place side shape :align :start))))))
    (t/testing "above and below, the card is always centred"
      (t/is (= (place :bottom shape) (place :bottom shape :align :end))))))

(t/deftest card-flips-without-room
  (t/testing "to the opposite side at the edge of the canvas"
    (t/is (= :right (:side (place :left (grc/make-rect 320 400 80 60)))))
    (t/is (= :left (:side (place :right (grc/make-rect 1200 400 80 60)))))
    (t/is (= :bottom (:side (place :top (grc/make-rect 760 20 80 60)))))
    (t/is (= :top (:side (place :bottom (grc/make-rect 760 820 80 60))))))
  (t/testing "to the other axis when both sides are taken"
    (let [banner (grc/make-rect 320 100 960 60)]
      (t/is (= :bottom (:side (place :left banner))))
      (t/is (not (covers? (place :left banner) banner))))))

(t/deftest card-is-clamped-to-the-window-in-both-axes
  (let [top    (place :left (grc/make-rect 900 2 60 20))
        bottom (place :left (grc/make-rect 900 870 60 20))]
    (t/is (= anchor/window-margin (:y top)))
    (t/is (= (- 900 240 anchor/window-margin) (:y bottom)))
    (t/is (in-window? top))
    (t/is (in-window? bottom)))
  (t/testing "a dragged card"
    (t/is (= {:x 12 :y 12}
             (anchor/clamp-position -500 -500 card window)))
    (t/is (= {:x 1268 :y 648}
             (anchor/clamp-position 5000 5000 card window))))
  (t/testing "a card taller than the window keeps its header in view"
    (t/is (= 12 (:y (anchor/clamp-position 100 300 (grc/make-rect 0 0 320 2000) window))))))

(t/deftest card-stays-out-of-the-side-panels
  (t/testing "a control in the middle of the right panel"
    (let [control  (grc/make-rect 1500 300 30 30)
          position (place :left control)]
      (t/is (= :left (:side position)))
      (t/is (= (- 1300 anchor/anchor-gap 320) (:x position)))))
  (t/testing "a control in the left panel, whatever side is asked for"
    (doseq [side [:left :right :top :bottom]]
      (let [position (place side (grc/make-rect 20 300 30 30))]
        (t/is (= :right (:side position)))
        (t/is (= (+ 300 anchor/anchor-gap) (:x position)))))))

(t/deftest card-does-not-cover-the-shape-the-step-works-on
  (let [control (grc/make-rect 1320 300 260 40)]
    (t/testing "it slides along the panel and stays close to it"
      (let [shape    (grc/make-rect 900 250 380 200)
            position (place :left control :obstacles [shape])]
        (t/is (= (- 1300 anchor/anchor-gap 320) (:x position)))
        (t/is (not (covers? position shape)))
        (t/is (in-window? position))))
    (t/testing "it goes past a shape as tall as the canvas"
      (let [shape    (grc/make-rect 1000 0 280 900)
            position (place :left control :obstacles [shape])]
        (t/is (= :left (:side position)))
        (t/is (not (covers? position shape)))))
    (t/testing "with no free place it covers as little as it can"
      (let [shape    (grc/make-rect 300 100 1000 800)
            position (place :left control :obstacles [shape])]
        (t/is (in-window? position))
        (t/is (not (covers? position control)))))))

(t/deftest card-does-not-cover-the-toolbar
  (let [toolbar (grc/make-rect 620 28 360 60)]
    (t/testing "it takes the other side"
      (let [shape (grc/make-rect 760 300 80 60)]
        (t/is (= :top (:side (place :top shape))))
        (t/is (= :bottom (:side (place :top shape :obstacles [toolbar]))))))
    (t/testing "nor another shape of the scene, with no room at the preferred side"
      (let [shape    (grc/make-rect 500 100 400 600)
            badge    (grc/make-rect 950 250 150 150)
            position (place :left shape :obstacles [toolbar badge])]
        (t/is (= :right (:side position)))
        (doseq [rect [toolbar badge shape]]
          (t/is (not (covers? position rect))))))
    (t/testing "it leaves the panel of its anchor for a free place"
      (let [control  (grc/make-rect 1320 472 30 30)
            quote    (grc/make-rect 320 380 560 140)
            page     (grc/make-rect 900 278 390 612)
            toolbar  (grc/make-rect 900 20 390 70)
            position (place :left control :obstacles [toolbar quote page])]
        (t/is (grc/contains-rect? canvas (get-card-rect position)))
        (doseq [rect [toolbar quote page]]
          (t/is (not (covers? position rect))))))))

(t/deftest boards-yield-to-the-shapes-they-hold
  (let [board  (grc/make-rect 400 100 500 600)
        button (grc/make-rect 450 500 200 40)
        badge  (grc/make-rect 880 80 100 100)]
    (t/is (= {:shapes [button badge] :boards [board]}
             (anchor/split-boards [board button badge])))
    (t/testing "the card stands off the board that holds its anchor"
      (let [position (place :right button :boards [board])]
        (t/is (= :right (:side position)))
        (t/is (= (+ 900 anchor/anchor-gap) (:x position)))))
    (t/testing "a board does not push the card away from its side"
      (t/is (= :left (:side (place :left (grc/make-rect 1320 300 260 40)
                                   :boards [(grc/make-rect 900 0 390 900)])))))))

(t/deftest card-stands-beside-the-modal-that-holds-the-anchor
  (let [modal    (grc/make-rect 340 200 400 500)
        field    (grc/make-rect 380 300 320 32)
        position (place :right field
                        :host (anchor/get-host field canvas modal)
                        :obstacles [modal])]
    (t/is (= (+ 740 anchor/anchor-gap) (:x position)))
    (t/is (not (covers? position modal)))))

(t/deftest card-without-a-place-beside-its-anchor
  (let [geometry {:has-anchor true :card card :canvas canvas :window window}
        corner   {:x 332 :y 628}]
    (t/testing "the anchor is not in sight"
      (t/is (= corner (select-keys (anchor/get-position geometry) [:x :y]))))
    (t/testing "the anchor fills the window"
      (let [position (place :left window :host window)]
        (t/is (nil? (:side position)))
        (t/is (= corner (select-keys position [:x :y])))))
    (t/testing "the step has no anchor"
      (t/is (= {:x 640 :y 330}
               (anchor/get-position (assoc geometry :has-anchor false)))))))

(t/deftest card-does-not-cover-an-open-dialog
  (let [dialog   (grc/make-rect 544 250 512 400)
        geometry {:card card :canvas canvas :window window :dialog dialog}
        get-xy   #(select-keys (anchor/get-position %) [:x :y])]
    (t/testing "the step has no anchor"
      (t/is (= {:x (- 544 anchor/anchor-gap 320) :y 330} (get-xy geometry))))
    (t/testing "the anchor is not in sight"
      (t/is (= {:x (- 544 anchor/anchor-gap 320) :y 628}
               (get-xy (assoc geometry :has-anchor true)))))
    (t/testing "the anchor is behind the backdrop"
      (let [control  (grc/make-rect 1500 300 30 30)
            position (anchor/get-position
                      (assoc geometry
                             :has-anchor true
                             :placement :left
                             :anchor control
                             :host (anchor/get-host control canvas nil)
                             :obstacles []))]
        (t/is (not (covers? position dialog)))
        (t/is (in-window? position))))
    (t/testing "the tour is over"
      (let [position (anchor/get-position
                      (assoc geometry :work (grc/make-rect 400 200 800 200)))]
        (t/is (not (covers? position dialog)))
        (t/is (in-window? position))))
    (t/testing "a card already clear of it stays in its usual place"
      (t/is (= {:x 332 :y 628}
               (get-xy (assoc geometry
                              :has-anchor true
                              :dialog (grc/make-rect 544 200 512 300))))))
    (t/testing "a card that grows beside it stays in place"
      (t/is (anchor/fits? (anchor/get-position geometry)
                          (assoc geometry :card (grc/make-rect 0 0 320 400)))))
    (t/testing "once it closes, the card returns to its usual place"
      (t/is (= {:x 640 :y 330} (get-xy (dissoc geometry :dialog))))
      (t/is (= {:x 332 :y 628}
               (get-xy (-> geometry (dissoc :dialog) (assoc :has-anchor true))))))))

(t/deftest card-stands-beside-the-dialog-that-holds-the-anchor
  (let [get-position (fn [dialog field]
                       (anchor/get-position {:has-anchor true
                                             :in-modal true
                                             :placement :right
                                             :anchor field
                                             :host (anchor/get-host field canvas dialog)
                                             :dialog dialog
                                             :card card
                                             :canvas canvas
                                             :window window
                                             :obstacles []}))]
    (t/testing "at the preferred side, aligned with the anchor"
      (let [position (get-position (grc/make-rect 544 250 512 400)
                                   (grc/make-rect 564 300 472 32))]
        (t/is (= {:x (+ 1056 anchor/anchor-gap) :y 196}
                 (select-keys position [:x :y])))))
    (t/testing "closer to it when the whole gap does not fit"
      (let [dialog   (grc/make-rect 345 40 910 820)
            position (get-position dialog (grc/make-rect 400 300 300 32))]
        (t/is (not (covers? position dialog)))
        (t/is (in-window? position))))
    (t/testing "over a dialog as large as the window, but not over the anchor"
      (let [field    (grc/make-rect 400 300 300 32)
            position (get-position window field)]
        (t/is (in-window? position))
        (t/is (not (covers? position field)))))))

(t/deftest card-stays-in-the-window-with-no-room-beside-a-dialog
  (let [geometry {:card card :canvas canvas :window window :dialog window}]
    (t/is (in-window? (anchor/get-position geometry)))
    (t/is (in-window? (anchor/get-position (assoc geometry :has-anchor true))))
    (t/testing "and covers as little of the dialog as it can"
      (t/is (= {:x 12 :y 12}
               (-> (assoc geometry :dialog (grc/make-rect 200 100 1200 800))
                   (anchor/get-position)
                   (select-keys [:x :y])))))))

(t/deftest final-card-stands-under-the-work
  (let [geometry {:card card :canvas canvas :window window}]
    (t/is (= {:x 640 :y 428}
             (anchor/get-position (assoc geometry :work (grc/make-rect 400 200 800 200)))))
    (t/testing "as low as the canvas allows when there is no room"
      (t/is (= {:x 640 :y 648}
               (anchor/get-position (assoc geometry :work (grc/make-rect 400 100 800 700))))))))

(t/deftest card-that-grows-stays-in-place
  (let [shape    (grc/make-rect 760 400 80 60)
        geometry {:anchor shape :card card :canvas canvas :window window :obstacles []}
        position (place :left shape)
        grown    #(assoc geometry :card (grc/make-rect 0 0 320 %))]
    (t/is (anchor/fits? position (grown 400)))
    (t/testing "unless it would leave the window"
      (t/is (not (anchor/fits? position (grown 600)))))
    (t/testing "or cover its anchor"
      (t/is (not (anchor/fits? (place :top shape) (grown 300)))))
    (t/testing "or cover another shape"
      (t/is (not (anchor/fits? position (assoc (grown 400)
                                               :obstacles [(grc/make-rect 420 600 50 50)])))))))

(t/deftest canvas-rects-move-to-window-coordinates
  (let [vbox (grc/make-rect 100 50 500 450)
        rect (anchor/canvas-rect->window (grc/make-rect 200 100 50 25) vbox canvas)]
    (t/is (grc/close-rect? (grc/make-rect 500 100 100 50) rect))))

(t/deftest connector-joins-the-facing-edges
  (let [shape (grc/make-rect 760 400 80 60)]
    (t/testing "from a card at the left"
      (t/is (= {:x1 732 :y1 430 :x2 760 :y2 430}
               (anchor/get-connector (get-card-rect (place :left shape)) shape))))
    (t/testing "from a card below"
      (t/is (= {:x1 800 :y1 488 :x2 800 :y2 460}
               (anchor/get-connector (get-card-rect (place :bottom shape)) shape))))
    (t/testing "only up to 140 pixels"
      (let [at-distance #(anchor/get-connector (get-card-rect {:x (- 760 320 %) :y 310}) shape)]
        (t/is (some? (at-distance 140)))
        (t/is (nil? (at-distance 141)))))
    (t/testing "none when the card was dragged over the anchor"
      (t/is (nil? (anchor/get-connector (get-card-rect {:x 700 :y 380}) shape))))))

(t/deftest geometry-changes-by-half-a-pixel
  (let [geometry {:step-key "a" :anchor (grc/make-rect 10 10 50 50) :card card
                  :canvas canvas :window window :obstacles []}
        moved    #(assoc geometry :anchor (grc/make-rect % 10 50 50))]
    (t/is (anchor/same-geometry? geometry (moved 10.4)))
    (t/is (not (anchor/same-geometry? geometry (moved 10.5))))
    (t/is (not (anchor/same-geometry? geometry (dissoc geometry :anchor))))
    (t/is (not (anchor/same-geometry? geometry (assoc geometry :step-key "b"))))
    (t/is (not (anchor/same-geometry? geometry (assoc geometry :dialog window))))
    (t/is (not (anchor/same-geometry? nil geometry)))))
