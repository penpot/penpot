;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.util.code-gen.motion
  "What the css and the script of the motions have in common.

  The exported layers are html, so they use the `translate`, `rotate` and `scale`
  properties: they don't replace the `transform` of the layers that are drawn
  with one, and two motions of the same layer can change different ones."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.helpers :as cfh]
   [app.common.math :as mth]
   [app.common.types.shape.motion :as ctsm]
   [app.util.code-gen.common :as cgc]))

(def state-triggers
  #{:hover :press})

(defn get-tracks
  "All the targets of the motions of the exported layers, being `moves?` if the
  target is one of them."
  [objects shapes]
  (let [ids (into #{} (map :id) shapes)]
    (for [{:keys [id motions hidden]} shapes
          :when                       (not hidden)
          motion                      motions
          [index target]              (d/enumerate (:targets motion))
          :let                        [shape (get objects (:shape target))]
          :when                       (some? shape)]
      {:owner  (get objects id)
       :motion motion
       :index  index
       :target target
       :shape  shape
       :moves? (contains? ids (:id shape))})))

(defn state?
  "Check if the pointer starts the track."
  [{:keys [motion moves?]}]
  (and moves? (contains? state-triggers (:trigger motion))))

(defn inside?
  "The css can only change what is inside of the layer that has the pointer. For
  the others the script says when."
  [objects {:keys [owner shape]}]
  (or (= (:id owner) (:id shape))
      (cfh/is-parent? objects (:id shape) (:id owner))))

(defn state-class
  "The class that the script gives to a layer that is not inside of its owner."
  [{:keys [motion]}]
  (dm/str "motion-" (subs (dm/str (:id motion)) 24 36)))

(defn css-loop?
  [{:keys [motion moves?]}]
  (and moves?
       (= :loop (:trigger motion))
       (nil? (:marquee motion))
       (pos? (:duration motion))))

(defn script-kind
  "What the script has to do for the track, or nil if it's not for it."
  [objects {:keys [owner motion shape moves?] :as track}]
  (when moves?
    (cond
      (some? (:marquee motion))     (when (= (:id owner) (:id shape)) :marquee)
      (= :appear (:trigger motion)) :appear
      (= :scroll (:trigger motion)) :scroll
      (state? track)                (when-not (inside? objects track) :state))))

(defn selector
  "What the motions move. The layers of a layout that are drawn with a transform
  are inside of another element, that is the one with their place."
  [objects shape]
  (dm/str "." (cgc/shape->selector shape)
          (when (cgc/has-wrapper? objects shape) "-wrapper")))

(defn- px
  [value]
  (dm/str (mth/precision value 3) "px"))

(def ^:private origins
  {:top "center top"
   :bottom "center bottom"
   :left "left center"
   :right "right center"})

(defn get-origin
  "Nothing for the center, that is what the browser uses."
  [motion]
  (get origins (:origin motion)))

(defn changed-values
  "The values that are not always the ones of the drawn layer."
  [values-seq]
  (into #{}
        (filter (fn [k]
                  (some #(not (== (get % k) (get ctsm/neutral-values k))) values-seq)))
        (keys ctsm/neutral-values)))

(defn base-opacity
  "The opacity that the element of the layer has in the css."
  [objects shape]
  (if (cgc/has-wrapper? objects shape)
    1
    (d/nilv (:opacity shape) 1)))

(defn values->properties
  "The css of the values, only for the ones of the set `changed`. The opacity goes
  over `base`, that is the one of the layer."
  [base changed {:keys [x y scale rotate opacity]}]
  (cond-> []
    (or (contains? changed :x) (contains? changed :y))
    (conj [:translate (dm/str (px x) " " (px y))])

    (contains? changed :rotate)
    (conj [:rotate (dm/str (mth/precision rotate 3) "deg")])

    (contains? changed :scale)
    (conj [:scale (dm/str (mth/precision scale 4))])

    (contains? changed :opacity)
    (conj [:opacity (dm/str (mth/precision (* opacity base) 4))])))
