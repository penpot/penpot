;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.review.overlays
  "What the review mode and the tasks draw over the canvas: the changes of
  the branch since the review opened, with a bar to go through them, and
  the layer picker that links a task to another layer."
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data.macros :as dm]
   [app.main.data.workspace.tasks :as dwtk]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.foundations.assets.icon :refer [icon*] :as i]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.main.ui.workspace.review.common :as rvc]
   [app.util.dom :as dom]
   [app.util.i18n :refer [tr]]
   [app.util.keyboard :as kbd]
   [rumext.v2 :as mf]))

(defn screen-rect
  "The box `rect` (canvas coordinates) on the screen, inside a layer
  translated by the viewbox."
  [{:keys [x y width height]} zoom]
  #js {:left (dm/str (* x zoom) "px")
       :top (dm/str (* y zoom) "px")
       :width (dm/str (* width zoom) "px")
       :height (dm/str (* height zoom) "px")})

(defn viewbox-offset
  "The style that moves a layer covering the viewport to the origin of
  the canvas, so what it holds is placed in canvas coordinates."
  [vbox zoom]
  #js {:transform (dm/fmt "translate(%px, %px)"
                          (* (- (:x vbox)) zoom)
                          (* (- (:y vbox)) zoom))})

;; --- Changes

(mf/defc change-box*
  "The mark of a change on the canvas: a dashed box around `rect` with a
  tag that says what happened, in the `tone` of its status. The active
  one is drawn solid. With `on-click` the tag is a button; the box itself
  never takes the pointer, so the canvas under it stays usable."
  [{:keys [class rect zoom label tone is-active on-click children] :rest props}]
  (let [tag-class (stl/css-case :change-tag true
                                :is-active is-active
                                :is-button (some? on-click))
        props     (mf/spread-props props
                                   {:class [class (stl/css-case :change-box true
                                                                :is-active is-active
                                                                :tone-success (= tone "success")
                                                                :tone-error (= tone "error")
                                                                :tone-warning (= tone "warning"))]
                                    :style (screen-rect rect zoom)})]
    [:> :div props
     (if (some? on-click)
       [:button {:class tag-class :on-click on-click} label]
       [:span {:class tag-class} label])
     children]))

;; --- Picking the layer of a task

(mf/defc relink-overlay*
  "Pick the layer a task points at from now on, on the canvas or in the
  layers panel. Escape or Cancel leaves the task as it is."
  {::mf/private true}
  [{:keys [task vbox zoom]}]
  (let [objects  (mf/deref refs/workspace-page-objects)
        selected (mf/deref refs/selected-shapes)
        hover*   (mf/use-state nil)
        hover    (deref hover*)
        start    (mf/use-ref selected)

        on-move
        (mf/use-fn
         (mf/deps objects vbox zoom)
         (fn [event]
           (reset! hover* (dwtk/shape-at-position objects (rvc/event->canvas event vbox zoom)))))

        on-click
        (mf/use-fn
         (mf/deps objects vbox zoom)
         (fn [event]
           (dom/stop-propagation event)
           (when-let [shape (dwtk/shape-at-position objects (rvc/event->canvas event vbox zoom))]
             (st/emit! (dwtk/relink-task shape)))))

        on-cancel
        (mf/use-fn #(st/emit! (dwtk/cancel-relink)))]

    ;; a layer picked in the layers panel links the task too
    (mf/with-effect [selected]
      (when (and (not= selected (mf/ref-val start))
                 (= 1 (count selected)))
        (when-let [shape (get objects (first selected))]
          (st/emit! (dwtk/relink-task shape)))))

    (mf/with-effect []
      (let [on-key (fn [event]
                     (when (kbd/esc? event)
                       (st/emit! (dwtk/cancel-relink))))]
        (.addEventListener js/document "keydown" on-key)
        #(.removeEventListener js/document "keydown" on-key)))

    [:*
     [:div {:class (stl/css :picker)
            :on-pointer-move on-move
            :on-click on-click}
      (when (some? hover)
        [:div {:class (stl/css :threads)
               :style (viewbox-offset vbox zoom)}
         [:> change-box* {:rect (:selrect hover)
                          :zoom zoom
                          :class (stl/css :is-pick)
                          :label (tr "workspace.tasks.relink.link-to" (:name hover))
                          :is-active true}]])]
     [:div {:class (stl/css :picker-banner)
            :role "status"}
      [:> icon* {:icon-id i/view-as-list :size "s" :class (stl/css :picker-icon)}]
      [:> text* {:as "span" :typography t/body-small :class (stl/css :picker-label)}
       (tr "workspace.tasks.relink.pick")]
      [:> text* {:as "span" :typography t/body-small :class (stl/css :picker-title)}
       (:title task)]
      [:> button* {:variant "secondary" :on-click on-cancel}
       (tr "labels.cancel")]]]))

(mf/defc review-overlays*
  "What the review mode draws over the canvas: the picker of the layer of
  a task while one is relinked."
  [{:keys [vbox vport zoom]}]
  (let [tasks-local (mf/deref refs/tasks-local)
        tasks       (mf/deref refs/tasks)
        relink      (some->> (:relink tasks-local) (get tasks))]
    (when (some? relink)
      [:div {:class (stl/css :overlays)
             :style #js {:width (dm/str (:width vport) "px")
                         :height (dm/str (:height vport) "px")}}
       [:> relink-overlay* {:task relink :vbox vbox :zoom zoom}]])))
