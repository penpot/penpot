;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.runtime.render
  "Renderer commands over a prepared context."
  (:require
   [benches.render-wasm.runtime.commands :refer [defcommand]]
   [benches.render-wasm.runtime.protocol :as protocol]))

(defn drain-evidence
  "Converts a completed drain to command evidence."
  [drain]
  {:end-ms (:end-ms drain)
   :metrics {:renderer/call-elapsed (mapv :duration-ms (:slices drain))}
   :trace drain})

(defcommand to-full
  "Waits for an animation frame, then renders until the renderer returns Full.

  Args:
    rtx: Context or Promise of it.

  Returns:
    A Promise of the context after renderer completion."
  {:async [complete fail]}
  [rtx]
  (let [hooks (:hooks rtx)]
    (-> (protocol/drain hooks {:flags 0 :origin ((:now hooks)) :immediate false})
        (.then #(complete rtx (drain-evidence %)))
        (.catch fail))))
