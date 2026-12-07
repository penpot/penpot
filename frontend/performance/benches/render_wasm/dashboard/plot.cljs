;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.dashboard.plot
  (:require
   ["@observablehq/plot" :as plot]
   [benches.render-wasm.dashboard.measurements :as measurements]
   [benches.render-wasm.result :as result]
   [clojure.string :as str]))

(defn- get-command-name
  [command]
  (str/replace-first (result/case-name command) #"^benches\.render-wasm\.runtime\." ""))

(defn- get-command-prefix
  [{[_ command] :id}]
  (when command (str (get-command-name command) " | ")))

(defn- get-row-name
  [{[_ command metric] :id :keys [definition]}]
  (if command (result/case-name metric) (:description definition)))

(defn- get-phase-name
  [phase]
  (str/capitalize (name phase)))

(defn- format-count
  [n noun]
  (str n " " noun (when (not= n 1) "s")))

(defn- format-reading
  [value]
  (str (js/Number (.toPrecision value 6))))

(defn- get-row-label
  [{[phase command] :id :keys [definition readings missing] :as row}]
  (let [setup?  (= phase :preparation)
        owners  (count (into #{} (keep (if setup? :preparation-id :attempt-id)) readings))
        calls   (when command (count (into #{} (map (juxt :attempt-id :preparation-id :call)) readings)))
        invalid (count (filter #(= :invalid (:status %)) readings))
        reading (first readings)
        n       (count readings)]
    (str (get-row-name row)
         "\n"
         (str/join " · "
                   (cond-> [(format-count owners (if setup? "preparation" "attempt"))]
                     (some? calls) (conj (format-count calls "call"))
                     (and (= n 1) (zero? invalid))
                     (conj (str (format-reading (:value reading))
                                " " (name (:unit definition))))
                     (or (not= n 1) (pos? invalid)) (conj (format-count n "reading"))
                     (pos? invalid) (conj (str invalid " invalid"))
                     (pos? missing) (conj (str missing " missing")))))))

(defn- get-command-entries
  [rows]
  (mapcat (fn [[{[_ command] :id} :as rows]]
            (let [quantities (map #(assoc % :kind :quantity :label (get-row-label %)) rows)]
              (if command
                (cons {:kind :command :label (get-command-name command)} quantities)
                quantities)))
          (partition-by (comp second :id) rows)))

(defn- get-entries
  [rows show-empty-phases]
  (let [by-phase (group-by (comp first :id) rows)
        phases   (if show-empty-phases
                   measurements/phases
                   (filter by-phase measurements/phases))]
    (into []
          (map-indexed (fn [row entry] (assoc entry :row row)))
          (mapcat (fn [phase]
                    (let [rows  (get by-phase phase)
                          label (str (get-phase-name phase)
                                     (when (empty? rows) " (no readings in this view)"))]
                      (cons {:kind :phase :label label} (get-command-entries rows))))
                  phases))))

(def ^:private label-width 375)

(defn- get-label-mark
  [entries kind indent]
  (let [labels (into-array (keep (fn [{:keys [row label] :as entry}]
                                   (when (= kind (:kind entry))
                                     #js {:row row :label label}))
                                 entries))]
    (plot/text labels
               #js {:y "row" :text "label"
                    :frameAnchor "left" :textAnchor "start" :dx (- indent label-width)
                    :fontWeight (if (= :quantity kind) "normal" "600")
                    :lineWidth (/ (- label-width indent 10) 13) :textOverflow "ellipsis"})))

(defn- get-location
  [{:keys [attempt-id preparation-id call reading length status warmup?]}]
  (str (if (some? attempt-id)
         (str "Attempt ID " attempt-id)
         (str "Preparation " preparation-id))
       (when call (str " · call " call " · reading " reading " of " length))
       (case status
         :warmup " · warmup"
         :failed (if warmup? " · failed warmup" " · failed")
         "")))

(defn- get-jittered-y
  "Returns a reproducible position within a row for a saved reading."
  [row id {:keys [attempt-id preparation-id call reading]}]
  (let [fraction (/ (bit-and 0xffff (hash [id attempt-id preparation-id call reading])) 65535)]
    (+ row (* 0.64 (- fraction 0.5)))))

(defn- get-tips
  [points entries unit]
  (mapv (fn [[[row value y] readings]]
          (let [{[phase] :id :keys [definition] :as entry} (get entries row)
                remaining (max 0 (- (count readings) 3))]
            {:y y
             :value value
             :title (str (get-phase-name phase) " · " (get-command-prefix entry)
                         (get-row-name entry) "\n"
                         (format-reading value) " " (name unit) "\n"
                         (str/join "\n" (map get-location (take 3 readings)))
                         (when (pos? remaining)
                           (str "\n" remaining " more at this value. Download the case for the full readings."))
                         (when-let [description (:description definition)]
                           (str "\n" description)))}))
        (group-by (juxt :row :value :y) points)))

(defn- get-dot-mark
  [points fill]
  (plot/dot (clj->js points)
            #js {:x "value" :y "y" :symbol "status" :fill fill :fillOpacity 0.42 :r 3.5}))

(defn- get-log-ticks
  [maximum]
  (let [decade  (js/Math.floor (js/Math.log10 maximum))
        step    (max 1 (js/Math.ceil (/ decade 5)))
        factors (if (< decade 4) [1 3] [1])]
    (into [0]
          (for [exponent (range 0 (inc decade) step)
                factor factors
                :let [tick (* factor (js/Math.pow 10 exponent))]
                :when (<= tick maximum)]
            tick))))

(defn- with-call-legend
  [chart color call-count visible?]
  (if (zero? call-count)
    chart
    (let [figure (.createElement js/document "figure")
          legend (.createElement js/document "div")]
      (.append legend (plot/legend #js {:color color}))
      (when (> call-count 10)
        (let [note (.createElement js/document "small")]
          (set! (.-textContent note) "Call colors repeat after 10.")
          (.append legend note)))
      (when-not visible?
        (set! (.. legend -style -visibility) "hidden")
        (.setAttribute legend "aria-hidden" "true"))
      (.append figure legend chart)
      figure)))

(defn- get-plot
  [unit rows {:keys [color-calls log-scale show-empty-phases]
              :or {show-empty-phases true}}]
  (let [entries   (get-entries rows show-empty-phases)
        points    (vec (for [{:keys [id row readings]} entries
                             reading readings
                             :when (not= :invalid (:status reading))]
                         (assoc reading :row row :y (get-jittered-y row id reading))))
        calls     (filterv :call points)
        positions (sort (into #{} (map :call) calls))
        color     #js {:type "ordinal" :scheme "tableau10" :label "Recorded call"
                       :domain (into-array positions) :tickFormat #(str "Call " %)}
        setup     (filterv (complement :call) points)
        rules     (keep #(when (= :phase (:kind %)) (:row %)) entries)
        faint     "#53657b"
        maximum   (reduce (fn [largest point] (max largest (:value point))) 0 points)
        x         (cond-> {:type (if log-scale "symlog" "linear")
                           :label (if (= :ms unit) "Duration (ms)" (name unit))
                           :zero true :grid true :inset 5}
                    (zero? maximum) (assoc :domain [0 1])
                    (and log-scale (>= maximum 1)) (assoc :ticks (get-log-ticks maximum) :tickFormat "~s"))
        chart     (plot/plot
                   #js {:ariaLabel (str "Benchmark readings in " (name unit))
                        :width 1000 :height (+ 70 (* 40 (count entries))) :marginLeft label-width :marginRight 22
                        :style "font: 13px system-ui, sans-serif;"
                        :x (clj->js x)
                        :y #js {:type "linear" :axis nil
                                :domain #js [(- (count entries) 0.5) -0.5]}
                        :color color
                        :symbol #js {:domain #js ["completed" "warmup" "failed"]
                                     :range #js ["circle" "triangle" "cross"]}
                        :marks #js [(plot/ruleY (into-array rules) #js {:stroke "#d8dfe8"})
                                    (get-label-mark entries :phase 10)
                                    (get-label-mark entries :command 26)
                                    (get-label-mark entries :quantity 44)
                                    (get-dot-mark setup faint)
                                    (get-dot-mark calls (if color-calls "call" faint))
                                    (plot/tip (clj->js (get-tips points entries unit))
                                              (plot/pointer
                                               #js {:x "value" :y "y" :title "title" :lineWidth 38}))]})]
    (with-call-legend chart color (count positions) color-calls)))

(defn render
  "Shows pooled strip plots that share a scale within each saved unit."
  [^js container rows options]
  (.replaceChildren container)
  (if (empty? rows)
    (set! (.-textContent container) "This view has no measurements.")
    (doseq [[unit rows] (group-by #(get-in % [:definition :unit]) rows)]
      (if unit
        (.append container (get-plot unit rows options))
        (doseq [row rows]
          (let [notice (.createElement js/document "p")]
            (set! (.-textContent notice) (str (get-command-prefix row) (get-row-label row) " · unknown or invalid quantity definition"))
            (.append container notice)))))))
