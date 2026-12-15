;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.render-wasm.kitchen
  "Tells the renderer which Kitchen experiments are active, so the
  dispatchers the weaver writes into its overridden functions pick
  their versions. The frontend, its worker and the exporter call it
  before the renderer loads shapes or draws."
  (:require
   [app.common.kitchen :as kitchen]
   [app.common.kitchen.installed :as installed]
   [app.common.render-wasm.helpers :as h]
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
