;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.dashboard.main
  (:require
   [benches.render-wasm.dashboard.download :as download]
   [benches.render-wasm.dashboard.format :as format]
   [benches.render-wasm.dashboard.loader :as loader]
   [benches.render-wasm.dashboard.measurements :as measurements]
   [benches.render-wasm.dashboard.model :as model]
   [benches.render-wasm.dashboard.plot :as plot]
   [benches.render-wasm.result :as result]))

(defn- ^js get-element
  [^js card id]
  (.querySelector card (str "#" (.-id card) "-" id)))

(defn- set-text
  [card id text]
  (let [^js element (get-element card id)]
    (set! (.-textContent element) text)))

(defn- get-workspace-status
  [{:keys [status runs failed-checks]}]
  (case status
    :loading "Looking for workspace runs..."
    :failed "Could not read the workspace run list."
    :loaded (cond
              (pos? failed-checks) "The workspace run list is incomplete. Reload to try again."
              (empty? runs) "No workspace runs found."
              :else "")))

(defn- get-run-description
  [run]
  (let [browser (get-in run [:metadata :environment :browser-engine])]
    (str "· " (name (get-in run [:termination :reason]))
         (when browser (str " · " (result/case-name browser)))
         (when (empty? (get-in run [:plan :cases])) " · no planned cases."))))

(defn- get-run-status
  [{:keys [read read-error]}]
  (cond
    read "Reading run..."
    (= :invalid-data read-error) "Invalid run data."
    (= :read-failed read-error) "Could not load this renderer benchmark run."
    :else ""))

(defn- get-progress-text
  [{:keys [snapshot case-evidence]}]
  (when-let [{:keys [attempts remaining outcome]} case-evidence]
    (let [completed (count (filter #(and (= :completed (:outcome %)) (not (:warmup? %))) attempts))]
      (str completed " of " (get-in snapshot [:run :plan :repetitions]) " measured attempts completed"
           " · " (:repetitions remaining) " unattempted"
           (when outcome (str " · case " (name (:outcome outcome))))))))

(defn- replace-run-options
  [^js select runs {:keys [home run]}]
  (let [run-id          (:run-id run)
        file-run?       (and run (nil? home))
        ^js placeholder (js/Option. (if file-run? (str "Run " run-id) "Choose a run") "")]
    (set! (.-disabled placeholder) true)
    (.replaceChildren select placeholder)
    (doseq [{option-home :home :keys [saved-at]} runs]
      (let [label (cond
                    (and (= option-home home) (not= option-home run-id))
                    (str option-home " · Run " run-id)

                    saved-at (str saved-at " | " option-home)
                    :else option-home)]
        (.add select (js/Option. label option-home))))))

(defn- render-run-picker
  [card before {:keys [snapshot read]} workspace refresh-options]
  (let [^js select (get-element card "saved-run")
        runs       (:runs workspace)]
    (when (or refresh-options (not (identical? snapshot (:snapshot before))))
      (replace-run-options select runs snapshot)
      (set! (.-disabled select) (empty? runs)))
    (when refresh-options
      (set-text card "run-list-status" (get-workspace-status workspace)))
    (set! (.-value select) (or (:home (or snapshot read)) ""))))

(defn- render-selected-case
  [card data]
  (let [^js select (get-element card "run-cases")
        ^js button (get-element card "download-case")]
    (set! (.-value select) (or (model/get-case-value data) ""))
    (set! (.-disabled button) (nil? (:case-evidence data)))
    (set-text card "case-status" (or (get-progress-text data) ""))))

(defn- render-run
  [card {:keys [case-id snapshot] :as data}]
  (let [^js picker      (get-element card "run-source")
        ^js description (get-element card "run-description")
        ^js cases       (get-element card "run-cases")
        ^js view        (get-element card "case-view")
        ^js button      (get-element card "download-run")]
    (.toggle (.-classList picker) "is-loaded" (some? snapshot))
    (set! (.-textContent description) (when snapshot (get-run-description (:run snapshot))))
    (set! (.-hidden description) (nil? snapshot))
    (set! (.-hidden button) (nil? snapshot))
    (.replaceChildren cases)
    (doseq [{:keys [value label]} (model/get-case-options data)]
      (.add cases (js/Option. label value)))
    (render-selected-case card data)
    (set! (.-hidden view) (nil? case-id))))

(defn- render-view-controls
  [card {:keys [timings memory-view show-warmups color-calls log-scale]}]
  (let [^js select (get-element card "timing-view")
        ^js memory (get-element card "memory-view-mode")
        ^js warmup (get-element card "show-warmups")
        ^js color  (get-element card "color-calls")
        ^js scale  (get-element card "log-scale")]
    (set! (.-value select) (name timings))
    (set! (.-value memory) (name memory-view))
    (set! (.-checked warmup) show-warmups)
    (set! (.-checked color) color-calls)
    (set! (.-checked scale) log-scale)))

(defn- chart-changed?
  [before after]
  (or (not= (:case-id before) (:case-id after))
      (not= (dissoc (:view before) :memory-view)
            (dissoc (:view after) :memory-view))
      (not= (:chart-error before) (:chart-error after))
      (not (identical? (:chart-rows before) (:chart-rows after)))))

(defn- render-chart
  [^js chart {:keys [case-evidence chart-error chart-rows view]}]
  (if chart-error
    (set! (.-textContent chart)
          (if case-evidence
            "Could not draw this case. Download the case to inspect its data."
            "Could not draw this case. Download the run to inspect its data."))
    (let [timings (:timings view)
          rows    (measurements/get-timing-rows chart-rows timings)]
      (if (and (= :phase timings) (empty? rows))
        (set! (.-textContent chart) "No recorded phase durations in this view.")
        (try
          (plot/render chart rows {:color-calls (:color-calls view)
                                   :log-scale (:log-scale view)
                                   :show-empty-phases (not= :phase timings)})
          (catch :default _ :failed))))))

(defn- render-memory-chart
  [card {:keys [rows traces] :as memory} {:keys [memory-view log-scale]}]
  (let [^js section (get-element card "memory-view")
        ^js chart   (get-element card "memory-chart")
        ^js note    (get-element card "memory-trace-note")
        trace       (= :trace memory-view)]
    (set! (.-hidden section) (nil? memory))
    (set! (.-hidden note) (not (and trace (seq traces))))
    (set-text card "memory-capacity" (when (seq rows) (format/format-memory-caption memory)))
    (cond
      (nil? memory) (.replaceChildren chart)
      (empty? rows) (set! (.-textContent chart) "All saved memory snapshots are from warmups.")
      :else (try
              (if trace
                (plot/render-memory-trace chart traces {:log-scale log-scale})
                (plot/render chart rows {:log-scale log-scale :show-empty-phases false}))
              (catch :default _
                (set! (.-textContent chart) "Could not draw memory snapshots. Download the case to inspect them."))))))

(defn- render-loaded-card
  [card before data]
  (let [new-run?       (not (identical? (:snapshot before) (:snapshot data)))
        memory         (get-in data [:chart-rows :memory])
        memory-options (select-keys (:view data) [:memory-view :log-scale])]
    (when (and (not new-run?)
               (or (not= (:case-id before) (:case-id data))
                   (not (identical? (:case-evidence before) (:case-evidence data)))))
      (render-selected-case card data))
    (when (or new-run? (not= (:view before) (:view data)))
      (render-view-controls card (:view data)))
    (when (or (not (identical? memory (get-in before [:chart-rows :memory])))
              (and memory (not= memory-options (select-keys (:view before) [:memory-view :log-scale]))))
      (render-memory-chart card memory memory-options))
    (when (and (some? (:case-id data)) (chart-changed? before data))
      (render-chart (get-element card "case-chart") data))))

(defn- render-card
  [card before data workspace refresh-options]
  (render-run-picker card before data workspace refresh-options)
  (when (or (not= (:read before) (:read data))
            (not= (:read-error before) (:read-error data)))
    (set-text card "run-status" (get-run-status data)))
  (when (not= (boolean (:download-error before)) (boolean (:download-error data)))
    (set-text card "download-status" (if (:download-error data) "Could not download this file." "")))
  (when-not (identical? (:snapshot before) (:snapshot data))
    (render-run card data)
    (when (nil? (:case-id data))
      (.replaceChildren (get-element card "case-chart"))
      (render-memory-chart card nil nil)))
  (when (model/loaded? data)
    (render-loaded-card card before data)))

(defn- get-card-state
  [state index]
  (get-in @state [:cards index]))

(defn- ^:async read-run
  [state dispatch index home read-text]
  (let [started    (dispatch {:type :run/read-started :card-index index :home home})
        request-id (get-in started [:cards index :request-id])
        result     (try
                     (let [text (await (read-text))]
                       (when (model/current-read? (get-card-state state index) request-id)
                         (try
                           {:type :run/read-succeeded
                            :snapshot {:run (loader/decode-run text) :text text}}
                           (catch :default _
                             {:type :run/invalid-data}))))
                     (catch :default _
                       {:type :run/read-failed}))]
    (when result
      (dispatch (assoc result :card-index index :request-id request-id)))))

(defn- ^:async read-workspace
  [dispatch]
  (let [result (try
                 {:type :workspace/loaded :workspace (await (loader/fetch-runs))}
                 (catch :default _ {:type :workspace/failed}))]
    (dispatch result)))

(defn- save-file
  [dispatch index get-file]
  (dispatch {:type :download/started :card-index index})
  (try
    (download/save-transit (get-file))
    (catch :default _
      (dispatch {:type :download/failed :card-index index}))))

(defn- on-value-change
  [^js input change]
  (.addEventListener input "change" (fn [_] (change (.-value input)))))

(defn- on-check-change
  [^js input change]
  (.addEventListener input "change" (fn [_] (change (.-checked input)))))

(defn- bind-run-controls
  [card state dispatch index]
  (let [^js select (get-element card "saved-run")
        ^js choose (get-element card "choose-run-file")
        ^js input  (get-element card "run-file")]
    (on-value-change select
                     (fn [home]
                       (when (seq home)
                         (read-run state dispatch index home #(loader/fetch-run-text home)))))
    (.addEventListener choose "click"
                       (fn [_]
                         (dispatch {:type :run/picker-opened :card-index index})
                         (.click input)))
    (.addEventListener input "change"
                       (fn [_]
                         (when-let [^js file (.item (.-files input) 0)]
                           (set! (.-value input) "")
                           (read-run state dispatch index nil #(.text file)))))))

(defn- bind-case-controls
  [card dispatch index]
  (let [change-view (fn [setting value]
                      (dispatch {:type :view/changed :card-index index :setting setting :value value}))]
    (on-value-change (get-element card "run-cases")
                     #(dispatch {:type :case/selected :card-index index :value %}))
    (on-value-change (get-element card "timing-view") #(change-view :timings (keyword %)))
    (on-value-change (get-element card "memory-view-mode") #(change-view :memory-view (keyword %)))
    (on-check-change (get-element card "show-warmups") #(change-view :show-warmups %))
    (on-check-change (get-element card "color-calls") #(change-view :color-calls %))
    (on-check-change (get-element card "log-scale") #(change-view :log-scale %))))

(defn- bind-downloads
  [card state dispatch index]
  (let [^js run-button  (get-element card "download-run")
        ^js case-button (get-element card "download-case")]
    (.addEventListener run-button "click"
                       (fn [_]
                         (when-let [text (get-in (get-card-state state index) [:snapshot :text])]
                           (save-file dispatch index (fn [] {:filename "run.transit" :text text})))))
    (.addEventListener case-button "click"
                       (fn [_]
                         (let [{:keys [snapshot case-evidence]} (get-card-state state index)]
                           (when case-evidence
                             (save-file dispatch index #(download/get-case-file (:run snapshot) case-evidence))))))))

(defn- prefix-card-ids
  [^js card prefix]
  (doseq [^js element (array-seq (.querySelectorAll card "[id]"))]
    (set! (.-id element) (str prefix (.-id element))))
  (doseq [^js label (array-seq (.querySelectorAll card "label[for]"))]
    (set! (.-htmlFor label) (str prefix (.-htmlFor label)))))

(defn- get-card-id
  [index]
  (str "run-" (inc index)))

(defn- ^js append-card
  [^js stack ^js template bind-card index]
  (let [^js card (.cloneNode (.. template -content -firstElementChild) true)
        id       (get-card-id index)]
    (set! (.-id card) id)
    (prefix-card-ids card (str id "-"))
    (.setAttribute card "aria-label" (str "Run card " (inc index)))
    (.setAttribute (get-element card "saved-run") "aria-describedby"
                   (.-id (get-element card "run-list-status")))
    (bind-card card index)
    (.append stack card)
    card))

(defn- render-dashboard
  [^js stack ^js template bind-card previous {:keys [workspace cards]}]
  (let [workspace-changed? (not (identical? (:workspace previous) workspace))]
    (into []
          (keep-indexed
           (fn [index data]
             (let [before (get-in previous [:cards index])]
               (when (or (not (identical? before data)) workspace-changed?)
                 (let [card (if before
                              (.querySelector stack (str "#" (get-card-id index)))
                              (append-card stack template bind-card index))]
                   (when (= :failed (render-card card before data workspace (or workspace-changed? (nil? before))))
                     index))))))
          cards)))

(defn init
  "Shows saved renderer benchmark runs in separate cards."
  []
  (let [^js stack    (.getElementById js/document "run-cards")
        ^js template (.getElementById js/document "run-card-template")
        state        (atom model/initial-model)]
    (letfn [(bind-card [card index]
              (bind-run-controls card state dispatch index)
              (bind-case-controls card dispatch index)
              (bind-downloads card state dispatch index))
            (dispatch [event]
              (let [before @state
                    after  (model/update-model before event)]
                (when-not (identical? before after)
                  (reset! state after)
                  (doseq [index (render-dashboard stack template bind-card before after)]
                    (dispatch {:type :chart/failed :card-index index})))
                @state))]
      (render-dashboard stack template bind-card nil @state)
      (read-workspace dispatch))))
