;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.binfile-cleaner-test
  (:require
   [app.binfile.cleaner :as cleaner]
   [app.binfile.v3 :as v3]
   [app.common.files.changes :as cpc]
   [app.common.files.revision-replay :as replay]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.rect :as grc]
   [app.common.json :as json]
   [app.common.math :as mth]
   [app.common.schema :as sm]
   [app.common.transit :as transit]
   [app.common.types.file :as ctf]
   [app.common.types.shape :as cts]
   [app.common.types.shape.shadow :as ctss]
   [app.common.types.shape.text :as ctst]
   [app.common.uuid :as uuid]
   [app.features.file-revisions :as frev]
   [app.storage :as sto]
   [app.util.blob :as blob]
   [app.util.pointer-map :as pmap]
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
                        (assoc shadow-attrs :blur -1)]}]
    (t/is (= shape (clean-v3 shape)))))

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

(defn- make-clean-file
  []
  (let [file-id (uuid/next)]
    {:id file-id :revn 12 :vern 0 :data (ctf/make-file-data file-id)}))

(defn- root-path
  [file]
  [:data :pages-index (first (get-in file [:data :pages])) :objects uuid/zero])

(defn- encode-revision
  [file redo]
  (blob/encode {:commits [{:id (uuid/next) :base-revn (:revn file)
                           :undo-group nil :tags [] :redo-changes redo}]}))

(defn- unexpected-read
  [& _]
  (throw (ex-info "Cleaner redo must replay without cleaning or loading data" {})))

(t/deftest emits-only-affected-page-and-stored-component-objects
  (let [file          (make-clean-file)
        page-id       (first (get-in file [:data :pages]))
        component-id  (uuid/next)
        frame-id      (uuid/next)
        clean-id      (uuid/next)
        stored-id     (uuid/next)
        color-id      (uuid/next)
        valid-id      (uuid/next)
        matrix        (gmt/matrix 1 0 0 1 10 20)
        root          (root-path file)
        page-objects  [:data :pages-index page-id :objects]
        stored        [:data :components component-id :objects]
        root-shape    (assoc (get-in file root) :shapes [frame-id clean-id])
        page-shape    (cts/setup-shape {:type :frame :id frame-id :name "Flex frame"
                                        :parent-id uuid/zero :frame-id uuid/zero
                                        :layout :flex :layout-flex-dir :row-reverse
                                        :touched #{:name-group}
                                        :shadow [{:color {:id color-id :color "#123456"}}
                                                 {:color {:color "#345678"}}
                                                 {:color {:id valid-id :color "#567890"}}]})
        stored-shape  (cts/setup-shape {:type :frame :id stored-id :name "Stored frame"
                                        :layout :flex :layout-flex-dir :column-reverse
                                        :svg-transform matrix})
        expected      (-> file
                          (assoc-in root root-shape)
                          (assoc-in (conj page-objects frame-id) page-shape)
                          (assoc-in (conj page-objects clean-id)
                                    (cts/setup-shape {:type :rect :id clean-id :name "Unchanged"
                                                      :parent-id uuid/zero :frame-id uuid/zero}))
                          (assoc-in [:data :components component-id]
                                    {:id component-id :name "Stored component"
                                     :deleted true :main-instance-id stored-id
                                     :objects {stored-id stored-shape}}))
        base          (-> expected
                          (update-in root assoc :parent-id frame-id :frame-id frame-id
                                     :selrect nil :points [])
                          (assoc-in (conj page-objects nil) nil)
                          (update-in (conj page-objects frame-id)
                                     #(-> %
                                          (assoc :layout-flex-dir :reverse-row)
                                          (assoc-in [:shadow 0 :color :id] (str color-id))
                                          (assoc-in [:shadow 1 :color :id] "not a uuid")))
                          (assoc-in (conj stored nil) nil)
                          (update-in (conj stored stored-id) assoc
                                     :layout-flex-dir :reverse-column
                                     :svg-transform (into {} matrix)))
        redo          (cleaner/emit-clean-file-changes base)
        bytes         (encode-revision base redo)
        decoded       (blob/decode bytes)
        result        (replay/apply-revision base decoded)]
    (t/is (= expected (cleaner/clean-file base) result))
    (t/is (= #{[page-id uuid/zero] [page-id frame-id] [page-id nil]
               [component-id stored-id] [component-id nil]}
             (into #{} (map (juxt #(or (:page-id %) (:component-id %)) :id)) redo)))
    (t/is (= 5 (count redo)))
    (t/is (every? #(= :patch-entry (:type %)) redo))
    (t/is (cts/shape? (get-in result root)))
    (t/is (gmt/matrix? (get-in result (conj stored stored-id :svg-transform))))
    (t/is (= redo (:changes (frev/decode-public-projection {:replay-vern 0} bytes 1048576))))
    (t/is (= [] (cleaner/emit-clean-file-changes result)))))

(t/deftest round-trips-a-plain-root-as-a-shape
  (let [expected (make-clean-file)
        root     (root-path expected)
        base     (update-in expected root #(into {} %))
        redo     (cleaner/emit-clean-file-changes base)
        result   (replay/apply-revision base (blob/decode (encode-revision base redo)))]
    (t/is (not (cts/shape? (get-in base root))))
    (t/is (= expected (cleaner/clean-file base) result))
    (t/is (cts/shape? (get-in result root)))
    (t/is (= [{:type :patch-entry :op :replace :page-id (nth root 2) :id uuid/zero
               :value (get-in expected root)}]
             redo))
    (t/is (= [] (cleaner/emit-clean-file-changes result)))))

(defn- assert-shadow-vector-round-trip
  [base object-path unchanged-path shadow]
  (let [redo       (cleaner/emit-clean-file-changes base)
        clean      (cleaner/clean-file base)
        bytes      (encode-revision base redo)
        replayed   (replay/apply-revision base (blob/decode bytes))
        shadow-at  (conj object-path :shadow)
        valid?     (sm/validator ctf/schema:data)]
    (t/is (list? (get-in base shadow-at)))
    (t/is (= [(peek object-path)] (mapv :id redo)))
    (t/is (= [{:shadow [shadow]}] (mapv :set redo)))
    (t/is (= [shadow] (get-in clean shadow-at) (get-in replayed shadow-at)))
    (t/is (vector? (get-in clean shadow-at)))
    (t/is (vector? (get-in replayed shadow-at)))
    (t/is (= (get-in base unchanged-path) (get-in clean unchanged-path) (get-in replayed unchanged-path)))
    (t/is (valid? (:data clean)))
    (t/is (valid? (:data replayed)))
    (t/is (= redo (:changes (frev/decode-public-projection {:replay-vern 0} bytes 1048576))))
    (t/is (= [] (cleaner/emit-clean-file-changes replayed)))))

(defn- make-shadow
  []
  {:id (uuid/next) :style :drop-shadow :offset-x 1 :offset-y 2 :blur 3
   :spread 4 :hidden false :color {:color "#123456" :opacity 0.5}})

(t/deftest emits-only-the-shadow-list-conversion-on-a-page
  (let [file       (make-clean-file)
        page-id    (first (get-in file [:data :pages]))
        objects    [:data :pages-index page-id :objects]
        legacy-id  (uuid/next)
        current-id (uuid/next)
        shadow     (make-shadow)
        rect       (fn [id shadows]
                     (cts/setup-shape {:id id :type :rect :parent-id uuid/zero
                                       :frame-id uuid/zero :shadow shadows}))
        base       (-> file
                       (assoc-in (conj objects uuid/zero :shapes) [legacy-id current-id])
                       (assoc-in (conj objects legacy-id) (rect legacy-id (list shadow)))
                       (assoc-in (conj objects current-id) (rect current-id [shadow])))]
    (assert-shadow-vector-round-trip base (conj objects legacy-id) (conj objects current-id) shadow)))

(t/deftest emits-only-the-shadow-list-conversion-in-a-stored-component
  (let [file         (make-clean-file)
        page-id      (first (get-in file [:data :pages]))
        component-id (uuid/next)
        root-id      (uuid/next)
        child-id     (uuid/next)
        shadow       (make-shadow)
        root         (cts/setup-shape {:id root-id :type :frame :shapes [child-id]
                                       :parent-id uuid/zero :frame-id uuid/zero :shadow [shadow]})
        child        (cts/setup-shape {:id child-id :type :rect :parent-id root-id
                                       :frame-id root-id :shadow (list shadow)})
        path         [:data :components component-id]
        objects      (conj path :objects)
        base         (assoc-in file path {:id component-id :name "Stored" :path "" :deleted true
                                          :main-instance-id root-id :main-instance-page page-id
                                          :objects {root-id root child-id child}})]
    (assert-shadow-vector-round-trip base (conj objects child-id) (conj objects root-id) shadow)))

(t/deftest canonical-root-nil-cleanup-has-a-complete-projection-only-with-proof
  (let [file     (make-clean-file)
        root     (root-path file)
        expected (-> file
                     (assoc-in [:data :options :legacy-nil] nil)
                     (assoc-in [:data :legacy-flag] false)
                     (assoc :legacy-envelope nil :storage-object-id (uuid/next)))
        base     (-> expected
                     (assoc-in (conj root :frame-id) nil)
                     (update :data assoc :recent-colors nil :components nil))
        redo     (cleaner/emit-clean-file-changes base)
        bytes    (encode-revision base redo)
        payload  (blob/decode bytes)
        result   (binding [pmap/*load-fn* unexpected-read]
                   (with-redefs [cleaner/clean-file unexpected-read
                                 cleaner/clean-shape-post-decode unexpected-read
                                 sto/get-object unexpected-read
                                 sto/get-object-bytes-bounded unexpected-read]
                     (replay/apply-revision base payload)))]
    (t/is (= expected (cleaner/clean-file base) result))
    (t/is (= redo (get-in payload [:commits 0 :redo-changes])))
    (t/is (every? cpc/resolved-change? redo))
    (t/is (every? cpc/valid-change? redo))
    (t/is (= {:type :patch-data :remove-nil #{:recent-colors :components}}
             (update (peek redo) :remove-nil set)))
    (t/is (not-any? transit/pointer? (tree-seq coll? seq redo)))
    (t/is (not-any? #{(:storage-object-id base)} (tree-seq coll? seq redo)))
    (t/is (= redo (:changes (frev/decode-public-projection {:replay-vern 0} bytes 1048576))))
    (t/is (nil? (frev/decode-public-projection nil bytes 1048576)))
    (t/is (= [] (cleaner/emit-clean-file-changes result)))))

(t/deftest root-nil-cleanup-preserves-a-non-nil-value-and-does-not-descend
  (let [base     (-> (make-clean-file)
                     (assoc-in [:data :recent-colors] nil)
                     (assoc-in [:data :options :recent-colors] nil))
        redo     (cleaner/emit-clean-file-changes base)
        payload  (blob/decode (encode-revision base redo))
        non-nil  (assoc-in base [:data :recent-colors] ["#123456"])
        expected (update base :data dissoc :recent-colors)]
    (t/is (= [{:type :patch-data :remove-nil [:recent-colors]}] redo))
    (t/is (not (cpc/valid-change? {:type :patch-data :remove [:recent-colors]})))
    (t/is (not-any? cpc/valid-editor-change? redo))
    (t/is (= expected (replay/apply-revision base payload)))
    (t/is (thrown? clojure.lang.ExceptionInfo (replay/apply-revision non-nil payload)))
    (t/is (thrown? clojure.lang.ExceptionInfo (replay/apply-revision expected payload)))))

(t/deftest emits-no-changes-for-a-clean-file
  (let [clean (make-clean-file)]
    (t/is (= clean (cleaner/clean-file clean)))
    (t/is (= [] (cleaner/emit-clean-file-changes clean)))))
