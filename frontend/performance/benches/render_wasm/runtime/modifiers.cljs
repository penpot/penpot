;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.runtime.modifiers
  "Commands for geometry previews and commits in renderer benchmarks.

  A `pose` describes a change relative to committed geometry. Applying it
  supplies temporary geometry for drawing (a 'preview').
  A `commit` accepts that geometry as the base for later edits."
  (:require-macros [benches.render-wasm.runtime.modifiers])
  (:require
   [app.common.files.helpers :as cfh]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes :as gsh]
   [app.common.math :as mth]
   [app.common.schema :as sm]
   [app.common.uuid :as uuid]
   [benches.render-wasm.runtime.commands :refer [defcommand]]
   [benches.render-wasm.runtime.protocol :as protocol]))

(defcommand set-snap
  "Sets pixel snapping for later poses."
  {:measured-variant false}
  [rtx enabled]
  {:pre [(boolean? enabled)]}
  (assoc rtx :snap-pixel enabled))

(defcommand start
  "Enters interactive modifier mode for a series of previews."
  [rtx]
  {:pre [(fn? (get-in rtx [:hooks :modifier-start]))]}
  ((get-in rtx [:hooks :modifier-start]))
  rtx)

(defcommand end
  "Leaves interactive modifier mode. An installed preview stays available
  for rendering."
  [rtx]
  {:pre [(fn? (get-in rtx [:hooks :modifier-end]))]}
  ((get-in rtx [:hooks :modifier-end]))
  rtx)

(defn- prepare-pose
  [rtx transforms]
  (assoc rtx :modifier-update {:transforms transforms
                               :preview (get-in rtx [:modifier-update :preview] [])
                               :applied false}))

(defn- propagate-pose
  [rtx transforms snap-pixel snap-ignore-axis]
  (let [entries  (mapv (fn [[id matrix]] [id {:transform matrix :kind :child}]) transforms)
        resolved ((get-in rtx [:hooks :propagate-modifiers]) entries snap-pixel snap-ignore-axis)]
    (prepare-pose rtx resolved)))

(defcommand propagate
  "Propagates a pose preview through all geometry, including shapes affected
  indirectly by the change. Only committed geometry is affected. The renderer
  clears the previous transform preview before resolving the new pose."
  [rtx {:keys [transforms snap-pixel snap-ignore-axis]
        :or {snap-pixel (get rtx :snap-pixel false)
             snap-ignore-axis (:snap-ignore-axis rtx)}}]
  {:pre [(fn? (get-in rtx [:hooks :propagate-modifiers]))
         (seq transforms)
         (boolean? snap-pixel)
         (contains? #{nil :x :y} snap-ignore-axis)]}
  (propagate-pose rtx transforms snap-pixel snap-ignore-axis))

(defn- apply-pose
  [rtx]
  (let [{:keys [transforms preview] :as pose} (:modifier-update rtx)
        preview                              (if (seq transforms)
                                               transforms
                                               (mapv (fn [[id]] [id gmt/base]) preview))]
    (when (seq preview)
      ((get-in rtx [:hooks :apply-modifier-preview]) preview))
    (assoc rtx :modifier-update (assoc pose :preview preview :applied true))))

(defcommand apply-preview
  "Installs a pose as temporary geometry for a later render. An empty pose
  previews the committed geometry, which a commit accepts unchanged."
  [rtx]
  {:pre [(fn? (get-in rtx [:hooks :apply-modifier-preview]))
         (false? (get-in rtx [:modifier-update :applied]))]}
  (apply-pose rtx))

(defn- valid-gesture?
  [{:keys [hooks]} steps]
  (and (js/Number.isSafeInteger steps) (pos? steps)
       (fn? (:apply-modifier-preview hooks))))

(defn- valid-propagated-gesture?
  [rtx steps]
  (and (valid-gesture? rtx steps)
       (fn? (get-in rtx [:hooks :propagate-modifiers]))))

(defn- render-pose
  [hooks timestamp]
  (let [rendered (protocol/render-frame hooks timestamp 0)
        status   (get-in rendered [:slice :frame-type])]
    ((:check hooks))
    (when-not (protocol/valid-frame-type? status)
      (throw (ex-info "Unexpected modifier frame type"
                      {:type ::protocol/unexpected-frame-type :frame-type status})))
    rendered))

(defn- draw-propagated-pose
  [{:keys [hooks snap-pixel snap-ignore-axis] :or {snap-pixel false} :as rtx}
   transforms timestamp]
  (let [now           (:now hooks)
        started-ms    (now)
        rtx           (propagate-pose rtx transforms snap-pixel snap-ignore-axis)
        propagated-ms (now)
        rtx           (apply-pose rtx)
        applied-ms    (now)
        rendered      (render-pose hooks timestamp)]
    [rtx (assoc rendered
                :update-ms (- (:end-ms rendered) started-ms)
                :propagate-ms (- propagated-ms started-ms)
                :apply-preview-ms (- applied-ms propagated-ms))]))

(defn- gesture-evidence
  [rtx observations]
  {:end-ms (:end-ms (peek observations))
   :metrics (cond-> {:modifier/apply-preview-elapsed (mapv :apply-preview-ms observations)
                     :renderer/call-elapsed (mapv #(get-in % [:slice :duration-ms]) observations)}
              (contains? (first observations) :propagate-ms)
              (assoc :modifier/update-elapsed (mapv :update-ms observations)
                     :modifier/propagate-elapsed (mapv :propagate-ms observations)))
   :trace {:poses (mapv :slice observations)
           :snap-pixel (get rtx :snap-pixel false)
           :snap-ignore-axis (:snap-ignore-axis rtx)}})

(defn- ^:async advance-pose
  [rtx draw-at index]
  (let [{:keys [now check frame]} (:hooks rtx)]
    (check)
    (let [requested-ms (now)
          timestamp    (await (frame))
          wait-ms      (- (now) requested-ms)]
      (check)
      (let [[rtx observation] (draw-at rtx index timestamp)]
        [rtx (assoc-in observation [:slice :wait-ms] wait-ms)]))))

(defn- ^:async observe-poses
  [rtx draw-at indices observations]
  (if-some [index (first indices)]
    (let [[rtx observation] (await (advance-pose rtx draw-at index))]
      (recur rtx draw-at (next indices) (conj observations observation)))
    [rtx observations]))

(defn- ^:async run-gesture
  [rtx target steps matrix-at draw complete]
  (let [draw-at            (fn [rtx index timestamp]
                             (draw rtx [[target (matrix-at (/ index steps))]] timestamp))
        [rtx observations] (await (observe-poses rtx draw-at (range 1 (inc steps)) []))]
    (complete rtx (gesture-evidence rtx observations))))

(defcommand drag
  "Previews a translation in page coordinates, one pose per animation frame.
  Leaves the final pose available to commit."
  {:async [complete _fail]}
  [rtx target steps dx dy]
  {:pre [(valid-propagated-gesture? rtx steps)]}
  (run-gesture rtx target steps
               #(gmt/translate-matrix (* % dx) (* % dy))
               draw-propagated-pose complete))

(defn- valid-translation?
  [board dx dy]
  (and (cfh/root-frame? board)
       (uuid/zero? (:parent-id board))
       (nil? (:layout board))
       (number? dx)
       (number? dy)
       (let [{:keys [x1 y1 x2 y2]} (:selrect board)
             x                     (js/Math.fround dx)
             y                     (js/Math.fround dy)]
         (and (not (and (zero? x) (zero? y)))
              (<= sm/min-safe-int (+ x1 x) (+ x2 x) sm/max-safe-int)
              (<= sm/min-safe-int (+ y1 y) (+ y2 y) sm/max-safe-int)))))

(defn- draw-translation
  [{:keys [hooks] :as rtx} transforms timestamp]
  (let [now        (:now hooks)
        rtx        (prepare-pose rtx transforms)
        started-ms (now)
        rtx        (apply-pose rtx)
        applied-ms (now)
        rendered   (render-pose hooks timestamp)]
    [rtx (assoc rendered :apply-preview-ms (- applied-ms started-ms))]))

(defn- expand-translation
  [rtx]
  (let [[target matrix] (get-in rtx [:modifier-update :preview 0])
        objects         (get-in rtx [:scene :objects])
        ids             (cfh/get-children-ids-with-self objects target)]
    (assoc-in rtx [:modifier-update :transforms] (mapv (fn [id] [id matrix]) ids))))

(defcommand translate
  "Previews a nonzero translation of one top-level frame without layout.
  Requires snapping off and a committed scene. Sends one transform per
  frame and leaves the whole subtree ready to commit."
  {:async [complete _fail]}
  [rtx target steps dx dy]
  {:pre [(valid-gesture? rtx steps)
         (valid-translation? (get-in rtx [:scene :objects target]) dx dy)
         (not (:snap-pixel rtx))
         (nil? (:modifier-update rtx))]}
  (run-gesture rtx target steps
               #(gmt/translate-matrix (js/Math.fround (* % dx)) (js/Math.fround (* % dy)))
               draw-translation
               (fn [rtx evidence]
                 (complete (expand-translation rtx) evidence))))

(defn- resize-matrix
  [anchor sx sy fraction]
  (gmt/scale-matrix (gpt/point (mth/lerp 1 sx fraction) (mth/lerp 1 sy fraction)) anchor))

(defn- positive-scale?
  [factor]
  (and (js/Number.isFinite factor) (pos? (js/Math.fround factor))))

(defcommand resize
  "Previews scaling along the page axes about a fixed anchor in page
  coordinates. A later resize can reuse the anchor or derive it from the
  committed scene."
  {:async [complete _fail]}
  [rtx target steps sx sy anchor]
  {:pre [(gpt/point? anchor)
         (js/Number.isFinite (:x anchor))
         (js/Number.isFinite (:y anchor))
         (positive-scale? sx)
         (positive-scale? sy)
         (valid-propagated-gesture? rtx steps)]}
  (run-gesture rtx target steps
               #(resize-matrix anchor sx sy %)
               draw-propagated-pose complete))

(defn- affected-geometry
  [objects transforms]
  (let [ids        (map first transforms)
        derived    (into #{} (comp (mapcat #(cons % (cfh/get-parent-ids objects %)))
                                   (filter #(contains? #{:group :bool} (:type (get objects %)))))
                         ids)
        ordered    (sort-by #(count (cfh/get-parent-ids objects %)) > derived)
        moved      (reduce (fn [objects [id matrix]] (update objects id gsh/apply-transform matrix))
                           objects transforms)
        updated    (gsh/update-shapes-geometry moved ordered)]
    [updated (mapv updated (distinct (concat ids ordered)))]))

(defn ^:no-doc applied-preview?
  "Returns whether the context holds an applied modifier preview."
  [rtx]
  (true? (get-in rtx [:modifier-update :applied])))

(defcommand commit
  "Accepts the applied pose as committed geometry in the scene and renderer.
  Later poses use that geometry as their base."
  [rtx]
  {:pre [(fn? (get-in rtx [:hooks :set-base-geometry]))
         (applied-preview? rtx)]}
  (let [[objects shapes] (affected-geometry (get-in rtx [:scene :objects])
                                            (get-in rtx [:modifier-update :transforms]))]
    ((get-in rtx [:hooks :set-base-geometry]) shapes)
    (-> rtx
        (assoc-in [:scene :objects] objects)
        (dissoc :modifier-update))))
