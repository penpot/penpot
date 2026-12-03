;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.main.ui.workspace.sidebar.options.menus.text-cjk-controls
  "Controls the CJK language panels share: writing mode, readings (ruby),
  emphasis marks and annotation positions. The panels of each language
  are in `text-language-layout`."
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.types.text.cjk-layout :as cjk]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.controls.input :refer [input*]]
   [app.main.ui.ds.controls.numeric-input :refer [numeric-input*]]
   [app.main.ui.ds.controls.radio-buttons :refer [radio-buttons*]]
   [app.main.ui.ds.controls.select :refer [select*]]
   [app.main.ui.ds.foundations.assets.icon :as i :refer [icon*]]
   [app.main.ui.ds.tooltip :refer [tooltip*]]
   [app.main.ui.workspace.sidebar.options.common :refer [radio-selected]]
   [app.util.dom :as dom]
   [app.util.i18n :refer [tr]]
   [rumext.v2 :as mf]))

(def ^:private mixed-span-values
  #{:mixed :multiple "mixed" "multiple"})

(defn mixed-span-value?
  [value]
  (contains? mixed-span-values value))

(defn- span-input-value
  [value]
  (if (mixed-span-value? value)
    "mixed"
    (radio-selected value)))

(defn span-select-value
  [value default]
  (if (mixed-span-value? value)
    "mixed"
    (radio-selected value default)))

(defn with-mixed-span-option
  [options value]
  (cond-> options
    (mixed-span-value? value)
    (conj {:id       "mixed"
           :label    (tr "settings.multiple")
           :disabled true
           :dimmed   true})))

(defn vertical-writing?
  "True when the option `values` are of vertical text. The panels only
  show under a CJK language, so the writing mode alone decides."
  [values]
  (= "vertical-rl" (:writing-mode values)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Generic controls
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(mf/defc option-row*
  "Row of a language panel: a `label` and the control in `children`. A
  `switch` row puts its control at the end."
  [{:keys [label switch children]}]
  [:div {:class (stl/css-case :option-row true
                              :switch-row switch)}
   [:span {:class (stl/css :option-label)} label]
   children])

(mf/defc attr-radio-options*
  "Radio group bound to one text attribute."
  [{:keys [values on-change on-blur attr default-value name options]}]
  (let [selected (radio-selected (get values attr) default-value)
        group-id (mf/use-id)
        options (mf/with-memo [options group-id]
                  (mapv #(update % :id (fn [id] (str group-id "-" id))) options))
        name (str group-id "-" name)
        handle-change
        (mf/use-fn
         (mf/deps attr on-change on-blur)
         (fn [value]
           (on-change {attr value})
           (when (some? on-blur) (on-blur))))]
    [:div {:class (stl/css :radio-options)}
     [:> radio-buttons* {:selected  selected
                         :on-change handle-change
                         :name      name
                         :options   options}]]))

(mf/defc span-select-option*
  "Select bound to one span attribute, with a disabled entry for mixed values."
  [{:keys [values on-change on-blur attr default-value label options]}]
  (let [value    (get values attr)
        selected (span-select-value value default-value)
        options  (with-mixed-span-option options value)
        handle-change
        (mf/use-fn
         (mf/deps attr on-change on-blur)
         (fn [value]
           (on-change {attr value})
           (when (some? on-blur) (on-blur))))]
    [:> option-row* {:label label}
     [:> select* {:default-selected selected
                  :aria-label       label
                  :options          options
                  :on-change        handle-change}]]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Writing mode
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn writing-mode-options
  [translate]
  [{:value "horizontal-tb"
    :id    "horizontal-tb-writing-mode"
    :label (translate "workspace.options.text-options.writing-mode-horizontal")
    :icon  i/writing-mode-horizontal}
   {:value "vertical-rl"
    :id    "vertical-rl-writing-mode"
    :label (translate "workspace.options.text-options.writing-mode-vertical")
    :icon  i/writing-mode-vertical}])

(defn text-orientation-options
  [translate]
  [{:value "mixed"
    :id    "mixed-text-orientation"
    :label (translate "workspace.options.text-options.text-orientation-mixed")
    :icon  i/text-orientation-mixed}
   {:value "upright"
    :id    "upright-text-orientation"
    :label (translate "workspace.options.text-options.text-orientation-upright")
    :icon  i/text-orientation-upright}])

(mf/defc writing-mode-controls*
  "Writing mode row, with the orientation for vertical text. `children` add
  the radio groups of a language to the row."
  [{:keys [values on-change on-blur children]}]
  (let [props   (mf/props {:values values :on-change on-change :on-blur on-blur})
        options (mf/with-memo []
                  {:writing-mode     (writing-mode-options tr)
                   :text-orientation (text-orientation-options tr)})]
    [:div {:class (stl/css :icon-options)}
     [:> attr-radio-options* (mf/spread-props props
                                              {:attr :writing-mode
                                               :default-value (cjk/enum-default :writing-mode)
                                               :name "writing-mode-options"
                                               :options (:writing-mode options)})]
     ;; An unset orientation reads as nil, or "" in the v2 editor; both
     ;; select "mixed".
     (when (vertical-writing? values)
       [:> attr-radio-options* (mf/spread-props props
                                                {:attr :text-orientation
                                                 :default-value (cjk/enum-default :text-orientation)
                                                 :name "text-orientation-options"
                                                 :options (:text-orientation options)})])
     children]))

(defn cjk-values?
  "True when the text option `values` are of texts with a CJK language;
  mixed languages count as CJK."
  [values]
  (let [language (:text-language values)]
    (or (= :multiple language)
        (some? (cjk/language-family language)))))

(mf/defc distribute-toggle*
  "Distributed alignment (均等割り付け, 分散对齐, 배분 정렬): spreads the
  characters of every line over the box. Turning it off aligns the text to
  the start."
  {::mf/private true}
  [{:keys [values on-change on-blur]}]
  (let [distributed? (= "distribute" (radio-selected (:text-align values)))
        title        (tr "workspace.options.text-options.text-align-distribute")
        tooltip-id   (mf/use-id)

        handle-click
        (mf/use-fn
         (mf/deps distributed? on-change on-blur)
         (fn [_event]
           (on-change {:text-align (if distributed? "left" "distribute")})
           (when (some? on-blur) (on-blur))))]

    [:> tooltip* {:id tooltip-id
                  :placement "top-left"
                  :content #(mf/html
                             [:div {:class (stl/css :distribute-tooltip)}
                              [:span {:class (stl/css :distribute-tooltip-title)} title]
                              [:span (tr "workspace.options.text-options.text-align-distribute-hint")]])}
     [:button {:type "button"
               :class (stl/css-case :distribute-toggle true
                                    :distribute-toggle-active distributed?)
               :aria-pressed distributed?
               :aria-label title
               :aria-describedby tooltip-id
               :data-testid "text-align-distribute"
               :on-click handle-click}
      [:> icon* {:icon-id i/distribute-horizontally
                 :size "m"
                 :aria-hidden true}]]]))

(mf/defc writing-mode-row*
  "Text section row for texts with a CJK language: the writing mode, the
  orientation for vertical text, the radio groups in `children`, and
  Distribute at the end."
  [{:keys [values on-change on-blur children]}]
  [:div {:class (stl/css :writing-mode-row)}
   [:> writing-mode-controls* {:values values :on-change on-change :on-blur on-blur}
    children]
   [:> distribute-toggle* {:values values :on-change on-change :on-blur on-blur}]])

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Positions
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;
;; Annotation positions store both axes (over or under the line, right or
;; left of the column), but only one applies to a writing mode: above/below
;; in horizontal text, right/left in vertical text. The controls show the
;; one that applies and keep the stored other.

(defn- position-sides
  "Block (`\"over\"`/`\"under\"`) and inline (`\"right\"`/`\"left\"`) side
  of a position `value`, nil for the ones it leaves to the renderer."
  [attr value]
  (case attr
    :ruby-side
    [value nil]

    :text-emphasis-position
    (when (and (string? value) (not= "auto" value))
      (let [[block inline] (.split value "-")] [block inline]))

    :text-underline-position
    (case value
      "under"       ["under" nil]
      "left"        [nil "left"]
      "right"       [nil "right"]
      "under-left"  ["under" "left"]
      "under-right" ["under" "right"]
      nil)))

(defn- position-of-sides
  [attr [block inline]]
  (case attr
    :ruby-side               block
    :text-emphasis-position  (if (some? block) (str block "-" inline) "auto")
    :text-underline-position (cond
                               (and block inline) (str block "-" inline)
                               (or block inline)  (or block inline)
                               :else              "auto")))

(defn ruby-side-options
  "Sides of a reading in text of `writing-mode`. Ruby takes the block side
  in both writing modes: over the line in horizontal text is right of the
  column in vertical text. Each choice names the side of the writing mode,
  or both sides when `writing-mode` mixes them."
  [translate writing-mode]
  (cond
    (= "vertical-rl" writing-mode)
    [{:id "over" :label (translate "workspace.options.text-options.ruby-side-right")}
     {:id "under" :label (translate "workspace.options.text-options.ruby-side-left")}]

    (mixed-span-value? writing-mode)
    [{:id "over" :label (translate "workspace.options.text-options.ruby-side-over")}
     {:id "under" :label (translate "workspace.options.text-options.ruby-side-under")}]

    :else
    [{:id "over" :label (translate "workspace.options.text-options.ruby-side-above")}
     {:id "under" :label (translate "workspace.options.text-options.ruby-side-below")}]))

(defn position-options
  "Choices of the position `attr` for the writing mode."
  [attr vertical]
  (let [auto   {:id "auto" :label (tr "workspace.options.text-options.position-auto")}
        over   {:id "over" :label (tr "workspace.options.text-options.position-over")}
        under  {:id "under" :label (tr "workspace.options.text-options.position-under")}
        right  {:id "right" :label (tr "workspace.options.text-options.position-right")}
        left   {:id "left" :label (tr "workspace.options.text-options.position-left")}]
    (case attr
      :ruby-side               (ruby-side-options tr (if ^boolean vertical "vertical-rl" "horizontal-tb"))
      :text-emphasis-position  (if ^boolean vertical [auto right left] [auto over under])
      :text-underline-position (if ^boolean vertical [auto right left] [auto under]))))

(defn position-choice
  "Choice of `position-options` a stored position `value` shows."
  [attr vertical value]
  (if (mixed-span-value? value)
    value
    (let [[block inline] (position-sides attr value)]
      (cond
        (= :ruby-side attr)  (or block (cjk/enum-default :ruby-side))
        ^boolean vertical    (or inline "auto")
        :else                (or block "auto")))))

(defn position-value
  "Stored position for picking `choice` over the stored `value`: the side of
  the other writing mode stays as it was."
  [attr vertical value choice]
  (cond
    (= :ruby-side attr)
    choice

    ;; Emphasis is auto as a whole, or sets both sides.
    (= :text-emphasis-position attr)
    (if (= "auto" choice)
      "auto"
      (let [[block inline] (when-not (mixed-span-value? value) (position-sides attr value))]
        (position-of-sides attr (if ^boolean vertical
                                  [(or block "over") choice]
                                  [choice (or inline "right")]))))

    :else
    (let [[block inline] (when-not (mixed-span-value? value) (position-sides attr value))
          choice         (when (not= "auto" choice) choice)]
      (position-of-sides attr (if ^boolean vertical [block choice] [choice inline])))))

(mf/defc position-select-option*
  "Select of the position `attr` with the sides of the writing mode only."
  [{:keys [values on-change on-blur attr vertical label]}]
  (let [value    (get values attr)
        selected (span-select-value (position-choice attr vertical value) "auto")
        options  (mf/with-memo [attr vertical value]
                   (with-mixed-span-option (position-options attr vertical) value))
        handle-change
        (mf/use-fn
         (mf/deps attr vertical value on-change on-blur)
         (fn [choice]
           (on-change {attr (position-value attr vertical value choice)})
           (when (some? on-blur) (on-blur))))]
    [:> option-row* {:label label}
     [:> select* {:default-selected selected
                  :aria-label       label
                  :options          options
                  :on-change        handle-change}]]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Emphasis marks and annotation clearance
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn text-emphasis-options
  ([]
   (text-emphasis-options tr))
  ([translate]
   [{:id "none"
     :label (translate "workspace.options.text-options.text-emphasis-none")}
    {:id "filled-dot"
     :label (translate "workspace.options.text-options.text-emphasis-filled-dot")}
    {:id "open-dot"
     :label (translate "workspace.options.text-options.text-emphasis-open-dot")}
    {:id "filled-circle"
     :label (translate "workspace.options.text-options.text-emphasis-filled-circle")}
    {:id "open-circle"
     :label (translate "workspace.options.text-options.text-emphasis-open-circle")}
    {:id "filled-sesame"
     :label (translate "workspace.options.text-options.text-emphasis-filled-sesame")}
    {:id "open-sesame"
     :label (translate "workspace.options.text-options.text-emphasis-open-sesame")}]))

(defn annotation-clearance-options
  ([]
   (annotation-clearance-options tr))
  ([translate]
   [{:id "none"
     :label (translate "workspace.options.text-options.annotation-clearance-none")}
    {:id "auto"
     :label (translate "workspace.options.text-options.annotation-clearance-auto")}]))

(mf/defc text-emphasis-option*
  "Emphasis mark (圏点, 着重号) of the spans."
  [{:keys [values on-change on-blur]}]
  (let [options (mf/with-memo [] (text-emphasis-options))]
    [:> span-select-option* {:values        values
                             :on-change     on-change
                             :on-blur       on-blur
                             :attr          :text-emphasis
                             :default-value (cjk/enum-default :text-emphasis)
                             :label         (tr "workspace.options.text-options.text-emphasis")
                             :options       options}]))

(mf/defc annotation-clearance-option*
  "Whether readings and emphasis marks add to the line height."
  [{:keys [values on-change on-blur]}]
  (let [options (mf/with-memo [] (annotation-clearance-options))]
    [:> span-select-option* {:values        values
                             :on-change     on-change
                             :on-blur       on-blur
                             :attr          :annotation-clearance
                             :default-value (cjk/enum-default :annotation-clearance)
                             :label         (tr "workspace.options.text-options.annotation-clearance")
                             :options       options}]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Readings (ruby)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;
;; A reading is furigana in Japanese and pinyin or zhuyin in Chinese. The
;; panel of each language passes its `labels`.

;; The reading options last set in this session, until the page reloads. A
;; reading added where there was none takes them, so a run of readings
;; keeps one look.
(defonce ^:private last-ruby-options (atom {}))

(def ruby-option-attrs
  [:ruby-size :ruby-size-percent :ruby-align :ruby-letter-spacing :ruby-offset
   :ruby-overhang :ruby-side])

(defn remember-ruby-options
  "Keeps the reading options among `attrs` as the last ones set."
  [attrs]
  (let [options (select-keys attrs ruby-option-attrs)]
    (when (seq options)
      (swap! last-ruby-options merge options))))

(defn with-last-ruby-options
  "`attrs` of a new reading, with the reading options last set in this
  session."
  [attrs]
  (merge @last-ruby-options attrs))

(defn- use-remembering-change
  "`on-change` that also keeps the reading options it sets."
  [on-change]
  (mf/use-fn
   (mf/deps on-change)
   (fn [attrs]
     (remember-ruby-options attrs)
     (on-change attrs))))

(defn ruby-size-options
  [translate]
  [{:id "half" :label (translate "workspace.options.text-options.ruby-size-half")}
   {:id "third" :label (translate "workspace.options.text-options.ruby-size-third")}
   {:id "quarter" :label (translate "workspace.options.text-options.ruby-size-quarter")}
   {:id "custom" :label (translate "workspace.options.text-options.ruby-size-custom")}])

(defn ruby-align-options
  [translate]
  [{:id "space-around" :label (translate "workspace.options.text-options.ruby-align-space-around")}
   {:id "center" :label (translate "workspace.options.text-options.ruby-align-center")}
   {:id "start" :label (translate "workspace.options.text-options.ruby-align-start")}
   {:id "space-between" :label (translate "workspace.options.text-options.ruby-align-space-between")}
   {:id "end" :label (translate "workspace.options.text-options.ruby-align-end")}])

(defn ruby-overhang-options
  [translate]
  [{:id "auto" :label (translate "workspace.options.text-options.ruby-overhang-auto")}
   {:id "none" :label (translate "workspace.options.text-options.ruby-overhang-none")}])

;; The labels of a reading row: `:placeholder` names the reading format
;; (Furigana, Pinyin, Zhuyin) and also names the input; `:hidden`/`:shown`
;; name the eye button; `:advanced` the button opening its options. A
;; `:validate` fn rejects a reading, with the `:invalid` message; a `:warn`
;; fn only shows the `:warning` message under it.

(mf/defc ruby-visibility-button*
  "Eye button hiding or showing the readings of `values`. Mixed values show
  as shown, and the click hides them all."
  [{:keys [values labels on-change on-blur]}]
  (let [hidden? (true? (:ruby-hidden values))
        handle-click
        (mf/use-fn
         (mf/deps hidden? on-change on-blur)
         (fn [_event]
           (on-change {:ruby-hidden (not hidden?)})
           (when (some? on-blur) (on-blur))))]
    [:> icon-button* {:variant      "ghost"
                      :aria-label   (if hidden? (:shown labels) (:hidden labels))
                      :aria-pressed hidden?
                      :data-testid  "ruby-visibility-toggle"
                      :on-click     handle-click
                      :icon         (if hidden? i/hide i/shown)}]))

(mf/defc ruby-options*
  "Input of the reading of the selected span, with the eye button and,
  given `on-toggle-advanced`, the button opening the reading options. With
  `last-options`, a reading typed where there was none takes the reading
  options last set."
  [{:keys [values on-change on-blur advanced-open on-toggle-advanced labels last-options]}]
  (let [ruby       (span-input-value (:ruby values))
        ruby*      (mf/use-state ruby)
        dirty*     (mf/use-state false)
        value      (deref ruby*)
        dirty?     (deref dirty*)

        valid? (or (empty? value) (nil? (:validate labels)) ((:validate labels) value))
        warn?  (and (seq value) (some? (:warn labels)) ((:warn labels) value))

        new-reading? (and ^boolean last-options (contains? #{nil ""} (:ruby values)) (seq value))

        commit!
        (mf/use-fn
         (mf/deps dirty? valid? value new-reading? on-change on-blur)
         (fn []
           (when (and dirty? valid?)
             (on-change (cond-> {:ruby value} new-reading? with-last-ruby-options))
             (reset! dirty* false))
           (when (some? on-blur) (on-blur))))

        handle-change
        (mf/use-fn
         (fn [event]
           (reset! dirty* true)
           (reset! ruby* (dom/get-target-val event))))

        handle-key-down
        (mf/use-fn
         (mf/deps commit!)
         (fn [event]
           (when (= "Enter" (.-key event))
             (dom/blur! (dom/get-target event)))))]

    (mf/with-effect [ruby]
      (reset! ruby* ruby)
      (reset! dirty* false))

    [:div {:class (stl/css :ruby-options)}
     [:> input* {:class       (stl/css :ruby-input)
                 :aria-label  (:placeholder labels)
                 :placeholder (:placeholder labels)
                 :value       value
                 :on-change   handle-change
                 :on-blur     commit!
                 :on-key-down handle-key-down}]
     [:> ruby-visibility-button* {:values values :labels labels
                                  :on-change on-change :on-blur on-blur}]
     (when on-toggle-advanced
       [:> icon-button* {:variant     "ghost"
                         :selected    advanced-open
                         :aria-label  (:advanced labels)
                         :aria-expanded advanced-open
                         :data-testid "ruby-advanced-options-toggle"
                         :on-click    on-toggle-advanced
                         :icon        i/menu}])
     (cond
       (not valid?)
       [:p {:class (stl/css :ruby-invalid) :role "alert"} (:invalid labels)]

       ^boolean warn?
       [:p {:class (stl/css :ruby-warning) :role "status"} (:warning labels)])]))

(defn- custom-ruby-size?
  [values]
  (= "custom" (:ruby-size values)))

;; Limits of the number options of a reading.
(def ^:private ruby-number-limits
  {:ruby-size-percent {:min 1 :max 100}})

(mf/defc ruby-number-input*
  "Number input bound to the reading number attr `attr`, with mixed
  values."
  {::mf/private true}
  [{:keys [values on-change on-blur attr label]}]
  (let [value (get values attr)
        {:keys [min max]} (get ruby-number-limits attr)
        handle-change
        (mf/use-fn
         (mf/deps attr on-change on-blur)
         (fn [value]
           (when (number? value)
             (on-change {attr value})
             (when (some? on-blur) (on-blur)))))]
    [:> numeric-input* {:value      (cond
                                      (mixed-span-value? value) :multiple
                                      (number? value) value
                                      :else (get cjk/ruby-number-defaults attr))
                        :property   label
                        :min        min
                        :max        max
                        :on-change  handle-change}]))

(defn- ruby-common-props
  [values on-change on-blur labels vertical]
  (mf/props
   {:values    values
    :on-change on-change
    :on-blur   on-blur
    :labels    labels
    :vertical  vertical}))

(mf/defc ruby-presentation-fields*
  "Size, alignment, overhang, side, letter spacing and distance of the
  readings, one row each. A custom size adds a row with its percent."
  [{:keys [values on-change on-blur labels vertical]}]
  (let [on-change    (use-remembering-change on-change)
        common-props (ruby-common-props values on-change on-blur labels vertical)
        options      (mf/with-memo []
                       {:ruby-size     (ruby-size-options tr)
                        :ruby-align    (ruby-align-options tr)
                        :ruby-overhang (ruby-overhang-options tr)})]
    [:*
     [:> span-select-option* (mf/spread-props common-props
                                              {:attr :ruby-size
                                               :default-value (cjk/enum-default :ruby-size)
                                               :label (tr "workspace.options.text-options.ruby-size")
                                               :options (:ruby-size options)})]
     (when (custom-ruby-size? values)
       (let [label (tr "workspace.options.text-options.ruby-size-percent")]
         [:> option-row* {:label label}
          [:> ruby-number-input* (mf/spread-props common-props
                                                  {:attr :ruby-size-percent :label label})]]))
     [:> span-select-option* (mf/spread-props common-props
                                              {:attr :ruby-align
                                               :default-value (cjk/enum-default :ruby-align)
                                               :label (tr "workspace.options.text-options.ruby-align")
                                               :options (:ruby-align options)})]
     [:> span-select-option* (mf/spread-props common-props
                                              {:attr :ruby-overhang
                                               :default-value (cjk/enum-default :ruby-overhang)
                                               :label (tr "workspace.options.text-options.ruby-overhang")
                                               :options (:ruby-overhang options)})]
     [:> position-select-option* (mf/spread-props common-props
                                                  {:attr :ruby-side
                                                   :label (tr "workspace.options.text-options.ruby-side")})]
     (for [[attr label] [[:ruby-letter-spacing (tr "workspace.options.text-options.ruby-letter-spacing")]
                         [:ruby-offset (tr "workspace.options.text-options.ruby-offset")]]]
       [:> option-row* {:key (name attr) :label label}
        [:> ruby-number-input* (mf/spread-props common-props {:attr attr :label label})]])]))

(mf/defc ruby-presentation-cell*
  "One reading option of `ruby-presentation-grid*`: its label over its
  select, with a disabled entry for mixed values."
  {::mf/private true}
  [{:keys [values on-change on-blur attr label options children]}]
  (let [value    (get values attr)
        selected (span-select-value value (cjk/enum-default attr))
        options  (with-mixed-span-option options value)
        handle-change
        (mf/use-fn
         (mf/deps attr on-change on-blur)
         (fn [value]
           (on-change {attr value})
           (when (some? on-blur) (on-blur))))]
    [:div {:class (stl/css :ruby-presentation-cell)}
     [:span {:class (stl/css :option-label)} label]
     [:> select* {:default-selected selected
                  :aria-label       label
                  :options          options
                  :on-change        handle-change}]
     children]))

(mf/defc ruby-number-cell*
  "A number option of `ruby-presentation-grid*`: its label over its input."
  {::mf/private true}
  [{:keys [label] :as props}]
  [:div {:class (stl/css :ruby-presentation-cell)}
   [:span {:class (stl/css :option-label)} label]
   [:> ruby-number-input* props]])

(mf/defc ruby-presentation-grid*
  "Size and side, alignment and overhang, then letter spacing and
  distance of the readings, two to a row. A custom size shows its percent
  under the size. `boxed` draws them in a light box, to set them apart from
  the rows around them when a button opens them. Side names the sides of
  `writing-mode`, the writing mode of the texts."
  [{:keys [values on-change on-blur class boxed writing-mode]}]
  (let [on-change (use-remembering-change on-change)
        props     (mf/props {:values values :on-change on-change :on-blur on-blur})
        options   (mf/with-memo [writing-mode]
                    {:ruby-size     (ruby-size-options tr)
                     :ruby-side     (ruby-side-options tr writing-mode)
                     :ruby-align    (ruby-align-options tr)
                     :ruby-overhang (ruby-overhang-options tr)})]
    [:div {:class [class (stl/css-case :ruby-presentation-grid true
                                       :ruby-presentation-grid-boxed boxed)]
           :data-testid "ruby-presentation-options"}
     [:> ruby-presentation-cell* (mf/spread-props props {:attr :ruby-size
                                                         :label (tr "workspace.options.text-options.ruby-size")
                                                         :options (:ruby-size options)})
      (when (custom-ruby-size? values)
        [:> ruby-number-input* (mf/spread-props props {:attr :ruby-size-percent
                                                       :label (tr "workspace.options.text-options.ruby-size-percent")})])]
     [:> ruby-presentation-cell* (mf/spread-props props {:attr :ruby-side
                                                         :label (tr "workspace.options.text-options.ruby-side")
                                                         :options (:ruby-side options)})]
     [:> ruby-presentation-cell* (mf/spread-props props {:attr :ruby-align
                                                         :label (tr "workspace.options.text-options.ruby-align")
                                                         :options (:ruby-align options)})]
     [:> ruby-presentation-cell* (mf/spread-props props {:attr :ruby-overhang
                                                         :label (tr "workspace.options.text-options.ruby-overhang")
                                                         :options (:ruby-overhang options)})]
     [:> ruby-number-cell* (mf/spread-props props {:attr :ruby-letter-spacing
                                                   :label (tr "workspace.options.text-options.ruby-letter-spacing")})]
     [:> ruby-number-cell* (mf/spread-props props {:attr :ruby-offset
                                                   :label (tr "workspace.options.text-options.ruby-offset")})]]))

(mf/defc ruby-advanced-options*
  "Reading input of a text selection. Its ⋮ button opens the reading
  options in place, below it; they close on the button again or when
  `selection-key` changes: another range was selected."
  [{:keys [values on-change on-blur labels selection-key]}]
  (let [open*       (mf/use-state false)
        open?       (deref open*)
        toggle-open (mf/use-fn #(swap! open* not))]

    (mf/with-effect [selection-key]
      (reset! open* false))

    [:div {:class (stl/css :ruby-advanced-options)}
     [:> ruby-options* {:values             values
                        :on-change          on-change
                        :on-blur            on-blur
                        :labels             labels
                        :last-options       true
                        :advanced-open      open?
                        :on-toggle-advanced toggle-open}]
     (when ^boolean open?
       [:> ruby-presentation-grid* {:values values
                                    :on-change on-change
                                    :on-blur on-blur
                                    :writing-mode (:writing-mode values)
                                    :boxed true}])]))
