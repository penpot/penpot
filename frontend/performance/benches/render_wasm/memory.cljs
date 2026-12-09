;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.memory
  "Raw WASM memory snapshots and byte-count validity.")

(def schema:sample
  "One tagged memory snapshot with the raw byte readings."
  [:map {:closed true}
   [:phase [:enum :preparation :main :reset]]
   [:source [:enum :automatic :case]]
   [:tag :keyword]
   [:values [:map {:closed true}
             [:allocator-in-use-bytes number?]
             [:allocator-free-bytes number?]
             [:linear-memory-bytes number?]]]
   [:invalid-reason {:optional true}
    [:enum :invalid-byte-count :invalid-linear-memory-limit
     :allocator-footprint-exceeds-linear-memory :linear-memory-exceeds-limit]]])

(defn- byte-count?
  [value]
  (and (js/Number.isSafeInteger value) (<= 0 value)))

(defn get-invalid-reason
  "Returns the reason a raw memory reading is invalid, or nil."
  [{:keys [allocator-in-use-bytes allocator-free-bytes linear-memory-bytes]} limit]
  (cond
    (not (and (byte-count? allocator-in-use-bytes)
              (byte-count? allocator-free-bytes)
              (byte-count? linear-memory-bytes)))
    :invalid-byte-count

    (not (and (byte-count? limit) (pos? limit)))
    :invalid-linear-memory-limit

    (> (+ allocator-in-use-bytes allocator-free-bytes) linear-memory-bytes)
    :allocator-footprint-exceeds-linear-memory

    (> linear-memory-bytes limit)
    :linear-memory-exceeds-limit))
