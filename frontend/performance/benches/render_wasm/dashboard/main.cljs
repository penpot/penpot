;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.dashboard.main
  (:require
   [benches.render-wasm.dashboard.download :as download]
   [benches.render-wasm.dashboard.loader :as loader]
   [benches.render-wasm.dashboard.measurements :as measurements]
   [benches.render-wasm.dashboard.plot :as plot]
   [benches.render-wasm.result :as result]))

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
    (let [snapshot (try
                     (let [text (await (read-text))]
                       (when (= request-id @request)
                         {:run (loader/decode-run text) :text text}))
                     (catch :default _
                       (when (= request-id @request)
                         (set! (.-value select) "")
                         (set! (.-textContent status) "Could not load this renderer benchmark run."))
                       nil))]
      (when snapshot (on-open snapshot)))))

(defn- ^:async show-saved-runs
  [^js select ^js status workspace-runs]
  (let [available (try
                    (await workspace-runs)
                    (catch :default _ nil))]
    (when (.-isConnected select)
      (if-some [{:keys [runs failed-checks]} available]
        (do
          (doseq [{:keys [home saved-at]} runs]
            (.add select (js/Option. (if saved-at (str saved-at " | " home) home) home)))
          (set! (.-disabled select) (empty? runs))
          (set! (.-textContent status)
                (cond
                  (pos? failed-checks) "The workspace run list is incomplete. Reload to try again."
                  (empty? runs) "No workspace runs found."
                  :else "")))
        (set! (.-textContent status) "Could not read the workspace run list.")))))

(defn- ^js get-element
  [^js card id]
  (.querySelector card (str "#" id)))

(defn- prefix-card-ids
  [^js card prefix]
  (doseq [^js element (array-seq (.querySelectorAll card "[id]"))]
    (set! (.-id element) (str prefix (.-id element))))
  (doseq [^js label (array-seq (.querySelectorAll card "label[for]"))]
    (set! (.-htmlFor label) (str prefix (.-htmlFor label)))))

(defn- show-progress
  [^js status run {:keys [attempts remaining outcome]}]
  (let [completed (count (filter #(and (= :completed (:outcome %)) (not (:warmup? %))) attempts))]
    (set! (.-textContent status)
          (str completed " of " (get-in run [:plan :repetitions]) " measured attempts completed"
               " · " (:repetitions remaining) " unattempted"
               (when outcome (str " · case " (name (:outcome outcome))))))))

(defn- save-file
  [^js status get-file]
  (set! (.-textContent status) "")
  (try
    (download/save-transit (get-file))
    (catch :default _
      (set! (.-textContent status) "Could not download this file."))))

(defn- init-card
  [^js card number workspace-runs on-fill]
  (let [source          (get-element card "run-source")
        input           (get-element card "run-file")
        choose-file     (get-element card "choose-run-file")
        select          (get-element card "saved-run")
        list-status     (get-element card "run-list-status")
        status          (get-element card "run-status")
        cases           (get-element card "run-cases")
        case-view       (get-element card "case-view")
        case-status     (get-element card "case-status")
        chart           (get-element card "case-chart")
        download-run    (get-element card "download-run")
        download-case   (get-element card "download-case")
        download-status (get-element card "download-status")
        color           (get-element card "color-calls")
        warmups         (get-element card "show-warmups")
        timings         (get-element card "timing-view")
        log-scale       (get-element card "log-scale")
        request         (atom 0)
        state           (atom nil)
        redraw          (fn []
                          (when-let [case-data (:case @state)]
                            (try
                              (let [view (keyword (.-value timings))
                                    rows (measurements/get-timing-rows case-data view)]
                                (if (and (= :phase view) (empty? rows))
                                  (set! (.-textContent chart) "No recorded phase durations in this view.")
                                  (plot/render chart rows {:color-calls (.-checked color)
                                                           :log-scale (.-checked log-scale)
                                                           :show-empty-phases (not= :phase view)})))
                              (catch :default _
                                (set! (.-textContent chart)
                                      "Could not draw this case. Download the case to inspect its data.")))))
        refresh-case    (fn []
                          (let [run (:run @state)]
                            (when-some [id (get-in run [:plan :cases (.-selectedIndex cases) :id])]
                              (let [case-data (measurements/get-case run id {:show-warmups (.-checked warmups)})]
                                (swap! state assoc :case case-data)
                                (set! (.-disabled download-case) false)
                                (show-progress case-status run case-data)
                                (redraw)))))
        open            (fn [read-text]
                          (when-not @state
                            (open-run status select request read-text
                                      (fn [{:keys [run] :as snapshot}]
                                        (let [focus-in-source (.contains source (.-activeElement js/document))]
                                          (reset! state snapshot)
                                          (show-run status cases run)
                                          (refresh-case)
                                          (let [has-cases (pos? (.-length cases))]
                                            (set! (.-hidden case-view) (not has-cases))
                                            (set! (.-hidden download-run) false)
                                            (.replaceChildren select)
                                            (.remove source)
                                            (when focus-in-source
                                              (.focus (if has-cases cases download-run))))
                                          (on-fill))))))]
    (prefix-card-ids card (str "run-" number "-"))
    (.setAttribute card "aria-label" (str "Run card " number))
    (.setAttribute select "aria-describedby" (.-id list-status))
    (.addEventListener select "change"
                       (fn [_]
                         (let [home (.-value select)]
                           (when (seq home)
                             (open #(loader/fetch-run-text home))))))
    (.addEventListener choose-file "click"
                       (fn [_]
                         (when-not @state
                           (swap! request inc)
                           (set! (.-value select) "")
                           (set! (.-textContent status) "")
                           (.click input))))
    (.addEventListener input "change"
                       (fn [_]
                         (when-let [file (.item (.-files input) 0)]
                           (set! (.-value input) "")
                           (open #(.text file)))))
    (.addEventListener cases "change"
                       (fn [_]
                         (set! (.-textContent download-status) "")
                         (refresh-case)))
    (.addEventListener color "change" redraw)
    (.addEventListener warmups "change" refresh-case)
    (.addEventListener log-scale "change" redraw)
    (.addEventListener timings "change" redraw)
    (.addEventListener download-run "click"
                       (fn [_]
                         (when-let [text (:text @state)]
                           (save-file download-status (fn [] {:filename "run.transit" :text text})))))
    (.addEventListener download-case "click"
                       (fn [_]
                         (let [{case-data :case :keys [run]} @state]
                           (when case-data
                             (save-file download-status #(download/get-case-file run case-data))))))
    (show-saved-runs select list-status workspace-runs)))

(defn init
  "Shows saved renderer benchmark runs in separate cards."
  []
  (let [^js stack       (.getElementById js/document "run-cards")
        ^js template    (.getElementById js/document "run-card-template")
        workspace-runs  (loader/fetch-runs)]
    (letfn [(append-empty-card []
              (let [^js card (.cloneNode (.. template -content -firstElementChild) true)
                    number   (inc (.-childElementCount stack))]
                (init-card card number workspace-runs append-empty-card)
                (.append stack card)))]
      (append-empty-card))))
