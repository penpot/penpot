;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.dashboard.format
  "Formats values for the dashboard view."
  (:require
   [clojure.string :as str]))

(def ^:private byte-number
  (js/Intl.NumberFormat. "en-US" #js {:maximumFractionDigits 2}))

(defn get-byte-unit
  "Returns the display label and divisor for a byte count."
  [value]
  (let [kibi 1024
        mebi (* kibi kibi)]
    (cond
      (>= value mebi) {:label "MiB" :divisor mebi}
      (>= value kibi) {:label "KiB" :divisor kibi}
      :else {:label "B" :divisor 1})))

(defn format-bytes
  "Formats a byte count in binary units. Exact labels also include the original count."
  ([value]
   (format-bytes value :compact))
  ([value detail]
   (let [{:keys [label divisor]} (get-byte-unit value)]
     (str (.format byte-number (/ value divisor)) " " label
          (when (and (= :exact detail) (> divisor 1))
            (str " (" (.format byte-number value) " B)"))))))

(defn format-reading
  "Formats a reading and its unit. Exact labels show the original byte count."
  ([value unit]
   (format-reading value unit :compact))
  ([value unit detail]
   (if (= :bytes unit)
     (format-bytes value detail)
     (str (js/Number (.toPrecision value 6)) " " (name unit)))))

(defn format-memory-caption
  "Formats the observed linear capacity and configured limits."
  [{[low high] :capacity-range :keys [limits]}]
  (str "Linear capacity (plotted snapshots): "
       (if (some? low)
         (str (format-bytes low :exact)
              (when (< low high) (str " to " (format-bytes high :exact))))
         "unavailable")
       " · Configured " (if (next limits) "limits" "limit") ": "
       (if (seq limits)
         (str/join "; " (map #(format-bytes % :exact) limits))
         "unavailable")))
