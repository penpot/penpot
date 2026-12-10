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
   [app.common.types.components-list :as ctkl]
   [app.common.types.file :as ctf]
   [app.common.uuid :as uuid]
   [app.main.data.modal :as modal]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.refs :as refs]
   [app.main.render :refer [component-svg]]
   [app.main.store :as st]
   [app.main.ui.components.dropdown-menu :refer [dropdown-menu* dropdown-menu-item*]]
   [app.main.ui.components.search-bar :refer [search-bar*]]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.controls.checkbox :refer [checkbox*]]
   [app.main.ui.ds.controls.select :refer [select*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.heading :refer [heading*]]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.main.ui.workspace.sidebar.assets.common :as cmm]
   [app.util.dom :as dom]
   [app.util.i18n :refer [c tr]]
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

(defn- matches-search?
  [search label]
  (or (str/blank? search)
      (str/includes? (str/lower (or label "")) (str/lower (str/trim search)))))

(mf/defc section-header*
  "The title of a part of the dialog, with its counts on the same line."
  {::mf/private true}
  [{:keys [title detail]}]
  [:div {:class (stl/css :section-header)}
   [:> text* {:as "h3" :typography t/headline-small :class (stl/css :section-title)}
    title]
   [:> text* {:as "span" :typography t/body-small :class (stl/css :section-detail)}
    detail]])

(mf/defc replace-library-dialog
  {::mf/register modal/components
   ::mf/register-as :replace-library}
  [{:keys [file-id library-id origin]}]
  (let [linked-libraries (use-libraries file-id)
        shared-libraries (mf/deref refs/shared-files)
        file             (get linked-libraries file-id)

        options
        (mf/with-memo [linked-libraries shared-libraries]
          (->> (merge shared-libraries linked-libraries)
               (vals)
               (remove #(contains? #{file-id library-id} (:id %)))
               (map (fn [{:keys [id name]}] {:id (dm/str id) :label name}))
               (sort-by (comp str/lower :label))
               (into [{:id "none" :label (tr "workspace.libraries.swap.choose-library")}])))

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

        total
        (count matches)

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
         (mf/deps file-id origin library-id target-id items selected preview)
         (fn []
           (let [replacements (into {}
                                    (comp (filter :replacement)
                                          (filter #(or (zero? (:copies %))
                                                       (contains? selected (:component-id %))))
                                          (map (juxt :component-id :replacement)))
                                    items)]
             (st/emit! (dwl/replace-library file-id library-id target-id replacements
                                            :library preview))
             (close! file-id origin))))]

    (mf/with-effect [target-id linked?]
      (when (and (some? target-id) (not linked?)
                 (not (contains? (deref previews*) target-id)))
        (st/emit! (dwl/load-library-preview target-id
                                            #(swap! previews* assoc (:id %) %)
                                            #(swap! previews* assoc target-id :failed)))))

    [:> dialog* {:title (tr "workspace.libraries.swap.title")
                 :file-id file-id
                 :origin origin
                 :accept-label (tr "workspace.libraries.swap.replace")
                 :accept-disabled (or (not loaded?) (empty? selected))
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

          (when (empty? matches)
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

    (for [{:keys [id name copies shapes]} missing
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
