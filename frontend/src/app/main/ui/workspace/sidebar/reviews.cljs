;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.sidebar.reviews
  "The reviews dialog: the merges into main, each with who made it, when
  and the comment left with it, and the branch reviews of
  the file. It follows the all-branches dialog: tabs with their counts,
  a search box and one list per tab."
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data.macros :as dm]
   [app.common.time :as ct]
   [app.main.data.modal :as modal]
   [app.main.data.workspace.branch-reviews :as dwbr]
   [app.main.data.workspace.branches :as dwb]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.buttons.link-button :refer [link-button*]]
   [app.main.ui.ds.controls.input :refer [input*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.main.ui.ds.layout.menu :refer [menu* menu-item*]]
   [app.main.ui.ds.layout.modal :refer [modal* modal-header* modal-content*]]
   [app.main.ui.ds.layout.tab-switcher :refer [tab-switcher*]]
   [app.main.ui.ds.product.avatar :refer [avatar*]]
   [app.main.ui.ds.product.branch-pill :refer [branch-pill*]]
   [app.main.ui.ds.product.empty-state :refer [empty-state*]]
   [app.main.ui.workspace.sidebar.branch-compare.common :as brc]
   [app.main.ui.workspace.sidebar.branch-reviews :as brui :refer [review-state-badge*]]
   [app.util.dom :as dom]
   [app.util.i18n :refer [tr]]
   [app.util.keyboard :as kbd]
   [cuerdas.core :as str]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(def ^:private merges
  (l/derived :workspace-branch-merges st/state))

(defn- matches?
  "Whether any of `values` contains the search text, ignoring case. An
  empty search matches everything."
  [filter-v values]
  (or (str/blank? filter-v)
      (let [needle (str/lower filter-v)]
        (some #(str/includes? (str/lower (or % "")) needle) values))))

;; --- Shared pieces

(mf/defc clamped-text*
  "A text of any length shown on two lines at most. When it does not fit,
  a \"See more\" link shows the rest and \"See less\" folds it back. The
  link is a button of its own, so it never acts on the entry around it."
  {::mf/private true}
  [{:keys [text]}]
  (let [text-ref   (mf/use-ref nil)
        expanded*  (mf/use-state false)
        expanded?  (deref expanded*)
        overflow*  (mf/use-state false)
        overflow?  (deref overflow*)

        on-toggle
        (mf/use-fn
         (fn [event]
           (dom/stop-propagation event)
           (swap! expanded* not)))]

    ;; measured only while folded: unfolded, the text always fits
    (mf/with-effect [text expanded?]
      (when-not expanded?
        (when-let [node (mf/ref-val text-ref)]
          (let [measure  #(reset! overflow* (> (.-scrollHeight node) (.-clientHeight node)))
                observer (js/ResizeObserver. measure)]
            (measure)
            (.observe observer node)
            #(.disconnect observer)))))

    [:div {:class (stl/css :clamped)}
     [:p {:ref text-ref
          :class (stl/css-case :clamped-text true
                               :is-folded (not expanded?))}
      text]
     (when (or overflow? expanded?)
       [:> link-button* {:class (stl/css :see-more)
                         :aria-expanded expanded?
                         :on-click on-toggle}
        (if expanded?
          (tr "workspace.branches.reviews.see-less")
          (tr "workspace.branches.reviews.see-more"))])]))

(mf/defc entry-date*
  "When something happened, as time ago, with the full date on hover."
  {::mf/private true}
  [{:keys [date]}]
  (when date
    (let [date (ct/inst date)]
      [:time {:class (stl/css :entry-date)
              :date-time (ct/format-inst date :iso)
              :title (brc/date-time date)}
       (ct/timeago date)])))

(mf/defc route*
  "The branch the changes come from and main, where they land."
  {::mf/private true}
  [{:keys [branch-name is-review]}]
  [:div {:class (stl/css :entry-route)}
   [:> branch-pill* {:label (or branch-name "—")
                     :is-review is-review}]
   [:> i/icon* {:icon-id i/arrow-right
                :size "s"
                :class (stl/css :entry-route-arrow)}]
   [:> branch-pill* {:label (tr "workspace.branches.main")
                     :is-main true}]])

(mf/defc author*
  "The profile behind an entry: its avatar beside its name, as a row of
  the branches dialog shows who made a branch. A profile that left the
  team is no longer among the team's profiles and shows as unknown."
  {::mf/private true}
  [{:keys [profile]}]
  [:div {:class (stl/css :entry-author)}
   (if profile
     [:> avatar* {:profile profile
                  :variant "S"
                  :class (stl/css :entry-avatar)}]
     [:div {:class (stl/css :entry-avatar :entry-avatar-unknown)}
      [:> i/icon* {:icon-id i/user :size "s"}]])
   [:span {:class (stl/css :entry-author-name)}
    (or (:fullname profile) (tr "workspace.branches.reviews.unknown-author"))]])

(mf/defc entry-icon*
  "The kind of an entry, in the tile the rows of the branches dialog open
  with: a review, a merge or an apply."
  {::mf/private true}
  [{:keys [icon]}]
  [:div {:class (stl/css :entry-icon)}
   [:> i/icon* {:icon-id icon}]])

;; --- Merges

(mf/defc merge-entry*
  {::mf/private true}
  [{:keys [merge profiles]}]
  (let [author (get profiles (:merged-by merge))
        apply? (= "apply" (:kind merge))]
    [:li {:class (stl/css :entry)}
     ;; an apply brought the changes in and kept the branch open
     [:> entry-icon* {:icon (if apply? i/git-branch i/git-merge)}]
     [:div {:class (stl/css :entry-body)}
      [:span {:class (stl/css :entry-title)}
       (if apply?
         (tr "workspace.branches.reviews.applied")
         (tr "workspace.branches.reviews.merged"))]
      [:> author* {:profile author}]
      [:div {:class (stl/css :entry-meta)}
       [:> route* {:branch-name (:branch-name merge)}]]
      ;; the merge accepted a branch review: name it, it may be gone by now
      (when-let [title (:review-title merge)]
        [:div {:class (stl/css :entry-review)}
         [:> i/icon* {:icon-id i/git-pull-request-arrow :size "s"}]
         [:span {:class (stl/css :entry-review-title)}
          (tr "workspace.branches.reviews.from-review" title)]])]
     [:div {:class (stl/css :entry-aside)}
      [:> entry-date* {:date (:created-at merge)}]]
     ;; the comment takes the whole width under the title and the date
     [:div {:class (stl/css :entry-card)}
      (if (str/blank? (:comment merge))
        [:> text* {:as "p" :typography t/body-medium :class (stl/css :entry-no-comment)}
         (tr "workspace.branches.reviews.no-comment")]
        [:> clamped-text* {:text (:comment merge)}])]]))

;; --- Branch reviews

(mf/defc design-review-entry*
  "A branch review: the entry opens it while it is open; a finished one
  (merged or closed) can no longer be opened, so the entry shows its
  details instead. Its options menu shows the details of every review and
  reopens a closed one for its author or a team admin, as the details
  dialog does."
  {::mf/private true}
  [{:keys [pr profiles]}]
  (let [pr      (brui/use-live-verdicts pr)
        author  (get profiles (:created-by pr))
        profile (mf/deref refs/profile)
        team    (mf/deref refs/team)
        open?   (= "open" (:status pr))
        closed? (= "closed" (:status pr))
        can-reopen? (and closed?
                         (or (= (:created-by pr) (:id profile))
                             (boolean (get-in team [:permissions :is-admin]))))

        ;; each entry keeps its own menu state: the DS menu closes every
        ;; other open menu by itself when one opens
        menu-open*     (mf/use-state false)
        menu-open?     (deref menu-open*)
        on-toggle-menu (mf/use-fn #(swap! menu-open* not))
        on-menu-change (mf/use-fn #(reset! menu-open* %))

        on-menu-action
        (mf/use-fn
         (mf/deps pr)
         (fn [action]
           (case action
             "details" (modal/show! :branch-review-info {:pr pr})
             "reopen"  (st/emit! (dwbr/reopen-branch-review (:id pr)))
             nil)))

        on-open
        (mf/use-fn
         (mf/deps pr open?)
         (fn [_]
           (if open?
             (st/emit! (modal/hide)
                       (dwbr/open-branch-review pr))
             (modal/show! :branch-review-info {:pr pr}))))

        on-key-down
        (mf/use-fn
         (mf/deps on-open)
         (fn [event]
           (when (or (kbd/enter? event) (kbd/space? event))
             (dom/prevent-default event)
             (on-open event))))]

    [:li {:class (stl/css :entry :is-clickable)
          :role "button"
          :tab-index 0
          :title (if open?
                   (tr "workspace.branch-review.actions.open-review")
                   (tr "workspace.branch-review.menu.review-details"))
          :on-click on-open
          :on-key-down on-key-down}
     [:> entry-icon* {:icon i/git-pull-request-arrow}]
     [:div {:class (stl/css :entry-body)}
      [:span {:class (stl/css :entry-title)} (:title pr)]
      [:> author* {:profile author}]
      [:div {:class (stl/css :entry-meta)}
       [:> route* {:branch-name (:branch-name pr) :is-review open?}]
       ;; an open review is marked as in every list of branches; a
       ;; finished one says how it ended
       (if open?
         [:> brui/review-pill* {:pr pr}]
         [:> review-state-badge* {:pr pr}])]]
     ;; the entry opens the review on click and on Enter: neither the
     ;; menu, its trigger nor its items (portaled, but still in this
     ;; React tree) may reach it
     [:div {:class (stl/css :entry-aside)
            :on-click dom/stop-propagation
            :on-key-down dom/stop-propagation}
      [:> entry-date* {:date (:created-at pr)}]
      [:> menu* {:is-open menu-open?
                 :on-open-change on-menu-change
                 :on-action on-menu-action
                 :placement "bottom end"
                 :trigger
                 (mf/html
                  [:> icon-button* {:variant "ghost"
                                    :icon i/menu
                                    :aria-label (tr "labels.options")
                                    :aria-pressed menu-open?
                                    :on-click on-toggle-menu}])}
       [:> menu-item* {:id "details"}
        (tr "workspace.branch-review.menu.review-details")]
       (when can-reopen?
         [:> menu-item* {:id "reopen"}
          (tr "workspace.branch-review.actions.reopen")])]]
     ;; the description takes the whole width under the title and the date
     (when-not (str/blank? (:description pr))
       [:div {:class (stl/css :entry-card)}
        [:> clamped-text* {:text (:description pr)}]])]))

;; --- Dialog

(mf/defc list-state*
  "What a tab shows while its list is not there: loading, a failure with
  a retry, or an empty list."
  {::mf/private true}
  [{:keys [status icon empty-text on-retry]}]
  (case status
    :loading
    [:div {:class (stl/css :reviews-empty) :role "status"}
     [:> empty-state* {:icon i/git-pull-request-arrow
                       :text (tr "workspace.branches.reviews.loading")}]]

    :error
    [:div {:class (stl/css :reviews-empty) :role "alert"}
     [:> empty-state* {:icon i/triangle-alert
                       :text (tr "workspace.branches.reviews.error")}]
     [:> button* {:variant "secondary"
                  :icon i/reload
                  :on-click on-retry}
      (tr "labels.retry")]]

    [:div {:class (stl/css :reviews-empty)}
     [:> empty-state* {:icon icon :text empty-text}]]))

(mf/defc reviews-dialog*
  {::mf/register modal/components
   ::mf/register-as :branch-reviews}
  []
  (let [merges-state (mf/deref merges)
        prs-state    (mf/deref refs/branch-reviews)
        profiles     (mf/deref refs/profiles)
        prs-enabled? (dwbr/enabled?)

        tab*      (mf/use-state "merges")
        tab       (deref tab*)
        filter*   (mf/use-state "")
        filter-v  (deref filter*)

        all-merges (:data merges-state)
        all-prs    (when prs-enabled? (:data prs-state))

        ;; the search reads what each entry shows: the branch, the
        ;; people and the texts
        shown-merges
        (mf/with-memo [all-merges filter-v profiles]
          (filterv #(matches? filter-v [(:branch-name %)
                                        (:comment %)
                                        (:review-title %)
                                        (get-in profiles [(:merged-by %) :fullname])])
                   all-merges))

        shown-prs
        (mf/with-memo [all-prs filter-v profiles]
          (filterv #(matches? filter-v [(:title %)
                                        (:description %)
                                        (:branch-name %)
                                        (get-in profiles [(:created-by %) :fullname])])
                   all-prs))

        tabs
        (mf/with-memo [all-merges all-prs prs-enabled?]
          (cond-> [{:id "merges"
                    :label (dm/str (tr "workspace.branches.reviews.tab.merges")
                                   " (" (count all-merges) ")")}]
            prs-enabled?
            (conj {:id "design"
                   :label (dm/str (tr "workspace.branches.reviews.tab.design")
                                  " (" (count all-prs) ")")})))

        on-tab-change    (mf/use-fn #(reset! tab* %))
        on-filter-change (mf/use-fn #(reset! filter* (dom/get-target-val %)))

        ;; the input's wrapper takes the full width it is given: this
        ;; box sets that width, so the tabs keep room for their labels
        search
        (mf/html
         [:div {:class (stl/css :reviews-search)}
          [:> input* {:variant "dense"
                      :icon i/search
                      :placeholder (tr "workspace.branches.reviews.search")
                      :value filter-v
                      :on-change on-filter-change}]])

        on-open-change
        (mf/use-fn
         (fn [open?]
           (when-not open?
             (st/emit! (modal/hide)))))

        on-retry-merges
        (mf/use-fn #(st/emit! (dwb/fetch-branch-merges)))]

    ;; before paint, so a list from an earlier opening never shows in
    ;; place of the loading state
    (mf/with-layout-effect []
      (st/emit! (dwb/fetch-branch-merges))
      (when (dwbr/enabled?)
        (st/emit! (dwbr/fetch-branch-reviews))))

    [:> modal* {:is-open true
                :on-open-change on-open-change
                :size "large"}
     [:> modal-header* {:title (tr "workspace.branches.reviews.title")}]
     [:> modal-content* {:class (stl/css :reviews-content)}
      [:> tab-switcher* {:tabs tabs
                         :selected tab
                         :on-change on-tab-change
                         :scrollable-panel true
                         :action-button-position "end"
                         :action-button search
                         :class (stl/css :reviews-tabs)}
       (if (= tab "design")
         (cond
           (= :loading (:status prs-state))
           [:> list-state* {:status :loading}]

           (empty? shown-prs)
           [:> list-state* {:icon i/git-pull-request-arrow
                            :empty-text (if (seq all-prs)
                                          (tr "workspace.branches.reviews.no-results")
                                          (tr "workspace.branches.reviews.design.empty"))}]

           :else
           [:ul {:class (stl/css :entries)}
            (for [pr shown-prs]
              [:> design-review-entry* {:key (dm/str (:id pr))
                                        :pr pr
                                        :profiles profiles}])])

         (cond
           (contains? #{:loading :error} (:status merges-state))
           [:> list-state* {:status (:status merges-state)
                            :on-retry on-retry-merges}]

           (empty? shown-merges)
           [:> list-state* {:icon i/git-merge
                            :empty-text (if (seq all-merges)
                                          (tr "workspace.branches.reviews.no-results")
                                          (tr "workspace.branches.reviews.merges.empty"))}]

           :else
           [:ul {:class (stl/css :entries)}
            (for [merge shown-merges]
              [:> merge-entry* {:key (dm/str (:id merge))
                                :merge merge
                                :profiles profiles}])]))]]]))
