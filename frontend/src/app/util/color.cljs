;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.util.color
  "FIXME: this is legacy namespace, all functions of this ns should be
  relocated under app.common.types on the respective colors related
  namespace. All generic color conversion and other helpers are moved to
  app.common.types.color namespace."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.math :as mth]
   [app.common.types.color :as cc]
   [app.util.i18n :as i18n :refer [tr]]
   [cuerdas.core :as str]))

(defn- linear-gradient-line
  "The CSS angle, in degrees, of the linear `gradient` and the place of its
  start and end points on the CSS gradient line (0 and 1 are the ends of
  that line). The gradient points are relative to a box of `width` x
  `height`. A gradient without points goes from top to bottom."
  [{:keys [start-x start-y end-x end-y]} width height]
  (let [no-points? (or (nil? start-x) (nil? start-y) (nil? end-x) (nil? end-y))
        dx         (when-not no-points? (* (- end-x start-x) width))
        dy         (when-not no-points? (* (- end-y start-y) height))]
    (if (or no-points? (and (zero? dx) (zero? dy)))
      {:angle 180 :start 0 :end 1}
      (let [angle  (mth/atan2 dx (- dy))
            ux     (mth/sin angle)
            uy     (- (mth/cos angle))
            length (+ (mth/abs (* width ux)) (mth/abs (* height uy)))
            place  (fn [x y]
                     (+ 0.5 (/ (+ (* (- (* x width) (/ width 2)) ux)
                                  (* (- (* y height) (/ height 2)) uy))
                               length)))]
        {:angle (mod (mth/degrees angle) 360)
         :start (place start-x start-y)
         :end   (place end-x end-y)}))))

(defn- radial-gradient-shape
  "The CSS ellipse of the radial `gradient`: its radii and its center, in
  percentages of a box of `width` x `height`. As in the renderer, one
  radius goes from the center to the end point and the other one, across
  it, is the gradient `:width` times as long, scaled by the proportion of
  the box. A negative `:width` reflects the ellipse, so its size is the
  same. CSS cannot rotate the ellipse, so a rotated one turns to the
  axis closest to its end point. A gradient without points fills the box."
  [{:keys [start-x start-y end-x end-y] ratio :width} width height]
  (if (or (nil? start-x) (nil? start-y) (nil? end-x) (nil? end-y))
    {:rx 50 :ry 50 :cx 50 :cy 50}
    (let [dx          (* (- end-x start-x) width)
          dy          (* (- end-y start-y) height)
          radius      (mth/hypot dx dy)
          across      (* radius (mth/abs (or ratio 1)) (/ width height))
          horizontal? (> (mth/abs dx) (mth/abs dy))
          [rx ry]     (if horizontal? [radius across] [across radius])]
      {:rx (* (/ rx width) 100)
       :ry (* (/ ry height) 100)
       :cx (* start-x 100)
       :cy (* start-y 100)})))

(defn get-gradient-size
  "The size of the box that the gradients of `shape` are relative to."
  [shape]
  (select-keys (:selrect shape) [:width :height]))

(defn gradient->css
  "The CSS of `gradient`. Its points are relative to a box of `width` x
  `height`, the size of the shape it fills; a square box when not given. A
  linear gradient keeps its angle and the place of its stops; a radial one
  keeps its center and the size of its ellipse. CSS needs the stops in
  order, so they are sorted by offset."
  ([gradient]
   (gradient->css gradient nil))
  ([{:keys [type stops] :as gradient} {:keys [width height]}]
   (let [{:keys [angle start end]}
         (when (= type :linear)
           (linear-gradient-line gradient (or width 1) (or height 1)))

         parse-stop
         (fn [{:keys [offset color opacity]}]
           (let [[r g b] (cc/hex->rgb color)
                 offset  (or offset 0)
                 place   (if (= type :linear)
                           (+ start (* offset (- end start)))
                           offset)]
             (str/fmt "rgba(%s, %s, %s, %s) %s" r g b opacity
                      (str (mth/precision (* place 100) 2) "%"))))

         stops-css (->> stops
                        (sort-by #(or (:offset %) 0))
                        (map parse-stop)
                        (str/join ","))]

     (if (= type :linear)
       (str/fmt "linear-gradient(%sdeg, %s)" (mth/precision angle 2) stops-css)
       (let [{:keys [rx ry cx cy]}
             (radial-gradient-shape gradient (or width 1) (or height 1))
             pct #(str (mth/precision % 2) "%")]
         (str/fmt "radial-gradient(ellipse %s %s at %s %s, %s)"
                  (pct rx) (pct ry) (pct cx) (pct cy) stops-css))))))

(defn gradient-type->string [type]
  (case type
    :linear (tr "workspace.gradients.linear")
    :radial (tr "workspace.gradients.radial")
    nil))

;; TODO: REMOVE `VALUE` WHEN COLOR IS INTEGRATED
(defn color->background [{:keys [color opacity gradient value size]}]
  (let [color (d/nilv color value)
        opacity (or opacity 1)]

    (cond
      (and gradient (not= :multiple gradient))
      (gradient->css gradient size)

      (and (some? color) (not= color :multiple))
      (let [color
            (-> (str/replace color "#" "")
                (cc/expand-hex)
                (cc/prepend-hash))
            [r g b] (cc/hex->rgb color)]
        (str/fmt "rgba(%s, %s, %s, %s)" r g b opacity))

      :else "transparent")))

(defn color->format->background [{:keys [color opacity gradient size]} format]
  (let [opacity (or opacity 1)]
    (cond
      (and gradient (not= :multiple gradient))
      (gradient->css gradient size)

      (not= color :multiple)
      (case format
        :rgba (let [[r g b] (cc/hex->rgb color)]
                (str/fmt "rgba(%s)" (cc/format-rgba [r g b opacity])))

        :hsla (let [[h s l] (cc/hex->hsl color)]
                (str/fmt "hsla(%s)" (cc/format-hsla [h s l opacity])))

        :hex (str color (str/upper (d/opacity-to-hex opacity))))

      :else "transparent")))

(defn multiple?
  [{:keys [id file-id value color gradient]}]
  (or (= value :multiple)
      (= color :multiple)
      (= gradient :multiple)
      (= id :multiple)
      (= file-id :multiple)))

(defn get-color-name
  [color]
  (or (:name (meta color))
      (:name color)
      (:color color)
      (gradient-type->string (:type (:gradient color)))))

(defn random-color
  []
  (dm/fmt "rgb(%, %, %)"
          (mth/floor (* (js/Math.random) 256))
          (mth/floor (* (js/Math.random) 256))
          (mth/floor (* (js/Math.random) 256))))

(defn parse-css-color
  "Normalizes a CSS color string to #rrggbb.
   Handles #rrggbb, #rgb, rgb()."
  [raw]
  (let [s (some-> raw str/trim)]
    (when (string? s)
      (cond
        (cc/valid-hex-color? s)
        (-> (subs s 1) cc/expand-hex cc/prepend-hash)
        :else (some-> (cc/parse-rgb s) cc/rgb->hex)))))

(def ^:private rgba-color-re
  #"rgba?\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})\s*(?:,\s*([0-9]*\.?[0-9]+)\s*)?\)")

(defn parse-css-color-opacity
  "Like `parse-css-color` but also extracts the alpha channel, returning a
   `{:color \"#rrggbb\" :opacity <0..1>}` map (opacity defaults to 1 when the
   source has none). Handles #rrggbb, #rgb, rgb() and rgba(). Returns nil when
   the string cannot be parsed."
  [raw]
  (let [s (some-> raw str/trim)]
    (when (and (string? s) (seq s))
      (if (cc/valid-hex-color? s)
        {:color (-> (subs s 1) cc/expand-hex cc/prepend-hash) :opacity 1}
        (when-let [[_ r g b a] (re-matches rgba-color-re s)]
          {:color (cc/rgb->hex [(js/parseInt r 10) (js/parseInt g 10) (js/parseInt b 10)])
           :opacity (if a (js/parseFloat a) 1)})))))
