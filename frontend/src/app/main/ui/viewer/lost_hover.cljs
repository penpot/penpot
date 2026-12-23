;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.viewer.lost-hover
  "A board that is shown when the mouse enters a layer goes back when the mouse
  leaves the same layer of the new board. If the page is scrolling, that layer
  can go away before the browser notices that the mouse was over it, so it never
  tells that it left and the board would stay there."
  (:require
   [app.common.data.macros :as dm]
   [app.common.files.helpers :as cfh]
   [app.util.dom :as dom]
   [app.util.globals :as globals]
   [goog.events :as events]
   [rumext.v2 :as mf]))

(def ^:private settle-time
  "Milliseconds that the browser has to tell it by itself."
  150)

(defn- get-interactions
  [objects frame-id]
  (->> (cfh/get-children-ids-with-self objects frame-id)
       (mapcat (fn [id]
                 (map #(assoc % ::shape-id id)
                      (:interactions (get objects id)))))
       (filter #(= :navigate (:action-type %)))))

(defn hover-navigation?
  "True when `orig-id` goes to `dest-id` when the mouse enters a layer."
  [objects orig-id dest-id]
  (boolean
   (some #(and (= dest-id (:destination %))
               (contains? #{:mouse-enter :mouse-over} (:event-type %)))
         (get-interactions objects orig-id))))

(defn get-leave-ids
  "The layers of the board that navigate when the mouse leaves them."
  [objects frame-id]
  (into []
        (comp (filter #(= :mouse-leave (:event-type %)))
              (map ::shape-id)
              (distinct))
        (get-interactions objects frame-id)))

(defn- inside?
  [node {:keys [x y]}]
  (let [{:keys [left top right bottom]} (dom/get-bounding-rect node)]
    (and (<= left x right) (<= top y bottom))))

(defn- tell-that-left
  "The same event that the browser would have sent."
  [node]
  (.dispatchEvent ^js node
                  (js/PointerEvent. "pointerout" #js {:bubbles true
                                                      :relatedTarget (.-body globals/document)})))

(defn use-lost-hover
  [{:keys [objects frame orig-frame section-ref viewport-ref]}]
  (let [mouse-ref (mf/use-ref nil)
        last-ref  (mf/use-ref nil)
        frame-id  (:id frame)
        orig-id   (:id orig-frame)]

    (mf/with-effect []
      (let [key (events/listen globals/window "mousemove"
                               (fn [event]
                                 (mf/set-ref-val! mouse-ref {:x (.-clientX ^js event)
                                                             :y (.-clientY ^js event)})))]
        #(events/unlistenByKey key)))

    (mf/with-effect [objects frame-id orig-id]
      (if (some? orig-id)
        (when (not= orig-id frame-id)
          (mf/set-ref-val! last-ref [orig-id frame-id]))

        (let [[last-id shown-id] (mf/ref-val last-ref)
              leave-ids          (when (and (= shown-id frame-id)
                                            (hover-navigation? objects last-id frame-id))
                                   (get-leave-ids objects frame-id))]
          (when (seq leave-ids)
            (let [section (mf/ref-val section-ref)
                  timer   (volatile! nil)
                  check   (fn []
                            (let [mouse (mf/ref-val mouse-ref)
                                  nodes (keep #(dom/query (mf/ref-val viewport-ref)
                                                          (dm/str "[id='shape-" % "']"))
                                              leave-ids)]
                              (when (and (some? mouse)
                                         (seq nodes)
                                         (not-any? #(inside? % mouse) nodes))
                                (tell-that-left (first nodes)))))
                  wait    (fn [_]
                            (js/clearTimeout @timer)
                            (vreset! timer (js/setTimeout check settle-time)))
                  keys    [(events/listen section "scroll" wait)
                           (events/listen globals/window "mousemove" wait)]]
              (wait nil)
              (fn []
                (run! events/unlistenByKey keys)
                (js/clearTimeout @timer)))))))))
