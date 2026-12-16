;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.compare.side
  "The side by side view of the compare mode: main on the first half of
  the canvas, the branch on the second one. The branch is the canvas
  itself; main is a picture of each board with changes, drawn off screen
  by the same render and placed over the first half so that both halves
  show the same spot. The rest of main is there too, dimmed: a box for
  each top layer without changes, and then a small picture of it, drawn
  one at a time while the browser is idle. Both follow the one
  viewport, so zoom and pan are linked; lined up with the change chosen
  (`:side-mode :aligned`), main is moved by how far that layer moved."
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.colors :as clr]
   [app.common.data.macros :as dm]
   [app.common.uuid :as uuid]
   [app.main.ui.ds.product.branch-pill :refer [branch-pill*]]
   [app.main.ui.workspace.compare.common :as cc]
   [app.main.ui.workspace.review.overlays :as rvo]
   [app.main.ui.workspace.sidebar.branch-compare.common :as brc]
   [app.main.ui.workspace.viewport.rulers :as rulers]
   [app.render-wasm.api :as wasm.api]
   [app.util.i18n :refer [tr]]
   [app.util.timers :as ts]
   [app.util.webapi :as wapi]
   [rumext.v2 :as mf]))

(def ^:private max-scale
  "The most a picture of main is enlarged when it is drawn; past it, the
  browser scales the picture."
  4)

(defn picture-roots
  "The ids of the layers of main to take a picture of: the top board of
  each entry of `items` (the layer itself outside any board), as
  `main` (the page as main has it) holds it, or as `objects` (the open
  branch) does for a layer main lacks. Only the ones main has."
  [items main objects]
  (into []
        (comp (filter #(= :shape (:kind %)))
              (keep (fn [{:keys [id]}]
                      (:id (or (brc/top-board main id)
                               (get main id)
                               (brc/top-board objects id)))))
              (filter #(contains? main %))
              (distinct))
        items))

(def ^:private context-size
  "The longest side, in pixels, of the picture of a layer without
  changes. It is drawn once and kept through every zoom."
  512)

(defn context-roots
  "The ids of the top layers of `main` (the page as main has it) that
  hold no change: the ones in sight that are not in `roots`
  (`picture-roots`)."
  [main roots]
  (let [changed (set roots)]
    (into []
          (comp (remove changed)
                (remove (fn [id]
                          (let [shape (get main id)]
                            (or (nil? shape) (:hidden shape))))))
          (:shapes (get main uuid/zero)))))

(defn context-scale
  "The scale the picture of a layer without changes is drawn at, from
  its `rect`: its longest side takes `context-size` pixels, and a
  smaller layer is not enlarged."
  [{:keys [width height]}]
  (let [longest (max width height)]
    (if (pos? longest)
      (min 1 (/ context-size longest))
      1)))

(defn closest-root
  "The id of `ids` whose layer of `main` is closest to the middle of
  `vbox`, nil with none."
  [main ids vbox]
  (let [cx       (+ (:x vbox) (/ (:width vbox) 2))
        cy       (+ (:y vbox) (/ (:height vbox) 2))
        distance (fn [id]
                   (let [{:keys [x y width height]} (dm/get-in main [id :selrect])
                         dx (- (+ x (/ width 2)) cx)
                         dy (- (+ y (/ height 2)) cy)]
                     (+ (* dx dx) (* dy dy))))]
    (when (seq ids)
      (apply min-key distance ids))))

(defn- changed-ids
  [from to]
  (into []
        (filter #(not (identical? (get from %) (get to %))))
        (distinct (concat (keys from) (keys to)))))

(defn- get-top-id
  "The id of the top layer that holds layer `id` in `objects`, itself
  when it is one; nil for a layer `objects` lacks."
  [objects id]
  (loop [id id depth 0]
    (let [parent-id (:parent-id (get objects id))]
      (cond
        (or (nil? parent-id) (= id uuid/zero) (> depth 64)) nil
        (= parent-id uuid/zero) id
        :else (recur parent-id (inc depth))))))

(defn differing-roots
  "The ids of `ids` (top layers of `main`) that the canvas does not show
  as main has them: something in them differs between `canvas` (the
  page as the canvas shows it) and `main`."
  [ids canvas main]
  (let [ids (set ids)]
    (into #{}
          (comp (mapcat (fn [id] [(get-top-id main id) (get-top-id canvas id)]))
                (filter ids))
          (changed-ids canvas main))))

(defn- draw-picture
  "Draw layer `id` as the render holds it, off screen, at the scale
  `get-scale` gives for its rect. Answers `{:id :rect :uri}`, nil when
  nothing drew. `objects` gives the rect of a layer the render has none
  for."
  [objects id get-scale]
  (let [rect  (or (wasm.api/get-shape-extrect id)
                  (dm/get-in objects [id :selrect]))
        bytes (when (some? rect)
                (wasm.api/render-shape-pixels id (get-scale rect) :png false))]
    (when (and (some? bytes) (pos? (.-length ^js bytes)))
      {:id id
       :rect (select-keys rect [:x :y :width :height])
       :uri (wapi/create-uri (wapi/create-blob bytes "image/png"))})))

(defn- take-pictures
  "Draw each layer of `roots` as `main` has it, off screen, and answer
  `{:id :rect :uri}` for each one that drew, at the scale `get-scale`
  gives for its rect. The render holds `canvas` (the page as the canvas
  shows it): main goes in for as long as the pictures take and `canvas`
  comes back before anything reaches the screen."
  [canvas main roots get-scale]
  (when (and (seq roots) (wasm.api/initialized?))
    (let [ids (changed-ids canvas main)]
      (wasm.api/process-objects (into [] (keep #(get main %)) ids) main)
      (let [pictures (into [] (keep #(draw-picture main % get-scale)) roots)]
        (wasm.api/process-objects (into [] (keep #(get canvas %)) ids) canvas)
        (wasm.api/request-render "compare-side")
        pictures))))

(defn layer-translate
  "Where the layer of main goes, in pixels: the spot of the page the
  second half shows, half a viewport (`half`) back and after the rulers
  (`edge`)."
  [vbox zoom half edge]
  {:x (- (* (- (:x vbox)) zoom) half edge)
   :y (- (* (- (:y vbox)) zoom) edge)})

(defn- use-settled
  "`value`, once it has stayed the same for `ms` milliseconds."
  [value ms]
  (let [settled* (mf/use-state value)]
    (mf/with-effect [value]
      (let [timer (ts/schedule ms #(reset! settled* value))]
        #(ts/dispose! timer)))
    (deref settled*)))

(defn- placeholder-color
  "The colour of the box that stands for layer `shape` until its picture
  is drawn: its own when it is a board filled with one, nil otherwise."
  [shape]
  (when (= :frame (:type shape))
    (:fill-color (first (:fills shape)))))

(mf/defc context*
  "The top layers of `main` without changes (`ids`), dimmed: a box where
  each one is, and its picture in place of the box once it is drawn. A
  layer the canvas shows as main has it is drawn from the canvas, one
  at a time while the browser is idle, the closest to the view first;
  the others are drawn at once, with main in the render. A picture is
  kept for as long as `main` is the same, whatever the zoom."
  {::mf/private true}
  [{:keys [canvas main ids vbox zoom]}]
  (let [;; `{:main :pictures}`: the pictures drawn so far, by id, and
        ;; the `main` they are of
        store    (mf/use-ref nil)
        drawn*   (mf/use-state 0)
        vbox-ref (mf/use-ref vbox)
        pictures (:pictures (mf/ref-val store))
        revoke   (mf/use-fn
                  (fn []
                    (run! #(wapi/revoke-uri (:uri %))
                          (vals (:pictures (mf/ref-val store))))
                    (mf/set-ref-val! store nil)))
        add      (mf/use-fn
                  (fn [taken]
                    (when (seq taken)
                      (mf/set-ref-val! store
                                       (update (mf/ref-val store) :pictures
                                               into (map (juxt :id identity)) taken))
                      (swap! drawn* inc))))]

    (mf/with-effect [vbox]
      (mf/set-ref-val! vbox-ref vbox))

    (mf/with-effect []
      revoke)

    (mf/with-effect [canvas main ids]
      (when-not (identical? main (:main (mf/ref-val store)))
        (revoke)
        (mf/set-ref-val! store {:main main :pictures {}})
        (swap! drawn* inc))
      (let [pending (into [] (remove (:pictures (mf/ref-val store))) ids)
            differ  (differing-roots pending canvas main)
            queue   (volatile! (into #{} (remove differ) pending))
            timer   (volatile! nil)
            step    (fn step []
                      (when (and (seq @queue) (wasm.api/initialized?))
                        (let [id (closest-root main @queue (mf/ref-val vbox-ref))]
                          (vswap! queue disj id)
                          (add (some-> (draw-picture main id context-scale) (vector)))
                          (vreset! timer (ts/schedule-on-idle step)))))]
        (add (take-pictures canvas main (filterv differ pending) context-scale))
        (vreset! timer (ts/schedule-on-idle step))
        (fn []
          (some-> @timer ts/dispose!))))

    [:*
     (for [id ids
           :let [picture (get pictures id)
                 shape   (get main id)]]
       (if (some? picture)
         [:img {:key (str id)
                :class (stl/css :picture :is-context)
                :alt ""
                :src (:uri picture)
                :style (rvo/screen-rect (:rect picture) zoom)}]
         (when-let [rect (:selrect shape)]
           (let [style (rvo/screen-rect rect zoom)]
             (when-let [color (placeholder-color shape)]
               (unchecked-set style "backgroundColor" color))
             [:div {:key (str id)
                    :class (stl/css :placeholder)
                    :style style}]))))]))

(mf/defc side-view*
  "`objects` is the page as the open branch has it, `canvas` as the
  canvas shows it and `main` as main has it (`cc/main-objects`); `items`
  are the entries of the comparison on the page and `listed` the ones
  its list shows, which are the ones marked. Main is moved by `offset`
  (`cc/align-offset`, nil for none). The rulers are drawn on the canvas,
  so main starts after them (`show-rulers`)."
  [{:keys [comparison objects canvas main offset items listed page-id background vbox vport zoom show-rulers]}]
  (let [{:keys [excluded selected hovered branch mode]} comparison
        half     (/ (:width vport) 2)
        edge     (if show-rulers rulers/ruler-area-size 0)
        place    (layer-translate vbox zoom half edge)
        ;; main slides to the change chosen for a moment after it is
        ;; chosen, and follows pan and zoom at once the rest of the time
        sliding  (not= selected (use-settled selected 250))
        roots    (mf/with-memo [items main objects]
                   (picture-roots items main objects))
        ;; the rest of main, dimmed behind the boards with changes
        context  (mf/with-memo [main roots]
                   (context-roots main roots))
        ;; the pictures are drawn again once the zoom rests, sharp at it
        scale    (use-settled (min max-scale (max 1 (* zoom (or (.-devicePixelRatio js/window) 1)))) 250)
        pictures* (mf/use-state [])
        pictures (deref pictures*)
        ;; a layer main lacks leaves a gap where the branch has it
        marks    (mf/with-memo [listed main excluded page-id selected hovered]
                   (cc/chosen-marks
                    selected
                    hovered
                    (brc/change-marks listed {:page-id page-id
                                              :objects main
                                              :excluded excluded
                                              :status-of #(if (contains? main (:id %))
                                                            :present
                                                            :missing)})))]

    (mf/with-effect [canvas main roots scale]
      (let [taken (take-pictures canvas main roots (constantly scale))]
        (reset! pictures* (or taken []))
        (fn []
          (run! #(wapi/revoke-uri (:uri %)) taken))))

    [:*
     [:div {:class (stl/css :main-half)
            :style #js {:top (dm/str edge "px")
                        :left (dm/str edge "px")
                        :width (dm/str (- half edge) "px")
                        :backgroundColor (or background clr/canvas)}}
      [:div {:class (stl/css :layer)
             :style #js {:transform (dm/fmt "translate(%px, %px)" (:x place) (:y place))}}
       ;; moved by how far the change chosen moved (`offset`)
       [:div {:class (stl/css-case :layer true :is-sliding sliding)
              :style #js {:transform (dm/fmt "translate(%px, %px)"
                                             (* (:x offset 0) zoom)
                                             (* (:y offset 0) zoom))}}
        [:> context* {:canvas canvas
                      :main main
                      :ids context
                      :vbox vbox
                      :zoom zoom}]
        (for [{:keys [id rect uri]} pictures]
          [:img {:key (str id)
                 :class (stl/css :picture)
                 :alt ""
                 :src uri
                 :style (rvo/screen-rect rect zoom)}])
        (when-not (:hidden mode)
          (for [mark marks
                :let [missing? (= :missing (:status mark))]]
            [:> rvo/change-box* {:key (:key mark)
                                 :rect (:rect mark)
                                 :zoom zoom
                                 :tone (when missing? "warning")
                                 :class (stl/css-case :is-missing missing?)
                                 :label (cond
                                          missing? (tr "workspace.compare.side.not-in-main")
                                          (= selected (:key mark)) (:label mark)
                                          :else nil)
                                 :is-active (and (not missing?) (= selected (:key mark)))}]))]]
      [:span {:class (stl/css :label)}
       [:> branch-pill* {:label (tr "workspace.branches.main") :is-main true}]]]
     [:span {:class (stl/css :label :is-branch)
             :style #js {:top (dm/str edge "px")}}
      [:> branch-pill* {:label (or (:name branch) "")}]]]))
