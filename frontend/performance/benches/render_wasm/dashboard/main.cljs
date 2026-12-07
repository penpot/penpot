;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.dashboard.main
  (:require
   [benches.render-wasm.dashboard.loader :as loader]
   [benches.render-wasm.dashboard.measurements :as measurements]
   [benches.render-wasm.dashboard.plot :as plot]
   [benches.render-wasm.result :as result]
   [cljs.pprint :as pprint]))

(defn- show-run
  [^js status ^js cases run]
  (let [planned (get-in run [:plan :cases])
        browser (get-in run [:metadata :environment :browser-engine])]
    (.replaceChildren cases)
    (doseq [{:keys [id]} planned]
      (.add cases (js/Option. (result/case-name id))))
    (set! (.-textContent status)
          (str "Run " (:run-id run)
               " · " (name (get-in run [:termination :reason]))
               (when browser (str " · " (result/case-name browser)))
               (when (empty? planned) " · no planned cases.")))))

(defn- ^:async open-run
  [^js status ^js select request read-text on-open]
  (let [request-id (swap! request inc)]
    (set! (.-textContent status) "Reading run...")
    (let [run (try
                (let [text (await (read-text))]
                  (when (= request-id @request)
                    (loader/decode-run text)))
                (catch :default _
                  (when (= request-id @request)
                    (set! (.-value select) "")
                    (set! (.-textContent status) "Could not load this renderer benchmark run."))
                  nil))]
      (when run (on-open run)))))

(defn- ^:async show-saved-runs
  [^js select ^js status]
  (try
    (let [{:keys [runs failed-checks]} (await (loader/fetch-runs))]
      (doseq [{:keys [home saved-at]} runs]
        (.add select (js/Option. (if saved-at (str saved-at " | " home) home) home)))
      (set! (.-disabled select) (empty? runs))
      (set! (.-textContent status)
            (cond
              (pos? failed-checks) "The workspace run list is incomplete. Reload to try again."
              (empty? runs) "No workspace runs found."
              :else "")))
    (catch :default _
      (set! (.-textContent status) "Could not read the workspace run list."))))

(defn- get-element
  [id]
  (.getElementById js/document id))

(defn- show-progress
  [^js status run {:keys [attempts remaining outcome]}]
  (let [completed (count (filter #(and (= :completed (:outcome %)) (not (:warmup? %))) attempts))]
    (set! (.-textContent status)
          (str completed " of " (get-in run [:plan :repetitions]) " measured attempts completed"
               " · " (:repetitions remaining) " unattempted"
               (when outcome (str " · case " (name (:outcome outcome))))))))

(defn init
  "Opens a saved renderer benchmark run and shows the selected case."
  []
  (let [input        (get-element "run-file")
        select       (get-element "saved-run")
        list-status  (get-element "run-list-status")
        status       (get-element "run-status")
        cases        (get-element "run-cases")
        case-view    (get-element "case-view")
        case-status  (get-element "case-status")
        chart        (get-element "case-chart")
        details      (get-element "case-details")
        evidence     (get-element "case-evidence")
        color        (get-element "color-calls")
        warmups      (get-element "show-warmups")
        timings      (get-element "timing-view")
        log-scale    (get-element "log-scale")
        request      (atom 0)
        state        (atom nil)
        redraw       (fn []
                       (when-let [rows (get-in @state [:case :rows])]
                         (try
                           (let [rows (measurements/get-timing-rows rows (keyword (.-value timings)))]
                             (plot/render chart rows {:color-calls (.-checked color)
                                                      :log-scale (.-checked log-scale)}))
                           (catch :default _
                             (set! (.-textContent chart)
                                   "Could not draw this case. Saved evidence is still available.")))))
        refresh-case (fn []
                       (let [run (:run @state)]
                         (when-let [id (get-in run [:plan :cases (.-selectedIndex cases) :id])]
                           (let [case-data (measurements/get-case run id {:show-warmups (.-checked warmups)})]
                             (swap! state assoc :case case-data)
                             (show-progress case-status run case-data)
                             (redraw)))))
        select-case  (fn []
                       (set! (.-open details) false)
                       (set! (.-textContent evidence) "")
                       (refresh-case))
        open         (fn [read-text]
                       (set! (.-hidden case-view) true)
                       (reset! state nil)
                       (open-run status select request read-text
                                 (fn [run]
                                   (reset! state {:run run})
                                   (show-run status cases run)
                                   (select-case)
                                   (set! (.-hidden case-view) (zero? (.-length cases))))))]
    (.addEventListener select "change" #(open (fn [] (loader/fetch-run-text (.-value select)))))
    (.addEventListener input "change"
                       (fn [_]
                         (when-let [file (.item (.-files input) 0)]
                           (set! (.-value input) "")
                           (set! (.-value select) "")
                           (open #(.text file)))))
    (.addEventListener cases "change" select-case)
    (.addEventListener color "change" redraw)
    (.addEventListener warmups "change" refresh-case)
    (.addEventListener log-scale "change" redraw)
    (.addEventListener timings "change" redraw)
    (.addEventListener details "toggle"
                       (fn [_]
                         (when (and (.-open details) (empty? (.-textContent evidence)))
                           (set! (.-textContent evidence)
                                 (with-out-str
                                   (pprint/pprint (select-keys (:case @state)
                                                               [:preparations :attempts :outcome :remaining])))))))
    (show-saved-runs select list-status)))
