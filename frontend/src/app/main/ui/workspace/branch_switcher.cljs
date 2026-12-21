;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.main.ui.workspace.branch-switcher
  "The branch row under the workspace left header: a chip naming the
  branch the open file is, its status next to it, and a popover to switch
  branch, create one or reach the full list. It only exists once the file
  has branches. On main, a button beside the main menu creates one, the
  first included."
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data.macros :as dm]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.modal :as modal]
   [app.main.data.workspace.branch-reviews :as dwbr]
   [app.main.data.workspace.branches :as dwb]
   [app.main.data.workspace.shortcuts :as sc]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.context :as ctx]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.controls.input :refer [input*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.main.ui.ds.layout.popover :refer [popover*]]
   [app.main.ui.ds.product.branch-chip :refer [branch-chip*]]
   [app.main.ui.ds.product.branch-row :refer [branch-row*]]
   [app.main.ui.ds.product.branch-status :refer [branch-status*]]
   [app.main.ui.workspace.menu-shortcuts :refer [shortcuts*]]
   [app.main.ui.workspace.sidebar.branch-reviews :as brui]
   ;; registers the reviews dialog the popover opens
   [app.main.ui.workspace.sidebar.reviews]
   [app.util.dom :as dom]
   [app.util.i18n :refer [tr]]
   [cuerdas.core :as str]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(def has-branches
  "True when the open file is a branch or has branches; the branch row and
  its chip only show then."
  (l/derived dwb/has-branches? st/state))

(def ^:private on-main
  (l/derived dwb/on-main? st/state))

(def ^:private count-failed
  (l/derived dwb/branch-count-failed? st/state))

(def ^:private branches
  (l/derived :workspace-branches st/state))

(def ^:private switcher-open
  (l/derived #(boolean (:workspace-branch-switcher %)) st/state))

(defn- open-pr-by-branch
  "The open branch reviews indexed by the id of their branch."
  [prs]
  (->> (:data prs)
       (filter #(= "open" (:status %)))
       (map (juxt :file-branch-id identity))
       (into {})))

(mf/defc row-status*
  "The `branch-status*` of a branch row and its open branch review (nil
  when it has none)."
  {::mf/private true}
  [{:keys [row pr]}]
  (let [pr     (brui/use-live-verdicts pr)
        [approvals reviewers] (if pr (brui/current-approvals pr) [0 0])
        review (when (some? pr)
                 (if (and (pos? reviewers) (= approvals reviewers)) "approved" "pending"))]
    [:> branch-status* {:ahead (:ahead row)
                        :behind (:behind row)
                        :has-error (boolean (or (:diff-error row) (nil? (:ahead row))))
                        :conflicts (:conflicts row)
                        :review review
                        :approvals approvals
                        :reviewers reviewers}]))

(defn- in-sync?
  "True when a branch has nothing to report against main: no changes on
  either side, no conflicts, no open review and a comparison that worked."
  [row pr]
  (and (nil? pr)
       (not (:diff-error row))
       (some? (:ahead row))
       (zero? (:ahead row))
       (zero? (or (:behind row) 0))
       (zero? (or (:conflicts row) 0))))

;; --- Popover

(defn switcher-branches
  "The branches the switcher lists, out of `rows`, the listing of the file
  (nil while it loads), and `current`, the open branch or main: the open
  ones (`:open`), with the open file first, and the archived ones apart
  (`:archived`). Main is in none: it has a place of its own. Only the ones
  whose name holds `filter-v`, whatever its case."
  [rows current filter-v]
  (let [needle   (str/lower (or filter-v ""))
        matches? #(or (str/blank? needle)
                      (str/includes? (str/lower (or (:name %) "")) needle))
        others   (remove #(= (:id %) (:id current)) rows)
        with     (fn [status]
                   (filter #(= status (:status %)) others))]
    {:open     (filterv matches? (cond->> (with "open")
                                   (not (:is-main current)) (cons current)))
     :archived (filterv matches? (with "archived"))}))

(mf/defc switcher-row*
  {::mf/private true}
  [{:keys [row pr current on-open]}]
  [:li
   [:> branch-row* {:label (:name row)
                    :is-current (boolean current)
                    :is-main (boolean (:is-main row))
                    :data-branch (dm/str (:branch-file-id row))
                    :on-click on-open}
    ;; merged and archived branches carry no change counts
    (cond
      (:is-main row)              (tr "workspace.branches.main-subtitle")
      (= "merged" (:status row))   (tr "workspace.branches.header.merged")
      (= "archived" (:status row)) (tr "workspace.branches.header.archived")
      :else                        [:> row-status* {:row row :pr pr}])]
   ;; files that use a shared library read its main: said under the row,
   ;; so the note never takes the room of the branch name
   (when (and (:is-main row) (:is-library row))
     [:> text* {:as "div"
                :typography t/body-small
                :class (stl/css :row-note)}
      (tr "workspace.branches.main-library-note")])])

(mf/defc closed-group*
  "A collapsed section of the popover for branches out of the flow: its
  title and count open it on click."
  {::mf/private true}
  [{:keys [label rows on-open]}]
  (let [open*     (mf/use-state false)
        open?     (deref open*)
        on-toggle (mf/use-fn #(swap! open* not))]
    (when (seq rows)
      [:*
       [:button {:class (stl/css :action)
                 :aria-expanded open?
                 :on-click on-toggle}
        [:> i/icon* {:icon-id (if open? i/arrow-down i/arrow-right) :size "s"}]
        [:span {:class (stl/css :action-label)} label]
        [:span {:class (stl/css :action-aside)} (dm/str (count rows))]]
       (when open?
         [:ul {:class (stl/css :rows)}
          (for [row rows]
            [:> switcher-row* {:key (dm/str (:branch-file-id row))
                               :row row
                               :on-open on-open}])])])))

(mf/defc switcher-popover*
  {::mf/private true}
  [{:keys [current prs-by-branch on-close]}]
  (let [{:keys [data status]} (mf/deref branches)

        filter*        (mf/use-state "")
        filter-v       (deref filter*)

        ;; main is no branch: it keeps the first place, out of the list
        ;; and of its count, whether it is the open file or a target
        on-main? (boolean (:is-main current))
        main-row (if on-main?
                   current
                   {:name (tr "workspace.branches.main")
                    :is-main true
                    :is-library (boolean (:source-is-shared current))
                    :branch-file-id (:source-file-id current)})

        ;; the open branch shows while the others load
        {:keys [open archived]}
        (mf/with-memo [data status current filter-v]
          (switcher-branches (when (= :loaded status) data) current filter-v))

        on-filter-change
        (mf/use-fn #(reset! filter* (dom/get-target-val %)))

        on-open
        (mf/use-fn
         (fn [event]
           (let [id (-> event dom/get-current-target (dom/get-data "branch") uuid/parse)]
             (st/emit! (dwb/open-branch id)))))

        on-create
        (mf/use-fn
         (mf/deps on-close)
         (fn [_]
           (on-close)
           (modal/show! :create-branch {})))

        on-show-reviews
        (mf/use-fn
         (mf/deps on-close)
         (fn [_]
           (on-close)
           (modal/show! :branch-reviews {})))

        on-show-all
        (mf/use-fn
         (mf/deps on-close)
         (fn [_]
           (on-close)
           (modal/show! :branches-list {})))

        on-retry
        (mf/use-fn
         (fn [event]
           ;; the button unmounts as the listing reloads, so the
           ;; popover would take the click for an outside one and close
           (dom/stop-propagation event)
           (st/emit! (dwb/init-branches-state))))]

    ;; the listing compares every diverged branch, so it loads only when
    ;; the popover opens; before paint, so a list from an earlier opening
    ;; never shows in place of the loading state
    (mf/with-layout-effect []
      (st/emit! (dwb/init-branches-state)))

    [:div {:class (stl/css :popover)
           :role "dialog"
           :aria-label (tr "workspace.branches.menu")}
     [:> input* {:variant "dense"
                 :icon i/search
                 :auto-focus true
                 :placeholder (tr "workspace.branches.search.placeholder")
                 :value filter-v
                 :on-change on-filter-change}]

     [:ul {:class (stl/css :rows)}
      [:> switcher-row* {:row main-row
                         :current on-main?
                         :on-open on-open}]]

     (when (seq open)
       [:*
        [:div {:class (stl/css :section)}
         [:span (tr "workspace.branches.menu")]
         ;; the number of a list that is still loading is not known
         (when (= :loaded status)
           [:span (dm/str (count open))])]
        [:ul {:class (stl/css :rows)}
         (for [row open]
           [:> switcher-row* {:key (dm/str (:branch-file-id row))
                              :row row
                              :pr (get prs-by-branch (:id row))
                              :current (= (:id row) (:id current))
                              :on-open on-open}])]])

     (case status
       :loading
       [:> text* {:as "div"
                  :typography t/body-small
                  :role "status"
                  :class (stl/css :list-note)}
        (tr "workspace.branches.loading")]

       :error
       [:*
        [:> text* {:as "div"
                   :typography t/body-small
                   :role "alert"
                   :class (stl/css :list-note)}
         (tr "workspace.branches.list.error")]
        [:button {:class (stl/css :action) :on-click on-retry}
         [:> i/icon* {:icon-id i/reload :size "s"}]
         [:span {:class (stl/css :action-label)} (tr "labels.retry")]]]

       [:> closed-group* {:label (tr "workspace.branches.archived")
                          :rows archived
                          :on-open on-open}])

     [:hr {:class (stl/css :divider)}]

     ;; branches only grow from main: on a branch there is nothing to create
     (when (:is-main current)
       [:*
        [:button {:class (stl/css :action) :on-click on-create}
         [:> i/icon* {:icon-id i/git-branch-plus :size "s"}]
         [:span {:class (stl/css :action-label)} (tr "workspace.branches.switcher.new")]]
        [:hr {:class (stl/css :divider)}]])

     [:button {:class (stl/css :action) :on-click on-show-reviews}
      [:> i/icon* {:icon-id i/git-pull-request-arrow :size "s"}]
      [:span {:class (stl/css :action-label)} (tr "workspace.branches.switcher.reviews")]]

     [:button {:class (stl/css :action) :on-click on-show-all}
      [:> i/icon* {:icon-id i/git-graph :size "s"}]
      [:span {:class (stl/css :action-label)} (tr "workspace.branches.switcher.all")]
      [:> shortcuts* {:id :open-branches}]]]))

;; --- Creating a branch from the header

(defn- on-create-branch
  []
  (modal/show! :create-branch {}))

(mf/defc create-branch-button*
  "The way to a new branch, beside the main menu. It stays on main with or
  without branches, and never shows on a branch: branches only grow from
  main. It shows only to who can create one. The shortcut creates a branch
  only while there is none, and lists them after, so the button names it
  only then."
  []
  (let [on-main?      (mf/deref on-main)
        has-branches? (mf/deref has-branches)
        can-edit?     (mf/use-ctx ctx/can-edit?)
        read-only?    (mf/use-ctx ctx/workspace-read-only?)]
    (when (and ^boolean on-main?
               ^boolean can-edit?
               (not ^boolean read-only?))
      [:> icon-button* {:variant "ghost"
                        :icon i/git-branch-plus
                        :aria-label (if ^boolean has-branches?
                                      (tr "workspace.branches.menu.create")
                                      (tr "workspace.branches.header.create" (sc/get-tooltip :open-branches)))
                        :tooltip-placement "bottom"
                        :on-click on-create-branch}])))

;; --- Branch row under the header

(mf/defc branch-bar*
  [{:keys [file]}]
  (let [file-id   (:id file)
        visible?  (mf/deref has-branches)
        failed?   (mf/deref count-failed)
        open?     (mf/deref switcher-open)
        ctx       (mf/deref refs/branch-context)
        profile   (mf/deref refs/profile)
        prs       (mf/deref refs/branch-reviews)

        prs-by-branch
        (mf/with-memo [prs]
          (when (dwbr/enabled?)
            (open-pr-by-branch prs)))

        ;; what the open file is: its branch row, or main
        current
        (or ctx
            {:name (tr "workspace.branches.main")
             :is-main true
             :is-library (boolean (:is-shared file))
             :created-by (:id profile)
             :branch-file-id file-id})

        ;; clicks inside the row (chip and popover) must not close it
        bar-ref   (mf/use-ref nil)

        on-toggle
        (mf/use-fn
         (fn [event]
           ;; the popover closes itself on any outside click: the click
           ;; that opens it must not reach it
           (dom/stop-propagation event)
           (st/emit! (dwb/toggle-branch-switcher))))

        on-close
        (mf/use-fn #(st/emit! (dwb/toggle-branch-switcher false)))]

    ;; the header needs to know only whether the file has branches, so it
    ;; loads their count with the file and leaves the listing, which
    ;; compares every diverged branch, to the popover; the branch context
    ;; loads here too: during a review the bottom banner that also loads
    ;; it is replaced by the review banner
    (mf/with-effect [file-id]
      (when (contains? cf/flags :branching)
        (st/emit! (dwb/fetch-branch-count)
                  (dwb/fetch-branch-context)
                  (dwb/toggle-branch-switcher false))))

    ;; the row makes the header taller; panels that size themselves against
    ;; the viewport read this to keep their bottom edge in place
    (mf/with-effect [visible?]
      (let [root (dom/get-root)]
        (if visible?
          (dom/set-css-property! root "--branch-bar-block-size" "var(--branch-bar-size)")
          (dom/unset-css-property! root "--branch-bar-block-size"))
        (fn [] (dom/unset-css-property! root "--branch-bar-block-size"))))

    (when ^boolean visible?
      [:div {:class (stl/css :branch-bar) :ref bar-ref}
       [:> branch-chip* {:label (:name current)
                         :is-open open?
                         :title (cond
                                  (:is-main current)
                                  (tr "workspace.branches.switcher.tooltip")

                                  ;; files that use the library read main,
                                  ;; never this branch
                                  (:source-is-shared current)
                                  (tr "workspace.branches.header-badge-tooltip-library" (:name current))

                                  :else
                                  (tr "workspace.branches.header-badge-tooltip" (:name current)))
                         :on-click on-toggle}]

       ;; the right side never stays empty: a plain note says where the
       ;; file stands until there are changes to count
       (let [pr (get prs-by-branch (:id ctx))]
         (cond
           ;; the row shows because the count is unknown: say so, and the
           ;; switcher, once opened, loads the listing that settles it
           (and (nil? ctx) ^boolean failed?)
           [:> text* {:as "span"
                      :typography t/body-small
                      :role "alert"
                      :class (stl/css :status-note :status-error)}
            (tr "workspace.branches.list.error")]

           (nil? ctx)
           [:> text* {:as "span"
                      :typography t/body-small
                      :class (stl/css :status-note)}
            (tr "workspace.branches.main-subtitle")]

           ;; merged and archived branches open read-only and count no
           ;; changes: the note says which of the two it is
           (= "merged" (:status ctx))
           [:> text* {:as "span"
                      :typography t/body-small
                      :class (stl/css :status-note)}
            (tr "workspace.branches.header.merged")]

           (= "archived" (:status ctx))
           [:> text* {:as "span"
                      :typography t/body-small
                      :class (stl/css :status-note)}
            (tr "workspace.branches.header.archived")]

           (in-sync? ctx pr)
           [:> text* {:as "span"
                      :typography t/body-small
                      :class (stl/css :status-note)}
            (tr "workspace.branches.banner.status.up-to-date")]

           :else
           [:> row-status* {:row ctx :pr pr}]))

       [:> popover* {:is-open (boolean open?) :on-close on-close :container bar-ref}
        [:> switcher-popover* {:current current
                               :prs-by-branch prs-by-branch
                               :on-close on-close}]]])))
