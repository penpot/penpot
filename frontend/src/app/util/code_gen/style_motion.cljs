;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.util.code-gen.style-motion
  "The css of the motions that the browser plays by itself: the ones of the pointer
  and the loops."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.helpers :as cfh]
   [app.common.types.shape.motion :as ctsm]
   [app.main.ui.shapes.text.styles :as sts]
   [app.util.code-gen.common :as cgc]
   [app.util.code-gen.motion :as cgm]
   [app.util.code-gen.style-css :as css]
   [cuerdas.core :as str]))

(defn- format-rule
  [selector properties]
  (dm/str selector " {\n"
          (str/join "\n" (map (fn [[k v]] (dm/str "  " (d/name k) ": " v ";")) properties))
          "\n}"))

(defn- indent
  [text]
  (->> (str/lines text)
       (map #(dm/str "  " %))
       (str/join "\n")))

(defn- token->variable
  [token-name]
  (dm/str "--" (str/replace token-name #"[^a-zA-Z0-9_-]+" "-")))

(defn- get-value
  "The value of an attribute, that can be changed with the variable of its token."
  [motion attr value]
  (if-let [token-name (dm/get-in motion [:tokens attr])]
    (dm/str "var(" (token->variable token-name) ", " value ")")
    value))

(defn- get-duration
  [motion]
  (get-value motion :duration (dm/str (:duration motion) "ms")))

(defn- get-easing
  [motion]
  (get-value motion :easing (ctsm/easing->css (:easing motion))))

(defn- get-delay
  [{:keys [motion index]}]
  (dm/str (ctsm/target-delay motion index) "ms"))

;; --- Hover and press

(def ^:private look-properties
  "The ones that the look can change, with the value that removes them."
  {:background "none"
   :border "none"
   :border-start-start-radius "0"
   :border-start-end-radius "0"
   :border-end-end-radius "0"
   :border-end-start-radius "0"
   :box-shadow "none"})

(defn- text-color
  [shape fills]
  (unchecked-get (sts/generate-text-styles shape {:fills fills}) "color"))

(defn- can-export-look?
  "The layers that are drawn with a svg have their paint inside of it, and the
  gradients of the texts need more than a color."
  [objects {:keys [target shape]}]
  (let [look (:look target)]
    (or (nil? look)
        (and (not (cgc/svg-markup? shape))
             (not (cgc/has-wrapper? objects shape))
             (if (cfh/text-shape? shape)
               (some? (-> look :fills first :fill-color))
               (not (cgc/svg-markup? (ctsm/apply-look shape look))))))))

(defn- get-look-properties
  [objects options {:keys [target shape] :as track}]
  (let [look (:look target)]
    (when (and (some? look)
               (can-export-look? objects track)
               (not (cfh/text-shape? shape)))
      (let [painted (ctsm/apply-look shape look)
            value   (fn [shape property]
                      (some-> (css/shape->css-property shape objects property options)
                              (css/format-css-value options)))]
        (into []
              (keep (fn [[property empty-value]]
                      (let [current (value shape property)
                            other   (value painted property)]
                        (when (not= current other)
                          [property (d/nilv other empty-value)]))))
              look-properties)))))

(defn- get-transition
  [{:keys [motion]} properties delay]
  (let [timing (dm/str (get-duration motion) " " (get-easing motion) " " delay)]
    [:transition (str/join ", " (map #(dm/str (d/name (first %)) " " timing) properties))]))

(defn- state-selector
  [objects {:keys [owner shape] :as track} state]
  (cond
    (= (:id owner) (:id shape))
    (dm/str (cgm/selector objects owner) state)

    (cgm/inside? objects track)
    (dm/str (cgm/selector objects owner) state " " (cgm/selector objects shape))

    :else
    (dm/str (cgm/selector objects shape) "." (cgm/state-class track))))

(defn- get-end
  [{:keys [target]}]
  (peek (ctsm/complete-steps (:steps target))))

(defn- get-start
  [{:keys [target]}]
  (first (ctsm/complete-steps (:steps target))))

(defn- text-look
  [objects {:keys [target shape] :as track}]
  (when (and (:look target)
             (cfh/text-shape? shape)
             (can-export-look? objects track))
    (text-color shape (-> target :look :fills))))

(defn- generate-states
  "The rules of a layer that moves with the pointer: how it is, and what changes
  with each one of its motions."
  [objects options [_ tracks]]
  (let [tracks  (sort-by #(if (= :press (-> % :motion :trigger)) 1 0) tracks)
        shape   (:shape (first tracks))
        base    (cgm/base-opacity objects shape)
        place   (cgm/selector objects shape)
        changed (cgm/changed-values (mapcat (juxt get-start get-end) tracks))
        ;; It can wait in a place that is not the one where it was drawn
        waiting (d/seek #(seq (cgm/changed-values [%])) (map get-start tracks))
        origin  (some #(cgm/get-origin (:motion %)) tracks)
        states  (mapv (fn [track]
                        {:track track
                         :color (text-look objects track)
                         :properties (into (cgm/values->properties base changed (get-end track))
                                           (get-look-properties objects options track))})
                      tracks)
        ;; What any of them changes comes back too
        all     (->> (mapcat :properties states)
                     (map #(vector (first %)))
                     (distinct))

        make-rules
        (fn [state {:keys [track color properties]}]
          (let [selector (state-selector objects track state)
                delay    (get-delay track)]
            (cond-> []
              (seq properties)
              (conj (format-rule selector
                                 (conj properties (get-transition track properties delay))))
              (some? color)
              (conj (format-rule (dm/str selector " .text-node")
                                 [[:color color]
                                  (get-transition track [[:color]] delay)])))))

        get-rules
        (fn [trigger inside? state]
          (->> states
               (filter #(and (= trigger (-> % :track :motion :trigger))
                             (= inside? (cgm/inside? objects (:track %)))))
               (mapcat #(make-rules state %))))

        hovers (get-rules :hover true ":hover")]
    (concat
     (when (seq all)
       [(format-rule place
                     (cond-> []
                       (some? waiting) (into (cgm/values->properties base changed waiting))
                       (some? origin)  (conj [:transform-origin origin])
                       :always         (conj (get-transition (first tracks) all "0ms"))))])
     (when (some :color states)
       [(format-rule (dm/str place " .text-node")
                     [(get-transition (first tracks) [[:color]] "0ms")])])
     ;; A touch screen would leave it as if the finger was still there
     (when (seq hovers)
       [(dm/str "@media (hover: hover) {\n"
                (indent (str/join "\n\n" hovers))
                "\n}")])
     (get-rules :hover true ":focus-visible")
     (get-rules :hover false nil)
     (get-rules :press true ":active")
     (get-rules :press false nil))))

;; --- Loops

(defn- keyframes-name
  [{:keys [motion index]}]
  (dm/str "motion-" (subs (dm/str (:id motion)) 24 36) "-" index))

(defn- generate-loops
  [objects [_ tracks]]
  (let [shape  (:shape (first tracks))
        base   (cgm/base-opacity objects shape)
        origin (some #(cgm/get-origin (:motion %)) tracks)]
    (conj
     (mapv (fn [{:keys [target] :as track}]
             (let [steps   (ctsm/complete-steps (:steps target))
                   changed (cgm/changed-values steps)]
               (dm/str "@keyframes " (keyframes-name track) " {\n"
                       (->> steps
                            (map (fn [{:keys [at] :as step}]
                                   (indent (format-rule (dm/str (* 100 at) "%")
                                                        (cgm/values->properties base changed step)))))
                            (str/join "\n"))
                       "\n}")))
           tracks)
     (format-rule (cgm/selector objects shape)
                  (cond-> []
                    (some? origin)
                    (conj [:transform-origin origin])

                    :always
                    (conj [:animation
                           (->> tracks
                                (map (fn [{:keys [motion] :as track}]
                                       (dm/str (get-duration motion) " "
                                               (get-easing motion) " "
                                               (get-delay track) " "
                                               "infinite "
                                               (d/name (get motion :direction :normal)) " "
                                               "backwards "
                                               (keyframes-name track))))
                                (str/join ", "))]))))))

;; --- All

(defn- get-note
  "What is not here, and where it is."
  [objects {:keys [owner target shape moves?] :as track}]
  (let [kind (cgm/script-kind objects track)
        what (cond
               (= kind :marquee)     "marquee"
               (some? (:split target)) "split text"
               (= kind :appear)      "moves when it appears"
               (= kind :scroll)      "moves with the scroll"
               (= kind :state)       (dm/str "moved by " (:name owner)))]
    (cond
      (not moves?)
      (dm/str (:name shape) ": moved by " (:name owner) ", but it's not in this code")

      (some? kind)
      (dm/str (:name shape) ": " what ", see the JS tab")

      (and (cgm/state? track) (not (can-export-look? objects track)))
      (dm/str (:name shape) ": its other look can't be written in CSS"))))

(defn generate-style
  "The rules of all the motions, or nil if there is none."
  [objects shapes options]
  (let [tracks (cgm/get-tracks objects shapes)
        states (->> tracks
                    (filter cgm/state?)
                    (group-by #(-> % :shape :id)))
        loops  (->> tracks
                    (filter cgm/css-loop?)
                    (group-by #(-> % :shape :id)))
        notes  (->> tracks
                    (keep #(get-note objects %))
                    (distinct)
                    ;; A name could close the comment
                    (map #(dm/str "/* " (str/replace % "*/" "") " */")))
        moved  (->> (concat states loops)
                    (map (fn [[_ tracks]] (cgm/selector objects (:shape (first tracks)))))
                    (distinct))]
    (when (seq tracks)
      (str/join "\n\n"
                (concat
                 ["/* Motions */"]
                 (when (seq notes) [(str/join "\n" notes)])
                 (mapcat #(generate-states objects options %) states)
                 (mapcat #(generate-loops objects %) loops)
                 (when (seq moved)
                   [(dm/str "@media (prefers-reduced-motion: reduce) {\n"
                            (indent (format-rule (str/join ",\n" (mapcat #(vector % (dm/str % " .text-node")) moved))
                                                 [[:animation "none !important"]
                                                  [:transition "none !important"]]))
                            "\n}")]))))))
