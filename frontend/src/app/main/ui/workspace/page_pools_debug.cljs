;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.page-pools-debug
  "TEMP overlay for WASM page-pool memory debugging. Remove once validated."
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
  [used total]
  (if (and (number? used) (number? total) (pos? total))
    (dm/str (.toFixed (* 100 (/ used total)) 0) "%")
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
      (let [{:keys [js-heap over-budget stop-reason accounted
                    file-geometry-ready retained-count active-page-id
                    lru pages evictions]}
            @snapshot*
            js-used (:used js-heap)
            js-limit (:limit js-heap)
            accounted (or accounted {})]
        [:div {:class (stl/css :page-pools-debug)
               :data-testid "wasm-page-pools-debug"}
         [:div {:class (stl/css :title)} "WASM page pools (TEMP)"]
         [:div {:class (stl/css-case :row true :warn over-budget)}
          (dm/str "js heap " (format-bytes js-used)
                  " / " (format-bytes js-limit)
                  " (" (format-pct js-used js-limit) ")"
                  (when stop-reason
                    (dm/str " · " (name stop-reason))))]
         [:div {:class (stl/css :row)}
          (dm/str "pools ~" (format-bytes (:pools-heap-bytes accounted))
                  " · shapes " (or (:retained-shapes accounted) "?")
                  " · pages " (or retained-count 0)
                  " · ready " (boolean file-geometry-ready))]
         [:div {:class (stl/css :section)} "retained"]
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
         [:div {:class (stl/css :section)} "discarded"]
         (if (seq evictions)
           (for [[idx entry] (map-indexed vector (reverse (take-last 8 evictions)))]
             [:div {:key (dm/str idx "-" (:page-id entry) "-" (:at entry))
                    :class (stl/css :row)}
              (dm/str (page-label pages-index (:page-id entry))
                      " · " (name (:reason entry))
                      " @" (format-clock (:at entry)))])
           [:div {:class (stl/css :row)} "(none)"])]))))
