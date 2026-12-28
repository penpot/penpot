;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC

(ns common-tests.types.text-path-test
  (:require
   [app.common.features :as cfeat]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes :as gsh]
   [app.common.math :as mth]
   [app.common.types.component :as ctk]
   [app.common.types.modifiers :as ctm]
   [app.common.types.path :as path]
   [app.common.types.shape :as cts]
   [app.common.types.text-path :as ctxp]
   [clojure.test :as t]))

(def ^:private arc-content
  [{:command :move-to :params {:x 10.0 :y 100.0}}
   {:command :curve-to :params {:c1x 40.0 :c1y 20.0 :c2x 160.0 :c2y 20.0 :x 190.0 :y 100.0}}])

(defn- text-shape
  []
  (cts/setup-shape {:type :text :x 0 :y 0 :width 50 :height 20}))

(defn- path-shape
  []
  (cts/setup-shape {:type :path :content (path/content arc-content)}))

(defn- text-on-arc
  []
  (ctxp/attach (text-shape) arc-content))

(defn- valid-attrs?
  [shape]
  (try
    (cts/check-shape-attrs shape)
    true
    (catch #?(:clj Exception :cljs :default) _ false)))

(t/deftest attach-sets-text-path-and-curve-box
  (let [shape   (text-on-arc)
        selrect (path/calc-selrect arc-content)]
    (t/is (ctxp/has-text-path? shape))
    (t/is (= 0 (get-in shape [:text-path :start-offset])))
    (t/is (false? (get-in shape [:text-path :flip])))
    (t/is (= :fixed (:grow-type shape)))
    (t/is (= (:x selrect) (:x shape)))
    (t/is (= (:y selrect) (:y shape)))
    (t/is (= (:width selrect) (:width shape)))
    (t/is (= (:height selrect) (:height shape)))))

(t/deftest attach-to-straight-line-keeps-a-non-empty-box
  (let [shape (ctxp/attach (text-shape) [{:command :move-to :params {:x 0.0 :y 10.0}}
                                         {:command :line-to :params {:x 100.0 :y 10.0}}])]
    (t/is (pos? (:height shape)))))

(t/deftest detach-removes-text-path
  (let [shape (ctxp/detach (text-on-arc))]
    (t/is (not (ctxp/has-text-path? shape)))
    (t/is (= :fixed (:grow-type shape)))))

(t/deftest schema-accepts-text-path
  (t/is (valid-attrs? (text-on-arc))))

(t/deftest schema-rejects-start-offset-out-of-range
  (t/is (not (valid-attrs? (assoc-in (text-on-arc) [:text-path :start-offset] 2)))))

(t/deftest move-moves-the-curve
  (let [delta (gpt/point 15 -5)
        moved (gsh/move (text-on-arc) delta)]
    (t/is (= (path/move-content (path/content arc-content) delta)
             (get-in moved [:text-path :content])))))

(t/deftest resize-transforms-the-curve-like-a-path
  (let [text    (text-on-arc)
        path    (path-shape)
        origin  (gpt/point (:x text) (:y text))
        resize  #(gsh/transform-shape % (ctm/resize nil (gpt/point 2 0.5) origin))
        text'   (resize text)
        path'   (resize path)]
    (t/is (= (:content path') (get-in text' [:text-path :content])))))

(t/deftest rotate-transforms-the-curve-like-a-path
  (let [text   (text-on-arc)
        path   (path-shape)
        center (gsh/shape->center text)
        rotate #(gsh/transform-shape % (ctm/rotation-modifiers % center 90))]
    (t/is (= (:content (rotate path))
             (get-in (rotate text) [:text-path :content])))))

(t/deftest text-path-syncs-in-geometry-group
  (t/is (= :geometry-group (ctk/resolve-sync-group :text :text-path))))

(defn- close-rects?
  [a b]
  (and (mth/close? (:x a) (:x b) 0.01)
       (mth/close? (:y a) (:y b) 0.01)
       (mth/close? (:width a) (:width b) 0.01)
       (mth/close? (:height a) (:height b) 0.01)))

(t/deftest local-content-of-unrotated-text-is-the-curve
  (let [shape (text-on-arc)]
    (t/is (= (get-in shape [:text-path :content])
             (ctxp/get-local-content shape)))))

(t/deftest local-content-of-rotated-text-undoes-the-rotation
  (let [shape   (text-on-arc)
        rotated (gsh/transform-shape shape (ctm/rotation-modifiers shape (gsh/shape->center shape) 90))]
    (t/is (close-rects? (path/calc-selrect arc-content)
                        (path/calc-selrect (ctxp/get-local-content rotated))))))

(def ^:private line-content
  [{:command :move-to :params {:x 0.0 :y 0.0}}
   {:command :line-to :params {:x 40.0 :y 30.0}}])

(t/deftest set-content-keeps-offset-and-flip
  (let [shape (-> (text-on-arc)
                  (assoc-in [:text-path :start-offset] 0.25)
                  (assoc-in [:text-path :flip] true)
                  (ctxp/set-content line-content))]
    (t/is (= (path/content line-content) (get-in shape [:text-path :content])))
    (t/is (= 0.25 (get-in shape [:text-path :start-offset])))
    (t/is (true? (get-in shape [:text-path :flip])))
    (t/is (mth/close? 40 (:width shape)))
    (t/is (mth/close? 30 (:height shape)))
    (t/is (valid-attrs? shape))))

(t/deftest curve-shape-is-a-path-with-the-text-id
  (let [text  (text-on-arc)
        curve (ctxp/curve-shape text)]
    (t/is (= :path (:type curve)))
    (t/is (= (:id text) (:id curve)))
    (t/is (= (get-in text [:text-path :content]) (:content curve)))
    (t/is (empty? (:fills curve)))
    (t/is (close-rects? (:selrect text) (:selrect curve)))))

(t/deftest fit-box-holds-the-curve-and-the-text
  (let [shape (ctxp/fit-box (text-on-arc) (grc/make-rect 0 30 250 20))]
    (t/is (close-rects? (grc/make-rect 0 30 250 70) (:selrect shape)))
    (t/is (= (get-in (text-on-arc) [:text-path :content])
             (get-in shape [:text-path :content])))))

(defn- rotated-text-on-arc
  []
  (let [shape (text-on-arc)]
    (gsh/transform-shape shape (ctm/rotation-modifiers shape (gsh/shape->center shape) 30))))

(t/deftest fit-box-of-a-rotated-text-keeps-its-box
  (let [rotated (rotated-text-on-arc)
        fitted  (ctxp/fit-box rotated nil)]
    (t/is (= 30 (:rotation fitted)))
    (t/is (close-rects? (:selrect rotated) (:selrect fitted)))))

(t/deftest fit-box-grows-a-rotated-text-without-turning-it
  (let [fitted (ctxp/fit-box (rotated-text-on-arc) (grc/make-rect 0 30 250 20))]
    (t/is (= 30 (:rotation fitted)))
    (t/is (mth/close? 250 (get-in fitted [:selrect :width]) 0.01))
    (t/is (mth/close? 70 (get-in fitted [:selrect :height]) 0.01))))

(t/deftest fit-box-without-text-bounds-is-the-curve-box
  (t/is (close-rects? (path/calc-selrect arc-content)
                      (:selrect (ctxp/fit-box (text-on-arc) nil)))))

(t/deftest schema-accepts-envelope-mode
  (t/is (valid-attrs? (assoc-in (text-on-arc) [:text-path :mode] :envelope)))
  (t/is (not (valid-attrs? (assoc-in (text-on-arc) [:text-path :mode] :bulge)))))

(t/deftest attach-as-envelope-keeps-only-the-curve-and-mode
  (let [shape (ctxp/attach (text-shape) arc-content :envelope)]
    (t/is (ctxp/envelope? shape))
    (t/is (= {:content (path/content arc-content) :mode :envelope}
             (:text-path shape)))
    (t/is (valid-attrs? shape))
    (t/is (not (ctxp/envelope? (text-on-arc))))))

(t/deftest set-curve-sets-offset-and-flip
  (let [shape (ctxp/set-curve (text-shape) {:content arc-content :start-offset 0.5 :flip true})]
    (t/is (= {:content (path/content arc-content) :start-offset 0.5 :flip true}
             (:text-path shape)))
    (t/is (valid-attrs? shape))))

(t/deftest set-curve-replaces-the-curve-and-mode
  (let [shape (ctxp/set-curve (text-on-arc) {:content line-content :mode :envelope :flip true})]
    (t/is (= {:content (path/content line-content) :mode :envelope}
             (:text-path shape)))
    (t/is (mth/close? 40 (:width shape)))))

(t/deftest envelope-curve-rejects-one-open-subpath
  (t/is (false? (ctxp/envelope-curve? (path/content arc-content)))))

(t/deftest envelope-curve-accepts-two-open-subpaths
  (t/is (true? (ctxp/envelope-curve?
                (path/content
                 [{:command :move-to :params {:x 0.0 :y 0.0}}
                  {:command :line-to :params {:x 100.0 :y 0.0}}
                  {:command :move-to :params {:x 0.0 :y 50.0}}
                  {:command :line-to :params {:x 100.0 :y 50.0}}])))))

(t/deftest envelope-curve-accepts-a-closed-subpath
  (t/is (true? (ctxp/envelope-curve?
                (path/content (conj arc-content {:command :close-path :params {}}))))))

(t/deftest text-on-path-flag-marks-files-with-its-feature
  (t/is (contains? (cfeat/get-enabled-features #{:feature-text-path}) "text/path"))
  (t/is (contains? cfeat/no-migration-features "text/path")))
