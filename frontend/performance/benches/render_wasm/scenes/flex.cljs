;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.scenes.flex
  (:require
   [app.common.geom.rect :as grc]
   [benches.render-wasm.builder :as sb]
   [benches.render-wasm.declarations :as decl]
   [benches.render-wasm.runtime.modifiers :as mod]
   [benches.render-wasm.runtime.render :as render]
   [benches.render-wasm.snapshot :as snapshot]))

(defn- get-viewport
  [direction]
  (if (= :column direction)
    {:width 240 :height 640 :dpr 1}
    {:width 640 :height 240 :dpr 1}))

(defn- transpose-shape-attrs
  [{:keys [x y width height layout-item-h-sizing layout-item-v-sizing] :as attrs}]
  (assoc attrs
         :x y :y x :width height :height width
         :layout-item-h-sizing layout-item-v-sizing
         :layout-item-v-sizing layout-item-h-sizing))

(decl/defscene :flex
  {:description "Flex frame with one fill item between two fixed items"
   :params-schema [:map {:closed true}
                   [:direction [:enum :row :column]]]}
  [params]
  (let [{:keys [seed direction]} params
        orient                   (if (= :column direction) transpose-shape-attrs identity)
        root                     (assoc (dissoc (get-viewport direction) :dpr) :x 0 :y 0)]
    (sb/scene {:seed seed :root root}
              (sb/frame :frame
                        (orient {:x 96 :y 80 :width 320 :height 96 :fills []
                                 :layout :flex :layout-flex-dir direction :layout-wrap-type :nowrap
                                 :layout-padding-type :simple
                                 :layout-padding {:p1 16 :p2 16 :p3 16 :p4 16}
                                 :layout-gap-type :simple
                                 :layout-gap {:row-gap 16 :column-gap 16}
                                 :layout-justify-content :start
                                 :layout-align-items :start :layout-align-content :start
                                 :layout-item-h-sizing :fix :layout-item-v-sizing :fix})
                        ;; Row and column place the last stored child first.
                        (let [item {:y 96 :height 32 :layout-item-v-sizing :fix}]
                          (sb/rect :last (orient (assoc item :x 352 :width 48 :layout-item-h-sizing :fix
                                                        :fills [{:fill-color "#00aa00"}])))
                          (sb/rect :fill (orient (assoc item :x 176 :width 160 :layout-item-h-sizing :fill
                                                        :fills [{:fill-color "#ff0000"}])))
                          (sb/rect :first (orient (assoc item :x 112 :width 48 :layout-item-h-sizing :fix
                                                         :fills [{:fill-color "#0000ff"}]))))))))

(defn- case-opts
  [direction]
  {:params {:direction direction}
   :view {:scale 1 :x 0 :y 0 :viewport (get-viewport direction)}
   :context :fresh})

(defn- get-frame-anchor
  [rtx frame]
  (grc/rect->point (get-in rtx [:scene :objects frame :selrect])))

(defn- resize-once
  [rtx sx sy]
  (let [frame  (snapshot/ref-id (:scene rtx) :frame)
        anchor (get-frame-anchor rtx frame)]
    (-> rtx
        (mod/sequence :auto-commit
          (mod/resize* frame 12 sx sy anchor))
        render/to-full)))

(defn- resize-round-trip
  [rtx sx sy]
  (let [frame  (snapshot/ref-id (:scene rtx) :frame)
        anchor (get-frame-anchor rtx frame)]
    (-> rtx
        (mod/sequence :auto-commit
          (mod/resize* frame 12 sx sy anchor)
          (mod/resize* frame 12 (/ 1 sx) (/ 1 sy) anchor)
          (mod/resize* frame 24 sx sy anchor))
        render/to-full)))

(decl/defcase :flex/resize-row
  (assoc (case-opts :row) :description "Widens a row with one item that fills the extra space.")
  [rtx]
  (resize-once rtx 1.5 1))

(decl/defcase :flex/resize-row-round-trip
  (assoc (case-opts :row) :description "Expands, contracts, then expands the row over more steps.")
  [rtx]
  (resize-round-trip rtx 1.5 1))

(decl/defcase :flex/resize-column
  (assoc (case-opts :column) :description "Makes a column taller with one item that fills the extra space.")
  [rtx]
  (resize-once rtx 1 1.5))

(decl/defcase :flex/resize-column-round-trip
  (assoc (case-opts :column) :description "Expands, contracts, then expands the column over more steps.")
  [rtx]
  (resize-round-trip rtx 1 1.5))
