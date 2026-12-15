;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.render-wasm.kitchen
  "Tells the renderer which Kitchen experiments are active, so the
  dispatchers the weaver writes into its overridden functions pick
  their versions, and sends it the shape attributes experiments feed
  it. The frontend, its worker and the exporter send the active set
  before the renderer loads shapes or draws.

  The weaver wraps core's shape uploads with the `extend-` functions
  here only when an experiment feeds attributes, so core's uploads stay
  as they are otherwise.

  A feed is a function of the attribute's value and the shape that
  sends it to the current shape in the renderer, and removes it when
  the value is nil. The shape gives what else the renderer needs with
  it, such as the transform the value applies to.
  It runs whether or not its experiment is active: the data sits unused
  in the renderer until it is."
  (:require
   [app.common.kitchen :as kitchen]
   [app.common.kitchen.installed :as installed]
   [app.common.render-wasm.helpers :as h]
   [app.common.render-wasm.kitchen.feeds :as feeds]
   [app.common.render-wasm.wasm :as wasm]))

(defonce ^:private sent
  ;; The module and the active set last sent to it
  (volatile! nil))

(defn send-active-experiments
  "Sends `active`, a map from experiment id to variant id, to the
  renderer, unless the renderer already has it. The renderer draws its
  shapes again when the set changes."
  [active]
  (let [module wasm/internal-module
        [sent-module sent-active] @sent]
    (when (and (fn? (unchecked-get module "_kitchen_set_active"))
               (not (and (identical? module sent-module) (= active sent-active))))
      (let [{:keys [low high variants]} (kitchen/get-renderer-set installed/experiments active)]
        (doseq [[index variant] variants]
          (h/call module "_kitchen_set_variant" index variant))
        (h/call module "_kitchen_set_active" low high)
        (vreset! sent [module active])))))

;; ---- Feeding experiment attributes to the renderer

(defn- get-feeds
  [feeds]
  (into {} feeds))

(defn- has-fed-attr?
  [feeds shape]
  (some #(some? (get shape %)) (keys feeds)))

(defn- clear-shape
  []
  (let [module wasm/internal-module]
    (when (fn? (unchecked-get module "_kitchen_clear_shape"))
      (h/call module "_kitchen_clear_shape"))))

(defn- write-fed-attrs
  [feeds shape]
  (clear-shape)
  (doseq [[attr feed] feeds
          :let [value (get shape attr)]
          :when (some? value)]
    (feed value shape)))

(defn extend-needs-shape-tail
  "Extends core's `needs-shape-tail?`: a shape with an attribute an
  experiment feeds needs the tail, where Kitchen sends it."
  ([core]
   (extend-needs-shape-tail core feeds/feeds))
  ([core feeds]
   (let [feeds (get-feeds feeds)]
     (fn [shape]
       (or (core shape)
           (boolean (has-fed-attr? feeds shape)))))))

(defn extend-write-shape-tail
  "Extends core's `write-shape-tail!`: drops the experiment data of the
  current shape and sends each attribute experiments feed."
  ([core]
   (extend-write-shape-tail core feeds/feeds))
  ([core feeds]
   (let [feeds (get-feeds feeds)]
     (fn [shape]
       (core shape)
       (write-fed-attrs feeds shape)))))

(defn extend-set-wasm-attr
  "Extends the frontend's `set-wasm-attr!`, which sends a changed
  attribute of the current shape: Kitchen sends the attributes
  experiments feed, nil when the change removed it. Returns no
  callbacks for them."
  ([core]
   (extend-set-wasm-attr core feeds/feeds))
  ([core feeds]
   (let [feeds (get-feeds feeds)]
     (fn [shape attr]
       (if-let [feed (get feeds attr)]
         (do (when (and (wasm/live?) (not @wasm/reloading?))
               (feed (get shape attr) shape))
             nil)
         (core shape attr))))))
