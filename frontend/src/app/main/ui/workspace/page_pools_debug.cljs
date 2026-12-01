;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.page-pools-debug
  "TEMP overlay for WASM page-pool memory budget debugging. Remove once the
   retention strategy is validated in real files."
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data.macros :as dm]
   [app.main.data.helpers :as dsh]
   [app.main.store :as st]
   [app.render-wasm.api :as wasm.api]
   [app.util.debug :as dbg]
   [cuerdas.core :as str]
   [rumext.v2 :as mf]))

(def ^:private ^:const refresh-ms 500)

(defn- format-bytes
  [n]
  (cond
    (not (number? n)) "n/a"
    (< n 1024) (dm/str (js/Math.round n) " B")
    (< n (* 1024 1024)) (dm/str (.toFixed (/ n 1024) 1) " KB")
    (< n (* 1024 1024 1024)) (dm/str (.toFixed (/ n (* 1024 1024)) 1) " MB")
    :else (dm/str (.toFixed (/ n (* 1024 1024 1024)) 2) " GB")))

(defn- format-pct
  [n]
  (if (number? n)
    (dm/str (.toFixed n 0) "%")
    "n/a"))

(defn- short-id
  [id]
  (when id
    (let [s (dm/str id)]
      (subs s 0 (min 13 (count s))))))

(defn- page-label
  [pages-index page-id]
  (let [name (get-in pages-index [page-id :name])]
    (if (str/blank? name)
      (short-id page-id)
      (dm/str name " (" (short-id page-id) ")"))))

(defn- format-clock
  [ms]
  (when (number? ms)
    (let [d (js/Date. ms)
          pad (fn [n]
                (let [s (dm/str n)]
                  (if (< n 10) (dm/str "0" s) s)))]
      (dm/str (pad (.getHours d)) ":"
              (pad (.getMinutes d)) ":"
              (pad (.getSeconds d))))))

(mf/defc page-pools-debug-overlay*
  {::mf/private true}
  []
  (let [dbg-state (mf/deref dbg/state)
        visible?  (contains? dbg-state :wasm-page-pools)
        snapshot* (mf/use-state nil)
        file-data (dsh/lookup-file-data @st/state)
        pages-index (get file-data :pages-index)]

    (mf/with-effect [visible?]
      (when visible?
        (let [tick (fn []
                     (reset! snapshot* (wasm.api/get-page-pool-memory-debug)))
              id   (js/setInterval tick refresh-ms)]
          (tick)
          (fn []
            (js/clearInterval id)))))

    (when visible?
      (let [{:keys [device-memory-gb ceiling-bytes wasm-heap-bytes wasm-soft-bytes
                    wasm-hard-bytes wasm-pct js-heap js-emergency-ratio over-budget
                    stop-reason accounted file-geometry-ready retained-count
                    active-page-id lru pages evictions last-retention-note]}
            @snapshot*
            js-used (:used js-heap)
            js-limit (:limit js-heap)
            accounted (or accounted {})
            pools-heap (:pools-heap-bytes accounted)
            live-gpu (+ (or (:doc-atlas-bytes accounted) 0)
                        (or (:tile-atlas-bytes accounted) 0))]
        [:div {:class (stl/css :page-pools-debug)
               :data-testid "wasm-page-pools-debug"}
         [:div {:class (stl/css :title)} "WASM page pools (TEMP)"]
         [:div {:class (stl/css-case :row true :warn over-budget)}
          (dm/str "live pools ~" (format-bytes pools-heap)
                  " · shapes " (or (:retained-shapes accounted) "?")
                  " · pools " (or (:retained-pools accounted) "?")
                  (when stop-reason
                    (dm/str " · " (name stop-reason))))]
         [:div {:class (stl/css :row)}
          (dm/str "live GPU approx doc-atlas "
                  (format-bytes (:doc-atlas-bytes accounted))
                  " · tile-atlas "
                  (format-bytes (:tile-atlas-bytes accounted))
                  " · sum " (format-bytes live-gpu))]
         [:div {:class (stl/css :row)}
          (dm/str "HEAPU8 reserved " (format-bytes wasm-heap-bytes)
                  " / ceiling " (format-bytes ceiling-bytes)
                  " (" (format-pct wasm-pct) ")"
                  " — high-water, rarely shrinks")]
         [:div {:class (stl/css :row)}
          (dm/str "  soft " (format-bytes wasm-soft-bytes)
                  " · hard " (format-bytes wasm-hard-bytes)
                  (when (number? device-memory-gb)
                    (dm/str " · device " device-memory-gb " GB")))]
         [:div {:class (stl/css :row)}
          (dm/str "js heap " (format-bytes js-used)
                  " / " (format-bytes js-limit)
                  " (includes HEAPU8 buffer; not Task Manager"
                  (when (number? js-emergency-ratio)
                    (dm/str "; brake≥"
                            (js/Math.round (* 100 js-emergency-ratio))
                            "%"))
                  ")")]
         [:div {:class (stl/css :row)}
          "Task Manager footprint still includes more GPU/native than these lines"]
         [:div {:class (stl/css :row)}
          (dm/str "file-ready " (boolean file-geometry-ready)
                  " · pages " (or retained-count 0)
                  (when-let [note last-retention-note]
                    (dm/str " · " (name (:reason note))
                            " @" (format-clock (:at note)))))]
         [:div {:class (stl/css :section)} "retained (LRU old→new)"]
         (if (seq lru)
           (for [page-id lru]
             (let [active? (= page-id active-page-id)
                   media?  (boolean (:media-loaded? (get pages page-id)))]
               [:div {:key (dm/str page-id)
                      :class (stl/css-case :row true :active active?)}
                (dm/str (if active? "● " "○ ")
                        (page-label pages-index page-id)
                        (when media? " · media"))]))
           [:div {:class (stl/css :row)} "(none)"])
         [:div {:class (stl/css :section)} "recently discarded"]
         (if (seq evictions)
           (for [[idx entry] (map-indexed vector (reverse evictions))]
             [:div {:key (dm/str idx "-" (:page-id entry) "-" (:at entry))
                    :class (stl/css :row)}
              (dm/str (page-label pages-index (:page-id entry))
                      " · " (name (:reason entry))
                      " @" (format-clock (:at entry)))])
           [:div {:class (stl/css :row)} "(none)"])]))))
