;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.dashboard.plot
  (:require
   ["@observablehq/plot" :as plot]
   [benches.render-wasm.dashboard.format :as format]
   [benches.render-wasm.report.evidence :as evidence]
   [benches.render-wasm.result :as result]
   [clojure.string :as str]))

(defn- get-command-name
  [command]
  (str/replace-first (result/case-name command) #"^benches\.render-wasm\.runtime\." ""))

(defn- get-row-group
  [{[_ command] :id :keys [checkpoint]}]
  (if command
    {:id command :label (get-command-name command)}
    (when-let [[_ tag] checkpoint]
      {:id checkpoint :label (result/case-name tag)})))

(defn- get-group-prefix
  [row]
  (when-let [label (:label (get-row-group row))]
    (str label " | ")))

(defn- get-row-name
  [{[_ command metric] :id :keys [definition name]}]
  (or name (if command (result/case-name metric) (:description definition))))

(defn- get-phase-name
  [phase]
  (str/capitalize (name phase)))

(defn- format-count
  [n noun]
  (str n " " noun (when (not= n 1) "s")))

(defn- get-row-label
  [{[phase command] :id :keys [definition readings missing] :or {missing 0} :as row}]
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
                     (conj (format/format-reading (:value reading) (:unit definition)))
                     (or (not= n 1) (pos? invalid)) (conj (format-count n "reading"))
                     (pos? invalid) (conj (str invalid " invalid"))
                     (pos? missing) (conj (str missing " missing")))))))

(defn- get-group-entries
  [rows]
  (mapcat (fn [[row :as rows]]
            (let [quantities (map #(assoc % :kind :quantity :label (get-row-label %)) rows)]
              (if-let [label (:label (get-row-group row))]
                (cons {:kind :group :label label} quantities)
                quantities)))
          (partition-by get-row-group rows)))

(defn- get-entries
  [rows show-empty-phases]
  (let [by-phase (group-by (comp first :id) rows)
        phases   (if show-empty-phases
                   evidence/phase-order
                   (filter by-phase evidence/phase-order))]
    (into []
          (map-indexed (fn [row entry] (assoc entry :row row)))
          (mapcat (fn [phase]
                    (let [rows  (get by-phase phase)
                          label (str (get-phase-name phase)
                                     (when (empty? rows) " (no readings in this view)"))]
                      (cons {:kind :phase :label label} (get-group-entries rows))))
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
  [{:keys [attempt-id preparation-id call reading length status warmup? linear-memory-bytes]}]
  (str (if (some? attempt-id)
         (str "Attempt ID " attempt-id)
         (str "Preparation " preparation-id))
       (cond
         call (str " · call " call " · reading " reading " of " length)
         (some? linear-memory-bytes) (str " · snapshot " reading " · linear capacity "
                                          (format/format-bytes linear-memory-bytes :exact)))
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
             :title (str (get-phase-name phase) " · " (get-group-prefix entry)
                         (get-row-name entry) "\n"
                         (format/format-reading value unit :exact) "\n"
                         (str/join "\n" (map get-location (take 3 readings)))
                         (when (pos? remaining)
                           (str "\n" remaining " more at this value. Download the case for the full readings."))
                         (when-let [description (:description definition)]
                           (str "\n" description)))}))
        (group-by (juxt :row :value :y) points)))

(def ^:private status-symbols
  #js {:domain #js ["completed" "warmup" "failed"]
       :range #js ["circle" "triangle" "cross"]})

(defn- get-dot-mark
  [points fill]
  (plot/dot (clj->js points)
            #js {:x "value" :y "y" :symbol "status" :fill fill :fillOpacity 0.42 :r 3.5}))

(defn- get-log-ticks
  [maximum base]
  (let [binary? (= base 2)
        order   (js/Math.floor (if binary? (js/Math.log2 maximum) (js/Math.log10 maximum)))
        step    (max 1 (js/Math.ceil (/ order 5)))
        factors (if (and (not binary?) (< order 4)) [1 3] [1])]
    (into [0]
          (for [exponent (range 0 (inc order) step)
                factor factors
                :let [tick (* factor (js/Math.pow base exponent))]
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

(defn- get-byte-axis
  [label maximum log-scale]
  (if log-scale
    {:label label
     :ticks (get-log-ticks (max 1 maximum) 2)
     :tickFormat #(format/format-bytes %)}
    (let [{:keys [divisor] :as unit} (format/get-byte-unit maximum)]
      (cond-> {:label (str label " (" (:label unit) ")")
               :transform #(/ % divisor)}
        (= divisor 1) (assoc :ticks (min 10 (max 1 (js/Math.floor maximum))))))))

(defn- get-numeric-axis
  [maximum log-scale]
  (cond-> {:type (if log-scale "symlog" "linear")
           :zero true :grid true :inset 5}
    (zero? maximum) (assoc :domain [0 1])))

(defn- get-x-axis
  [unit maximum log-scale]
  (merge
   (get-numeric-axis maximum log-scale)
   (if (= :bytes unit)
     (get-byte-axis "Size" maximum log-scale)
     (cond-> {:label (if (= :ms unit) "Duration (ms)" (name unit))}
       (and log-scale (>= maximum 1))
       (assoc :ticks (get-log-ticks maximum 10) :tickFormat "~s")))))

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
        x         (get-x-axis unit maximum log-scale)
        chart     (plot/plot
                   #js {:ariaLabel (str "Benchmark readings in " (name unit))
                        :width 1000 :height (+ 70 (* 40 (count entries))) :marginLeft label-width :marginRight 22
                        :style "font: 13px system-ui, sans-serif;"
                        :x (clj->js x)
                        :y #js {:type "linear" :axis nil
                                :domain #js [(- (count entries) 0.5) -0.5]}
                        :color color
                        :symbol status-symbols
                        :marks #js [(plot/ruleY (into-array rules) #js {:stroke "#d8dfe8"})
                                    (get-label-mark entries :phase 10)
                                    (get-label-mark entries :group 26)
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
            (set! (.-textContent notice) (str (get-group-prefix row) (get-row-label row) " · unknown or invalid quantity definition"))
            (.append container notice)))))))


(def ^:private phase-colors
  {:preparation "#7956ad"
   :main "#354bc5"
   :reset "#077b75"})

(defn- get-trace-points
  [traces]
  (into []
        (comp cat
              (keep-indexed (fn [index point]
                              (when point
                                (assoc point :position index)))))
        (interpose [nil] traces)))

(defn- get-trace-links
  [points]
  (into []
        (keep (fn [[before after]]
                (when (and (= (:renderer before) (:renderer after))
                           (= (inc (:ordinal before)) (:ordinal after))
                           (not= :invalid (:status before))
                           (not= :invalid (:status after)))
                  {:start (:position before)
                   :end (:position after)
                   :before (:value before)
                   :after (:value after)})))
        (partition 2 1 points)))

(defn- get-phase-bands
  [points]
  (mapv (fn [points]
          {:start (- (:position (first points)) 0.5)
           :end (+ (:position (last points)) 0.5)
           :phase (:phase (first points))})
        (partition-by (juxt :renderer :attempt-id :phase) points)))

(defn- get-trace-headings
  [points]
  (vec
   (for [trace (partition-by :renderer points)
         [index readings] (map-indexed vector (partition-by :attempt-id trace))]
     (let [{:keys [renderer position attempt-id]} (first readings)]
       {:position (/ (+ position (:position (last readings))) 2)
        :label (if (zero? index)
                 (str "Renderer " renderer)
                 (str "Attempt ID " attempt-id))}))))

(defn- get-trace-title
  [{:keys [phase source tag value status invalid-reason] :as point}]
  (str (get-phase-name phase) " · " (result/case-name tag) " · "
       (if (= :automatic source) "automatic" "case checkpoint") "
"
       (get-location point) "
"
       (if (= :invalid status)
         (str "Invalid snapshot: " (name invalid-reason))
         (format/format-bytes value :exact))))

(defn render-memory-trace
  "Plots a case's allocator snapshots in order within each renderer."
  [^js container traces {:keys [log-scale]}]
  (let [points  (mapv #(assoc % :title (get-trace-title %)) (get-trace-points traces))
        valid   (filterv #(not= :invalid (:status %)) points)
        invalid (filterv #(= :invalid (:status %)) points)
        largest (reduce (fn [maximum point] (max maximum (:value point))) 0 valid)
        y-axis  (merge (get-numeric-axis largest log-scale)
                       (get-byte-axis "Allocator in use" largest log-scale))
        right   (:position (peek points))
        labels  (into {} (map (juxt :position (comp result/case-name :tag))) points)
        chart   (plot/plot
                 #js {:ariaLabel "Renderer memory trace"
                      :width (max 740 (+ 110 (* 56 (inc right))))
                      :height 348 :marginTop 37 :marginLeft 82 :marginRight 28 :marginBottom 95
                      :style "font: 13px system-ui, sans-serif; max-width: none;"
                      :x #js {:type "linear"
                              :domain #js [-0.5 (+ right 0.5)]
                              :ticks (into-array (map :position points))
                              :tickFormat #(get labels %)
                              :tickRotate -32 :label "Checkpoint order"}
                      :y (clj->js y-axis)
                      :color #js {:domain (clj->js evidence/phase-order)
                                  :range (into-array (map phase-colors evidence/phase-order))
                                  :legend true :tickFormat get-phase-name}
                      :symbol status-symbols
                      :marks #js [(plot/rectX (clj->js (get-phase-bands points))
                                              #js {:x1 "start" :x2 "end" :fill "phase" :fillOpacity 0.1})
                                  (plot/text (clj->js (get-trace-headings points))
                                             #js {:x "position" :text "label"
                                                  :frameAnchor "top" :dy -11 :fontWeight 650})
                                  (plot/link (clj->js (get-trace-links points))
                                             #js {:x1 "start" :x2 "end" :y1 "before" :y2 "after"
                                                  :stroke "#53657b" :strokeWidth 1.8})
                                  (plot/dot (clj->js valid)
                                            #js {:x "position" :y "value" :title "title"
                                                 :fill "phase" :symbol "status" :r 4.5 :stroke "white"})
                                  (plot/text (clj->js invalid)
                                             #js {:x "position" :text (constantly "×") :title "title"
                                                  :frameAnchor "bottom" :dy -6 :fill "#983740"})]})]
    (.replaceChildren container chart)))
