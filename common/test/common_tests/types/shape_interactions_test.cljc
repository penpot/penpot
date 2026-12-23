;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.types.shape-interactions-test
  (:require
   [app.common.exceptions :as ex]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes :as gsh]
   [app.common.geom.shapes.bounds :as gsb]
   [app.common.math :as mth]
   [app.common.schema :as sm]
   [app.common.types.shape :as cts]
   [app.common.types.shape.interactions :as ctsi]
   [app.common.uuid :as uuid]
   [clojure.pprint :refer [pprint]]
   [clojure.test :as t]))

(t/deftest set-event-type
  (let [interaction ctsi/default-interaction
        shape       (cts/setup-shape {:type :rect})
        frame       (cts/setup-shape {:type :frame})]

    (t/testing "Set event type unchanged"
      (let [new-interaction
            (ctsi/set-event-type interaction :click shape)]
        (t/is (= :click (:event-type new-interaction)))))

    (t/testing "Set event type changed"
      (let [new-interaction
            (ctsi/set-event-type interaction :mouse-press shape)]
        (t/is (= :mouse-press (:event-type new-interaction)))))

    (t/testing "Set after delay on non-frame"
      (let [result (ex/try!
                    (ctsi/set-event-type interaction :after-delay shape))]
        (t/is (ex/exception? result))))

    (t/testing "Set after delay on frame"
      (let [new-interaction
            (ctsi/set-event-type interaction :after-delay frame)]
        (t/is (= :after-delay (:event-type new-interaction)))
        (t/is (= 600 (:delay new-interaction)))))

    (t/testing "Set after delay with previous data"
      (let [interaction (assoc interaction :delay 300)
            new-interaction
            (ctsi/set-event-type interaction :after-delay frame)]
        (t/is (= :after-delay (:event-type new-interaction)))
        (t/is (= 300 (:delay new-interaction)))))))

(t/deftest set-action-type
  (let [interaction ctsi/default-interaction]

    (t/testing "Set action type unchanged"
      (let [new-interaction
            (ctsi/set-action-type interaction :navigate)]
        (t/is (= :navigate (:action-type new-interaction)))))

    (t/testing "Set action type changed"
      (let [new-interaction
            (ctsi/set-action-type interaction :prev-screen)]
        (t/is (= :prev-screen (:action-type new-interaction)))))

    (t/testing "Set action type navigate"
      (let [interaction {:event-type :click
                         :action-type :prev-screen}
            new-interaction
            (ctsi/set-action-type interaction :navigate)]
        (t/is (= :navigate (:action-type new-interaction)))
        (t/is (nil? (:destination new-interaction)))
        (t/is (= false (:preserve-scroll new-interaction)))))

    (t/testing "Set action type navigate with previous data"
      (let [destination (uuid/next)
            interaction {:event-type      :click
                         :action-type     :prev-screen
                         :destination     destination
                         :preserve-scroll true}
            new-interaction
            (ctsi/set-action-type interaction :navigate)]
        (t/is (= :navigate (:action-type new-interaction)))
        (t/is (= destination (:destination new-interaction)))
        (t/is (= true (:preserve-scroll new-interaction)))))

    (t/testing "Set action type open-overlay"
      (let [new-interaction
            (ctsi/set-action-type interaction :open-overlay)]
        (t/is (= :open-overlay (:action-type new-interaction)))
        (t/is (= :center (:overlay-pos-type new-interaction)))
        (t/is (= (gpt/point 0 0) (:overlay-position new-interaction)))))

    (t/testing "Set action type open-overlay with previous data"
      (let [interaction (assoc interaction :overlay-pos-type :top-left
                               :overlay-position (gpt/point 100 200))
            new-interaction
            (ctsi/set-action-type interaction :open-overlay)]
        (t/is (= :open-overlay (:action-type new-interaction)))
        (t/is (= :top-left (:overlay-pos-type new-interaction)))
        (t/is (= (gpt/point 100 200) (:overlay-position new-interaction)))))

    (t/testing "Set action type toggle-overlay"
      (let [new-interaction
            (ctsi/set-action-type interaction :toggle-overlay)]
        (t/is (= :toggle-overlay (:action-type new-interaction)))
        (t/is (= :center (:overlay-pos-type new-interaction)))
        (t/is (= (gpt/point 0 0) (:overlay-position new-interaction)))))

    (t/testing "Set action type toggle-overlay with previous data"
      (let [interaction (assoc interaction :overlay-pos-type :top-left
                               :overlay-position (gpt/point 100 200))
            new-interaction
            (ctsi/set-action-type interaction :toggle-overlay)]
        (t/is (= :toggle-overlay (:action-type new-interaction)))
        (t/is (= :top-left (:overlay-pos-type new-interaction)))
        (t/is (= (gpt/point 100 200) (:overlay-position new-interaction)))))

    (t/testing "Set action type close-overlay"
      (let [new-interaction
            (ctsi/set-action-type interaction :close-overlay)]
        (t/is (= :close-overlay (:action-type new-interaction)))
        (t/is (nil? (:destination new-interaction)))))

    (t/testing "Set action type close-overlay with previous data"
      (let [destination (uuid/next)
            interaction (assoc interaction :destination destination)
            new-interaction
            (ctsi/set-action-type interaction :close-overlay)]
        (t/is (= :close-overlay (:action-type new-interaction)))
        (t/is (= destination (:destination new-interaction)))))

    (t/testing "Set action type prev-screen"
      (let [new-interaction
            (ctsi/set-action-type interaction :prev-screen)]
        (t/is (= :prev-screen (:action-type new-interaction)))))

    (t/testing "Set action type open-url"
      (let [new-interaction
            (ctsi/set-action-type interaction :open-url)]
        (t/is (= :open-url (:action-type new-interaction)))
        (t/is (= "" (:url new-interaction)))))

    (t/testing "Set action type open-url with previous data"
      (let [interaction (assoc interaction :url "https://example.com")
            new-interaction
            (ctsi/set-action-type interaction :open-url)]
        (t/is (= :open-url (:action-type new-interaction)))
        (t/is (= "https://example.com" (:url new-interaction)))))))

(t/deftest option-delay
  (let [frame (cts/setup-shape {:type :frame})
        i1    ctsi/default-interaction
        i2    (ctsi/set-event-type i1 :after-delay frame)]

    (t/testing "Has delay"
      (t/is (not (ctsi/has-delay i1)))
      (t/is (ctsi/has-delay i2)))

    (t/testing "Set delay"
      (let [new-interaction (ctsi/set-delay i2 1000)]
        (t/is (= 1000 (:delay new-interaction)))))))

(t/deftest option-destination
  (let [destination (uuid/next)
        i1          ctsi/default-interaction
        i2          (ctsi/set-action-type i1 :prev-screen)
        i3          (ctsi/set-action-type i1 :open-overlay)]

    (t/testing "Has destination"
      (t/is (ctsi/has-destination i1))
      (t/is (not (ctsi/has-destination i2))))

    (t/testing "Set destination"
      (let [new-interaction (ctsi/set-destination i1 destination)]
        (t/is (= destination (:destination new-interaction)))
        (t/is (nil? (:overlay-pos-type new-interaction)))
        (t/is (nil? (:overlay-position new-interaction)))))

    (t/testing "Set destination of overlay"
      (let [new-interaction (ctsi/set-destination i3 destination)]
        (t/is (= destination (:destination new-interaction)))
        (t/is (= :center (:overlay-pos-type new-interaction)))
        (t/is (= (gpt/point 0 0) (:overlay-position new-interaction)))))))


(t/deftest option-preserve-scroll
  (let [i1 ctsi/default-interaction
        i2 (ctsi/set-action-type i1 :prev-screen)]

    (t/testing "Has preserve-scroll"
      (t/is (ctsi/has-preserve-scroll i1))
      (t/is (not (ctsi/has-preserve-scroll i2))))

    (t/testing "Set preserve-scroll"
      (let [new-interaction (ctsi/set-preserve-scroll i1 true)]
        (t/is (= true (:preserve-scroll new-interaction)))))))


(t/deftest option-url
  (let [i1 ctsi/default-interaction
        i2 (ctsi/set-action-type i1 :open-url)]

    (t/testing "Has url"
      (t/is (not (ctsi/has-url i1)))
      (t/is (ctsi/has-url i2)))

    (t/testing "Set url"
      (let [new-interaction (ctsi/set-url i2 "https://example.com")]
        (t/is (= "https://example.com" (:url new-interaction)))))))


(t/deftest option-overlay-opts
  (let [base-frame    (-> (cts/setup-shape {:type :frame})
                          (assoc-in [:selrect :width] 100)
                          (assoc-in [:selrect :height] 100))
        overlay-frame (-> (cts/setup-shape {:type :frame})
                          (assoc-in [:selrect :width] 30)
                          (assoc-in [:selrect :height] 20))
        objects       {(:id base-frame) base-frame
                       (:id overlay-frame) overlay-frame}

        i1 ctsi/default-interaction
        i2 (ctsi/set-action-type i1 :open-overlay)
        i3 (-> i1
               (ctsi/set-action-type :open-overlay)
               (ctsi/set-destination (:id overlay-frame)))]

    (t/testing "Has overlay options"
      (t/is (not (ctsi/has-overlay-opts i1)))
      (t/is (ctsi/has-overlay-opts i2)))

    (t/testing "Set overlay-pos-type without destination"
      (let [new-interaction (ctsi/set-overlay-pos-type i2 :top-right base-frame objects)]
        (t/is (= :top-right (:overlay-pos-type new-interaction)))
        (t/is (= (gpt/point 0 0) (:overlay-position new-interaction)))))

    (t/testing "Set overlay-pos-type with destination and auto"
      (let [new-interaction (ctsi/set-overlay-pos-type i3 :bottom-right base-frame objects)]
        (t/is (= :bottom-right (:overlay-pos-type new-interaction)))
        (t/is (= (gpt/point 0 0) (:overlay-position new-interaction)))))

    (t/testing "Set overlay-pos-type with destination and manual"
      (let [new-interaction (ctsi/set-overlay-pos-type i3 :manual base-frame objects)]
        (t/is (= :manual (:overlay-pos-type new-interaction)))
        (t/is (= (gpt/point 35 40) (:overlay-position new-interaction)))))

    (t/testing "Toggle overlay-pos-type"
      (let [new-interaction (ctsi/toggle-overlay-pos-type i3 :center base-frame objects)
            new-interaction-2 (ctsi/toggle-overlay-pos-type new-interaction :center base-frame objects)
            new-interaction-3 (ctsi/toggle-overlay-pos-type new-interaction-2 :top-right base-frame objects)]
        (t/is (= :manual (:overlay-pos-type new-interaction)))
        (t/is (= (gpt/point 35 40) (:overlay-position new-interaction)))
        (t/is (= :center (:overlay-pos-type new-interaction-2)))
        (t/is (= (gpt/point 0 0) (:overlay-position new-interaction-2)))
        (t/is (= :top-right (:overlay-pos-type new-interaction-3)))
        (t/is (= (gpt/point 0 0) (:overlay-position new-interaction-3)))))

    (t/testing "Set overlay-position"
      (let [new-interaction (ctsi/set-overlay-position i3 (gpt/point 50 60))]
        (t/is (= :manual (:overlay-pos-type new-interaction)))
        (t/is (= (gpt/point 50 60) (:overlay-position new-interaction)))))

    (t/testing "Set close-click-outside"
      (let [new-interaction (ctsi/set-close-click-outside i3 true)]
        (t/is (not (:close-click-outside i3)))
        (t/is (:close-click-outside new-interaction))))

    (t/testing "Set background-overlay"
      (let [new-interaction (ctsi/set-background-overlay i3 true)]
        (t/is (not (:background-overlay i3)))
        (t/is (:background-overlay new-interaction))))

    (t/testing "Set relative-to"
      (let [relative-to-id (uuid/random)
            new-interaction (ctsi/set-position-relative-to i3 relative-to-id)]
        (t/is (= relative-to-id (:position-relative-to new-interaction)))))))

(defn setup-selrect [{:keys [x y width height] :as obj}]
  (let [rect    (grc/make-rect x y width height)
        center  (grc/rect->center rect)
        points  (grc/rect->points rect)]
    (-> obj
        (assoc :selrect rect)
        (assoc :points points))))

(t/deftest calc-overlay-position
  (let [base-frame    (cts/setup-shape
                       {:type :frame
                        :width 100
                        :height 100})
        popup         (cts/setup-shape
                       {:type :frame
                        :width 50
                        :height 50
                        :x 10
                        :y 10})
        rect         (cts/setup-shape
                      {:type :rect
                       :width 50
                       :height 50
                       :x 10
                       :y 10})

        overlay-frame (cts/setup-shape
                       {:type :frame
                        :width 30
                        :height 20})

        objects       {(:id base-frame) base-frame
                       (:id popup) popup
                       (:id overlay-frame) overlay-frame}

        frame-offset (gpt/point 5 5)

        interaction (-> ctsi/default-interaction
                        (ctsi/set-action-type :open-overlay)
                        (ctsi/set-destination (:id overlay-frame)))
        interaction-auto (ctsi/set-position-relative-to interaction nil)
        interaction-base-frame (ctsi/set-position-relative-to interaction (:id base-frame))
        interaction-popup (ctsi/set-position-relative-to interaction (:id popup))
        interaction-rect (ctsi/set-position-relative-to interaction (:id rect))]
    (t/testing "Overlay top-left relative to auto"
      (let [i2 (ctsi/set-overlay-pos-type interaction-auto :top-left base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects base-frame base-frame overlay-frame frame-offset)]
        (t/is (= (:x overlay-pos) 0))
        (t/is (= (:y overlay-pos) 0))
        (t/is (= snap-v :top))
        (t/is (= snap-h :left))))

    (t/testing "Overlay top-center relative to auto"
      (let [i2 (ctsi/set-overlay-pos-type interaction-auto :top-center base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects base-frame base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 35))
        (t/is (mth/close? (:y overlay-pos) 0))
        (t/is (= snap-v :top))
        (t/is (= snap-h :center))))

    (t/testing "Overlay top-right relative to auto"
      (let [i2 (ctsi/set-overlay-pos-type interaction-auto :top-right base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects base-frame base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 70))
        (t/is (mth/close? (:y overlay-pos) 0))
        (t/is (= snap-v :top))
        (t/is (= snap-h :right))))

    (t/testing "Overlay bottom-left relative to auto"
      (let [i2 (ctsi/set-overlay-pos-type interaction-auto :bottom-left base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects base-frame base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 0))
        (t/is (mth/close? (:y overlay-pos) 80))
        (t/is (= snap-v :bottom))
        (t/is (= snap-h :left))))

    (t/testing "Overlay bottom-center relative to auto"
      (let [i2 (ctsi/set-overlay-pos-type interaction-auto :bottom-center base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects base-frame base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 35))
        (t/is (mth/close? (:y overlay-pos) 80))
        (t/is (= snap-v :bottom))
        (t/is (= snap-h :center))))

    (t/testing "Overlay bottom-right relative to auto"
      (let [i2 (ctsi/set-overlay-pos-type interaction-auto :bottom-right base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects base-frame base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 70))
        (t/is (mth/close? (:y overlay-pos) 80))
        (t/is (= snap-v :bottom))
        (t/is (= snap-h :right))))

    (t/testing "Overlay center relative to auto"
      (let [i2 (ctsi/set-overlay-pos-type interaction-auto :center base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects base-frame base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 35))
        (t/is (mth/close? (:y overlay-pos) 40))
        (t/is (= snap-v :center))
        (t/is (= snap-h :center))))

    (t/testing "Overlay manual relative to auto"
      (let [i2 (ctsi/set-overlay-pos-type interaction-auto :center base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects base-frame base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 35))
        (t/is (mth/close? (:y overlay-pos) 40))
        (t/is (= snap-v :center))
        (t/is (= snap-h :center))))

    (t/testing "Overlay manual relative to auto"
      (let [i2 (-> interaction-auto
                   (ctsi/set-overlay-pos-type :manual base-frame objects)
                   (ctsi/set-overlay-position (gpt/point 12 62)))
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects base-frame base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 17))
        (t/is (mth/close? (:y overlay-pos) 67))
        (t/is (= snap-v :top))
        (t/is (= snap-h :left))))

    (t/testing "Overlay top-left relative to base-frame"
      (let [i2 (ctsi/set-overlay-pos-type interaction-base-frame :top-left base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects base-frame base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 5))
        (t/is (mth/close? (:y overlay-pos) 5))
        (t/is (= snap-v :top))
        (t/is (= snap-h :left))))

    (t/testing "Overlay top-center relative to base-frame"
      (let [i2 (ctsi/set-overlay-pos-type interaction-base-frame :top-center base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects base-frame base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 40))
        (t/is (mth/close? (:y overlay-pos) 5))
        (t/is (= snap-v :top))
        (t/is (= snap-h :center))))

    (t/testing "Overlay top-right relative to base-frame"
      (let [i2 (ctsi/set-overlay-pos-type interaction-base-frame :top-right base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects base-frame base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 75))
        (t/is (mth/close? (:y overlay-pos) 5))
        (t/is (= snap-v :top))
        (t/is (= snap-h :right))))

    (t/testing "Overlay bottom-left relative to base-frame"
      (let [i2 (ctsi/set-overlay-pos-type interaction-base-frame :bottom-left base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects base-frame base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 5))
        (t/is (mth/close? (:y overlay-pos) 85))
        (t/is (= snap-v :bottom))
        (t/is (= snap-h :left))))

    (t/testing "Overlay bottom-center relative to base-frame"
      (let [i2 (ctsi/set-overlay-pos-type interaction-base-frame :bottom-center base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects base-frame base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 40))
        (t/is (mth/close? (:y overlay-pos) 85))
        (t/is (= snap-v :bottom))
        (t/is (= snap-h :center))))

    (t/testing "Overlay bottom-right relative to base-frame"
      (let [i2 (ctsi/set-overlay-pos-type interaction-base-frame :bottom-right base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects base-frame base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 75))
        (t/is (mth/close? (:y overlay-pos) 85))
        (t/is (= snap-v :bottom))
        (t/is (= snap-h :right))))

    (t/testing "Overlay center relative to base-frame"
      (let [i2 (ctsi/set-overlay-pos-type interaction-base-frame :center base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects base-frame base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 40))
        (t/is (mth/close? (:y overlay-pos) 45))
        (t/is (= snap-v :center))
        (t/is (= snap-h :center))))

    (t/testing "Overlay manual relative to base-frame"
      (let [i2 (-> interaction-base-frame
                   (ctsi/set-overlay-pos-type :manual base-frame objects)
                   (ctsi/set-overlay-position (gpt/point 12 62)))
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects base-frame base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 17))
        (t/is (mth/close? (:y overlay-pos) 67))
        (t/is (= snap-v :top))
        (t/is (= snap-h :left))))

    (t/testing "Overlay top-left relative to popup"
      (let [i2 (ctsi/set-overlay-pos-type interaction-popup :top-left base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects popup base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 15))
        (t/is (mth/close? (:y overlay-pos) 15))
        (t/is (= snap-v :top))
        (t/is (= snap-h :left))))

    (t/testing "Overlay top-center relative to popup"
      (let [i2 (ctsi/set-overlay-pos-type interaction-popup :top-center base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects popup base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 25))
        (t/is (mth/close? (:y overlay-pos) 15))
        (t/is (= snap-v :top))
        (t/is (= snap-h :center))))

    (t/testing "Overlay top-right relative to popup"
      (let [i2 (ctsi/set-overlay-pos-type interaction-popup :top-right base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects popup base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 35))
        (t/is (mth/close? (:y overlay-pos) 15))
        (t/is (= snap-v :top))
        (t/is (= snap-h :right))))

    (t/testing "Overlay bottom-left relative to popup"
      (let [i2 (ctsi/set-overlay-pos-type interaction-popup :bottom-left base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects popup base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 15))
        (t/is (mth/close? (:y overlay-pos) 45))
        (t/is (= snap-v :bottom))
        (t/is (= snap-h :left))))

    (t/testing "Overlay bottom-center relative to popup"
      (let [i2 (ctsi/set-overlay-pos-type interaction-popup :bottom-center base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects popup base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 25))
        (t/is (mth/close? (:y overlay-pos) 45))
        (t/is (= snap-v :bottom))
        (t/is (= snap-h :center))))

    (t/testing "Overlay bottom-right relative to popup"
      (let [i2 (ctsi/set-overlay-pos-type interaction-popup :bottom-right base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects popup base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 35))
        (t/is (mth/close? (:y overlay-pos) 45))
        (t/is (= snap-v :bottom))
        (t/is (= snap-h :right))))

    (t/testing "Overlay center relative to popup"
      (let [i2 (ctsi/set-overlay-pos-type interaction-popup :center base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects popup base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 25))
        (t/is (mth/close? (:y overlay-pos) 30))
        (t/is (= snap-v :center))
        (t/is (= snap-h :center))))

    (t/testing "Overlay manual relative to popup"
      (let [i2 (-> interaction-popup
                   (ctsi/set-overlay-pos-type :manual base-frame objects)
                   (ctsi/set-overlay-position (gpt/point 12 62)))
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects popup base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 27))
        (t/is (mth/close? (:y overlay-pos) 77))
        (t/is (= snap-v :top))
        (t/is (= snap-h :left))))

    (t/testing "Overlay top-left relative to popup"
      (let [i2 (ctsi/set-overlay-pos-type interaction-popup :top-left base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects popup base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 15))
        (t/is (mth/close? (:y overlay-pos) 15))
        (t/is (= snap-v :top))
        (t/is (= snap-h :left))))

    (t/testing "Overlay top-center relative to rect"
      (let [i2 (ctsi/set-overlay-pos-type interaction-rect :top-center base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects rect base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 25))
        (t/is (mth/close? (:y overlay-pos) 15))
        (t/is (= snap-v :top))
        (t/is (= snap-h :center))))

    (t/testing "Overlay top-right relative to rect"
      (let [i2 (ctsi/set-overlay-pos-type interaction-rect :top-right base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects rect base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 35))
        (t/is (mth/close? (:y overlay-pos) 15))
        (t/is (= snap-v :top))
        (t/is (= snap-h :right))))

    (t/testing "Overlay bottom-left relative to rect"
      (let [i2 (ctsi/set-overlay-pos-type interaction-rect :bottom-left base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects rect base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 15))
        (t/is (mth/close? (:y overlay-pos) 45))
        (t/is (= snap-v :bottom))
        (t/is (= snap-h :left))))

    (t/testing "Overlay bottom-center relative to rect"
      (let [i2 (ctsi/set-overlay-pos-type interaction-rect :bottom-center base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects rect base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 25))
        (t/is (mth/close? (:y overlay-pos) 45))
        (t/is (= snap-v :bottom))
        (t/is (= snap-h :center))))

    (t/testing "Overlay bottom-right relative to rect"
      (let [i2 (ctsi/set-overlay-pos-type interaction-rect :bottom-right base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects rect base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 35))
        (t/is (mth/close? (:y overlay-pos) 45))
        (t/is (= snap-v :bottom))
        (t/is (= snap-h :right))))

    (t/testing "Overlay center relative to rect"
      (let [i2 (ctsi/set-overlay-pos-type interaction-rect :center base-frame objects)
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects rect base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 25))
        (t/is (mth/close? (:y overlay-pos) 30))
        (t/is (= snap-v :center))
        (t/is (= snap-h :center))))

    (t/testing "Overlay manual relative to rect"
      (let [i2 (-> interaction-rect
                   (ctsi/set-overlay-pos-type :manual base-frame objects)
                   (ctsi/set-overlay-position (gpt/point 12 62)))
            [overlay-pos [snap-v snap-h]] (ctsi/calc-overlay-position i2 rect objects rect base-frame overlay-frame frame-offset)]
        (t/is (mth/close? (:x overlay-pos) 17))
        (t/is (mth/close? (:y overlay-pos) 67))
        (t/is (= snap-v :top))
        (t/is (= snap-h :left))))))


(t/deftest animation-checks
  (let [i1 ctsi/default-interaction
        i2 (ctsi/set-action-type i1 :open-overlay)
        i3 (ctsi/set-action-type i1 :toggle-overlay)
        i4 (ctsi/set-action-type i1 :close-overlay)
        i5 (ctsi/set-action-type i1 :prev-screen)
        i6 (ctsi/set-action-type i1 :open-url)]

    (t/testing "Has animation?"
      (t/is (ctsi/has-animation? i1))
      (t/is (ctsi/has-animation? i2))
      (t/is (ctsi/has-animation? i3))
      (t/is (ctsi/has-animation? i4))
      (t/is (not (ctsi/has-animation? i5)))
      (t/is (not (ctsi/has-animation? i6))))

    (t/testing "Valid push?"
      (t/is (ctsi/allow-push? (:action-type i1)))
      (t/is (not (ctsi/allow-push? (:action-type i2))))
      (t/is (not (ctsi/allow-push? (:action-type i3))))
      (t/is (not (ctsi/allow-push? (:action-type i4))))
      (t/is (not (ctsi/allow-push? (:action-type i5))))
      (t/is (not (ctsi/allow-push? (:action-type i6)))))))


(t/deftest set-animation-type
  (let [i1 ctsi/default-interaction
        i2 (ctsi/set-animation-type i1 :dissolve)]

    (t/testing "Set animation type nil"
      (let [new-interaction
            (ctsi/set-animation-type i1 nil)]
        (t/is (nil? (-> new-interaction :animation :animation-type)))))

    (t/testing "Set animation type unchanged"
      (let [new-interaction
            (ctsi/set-animation-type i2 :dissolve)]
        (t/is (= :dissolve (-> new-interaction :animation :animation-type)))))

    (t/testing "Set animation type changed"
      (let [new-interaction
            (ctsi/set-animation-type i2 :slide)]
        (t/is (= :slide (-> new-interaction :animation :animation-type)))))

    (t/testing "Set animation type reset"
      (let [new-interaction
            (ctsi/set-animation-type i2 nil)]
        (t/is (nil? (-> new-interaction :animation)))))

    (t/testing "Set animation type dissolve"
      (let [new-interaction
            (ctsi/set-animation-type i1 :dissolve)]
        (t/is (= :dissolve (-> new-interaction :animation :animation-type)))
        (t/is (= 300 (-> new-interaction :animation :duration)))
        (t/is (= :linear (-> new-interaction :animation :easing)))))

    (t/testing "Set animation type dissolve with previous data"
      (let [interaction (assoc i1 :animation {:animation-type :slide
                                              :duration 1000
                                              :easing :ease-out
                                              :way :out
                                              :direction :left
                                              :offset-effect true})
            new-interaction
            (ctsi/set-animation-type interaction :dissolve)]
        (t/is (= :dissolve (-> new-interaction :animation :animation-type)))
        (t/is (= 1000 (-> new-interaction :animation :duration)))
        (t/is (= :ease-out (-> new-interaction :animation :easing)))))

    (t/testing "Set animation type slide"
      (let [new-interaction
            (ctsi/set-animation-type i1 :slide)]
        (t/is (= :slide (-> new-interaction :animation :animation-type)))
        (t/is (= 300 (-> new-interaction :animation :duration)))
        (t/is (= :linear (-> new-interaction :animation :easing)))
        (t/is (= :in (-> new-interaction :animation :way)))
        (t/is (= :right (-> new-interaction :animation :direction)))
        (t/is (= false (-> new-interaction :animation :offset-effect)))))

    (t/testing "Set animation type slide with previous data"
      (let [interaction (assoc i1 :animation {:animation-type :dissolve
                                              :duration 1000
                                              :easing :ease-out
                                              :way :out
                                              :direction :left
                                              :offset-effect true})
            new-interaction
            (ctsi/set-animation-type interaction :slide)]
        (t/is (= :slide (-> new-interaction :animation :animation-type)))
        (t/is (= 1000 (-> new-interaction :animation :duration)))
        (t/is (= :ease-out (-> new-interaction :animation :easing)))
        (t/is (= :out (-> new-interaction :animation :way)))
        (t/is (= :left (-> new-interaction :animation :direction)))
        (t/is (= true (-> new-interaction :animation :offset-effect)))))

    (t/testing "Set animation type push"
      (let [new-interaction
            (ctsi/set-animation-type i1 :push)]
        (t/is (= :push (-> new-interaction :animation :animation-type)))
        (t/is (= 300 (-> new-interaction :animation :duration)))
        (t/is (= :linear (-> new-interaction :animation :easing)))
        (t/is (= :right (-> new-interaction :animation :direction)))))

    (t/testing "Set animation type push with previous data"
      (let [interaction (assoc i1 :animation {:animation-type :slide
                                              :duration 1000
                                              :easing :ease-out
                                              :way :out
                                              :direction :left
                                              :offset-effect true})
            new-interaction
            (ctsi/set-animation-type interaction :push)]
        (t/is (= :push (-> new-interaction :animation :animation-type)))
        (t/is (= 1000 (-> new-interaction :animation :duration)))
        (t/is (= :ease-out (-> new-interaction :animation :easing)))
        (t/is (= :left (-> new-interaction :animation :direction)))))))


(t/deftest smart-animate-has-duration-and-easing-defaults
  (let [interaction (ctsi/set-animation-type ctsi/default-interaction :smart-animate)]
    (t/is (= {:animation-type :smart-animate
              :duration 300
              :easing :ease-out}
             (:animation interaction)))
    (t/is (some? (ctsi/check-interaction interaction)))))

(t/deftest smart-animate-keeps-only-the-options-it-uses
  (let [interaction (-> ctsi/default-interaction
                        (ctsi/set-animation-type :slide)
                        (ctsi/set-duration 1000)
                        (ctsi/set-easing :ease-in)
                        (ctsi/set-animation-type :smart-animate))]
    (t/is (= {:animation-type :smart-animate
              :duration 1000
              :easing :ease-in}
             (:animation interaction)))))

(t/deftest smart-animate-options-can-be-changed
  (let [interaction (-> ctsi/default-interaction
                        (ctsi/set-animation-type :smart-animate)
                        (ctsi/set-duration 450)
                        (ctsi/set-easing :linear))]
    (t/is (= 450 (-> interaction :animation :duration)))
    (t/is (= :linear (-> interaction :animation :easing)))
    (t/is (not (ctsi/has-way? interaction)))
    (t/is (not (ctsi/has-direction? interaction)))
    (t/is (not (ctsi/has-offset-effect? interaction)))
    (t/is (= (:animation interaction)
             (ctsi/invert-direction (:animation interaction))))))

(t/deftest smart-animate-is-only-allowed-when-navigating
  (t/is (ctsi/allowed-animation? :navigate :smart-animate))
  (t/is (not (ctsi/allowed-animation? :open-overlay :smart-animate)))
  (t/is (not (ctsi/allowed-animation? :toggle-overlay :smart-animate)))
  (t/is (not (ctsi/allowed-animation? :close-overlay :smart-animate))))

(t/deftest smart-animate-is-removed-when-the-action-becomes-an-overlay
  (let [interaction (-> ctsi/default-interaction
                        (ctsi/set-animation-type :smart-animate)
                        (ctsi/set-action-type :open-overlay))]
    (t/is (nil? (:animation interaction)))))

(t/deftest smart-animate-can-be-replaced-by-another-animation
  (let [interaction (-> ctsi/default-interaction
                        (ctsi/set-animation-type :smart-animate)
                        (ctsi/set-animation-type :push))]
    (t/is (= :push (-> interaction :animation :animation-type)))
    (t/is (= :right (-> interaction :animation :direction)))
    (t/is (some? (ctsi/check-interaction interaction)))))

(defn- make-scroll-interaction
  []
  (ctsi/set-event-type ctsi/default-interaction
                       :while-scrolling
                       (cts/setup-shape {:type :frame :x 0 :y 0 :width 10 :height 10})))

(t/deftest while-scrolling-is-only-valid-for-boards
  (let [board (cts/setup-shape {:type :frame :x 0 :y 0 :width 10 :height 10})
        rect  (cts/setup-shape {:type :rect :x 0 :y 0 :width 10 :height 10})]
    (t/is (ctsi/valid-event-type-for-shape? board :while-scrolling))
    (t/is (not (ctsi/valid-event-type-for-shape? rect :while-scrolling)))))

(t/deftest while-scrolling-sets-its-own-action-and-options
  (let [interaction (make-scroll-interaction)]
    (t/is (= {:event-type :while-scrolling
              :action-type :animate-to
              :destination nil
              :scroll-start :top
              :scroll-distance 900
              :scroll-pin true
              :animation {:animation-type :smart-animate
                          :duration 1000
                          :easing :linear}}
             interaction))
    (t/is (some? (ctsi/check-interaction interaction)))))

(t/deftest while-scrolling-keeps-the-destination
  (let [board       (cts/setup-shape {:type :frame :x 0 :y 0 :width 10 :height 10})
        destination (uuid/next)
        interaction (-> ctsi/default-interaction
                        (ctsi/set-destination destination)
                        (ctsi/set-event-type :while-scrolling board))]
    (t/is (= destination (:destination interaction)))
    (t/is (= destination (:destination (ctsi/set-event-type interaction :click board))))))

(t/deftest leaving-while-scrolling-goes-back-to-navigate
  (let [board       (cts/setup-shape {:type :frame :x 0 :y 0 :width 10 :height 10})
        interaction (ctsi/set-event-type (make-scroll-interaction) :after-delay board)]
    (t/is (= {:event-type :after-delay
              :action-type :navigate
              :destination nil
              :preserve-scroll false
              :delay 600}
             interaction))
    (t/is (some? (ctsi/check-interaction interaction)))))

(t/deftest scroll-options-can-be-changed
  (let [interaction (-> (make-scroll-interaction)
                        (ctsi/set-scroll-start :enter)
                        (ctsi/set-scroll-distance 400)
                        (ctsi/set-scroll-pin false)
                        (ctsi/set-easing :ease-in-out))]
    (t/is (= :enter (:scroll-start interaction)))
    (t/is (= 400 (:scroll-distance interaction)))
    (t/is (false? (:scroll-pin interaction)))
    (t/is (= :ease-in-out (-> interaction :animation :easing)))
    (t/is (some? (ctsi/check-interaction interaction)))))

(t/deftest scroll-distance-has-to-be-positive
  (t/is (not (sm/validate ctsi/schema:interaction
                          (assoc (make-scroll-interaction) :scroll-distance 0)))))

(t/deftest scroll-and-the-other-actions-do-not-mix
  (t/is (not (sm/validate ctsi/schema:interaction
                          (assoc (make-scroll-interaction) :event-type :click))))
  (t/is (not (sm/validate ctsi/schema:interaction
                          (assoc ctsi/default-interaction :event-type :while-scrolling)))))

(t/deftest scroll-only-uses-smart-animate
  (t/is (ctsi/allowed-animation? :animate-to :smart-animate))
  (t/is (not (ctsi/allowed-animation? :animate-to :dissolve)))
  (t/is (not (ctsi/allowed-animation? :animate-to :push)))
  (t/is (not (ctsi/has-animation? (make-scroll-interaction)))))

(t/deftest scroll-does-not-belong-to-a-flow
  (let [destination (uuid/next)
        interaction (ctsi/set-destination (make-scroll-interaction) destination)]
    (t/is (ctsi/destination? interaction))
    (t/is (not (ctsi/navs-to? interaction destination)))
    (t/is (not (ctsi/flow-origin? [interaction])))))

(t/deftest copies-of-a-scroll-board-go-to-the-copy-of-the-destination
  (let [old         (uuid/next)
        new         (uuid/next)
        interaction (ctsi/set-destination (make-scroll-interaction) old)]
    (t/is (= new (-> (ctsi/remap-interactions [interaction] {old new} {})
                     first
                     :destination)))
    (t/is (empty? (ctsi/remap-interactions [interaction] {} {})))))

(t/deftest allowed-animation
  (let [i1 (ctsi/set-action-type ctsi/default-interaction :open-overlay)
        i2 (ctsi/set-action-type ctsi/default-interaction :close-overlay)
        i3 (ctsi/set-action-type ctsi/default-interaction :toggle-overlay)]

    (t/testing "Cannot use animation push for an overlay action"
      (let [bad-interaction-1 (assoc i1 :animation {:animation-type :push
                                                    :duration 1000
                                                    :easing :ease-out
                                                    :direction :left})
            bad-interaction-2 (assoc i2 :animation {:animation-type :push
                                                    :duration 1000
                                                    :easing :ease-out
                                                    :direction :left})
            bad-interaction-3 (assoc i3 :animation {:animation-type :push
                                                    :duration 1000
                                                    :easing :ease-out
                                                    :direction :left})]
        (t/is (not (ctsi/allowed-animation? (:action-type bad-interaction-1)
                                            (-> bad-interaction-1 :animation :animation-type))))
        (t/is (not (ctsi/allowed-animation? (:action-type bad-interaction-2)
                                            (-> bad-interaction-1 :animation :animation-type))))
        (t/is (not (ctsi/allowed-animation? (:action-type bad-interaction-3)
                                            (-> bad-interaction-1 :animation :animation-type))))))

    (t/testing "Remove animation if moving to an forbidden state"
      (let [interaction (ctsi/set-animation-type ctsi/default-interaction :push)
            new-interaction (ctsi/set-action-type interaction :open-overlay)]
        (t/is (nil? (:animation new-interaction)))))))


(t/deftest option-duration
  (let [i1 ctsi/default-interaction
        i2 (ctsi/set-animation-type ctsi/default-interaction :dissolve)]

    (t/testing "Has duration?"
      (t/is (not (ctsi/has-duration? i1)))
      (t/is (ctsi/has-duration? i2)))

    (t/testing "Set duration"
      (let [new-interaction (ctsi/set-duration i2 1000)]
        (t/is (= 1000 (-> new-interaction :animation :duration)))))))


(t/deftest option-easing
  (let [i1 ctsi/default-interaction
        i2 (ctsi/set-animation-type ctsi/default-interaction :dissolve)]

    (t/testing "Has easing?"
      (t/is (not (ctsi/has-easing? i1)))
      (t/is (ctsi/has-easing? i2)))

    (t/testing "Set easing"
      (let [new-interaction (ctsi/set-easing i2 :ease-in)]
        (t/is (= :ease-in (-> new-interaction :animation :easing)))))))


(t/deftest option-way
  (let [i1 ctsi/default-interaction
        i2 (ctsi/set-animation-type ctsi/default-interaction :slide)
        i3 (ctsi/set-action-type i2 :open-overlay)]

    (t/testing "Has way?"
      (t/is (not (ctsi/has-way? i1)))
      (t/is (ctsi/has-way? i2))
      (t/is (not (ctsi/has-way? i3)))
      (t/is (some? (-> i3 :animation :way)))) ; <- it exists but is ignored

    (t/testing "Set way"
      (let [new-interaction (ctsi/set-way i2 :out)]
        (t/is (= :out (-> new-interaction :animation :way)))))))


(t/deftest option-direction
  (let [i1 ctsi/default-interaction
        i2 (ctsi/set-animation-type ctsi/default-interaction :push)
        i3 (ctsi/set-animation-type ctsi/default-interaction :dissolve)]

    (t/testing "Has direction?"
      (t/is (not (ctsi/has-direction? i1)))
      (t/is (ctsi/has-direction? i2)))

    (t/testing "Set direction"
      (let [new-interaction (ctsi/set-direction i2 :left)]
        (t/is (= :left (-> new-interaction :animation :direction)))))

    (t/testing "Invert direction"
      (let [a-none (:animation i3)
            a-right (:animation i2)
            a-left (assoc a-right :direction :left)
            a-up (assoc a-right :direction :up)
            a-down (assoc a-right :direction :down)

            a-nil' (ctsi/invert-direction nil)
            a-none' (ctsi/invert-direction a-none)
            a-right' (ctsi/invert-direction a-right)
            a-left' (ctsi/invert-direction a-left)
            a-up' (ctsi/invert-direction a-up)
            a-down' (ctsi/invert-direction a-down)]

        (t/is (nil? a-nil'))
        (t/is (nil? (:direction a-none')))
        (t/is (= :left (:direction a-right')))
        (t/is (= :right (:direction a-left')))
        (t/is (= :down (:direction a-up')))
        (t/is (= :up (:direction a-down')))))))

(t/deftest option-offset-effect
  (let [i1 ctsi/default-interaction
        i2 (ctsi/set-animation-type ctsi/default-interaction :slide)
        i3 (ctsi/set-action-type i2 :open-overlay)]

    (t/testing "Has offset-effect"
      (t/is (not (ctsi/has-offset-effect? i1)))
      (t/is (ctsi/has-offset-effect? i2))
      (t/is (not (ctsi/has-offset-effect? i3)))
      (t/is (some? (-> i3 :animation :offset-effect)))) ; <- it exists but is ignored

    (t/testing "Set offset-effect"
      (let [new-interaction (ctsi/set-offset-effect i2 true)]
        (t/is (= true (-> new-interaction :animation :offset-effect)))))))


(t/deftest modify-interactions
  (let [i1 (ctsi/set-action-type ctsi/default-interaction :open-overlay)
        i2 (ctsi/set-action-type ctsi/default-interaction :close-overlay)
        i3 (ctsi/set-action-type ctsi/default-interaction :prev-screen)
        interactions [i1 i2]]

    (t/testing "Add interaction to nil"
      (let [new-interactions (ctsi/add-interaction nil i3)]
        (t/is (= (count new-interactions) 1))
        (t/is (= (:action-type (last new-interactions)) :prev-screen))))

    (t/testing "Add interaction to normal"
      (let [new-interactions (ctsi/add-interaction interactions i3)]
        (t/is (= (count new-interactions) 3))
        (t/is (= (:action-type (last new-interactions)) :prev-screen))))

    (t/testing "Remove interaction"
      (let [new-interactions (ctsi/remove-interaction interactions 0)]
        (t/is (= (count new-interactions) 1))
        (t/is (= (:action-type (last new-interactions)) :close-overlay))))

    (t/testing "Update interaction"
      (let [new-interactions (ctsi/update-interaction interactions 1 #(ctsi/set-action-type % :open-url))]
        (t/is (= (count new-interactions) 2))
        (t/is (= (:action-type (last new-interactions)) :open-url))))

    (t/testing "Remove interaction with an index out of range"
      (t/is (= interactions (ctsi/remove-interaction interactions 2)))
      (t/is (= interactions (ctsi/remove-interaction interactions -1)))
      (t/is (= interactions (ctsi/remove-interaction interactions nil)))
      (t/is (= [] (ctsi/remove-interaction nil 0))))

    (t/testing "Update interaction with an index out of range"
      (let [update-fn #(ctsi/set-action-type % :open-url)]
        (t/is (= interactions (ctsi/update-interaction interactions 2 update-fn)))
        (t/is (= interactions (ctsi/update-interaction interactions -1 update-fn)))
        (t/is (= interactions (ctsi/update-interaction interactions nil update-fn)))
        (t/is (nil? (ctsi/update-interaction nil 0 update-fn)))))))


(t/deftest remap-interactions
  (let [frame1 (cts/setup-shape {:type :frame})
        frame2 (cts/setup-shape {:type :frame})
        frame3 (cts/setup-shape {:type :frame})
        frame4 (cts/setup-shape {:type :frame})
        frame5 (cts/setup-shape {:type :frame})
        frame6 (cts/setup-shape {:type :frame})

        objects {(:id frame3) frame3
                 (:id frame4) frame4
                 (:id frame5) frame5}

        ids-map {(:id frame1) (:id frame4)
                 (:id frame2) (:id frame5)}

        i1 (ctsi/set-destination ctsi/default-interaction (:id frame1))
        i2 (ctsi/set-destination ctsi/default-interaction (:id frame2))
        i3 (ctsi/set-destination ctsi/default-interaction (:id frame3))
        i4 (ctsi/set-destination ctsi/default-interaction nil)
        i5 (ctsi/set-destination ctsi/default-interaction (:id frame6))

        interactions [i1 i2 i3 i4 i5]]

    (t/testing "Remap interactions"
      (let [new-interactions (ctsi/remap-interactions interactions ids-map objects)]
        (t/is (= (count new-interactions) 4))
        (t/is (= (:id frame4) (:destination (get new-interactions 0))))
        (t/is (= (:id frame5) (:destination (get new-interactions 1))))
        (t/is (= (:id frame3) (:destination (get new-interactions 2))))
        (t/is (nil? (:destination (get new-interactions 3))))))

    ;; `nil` interactions is a valid input when a shape has no prototype links yet.
    (t/testing "Remap nil interactions"
      (t/is (nil? (ctsi/remap-interactions nil ids-map objects))))))

(t/deftest destination-predicates
  (let [frame-id            (uuid/next)
        other-frame-id      (uuid/next)
        navigate            (ctsi/set-destination ctsi/default-interaction frame-id)
        open-overlay        (-> ctsi/default-interaction
                                (ctsi/set-action-type :open-overlay)
                                (ctsi/set-destination frame-id))
        close-overlay       (-> ctsi/default-interaction
                                (ctsi/set-action-type :close-overlay)
                                (ctsi/set-destination frame-id))
        prev-screen         (ctsi/set-action-type ctsi/default-interaction :prev-screen)
        navigate-without-id (assoc ctsi/default-interaction :destination nil)]

    ;; These helpers are consumed by flow code, so we verify both capability and exact target checks.
    (t/testing "Destination helpers distinguish optional and concrete targets"
      (t/is (ctsi/destination? navigate))
      (t/is (ctsi/destination? open-overlay))
      (t/is (ctsi/destination? close-overlay))
      (t/is (not (ctsi/destination? navigate-without-id)))
      (t/is (not (ctsi/destination? prev-screen))))

    (t/testing "Destination match helpers are action aware"
      (t/is (ctsi/dest-to? navigate frame-id))
      (t/is (ctsi/dest-to? open-overlay frame-id))
      (t/is (not (ctsi/dest-to? prev-screen frame-id)))
      (t/is (not (ctsi/dest-to? navigate other-frame-id)))
      (t/is (ctsi/navs-to? navigate frame-id))
      (t/is (not (ctsi/navs-to? open-overlay frame-id)))
      (t/is (not (ctsi/navs-to? navigate other-frame-id))))))

(t/deftest collection-predicates
  (let [frame-id       (uuid/next)
        other-frame-id (uuid/next)
        click-nav      (ctsi/set-destination ctsi/default-interaction frame-id)
        delayed-nav    (-> ctsi/default-interaction
                           (assoc :destination frame-id)
                           (assoc :event-type :after-delay)
                           (assoc :delay 600))
        overlay-flow   (-> ctsi/default-interaction
                           (ctsi/set-action-type :open-overlay)
                           (ctsi/set-destination other-frame-id))
        open-url       (-> ctsi/default-interaction
                           (ctsi/set-action-type :open-url)
                           (ctsi/set-url "https://example.com"))
        close-no-dest  (ctsi/set-action-type ctsi/default-interaction :close-overlay)]

    ;; `actionable?` is intentionally narrow: only click interactions should mark the shape as clickable.
    (t/testing "Actionable only considers click events"
      (t/is (ctsi/actionable? [click-nav delayed-nav]))
      (t/is (not (ctsi/actionable? [delayed-nav (assoc overlay-flow :event-type :mouse-enter)])))
      (t/is (nil? (ctsi/actionable? nil))))

    ;; Flow helpers should only report interactions that can continue a prototype flow and have a destination.
    (t/testing "Flow helpers only include destination based interactions"
      (t/is (ctsi/flow-origin? [click-nav open-url]))
      (t/is (ctsi/flow-origin? [overlay-flow close-no-dest click-nav]))
      (t/is (not (ctsi/flow-origin? [open-url close-no-dest])))
      (t/is (ctsi/flow-to? [click-nav overlay-flow] frame-id))
      (t/is (ctsi/flow-to? [click-nav overlay-flow] other-frame-id))
      (t/is (not (ctsi/flow-to? [open-url close-no-dest] frame-id)))
      (t/is (nil? (ctsi/flow-to? nil frame-id))))))

(t/deftest remove-interactions-test
  (let [frame-id      (uuid/next)
        keep-nav      (ctsi/set-destination ctsi/default-interaction frame-id)
        remove-url    (-> ctsi/default-interaction
                          (ctsi/set-action-type :open-url)
                          (ctsi/set-url "https://example.com"))
        remove-prev   (ctsi/set-action-type ctsi/default-interaction :prev-screen)
        interactions  [keep-nav remove-url remove-prev]]

    ;; The helper should preserve vector semantics and normalize an empty result back to nil.
    (t/testing "Remove only matching interactions"
      (let [new-interactions (ctsi/remove-interactions #(= :open-url (:action-type %)) interactions)]
        (t/is (= 2 (count new-interactions)))
        (t/is (= [:navigate :prev-screen] (mapv :action-type new-interactions)))))

    (t/testing "Remove all interactions returns nil"
      (t/is (nil? (ctsi/remove-interactions (constantly true) interactions))))))

(t/deftest validation-guards
  (let [frame            (cts/setup-shape {:type :frame})
        rect             (cts/setup-shape {:type :rect})
        frame-id         (uuid/next)
        overlay-frame    (cts/setup-shape {:type :frame :width 30 :height 20})
        base-frame       (cts/setup-shape {:type :frame :width 100 :height 100})
        objects          {(:id base-frame) base-frame
                          (:id overlay-frame) overlay-frame}
        after-delay      (ctsi/set-event-type ctsi/default-interaction :after-delay frame)
        overlay          (-> ctsi/default-interaction
                             (ctsi/set-action-type :open-overlay)
                             (ctsi/set-destination (:id overlay-frame)))
        open-url         (ctsi/set-action-type ctsi/default-interaction :open-url)
        dissolve         (ctsi/set-animation-type ctsi/default-interaction :dissolve)
        slide            (ctsi/set-animation-type ctsi/default-interaction :slide)
        push             (ctsi/set-animation-type ctsi/default-interaction :push)]

    ;; These checks protect editor state from invalid combinations, so every public mutator should reject bad input.
    (t/testing "Reject invalid event and action updates"
      (t/is (ex/exception? (ex/try! (ctsi/set-event-type ctsi/default-interaction :bad-event rect))))
      (t/is (ex/exception? (ex/try! (ctsi/set-action-type ctsi/default-interaction :bad-action)))))

    (t/testing "Reject invalid delay, destination and preserve-scroll updates"
      (t/is (ex/exception? (ex/try! (ctsi/set-delay ctsi/default-interaction 10))))
      (t/is (ex/exception? (ex/try! (ctsi/set-delay after-delay :bad))))
      (t/is (ex/exception? (ex/try! (ctsi/set-destination (ctsi/set-action-type ctsi/default-interaction :prev-screen) frame-id))))
      (t/is (ex/exception? (ex/try! (ctsi/set-preserve-scroll (ctsi/set-action-type ctsi/default-interaction :prev-screen) true))))
      (t/is (ex/exception? (ex/try! (ctsi/set-preserve-scroll ctsi/default-interaction :bad)))))

    (t/testing "Reject invalid url and overlay option updates"
      (t/is (ex/exception? (ex/try! (ctsi/set-url ctsi/default-interaction "https://example.com"))))
      (t/is (ex/exception? (ex/try! (ctsi/set-url open-url :bad))))
      (t/is (ex/exception? (ex/try! (ctsi/set-overlay-pos-type ctsi/default-interaction :center base-frame objects))))
      (t/is (ex/exception? (ex/try! (ctsi/set-overlay-pos-type overlay :bad base-frame objects))))
      (t/is (ex/exception? (ex/try! (ctsi/toggle-overlay-pos-type ctsi/default-interaction :center base-frame objects))))
      (t/is (ex/exception? (ex/try! (ctsi/toggle-overlay-pos-type overlay :bad base-frame objects))))
      (t/is (ex/exception? (ex/try! (ctsi/set-overlay-position ctsi/default-interaction (gpt/point 1 2)))))
      (t/is (ex/exception? (ex/try! (ctsi/set-overlay-position overlay {:x 1 :y 2}))))
      (t/is (ex/exception? (ex/try! (ctsi/set-close-click-outside ctsi/default-interaction true))))
      (t/is (ex/exception? (ex/try! (ctsi/set-close-click-outside overlay :bad))))
      (t/is (ex/exception? (ex/try! (ctsi/set-background-overlay ctsi/default-interaction true))))
      (t/is (ex/exception? (ex/try! (ctsi/set-background-overlay overlay :bad))))
      (t/is (ex/exception? (ex/try! (ctsi/set-position-relative-to ctsi/default-interaction frame-id))))
      (t/is (ex/exception? (ex/try! (ctsi/set-position-relative-to overlay :bad)))))

    (t/testing "Reject invalid animation updates"
      (t/is (ex/exception? (ex/try! (ctsi/set-animation-type (ctsi/set-action-type ctsi/default-interaction :open-overlay) :push))))
      (t/is (ex/exception? (ex/try! (ctsi/set-animation-type ctsi/default-interaction :bad))))
      (t/is (ex/exception? (ex/try! (ctsi/set-animation-type (ctsi/set-action-type ctsi/default-interaction :prev-screen) :dissolve))))
      (t/is (ex/exception? (ex/try! (ctsi/set-duration ctsi/default-interaction 100))))
      (t/is (ex/exception? (ex/try! (ctsi/set-duration dissolve :bad))))
      (t/is (ex/exception? (ex/try! (ctsi/set-easing ctsi/default-interaction :ease-in))))
      (t/is (ex/exception? (ex/try! (ctsi/set-easing dissolve :bad))))
      (t/is (ex/exception? (ex/try! (ctsi/set-way ctsi/default-interaction :in))))
      (t/is (ex/exception? (ex/try! (ctsi/set-way slide :bad))))
      (t/is (ex/exception? (ex/try! (ctsi/set-direction ctsi/default-interaction :left))))
      (t/is (ex/exception? (ex/try! (ctsi/set-direction push :bad))))
      (t/is (ex/exception? (ex/try! (ctsi/set-offset-effect ctsi/default-interaction true))))
      (t/is (ex/exception? (ex/try! (ctsi/set-offset-effect slide :bad))))
      (t/is (ex/exception? (ex/try! (ctsi/invert-direction {:direction :left})))))))

(t/deftest calc-overlay-position-edge-cases
  (let [root-frame     (cts/setup-shape {:id uuid/zero :type :frame :width 500 :height 500})
        base-frame     (cts/setup-shape {:type :frame :width 120 :height 120 :frame-id uuid/zero})
        popup-frame    (cts/setup-shape {:type :frame :width 80 :height 70 :x 20 :y 15 :frame-id (:id base-frame)})
        trigger        (cts/setup-shape {:type :rect :width 40 :height 30 :x 25 :y 35 :frame-id (:id popup-frame) :parent-id (:id popup-frame)})
        overlay-frame  (cts/setup-shape {:type :frame :width 30 :height 20})
        objects        {uuid/zero root-frame
                        (:id base-frame) base-frame
                        (:id popup-frame) popup-frame
                        (:id trigger) trigger
                        (:id overlay-frame) overlay-frame}
        interaction    (-> ctsi/default-interaction
                           (ctsi/set-action-type :open-overlay)
                           (ctsi/set-destination (:id overlay-frame))
                           (ctsi/set-position-relative-to (:id popup-frame)))
        frame-offset   (gpt/point 7 9)]

    ;; When the destination is missing we should return a harmless fallback instead of trying to measure a nil frame.
    (t/testing "Missing destination frame falls back to origin"
      (let [[overlay-pos snap] (ctsi/calc-overlay-position interaction trigger objects popup-frame base-frame nil frame-offset)]
        (t/is (= (gpt/point 0 0) overlay-pos))
        (t/is (= [:top :left] snap))))

    ;; Manual positions inside nested frames must include the parent frame offset to match the rendered viewport coordinates.
    (t/testing "Nested frame manual positions add parent frame offset"
      (let [manual-interaction (-> interaction
                                   (ctsi/set-overlay-pos-type :manual trigger objects)
                                   (ctsi/set-overlay-position (gpt/point 12 18)))
            [overlay-pos snap] (ctsi/calc-overlay-position manual-interaction trigger objects popup-frame base-frame overlay-frame frame-offset)]
        (t/is (= (gpt/point 59 57) overlay-pos))
        (t/is (= [:top :left] snap))))

    ;; If the trigger itself is a frame, manual coordinates are already expressed in the correct local space and should not be adjusted.
    (t/testing "Frame relative manual positions keep their local coordinates"
      (let [frame-relative (-> interaction
                               (ctsi/set-position-relative-to (:id base-frame))
                               (ctsi/set-overlay-pos-type :manual base-frame objects)
                               (ctsi/set-overlay-position (gpt/point 11 13)))
            [overlay-pos snap] (ctsi/calc-overlay-position frame-relative base-frame objects base-frame base-frame overlay-frame frame-offset)]
        (t/is (= (gpt/point 18 22) overlay-pos))
        (t/is (= [:top :left] snap))))))

(t/deftest calc-overlay-position-ignores-filter-bounds
  ;; Regression for #9048: the overlay position must be computed from the
  ;; destination frame selrect (the visible frame box), not from its
  ;; filter-inflated object bounds. Shadows, blur, strokes or overflowing
  ;; children make get-object-bounds larger than the selrect, which used to
  ;; shift centered/right/bottom overlays by half that extra padding (the
  ;; overlay appeared offset, e.g. "a bit to the left").
  (let [base-frame     (cts/setup-shape {:type :frame :width 100 :height 100})
        overlay-plain  (cts/setup-shape {:type :frame :width 30 :height 20})
        ;; same selrect as overlay-plain, but with a drop shadow that widens
        ;; and heightens its object bounds well beyond the selrect.
        overlay-shadow (-> (cts/setup-shape {:type :frame :width 30 :height 20})
                           (assoc :shadow [{:style :drop-shadow
                                            :offset-x 0 :offset-y 0
                                            :spread 10 :blur 0 :hidden false}]))
        objects        {(:id base-frame) base-frame
                        (:id overlay-plain) overlay-plain
                        (:id overlay-shadow) overlay-shadow}
        frame-offset   (gpt/point 5 5)
        interaction    (-> ctsi/default-interaction
                           (ctsi/set-action-type :open-overlay)
                           (ctsi/set-position-relative-to (:id base-frame)))]

    ;; Precondition: the shadow really does inflate the object bounds, so the
    ;; assertions below are meaningful (otherwise the test would be vacuous).
    (t/is (> (:width (gsb/get-object-bounds objects overlay-shadow))
             (:width (:selrect overlay-shadow))))
    (t/is (> (:height (gsb/get-object-bounds objects overlay-shadow))
             (:height (:selrect overlay-shadow))))

    ;; For every position type that depends on the overlay size, the computed
    ;; position must be identical whether or not the destination frame has a
    ;; bounds-inflating shadow.
    (doseq [pos-type [:center :top-center :top-right :bottom-center :bottom-right]]
      (let [i-plain  (-> interaction
                         (ctsi/set-destination (:id overlay-plain))
                         (ctsi/set-overlay-pos-type pos-type base-frame objects))
            i-shadow (-> interaction
                         (ctsi/set-destination (:id overlay-shadow))
                         (ctsi/set-overlay-pos-type pos-type base-frame objects))
            [pos-plain snap-plain]   (ctsi/calc-overlay-position i-plain base-frame objects base-frame base-frame overlay-plain frame-offset)
            [pos-shadow snap-shadow] (ctsi/calc-overlay-position i-shadow base-frame objects base-frame base-frame overlay-shadow frame-offset)]
        (t/testing (str "overlay position ignores filter bounds for " pos-type)
          (t/is (= pos-plain pos-shadow))
          (t/is (= snap-plain snap-shadow)))))))

(t/deftest normalize-url
  (t/testing "adds http to urls without a scheme, including host:port"
    (t/is (= "http://example.com" (ctsi/normalize-url "example.com")))
    (t/is (= "http://localhost:3000" (ctsi/normalize-url "localhost:3000")))
    (t/is (= "http://example.com:8080/x" (ctsi/normalize-url " example.com:8080/x "))))

  (t/testing "keeps http and https urls"
    (t/is (= "https://a.example" (ctsi/normalize-url "https://a.example")))
    (t/is (= "http://a.example/p?q=1" (ctsi/normalize-url "http://a.example/p?q=1"))))

  (t/testing "rejects other schemes and malformed urls"
    (t/is (nil? (ctsi/normalize-url "javascript:alert(1)")))
    (t/is (nil? (ctsi/normalize-url "mailto:someone@example.com")))
    (t/is (nil? (ctsi/normalize-url "ftp://example.com")))
    (t/is (nil? (ctsi/normalize-url "www.example.com/a b")))
    (t/is (nil? (ctsi/normalize-url "")))
    (t/is (nil? (ctsi/normalize-url nil)))))
