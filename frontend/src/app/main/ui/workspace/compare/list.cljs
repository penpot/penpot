;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.compare.list
  "The left sidebar of the compare mode. Comparing, it lists the changes
  of the branch or the ones main has, by page and board, with the
  checkbox that leaves each one out. Resolving, it lists the conflicts
  with the ones that wait for a choice first."
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data.macros :as dm]
   [app.main.data.workspace.branches :as dwb]
   [app.main.data.workspace.compare :as dwcp]
   [app.main.store :as st]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.heading :refer [heading*]]
   [app.main.ui.ds.layout.tab-switcher :refer [tab-switcher*]]
   [app.main.ui.ds.product.empty-state :refer [empty-state*]]
   [app.main.ui.ds.product.filter-chip :refer [filter-chip*]]
   [app.main.ui.ds.product.tag :refer [tag*]]
   [app.main.ui.workspace.compare.common :as cc]
   [app.main.ui.workspace.sidebar.branch-compare.common :as brc]
   [app.main.ui.workspace.sidebar.branch-compare.list :as brli]
   [app.util.dom :as dom]
   [app.util.i18n :refer [tr]]
   [rumext.v2 :as mf]))

(defn- on-select
  [item-key]
  (st/emit! (dwcp/toggle-selected item-key)))

(defn- on-hover
  "The row under the pointer, from wherever in it the pointer is; none
  between rows."
  [event]
  (let [row (.closest ^js (dom/get-target event) "[data-item-key]")]
    (st/emit! (dwcp/set-hovered (some-> row (dom/get-data "item-key")) :list))))

(defn- on-leave
  [_]
  (st/emit! (dwcp/set-hovered nil :list)))

(defn- on-fold
  [id]
  (st/emit! (dwcp/toggle-group id)))

(defn- on-toggle
  [change-keys include?]
  (st/emit! (dwb/toggle-diff-excluded change-keys include?)))

(defn- on-direction
  [id]
  (st/emit! (dwcp/set-direction (keyword id))))

(defn- on-filter
  [event]
  (st/emit! (dwcp/set-filter (-> (dom/get-current-target event)
                                 (dom/get-data "filter")
                                 (keyword)))))

(mf/defc header*
  "The title of the list, the tag that says the canvas takes no edits
  here and, with `on-export`, the button that downloads the diff."
  {::mf/private true}
  [{:keys [title on-export]}]
  [:div {:class (stl/css :header)}
   [:> heading* {:level 2 :typography t/headline-small :class (stl/css :title)} title]
   (when on-export
     [:> icon-button* {:variant "ghost"
                       :icon i/download
                       :aria-label (tr "workspace.branches.compare.export")
                       :on-click on-export}])
   ;; the same badge the pages panel shows on a file that takes no edits
   [:> tag* {:variant "pill" :icon i/lock}
    (tr "labels.view-only")]])

(defn- filter-label
  [id counts]
  (dm/str (case id
            :all        (tr "labels.all")
            :since-review (tr "workspace.compare.filter.since-review")
            :added      (tr "workspace.compare.filter.added")
            :modified   (tr "workspace.compare.filter.modified")
            :deleted    (tr "workspace.compare.filter.deleted")
            :conflict   (tr "workspace.compare.filter.conflicts")
            :not-viewed (tr "workspace.compare.filter.not-viewed")
            :left-out   (tr "workspace.branches.compare.row.left-out"))
          " (" (get counts id 0) ")"))

(mf/defc filters*
  "The chips that keep part of the list. A chip shows only when it
  tells the changes apart, the one in use always; with none to show the
  row goes."
  {::mf/private true}
  [{:keys [counts selected]}]
  (when-let [shown (not-empty (brc/shown-filters counts selected))]
    [:div {:class (stl/css :filters)}
     (for [id shown]
       [:> filter-chip* {:key (name id)
                         :label (filter-label id counts)
                         :is-selected (= selected id)
                         :data-filter (name id)
                         :on-click on-filter}])]))

(defn- on-show-all
  [_]
  (st/emit! (dwcp/set-filter :all)))

(mf/defc filter-empty*
  "What the list says when the filter in use keeps nothing, with the
  way back to every change."
  {::mf/private true}
  [{:keys [active]}]
  [:div {:class (stl/css :filter-empty)}
   [:> empty-state* {:icon (if (= active :not-viewed) i/tick i/filter)
                     :text (case active
                             :not-viewed   (tr "workspace.compare.filter.empty-not-viewed")
                             :since-review (tr "workspace.compare.filter.empty-since-review")
                             (tr "workspace.compare.filter.empty"))}]
   [:> button* {:variant "secondary" :class (stl/css :show-all) :on-click on-show-all}
    (tr "workspace.compare.filter.show-all")]])

(defn- tab-label
  "The label of a direction tab, with how many changes it lists once that
  is known."
  [label total]
  (if (some? total)
    (tr "workspace.compare.tab-count" label total)
    label))

(mf/defc changes*
  "The changes of the direction shown, under the tabs that switch it."
  {::mf/private true}
  [{:keys [comparison]}]
  (let [{:keys [mode status incoming model selected excluded viewed copies]} comparison
        counts    (:counts mode)
        direction (if incoming :source->branch :branch->source)
        tabs      (mf/with-memo [counts]
                    [{:id "branch->source"
                      :label (tab-label (tr "workspace.compare.direction.branch")
                                        (get counts :branch->source))}
                     {:id "source->branch"
                      :label (tab-label (tr "workspace.compare.direction.main")
                                        (get counts :source->branch))}])
        follows   (mf/with-memo [copies]
                    (brc/copy-follow-counts copies))]
    [:> tab-switcher* {:tabs tabs
                       :selected (name direction)
                       :on-change on-direction
                       :scrollable-panel true
                       :class (stl/css :tabs)}
     (cond
       (= status :error)
       [:div {:class (stl/css :empty)}
        [:> empty-state* {:icon i/triangle-alert :text (tr "workspace.branches.compare.error")}]]

       (not= status :loaded)
       [:div {:class (stl/css :empty)}
        [:> empty-state* {:icon i/git-compare-arrows :text (tr "workspace.branches.compare.loading")}]]

       (empty? (:items model))
       [:div {:class (stl/css :empty)}
        [:> empty-state* {:icon i/git-branch
                          :text (if incoming
                                  (tr "workspace.compare.empty-main")
                                  (tr "workspace.branches.compare.empty"))}]]

       :else
       [:div {:class (stl/css :content)}
        [:> filters* {:counts (:counts model) :selected (:filter mode)}]
        (if (empty? (:rows model))
          [:> filter-empty* {:active (:filter mode)}]
          [:div {:class (stl/css :rows)}
           [:> brli/change-list* {:model model
                                  :incoming incoming
                                  :follow-counts follows
                                  :selected selected
                                  :excluded excluded
                                  :viewed viewed
                                  :collapsed (:collapsed mode)
                                  :on-select on-select
                                  :on-toggle on-toggle
                                  :on-fold on-fold}]])])]))

(mf/defc decisions*
  "The conflicts to resolve, under the buttons that decide at once the
  ones the user did not pick by hand."
  {::mf/private true}
  [{:keys [comparison]}]
  (let [{:keys [mode conflicts selected resolutions by-hand branch]} comparison
        entries     (:conflicts conflicts)
        total       (count entries)
        picked?     (some #(contains? by-hand (:id %)) entries)
        open?       (mf/with-memo [entries by-hand]
                      (brc/rest-open? entries by-hand))
        on-main     (mf/use-fn (mf/deps comparison) #(cc/keep-rest comparison :source))
        on-branch   (mf/use-fn (mf/deps comparison) #(cc/keep-rest comparison :branch))]
    (if (zero? total)
      [:div {:class (stl/css :empty)}
       [:> empty-state* {:icon i/git-merge :text (tr "workspace.branches.conflicts.empty")}]]
      [:div {:class (stl/css :content :is-scrollable)}
       ;; deciding them all at once only means something with more than
       ;; one decision
       (when (> total 1)
         [:div {:class (stl/css :bulk)}
          [:> button* {:variant "secondary"
                       :class (stl/css :bulk-action)
                       :disabled (not open?)
                       :on-click on-main}
           (if picked?
             (tr "workspace.branches.resolve.keep-rest-main")
             (tr "workspace.branches.resolve.keep-all-main"))]
          [:> button* {:variant "secondary"
                       :class (stl/css :bulk-action)
                       :disabled (not open?)
                       :on-click on-branch}
           (if picked?
             (tr "workspace.branches.resolve.keep-rest-branch")
             (tr "workspace.branches.resolve.keep-all-branch"))]])
       [:div {:class (stl/css :rows)}
        [:> brli/conflict-list* {:model conflicts
                                 :resolutions resolutions
                                 :branch-name (:name branch)
                                 :selected selected
                                 :collapsed (:collapsed mode)
                                 :on-select on-select
                                 :on-fold on-fold}]]])))

(mf/defc compare-list*
  [{:keys [class]}]
  (let [comparison (cc/use-comparison)
        resolving? (= :resolve (:phase comparison))
        on-export  (mf/use-fn (mf/deps comparison) #(cc/export-diff comparison))
        node-ref   (mf/use-ref nil)
        hovered    (:hovered comparison)
        ;; the row of the layer under the pointer, on the canvas
        pointed    (when (= :canvas (:hovered-from comparison)) hovered)]

    ;; that row comes into sight
    (mf/with-effect [pointed]
      (when (some? pointed)
        (some-> (mf/ref-val node-ref)
                (.querySelector (dm/str "[data-item-key=\"" pointed "\"]"))
                (.scrollIntoView #js {:block "nearest"}))))

    [:div {:class [class (stl/css :compare-list)]
           :ref node-ref
           :on-pointer-over on-hover
           :on-pointer-leave on-leave}
     [:> (mf/provider brli/pointed-row) {:value pointed}
      [:> header* {:title (if resolving?
                            (tr "workspace.compare.decisions"
                                (count (get-in comparison [:conflicts :conflicts])))
                            (tr "workspace.compare.changes"))
                   :on-export (when (= :loaded (:status comparison)) on-export)}]
      (if resolving?
        [:> decisions* {:comparison comparison}]
        [:> changes* {:comparison comparison}])]]))
