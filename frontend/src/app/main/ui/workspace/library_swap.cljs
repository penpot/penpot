;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.library-swap
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.logic.library-swap :as clsw]
   [app.common.math :as mth]
   [app.common.time :as ct]
   [app.common.types.components-list :as ctkl]
   [app.common.types.file :as ctf]
   [app.common.types.tokens-lib :as ctob]
   [app.common.uuid :as uuid]
   [app.main.data.modal :as modal]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.fonts :as fonts]
   [app.main.refs :as refs]
   [app.main.render :refer [component-svg]]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.ui.components.dropdown-menu :refer [dropdown-menu* dropdown-menu-item*]]
   [app.main.ui.components.search-bar :refer [search-bar*]]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.controls.checkbox :refer [checkbox*]]
   [app.main.ui.ds.controls.select :refer [select*]]
   [app.main.ui.ds.foundations.assets.icon :as i :refer [icon*]]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.heading :refer [heading*]]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.main.ui.workspace.sidebar.assets.common :as cmm]
   [app.util.color :as uc]
   [app.util.dom :as dom]
   [app.util.i18n :refer [c tr]]
   [beicon.v2.core :as rx]
   [clojure.set :as set]
   [cuerdas.core :as str]
   [rumext.v2 :as mf]))

(defn- close!
  "Close the dialog, back to the libraries dialog when it was opened from it
  (`origin` is `:libraries`)."
  [file-id origin]
  (if (= :libraries origin)
    (modal/show! :libraries-dialog {:file-id file-id})
    (modal/hide!)))

(mf/defc dialog*
  {::mf/private true}
  [{:keys [title file-id origin accept-label accept-disabled on-accept children]}]
  (let [on-close
        (mf/use-fn
         (mf/deps file-id origin)
         #(close! file-id origin))]

    [:div {:class (stl/css :modal-overlay) :data-testid "library-swap-modal"}
     [:div {:class (stl/css :modal-dialog)
            :role "dialog"
            :aria-modal true
            :aria-labelledby "library-swap-title"}
      [:> icon-button* {:class (stl/css :close-btn)
                        :on-click on-close
                        :aria-label (tr "labels.close")
                        :variant "ghost"
                        :icon i/close}]
      [:> heading* {:id "library-swap-title"
                    :level 2
                    :typography "headline-medium"
                    :class (stl/css :modal-title)}
       title]
      [:div {:class (stl/css :modal-content)} children]
      [:div {:class (stl/css :modal-footer)}
       (if (some? on-accept)
         [:*
          [:> button* {:variant "secondary" :type "button" :on-click on-close}
           (tr "labels.cancel")]
          [:> button* {:variant "primary"
                       :type "button"
                       :disabled accept-disabled
                       :on-click on-accept}
           accept-label]]
         [:> button* {:variant "primary" :type "button" :on-click on-close}
          (tr "labels.close")])]]]))

(defn- use-stable
  "`value`, or the previous one while they are equal, to use as a dependency
  that changes only when the value does."
  [value]
  (let [ref (mf/use-ref value)]
    (when (not= value (mf/ref-val ref))
      (mf/set-ref-val! ref value))
    (mf/ref-val ref)))

(defn- use-selection
  "The set of ids of the ticked matches, and the handler to change it. They
  are ticked again as in `initial` only when `rows`, the ids of the rows and
  what they depend on, change: not when the file is saved or edited."
  [initial rows]
  (let [selected* (mf/use-state initial)
        rows      (use-stable rows)
        on-toggle (mf/use-fn
                   (fn [event]
                     ;; Components and shapes have uuids, other matches text ids
                     (let [raw (-> (dom/get-current-target event)
                                   (dom/get-data "id"))
                           id  (or (uuid/parse* raw) raw)]
                       (swap! selected* d/toggle-selection id true))))]
    (mf/with-effect [rows]
      (reset! selected* initial))
    [(deref selected*) on-toggle selected*]))

(defn- row-ids
  [items]
  (into #{} (map :id) items))

(defn- use-libraries
  [file-id]
  (let [files (mf/deref refs/files)]
    (mf/with-memo [files file-id]
      (refs/select-libraries files file-id))))

(defn- use-libraries-data
  "`libraries` with only their `:id` and `:data`, the same while their data
  does not change: the searches of replacements do not depend on the rest,
  as the version of the file that changes when it is saved."
  [libraries]
  (let [data (use-stable (update-vals libraries :data))]
    (mf/with-memo [data]
      (into {} (map (fn [[id data]] [id {:id id :data data}])) data))))

;; --- Replacement of a library

(def ^:private search-threshold
  "From this number of components, a search field helps to find one."
  8)

;; The whole row toggles its checkbox, not only its texts
(defn- on-row-click
  [event]
  (let [target (dom/get-target event)]
    (when-not (.closest ^js target "label, input")
      (some-> ^js (.-currentTarget event)
              (.querySelector "input[type=checkbox]")
              (.click)))))

(mf/defc component-preview*
  "The thumbnail of the component `component-id` of `library`. When it cannot be
  drawn, the copy `sample` of `file`, if any, is drawn instead."
  {::mf/private true}
  [{:keys [library component-id file sample]}]
  (let [data      (:data library)
        component (when (some? component-id) (ctkl/get-component data component-id))
        root      (when (some? component) (ctf/get-component-root data component))
        container (when (some? component) (ctf/get-component-page data component))
        objects   (when (some? sample)
                    (get-in file [:data :pages-index (:page-id sample) :objects]))
        copy      (get objects (:id sample))]
    [:div {:class (stl/css :preview)}
     (cond
       (and (some? root) (some? container))
       [:> cmm/component-item-thumbnail* {:file-id (:id library)
                                          :class (stl/css :preview-image)
                                          :root-shape root
                                          :component component
                                          :container container}]

       (some? copy)
       [:& component-svg {:root-shape copy
                          :objects objects
                          :class (stl/css :preview-image)}])]))

(mf/defc replacement-row*
  {::mf/private true}
  [{:keys [item file source target-id libraries checked on-toggle]}]
  (let [{:keys [component-id name copies replacement sample]} item
        id (dm/str "replace-" component-id)]
    [:li {:class (stl/css-case :table-row true :unavailable (nil? replacement)) :on-click on-row-click :data-testid "replacement"}
     [:div {:class (stl/css :component)}
      [:> checkbox* {:id id
                     :data-id (dm/str component-id)
                     :checked checked
                     :disabled (nil? replacement)
                     :on-change on-toggle}]
      [:label {:for id :class (stl/css :component-label)}
       [:> component-preview* {:library source
                               :component-id component-id
                               :file file
                               :sample sample}]
       [:> text* {:as "span" :typography t/body-small :class (stl/css :component-name)}
        name]]]
     [:label {:for id :class (stl/css :copies)}
      [:> text* {:as "span" :typography t/body-small}
       (dm/str copies)]]
     (if (some? replacement)
       [:label {:for id :class (stl/css :component-label)}
        [:> component-preview* {:library (get libraries (:library-id replacement))
                                :component-id (:component-id replacement)}]
        [:div {:class (stl/css :component-text)}
         [:> text* {:as "span" :typography t/body-small :class (stl/css :component-name)}
          (:name replacement)]
         ;; Found in another linked library than the chosen one
         (when (not= target-id (:library-id replacement))
           [:> text* {:as "span" :typography t/body-small :class (stl/css :component-detail)}
            (get-in libraries [(:library-id replacement) :name])])
         (when-not (clsw/safe-replacement? item)
           [:> text* {:as "span" :typography t/body-small :class (stl/css :to-review)}
            (tr "workspace.libraries.swap.to-review")])]]
       [:> text* {:as "span" :typography t/body-small :class (stl/css :not-found)}
        (tr "workspace.libraries.swap.not-found")])]))

(mf/defc replacement-table*
  "The components of the old library used in the file, each with the one that
  replaces it, to tick those to replace."
  {::mf/private true}
  [{:keys [matches file source target libraries selected on-toggle on-toggle-all]}]
  (let [selectable (filter :replacement matches)
        all?       (and (seq selectable)
                        (every? #(contains? selected (:id %)) selectable))]
    [:ul {:class (stl/css :table)}
     [:li {:class (stl/css :table-header)}
      [:div {:class (stl/css :component)}
       [:> checkbox* {:id "replace-all"
                      :checked (boolean all?)
                      :disabled (empty? selectable)
                      :aria-label (tr "workspace.libraries.swap.select-all")
                      :on-change on-toggle-all}]
       [:label {:for "replace-all" :class (stl/css :header-label)}
        (or (:name source) (tr "workspace.libraries.swap.missing-library"))]]
      [:span {:class (stl/css :copies)}
       (tr "workspace.libraries.swap.copies-header")]
      [:span {:class (stl/css :header-label)} (:name target)]]
     (for [{:keys [id] :as item} matches]
       [:> replacement-row* {:key (dm/str id)
                             :item item
                             :file file
                             :source source
                             :target-id (:id target)
                             :libraries libraries
                             :checked (contains? selected id)
                             :on-toggle on-toggle}])]))

(defn- font-name
  [value]
  (or (:name (fonts/get-font-data (:font-id value)))
      (:font-family value)))

(defn- asset-label
  "The name of a color or a typography, or a description of its value when
  its library is not there."
  [asset-type name value]
  (or name
      (case asset-type
        :colors       (if (some? (:gradient value))
                        (tr "workspace.libraries.swap.gradient")
                        (some-> (:color value) str/upper))
        :typographies (dm/str (font-name value) " · " (:font-size value)))))

(defn- asset-details
  "The value of a color or a typography, shown when hovering its preview."
  [asset-type value]
  (case asset-type
    :colors
    (if (some? (:gradient value))
      (tr "workspace.libraries.swap.gradient")
      (let [opacity (or (:opacity value) 1)]
        (cond-> (str/upper (or (:color value) ""))
          (< opacity 1) (dm/str " · " (mth/round (* 100 opacity)) "%"))))

    :typographies
    (let [variant (some-> (fonts/get-font-data (:font-id value))
                          (fonts/get-variant (:font-variant-id value)))]
      (->> [(font-name value)
            (or (:name variant) (:font-weight value))
            (some-> (:font-size value) (dm/str "px"))
            (:line-height value)]
           (remove nil?)
           (str/join " · ")))))

(mf/defc asset-preview*
  "A swatch for a color, a sample for a typography."
  {::mf/private true}
  [{:keys [type value]}]
  (mf/with-effect [type value]
    (when (and (= :typographies type) (some? (:font-id value)))
      (fonts/ensure-loaded! (:font-id value) (:font-variant-id value))))
  [:div {:class (stl/css :preview)
         :title (asset-details type value)}
   (case type
     :colors
     [:div {:class (stl/css :swatch)
            :style {:background (uc/color->background value)}}]

     :typographies
     [:span {:class (stl/css :sample)
             :style {:font-family (:font-family value)
                     :font-weight (:font-weight value)
                     :font-style (:font-style value)}}
      "Ag"])])

(mf/defc asset-row*
  {::mf/private true}
  [{:keys [type item target-id libraries checked on-toggle]}]
  (let [{:keys [id name uses value replacement]} item
        input-id (dm/str "replace-" (d/name type) "-" id)]
    [:li {:class (stl/css-case :table-row true :unavailable (nil? replacement)) :on-click on-row-click :data-testid (dm/str "replacement-" (d/name type))}
     [:div {:class (stl/css :component)}
      [:> checkbox* {:id input-id
                     :data-id (dm/str id)
                     :checked checked
                     :disabled (nil? replacement)
                     :on-change on-toggle}]
      [:label {:for input-id :class (stl/css :component-label)}
       [:> asset-preview* {:type type :value value}]
       [:> text* {:as "span" :typography t/body-small :class (stl/css :component-name)}
        (asset-label type name value)]]]
     [:label {:for input-id :class (stl/css :copies)}
      [:> text* {:as "span" :typography t/body-small}
       (dm/str uses)]]
     (if (some? replacement)
       [:label {:for input-id :class (stl/css :component-label)}
        [:> asset-preview* {:type type :value (:value replacement)}]
        [:div {:class (stl/css :component-text)}
         [:> text* {:as "span" :typography t/body-small :class (stl/css :component-name)}
          (:name replacement)]
         (when (not= target-id (:library-id replacement))
           [:> text* {:as "span" :typography t/body-small :class (stl/css :component-detail)}
            (get-in libraries [(:library-id replacement) :name])])
         ;; Another asset has the same value
         (when (:ambiguous? item)
           [:> text* {:as "span" :typography t/body-small :class (stl/css :to-review)}
            (tr "workspace.libraries.swap.to-review")])]]
       [:> text* {:as "span" :typography t/body-small :class (stl/css :not-found)}
        (tr "workspace.libraries.swap.not-found")])]))

(mf/defc asset-table*
  "The colors or the typographies of the old library used in the file, each
  with the one that replaces it, to tick those to replace."
  {::mf/private true}
  [{:keys [type items source target source-label target-label libraries selected on-toggle on-toggle-all]}]
  (let [selectable (filter :replacement items)
        all?       (and (seq selectable)
                        (every? #(contains? selected (:id %)) selectable))
        all-id     (dm/str "replace-all-" (d/name type))]
    [:ul {:class (stl/css :table)}
     [:li {:class (stl/css :table-header)}
      [:div {:class (stl/css :component)}
       [:> checkbox* {:id all-id
                      :checked (boolean all?)
                      :disabled (empty? selectable)
                      :aria-label (tr "workspace.libraries.swap.select-all")
                      :on-change on-toggle-all}]
       [:label {:for all-id :class (stl/css :header-label)}
        (or source-label (:name source) (tr "workspace.libraries.swap.missing-library"))]]
      [:span {:class (stl/css :copies)}
       (tr "workspace.libraries.swap.uses-header")]
      [:span {:class (stl/css :header-label)} (or target-label (:name target))]]
     (for [{:keys [id] :as item} items]
       [:> asset-row* {:key (dm/str id)
                       :type type
                       :item item
                       :target-id (:id target)
                       :libraries libraries
                       :checked (contains? selected id)
                       :on-toggle on-toggle}])]))

(defn- use-toggle-all
  "The handler of the box that ticks all the `items` that have a replacement."
  [selected* items]
  (mf/use-fn
   (mf/deps items)
   (fn [event]
     (let [ids (into #{} (comp (filter :replacement) (map :id)) items)]
       (if (dom/checked? (dom/get-target event))
         (swap! selected* set/union ids)
         (swap! selected* set/difference ids))))))

(defn- matches-search?
  [search label]
  (or (str/blank? search)
      (str/includes? (str/lower (or label "")) (str/lower (str/trim search)))))

(mf/defc token-value*
  {::mf/private true}
  [{:keys [type name value notes]}]
  [:*
   (when (and (= :color type) (some? value))
     [:> asset-preview* {:type :colors :value {:color value}}])
   [:div {:class (stl/css :component-text)}
    [:> text* {:as "span" :typography t/body-small :class (stl/css :component-name)} name]
    (when (some? value)
      [:> text* {:as "span" :typography t/body-small :class (stl/css :component-detail)} value])
    (when (seq notes)
      [:> text* {:as "span" :typography t/body-small :class (stl/css :to-review)}
       (str/join " · " notes)])]])

(mf/defc token-row*
  {::mf/private true}
  [{:keys [item index checked on-toggle]}]
  (let [{:keys [id name uses type value replacement]} item
        input-id (dm/str "replace-token-" index)]
    [:li {:class (stl/css-case :table-row true :unavailable (nil? replacement)) :on-click on-row-click :data-testid "replacement-token"}
     [:div {:class (stl/css :component)}
      [:> checkbox* {:id input-id
                     :data-id id
                     :checked checked
                     :disabled (nil? replacement)
                     :on-change on-toggle}]
      [:label {:for input-id :class (stl/css :component-label)}
       [:> token-value* {:type type :name name :value value}]]]
     [:label {:for input-id :class (stl/css :copies)}
      [:> text* {:as "span" :typography t/body-small} (dm/str uses)]]
     [:label {:for input-id :class (stl/css :component-label)}
      (if (some? replacement)
        [:> token-value* {:type type
                          :name (:name replacement)
                          :value (:value replacement)
                          :notes (cond-> []
                                   (:ambiguous? replacement)
                                   (conj (tr "workspace.libraries.swap.to-review"))

                                   (not checked)
                                   (conj (tr "workspace.libraries.swap.tokens-detached")))}]
        [:> text* {:as "span" :typography t/body-small :class (stl/css :to-review)}
         (tr "workspace.libraries.swap.tokens-detached")])]]))

(defn- library-label
  "The name of a library, with its active themes."
  [library themes]
  (cond-> (or (:name library) (tr "workspace.libraries.swap.missing-library"))
    (seq themes) (dm/str " · " (str/join ", " themes))))

(mf/defc tokens-section*
  "Whether the file takes its tokens from the new library, with the tokens
  applied in the file and those that replace them. A file has one source of
  tokens: those not ticked are no longer applied."
  {::mf/private true}
  [{:keys [items source target source-themes target-themes checked on-change
           selected on-toggle on-toggle-all]}]
  (let [tokens-lib (get-in target [:data :tokens-lib])
        has-tokens (and (some? tokens-lib) (not (ctob/empty-lib? tokens-lib)))
        lost       (count (remove #(contains? selected (:id %)) items))
        selectable (filter :replacement items)
        all?       (and (seq selectable) (every? #(contains? selected (:id %)) selectable))]
    (if has-tokens
      [:div {:class (stl/css :tokens)}
       [:> checkbox* {:id "replace-tokens"
                      :checked checked
                      :label (tr "workspace.libraries.swap.tokens-take" (:name target))
                      :on-change on-change}]
       (when (and checked (pos? lost))
         [:> text* {:as "p" :typography t/body-small :class (stl/css :to-review)}
          (tr "workspace.libraries.swap.tokens-lost" (c lost))])
       (when (and checked (seq items))
         [:ul {:class (stl/css :table)}
          [:li {:class (stl/css :table-header)}
           [:div {:class (stl/css :component)}
            [:> checkbox* {:id "replace-all-tokens"
                           :checked (boolean all?)
                           :disabled (empty? selectable)
                           :aria-label (tr "workspace.libraries.swap.select-all")
                           :on-change on-toggle-all}]
            [:label {:for "replace-all-tokens" :class (stl/css :header-label)}
             (library-label source source-themes)]]
           [:span {:class (stl/css :copies)}
            (tr "workspace.libraries.swap.uses-header")]
           [:span {:class (stl/css :header-label)} (library-label target target-themes)]]
          (for [[index item] (map-indexed vector items)]
            [:> token-row* {:key (:id item)
                            :item item
                            :index index
                            :checked (contains? selected (:id item))
                            :on-toggle on-toggle}])])]
      [:> text* {:as "p" :typography t/body-small :class (stl/css :component-detail)}
       (tr "workspace.libraries.swap.tokens-none" (:name target))])))

(mf/defc section-header*
  "The title of a part of the dialog, with its counts on the same line."
  {::mf/private true}
  [{:keys [title detail]}]
  [:div {:class (stl/css :section-header)}
   [:> text* {:as "h3" :typography t/headline-small :class (stl/css :section-title)}
    title]
   [:> text* {:as "span" :typography t/body-small :class (stl/css :section-detail)}
    detail]])

(defn- library-options
  "The options to choose one of `libraries`, sorted by label. A library
  that shares its name with another one also shows its project (from
  `projects`, by id), and its last change when it shares the project too."
  [libraries projects]
  (let [by-name      (group-by :name libraries)
        project-name (fn [{:keys [project-id]}]
                       (let [project (get projects project-id)]
                         (if (:is-default project)
                           (tr "labels.drafts")
                           (:name project))))
        label        (fn [& parts]
                       (str/join " · " (remove str/blank? parts)))]
    (->> libraries
         (map (fn [{:keys [id name project-id modified-at] :as library}]
                (let [same-name    (get by-name name)
                      same-project (filter #(= project-id (:project-id %)) same-name)]
                  {:id (dm/str id)
                   :label (cond
                            (= 1 (count same-name))
                            name

                            (= 1 (count same-project))
                            (label name (project-name library))

                            :else
                            (label name (project-name library) (ct/timeago modified-at)))})))
         (sort-by (comp str/lower :label)))))

(mf/defc replace-library-dialog
  {::mf/register modal/components
   ::mf/register-as :replace-library}
  [{:keys [file-id library-id origin]}]
  (let [linked-libraries (use-libraries file-id)
        shared-libraries (mf/deref refs/shared-files)
        file             (get linked-libraries file-id)

        team-id          (:id (mf/deref refs/team))

        libraries
        (mf/with-memo [linked-libraries shared-libraries]
          (->> (merge shared-libraries linked-libraries)
               (vals)
               (remove #(contains? #{file-id library-id} (:id %)))))

        ;; Only needed to tell apart libraries with the same name
        same-names?      (mf/with-memo [libraries]
                           (not= (count libraries)
                                 (count (into #{} (map :name) libraries))))
        projects*        (mf/use-state {})
        projects         (deref projects*)

        options
        (mf/with-memo [libraries projects]
          (into [{:id "none" :label (tr "workspace.libraries.swap.choose-library")}]
                (library-options libraries projects)))

        target-id*       (mf/use-state nil)
        target-id        (deref target-id*)
        linked?          (some? (get-in linked-libraries [target-id :data]))

        ;; A library not linked yet is only loaded, to look at its components:
        ;; it is linked when the replacement is done
        ;; Kept by id, so going back to a library already seen is instant
        ;; or `:failed` when it cannot be loaded
        previews*        (mf/use-state {})
        failed?          (and (not linked?)
                              (= :failed (get (deref previews*) target-id)))
        preview          (when-not (or linked? failed?)
                           (get (deref previews*) target-id))

        libraries
        (mf/with-memo [linked-libraries preview]
          (cond-> linked-libraries
            (some? preview) (assoc (:id preview) preview)))

        ;; What the searches depend on
        libraries-data   (use-libraries-data libraries)
        file-data        (get libraries-data file-id)

        source           (get libraries library-id)
        target           (or (get libraries target-id)
                             (get shared-libraries target-id))
        loaded?          (some? (get-in libraries [target-id :data]))

        search*          (mf/use-state "")
        search           (deref search*)

        items
        (mf/with-memo [file-data libraries-data library-id target-id loaded?]
          (when ^boolean loaded?
            (dwl/get-library-replacements file-data libraries-data library-id target-id)))

        ;; The components only used inside other copies follow them
        matches
        (mf/with-memo [items]
          (->> items
               (filter #(pos? (:copies %)))
               (sort-by (fn [item]
                          (cond
                            (nil? (:replacement item))     2
                            (clsw/safe-replacement? item)  0
                            :else                          1)))
               (map #(assoc % :id (:component-id %)))
               (vec)))

        visible
        (mf/with-memo [matches search]
          (filterv #(matches-search? search (:name %)) matches))

        assets
        (mf/with-memo [file-data libraries-data library-id target-id loaded?]
          (when ^boolean loaded?
            (-> (dwl/get-asset-replacements file-data libraries-data library-id target-id)
                (update-vals (fn [items]
                               (->> items
                                    (sort-by (juxt (comp nil? :replacement) #(str/lower (or (:name %) ""))))
                                    (vec)))))))

        visible-assets
        (mf/with-memo [assets search]
          (reduce-kv (fn [result asset-type items]
                       (assoc result asset-type
                              (filterv #(matches-search? search (asset-label asset-type (:name %) (:value %)))
                                       items)))
                     {}
                     assets))

        initial-colors
        (mf/with-memo [assets]
          (into #{} (comp (filter :replacement) (map :id)) (:colors assets)))

        initial-typographies
        (mf/with-memo [assets]
          (into #{} (comp (filter :replacement) (map :id)) (:typographies assets)))

        [selected-colors on-toggle-color selected-colors*]
        (use-selection initial-colors [target-id (row-ids (:colors assets))])

        [selected-typographies on-toggle-typography selected-typographies*]
        (use-selection initial-typographies [target-id (row-ids (:typographies assets))])

        on-toggle-all-colors
        (use-toggle-all selected-colors* (:colors visible-assets))

        on-toggle-all-typographies
        (use-toggle-all selected-typographies* (:typographies visible-assets))

        ;; The file takes its tokens from the old library
        tokens-source?   (= library-id (get-in file [:data :tokens-source]))
        tokens-lib       (get-in target [:data :tokens-lib])
        can-take-tokens? (and tokens-source?
                              (some? tokens-lib)
                              (not (ctob/empty-lib? tokens-lib)))
        token-items
        (mf/with-memo [file-data libraries-data library-id target-id loaded? tokens-source?]
          (when (and ^boolean loaded? tokens-source?)
            (dwl/get-token-replacements file-data libraries-data library-id target-id)))

        ;; A match by value is ticked only when it is the same in every theme
        initial-tokens
        (mf/with-memo [token-items]
          (into #{}
                (comp (filter :replacement)
                      (remove (comp :ambiguous? :replacement))
                      (map :id))
                token-items))

        [selected-tokens on-toggle-token selected-tokens*]
        (use-selection initial-tokens [target-id (row-ids token-items)])

        on-toggle-all-tokens
        (use-toggle-all selected-tokens* token-items)

        source-themes
        (mf/with-memo [file source]
          (dwl/get-active-theme-names (get-in source [:data :tokens-lib]) (get-in file [:data :tokens-status])))

        target-themes
        (mf/with-memo [target]
          (dwl/get-active-theme-names (get-in target [:data :tokens-lib]) (get-in target [:data :tokens-status])))

        tokens*          (mf/use-state true)
        tokens?          (and can-take-tokens? (deref tokens*))

        on-toggle-tokens
        (mf/use-fn #(swap! tokens* not))

        total
        (+ (count matches) (count (:colors assets)) (count (:typographies assets)))

        initial
        (mf/with-memo [matches]
          (into #{} (comp (filter clsw/safe-replacement?) (map :id)) matches))

        [selected on-toggle selected*]
        (use-selection initial [target-id (row-ids matches)])

        copies
        (->> matches
             (filter #(contains? selected (:id %)))
             (map :copies)
             (reduce + 0))

        ;; Keep the height while the next library loads, so the dialog does not jump
        content-ref      (mf/use-ref nil)
        min-height*      (mf/use-state nil)

        on-change
        (mf/use-fn
         (fn [value]
           (when-let [node (mf/ref-val content-ref)]
             (reset! min-height* (.-offsetHeight ^js node)))
           (reset! target-id* (uuid/parse* value))))

        on-search
        (mf/use-fn #(reset! search* %))

        on-toggle-all
        (mf/use-fn
         (mf/deps visible)
         (fn [event]
           (let [ids (into #{} (comp (filter :replacement) (map :id)) visible)]
             (if (dom/checked? (dom/get-target event))
               (swap! selected* set/union ids)
               (swap! selected* set/difference ids)))))

        on-accept
        (mf/use-fn
         (mf/deps file-id origin library-id target-id items selected preview assets
                  selected-colors selected-typographies tokens? token-items selected-tokens)
         (fn []
           (let [replacements (into {}
                                    (comp (filter :replacement)
                                          (filter #(or (zero? (:copies %))
                                                       (contains? selected (:component-id %))))
                                          (map (juxt :component-id :replacement)))
                                    items)
                 chosen       (fn [items selected]
                                (into {}
                                      (comp (filter #(contains? selected (:id %)))
                                            (map (juxt :id #(select-keys (:replacement %) [:library-id :id]))))
                                      items))
                 colors       (chosen (:colors assets) selected-colors)
                 typographies (chosen (:typographies assets) selected-typographies)]
             (st/emit! (dwl/replace-library file-id library-id target-id replacements
                                            :library preview
                                            :assets {:colors colors :typographies typographies}
                                            :tokens (when tokens?
                                                      (into {}
                                                            (keep (fn [{:keys [id name replacement]}]
                                                                    (when (and (some? replacement)
                                                                               (contains? selected-tokens id))
                                                                      [name (:name replacement)])))
                                                            token-items))))
             (close! file-id origin))))]

    (mf/with-effect [target-id linked?]
      (when (and (some? target-id) (not linked?)
                 (not (contains? (deref previews*) target-id)))
        (st/emit! (dwl/load-library-preview target-id
                                            #(swap! previews* assoc (:id %) %)
                                            #(swap! previews* assoc target-id :failed)))))

    (mf/with-effect [team-id same-names?]
      (when (and same-names? (some? team-id))
        (let [subs (->> (rp/cmd! :get-projects {:team-id team-id})
                        (rx/subs! #(reset! projects* (d/index-by :id %))))]
          #(rx/dispose! subs))))

    [:> dialog* {:title (tr "workspace.libraries.swap.title")
                 :file-id file-id
                 :origin origin
                 :accept-label (tr "workspace.libraries.swap.replace")
                 :accept-disabled (or (not loaded?)
                                      (and (empty? selected) (empty? selected-colors)
                                           (empty? selected-typographies) (not tokens?)))
                 :on-accept on-accept}
     [:> text* {:as "p" :typography t/body-medium}
      (tr "workspace.libraries.swap.description")]

     [:> select* {:options options
                  :has-portal true
                  :default-selected (if (some? target-id) (dm/str target-id) "none")
                  :on-change on-change}]

     [:div {:ref content-ref
            :class (stl/css :content)
            :style {:min-height (when-not ^boolean loaded? (deref min-height*))}}
      (cond
        (nil? target-id)
        nil

        failed?
        [:> text* {:as "p" :typography t/body-small :class (stl/css :not-found)}
         (tr "workspace.libraries.swap.load-failed")]

        (not loaded?)
        [:> text* {:as "p" :typography t/body-small}
         (tr "workspace.libraries.loading")]

        :else
        [:*
         (when (> total search-threshold)
           [:> search-bar* {:on-change on-search
                            :value search
                            :placeholder (tr "workspace.libraries.swap.search")
                            :icon-id i/search}])
         [:div {:class (stl/css :sections)}
          (when (seq matches)
            [:section {:class (stl/css :section)}
             [:> section-header* {:title (tr "workspace.libraries.swap.components-title")
                                  :detail (dm/str (tr "workspace.libraries.swap.found"
                                                      (count (filter :replacement matches))
                                                      (count matches))
                                                  " · "
                                                  (tr "workspace.libraries.swap.to-replace" (c copies)))}]
             [:> replacement-table* {:matches visible
                                     :file file
                                     :source source
                                     :target target
                                     :libraries libraries
                                     :selected selected
                                     :on-toggle on-toggle
                                     :on-toggle-all on-toggle-all}]])

          (for [[asset-type title selected on-toggle on-toggle-all]
                [[:colors (tr "workspace.libraries.swap.colors-title")
                  selected-colors on-toggle-color on-toggle-all-colors]
                 [:typographies (tr "workspace.libraries.swap.typographies-title")
                  selected-typographies on-toggle-typography on-toggle-all-typographies]]
                :let [items (get assets asset-type)]
                :when (seq items)]
            [:section {:class (stl/css :section) :key (d/name asset-type)}
             [:> section-header* {:title title
                                  :detail (tr "workspace.libraries.swap.found"
                                              (count (filter :replacement items))
                                              (count items))}]
             [:> asset-table* {:type asset-type
                               :items (get visible-assets asset-type)
                               :source source
                               :target target
                               :libraries libraries
                               :selected selected
                               :on-toggle on-toggle
                               :on-toggle-all on-toggle-all}]])

          (when tokens-source?
            [:section {:class (stl/css :section)}
             [:> text* {:as "h3" :typography t/headline-small :class (stl/css :section-title)}
              (tr "workspace.libraries.swap.tokens-title")]
             [:> tokens-section* {:items token-items
                                  :source source
                                  :target target
                                  :source-themes source-themes
                                  :target-themes target-themes
                                  :selected selected-tokens
                                  :on-toggle on-toggle-token
                                  :on-toggle-all on-toggle-all-tokens
                                  :checked tokens?
                                  :on-change on-toggle-tokens}]])

          (when (and (empty? matches) (empty? (:colors assets))
                     (empty? (:typographies assets)) (not tokens-source?))
            [:> text* {:as "p" :typography t/body-small}
             (tr "workspace.libraries.swap.nothing")])]])]]))

(defn use-missing-libraries
  "The libraries used in the file that are not available."
  [file-id]
  (let [libraries (use-libraries file-id)
        file      (get libraries file-id)]
    (mf/with-memo [file libraries]
      (clsw/get-missing-libraries file (dissoc libraries file-id)))))

(mf/defc missing-libraries*
  "The libraries used in the file that are not available, as
  `use-missing-libraries` gives them, to replace them."
  [{:keys [file-id missing]}]
  (let [shared-libraries (mf/deref refs/shared-files)

        on-reconnect
        (mf/use-fn
         (mf/deps file-id)
         (fn [event]
           (let [library-id (-> (dom/get-current-target event)
                                (dom/get-data "library-id")
                                (uuid/parse))]
             (st/emit! (dwl/link-file-to-library file-id library-id)))))

        on-replace
        (mf/use-fn
         (mf/deps file-id)
         (fn [event]
           (let [library-id (-> (dom/get-current-target event)
                                (dom/get-data "library-id")
                                (uuid/parse))]
             (modal/show! :replace-library {:file-id file-id
                                            :library-id library-id
                                            :origin :libraries}))))

        libraries        (use-libraries file-id)
        file             (get libraries file-id)
        current-page-id  (mf/deref refs/current-page-id)

        ;; The library whose list of pages is open
        menu*            (mf/use-state nil)

        show-shapes
        (mf/use-fn
         (fn [shapes]
           (reset! menu* nil)
           (st/emit! (modal/hide)
                     (dwl/select-copies shapes))))

        on-show
        (mf/use-fn
         (mf/deps missing show-shapes)
         (fn [event]
           (let [library-id (-> (dom/get-current-target event)
                                (dom/get-data "library-id")
                                (uuid/parse))
                 shapes     (:shapes (d/seek #(= library-id (:id %)) missing))]
             ;; On several pages, choose the page. The click must not reach the
             ;; menu, that would close it at once
             (if (> (count (into #{} (map :page-id) shapes)) 1)
               (do (dom/stop-propagation event)
                   (swap! menu* #(when (not= % library-id) library-id)))
               (show-shapes shapes)))))

        on-show-page
        (mf/use-fn
         (mf/deps missing show-shapes)
         (fn [event]
           (let [target     (dom/get-current-target event)
                 library-id (uuid/parse (dom/get-data target "library-id"))
                 page-id    (uuid/parse (dom/get-data target "page-id"))
                 shapes     (:shapes (d/seek #(= library-id (:id %)) missing))]
             (show-shapes (filterv #(= page-id (:page-id %)) shapes)))))

        on-close-menu
        (mf/use-fn #(reset! menu* nil))]

    (for [{:keys [id name copies colors typographies tokens? shapes]} missing
          ;; Still there but not linked anymore: it can be linked back
          :let [shared (get shared-libraries id)]]
      [:div {:class (stl/css :missing-library)
             :key (dm/str id)
             :data-testid "missing-library"}
       [:div
        [:> text* {:as "div" :typography t/body-medium :class (stl/css :missing-name)}
         (cond
           (some? name)   (tr "workspace.libraries.swap.missing-components" name)
           (some? shared) (tr "workspace.libraries.swap.not-linked" (:name shared))
           :else          (tr "workspace.libraries.swap.missing-library"))]
        [:> text* {:as "div" :typography t/body-small}
         (->> [(when (pos? copies) (tr "workspace.libraries.swap.copies" (c copies)))
               (when (pos? colors) (tr "workspace.libraries.swap.colors" (c colors)))
               (when (pos? typographies) (tr "workspace.libraries.swap.typographies" (c typographies)))
               (when tokens? (tr "workspace.libraries.swap.tokens-source"))
               (let [pages (count (into #{} (map :page-id) shapes))]
                 (when (> pages 1)
                   (tr "workspace.libraries.swap.pages" (c pages))))]
              (remove nil?)
              (str/join " · "))]]
       [:div {:class (stl/css :missing-actions)}
        (when (seq shapes)
          [:div {:class (stl/css :show-wrapper)}
           [:> button* {:variant "ghost"
                        :type "button"
                        :data-library-id (dm/str id)
                        :on-click on-show}
            (tr "workspace.libraries.swap.show")]
           [:> dropdown-menu* {:show (= id (deref menu*))
                               :on-close on-close-menu
                               :class (stl/css :pages-menu)}
            ;; The current page first
            (for [[page-id count] (->> (frequencies (map :page-id shapes))
                                       (sort-by (fn [[page-id]]
                                                  [(not= page-id current-page-id)
                                                   (d/index-of (get-in file [:data :pages]) page-id)])))]
              [:> dropdown-menu-item* {:key (dm/str page-id)
                                       :class (stl/css-case :pages-menu-item true
                                                            :current-page (= page-id current-page-id))
                                       :data-library-id (dm/str id)
                                       :data-page-id (dm/str page-id)
                                       :on-click on-show-page}
               [:span {:class (stl/css :page-name)}
                (get-in file [:data :pages-index page-id :name])]
               [:span {:class (stl/css :page-count)} (dm/str count)]])]])
        [:> button* {:variant "secondary"
                     :type "button"
                     :data-library-id (dm/str id)
                     :on-click on-replace}
         (tr "workspace.libraries.swap.replace")]
        (when (and (nil? name) (some? shared))
          [:> button* {:variant "primary"
                       :type "button"
                       :data-library-id (dm/str id)
                       :on-click on-reconnect}
           (tr "workspace.libraries.swap.reconnect")])]])))

;; --- Detached copies

(def ^:private attach-similarity
  "From this similarity, a detached copy looks the same as its component."
  0.95)

(mf/defc attach-row*
  {::mf/private true}
  [{:keys [item file libraries checked on-toggle]}]
  (let [{:keys [id name page-id detail replacement]} item
        input-id (dm/str "attach-" id)]
    [:li {:class (stl/css :table-row) :on-click on-row-click :data-testid "detached"}
     [:div {:class (stl/css :component)}
      [:> checkbox* {:id input-id
                     :data-id (dm/str id)
                     :checked checked
                     :disabled (nil? replacement)
                     :on-change on-toggle}]
      [:label {:for input-id :class (stl/css :component-label)}
       [:> component-preview* {:file file :sample {:page-id page-id :id id}}]
       [:div {:class (stl/css :component-text)}
        [:> text* {:as "span" :typography t/body-small :class (stl/css :component-name)}
         name]
        [:> text* {:as "span" :typography t/body-small :class (stl/css :component-detail)}
         detail]]]]
     [:label {:for input-id :class (stl/css :arrow)}
      [:> icon* {:icon-id i/arrow-right :size "s"}]]
     (if (some? replacement)
       (let [library (get libraries (:library-id replacement))]
         [:label {:for input-id :class (stl/css :component-label)}
          [:> component-preview* {:library library
                                  :component-id (:component-id replacement)}]
          [:div {:class (stl/css :component-text)}
           [:> text* {:as "span" :typography t/body-small :class (stl/css :component-name)}
            (:name replacement)]
           [:> text* {:as "span" :typography t/body-small :class (stl/css :component-detail)}
            (:name library)]]])
       [:> text* {:as "span" :typography t/body-small :class (stl/css :not-found)}
        (tr "workspace.libraries.swap.not-found")])]))

(mf/defc attach-table*
  "The boards that look like detached copies, each with the component to make
  it a copy of again, to tick those to attach."
  {::mf/private true}
  [{:keys [matches file libraries selected on-toggle on-toggle-all]}]
  (let [selectable (filter :replacement matches)
        all?       (and (seq selectable)
                        (every? #(contains? selected (:id %)) selectable))]
    [:ul {:class (stl/css :table)}
     [:li {:class (stl/css :table-header)}
      [:div {:class (stl/css :component)}
       [:> checkbox* {:id "attach-all"
                      :checked (boolean all?)
                      :disabled (empty? selectable)
                      :aria-label (tr "workspace.libraries.swap.select-all")
                      :on-change on-toggle-all}]
       [:label {:for "attach-all" :class (stl/css :header-label)}
        (tr "workspace.libraries.attach.detached-header")]]
      [:span]
      [:span {:class (stl/css :header-label)}
       (tr "workspace.libraries.attach.component-header")]]
     (for [{:keys [id] :as item} matches]
       [:> attach-row* {:key (dm/str id)
                        :item item
                        :file file
                        :libraries libraries
                        :checked (contains? selected id)
                        :on-toggle on-toggle}])]))

(mf/defc attach-copies-dialog
  {::mf/register modal/components
   ::mf/register-as :attach-copies}
  [{:keys [file-id origin]}]
  (let [libraries      (use-libraries file-id)
        file           (get libraries file-id)
        libraries-data (use-libraries-data libraries)
        file-data      (get libraries-data file-id)

        matches
        (mf/with-memo [file-data libraries-data]
          (->> (dwl/get-detached-copies file-data libraries-data)
               (mapv (fn [{:keys [shape-id page-id] :as item}]
                       (assoc item
                              :id shape-id
                              :detail (get-in file [:data :pages-index page-id :name]))))))

        ;; The most used first
        assets
        (mf/with-memo [file-data libraries-data]
          (-> (dwl/get-detached-assets file-data libraries-data)
              (update-vals #(->> % (sort-by :uses >) (vec)))))

        ;; Those that look the same as their component are ticked
        initial
        (mf/with-memo [matches]
          (into #{}
                (comp (filter #(>= (get-in % [:replacement :similarity] 0) attach-similarity))
                      (map :id))
                matches))

        ;; A value that several assets have may be there by chance
        initial-assets
        (fn [items]
          (into #{} (comp (remove :ambiguous?) (map :id)) items))

        initial-colors
        (mf/with-memo [assets] (initial-assets (:colors assets)))

        initial-typographies
        (mf/with-memo [assets] (initial-assets (:typographies assets)))

        [selected on-toggle selected*]
        (use-selection initial (row-ids matches))

        [selected-colors on-toggle-color selected-colors*]
        (use-selection initial-colors (row-ids (:colors assets)))

        [selected-typographies on-toggle-typography selected-typographies*]
        (use-selection initial-typographies (row-ids (:typographies assets)))

        on-toggle-all
        (use-toggle-all selected* matches)

        on-toggle-all-colors
        (use-toggle-all selected-colors* (:colors assets))

        on-toggle-all-typographies
        (use-toggle-all selected-typographies* (:typographies assets))

        total
        (+ (count selected) (count selected-colors) (count selected-typographies))

        on-accept
        (mf/use-fn
         (mf/deps file-id origin matches assets selected selected-colors selected-typographies)
         (fn []
           (let [chosen (fn [items selected]
                          (into {}
                                (comp (filter #(contains? selected (:id %)))
                                      (map (juxt :key #(select-keys (:replacement %) [:library-id :id]))))
                                items))]
             (st/emit! (dwl/attach-copies file-id
                                          (filterv #(contains? selected (:id %)) matches)
                                          {:colors (chosen (:colors assets) selected-colors)
                                           :typographies (chosen (:typographies assets) selected-typographies)})))
           (close! file-id origin)))

        nothing?
        (and (empty? matches) (empty? (:colors assets)) (empty? (:typographies assets)))]

    [:> dialog* {:title (tr "workspace.libraries.attach.title")
                 :file-id file-id
                 :origin origin
                 :accept-label (tr "workspace.libraries.attach.accept")
                 :accept-disabled (zero? total)
                 :on-accept (when-not nothing? on-accept)}
     (if nothing?
       [:> text* {:as "p" :typography t/body-medium}
        (tr "workspace.libraries.attach.empty")]
       [:*
        [:> text* {:as "p" :typography t/body-medium}
         (tr "workspace.libraries.attach.description")]
        [:div {:class (stl/css :sections)}
         (when (seq matches)
           [:section {:class (stl/css :section)}
            [:> text* {:as "h3" :typography t/headline-small :class (stl/css :section-title)}
             (tr "workspace.libraries.swap.components-title")]
            [:> attach-table* {:matches matches
                               :file file
                               :libraries libraries
                               :selected selected
                               :on-toggle on-toggle
                               :on-toggle-all on-toggle-all}]])

         (for [[asset-type title selected on-toggle on-toggle-all]
               [[:colors (tr "workspace.libraries.swap.colors-title")
                 selected-colors on-toggle-color on-toggle-all-colors]
                [:typographies (tr "workspace.libraries.swap.typographies-title")
                 selected-typographies on-toggle-typography on-toggle-all-typographies]]
               :let [items (get assets asset-type)]
               :when (seq items)]
           [:section {:class (stl/css :section) :key (d/name asset-type)}
            [:> text* {:as "h3" :typography t/headline-small :class (stl/css :section-title)}
             title]
            [:> asset-table* {:type asset-type
                              :items items
                              :source-label (tr "workspace.libraries.attach.detached-header")
                              :target-label (tr "workspace.libraries.attach.library-header")
                              :libraries libraries
                              :selected selected
                              :on-toggle on-toggle
                              :on-toggle-all on-toggle-all}]])]])]))
