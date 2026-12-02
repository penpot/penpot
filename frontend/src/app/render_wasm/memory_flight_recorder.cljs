;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.render-wasm.memory-flight-recorder
  "TEMP: ring-buffer of WASM memory samples in localStorage.

   Chrome OOM-kills the tab without JS shutdown hooks. Sync writes of a compact
   sample trail let the next load show what was growing just before the kill.
   Remove once the retention strategy is validated."
  (:require
   [app.common.transit :as t]
   [app.common.uuid :as uuid]
   [app.render-wasm.api :as wasm.api]
   [app.util.globals :as ug]
   [app.util.storage :as storage]))

(def ^:private ^:const storage-key "penpot:wasm-memory-flight")
(def ^:private ^:const sample-interval-ms 1000)
(def ^:private ^:const max-samples 120)

(defonce ^:private running?* (atom false))
(defonce ^:private interval-id* (atom nil))
(defonce ^:private pagehide-handler* (atom nil))
(defonce ^:private session-id* (atom nil))
(defonce ^:private recovered-flight* (atom nil))

(defn- now-ms
  []
  (.now js/Date))

(defn compact-memory-sample
  "Keeps only the fields useful for post-crash triage."
  [snap]
  (when (map? snap)
    (let [js-heap   (:js-heap snap)
          accounted (:accounted snap)
          js-used   (:used js-heap)
          images    (:image-bytes accounted)
          atlases   (:atlas-bytes accounted)
          scratch   (:scratch-bytes accounted)
          gpu       (when (or (number? images) (number? atlases) (number? scratch))
                      (+ (or images 0) (or atlases 0) (or scratch 0)))]
      (cond-> {:at              (now-ms)
               :js-used         js-used
               :js-limit        (:limit js-heap)
               :wasm-heap       (:wasm-heap-bytes snap)
               :ceiling         (:ceiling-bytes snap)
               :accounted       (:accounted-bytes accounted)
               :pools           (:pools-heap-bytes accounted)
               :images          images
               :image-count     (:image-count accounted)
               :atlases         atlases
               :scratch         scratch
               :gpu             gpu
               :tm-est          (when (and (number? js-used) (number? gpu))
                                  (+ js-used gpu))
               :pages           (:retained-count snap)
               :shapes          (:retained-shapes accounted)
               :active-page-id  (some-> (:active-page-id snap) str)
               :stop-reason     (:stop-reason snap)
               :over-budget     (:over-budget snap)}
        (seq (:lru snap))
        (assoc :lru-count (count (:lru snap)))))))

(defn append-sample
  "Pure ring-buffer append. Newest sample last."
  [samples sample limit]
  (let [limit (or limit max-samples)
        next  (conj (vec samples) sample)
        n     (count next)]
    (if (> n limit)
      (subvec next (- n limit))
      next)))

(defn peak-by
  "Sample in `samples` with the highest numeric `k`, or nil."
  [samples k]
  (->> samples
       (filter #(number? (get % k)))
       (sort-by #(get % k))
       last))

(defn summarize-flight
  [flight]
  (when (map? flight)
    (let [samples (:samples flight)]
      {:session-id (:session-id flight)
       :graceful?  (boolean (:graceful-shutdown flight))
       :sample-count (count samples)
       :first-at   (:at (first samples))
       :last-at    (:at (last samples))
       :peak-js    (peak-by samples :js-used)
       :peak-tm    (peak-by samples :tm-est)
       :peak-accounted (peak-by samples :accounted)
       :peak-images (peak-by samples :images)
       :last       (last samples)})))

(defn- read-stored-flight
  []
  (when-let [ls storage/local-storage]
    (try
      (when-let [raw (.getItem ^js ls storage-key)]
        (t/decode-str raw))
      (catch :default _
        nil))))

(defn- write-stored-flight
  [flight]
  (when-let [ls storage/local-storage]
    (try
      (.setItem ^js ls storage-key (t/encode-str flight))
      true
      (catch :default _
        ;; Quota or private mode: drop older half and retry once.
        (try
          (let [trimmed (update flight :samples
                                (fn [samples]
                                  (let [v (vec samples)
                                        n (count v)]
                                    (if (> n 2)
                                      (subvec v (quot n 2))
                                      v))))]
            (.setItem ^js ls storage-key (t/encode-str trimmed))
            true)
          (catch :default _
            false))))))

(defn get-recovered-flight
  "Previous session trail when the tab likely died without a graceful shutdown."
  []
  @recovered-flight*)

(defn get-recovered-flight-summary
  []
  (summarize-flight @recovered-flight*))

(defn- mark-graceful-shutdown*
  []
  (when-let [sid @session-id*]
    (when-let [stored (read-stored-flight)]
      (when (= sid (:session-id stored))
        (write-stored-flight (assoc stored :graceful-shutdown true))))))

(defn mark-graceful-shutdown
  "Call on intentional leaves (clear-canvas / pagehide) so reload is not a crash."
  []
  (mark-graceful-shutdown*))

(defn- record-sample
  []
  (when-let [sid @session-id*]
    (let [sample (compact-memory-sample (wasm.api/get-page-pool-memory-debug))
          stored (or (read-stored-flight)
                     {:session-id sid
                      :graceful-shutdown false
                      :samples []})
          flight (-> stored
                     (assoc :session-id sid
                            :graceful-shutdown false)
                     (update :samples append-sample sample max-samples))]
      (write-stored-flight flight))))

(defn- install-pagehide-handler
  []
  (when (and ug/window (nil? @pagehide-handler*))
    (let [handler (fn [_] (mark-graceful-shutdown*))]
      (.addEventListener ^js ug/window "pagehide" handler)
      (reset! pagehide-handler* handler))))

(defn- remove-pagehide-handler
  []
  (when-let [handler @pagehide-handler*]
    (when ug/window
      (.removeEventListener ^js ug/window "pagehide" handler))
    (reset! pagehide-handler* nil)))

(defn start-memory-flight-recorder
  "Starts 1 Hz sampling. On first start in this document, loads any prior
   non-graceful trail into `recovered-flight*` and begins a new session."
  []
  (when-not @running?*
    (let [previous (read-stored-flight)]
      (when (and (map? previous)
                 (seq (:samples previous))
                 (not (:graceful-shutdown previous)))
        (reset! recovered-flight* previous)
        (js/console.warn
         "[wasm-memory-flight] recovered trail after non-graceful exit"
         (clj->js (summarize-flight previous) :keyword-fn name))
        (js/console.warn
         "[wasm-memory-flight] last samples"
         (clj->js (take-last 8 (:samples previous)) :keyword-fn name)))
      (let [sid (str (uuid/next))]
        (reset! session-id* sid)
        (write-stored-flight {:session-id sid
                              :graceful-shutdown false
                              :samples []})
        (install-pagehide-handler)
        (record-sample)
        (reset! interval-id*
                (js/setInterval record-sample sample-interval-ms))
        (reset! running?* true))))
  nil)

(defn stop-memory-flight-recorder
  "Stops sampling. Does not mark graceful by itself (OOM must stay dirty)."
  []
  (when-let [id @interval-id*]
    (js/clearInterval id)
    (reset! interval-id* nil))
  (remove-pagehide-handler)
  (reset! running?* false)
  nil)
