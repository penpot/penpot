;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC

(ns app.common.types.text-path
  "Text whose glyphs follow a curve. The curve lives in the `:text-path`
  attr of the text shape, in the same coordinates as a path `:content`,
  and the text box is the curve's bounding box."
  (:require
   [app.common.data.macros :as dm]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes :as gsh]
   [app.common.types.path :as path]
   [app.common.types.path.subpath :as path.subpath]))

(def ^:private min-box-size 1)

(defn- curve-rect
  [content]
  (let [{:keys [x y width height]} (path/calc-selrect content)]
    (grc/make-rect x y (max width min-box-size) (max height min-box-size))))

(defn- box-attrs
  [selrect]
  {:x (:x selrect)
   :y (:y selrect)
   :width (:width selrect)
   :height (:height selrect)
   :selrect selrect
   :points (grc/rect->points selrect)
   :rotation 0
   :transform (gmt/matrix)
   :transform-inverse (gmt/matrix)})

(defn attach
  "Lay the text of `text-shape` on the curve `content` (path content in
  shape coordinates). The text box becomes the curve's bounding box. In
  `:envelope` mode the text fills the area between the curve's edges
  instead of following it."
  ([text-shape content]
   (attach text-shape content :follow))
  ([text-shape content mode]
   (let [content (path/content content)]
     (-> text-shape
         (merge (box-attrs (curve-rect content)))
         (assoc :grow-type :fixed)
         (assoc :text-path (if (= mode :envelope)
                             {:content content :mode :envelope}
                             {:content content :start-offset 0 :flip false}))))))

(defn set-curve
  "Lay `text-shape` on the curve `content` with `mode`, as `attach` does,
  and set `start-offset` and `flip` when given. An envelope has neither."
  [text-shape {:keys [content mode start-offset flip]}]
  (let [follow? (not= mode :envelope)]
    (cond-> (attach text-shape content mode)
      (and follow? (some? start-offset)) (assoc-in [:text-path :start-offset] start-offset)
      (and follow? (some? flip))         (assoc-in [:text-path :flip] flip))))

(defn envelope?
  [shape]
  (= :envelope (dm/get-in shape [:text-path :mode])))

(defn envelope-curve?
  "Whether the curve `content` gives the top and bottom edges of an
  envelope, as the renderer reads them: a closed subpath, or two open
  ones."
  [content]
  (let [subpaths (->> (path.subpath/get-subpaths content)
                      (filter #(> (count (:data %)) 1)))]
    (boolean
     (or (some path.subpath/is-closed? subpaths)
         (>= (count subpaths) 2)))))

(defn set-content
  "Replace the curve of `text-shape`, keeping its offset and side. The
  text box becomes the new curve's bounding box."
  [text-shape content]
  (let [content (path/content content)]
    (-> text-shape
        (merge (box-attrs (curve-rect content)))
        (assoc-in [:text-path :content] content))))


(defn curve-shape
  "A path shape with the curve of `text-shape` and its id, for the path
  editor to work on."
  [text-shape]
  (let [content (path/content (dm/get-in text-shape [:text-path :content]))]
    (-> (select-keys text-shape [:id :name :parent-id :frame-id])
        (assoc :type :path
               :content content
               :fills []
               :strokes [])
        (merge (box-attrs (curve-rect content)))
        (path/update-geometry))))

(defn detach
  "Return `text-shape` as flat text in a fixed box at the curve's
  bounding box."
  [text-shape]
  (-> text-shape
      (dissoc :text-path)
      (assoc :grow-type :fixed)))

(defn has-text-path?
  [shape]
  (some? (:text-path shape)))

(defn get-local-content
  "The curve of `shape` in its unrotated selrect space, where the text
  is laid out."
  [shape]
  (let [content           (dm/get-in shape [:text-path :content])
        transform-inverse (:transform-inverse shape)]
    (if (or (nil? transform-inverse) (gmt/unit? transform-inverse))
      content
      (path/transform-content content (gmt/transform-in (gsh/shape->center shape)
                                                        transform-inverse)))))

(defn fit-box
  "Make the box of `text-shape` hold its curve and `text-rect`, the
  bounds of its bent glyphs in its unrotated selrect space (nil when
  unknown). The box keeps its rotation."
  [text-shape text-rect]
  (let [curve     (curve-rect (get-local-content text-shape))
        rect      (if (some? text-rect)
                    (grc/join-rects [curve text-rect])
                    curve)
        transform (:transform text-shape)]
    (if (or (nil? transform) (gmt/unit? transform))
      (merge text-shape (box-attrs rect))
      (let [points (gsh/transform-points (grc/rect->points rect)
                                         (gsh/shape->center text-shape)
                                         transform)
            [selrect transform transform-inverse] (gsh/calculate-geometry points)]
        (assoc text-shape
               :x (:x selrect)
               :y (:y selrect)
               :width (:width selrect)
               :height (:height selrect)
               :selrect selrect
               :points points
               :transform transform
               :transform-inverse transform-inverse)))))
