;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.binfile-cleaner-test
  (:require
   [app.binfile.cleaner :as cleaner]
   [app.binfile.v3 :as v3]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.rect :as grc]
   [app.common.json :as json]
   [app.common.math :as mth]
   [app.common.schema :as sm]
   [app.common.types.shape :as cts]
   [app.common.types.shape.shadow :as ctss]
   [app.common.types.shape.text :as ctst]
   [app.common.uuid :as uuid]
   [clojure.data.json :as cjson]
   [clojure.test :as t]))

(defn- clean-v3
  [shape]
  (cleaner/clean-v3-shape-post-decode shape))

(def ^:private shadow-attrs
  {:style :drop-shadow
   :color {:color "#123456" :opacity 0.4
           :ref-id (uuid/custom 8 1) :ref-file (uuid/custom 8 2)}
   :offset-x 1 :offset-y 2 :blur 5 :spread 3})

(t/deftest completes-missing-shadow-fields-with-distinct-identifiers
  (let [shadows [shadow-attrs (assoc shadow-attrs :style :inner-shadow)]
        cleaned (clean-v3 {:type :rect :shadow shadows})
        actual  (:shadow cleaned)
        ids     (mapv :id actual)]
    (t/is (= (mapv #(assoc % :hidden false) shadows)
             (mapv #(dissoc % :id) actual)))
    (t/is (every? ctss/valid-shadow? actual))
    (t/is (every? uuid? ids))
    (t/is (apply distinct? ids))
    (t/is (= cleaned (clean-v3 cleaned)))))

(t/deftest completes-shadow-visibility-without-overwriting-explicit-ids
  (let [shadows [(assoc shadow-attrs :id (uuid/custom 8 3))
                 (assoc shadow-attrs :id nil)]
        actual  (:shadow (clean-v3 {:shadow shadows}))]
    (t/is (= (mapv #(assoc % :hidden false) shadows) actual))))

(t/deftest completes-shadow-identifiers-without-overwriting-explicit-visibility
  (let [shadows [(assoc shadow-attrs :hidden true)
                 (assoc shadow-attrs :hidden false)]
        actual  (:shadow (clean-v3 {:shadow shadows}))]
    (t/is (= shadows (mapv #(dissoc % :id) actual)))
    (t/is (every? (comp uuid? :id) actual))))

(t/deftest preserves-valid-shadows-with-complete-attributes
  (let [shape {:shadow [(assoc shadow-attrs :id (uuid/custom 8 3) :hidden true)
                        (assoc shadow-attrs :id nil :hidden false)]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-invalid-shadows
  (let [shape {:shadow [nil "invalid"
                        (assoc shadow-attrs :hidden nil)
                        (assoc shadow-attrs :id :invalid)
                        (assoc shadow-attrs :blur "invalid")]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest clamps-negative-shadow-blur
  (let [shape   {:shadow [(assoc shadow-attrs :blur -1)]}
        cleaned (clean-v3 shape)]
    (t/is (= 0 (get-in cleaned [:shadow 0 :blur])))
    (t/is (= cleaned (clean-v3 cleaned)))))

(t/deftest does-not-add-shadow-attribute-to-shapes-without-shadows
  (let [shape {:type :rect}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest shared-and-file-gc-cleaners-do-not-complete-shadow-fields
  (let [shape {:shadow [shadow-attrs]}
        path  [:data :pages-index :page :objects :shape]
        file  (assoc-in {} path shape)]
    (t/is (= shape (cleaner/clean-shape-post-decode shape)))
    (t/is (= shape (get-in (cleaner/clean-file file) path)))))

(t/deftest repairs-group-points-from-saved-geometry
  (let [shape {:type :group :name "group" :shapes []
               :x 10.0 :y 20.0 :width 30.0 :height 40.0
               :selrect (grc/make-rect 10.0 20.0 30.0 40.0)
               :transform (gmt/matrix)
               :transform-inverse (gmt/matrix)
               :points nil}
        cleaned (clean-v3 shape)]
    (t/is (= (grc/rect->points (:selrect shape)) (:points cleaned)))
    (t/is (= (dissoc shape :points) (dissoc cleaned :points)))))

(defn- group-with-geometry
  []
  {:type :group :name "nested" :shapes [:child] :masked-group true
   :x 0 :y 0 :width 10 :height 20
   :selrect (grc/make-rect 0 0 10 20)
   :transform (gmt/matrix)
   :transform-inverse (gmt/matrix)})

(t/deftest repairs-transformed-masked-group
  (let [transform (gmt/matrix 0 1 -1 0 0 0)
        shape (assoc (group-with-geometry) :transform transform
                     :transform-inverse (gmt/inverse transform))
        points (:points (clean-v3 shape))]
    (t/is (= [[15.0 5.0] [15.0 15.0] [-5.0 15.0] [-5.0 5.0]]
             (mapv (juxt :x :y) points)))
    (t/is (= shape (dissoc (clean-v3 shape) :points)))))

(t/deftest repairs-skewed-and-flipped-group
  (let [transform (gmt/matrix -1.0 0.0 0.5 1.0 0.0 0.0)
        shape (assoc (group-with-geometry) :transform transform
                     :transform-inverse (gmt/inverse transform))
        expected (:points (cts/setup-rect shape))
        actual (:points (clean-v3 shape))]
    (t/is (= 4 (count actual)))
    (t/is (every? true? (map (fn [a b]
                               (and (mth/close? (:x a) (:x b))
                                    (mth/close? (:y a) (:y b))))
                             expected actual)))))

(t/deftest repairs-flat-geometry-using-minimum-corners
  (let [rect (assoc (grc/make-rect 0.0 0.0 10.0 20.0) :width 0.0 :x2 0.0)
        shape (assoc (group-with-geometry) :selrect rect :width 0)]
    (t/is (= (grc/rect->points rect) (:points (clean-v3 shape))))))

(t/deftest preserves-unrecoverable-group-geometry
  (let [shape (group-with-geometry)]
    (t/is (= (dissoc shape :selrect) (clean-v3 (dissoc shape :selrect))))
    (t/is (= (dissoc shape :transform) (clean-v3 (dissoc shape :transform))))
    (t/is (= (assoc-in shape [:selrect :x2] 99)
             (clean-v3 (assoc-in shape [:selrect :x2] 99))))
    (t/is (= (assoc shape :transform-inverse (gmt/matrix 0 0 0 0 0 0))
             (clean-v3 (assoc shape :transform-inverse (gmt/matrix 0 0 0 0 0 0)))))
    (t/is (= (assoc-in shape [:selrect :width] ##Inf)
             (clean-v3 (assoc-in shape [:selrect :width] ##Inf))))
    (t/is (= (assoc shape :transform (gmt/matrix 0 0 0 0 0 0))
             (clean-v3 (assoc shape :transform (gmt/matrix 0 0 0 0 0 0)))))
    (t/is (= (assoc shape :points [])
             (clean-v3 (assoc shape :points []))))
    (t/is (= (assoc shape :type :rect)
             (clean-v3 (assoc shape :type :rect))))))

(t/deftest repairs-nearly-equal-shape-geometry
  (let [shape (assoc (group-with-geometry) :x 0.0005)]
    (t/is (= 4 (count (:points (clean-v3 shape)))))))

(t/deftest preserves-inconsistent-shape-geometry
  (let [shape (assoc (group-with-geometry) :x 0.01)]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-missing-shape-geometry
  (let [shape (dissoc (group-with-geometry) :height)]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-group-when-inverse-transforms-displace-center
  (let [transform (gmt/matrix 1 0 0 1 1000 -250)
        shape (assoc (group-with-geometry) :transform transform
                     :transform-inverse (gmt/inverse transform))]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest repairs-group-within-center-tolerance
  (let [transform (gmt/matrix 1 0 0 1 0.0005 -0.0005)
        shape (assoc (group-with-geometry) :transform transform
                     :transform-inverse (gmt/inverse transform))]
    (t/is (= 4 (count (:points (clean-v3 shape)))))))

(t/deftest preserves-group-outside-center-tolerance
  (let [transform (gmt/matrix 1 0 0 1 0 0.0011)
        shape (assoc (group-with-geometry) :transform transform
                     :transform-inverse (gmt/inverse transform))]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest file-gc-does-not-repair-group-points
  (let [shape (group-with-geometry)
        file {:data {:pages-index {:page {:objects {:shape shape}}}}}]
    (t/is (= shape (get-in (cleaner/clean-file file)
                           [:data :pages-index :page :objects :shape])))))

(t/deftest repairs-strokes-without-overwriting-explicit-caps
  (let [shape {:type :path
               :strokes [{:stroke-color "#000000" :stroke-cap-round true}
                         {:stroke-width 2 :stroke-cap-round true :stroke-cap-start :square}
                         {:stroke-width 3 :stroke-cap-round true :stroke-cap-end nil}
                         {:stroke-width 4}]}
        expected {:type :path
                  :strokes [{:stroke-color "#000000" :stroke-cap-start :round :stroke-cap-end :round}
                            {:stroke-width 2 :stroke-cap-start :square :stroke-cap-end :round}
                            {:stroke-width 3 :stroke-cap-start :round :stroke-cap-end nil}
                            {:stroke-width 4}]}
        cleaned (clean-v3 shape)]
    (t/is (= expected cleaned))
    (t/is (= cleaned (clean-v3 cleaned)))))

(t/deftest repairs-non-path-shapes-and-leaves-healthy-shapes-alone
  (t/is (= {:type :rect :strokes [{:stroke-width 1 :stroke-cap-start :round :stroke-cap-end :round}]}
           (clean-v3 {:type :rect :strokes [{:stroke-width 1 :stroke-cap-round true}]})))
  (t/is (= {:type :rect} (clean-v3 {:type :rect}))))

(t/deftest unknown-and-non-true-values-remain-invalid
  (let [strokes [{:stroke-width 1 :stroke-cap-round false}
                 {:stroke-width 1 :stroke-cap-round nil}
                 {:stroke-width 1 :stroke-cap-round "true"}
                 {:stroke-width 1 :stroke-cap-round true :unknown true}]
        cleaned (:strokes (clean-v3 {:strokes strokes}))]
    (t/is (= (take 3 strokes) (take 3 cleaned)))
    (t/is (= true (:unknown (last cleaned))))
    (t/is (not-any? (sm/validator cts/schema:stroke-attrs) cleaned))))

(t/deftest json-decoding-preserves-unknown-stroke-key
  (let [raw (cjson/read-str "{\"type\":\"rect\",\"strokes\":[{\"strokeWidth\":1,\"strokeCapRound\":true}]}"
                            :key-fn json/read-kebab-key)
        decoded (v3/decode-shape raw)]
    (t/is (= true (get-in decoded [:strokes 0 :stroke-cap-round])))
    (t/is (= :round (get-in (clean-v3 decoded) [:strokes 0 :stroke-cap-start])))))

(t/deftest file-gc-cleaner-does-not-repair-v3-strokes
  (let [shape {:strokes [{:stroke-width 1 :stroke-cap-round true}]}
        file {:data {:pages-index {:page {:objects {:shape shape}}}}}]
    (t/is (= shape (get-in (cleaner/clean-file file)
                           [:data :pages-index :page :objects :shape])))))

(t/deftest repairs-outside-stroke-alignment
  (let [shape {:type :circle
               :strokes [{:stroke-color "#123456" :stroke-width 2 :stroke-alignment :outside}]}
        expected (assoc-in shape [:strokes 0 :stroke-alignment] :outer)
        cleaned (clean-v3 shape)]
    (t/is (= expected cleaned))
    (t/is (= cleaned (clean-v3 cleaned)))))

(t/deftest repairs-alignment-and-caps-together
  (let [shape {:type :path
               :strokes [{:stroke-color "#000000" :stroke-alignment :outside
                          :stroke-cap-round true :stroke-cap-start :square}
                         {:stroke-color "#123456" :stroke-alignment :inner}]}
        expected {:type :path
                  :strokes [{:stroke-color "#000000" :stroke-alignment :outer
                             :stroke-cap-start :square :stroke-cap-end :round}
                            {:stroke-color "#123456" :stroke-alignment :inner}]}]
    (t/is (= expected (clean-v3 shape)))))

(t/deftest preserves-valid-stroke-alignment
  (let [shape {:strokes [{:stroke-alignment :center}
                         {:stroke-alignment :inner}
                         {:stroke-alignment :outer}]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-absent-stroke-alignment
  (let [shape {:strokes [{:stroke-width 1}]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-nil-stroke-alignment
  (let [shape {:strokes [{:stroke-alignment nil}]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-undecoded-string-alignment
  (let [shape {:strokes [{:stroke-alignment "outside"}]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-unknown-stroke-alignment
  (let [shape {:strokes [{:stroke-alignment :unexpected}]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-malformed-stroke-behavior
  (let [shape {:strokes [nil "invalid"]}]
    (t/is (= (cleaner/clean-shape-post-decode shape) (clean-v3 shape)))))

(t/deftest preserves-extra-invalid-stroke-key
  (let [shape {:strokes [{:stroke-alignment :outside :unknown true}]}
        cleaned (clean-v3 shape)]
    (t/is (= :outer (get-in cleaned [:strokes 0 :stroke-alignment])))
    (t/is (= true (get-in cleaned [:strokes 0 :unknown])))
    (t/is (not ((sm/validator cts/schema:stroke-attrs) (get-in cleaned [:strokes 0]))))))

(t/deftest decodes-outside-alignment-before-cleaning
  (let [raw (cjson/read-str "{\"type\":\"circle\",\"strokes\":[{\"strokeColor\":\"#000000\",\"strokeAlignment\":\"outside\"}]}"
                            :key-fn json/read-kebab-key)
        decoded (v3/decode-shape raw)]
    (t/is (= :outside (get-in decoded [:strokes 0 :stroke-alignment])))
    (t/is (= :outer (get-in (clean-v3 decoded) [:strokes 0 :stroke-alignment])))))

(t/deftest decodes-inside-alignment-before-cleaning
  (let [raw     (cjson/read-str "{\"type\":\"circle\",\"strokes\":[{\"strokeColor\":\"#000000\",\"strokeAlignment\":\"inside\"}]}"
                                :key-fn json/read-kebab-key)
        decoded (v3/decode-shape raw)]
    (t/is (= :inside (get-in decoded [:strokes 0 :stroke-alignment])))
    (t/is (= :inner (get-in (clean-v3 decoded) [:strokes 0 :stroke-alignment])))))

(t/deftest repairs-inside-alignment-with-round-and-butt-caps
  (let [shape    {:type :path
                  :strokes [{:stroke-color "#123456" :stroke-alignment :inside
                             :stroke-cap-round true :stroke-cap-start :butt}]}
        expected {:type :path
                  :strokes [{:stroke-color "#123456" :stroke-alignment :inner
                             :stroke-cap-end :round}]}]
    (t/is (= expected (clean-v3 shape)))))

(t/deftest file-gc-cleaner-does-not-repair-outside-alignment
  (let [shape {:strokes [{:stroke-alignment :outside}]}
        file {:data {:pages-index {:page {:objects {:shape shape}}}}}]
    (t/is (= shape (get-in (cleaner/clean-file file)
                           [:data :pages-index :page :objects :shape])))))

(t/deftest file-gc-cleaner-does-not-repair-inside-alignment
  (let [shape {:strokes [{:stroke-alignment :inside}]}
        file  {:data {:pages-index {:page {:objects {:shape shape}}}}}]
    (t/is (= shape (get-in (cleaner/clean-file file)
                           [:data :pages-index :page :objects :shape])))))

(t/deftest removes-both-butt-caps
  (let [shape {:type :path
               :strokes [{:stroke-color "#123456" :stroke-cap-start :butt :stroke-cap-end :butt}
                         {:stroke-color "#000000" :stroke-cap-start :round}]}
        expected {:type :path
                  :strokes [{:stroke-color "#123456"}
                            {:stroke-color "#000000" :stroke-cap-start :round}]}
        cleaned (clean-v3 shape)]
    (t/is (= expected cleaned))
    (t/is (= cleaned (clean-v3 cleaned)))))

(t/deftest removes-butt-start-preserving-end-marker
  (let [shape {:strokes [{:stroke-cap-start :butt :stroke-cap-end :line-arrow}]}]
    (t/is (= {:strokes [{:stroke-cap-end :line-arrow}]} (clean-v3 shape)))))

(t/deftest removes-butt-end-preserving-start-cap
  (let [shape {:strokes [{:stroke-cap-start :square :stroke-cap-end :butt}]}]
    (t/is (= {:strokes [{:stroke-cap-start :square}]} (clean-v3 shape)))))

(t/deftest respects-explicit-butt-before-repairing-round-caps
  (let [shape {:strokes [{:stroke-cap-start :butt :stroke-cap-round true}]}]
    (t/is (= {:strokes [{:stroke-cap-end :round}]} (clean-v3 shape)))))

(t/deftest removes-both-butt-caps-after-repairing-round
  (let [shape {:strokes [{:stroke-cap-start :butt :stroke-cap-end :butt :stroke-cap-round true}]}]
    (t/is (= {:strokes [{}]} (clean-v3 shape)))))

(t/deftest preserves-explicit-nil-when-repairing-butt-and-round
  (let [shape {:strokes [{:stroke-cap-start nil :stroke-cap-end :butt :stroke-cap-round true}]}]
    (t/is (= {:strokes [{:stroke-cap-start nil}]} (clean-v3 shape)))))

(t/deftest preserves-explicit-nil-caps
  (let [shape {:strokes [{:stroke-cap-start nil :stroke-cap-end nil}]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-unsupported-non-butt-caps
  (let [shape {:strokes [{:stroke-cap-start :unknown :stroke-cap-end "butt"}]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-malformed-strokes-when-repairing-butt
  (let [shape {:strokes [nil "invalid"]}]
    (t/is (= (cleaner/clean-shape-post-decode shape) (clean-v3 shape)))))

(t/deftest preserves-other-invalid-stroke-keys-when-removing-butt
  (let [shape {:strokes [{:stroke-cap-start :butt :unknown true}]}
        cleaned (clean-v3 shape)]
    (t/is (= {:strokes [{:unknown true}]} cleaned))
    (t/is (not ((sm/validator cts/schema:stroke-attrs) (get-in cleaned [:strokes 0]))))))

(t/deftest decodes-butt-caps-before-cleaning
  (let [raw (cjson/read-str "{\"type\":\"path\",\"strokes\":[{\"strokeColor\":\"#000000\",\"strokeCapStart\":\"butt\",\"strokeCapEnd\":\"butt\"}]}"
                            :key-fn json/read-kebab-key)
        decoded (v3/decode-shape raw)
        cleaned (clean-v3 decoded)]
    (t/is (= :butt (get-in decoded [:strokes 0 :stroke-cap-start])))
    (t/is (= :butt (get-in decoded [:strokes 0 :stroke-cap-end])))
    (t/is (not (contains? (get-in cleaned [:strokes 0]) :stroke-cap-start)))
    (t/is (not (contains? (get-in cleaned [:strokes 0]) :stroke-cap-end)))))

(t/deftest file-gc-cleaner-does-not-remove-butt-caps
  (let [shape {:strokes [{:stroke-cap-start :butt :stroke-cap-end :butt}]}
        file {:data {:pages-index {:page {:objects {:shape shape}}}}}]
    (t/is (= shape (get-in (cleaner/clean-file file)
                           [:data :pages-index :page :objects :shape])))))

(def ^:private text-fragment
  {:x 0 :y 0 :width 10 :height 10 :text "Hello" :fills []})

(t/deftest removes-incomplete-text-position-data
  (let [shape {:type :text
               :content {:text "Hello"}
               :position-data [text-fragment (dissoc text-fragment :fills)]}
        cleaned (clean-v3 shape)]
    (t/is (= (dissoc shape :position-data) cleaned))
    (t/is (= cleaned (clean-v3 cleaned)))))

(t/deftest preserves-valid-text-position-data
  (let [shape {:type :text :position-data [text-fragment]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-absent-text-position-data
  (let [shape {:type :text}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-nil-text-position-data
  (let [shape {:type :text :position-data nil}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-empty-text-position-data
  (let [shape {:type :text :position-data []}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest leaves-non-text-position-data-alone
  (let [shape {:type :rect :position-data [(dissoc text-fragment :fills)]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest does-not-repair-explicit-nil-fills
  (let [shape {:type :text :position-data [(assoc text-fragment :fills nil)]}]
    (t/is (= shape (clean-v3 shape)))
    (t/is (not ((sm/validator ctst/schema:position-data) (:position-data shape))))))

(t/deftest does-not-repair-invalid-fills
  (let [shape {:type :text :position-data [(assoc text-fragment :fills "invalid")]}]
    (t/is (= shape (clean-v3 shape)))
    (t/is (not ((sm/validator ctst/schema:position-data) (:position-data shape))))))

(t/deftest does-not-repair-non-vector-position-data
  (let [shape {:type :text :position-data {:text "invalid"}}]
    (t/is (= shape (clean-v3 shape)))
    (t/is (not ((sm/validator ctst/schema:position-data) (:position-data shape))))))

(t/deftest does-not-repair-non-map-fragments-alone
  (let [shape {:type :text :position-data ["invalid"]}]
    (t/is (= shape (clean-v3 shape)))
    (t/is (not ((sm/validator ctst/schema:position-data) (:position-data shape))))))

(t/deftest removes-mixed-invalid-fragments-with-missing-fills
  (let [shape {:type :text :position-data ["invalid" (dissoc text-fragment :fills)]}]
    (t/is (= {:type :text} (clean-v3 shape)))))

(t/deftest file-gc-cleaner-does-not-repair-v3-text
  (let [shape {:type :text :position-data [(dissoc text-fragment :fills)]}
        file {:data {:pages-index {:page {:objects {:shape shape}}}}}]
    (t/is (= shape (get-in (cleaner/clean-file file)
                           [:data :pages-index :page :objects :shape])))))

(def ^:private fill-gradient
  {:type :linear :start-x 0 :start-y 0 :end-x 1 :end-y 1 :width 1
   :stops [{:color "#123456" :offset 0} {:color "#abcdef" :offset 1}]})

(t/deftest prefers-valid-gradient-over-solid-in-mixed-fills
  (let [gradient-fill {:fill-color-gradient fill-gradient :fill-opacity 0.5
                       :fill-color-ref-id (random-uuid) :fill-color-ref-file (random-uuid)}
        solid-fill    {:fill-color "#abcdef"}
        shape         {:type :rect :fills [solid-fill (assoc gradient-fill :fill-color "#123456")]}
        cleaned       (clean-v3 shape)]
    (t/is (= (assoc shape :fills [solid-fill gradient-fill]) cleaned))
    (t/is (= cleaned (clean-v3 cleaned)))))

(t/deftest keeps-solid-when-mixed-gradient-is-nil
  (let [solid {:fill-color "#123456" :fill-opacity 0.5}]
    (t/is (= {:fills [solid]}
             (clean-v3 {:fills [(assoc solid :fill-color-gradient nil)]})))))

(t/deftest keeps-solid-when-mixed-gradient-is-an-empty-map
  (let [solid {:fill-color "#123456"}]
    (t/is (= {:fills [solid]}
             (clean-v3 {:fills [(assoc solid :fill-color-gradient {})]})))))

(t/deftest keeps-solid-when-mixed-gradient-has-explicitly-empty-stops
  (let [solid    {:fill-color "#123456"}
        gradient (assoc fill-gradient :stops [])]
    (t/is (= {:fills [solid]}
             (clean-v3 {:fills [(assoc solid :fill-color-gradient gradient)]})))))

(t/deftest preserves-mixed-fill-with-invalid-solid
  (let [shape {:fills [{:fill-color "invalid" :fill-color-gradient fill-gradient}]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-invalid-solid-with-empty-gradient
  (let [shape {:fills [{:fill-color nil :fill-color-gradient {}}]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-mixed-fill-with-invalid-opacity
  (let [shape {:fills [{:fill-color "#123456" :fill-color-gradient fill-gradient :fill-opacity 2}]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-mixed-fill-with-unknown-attribute-and-empty-gradient
  (let [shape {:fills [{:fill-color "#123456" :fill-color-gradient nil :unknown true}]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-mixed-fill-with-invalid-nonempty-gradient
  (let [gradient (assoc-in fill-gradient [:stops 0 :color] "invalid")
        shape    {:fills [{:fill-color "#123456" :fill-color-gradient gradient}]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-mixed-fill-with-nonempty-gradient-missing-stops
  (let [shape {:fills [{:fill-color "#123456" :fill-color-gradient (dissoc fill-gradient :stops)}]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-mixed-fill-with-malformed-stops
  (let [shape {:fills [{:fill-color "#123456" :fill-color-gradient {:stops nil}}]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-mixed-fill-with-fill-image-key
  (let [shape {:fills [{:fill-color "#123456" :fill-color-gradient fill-gradient :fill-image nil}]}]
    (t/is (= shape (clean-v3 shape)))))

(def ^:private empty-gradient-fill
  {:fill-color-gradient (assoc fill-gradient :stops []) :fill-opacity 0.5})

(t/deftest removes-the-only-empty-gradient-fill
  (let [shape   {:type :rect :fills [empty-gradient-fill]}
        cleaned (clean-v3 shape)]
    (t/is (= (assoc shape :fills []) cleaned))
    (t/is (= cleaned (clean-v3 cleaned)))))

(t/deftest removes-empty-gradient-fill-without-reordering-neighbors
  (let [solid    {:fill-color "#123456"}
        gradient {:fill-color-gradient (update fill-gradient :stops subvec 0 1)}]
    (t/is (= {:fills [solid gradient]}
             (clean-v3 {:fills [solid empty-gradient-fill gradient]})))))

(t/deftest removes-empty-gradient-fill-without-hiding-invalid-neighbor
  (t/is (= {:fills [nil]} (clean-v3 {:fills [nil empty-gradient-fill]}))))

(defn- assert-fill-unchanged
  [fill]
  (let [shape {:fills [fill]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-gradients-without-an-explicitly-empty-stop-vector
  (assert-fill-unchanged {:fill-color-gradient nil})
  (assert-fill-unchanged {:fill-color-gradient {}})
  (assert-fill-unchanged {:fill-color-gradient (dissoc fill-gradient :stops)})
  (assert-fill-unchanged {:fill-color-gradient (assoc fill-gradient :stops nil)})
  (assert-fill-unchanged {:fill-color-gradient (assoc fill-gradient :stops '())})
  (assert-fill-unchanged {:fill-color-gradient (assoc-in fill-gradient [:stops 0 :color] "invalid")}))

(t/deftest preserves-empty-gradient-fill-with-other-invalid-attributes
  (assert-fill-unchanged (assoc empty-gradient-fill :fill-opacity 2))
  (assert-fill-unchanged (assoc empty-gradient-fill :unknown true))
  (assert-fill-unchanged (update empty-gradient-fill :fill-color-gradient dissoc :start-x))
  (assert-fill-unchanged (assoc-in empty-gradient-fill [:fill-color-gradient :start-x] "invalid"))
  (assert-fill-unchanged (assoc-in empty-gradient-fill [:fill-color-gradient :unknown] true)))

(t/deftest preserves-empty-gradient-fill-with-another-paint-key
  (assert-fill-unchanged (assoc empty-gradient-fill :fill-image nil))
  (assert-fill-unchanged (assoc empty-gradient-fill :fill-color "invalid"))
  (assert-fill-unchanged (assoc empty-gradient-fill :fill-color nil)))

(t/deftest preserves-empty-gradient-fill-with-a-reference
  (assert-fill-unchanged (assoc empty-gradient-fill :fill-color-ref-id (random-uuid)))
  (assert-fill-unchanged (assoc empty-gradient-fill :fill-color-ref-id nil))
  (assert-fill-unchanged (assoc empty-gradient-fill :fill-color-ref-file (random-uuid)))
  (assert-fill-unchanged (assoc empty-gradient-fill :fill-color-ref-file nil)))

(t/deftest preserves-nested-text-fills
  (let [fills [{:fill-color "#123456" :fill-color-gradient fill-gradient}
               empty-gradient-fill]
        shape {:type :text
               :content {:fills fills}
               :position-data [(assoc text-fragment :fills fills)]}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest file-gc-cleaner-does-not-repair-mixed-or-empty-gradient-fills
  (let [shape {:fills [{:fill-color "#123456" :fill-color-gradient fill-gradient}
                       empty-gradient-fill]}
        file  {:data {:pages-index {:page {:objects {:shape shape}}}}}]
    (t/is (= file (cleaner/clean-file file)))))

(t/deftest clamps-tiny-negative-layout-padding-to-zero
  (let [shape   {:type :frame
                 :layout-padding {:p1 -2.27e-13 :p2 -1.0e-10 :p3 0 :p4 5}}
        cleaned (clean-v3 shape)]
    (t/is (= {:p1 0 :p2 0 :p3 0 :p4 5} (:layout-padding cleaned)))
    (t/is (= cleaned (clean-v3 cleaned)))))

(t/deftest clamps-tiny-negative-layout-gap-to-zero
  (let [shape   {:type :frame
                 :layout-gap {:row-gap -3.5e-14 :column-gap -0.0001}}
        cleaned (clean-v3 shape)]
    (t/is (= {:row-gap 0 :column-gap 0} (:layout-gap cleaned)))
    (t/is (= cleaned (clean-v3 cleaned)))))

(t/deftest preserves-positive-layout-padding-and-gap
  (let [shape {:type :frame
               :layout-padding {:p1 10 :p2 20 :p3 30 :p4 40}
               :layout-gap {:row-gap 8 :column-gap 16}}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-absent-layout-padding-and-gap
  (let [shape {:type :rect}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest clamps-negative-padding-and-gap-together
  (let [shape   {:type :frame
                 :layout-padding {:p1 -1 :p2 -2 :p3 -3 :p4 -4}
                 :layout-gap {:row-gap -5 :column-gap -6}}
        cleaned (clean-v3 shape)]
    (t/is (= {:p1 0 :p2 0 :p3 0 :p4 0} (:layout-padding cleaned)))
    (t/is (= {:row-gap 0 :column-gap 0} (:layout-gap cleaned)))))

(t/deftest file-gc-cleaner-does-not-clamp-negative-layout-values
  (let [shape {:type :frame
               :layout-padding {:p1 -2.27e-13 :p2 0 :p3 0 :p4 0}
               :layout-gap {:row-gap -1.0e-10 :column-gap 0}}
        file  {:data {:pages-index {:page {:objects {:shape shape}}}}}]
    (t/is (= file (cleaner/clean-file file)))))

(t/deftest preserves-nil-layout-padding-and-gap
  (let [shape {:type :frame :layout-padding nil :layout-gap nil}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-malformed-layout-padding-and-gap
  (let [shape {:type :frame :layout-padding "invalid" :layout-gap 42}]
    (t/is (= shape (clean-v3 shape)))))

(t/deftest preserves-non-number-padding-values
  (let [shape {:type :frame
               :layout-padding {:p1 nil :p2 "abc" :p3 -1 :p4 5}}]
    (t/is (= {:p1 nil :p2 "abc" :p3 0 :p4 5}
             (:layout-padding (clean-v3 shape))))))

(t/deftest preserves-partial-layout-padding-map
  (let [shape {:type :frame :layout-padding {:p1 -1 :p2 10}}]
    (t/is (= {:p1 0 :p2 10} (:layout-padding (clean-v3 shape))))))

(t/deftest normalizes-other-constrained-shape-values
  (let [shadow-id (uuid/custom 8 1)
        blur-id   (uuid/custom 8 2)
        bg-id     (uuid/custom 8 3)
        shape     {:type :rect
                   :r1 -1 :r2 -2 :r3 -3 :r4 -4
                   :layout-item-min-w -5 :layout-item-max-w -6
                   :layout-item-min-h -7 :layout-item-max-h -8
                   :layout-grid-rows [{:type :fixed :value -9}]
                   :layout-grid-columns [{:type :percent :value -10}]
                   :strokes [{:stroke-color "#000000"
                              :stroke-width -11 :stroke-width-top -12
                              :stroke-width-right -13 :stroke-width-bottom -14
                              :stroke-width-left -15}]
                   :shadow [{:id shadow-id :style :drop-shadow
                             :offset-x 0 :offset-y 0 :blur -16 :spread 0
                             :hidden false :color {:color "#000000" :opacity 1}}]
                   :blur {:id blur-id :type :layer-blur :value -17 :hidden false}
                   :background-blur {:id bg-id :type :background-blur :value -18 :hidden false}
                   :exports [{:type :png :scale 0 :suffix ""}]
                   :grids [{:type :square :display true
                            :params {:size 0 :color {:color "#000000" :opacity 1}}}
                           {:type :column :display true
                            :params {:size -19 :color {:color "#000000" :opacity 1}}}]}
        cleaned   (clean-v3 shape)]
    (t/is (every? zero? (map #(get cleaned %) [:r1 :r2 :r3 :r4])))
    (t/is (every? zero? (map #(get cleaned %)
                             [:layout-item-min-w :layout-item-max-w
                              :layout-item-min-h :layout-item-max-h])))
    (t/is (= [0] (mapv :value (:layout-grid-rows cleaned))))
    (t/is (= [0] (mapv :value (:layout-grid-columns cleaned))))
    (t/is (every? zero?
                  (map (first (:strokes cleaned))
                       [:stroke-width :stroke-width-top :stroke-width-right
                        :stroke-width-bottom :stroke-width-left])))
    (t/is (zero? (get-in cleaned [:shadow 0 :blur])))
    (t/is (zero? (get-in cleaned [:blur :value])))
    (t/is (zero? (get-in cleaned [:background-blur :value])))
    (t/is (= 1 (get-in cleaned [:exports 0 :scale])))
    (t/is (= 0.01 (get-in cleaned [:grids 0 :params :size])))
    (t/is (= 1 (get-in cleaned [:grids 1 :params :size])))
    (t/is (= cleaned (clean-v3 cleaned)))))
