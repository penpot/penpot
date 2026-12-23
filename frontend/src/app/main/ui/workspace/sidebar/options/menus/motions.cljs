;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.sidebar.options.menus.motions
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.helpers :as cfh]
   [app.common.math :as mth]
   [app.common.types.color :as clr]
   [app.common.types.fills :as types.fills]
   [app.common.types.shape.motion :as ctsm]
   [app.common.uuid :as uuid]
   [app.main.data.workspace.motions :as dwm]
   [app.main.data.workspace.selection :as dws]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.components.title-bar :refer [title-bar*]]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.controls.combobox :refer [combobox*]]
   [app.main.ui.ds.controls.numeric-input :refer [numeric-input*]]
   [app.main.ui.ds.controls.select :refer [select*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.main.ui.workspace.sidebar.options.menus.interactions :refer [prototype-pill*]]
   [app.main.ui.workspace.sidebar.options.rows.color-row :refer [color-row*]]
   [app.main.ui.workspace.sidebar.options.rows.shadow-row :refer [shadow-row*]]
   [app.util.dom :as dom]
   [app.util.i18n :as i18n :refer [tr]]
   [rumext.v2 :as mf]))

(defn- trigger-options
  []
  [{:id "hover" :label (tr "workspace.options.motion.trigger-hover")}
   {:id "press" :label (tr "workspace.options.motion.trigger-press")}])

(defn- trigger-name
  [trigger]
  (->> (trigger-options)
       (d/seek #(= (d/name trigger) (:id %)))
       (:label)))

(defn- preset-name
  [preset-id]
  (case preset-id
    :lift        (tr "workspace.options.motion.preset-lift")
    :grow        (tr "workspace.options.motion.preset-grow")
    :press       (tr "workspace.options.motion.preset-press")
    :reveal-text (tr "workspace.options.motion.preset-reveal-text")))

(defn- easing-options
  []
  [{:icon i/easing-linear      :id "linear"      :label (tr "workspace.options.interaction-easing-linear")}
   {:icon i/easing-ease        :id "ease"        :label (tr "workspace.options.interaction-easing-ease")}
   {:icon i/easing-ease-in     :id "ease-in"     :label (tr "workspace.options.interaction-easing-ease-in")}
   {:icon i/easing-ease-out    :id "ease-out"    :label (tr "workspace.options.interaction-easing-ease-out")}
   {:icon i/easing-ease-in-out :id "ease-in-out" :label (tr "workspace.options.interaction-easing-ease-in-out")}])

(defn- origin-options
  []
  [{:id "center" :label (tr "workspace.options.motion.origin-center")}
   {:id "top"    :label (tr "workspace.options.motion.origin-top")}
   {:id "bottom" :label (tr "workspace.options.motion.origin-bottom")}
   {:id "left"   :label (tr "workspace.options.motion.origin-left")}
   {:id "right"  :label (tr "workspace.options.motion.origin-right")}])

(defn- value-fields
  "The scale and the opacity are shown as percentages."
  []
  [{:attr :x       :label (tr "workspace.options.motion.x")       :unit 1}
   {:attr :y       :label (tr "workspace.options.motion.y")       :unit 1}
   {:attr :scale   :label (tr "workspace.options.motion.scale")   :unit 100 :min 0 :max 10000}
   {:attr :rotate  :label (tr "workspace.options.motion.rotate")  :unit 1}
   {:attr :opacity :label (tr "workspace.options.motion.opacity") :unit 100 :min 0 :max 100}])

(defn can-move?
  "The elements of an imported svg have no node of their own to be moved."
  [shape]
  (not (cfh/svg-raw-shape? shape)))

(defn get-target-shapes
  "The layers that a layer can move: the ones of its outermost board, being the
  ones that it contains the first."
  [objects shape-id]
  (let [root-id (->> (cfh/get-parent-ids objects shape-id)
                     (cons shape-id)
                     (remove uuid/zero?)
                     (last))]
    (->> (concat (cfh/get-children-ids-with-self objects shape-id)
                 (cfh/get-children-ids-with-self objects root-id))
         (distinct)
         (keep (d/getf objects))
         (filter can-move?))))

(defn get-layer-label
  "The name of a layer, as seen from another one. The boards usually repeat the
  names of their layers, so the ones of other places have the name of their
  parent too."
  [objects shape-id {:keys [id name parent-id]}]
  (if (or (= id shape-id)
          (= parent-id shape-id)
          (uuid/zero? parent-id))
    name
    (dm/str (dm/get-in objects [parent-id :name]) " / " name)))

(defn get-movers
  "The other layers that move this one, with the motion that does it."
  [objects shape-id]
  (for [{:keys [id motions] :as shape} (vals objects)
        motion motions
        :when (and (not= id shape-id)
                   (some #(= shape-id (:shape %)) (:targets motion)))]
    {:shape shape :motion motion}))

(mf/defc row*
  {::mf/private true}
  [{:keys [label children]}]
  [:div {:class (stl/css :row)}
   [:div {:class (stl/css :row-label)}
    [:div {:class (stl/css :row-name)} label]]
   [:div {:class (stl/css :row-field)} children]])

(mf/defc value-field*
  {::mf/private true}
  [{:keys [field steps at label on-change]}]
  (let [{:keys [attr unit min max]} field
        change-value
        (mf/use-fn
         (mf/deps attr unit at on-change)
         (fn [value]
           (when (number? value)
             (on-change at attr (/ value unit)))))]
    [:div {:class (stl/css :value-field)}
     [:> numeric-input* {:property (str (:label field) ", " label)
                         :min min
                         :max max
                         :on-change change-value
                         :value (mth/precision (* unit (ctsm/get-step-value steps at attr)) 2)}]]))

(defn- color->look-fill
  [{:keys [color opacity gradient]}]
  (d/without-nils
   {:fill-color (when-not gradient color)
    :fill-color-gradient gradient
    :fill-opacity (or opacity 1)}))

(mf/defc look-title*
  {::mf/private true}
  [{:keys [title label on-add]}]
  [:div {:class (stl/css :look-title)}
   [:span {:class (stl/css :values-name)} title]
   (when (some? on-add)
     [:> icon-button* {:variant "ghost"
                       :icon i/add
                       :aria-label label
                       :on-click on-add}])])

(mf/defc look-fields*
  "How the layer is painted while the motion is active."
  {::mf/private true}
  [{:keys [shape look on-change]}]
  (let [fill         (first (:fills look))
        shadow       (first (:shadow look))
        text?        (cfh/text-shape? shape)
        rounded?     (contains? #{:rect :frame :image} (:type shape))
        shadow-open* (mf/use-state false)

        color
        (mf/with-memo [fill]
          (some-> fill types.fills/fill->color))

        change-fill
        (mf/use-fn
         (mf/deps on-change)
         (fn [color]
           (on-change assoc :fills [(color->look-fill color)])))

        add-fill
        (mf/use-fn
         (mf/deps change-fill)
         #(change-fill {:color clr/black :opacity 1}))

        remove-fill
        (mf/use-fn (mf/deps on-change) #(on-change dissoc :fills))

        add-shadow
        (mf/use-fn
         (mf/deps on-change)
         #(on-change assoc :shadow (ctsm/default-shadow (uuid/next))))

        change-shadow
        (mf/use-fn
         (mf/deps on-change)
         (fn [index attr value]
           (let [value (if (= attr :color)
                         (select-keys value [:color :opacity])
                         value)]
             (on-change assoc-in [:shadow index attr] value))))

        toggle-shadow
        (mf/use-fn
         (mf/deps on-change)
         (fn [index]
           (on-change update-in [:shadow index :hidden] not)))

        remove-shadow
        (mf/use-fn (mf/deps on-change) #(on-change dissoc :shadow))

        toggle-shadow-open
        (mf/use-fn #(swap! shadow-open* not))

        change-radius
        (mf/use-fn
         (mf/deps on-change)
         (fn [value]
           (when (number? value)
             (on-change assoc :r1 value :r2 value :r3 value :r4 value))))]

    [:*
     [:> look-title* {:title (tr "workspace.options.fill")
                      :label (tr "workspace.options.fill.add-fill")
                      :on-add (when (nil? fill) add-fill)}]
     (when (some? fill)
       [:> color-row* {:index 0
                       :color color
                       :title (tr "workspace.options.fill")
                       :disable-image true
                       :disable-drag true
                       :origin :fill
                       :on-change change-fill
                       :on-remove remove-fill}])

     (when-not text?
       [:*
        [:> look-title* {:title (tr "workspace.options.shadow-options.title")
                         :label (tr "workspace.options.shadow-options.add-shadow")
                         :on-add (when (nil? shadow) add-shadow)}]
        (when (some? shadow)
          [:> shadow-row* {:index 0
                           :shadow shadow
                           :is-open (deref shadow-open*)
                           :on-toggle-open toggle-shadow-open
                           :on-update change-shadow
                           :on-remove remove-shadow
                           :on-toggle-visibility toggle-shadow}])])

     (when rounded?
       [:div {:class (stl/css :values)}
        [:span {:class (stl/css :values-name)} (tr "workspace.options.motion.corners")]
        [:div {:class (stl/css :value-field :values-end)}
         [:> numeric-input* {:property (tr "workspace.options.motion.corners")
                             :min 0
                             :on-change change-radius
                             :value (or (:r1 look) (:r1 shape) 0)}]]])]))

(mf/defc target-item*
  {::mf/private true}
  [{:keys [target shape name has-look is-removable on-remove on-change on-change-look]}]
  (let [shape-id     (:shape target)
        steps        (:steps target)
        start-label  (tr "workspace.options.motion.start")
        end-label    (tr "workspace.options.motion.end")

        handle-remove
        (mf/use-fn (mf/deps shape-id on-remove) #(on-remove shape-id))

        handle-change
        (mf/use-fn
         (mf/deps shape-id on-change)
         (fn [at attr value]
           (on-change shape-id at attr value)))

        handle-change-look
        (mf/use-fn
         (mf/deps shape-id on-change-look)
         (fn [& params]
           (apply on-change-look shape-id params)))]

    [:div {:class (stl/css :target)
           :role "group"
           :aria-label name}
     [:div {:class (stl/css :target-title)}
      [:span {:class (stl/css :target-name) :title name} name]
      (when is-removable
        [:> icon-button* {:variant "ghost"
                          :icon i/remove
                          :aria-label (tr "workspace.options.motion.remove-layer")
                          :on-click handle-remove}])]
     [:div {:class (stl/css :values) :aria-hidden true}
      [:span {:class (stl/css :values-title :values-start)} start-label]
      [:span {:class (stl/css :values-title)} end-label]]
     (for [{:keys [attr label] :as field} (value-fields)]
       [:div {:key (d/name attr) :class (stl/css :values)}
        [:span {:class (stl/css :values-name)} label]
        [:> value-field* {:field field :steps steps :at 0 :label start-label :on-change handle-change}]
        [:> value-field* {:field field :steps steps :at 1 :label end-label :on-change handle-change}]])
     (when (and has-look (some? shape) (ctsm/can-have-look? shape))
       [:> look-fields* {:shape shape
                         :look (:look target)
                         :on-change handle-change-look}])]))

(mf/defc motion-item*
  {::mf/private true}
  [{:keys [shape-id motion objects is-first is-last]}]
  (let [motion-id (:id motion)
        targets   (:targets motion)

        open*     (mf/use-state false)
        open?     (deref open*)
        more*     (mf/use-state false)
        more?     (deref more*)

        toggle-open (mf/use-fn #(swap! open* not))
        toggle-more (mf/use-fn #(swap! more* not))

        update-motion
        (mf/use-fn
         (mf/deps shape-id motion-id)
         (fn [& params]
           (st/emit! (dwm/update-motion shape-id motion-id #(apply (first params) % (rest params))))))

        handle-remove
        (mf/use-fn (mf/deps shape-id motion-id) #(st/emit! (dwm/remove-motion shape-id motion-id)))

        move-up
        (mf/use-fn (mf/deps shape-id motion-id) #(st/emit! (dwm/move-motion shape-id motion-id -1)))

        move-down
        (mf/use-fn (mf/deps shape-id motion-id) #(st/emit! (dwm/move-motion shape-id motion-id 1)))

        change-option
        (mf/use-fn
         (mf/deps update-motion)
         (fn [attr value]
           (update-motion assoc attr (keyword value))))

        change-trigger (mf/use-fn (mf/deps change-option) (partial change-option :trigger))
        change-easing  (mf/use-fn (mf/deps change-option) (partial change-option :easing))
        change-origin  (mf/use-fn (mf/deps change-option) (partial change-option :origin))

        change-time
        (mf/use-fn
         (mf/deps update-motion)
         (fn [attr value]
           (when (number? value)
             (update-motion assoc attr (mth/round value)))))

        change-duration (mf/use-fn (mf/deps change-time) (partial change-time :duration))
        change-delay    (mf/use-fn (mf/deps change-time) (partial change-time :delay))
        change-stagger  (mf/use-fn (mf/deps change-time) (partial change-time :stagger))

        add-target
        (mf/use-fn
         (mf/deps update-motion)
         (fn [id]
           (when-let [id (uuid/parse* id)]
             (update-motion ctsm/add-target id))))

        remove-target
        (mf/use-fn (mf/deps update-motion) #(update-motion ctsm/remove-target %))

        change-value
        (mf/use-fn (mf/deps update-motion) (partial update-motion ctsm/set-step-value))

        change-look
        (mf/use-fn (mf/deps update-motion) (partial update-motion ctsm/update-look))

        layer-options
        (mf/with-memo [objects shape-id targets open?]
          (when open?
            (let [used (into #{} (map :shape) targets)]
              (->> (get-target-shapes objects shape-id)
                   (remove #(contains? used (:id %)))
                   (mapv (fn [shape]
                           {:id (str (:id shape))
                            :label (get-layer-label objects shape-id shape)}))))))]

    [:div {:class (stl/css :motion)}
     [:> prototype-pill* {:title (trigger-name (:trigger motion))
                          :description (dm/str (tr "workspace.options.motion.layers" (i18n/c (count targets)))
                                               " · "
                                               (:duration motion)
                                               " ms")
                          :left-button-icon-id i/hsva
                          :left-button-tooltip (tr "workspace.options.motion.edit")
                          :is-left-button-active open?
                          :on-left-button-click toggle-open
                          :right-button-icon-id i/remove
                          :right-button-tooltip (tr "workspace.options.motion.remove")
                          :on-right-button-click handle-remove}]
     (when open?
       [:*
        [:> row* {:label (tr "workspace.options.interaction-trigger")}
         [:> select* {:default-selected (d/name (:trigger motion))
                      :has-portal true
                      :options (trigger-options)
                      :on-change change-trigger}]]

        [:> row* {:label (tr "workspace.options.interaction-duration")}
         [:> numeric-input* {:icon i/character-m
                             :property (tr "workspace.options.interaction-duration")
                             :min 0
                             :max 60000
                             :on-change change-duration
                             :value (:duration motion)}]]

        [:> row* {:label (tr "workspace.options.interaction-easing")}
         [:> select* {:default-selected (d/name (:easing motion))
                      :has-portal true
                      :options (easing-options)
                      :on-change change-easing}]]

        (for [{:keys [shape] :as target} targets]
          [:> target-item* {:key (dm/str shape)
                            :target target
                            :shape (get objects shape)
                            :name (if-let [shape (get objects shape)]
                                    (get-layer-label objects shape-id shape)
                                    "--")
                            :has-look (contains? ctsm/look-triggers (:trigger motion))
                            :on-change-look change-look
                            :is-removable (> (count targets) 1)
                            :on-remove remove-target
                            :on-change change-value}])

        (when (seq layer-options)
          ;; Another key after each one that is added, to be empty again
          [:> combobox* {:key (count targets)
                         :options layer-options
                         :on-change add-target
                         :strict true
                         :placeholder (tr "workspace.options.motion.add-layer")}])

        [:> button* {:variant "ghost"
                     :class (stl/css :more)
                     :aria-expanded more?
                     :icon (if more? i/arrow-down i/arrow-right)
                     :on-click toggle-more}
         (tr "workspace.options.motion.more")]

        (when more?
          [:*
           [:> row* {:label (tr "workspace.options.interaction-delay")}
            [:> numeric-input* {:icon i/character-m
                                :property (tr "workspace.options.interaction-delay")
                                :min 0
                                :max 60000
                                :on-change change-delay
                                :value (:delay motion)}]]
           [:> row* {:label (tr "workspace.options.motion.stagger")}
            [:> numeric-input* {:icon i/character-m
                                :property (tr "workspace.options.motion.stagger")
                                :min 0
                                :max 60000
                                :on-change change-stagger
                                :value (get motion :stagger 0)}]]
           [:> row* {:label (tr "workspace.options.motion.origin")}
            [:> select* {:default-selected (d/name (:origin motion))
                         :has-portal true
                         :options (origin-options)
                         :on-change change-origin}]]
           (when-not (and is-first is-last)
             [:> row* {:label (tr "workspace.options.motion.order")}
              [:div {:class (stl/css :order)}
               [:> icon-button* {:variant "secondary"
                                 :icon i/arrow-up
                                 :disabled is-first
                                 :aria-label (tr "workspace.options.motion.move-up")
                                 :on-click move-up}]
               [:> icon-button* {:variant "secondary"
                                 :icon i/arrow-down
                                 :disabled is-last
                                 :aria-label (tr "workspace.options.motion.move-down")
                                 :on-click move-down}]]])])])]))

(mf/defc mover-item*
  {::mf/private true}
  [{:keys [shape motion]}]
  (let [shape-id (:id shape)
        select-mover
        (mf/use-fn (mf/deps shape-id) #(st/emit! (dws/select-shape shape-id)))]
    [:> button* {:variant "secondary"
                 :class (stl/css :mover)
                 :on-click select-mover}
     (tr "workspace.options.motion.moved-by" (:name shape) (trigger-name (:trigger motion)))]))

(mf/defc presets-list*
  "What can be added. More than one layer can only receive a preset."
  {::mf/private true}
  [{:keys [shape-ids on-close]}]
  (let [add-preset
        (mf/use-fn
         (mf/deps shape-ids on-close)
         (fn [event]
           (let [preset-id (-> (dom/get-current-target event)
                               (dom/get-data "preset")
                               (keyword))]
             (st/emit! (dwm/add-preset shape-ids preset-id))
             (on-close))))

        add-custom
        (mf/use-fn
         (mf/deps shape-ids on-close)
         (fn []
           (st/emit! (dwm/add-motion (first shape-ids) :hover))
           (on-close)))]

    [:div {:class (stl/css :presets)
           :role "group"
           :aria-label (tr "workspace.options.motion.presets")}
     (for [{:keys [id]} ctsm/presets]
       [:> button* {:key (d/name id)
                    :variant "secondary"
                    :data-preset (d/name id)
                    :on-click add-preset}
        (preset-name id)])
     (when (= 1 (count shape-ids))
       [:> button* {:variant "secondary"
                    :on-click add-custom}
        (tr "workspace.options.motion.preset-custom")])]))

(mf/defc motions-menu*
  [{:keys [shapes]}]
  (let [objects       (mf/deref refs/workspace-page-objects)
        shape         (when (= 1 (count shapes)) (first shapes))
        shape-id      (:id shape)
        motions       (:motions shape)

        shape-ids
        (mf/with-memo [shapes]
          (into (d/ordered-set)
                (comp (filter can-move?)
                      (filter #(< (count (:motions %)) ctsm/max-motions))
                      (map :id))
                shapes))

        show-content* (mf/use-state true)
        show-content? (deref show-content*)
        adding*       (mf/use-state false)
        adding?       (deref adding*)

        movers
        (mf/with-memo [objects shape-id]
          (when (some? shape-id)
            (get-movers objects shape-id)))

        toggle-content
        (mf/use-fn #(swap! show-content* not))

        toggle-adding
        (mf/use-fn
         (fn []
           (reset! show-content* true)
           (swap! adding* not)))

        close-adding
        (mf/use-fn #(reset! adding* false))]

    [:section {:class (stl/css :section)
               :aria-label (tr "workspace.options.motion")}
     [:div {:class (stl/css :title)}
      [:> title-bar* {:collapsable  (boolean (seq motions))
                      :collapsed    (not show-content?)
                      :on-collapsed toggle-content
                      :title        (tr "workspace.options.motion")
                      :class        (stl/css :title-bar)}
       (when (seq shape-ids)
         [:> icon-button* {:variant "ghost"
                           :aria-label (tr "workspace.options.motion.add")
                           :aria-expanded adding?
                           :on-click toggle-adding
                           :icon i/add}])]]

     (when show-content?
       [:div {:class (stl/css :content)}
        (when (and adding? (seq shape-ids))
          [:> presets-list* {:shape-ids shape-ids
                             :on-close close-adding}])
        (for [[index motion] (d/enumerate motions)]
          [:> motion-item* {:key (dm/str (:id motion))
                            :shape-id shape-id
                            :motion motion
                            :objects objects
                            :is-first (zero? index)
                            :is-last (= (inc index) (count motions))}])
        (for [{:keys [shape motion]} movers]
          [:> mover-item* {:key (dm/str (:id shape) "-" (:id motion))
                           :shape shape
                           :motion motion}])
        (when (and (some? shape) (not (can-move? shape)))
          [:p {:class (stl/css :info)}
           (tr "workspace.options.motion.svg-info")])])]))
