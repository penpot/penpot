;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.browser.memory
  (:require
   [app.common.render-wasm.mem :as mem]
   [benches.render-wasm.memory :as memory]))

(defn- get-sample
  [phase source tag limit]
  (let [values (assoc (mem/get-allocator-stats) :linear-memory-bytes (mem/size (mem/get-heap-u8)))
        reason (memory/get-invalid-reason values limit)]
    (cond-> {:phase phase :source source :tag tag :values values}
      reason (assoc :invalid-reason reason))))

(defn recorder
  "Returns a recorder for the supplied sample buffer, or nil when disabled."
  [samples limit]
  (when samples
    (fn [phase source tag]
      (vswap! samples conj (get-sample phase source tag limit)))))

(defn with-samples
  "Adds the captured snapshots to the evidence when the buffer has readings."
  [evidence samples]
  (if-some [points (some-> samples deref not-empty)]
    (assoc evidence :memory-samples points)
    evidence))
