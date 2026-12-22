;; This Source Code Form is subject to the terms of the Mozilla Public
;; License v. 2.0. If a copy of the MPL was not distributed with this
;; file You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.main.ui.workspace.sidebar.branches
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data.macros :as dm]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.main.data.modal :as modal]
   [app.main.data.workspace.branch-reviews :as dwbr]
   [app.main.data.workspace.branches :as dwb]
   [app.main.data.workspace.compare :as dwcp]
   [app.main.data.workspace.drawing :as dwd]
   [app.main.data.workspace.layout :as dwlo]
   [app.main.data.workspace.review :as dwrv]
   [app.main.data.workspace.tasks :as dwtk]
   [app.main.refs :as refs]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.ui.context :as ctx]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.controls.checkbox :refer [checkbox*]]
   [app.main.ui.ds.controls.input :refer [input*]]
   [app.main.ui.ds.controls.textarea :refer [textarea*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.main.ui.ds.layout.menu :refer [menu* menu-item* menu-separator*]]
   [app.main.ui.ds.layout.modal :refer [modal* modal-header* modal-content* modal-footer*]]
   [app.main.ui.ds.layout.tab-switcher :refer [tab-switcher*]]
   [app.main.ui.ds.notifications.context-notification :refer [context-notification*]]
   [app.main.ui.ds.product.avatar :refer [avatar*]]
   [app.main.ui.ds.product.branch-status :refer [branch-status*]]
   [app.main.ui.ds.product.empty-state :refer [empty-state*]]
   [app.main.ui.ds.tooltip :refer [tooltip*]]
   [app.main.ui.workspace.compare.common :as cc]
   [app.main.ui.workspace.sidebar.branch-compare.common :as brc]
   [app.main.ui.workspace.sidebar.branch-reviews :as brui]
   [app.util.dom :as dom]
   [app.util.globals :as globals]
   [app.util.i18n :as i18n :refer [tr]]
   [app.util.keyboard :as kbd]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]
   [goog.events :as events]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(def ^:private branch-merges
  ;; the merges and applies into main of the open file (`fetch-branch-merges`)
  (l/derived :workspace-branch-merges st/state))

(def ^:private branches
  (l/derived :workspace-branches st/state))

(def ^:private branch-integration
  (l/derived :workspace-branch-integration st/state))

(def ^:private branch-context
  ;; see refs/branch-context: the state entry wraps the row under :info
  (l/derived #(get-in % [:workspace-branch-context :info]) st/state))

;; --- The name of a branch is its own

(defn get-name-error
  "Why the name of the branch `holder` cannot be given to another one
  (`dwb/get-branch-by-name`), nil when nobody has it. An archived branch
  is out of sight, so the message says where the name is."
  [holder]
  (when (some? holder)
    (if (= "archived" (:status holder))
      (tr "workspace.branches.name-taken-archived")
      (tr "workspace.branches.name-taken"))))

;; --- Create branch dialog (modal)

(mf/defc create-branch-dialog*
  {::mf/register modal/components
   ::mf/register-as :create-branch}
  []
  (let [;; a branch only grows from main, so the open file is main
        library?     (boolean (:is-shared (mf/deref refs/file)))
        desc-id      (mf/use-id)
        branch-name* (mf/use-state "")
        description*  (mf/use-state "")
        branch-name   (deref branch-name*)
        description   (deref description*)

        ;; the names in use come with the listing, read when the dialog
        ;; opens. A listing that failed does not hold the user back
        listing       (mf/deref branches)
        listed?       (not= :loading (:status listing :loading))
        name-error    (get-name-error (dwb/get-branch-by-name (:data listing) branch-name))
        valid?        (and listed? (nil? name-error) (not (str/blank? branch-name)))

        on-name-change
        (mf/use-fn #(reset! branch-name* (dom/get-target-val %)))

        on-description-change
        (mf/use-fn #(reset! description* (dom/get-target-val %)))

        on-close
        (mf/use-fn #(st/emit! (modal/hide)))

        on-submit
        (mf/use-fn
         (mf/deps branch-name description valid?)
         (fn [_]
           (when valid?
             (st/emit! (dwb/create-branch (str/trim branch-name) (str/trim description))
                       (modal/hide)))))]

    (mf/with-effect []
      (st/emit! (dwb/init-branches-state)))

    [:> modal* {:is-open true
                :on-open-change (brui/on-dismiss on-close)}
     [:> brui/dialog-header* {:icon i/git-branch
                              :title (tr "workspace.branches.create.title")}]

     [:> modal-content* {:class (stl/css :dialog-content)}
      [:> input* {:label (tr "workspace.branches.create.name-label")
                  :icon i/git-branch
                  :placeholder (tr "workspace.branches.create.name-placeholder")
                  :value branch-name
                  :hint-message name-error
                  :hint-type (when (some? name-error) "error")
                  :on-change on-name-change}]

      [:div {:class (stl/css :field)}
       [:label {:class (stl/css :field-label) :for desc-id}
        (tr "workspace.branches.create.description-label")]
       [:> textarea* {:id desc-id
                      :class (stl/css :field-textarea)
                      :value description
                      :on-change on-description-change
                      :rows 2}]]

      [:div {:class (stl/css :field)}
       [:label {:class (stl/css :field-label)}
        (tr "workspace.branches.create.derive-from")]
       [:div {:class (stl/css :derive-from)}
        [:span {:class (stl/css :derive-from-dot)}]
        [:span {:class (stl/css :derive-from-name)}
         (tr "workspace.branches.create.derive-from-main")]
        [:span {:class (stl/css :derive-from-hint)}
         (tr "workspace.branches.create.derive-from-latest")]]]

      [:> context-notification* {:level :info :type :context}
       (if library?
         (tr "workspace.branches.create.info-library")
         (tr "workspace.branches.create.info"))]]

     [:> modal-footer* {}
      [:> button* {:variant "secondary" :on-click on-close}
       (tr "labels.cancel")]
      [:> button* {:variant "primary"
                   :icon i/git-branch-plus
                   :disabled (not valid?)
                   :on-click on-submit}
       (tr "workspace.branches.create.submit")]]]))

;; --- Rename branch dialog (modal)
;;
;; The branch list renames in place; the bottom bar has no room for that,
;; so it asks for the new name here.

(mf/defc rename-branch-dialog*
  {::mf/register modal/components
   ::mf/register-as :rename-branch}
  [{:keys [branch]}]
  (let [branch-name* (mf/use-state (or (:name branch) ""))
        branch-name  (deref branch-name*)
        value        (str/trim branch-name)
        listing      (mf/deref branches)
        listed?      (not= :loading (:status listing :loading))
        name-error   (get-name-error (dwb/get-branch-by-name (:data listing) value (:id branch)))
        valid?       (and listed?
                          (nil? name-error)
                          (not (str/blank? value))
                          (not= value (:name branch)))

        on-name-change
        (mf/use-fn #(reset! branch-name* (dom/get-target-val %)))

        on-close
        (mf/use-fn #(st/emit! (modal/hide)))

        on-submit
        (mf/use-fn
         (mf/deps branch value valid?)
         (fn [_]
           (when valid?
             (st/emit! (dwb/rename-branch (:id branch) value)
                       (modal/hide)))))

        on-key-down
        (mf/use-fn
         (mf/deps on-submit)
         (fn [event]
           (when (kbd/enter? event)
             (on-submit event))))]

    (mf/with-effect []
      (st/emit! (dwb/init-branches-state)))

    [:> modal* {:is-open true
                :on-open-change (brui/on-dismiss on-close)}
     [:> brui/dialog-header* {:icon i/git-branch
                              :title (tr "workspace.branches.rename.title")
                              :subtitle (:name branch)}]

     [:> modal-content* {:class (stl/css :dialog-content)}
      [:> input* {:label (tr "workspace.branches.create.name-label")
                  :icon i/git-branch
                  :value branch-name
                  :auto-focus true
                  :hint-message name-error
                  :hint-type (when (some? name-error) "error")
                  :on-change on-name-change
                  :on-key-down on-key-down}]]

     [:> modal-footer* {}
      [:> button* {:variant "secondary" :on-click on-close}
       (tr "labels.cancel")]
      [:> button* {:variant "primary"
                   :disabled (not valid?)
                   :on-click on-submit}
       (tr "labels.rename")]]]))

;; --- Preview limits dialog (modal)
;;
;; Every refusal the branching commands can emit has a line here, so a user
;; who meets one reads the feature as scoped rather than as broken. The three
;; numbers are fetched from the backend (`::get-branching-limits`) and never
;; restated in the copy: the config the gates read is their one home.

(defn- grouped
  "A limit as a reader sees it: 50,000 rather than 50000. Grouped here
  rather than with `toLocaleString`, which silently returns the ungrouped
  digits on a build without full ICU data."
  [n]
  (-> (dm/str n)
      (str/replace #"\B(?=(\d{3})+(?!\d))" ",")))

(mf/defc limits-item*
  {::mf/private true}
  [{:keys [text]}]
  [:li {:class (stl/css :limits-item)} text])

(mf/defc limits-dialog*
  {::mf/register modal/components
   ::mf/register-as :branch-limits}
  []
  (let [{:keys [limits]} (mf/deref branches)

        on-close
        (mf/use-fn #(st/emit! (modal/hide)))]

    (mf/with-effect []
      (st/emit! (dwb/fetch-branching-limits)))

    [:> modal* {:is-open true
                :on-open-change (brui/on-dismiss on-close)}
     [:> brui/dialog-header* {:icon i/git-branch
                              :title (tr "workspace.branches.limits.title")
                              :subtitle (tr "workspace.branches.limits.subtitle")}]

     [:> modal-content* {:class (stl/css :dialog-content)}
      [:div {:class (stl/css :limits-section)}
       [:h3 {:class (stl/css :limits-section-title)} (tr "workspace.branches.limits.size.title")]
       [:ul {:class (stl/css :limits-list)}
        (if (some? limits)
          [:*
           [:> limits-item* {:text (tr "workspace.branches.limits.size.shapes" (grouped (:max-shapes limits)))}]
           [:> limits-item* {:text (tr "workspace.branches.limits.size.pages" (grouped (:max-pages limits)))}]
           [:> limits-item* {:text (tr "workspace.branches.limits.size.changes" (grouped (:max-oplog-changes limits)))}]]
          [:> limits-item* {:text (tr "workspace.branches.limits.size.loading")}])]]

      [:div {:class (stl/css :limits-section)}
       [:h3 {:class (stl/css :limits-section-title)} (tr "workspace.branches.limits.scope.title")]
       [:ul {:class (stl/css :limits-list)}
        [:> limits-item* {:text (tr "workspace.branches.limits.scope.nested")}]
        [:> limits-item* {:text (tr "workspace.branches.limits.scope.libraries")}]
        [:> limits-item* {:text (tr "workspace.branches.limits.scope.comments")}]
        [:> limits-item* {:text (tr "workspace.branches.limits.scope.page-attrs")}]]]

      [:div {:class (stl/css :limits-section)}
       [:h3 {:class (stl/css :limits-section-title)} (tr "workspace.branches.limits.merge.title")]
       [:ul {:class (stl/css :limits-list)}
        [:> limits-item* {:text (tr "workspace.branches.limits.merge.whole-entities")}]
        [:> limits-item* {:text (tr "workspace.branches.limits.merge.choose-changes")}]
        [:> limits-item* {:text (tr "workspace.branches.limits.merge.main-moved")}]
        [:> limits-item* {:text (tr "workspace.branches.limits.merge.base-missing")}]]]

      [:> context-notification* {:level :info :type :context}
       (tr "workspace.branches.limits.exit")]]

     [:> modal-footer* {}
      [:> button* {:variant "primary" :on-click on-close}
       (tr "labels.close")]]]))

;; --- Diff counts: known, or honestly unknown
;;
;; A row whose comparison could not be made carries no counts at all (and
;; the `:diff-error` marker), because zeros read as "in sync" and a
;; branch that cannot be compared is not in sync. Every surface showing
;; the counts shows the comparison warning in their place.

(defn- counts-error?
  [row]
  (or (:diff-error row)
      (nil? (:ahead row))))

(defn- unapplied-work
  "The changes of the branch counts `counts` that main lacks: the changes
  ahead and the conflicts, both of which an end deletes. Only for known
  counts (see `counts-error?`)."
  [{:keys [ahead conflicts]}]
  (+ ahead (or conflicts 0)))

;; --- Ending a branch

(defn end-dialog
  "What the confirmation of an end says for the branch counts `counts`
  and the threads and tasks of the branch `branch-counts`
  (`get-file-branch-counts`, nil while they load or when they could not
  be read): `:applied` when nothing is left to apply, so the end loses
  nothing, `:unapplied` when main lacks `:changes` of it (the changes
  ahead and the conflicts), and `:unknown` when the comparison with main
  failed, so the end can lose work nobody counted. The server decides
  again under its locks."
  [counts branch-counts]
  (let [open-tasks (or (:open-tasks branch-counts) 0)]
    (if (counts-error? counts)
      {:kind :unknown
       :open-tasks open-tasks}
      (let [changes (unapplied-work counts)]
        {:kind (if (zero? changes) :applied :unapplied)
         :changes changes
         :open-tasks open-tasks}))))

(defn fully-applied?
  "Whether the open `branch` holds nothing main lacks after an apply took
  its work: known counts with nothing ahead and no conflict, and at least
  one apply of it among `merges` (`get-file-branch-merges`). A new branch
  has nothing ahead either, but none of it reached main."
  [{:keys [id status] :as branch} merges]
  (boolean (and (= "open" status)
                (not (counts-error? branch))
                (zero? (unapplied-work branch))
                (some #(and (= id (:file-branch-id %)) (= "apply" (:kind %))) merges))))

(defn offers-end?
  "Whether the apply dialog offers to end the branch after the apply: only
  when every change goes in, so nothing is left behind, and only to an
  editor, with something to apply. `state` is the `apply-dialog` of the
  branch."
  [{:keys [action empty]} left-out can-edit]
  (boolean (and can-edit (= :apply action) (not empty) (zero? left-out))))

(mf/defc end-branch-dialog*
  "Confirm the end of a branch, as its state decides. With nothing left to
  apply, the end loses nothing: open tasks move to main and their
  assignees can be told, and the server keeps the branch if it gained
  work meanwhile. With changes main lacks, the end deletes them with the
  open tasks, so the confirmation names them and offers Apply first, and
  its button is the destructive one. A branch whose comparison with main
  failed is ended as one that can lose work."
  {::mf/register modal/components
   ::mf/register-as :end-branch}
  [{:keys [branch]}]
  (let [file-id   (mf/use-ctx ctx/current-file-id)
        context   (mf/deref branch-context)
        counts    (if (= (:id branch) (:id context)) context branch)

        branch-counts* (mf/use-state nil)
        branch-counts  (deref branch-counts*)
        {:keys [kind changes open-tasks]} (end-dialog counts branch-counts)

        notify*   (mf/use-state true)
        notify?   (deref notify*)
        on-notify (mf/use-fn #(swap! notify* not))

        on-close  (mf/use-fn #(st/emit! (modal/hide)))

        on-apply
        (mf/use-fn
         (mf/deps branch)
         (fn [_]
           (st/emit! (modal/hide))
           (brc/open-apply-dialog branch)))

        ;; ending the open branch takes its file away: the user lands on
        ;; the file it comes from. The lossless end asks the server to
        ;; keep the branch if it gained work since the dialog read its
        ;; counts; the other ends were confirmed as destructive. The
        ;; server only emails the assignees of the tasks it moves.
        on-end
        (mf/use-fn
         (mf/deps branch file-id notify? kind)
         (fn [_]
           (st/emit! (modal/hide)
                     (dwb/end-branch branch
                                     (cond-> {:notify-assignees notify?
                                              :land-on (when (= file-id (:branch-file-id branch))
                                                         (:source-file-id branch))}
                                       (= :applied kind)
                                       (assoc :applied-only true))))))]

    (mf/with-effect [branch]
      (->> (rp/cmd! :get-file-branch-counts {:branch-id (:id branch)})
           (rx/subs! #(reset! branch-counts* %)
                     (fn [_] (reset! branch-counts* nil)))))

    [:> modal* {:is-open true
                :on-open-change (brui/on-dismiss on-close)}
     [:> modal-header* {:title (tr "workspace.branches.end.action")}]

     [:> modal-content* {:class (stl/css :dialog-content)}
      [:p {:class (stl/css :modal-message)}
       (case kind
         :applied   (tr "workspace.branches.end.message-applied" (:name branch))
         :unapplied (tr "workspace.branches.end.message-unapplied" (:name branch))
         :unknown   (tr "workspace.branches.end.message-unknown" (:name branch)))]

      (case kind
        :applied
        [:ul {:class (stl/css :end-list)}
         (when (pos? open-tasks)
           [:li (tr "workspace.branches.end.tasks-move" (i18n/c open-tasks))])
         [:li (tr "workspace.branches.end.file-removed")]]

        :unapplied
        [:*
         [:> context-notification* {:level :warning :type :context}
          (tr "workspace.branches.end.changes-lost" (i18n/c changes))
          (when (pos? open-tasks)
            (str " " (tr "workspace.branches.end.tasks-go" (i18n/c open-tasks))))]
         [:> context-notification* {:level :info :type :context}
          (tr "workspace.branches.end.apply-first")]]

        :unknown
        nil)

      ;; shown while the task count loads too: the server only emails
      ;; the assignees of the tasks it moves
      (when (and (= :applied kind)
                 (or (nil? branch-counts) (pos? open-tasks)))
        [:> checkbox* {:id "end-branch-notify-assignees"
                       :checked notify?
                       :on-change on-notify
                       :label (tr "workspace.branches.merge.notify-assignees")}])]

     [:> modal-footer* {}
      [:> button* {:variant "secondary" :on-click on-close}
       (tr "labels.cancel")]
      (when (= :unapplied kind)
        [:> button* {:variant "secondary"
                     :icon i/git-branch
                     :on-click on-apply}
         (tr "workspace.branches.end.apply-changes")])
      [:> button* {:variant (if (= :applied kind) "primary" "destructive")
                   :on-click on-end}
       (tr "workspace.branches.end.action")]]]))

;; --- Apply dialog (modal)

(mf/defc change-counts*
  "How many changes go into main (`going-in`) or come in from it
  (`coming-in`), how many are left out and how many conflicts wait to be
  decided first, with the arrow and the figure the branch counts use
  everywhere else (`branch-status*`)."
  {::mf/private true}
  [{:keys [going-in coming-in left-out conflicts tasks tasks-move]}]
  [:div {:class (stl/css :change-counts)}
   (when (pos? going-in)
     [:div {:class (stl/css :change-count)}
      [:> branch-status* {:ahead going-in}]
      [:span {:class (stl/css :change-count-text)}
       (tr "workspace.branches.merge.count-in" (i18n/c going-in))]])
   (when (pos? coming-in)
     [:div {:class (stl/css :change-count)}
      [:> branch-status* {:behind coming-in}]
      [:span {:class (stl/css :change-count-text)}
       (tr "workspace.branches.update.count-in" (i18n/c coming-in))]])
   (when (pos? left-out)
     [:div {:class (stl/css :change-count)}
      [:span {:class (stl/css :change-count-left-out)}
       [:> i/icon* {:icon-id i/remove :size "s"}]
       (dm/str left-out)]
      [:span {:class (stl/css :change-count-text)}
       (tr "workspace.branches.merge.count-out" (i18n/c left-out))]])
   (when (pos? tasks)
     [:div {:class (stl/css :change-count)}
      [:span {:class (stl/css :change-count-tasks)}
       [:> i/icon* {:icon-id i/view-as-list :size "s"}]
       (dm/str tasks)]
      [:span {:class (stl/css :change-count-text)}
       (if tasks-move
         (tr "workspace.branches.apply.tasks-move" (i18n/c tasks))
         (tr "workspace.branches.apply.tasks-stay" (i18n/c tasks)))]])
   (when (pos? conflicts)
     [:div {:class (stl/css :change-count)}
      [:span {:class (stl/css :change-count-conflicts)}
       [:> i/icon* {:icon-id i/triangle-alert :size "s"}]
       (dm/str conflicts)]
      [:span {:class (stl/css :change-count-text)}
       (tr "workspace.branches.update.count-conflicts" (i18n/c conflicts))]])])

(defn apply-dialog
  "What the apply dialog offers for the branch counts `counts` and the
  open review `review` of the branch:

    `:action`          the main button: `:resolve` the conflicts on the
                       branch, `:update` it from main when main has
                       changes it lacks, or `:apply` it;
    `:request-review`  whether it also offers to request a review: with
                       reviews on, no open review, and nothing to do
                       before the apply;
    `:pending`         how many reviewers of the review have not
                       answered. Applying closes the review with them as
                       they are;
    `:empty`           whether the branch has nothing to apply: the
                       server refuses an apply that writes nothing."
  [{:keys [ahead conflicts behind]} review {:keys [reviews]}]
  (let [action (cond
                 (pos? (or conflicts 0)) :resolve
                 (pos? (or behind 0))    :update
                 :else                   :apply)]
    {:action action
     :request-review (boolean (and reviews (nil? review) (= :apply action)))
     :pending (count (remove :verdict (:reviews review)))
     :empty (zero? (or ahead 0))}))

(defn compared-diff
  "The diff of `branch` the open comparison shows, for a dialog to count:
  the changes of `direction` (the branch's own by default), loaded. Nil
  when the dialog has to ask for it: nothing is compared, the comparison
  is of another branch, or it lists the changes of the other direction. A
  diff left in the store by a comparison already closed can be older than
  the branch, so it does not count."
  ([branch mode diff-st] (compared-diff branch mode diff-st :branch->source))
  ([branch mode diff-st direction]
   (when (and (= (:id branch) (get-in mode [:branch :id]))
              (= (:id branch) (:branch-id diff-st))
              (= direction (:direction diff-st :branch->source))
              (= :loaded (:status diff-st)))
     (:diff diff-st))))

(defn apply-counts
  "How many changes an apply that leaves `excluded` out takes into main
  (`:going-in`) and how many stay on the branch (`:left-out`), counted as
  the list of the comparison shows them. Without the `diff` nobody knows
  what goes in (nil), and the selection still says something stays."
  [diff excluded]
  (if (some? diff)
    (let [{:keys [kept left-out]} (brc/change-model diff {:excluded excluded})]
      {:going-in kept :left-out left-out})
    {:going-in nil :left-out (count excluded)}))

(defn update-counts
  "How many changes an update from main that leaves `excluded` out brings
  into the branch (`:coming-in`), how many stay out (`:left-out`) and how
  many conflicts are decided first (`:conflicts`), counted as the list of
  main's changes shows them in `diff`. Without it nobody knows (nil), and
  the selection still says something stays out."
  [diff excluded]
  (if (some? diff)
    (let [{:keys [kept left-out decisions]} (brc/change-model diff {:excluded excluded})]
      {:coming-in kept :left-out left-out :conflicts decisions})
    {:coming-in nil :left-out (count excluded) :conflicts nil}))

(defn- emphasized-parts
  "The parts of `text`, split where the sentinel marks the names it
  stresses: the odd ones are those names."
  [text]
  (map-indexed vector (str/split text "\u0001")))

(mf/defc update-branch-dialog*
  "Bring the changes of main into a branch: how many come in, how many
  stay out and, when some wait, how many conflicts are decided first, on
  the branch, where the main button takes the user. The comparison of
  main's changes counts them when it is open; the dialog asks for them
  otherwise, and offers the update without them when they cannot be had.
  `excluded` are the changes of main left out."
  {::mf/register modal/components
   ::mf/register-as :update-branch}
  [{:keys [branch excluded]}]
  (let [diff-st   (mf/deref refs/branch-diff)
        mode      (mf/deref refs/compare-mode)
        compared  (compared-diff branch mode diff-st :source->branch)
        fetched*  (mf/use-state nil)
        fetched   (deref fetched*)
        counting? (and (nil? compared) (nil? fetched))
        diff      (or compared (:diff fetched))

        {:keys [coming-in left-out conflicts]}
        (mf/with-memo [diff excluded]
          (update-counts diff excluded))

        on-close
        (mf/use-fn #(st/emit! (modal/hide)))

        on-update
        (mf/use-fn
         (mf/deps branch excluded)
         (fn [_]
           (st/emit! (modal/hide)
                     (dwb/update-branch-from-main branch {:excluded excluded}))))

        ;; asking for the update is what takes the user to the conflicts:
        ;; its answer carries the set the server resolves against, which a
        ;; comparison left in the store may not have yet
        on-resolve on-update

        ;; the branch name is stressed within the question, as the apply
        ;; dialog does: one translation, the name escaped as text
        message
        (tr "workspace.branches.update.confirm-question"
            (str "\u0001\"" (:name branch) "\"\u0001"))]

    (mf/with-effect [compared (:id branch)]
      (when (nil? compared)
        (let [sub (->> (rp/cmd! :get-file-branch-diff {:branch-id (:id branch)
                                                       :direction :source->branch})
                       (rx/subs! #(reset! fetched* {:diff %})
                                 (fn [_] (reset! fetched* {:diff nil}))))]
          (fn [] (rx/dispose! sub)))))

    [:> modal* {:is-open true
                :on-open-change (brui/on-dismiss on-close)}
     [:> modal-header* {:title (tr "workspace.branches.update.confirm-title")}]

     [:> modal-content* {:class (stl/css :dialog-content)}
      [:p {:class (stl/css :modal-message)}
       (for [[idx part] (emphasized-parts message)]
         (if (odd? idx)
           [:span {:key idx :class (stl/css :modal-message-emphasis)} part]
           [:span {:key idx} part]))]

      (cond
        counting?
        [:p {:class (stl/css :field-hint)}
         (tr "workspace.branches.compare.loading")]

        (some? coming-in)
        [:> change-counts* {:coming-in coming-in
                            :left-out left-out
                            :conflicts conflicts}])]

     [:> modal-footer* {}
      [:> button* {:variant "secondary" :on-click on-close}
       (tr "labels.cancel")]
      (if (pos? conflicts)
        [:> button* {:variant "primary"
                     :icon i/git-merge-conflict
                     :on-click on-resolve}
         (tr "workspace.branches.conflicts.resolve")]
        [:> button* {:variant "primary"
                     :icon i/status-update
                     ;; with every change of main left out, nothing comes in
                     :disabled (or counting? (= 0 coming-in))
                     :on-click on-update}
         (tr "workspace.branches.update.confirm-accept")])]]))

(defn offers-new-review?
  "Whether, after an apply that closed `review` and left `left-out`
  changes on the branch, the user is offered a new review of them. A
  closed review never reopens: it records what entered main."
  [review left-out]
  (boolean (and (some? review) (pos? left-out))))

(mf/defc branch-applied-dialog*
  "Shown after an apply that completed a review and left changes out: the
  `remaining` changes left out stay on the branch, and a new review with
  the same reviewers is one step away. The props reach the dialog through
  `modal/show!` as a map, so their names keep to one word."
  {::mf/register modal/components
   ::mf/register-as :branch-applied}
  [{:keys [branch review remaining]}]
  (let [on-close
        (mf/use-fn #(st/emit! (modal/hide)))

        on-new-review
        (mf/use-fn
         (mf/deps branch review)
         (fn [_]
           (st/emit! (modal/hide))
           (modal/show! :create-branch-review
                        {:branch branch
                         :reviewers (into #{} (map :profile-id) (:reviews review))})))]

    [:> modal* {:is-open true
                :on-open-change (brui/on-dismiss on-close)}
     [:> modal-header* {:title (tr "workspace.branches.applied.title")}]

     [:> modal-content* {:class (stl/css :dialog-content)}
      [:p {:class (stl/css :modal-message)}
       (tr "workspace.branches.applied.message" (:title review))]
      [:> context-notification* {:level :info :type :context}
       (tr "workspace.branches.applied.left-out" (i18n/c remaining))]]

     [:> modal-footer* {}
      [:> button* {:variant "secondary" :on-click on-close}
       (tr "workspace.branches.applied.not-now")]
      [:> button* {:variant "primary"
                   :icon i/git-pull-request-create-arrow
                   :on-click on-new-review}
       (tr "workspace.branches.applied.new-review")]]]))

(defn reviewer-state
  "How the review an apply closes shows a reviewer: `:approved` or
  `:changes-requested` for a verdict on the branch as it is, `:stale` for
  one given on an earlier version, and `:not-answered` without one."
  [{:keys [verdict stale]}]
  (cond
    (nil? verdict)                    :not-answered
    stale                             :stale
    (= "approved" verdict)            :approved
    (= "changes-requested" verdict)   :changes-requested
    :else                             :not-answered))

(mf/defc review-summary*
  "The open review an apply closes: its title, and each reviewer with the
  state of their answer. `review` is live against the open file
  (`brui/use-live-verdicts`)."
  {::mf/private true}
  [{:keys [review]}]
  (let [profiles (mf/deref refs/profiles)]
    [:div {:class (stl/css :review-summary)}
     [:div {:class (stl/css :review-summary-head)}
      [:span {:class (stl/css :review-summary-icon)}
       [:> i/icon* {:icon-id i/git-pull-request-arrow :size "m"}]]
      [:span {:class (stl/css :review-summary-label)}
       (tr "workspace.branches.apply.review-label")]
      [:span {:class (stl/css :review-summary-title)} (:title review)]]
     [:ul {:class (stl/css :review-summary-reviewers)}
      (for [reviewer (:reviews review)]
        (let [profile (get profiles (:profile-id reviewer))
              state   (reviewer-state reviewer)]
          [:li {:key (dm/str (:profile-id reviewer))
                :class (stl/css :review-summary-reviewer)}
           [:span {:class (stl/css :review-summary-who)}
            (when profile [:> avatar* {:profile profile :variant "S"}])
            [:span {:class (stl/css :review-summary-name)}
             (get profile :fullname "—")]]
           [:span {:class (stl/css-case :review-summary-state true
                                        :is-approved (= :approved state)
                                        :is-changes (= :changes-requested state))}
            (if (= :not-answered state)
              (tr "workspace.branches.apply.not-answered")
              (brui/verdict-label reviewer))]]))]]))

(mf/defc apply-branch-dialog*
  "Bring the changes of a branch into main, keeping the branch open. A
  branch with conflicts resolves them on the branch first, and a branch
  behind main is updated from main first: the main button takes the user
  there. The apply closes the open review of the branch, or, without
  one, is recorded as a review with the user as its reviewer, so the
  dialog also offers to request a review instead."
  {::mf/register modal/components
   ::mf/register-as :apply-branch}
  [{:keys [branch excluded]}]
  (let [;; the counts of the open branch are the freshest the client has:
        ;; the banner refreshes them on every save and focus
        context   (mf/deref branch-context)
        counts    (if (= (:id branch) (:id context)) context branch)

        reviews?  (dwbr/enabled?)
        ;; the reviews are read again when the dialog opens: the bar of
        ;; the branch loads them, and the review mode, which the link of
        ;; a review opens, has no such bar
        reviews-st (mf/deref refs/branch-reviews)
        reviews-loaded? (= :loaded (:status reviews-st))
        review    (when reviews?
                    (->> (:data reviews-st)
                         (filter #(and (= "open" (:status %))
                                       (= (:id branch) (:file-branch-id %))))
                         (first)))
        review    (brui/use-live-verdicts review)

        {:keys [action request-review pending empty] :as state}
        (apply-dialog counts review {:reviews reviews?})

        team      (mf/deref refs/team)
        can-edit? (boolean (get-in team [:permissions :can-edit]))
        end*      (mf/use-state false)
        end?      (deref end*)
        on-end    (mf/use-fn #(swap! end* not))

        ;; the comment comes filled with the title of the review it closes
        comment*  (mf/use-state (or (:title review) ""))
        comment   (deref comment*)

        ;; the dialog waits for the server: it closes on an apply that
        ;; went in, and a refusal keeps the comment (the data event tells
        ;; the user why)
        sending*  (mf/use-state false)
        sending?  (deref sending*)

        ;; what goes in and what stays out. The comparison of this branch
        ;; has the changes at hand; the dialog asks for them when it opens
        ;; from anywhere else, again if the branch changes meanwhile, and
        ;; waits for them: the user confirms a number, not a guess. When
        ;; they cannot be had the apply is still offered, without it
        diff-st   (mf/deref refs/branch-diff)
        mode      (mf/deref refs/compare-mode)
        compared  (compared-diff branch mode diff-st)
        asks?     (and (nil? compared) (= :apply action) (not empty))
        fetched*  (mf/use-state nil)
        fetched   (deref fetched*)
        counting? (or (and asks? (nil? fetched))
                      (and reviews? (not reviews-loaded?)))
        diff      (or compared (:diff fetched))

        {:keys [going-in left-out]}
        (mf/with-memo [diff excluded]
          (apply-counts diff excluded))

        ;; the open tasks of the branch: they go to main when it ends,
        ;; and their assignees can be told
        tasks*     (mf/use-state nil)
        open-tasks (mf/with-memo [tasks*]
                     (filterv (complement dwtk/closed?) (deref tasks*)))
        profiles   (mf/deref refs/profiles)
        assignees  (mf/with-memo [open-tasks profiles]
                     (->> open-tasks
                          (keep :assignee-id)
                          (distinct)
                          (keep #(get-in profiles [% :fullname]))
                          (vec)))
        notify*    (mf/use-state true)
        notify?    (deref notify*)
        on-notify  (mf/use-fn #(swap! notify* not))

        on-comment-change
        (mf/use-fn #(reset! comment* (dom/get-target-val %)))

        on-close
        (mf/use-fn #(st/emit! (modal/hide)))

        on-resolve
        (mf/use-fn
         (mf/deps branch)
         #(st/emit! (modal/hide)
                    (dwb/resolve-on-branch branch)))

        on-update
        (mf/use-fn
         (mf/deps branch)
         (fn [_]
           (st/emit! (modal/hide))
           (brc/confirm-update! branch)))

        on-request-review
        (mf/use-fn
         (mf/deps branch)
         (fn [_]
           (st/emit! (modal/hide))
           (modal/show! :create-branch-review {:branch branch})))

        ;; after an apply that completed the review and left changes out,
        ;; the user is offered a new review of what stays
        on-applied
        (mf/use-fn
         (mf/deps branch review left-out)
         (fn [_]
           (when (offers-new-review? review left-out)
             (modal/show! :branch-applied {:branch branch
                                           :review review
                                           :remaining left-out}))))

        offers-end (and (not counting?) (offers-end? state left-out can-edit?))

        ;; The branch name and "main" are highlighted (foreground-primary)
        ;; within the otherwise secondary-colored prompt. We wrap each of
        ;; them with a sentinel in the `tr` args and split on it, so the
        ;; whole sentence stays in a single translation and the (user
        ;; controlled) branch name is rendered as escaped text, not HTML. It
        ;; says what becomes of the branch, as the checkbox below decides.
        message-parts
        (let [sep  ""
              name (str sep "\"" (:name branch) "\"" sep)
              main (str sep (tr "workspace.branches.main") sep)]
          (str/split (if (and offers-end end?)
                       (tr "workspace.branches.apply.confirm-message-end" name main)
                       (tr "workspace.branches.apply.confirm-message" name main))
                     sep))

        on-submit
        (mf/use-fn
         (mf/deps branch comment excluded on-applied offers-end end? sending? notify?)
         (fn [_]
           (when-not sending?
             (reset! sending* true)
             (st/emit! (dwb/apply-branch-to-main
                        branch
                        {:comment    comment
                         :excluded   excluded
                         :end        (and offers-end end?)
                         :notify     notify?
                         :on-success (fn [answer]
                                       (st/emit! (modal/hide))
                                       (on-applied answer))
                         :on-error   (fn [_]
                                       (reset! sending* false))})))))]

    (mf/with-effect []
      (when reviews?
        (st/emit! (dwbr/fetch-branch-reviews))))

    (mf/with-effect [(:branch-file-id branch)]
      (when-let [file-id (:branch-file-id branch)]
        (let [sub (->> (rp/cmd! :get-file-tasks {:file-id file-id})
                       (rx/subs! #(reset! tasks* %)
                                 (fn [_] (reset! tasks* []))))]
          (fn [] (rx/dispose! sub)))))

    (mf/with-effect [asks? (:id branch) (:ahead counts)]
      (when asks?
        (let [sub (->> (rp/cmd! :get-file-branch-diff {:branch-id (:id branch)
                                                       :direction :branch->source})
                       (rx/subs! #(reset! fetched* {:diff %})
                                 (fn [_] (reset! fetched* {:diff nil}))))]
          (fn [] (rx/dispose! sub)))))

    [:> modal* {:is-open true
                :on-open-change (brui/on-dismiss on-close)}
     [:> modal-header* {:title (tr "workspace.branches.apply.confirm-title")}]

     [:> modal-content* {:class (stl/css :dialog-content)}
      [:p {:class (stl/css :modal-message)}
       (for [[idx part] (map-indexed vector message-parts)]
         (if (odd? idx)
           [:span {:key idx :class (stl/css :modal-message-emphasis)} part]
           [:span {:key idx} part]))]

      ;; what goes in comes first; nothing else in the dialog is about it
      (cond
        counting?
        [:p {:class (stl/css :field-hint)}
         (tr "workspace.branches.compare.loading")]

        (and (some? going-in) (pos? (+ going-in left-out)))
        [:> change-counts* {:going-in going-in
                            :left-out left-out
                            :tasks (count open-tasks)
                            :tasks-move (and offers-end end?)}])

      ;; the conflicts are resolved on the branch, and what main gained is
      ;; brought in, before anything goes into main
      (case action
        :resolve
        [:> context-notification* {:level :warning :type :context}
         (tr "workspace.branches.conflicts.resolve-first")]

        :update
        [:> context-notification* {:level :warning :type :context}
         (tr "workspace.branches.apply.behind")]

        nil)

      ;; the review this apply closes, with who has not answered yet
      (when (some? review)
        [:> review-summary* {:review review}])

      (when (and (some? review) (pos? pending))
        [:> context-notification* {:level :warning :type :context}
         (tr "workspace.branches.apply.pending-reviewers" (i18n/c pending))])

      ;; kept with the record of the apply, in the reviews dialog
      (when-not (= :resolve action)
        [:div {:class (stl/css :field)}
         [:label {:class (stl/css :field-label)
                  :for "apply-branch-comment"}
          (tr "workspace.branches.apply.comment-label")]
         [:> textarea* {:id "apply-branch-comment"
                        :class (stl/css :field-textarea)
                        :value comment
                        :max-length 4000
                        :on-change on-comment-change
                        :rows 3}]])

      ;; with every change going in, the branch can end in the same step
      (when offers-end
        [:div {:class (stl/css :field)}
         [:> checkbox* {:id "apply-branch-end"
                        :class (stl/css :end-checkbox)
                        :checked end?
                        :on-change on-end
                        :label (tr "workspace.branches.end.after-apply")}]
         [:span {:class (stl/css :field-hint)}
          (tr "workspace.branches.end.after-apply-hint")]
         ;; the open tasks go to main with the end: their people can know
         (when (and end? (seq assignees))
           [:div {:class (stl/css :notify)}
            [:> checkbox* {:id "apply-branch-notify"
                           :checked notify?
                           :on-change on-notify
                           :label (tr "workspace.branches.apply.notify" (i18n/c (count assignees)))}]
            [:span {:class (stl/css :field-hint)}
             (tr "workspace.branches.apply.notify-hint" (str/join ", " assignees))]])])

      (when (and (not counting?) (pos? left-out) (= :apply action))
        [:> context-notification* {:level :info :type :context}
         (tr "workspace.branches.apply.left-out-kept" (i18n/c left-out))])

      (when (= :apply action)
        [:> context-notification* {:level :info :type :context}
         (if (some? review)
           (tr "workspace.branches.apply.completes-review")
           (tr "workspace.branches.apply.no-review"))])]

     [:> modal-footer* {}
      [:> button* {:variant "secondary" :on-click on-close}
       (tr "labels.cancel")]
      (case action
        :resolve
        [:> button* {:variant "primary"
                     :icon i/git-merge-conflict
                     :on-click on-resolve}
         (tr "workspace.branches.conflicts.resolve")]

        :update
        [:> button* {:variant "primary"
                     :icon i/status-update
                     :on-click on-update}
         (tr "workspace.branches.update")]

        [:*
         (when request-review
           [:> button* {:variant "secondary"
                        :icon i/git-pull-request-create-arrow
                        :on-click on-request-review}
            (tr "workspace.branch-review.menu.request-review")])
         ;; the icon of the "Apply to branch" bar: one icon per action
         [:> button* {:variant "primary"
                      :icon i/git-branch
                      ;; nothing left in the selection, or on the branch
                      :disabled (or sending? empty counting? (= 0 going-in))
                      :on-click on-submit}
          (tr "workspace.branches.apply.apply-now")]])]]))

;; --- Confirmation for relevant branch actions (merge / update / materialize)


(defn- confirm-materialize!
  "Ask for confirmation before turning `branch` into an ordinary file: the
  branch stops being one, so it can no longer be compared or merged."
  [branch]
  (st/emit! (modal/show {:type :confirm
                         :title (tr "workspace.branches.materialize.title")
                         :message (tr "workspace.branches.materialize.message" (:name branch))
                         :accept-label (tr "workspace.branches.materialize.accept")
                         :accept-style :danger
                         :on-accept (fn [_] (st/emit! (dwb/materialize-branch (:branch-file-id branch))))})))

(defn- confirm-archive!
  "Ask for confirmation before archiving `branch`, or restoring it with
  `archived?` false. The confirmation takes the place of any open dialog."
  [branch archived?]
  (st/emit! (modal/show {:type :confirm
                         :title (if archived?
                                  (tr "workspace.branches.archive.title")
                                  (tr "workspace.branches.restore.title"))
                         :message (if archived?
                                    (tr "workspace.branches.archive.message" (:name branch))
                                    (tr "workspace.branches.restore.message" (:name branch)))
                         :accept-label (if archived?
                                         (tr "workspace.branches.menu.archive")
                                         (tr "workspace.branches.menu.restore"))
                         :accept-style :primary
                         :on-accept (fn [_] (st/emit! (dwb/archive-branch (:id branch) archived?)))})))

(defn- confirm-delete!
  "Ask for confirmation before deleting `branch`. `open-file-id`, when
  given, is the file to land on afterwards: the one the open branch comes
  from, because deleting it takes the open file away."
  ([branch] (confirm-delete! branch nil))
  ([branch open-file-id]
   (st/emit! (modal/show {:type :confirm
                          :title (tr "workspace.branches.delete.title")
                          :message (tr "workspace.branches.delete.message" (:name branch))
                          :accept-label (tr "labels.delete")
                          :accept-style :danger
                          :on-accept (fn [_] (st/emit! (dwb/delete-branch (:id branch) open-file-id)))}))))

;; --- Profiles shown as avatars

(defn- avatar-profile
  "The fields of a profile an avatar reads. The logged-in profile carries
  more, such as a `:theme` that is nil until the user picks one, which the
  avatar's schema refuses (it takes a string or nothing)."
  [profile]
  (select-keys profile [:id :fullname :email :photo-id :photo-url]))

;; --- Branch info dialog (read-only info card + editable description)

(mf/defc branch-info-dialog*
  {::mf/register modal/components
   ::mf/register-as :branch-info}
  [{:keys [branch]}]
  (let [profile   (mf/deref refs/profile)
        profiles  (mf/deref refs/profiles)
        team      (mf/deref refs/team)
        can-edit? (boolean (get-in team [:permissions :can-edit]))
        file-id   (mf/use-ctx ctx/current-file-id)
        desc-id   (mf/use-id)
        author    (or (get profiles (:created-by branch))
                      (when (= (:created-by branch) (:id profile)) (avatar-profile profile)))
        author?   (= (:created-by branch) (:id profile))
        ;; a branch is compared with main from the branch itself
        current?  (= file-id (:branch-file-id branch))
        status    (:status branch)
        merged?   (= "merged" status)
        archived? (= "archived" status)
        ;; only an open branch carries change counts
        open?     (= "open" status)

        ;; the `branch` prop is the row the dialog opened with: once a save
        ;; answers, the dialog shows the description the server stored
        saved*      (mf/use-state nil)
        description (or (deref saved*) (:description branch))

        editing?  (mf/use-state false)
        saving*   (mf/use-state false)
        saving?   (deref saving*)
        desc*     (mf/use-state (or (:description branch) ""))
        desc      (deref desc*)

        on-close       (mf/use-fn #(st/emit! (modal/hide)))
        on-edit        (mf/use-fn #(reset! editing? true))
        on-desc-change (mf/use-fn #(reset! desc* (dom/get-target-val %)))
        on-cancel      (mf/use-fn (mf/deps description)
                                  (fn [_]
                                    (reset! desc* (or description ""))
                                    (reset! editing? false)))
        ;; the editor closes only when the save answers: a refused save
        ;; keeps the draft, and the toast says why
        on-save        (mf/use-fn (mf/deps branch desc)
                                  (fn [_]
                                    (reset! saving* true)
                                    (st/emit! (dwb/set-branch-description
                                               (:id branch) (str/trim desc)
                                               {:on-success (fn [stored]
                                                              (reset! saved* (or stored ""))
                                                              (reset! saving* false)
                                                              (reset! editing? false))
                                                :on-error   (fn [_]
                                                              (reset! saving* false))}))))
        on-compare     (mf/use-fn (mf/deps branch)
                                  #(st/emit! (dwcp/enter branch)))
        on-open        (mf/use-fn (mf/deps branch)
                                  #(st/emit! (dwb/open-branch (:branch-file-id branch))))
        on-restore     (mf/use-fn (mf/deps branch)
                                  #(confirm-archive! branch false))
        on-materialize (mf/use-fn (mf/deps branch)
                                  #(confirm-materialize! branch))]
    [:> modal* {:is-open true
                :on-open-change (brui/on-dismiss on-close)}
     [:> brui/dialog-header* {:icon i/git-branch
                              :title (tr "workspace.branches.info.title")
                              :subtitle (:name branch)}
      [:span {:class (stl/css-case :info-status true
                                   :status-merged merged?
                                   :status-archived (= "archived" status)
                                   :status-open (= "open" status))}
       (case status
         "merged"   (tr "workspace.branches.info.status.merged")
         "archived" (tr "workspace.branches.info.status.archived")
         (tr "workspace.branches.info.status.open"))]]

     [:> modal-content* {:class (stl/css :dialog-content)}
      ;; description: shown read-only, editable inline by the author
      [:div {:class (stl/css :info-section)}
       [:div {:class (stl/css :info-section-head)}
        [:label {:class (stl/css :field-label) :for desc-id}
         (tr "workspace.branches.info.description")]
        (when (and author? (not (deref editing?)))
          [:> button* {:variant "ghost" :on-click on-edit} (tr "labels.edit")])]
       (if (deref editing?)
         [:div {:class (stl/css :info-desc-edit)}
          [:> textarea* {:id desc-id
                         :class (stl/css :field-textarea :info-desc-input)
                         :value desc
                         ;; the server's limit for a branch description
                         :max-length 4000
                         :on-change on-desc-change
                         :rows 3
                         :auto-focus true
                         :placeholder (tr "workspace.branches.info.description-placeholder")}]
          [:div {:class (stl/css :info-desc-actions)}
           [:> button* {:variant "secondary" :on-click on-cancel} (tr "labels.cancel")]
           [:> button* {:variant "primary" :disabled saving? :on-click on-save} (tr "labels.save")]]]
         (if (str/blank? description)
           [:p {:class (stl/css :info-desc-empty)} (tr "workspace.branches.info.description-empty")]
           [:p {:class (stl/css :info-desc)} description]))]

      ;; metadata
      [:dl {:class (stl/css :info-grid)}
       [:div {:class (stl/css :info-row)}
        [:dt {:class (stl/css :info-key)} (tr "workspace.branches.info.author")]
        [:dd {:class (stl/css :info-val)}
         (when author [:> avatar* {:profile author :variant "S"}])
         [:span (or (:fullname author) "—")]]]

       [:div {:class (stl/css :info-row)}
        [:dt {:class (stl/css :info-key)} (tr "workspace.branches.info.derived-from")]
        [:dd {:class (stl/css :info-val)}
         [:> i/icon* {:icon-id i/git-commit-vertical :size "s"}]
         [:span (or (:source-name branch) (tr "workspace.branches.main"))]]]

       (when (:created-at branch)
         [:div {:class (stl/css :info-row)}
          [:dt {:class (stl/css :info-key)} (tr "workspace.branches.info.created")]
          [:dd {:class (stl/css :info-val)}
           (-> (:created-at branch) ct/inst brc/date-time)]])

       (when (:updated-at branch)
         [:div {:class (stl/css :info-row)}
          [:dt {:class (stl/css :info-key)} (tr "workspace.branches.info.updated")]
          [:dd {:class (stl/css :info-val)}
           (some-> (:updated-at branch) ct/inst ct/timeago)]])

       (when open?
         [:div {:class (stl/css :info-row)}
          [:dt {:class (stl/css :info-key)} (tr "workspace.branches.info.changes")]
          [:dd {:class (stl/css :info-val :info-counts)}
           (if (counts-error? branch)
             [:span {:class (stl/css :count-error)
                     :title (tr "workspace.branches.counts.error")}
              [:> i/icon* {:icon-id i/triangle-alert :size "s"}]]
             [:*
              [:span {:class (stl/css-case :count true :has-changes (pos? (:ahead branch 0)))
                      :title (tr "workspace.branches.counts.ahead")}
               [:> i/icon* {:icon-id i/arrow-up :size "s"}] (dm/str (:ahead branch 0))]
              [:span {:class (stl/css-case :count true :is-behind true :has-changes (pos? (:behind branch 0)))
                      :title (tr "workspace.branches.counts.behind")}
               [:> i/icon* {:icon-id i/arrow-down :size "s"}] (dm/str (:behind branch 0))]
              (when (pos? (:conflicts branch 0))
                [:span {:class (stl/css :item-badge :badge-conflict)}
                 (tr "workspace.branches.banner.conflicts" (dm/str (:conflicts branch)))])])]])

       (when (:merged-at branch)
         [:div {:class (stl/css :info-row)}
          [:dt {:class (stl/css :info-key)} (tr "workspace.branches.info.merged")]
          [:dd {:class (stl/css :info-val)}
           (-> (:merged-at branch) ct/inst brc/date-time)]])]]

     ;; the dialog closes from its header; the footer only acts on the
     ;; branch. The work of a merged branch is in main: there is nothing
     ;; to compare. Another branch opens first, as it is compared from
     ;; its own file
     [:> modal-footer* {}
      (cond
        merged?
        nil

        current?
        [:> button* {:variant (if archived? "secondary" "primary")
                     :icon i/git-compare-arrows
                     :on-click on-compare}
         (tr "workspace.branches.compare")]

        :else
        [:> button* {:variant (if archived? "secondary" "primary")
                     :icon i/arrow-up-right
                     :on-click on-open}
         (tr "workspace.branches.open")])
      ;; an archived branch is read-only: it leaves the branch engine as an
      ;; ordinary file, or comes back to work restored, its primary action.
      ;; The buttons follow the bottom bar of an open archived branch
      (when (and archived? can-edit?)
        [:*
         [:> button* {:variant "secondary" :icon i/git-branch-minus :on-click on-materialize}
          (tr "workspace.branches.materialize.action")]
         [:> button* {:variant "primary" :icon i/history :on-click on-restore}
          (tr "workspace.branches.menu.restore")]])]]))

;; --- Branch list entry

;; --- What a branch offers, by permission
;;
;; Someone who can only view a branch keeps what reads it: its
;; information, the comparison with main and its review. The actions that
;; write are left out, since the server refuses them to a viewer.
;; `can-edit` is the team permission, `reviews` whether branch reviews are
;; on, and `can-close` whether the user may close the open review (its
;; author or a team admin).

(defn banner-primary
  "The action an open branch offers as the primary button of its bottom
  banner, most pressing first, for the branch context `ctx` and its open
  review `review`; nil when there is none."
  [{:keys [status ahead behind conflicts]} review {:keys [reviews can-edit]}]
  (when (= "open" status)
    (cond
      (and can-edit (pos? (or conflicts 0)))      :resolve
      (and can-edit (pos? (or behind 0)))         :update
      (and reviews (some? review))                :open-review
      ;; the changes are looked at first: a review is requested, and the
      ;; branch applied, from the comparison
      (pos? (or ahead 0))                         :compare)))

(defn banner-menu
  "The ids of the entries of the bottom banner's options menu, in order,
  without the action the banner already offers as `primary`. `reopen`
  says that the user can reopen the last review of the branch, closed
  without an apply. A \"separator\" goes before the delete entry."
  [{:keys [status ahead behind]} review primary {:keys [reviews can-edit can-close reopen]}]
  (let [open? (= "open" status)]
    (cond-> ["info"]
      (and can-edit open? (pos? (or behind 0)) (not= primary :update))
      (conj "update")

      ;; a branch without changes has nothing to review
      (and can-edit open? reviews (nil? review) (pos? (or ahead 0))
           (not= primary :request-review))
      (conj "request-review")

      ;; the review closed by hand comes back where it was closed
      (and open? reviews (nil? review) reopen)
      (conj "reopen-review")

      (and (some? review) (not= primary :open-review))
      (conj "open-review")

      (some? review)
      (conj "review-details")

      (and can-edit open? reviews (not= primary :merge))
      (conj "merge")

      (and (some? review) can-close)
      (conj "close-review")

      (and can-edit open?)
      (into ["rename" "archive" "materialize" "separator" "end"])

      ;; only a branch that is no longer open is deleted: an open one
      ;; ends, as its state decides
      (and can-edit (not open?))
      (into ["separator" "delete"]))))

(defn entry-menu
  "The ids of the entries of the options menu of the branch row `entry`,
  in order, for its open review `review`. `current` says the row is the
  open branch, which is compared rather than opened. The \"archive\"
  entry restores an archived branch. A \"separator\" goes before the
  delete entry."
  [{:keys [status ahead behind]} review {:keys [current reviews can-edit can-close]}]
  (let [merged? (= "merged" status)
        closed? (or merged? (= "archived" status))]
    (cond-> ["info"]
      (not merged?)
      (conj (if current "compare" "open"))

      (and can-edit (not closed?) (pos? (or behind 0)))
      (conj "update")

      ;; a branch without changes has nothing to review
      (and can-edit (not closed?) reviews (nil? review) (pos? (or ahead 0)))
      (conj "request-review")

      (some? review)
      (into ["open-review" "review-details"])

      (and can-edit (some? review))
      (conj "merge-review")

      (and (some? review) can-close)
      (conj "close-review")

      (and can-edit (not closed?))
      (conj "rename")

      (and can-edit (not merged?))
      (into ["archive" "materialize"])

      (and can-edit (not closed?))
      (into ["separator" "end"])

      (and can-edit closed?)
      (into ["separator" "delete"]))))

(defn- menu-label
  "The label of the menu entry `id`. `archived` turns the archive entry
  into the restore one."
  [id archived]
  (case id
    "info"           (tr "workspace.branches.menu.info")
    "compare"        (tr "workspace.branches.compare")
    "open"           (tr "workspace.branches.open")
    "update"         (tr "workspace.branches.update")
    "request-review" (tr "workspace.branch-review.menu.request-review")
    "open-review"    (tr "workspace.branch-review.actions.open-review")
    "reopen-review"  (tr "workspace.branch-review.actions.reopen")
    "review-details" (tr "workspace.branch-review.menu.review-details")
    "merge"          (tr "workspace.branches.apply.confirm-title")
    "merge-review"   (tr "workspace.branches.apply.confirm-title")
    "close-review"   (tr "workspace.branch-review.actions.close")
    "rename"         (tr "labels.rename")
    "archive"        (if archived
                       (tr "workspace.branches.menu.restore")
                       (tr "workspace.branches.menu.archive"))
    "materialize"    (tr "workspace.branches.materialize.action")
    "end"            (tr "workspace.branches.end.action")
    "delete"         (tr "labels.delete")))

(defn entry-key-opens?
  "Whether the key-down `event` on a branch row opens its branch, as a
  click on the row does: Enter or Space pressed on the row itself. A key
  pressed inside the row, in the rename input or on the options button,
  keeps its own meaning."
  [event]
  (and (or (kbd/enter? event) (kbd/space? event))
       (identical? (dom/get-target event) (dom/get-current-target event))))

(mf/defc branch-entry*
  {::mf/private true}
  [{:keys [entry profiles current pr menu-open? on-set-menu]}]
  (let [pr        (brui/use-live-verdicts pr)
        author    (get profiles (:created-by entry))
        ahead     (:ahead entry)
        behind    (:behind entry)
        main?     (:is-main entry)
        merged?   (= "merged" (:status entry))
        archived? (= "archived" (:status entry))
        ;; merged and archived branches are out of the flow: no counts, no
        ;; branch work, and dimmed in the list
        closed?   (or merged? archived?)

        ;; `pr` is the branch's open branch review (nil when none): the
        ;; review is a STATE of the branch, so the entry surfaces it as a
        ;; badge and swaps "Request review" for the review actions
        profile    (mf/deref refs/profile)
        team       (mf/deref refs/team)
        author?    (and pr (= (:created-by pr) (:id profile)))
        admin?     (boolean (get-in team [:permissions :is-admin]))
        can-edit?  (boolean (get-in team [:permissions :can-edit]))
        menu-ids   (entry-menu entry pr {:current current
                                         :reviews (dwbr/enabled?)
                                         :can-edit can-edit?
                                         :can-close (or author? admin?)})


        editing?   (mf/use-state false)

        ;; what the rename input holds, nil until the user types in it
        draft*     (mf/use-state nil)
        draft      (deref draft*)
        listing    (mf/deref branches)
        name-error (when (some? draft)
                     (get-name-error (dwb/get-branch-by-name (:data listing) draft (:id entry))))

        on-open
        (mf/use-fn
         (mf/deps entry editing?)
         (fn [_]
           (when-not (deref editing?)
             (st/emit! (dwb/open-branch (:branch-file-id entry))))))

        ;; the row is a button: Space must not scroll the list
        on-key-down
        (mf/use-fn
         (mf/deps on-open)
         (fn [event]
           (when (entry-key-opens? event)
             (dom/prevent-default event)
             (on-open event))))

        on-compare
        (mf/use-fn
         (mf/deps entry)
         (fn [event]
           (dom/stop-propagation event)
           (on-set-menu false)
           (st/emit! (dwcp/enter entry))))

        on-update
        (mf/use-fn
         (mf/deps entry)
         (fn [event]
           (dom/stop-propagation event)
           (on-set-menu false)
           (brc/confirm-update! entry)))

        on-toggle-menu
        (mf/use-fn (mf/deps on-set-menu menu-open?)
                   (fn [event]
                     (dom/stop-propagation event)
                     (on-set-menu (not menu-open?))))

        on-info
        (mf/use-fn
         (mf/deps entry)
         (fn [event]
           (dom/stop-propagation event)
           (on-set-menu false)
           (modal/show! :branch-info {:branch entry})))

        on-start-rename
        (mf/use-fn (fn [event]
                     (dom/stop-propagation event)
                     (on-set-menu false)
                     (reset! draft* nil)
                     (reset! editing? true)))

        ;; a name in use says so under the input: Enter waits for another
        ;; one, and leaving the input keeps the name the branch had
        on-rename-change
        (mf/use-fn #(reset! draft* (dom/get-target-val %)))

        on-request-review
        (mf/use-fn
         (mf/deps entry)
         (fn [event]
           (dom/stop-propagation event)
           (on-set-menu false)
           (modal/show! :create-branch-review {:branch entry})))

        on-open-review
        (mf/use-fn
         (mf/deps pr)
         (fn [event]
           (dom/stop-propagation event)
           (on-set-menu false)
           (st/emit! (dwbr/open-branch-review pr))))

        on-review-details
        (mf/use-fn
         (mf/deps pr)
         (fn [event]
           (dom/stop-propagation event)
           (on-set-menu false)
           (modal/show! :branch-review-info {:pr pr})))

        on-merge-review
        (mf/use-fn
         (mf/deps entry)
         (fn [event]
           (dom/stop-propagation event)
           (on-set-menu false)
           (brc/open-apply-dialog entry)))

        on-close-review
        (mf/use-fn
         (mf/deps pr)
         (fn [event]
           (dom/stop-propagation event)
           (on-set-menu false)
           (brui/confirm-close! pr)))

        on-rename-commit
        (mf/use-fn
         (mf/deps entry name-error)
         (fn [event]
           (let [value (str/trim (dom/get-target-val event))]
             (when (and (seq value) (nil? name-error) (not= value (:name entry)))
               (st/emit! (dwb/rename-branch (:id entry) value)))
             (reset! editing? false))))

        on-rename-key-down
        (mf/use-fn
         (mf/deps on-rename-commit name-error)
         (fn [event]
           (cond
             (kbd/enter? event) (when (nil? name-error)
                                  (on-rename-commit event))
             (kbd/esc? event)   (reset! editing? false))))

        on-archive
        (mf/use-fn (mf/deps entry archived?)
                   (fn [event]
                     (dom/stop-propagation event)
                     (on-set-menu false)
                     (confirm-archive! entry (not archived?))))

        on-delete
        (mf/use-fn
         (mf/deps entry)
         (fn [event]
           (dom/stop-propagation event)
           (on-set-menu false)
           (confirm-delete! entry)))

        on-end
        (mf/use-fn
         (mf/deps entry)
         (fn [event]
           (dom/stop-propagation event)
           (on-set-menu false)
           (modal/show! :end-branch {:branch entry})))

        ;; the exit door: the branch stops being a branch but keeps its
        ;; content, and the confirmation says so, because the branch row and
        ;; the link to main do not come back
        on-materialize
        (mf/use-fn
         (mf/deps entry)
         (fn [event]
           (dom/stop-propagation event)
           (on-set-menu false)
           (confirm-materialize! entry)))

        ;; what each entry of the options menu does (`entry-menu`)
        on-menu-action
        {"info"           on-info
         "compare"        on-compare
         "open"           on-open
         "update"         on-update
         "request-review" on-request-review
         "open-review"    on-open-review
         "review-details" on-review-details
         "merge-review"   on-merge-review
         "close-review"   on-close-review
         "rename"         on-start-rename
         "archive"        on-archive
         "materialize"    on-materialize
         "end"            on-end
         "delete"         on-delete}]

    [:li {:class (stl/css-case :branch-entry true
                               :is-archived closed?
                               :is-current current)
          :role "button"
          ;; the open branch is not a button: it takes no focus as a row
          :tab-index (when-not current 0)
          :on-click (when-not current on-open)
          :on-key-down (when-not current on-key-down)}
     [:div {:class (stl/css :branch-entry-icon)}
      [:> i/icon* {:icon-id (if main? i/git-commit-vertical i/git-branch)}]]

     [:div {:class (stl/css :branch-entry-body)}
      (if (deref editing?)
        [:> input* {:class (stl/css :branch-rename-input)
                    :aria-label (tr "workspace.branches.rename.title")
                    :default-value (:name entry)
                    :auto-focus true
                    :hint-message name-error
                    :hint-type (when (some? name-error) "error")
                    :on-click dom/stop-propagation
                    :on-change on-rename-change
                    :on-blur on-rename-commit
                    :on-key-down on-rename-key-down}]
        [:span {:class (stl/css :branch-entry-name)} (:name entry)])
      [:div {:class (stl/css :branch-entry-meta)}
       ;; Main is the default branch: always show it the same way (no avatar,
       ;; just the "Default branch" subtitle), even when it's the current branch
       (when (and author (not main?))
         [:> avatar* {:profile author :variant "S"}])
       [:span {:class (stl/css :branch-entry-author)}
        (if main?
          (tr "workspace.branches.main-subtitle")
          (:fullname author))]
       ;; the open review, marked as every list of branches marks it, on
       ;; the line of the author so the row keeps its height
       (when (some? pr)
         [:> brui/review-pill* {:pr pr}])]]

     [:div {:class (stl/css :branch-entry-aside)}
      (when (and (not closed?) (not main?))
        [:div {:class (stl/css :branch-entry-counts)}
         (if (counts-error? entry)
           [:span {:class (stl/css :count-error)
                   :title (tr "workspace.branches.counts.error")}
            [:> i/icon* {:icon-id i/triangle-alert :size "s"}]]
           [:*
            [:span {:class (stl/css-case :count true :has-changes (pos? (or ahead 0)))
                    :title (tr "workspace.branches.counts.ahead")}
             [:> i/icon* {:icon-id i/arrow-up :size "s"}]
             (dm/str ahead)]
            [:span {:class (stl/css-case :count true :is-behind true :has-changes (pos? (or behind 0)))
                    :title (tr "workspace.branches.counts.behind")}
             [:> i/icon* {:icon-id i/arrow-down :size "s"}]
             (dm/str behind)]])])

      ;; the row opens the branch on click: clicks on the menu, its
      ;; trigger and its items (portaled, but still in this React tree)
      ;; must not reach it
      (when-not main?
        [:div {:class (stl/css :branch-entry-menu)
               :on-click dom/stop-propagation}
         [:> menu* {:is-open menu-open?
                    :on-open-change on-set-menu
                    :placement "bottom end"
                    :trigger
                    (mf/html
                     [:> icon-button* {:variant "ghost"
                                       :icon i/menu
                                       :aria-label (tr "labels.options")
                                       :aria-pressed menu-open?
                                       :on-click on-toggle-menu}])}
          ;; a branch is compared with main from the branch itself: any
          ;; other one opens first. The review either ends merging the
          ;; branch or is closed, leaving it as a normal branch again
          (for [id menu-ids]
            (if (= "separator" id)
              [:> menu-separator* {:key id}]
              [:> menu-item* {:key id
                              :id id
                              :on-action (get on-menu-action id)}
               (menu-label id archived?)]))]])]]))

;; --- All branches dialog (the full list, with each branch's options)

(defn- branches-for-tab
  "The branch rows a tab of the all-branches dialog lists: the open ones,
  the open ones the profile created, or the archived ones. A merge deletes
  its branch, so no tab lists merged branches."
  [tab rows profile-id]
  (case tab
    "mine"     (filter #(and (= "open" (:status %)) (= profile-id (:created-by %))) rows)
    "archived" (filter #(= "archived" (:status %)) rows)
    (filter #(= "open" (:status %)) rows)))

(mf/defc branches-list-dialog*
  {::mf/register modal/components
   ::mf/register-as :branches-list}
  []
  (let [{:keys [data status]} (mf/deref branches)
        profiles       (mf/deref refs/profiles)
        profile        (mf/deref refs/profile)
        file           (mf/deref refs/file)
        branch-ctx     (mf/deref branch-context)
        prs            (mf/deref refs/branch-reviews)
        profile-id     (:id profile)

        profiles       (cond-> profiles
                         profile-id (assoc profile-id (avatar-profile profile)))

        prs-by-branch
        (mf/with-memo [prs]
          (when (dwbr/enabled?)
            (->> (:data prs)
                 (filter #(= "open" (:status %)))
                 (map (juxt :file-branch-id identity))
                 (into {}))))

        tab*      (mf/use-state "active")
        tab       (deref tab*)
        filter*   (mf/use-state "")
        filter-v  (deref filter*)

        ;; only one entry's options dropdown may be open at a time
        open-menu* (mf/use-state nil)
        open-menu  (deref open-menu*)
        ;; the DS menu closes every other open menu when one opens, and
        ;; each of them answers with `open?` false: closing one entry's
        ;; menu must not clear the menu another entry just opened
        set-menu   (mf/use-fn
                    (fn [k open?]
                      (swap! open-menu* (fn [current]
                                          (cond
                                            open?           k
                                            (= current k)   nil
                                            :else           current)))))

        matching
        (mf/with-memo [data filter-v]
          (filter #(or (str/blank? filter-v)
                       (str/includes? (str/lower (or (:name %) "")) (str/lower filter-v)))
                  data))

        tabs
        (mf/with-memo [data profile-id]
          (let [label (fn [text t] (dm/str text " (" (count (branches-for-tab t data profile-id)) ")"))]
            [{:id "mine"     :label (label (tr "workspace.branches.list.tab.mine") "mine")}
             {:id "active"   :label (label (tr "workspace.branches.list.tab.active") "active")}
             {:id "archived" :label (label (tr "workspace.branches.archived") "archived")}]))

        rows      (branches-for-tab tab matching profile-id)

        on-tab-change    (mf/use-fn #(reset! tab* %))
        on-filter-change (mf/use-fn #(reset! filter* (dom/get-target-val %)))

        ;; the input's wrapper takes the full width it is given: this
        ;; box sets that width, so the tabs keep room for their labels
        search
        (mf/html
         [:div {:class (stl/css :branches-list-search)}
          [:> input* {:variant "dense"
                      :icon i/search
                      :placeholder (tr "workspace.branches.search.placeholder")
                      :value filter-v
                      :on-change on-filter-change}]])

        on-open-change
        (mf/use-fn
         (fn [open?]
           (when-not open?
             (st/emit! (modal/hide)))))

        on-show-limits
        (mf/use-fn #(modal/show! :branch-limits {}))

        on-create
        (mf/use-fn #(modal/show! :create-branch {}))

        on-retry
        (mf/use-fn #(st/emit! (dwb/init-branches-state)))]

    ;; before paint, so a list from an earlier opening never shows in
    ;; place of the loading state
    (mf/with-layout-effect []
      (st/emit! (dwb/init-branches-state))
      (when (dwbr/enabled?)
        (st/emit! (dwbr/fetch-branch-reviews))))

    [:> modal* {:is-open true
                :on-open-change on-open-change
                :size "large"}
     [:> modal-header* {:title (tr "workspace.branches.list.title" (or (:source-name branch-ctx) (:name file)))}]
     [:> modal-content* {:class (stl/css :branches-list-content)}
      [:> tab-switcher* {:tabs tabs
                         :selected tab
                         :on-change on-tab-change
                         :scrollable-panel true
                         :action-button-position "end"
                         :action-button search
                         :class (stl/css :branches-list-tabs)}
       (cond
         (= status :loading)
         [:div {:class (stl/css :branches-empty) :role "status"}
          [:> empty-state* {:icon i/git-branch
                            :text (tr "workspace.branches.loading")}]]

         (= status :error)
         [:div {:class (stl/css :branches-empty) :role "alert"}
          [:> empty-state* {:icon i/triangle-alert
                            :text (tr "workspace.branches.list.error")}]
          [:> button* {:variant "secondary"
                       :icon i/reload
                       :on-click on-retry}
           (tr "labels.retry")]]

         (empty? rows)
         [:div {:class (stl/css :branches-empty)}
          [:> empty-state* {:icon i/git-branch
                            :text (tr "workspace.branches.list.empty")}]]

         :else
         [:ul {:class (stl/css :branches-entries :branches-list-entries)}
          (for [entry rows]
            (let [k (dm/str (:id entry))]
              [:> branch-entry* {:key k
                                 :entry entry
                                 :profiles profiles
                                 :current (= (:id entry) (:id branch-ctx))
                                 :pr (get prs-by-branch (:id entry))
                                 :menu-open? (= open-menu k)
                                 :on-set-menu (partial set-menu k)}]))])]]

     ;; the preview's limits belong where the feature is used: a user who
     ;; meets a refusal finds the reason here
     [:> modal-footer* {:variant "split"
                        :start (mf/html
                                [:> button* {:variant "ghost"
                                             :icon i/help
                                             :on-click on-show-limits}
                                 (tr "workspace.branches.limits.link")])
                        :end (let [;; branches only grow from main: on a
                                   ;; branch the button stays in place,
                                   ;; disabled, and says where branches
                                   ;; come from
                                   on-branch? (and (some? branch-ctx)
                                                   (= (:branch-file-id branch-ctx) (:id file)))
                                   button     (mf/html
                                               [:> button* {:variant "primary"
                                                            :icon i/git-branch-plus
                                                            :disabled on-branch?
                                                            :on-click on-create}
                                                (tr "workspace.branches.switcher.new")])]
                               (if on-branch?
                                 (mf/html
                                  [:> tooltip* {:content (tr "workspace.branches.switcher.new-from-main")
                                                :id "new-branch-disabled-tooltip"
                                                :tab-index 0}
                                   button])
                                 button))}]]))


;; --- Branch context banner (shown while editing a branch)

(defn banner-status
  "What the bottom banner says about the open branch, most pressing
  first and in the order of its primary action: merged, archived,
  conflicts, main moved, an open review (changes requested first), branch
  work. What main did never
  hides the work of the branch: conflicts and new changes of main say it
  after."
  [ctx pr]
  (let [ahead     (or (:ahead ctx) 0)
        behind    (or (:behind ctx) 0)
        conflicts (or (:conflicts ctx) 0)
        with-work (fn [label]
                    (cond-> label
                      (pos? ahead)
                      (dm/str " - " (tr "workspace.branches.banner.status.work" (i18n/c ahead)))))]
    (cond
      (= "merged" (:status ctx))
      {:id :merged
       :icon i/git-merge
       :label (tr "workspace.branches.banner.merged")}

      (= "archived" (:status ctx))
      {:id :archived
       :icon i/git-branch
       :label (tr "workspace.branches.banner.archived")}

      (counts-error? ctx)
      {:id :counts-error
       :icon i/triangle-alert
       :label (tr "workspace.branches.counts.error")}

      (pos? conflicts)
      {:id :conflicts
       :icon i/triangle-alert
       :label (with-work (tr "workspace.branches.banner.status.conflicts" (i18n/c conflicts)))}

      (pos? behind)
      {:id :behind
       :icon i/arrow-down
       :label (with-work (tr "workspace.branches.banner.status.behind" (i18n/c behind)))}

      (and (some? pr) (= "changes-requested" (:overall-verdict pr)))
      (let [[approvals total] (brui/current-approvals pr)]
        {:id :changes-requested
         :icon i/triangle-alert
         :label (tr "workspace.branches.banner.status.changes-requested"
                    (dm/str approvals) (dm/str total))})

      (some? pr)
      (let [[approvals total] (brui/current-approvals pr)]
        {:id :review
         :icon i/git-pull-request-arrow
         :label (tr "workspace.branches.banner.status.in-review"
                    (dm/str approvals) (dm/str total))})

      (pos? ahead)
      {:id :ahead
       :icon i/arrow-up
       :label (tr "workspace.branches.banner.status.ahead" (i18n/c ahead))}

      :else
      {:id :up-to-date
       :icon i/git-branch
       :label (tr "workspace.branches.banner.status.up-to-date")})))

(defn integration-label
  "What the bottom banner says while an update from main or an apply of
  the open branch `ctx` is in flight (`integration`, the store entry of
  the one running); nil when none is. The window reloads once it went
  in, so the banner says what it waits for meanwhile."
  [integration ctx]
  (when (= (:id ctx) (:branch-id integration))
    (case (:op integration)
      :update (tr "workspace.branches.banner.updating")
      :apply  (tr "workspace.branches.banner.applying")
      nil)))

(def ^:private banner-margin
  "The room, in pixels, the banner leaves free of the canvas at its
  widest: the rulers and as much on the other side."
  48)

(mf/defc compare-banner-content*
  "What the banner says and offers while the branch is compared with
  main, or the conflicts of a merge or an update are resolved: where the
  comparison stands, the way out and its main action."
  {::mf/private true}
  []
  (let [comparison (cc/use-comparison)
        {:keys [icon warning title detail exit action secondary]} (cc/bar comparison)]
    [:div {:class (stl/css :branch-banner-content)}
     [:div {:class (stl/css-case :branch-banner-icon true
                                 :branch-banner-icon-warning warning)}
      [:> i/icon* {:icon-id icon}]]
     [:div {:class (stl/css :branch-banner-text)}
      [:span {:class (stl/css :branch-banner-title)} title]
      [:span {:class (stl/css :branch-banner-review)} detail]]
     [:div {:class (stl/css :branch-banner-separator)}]
     [:div {:class (stl/css :branch-banner-actions)}
      (when (some? secondary)
        [:> button* {:variant "secondary"
                     :icon (:icon secondary)
                     :disabled (boolean (:disabled secondary))
                     :on-click (:on-click secondary)}
         (:label secondary)])
      (when (some? action)
        [:> button* {:variant "primary"
                     :icon (:icon action)
                     :disabled (boolean (:disabled action))
                     :on-click (:on-click action)}
         (:label action)])
      [:> icon-button* {:variant "ghost"
                        :icon (:icon exit)
                        :aria-label (:label exit)
                        :tooltip-placement "top"
                        :on-click (:on-click exit)}]]]))

(mf/defc branch-context-banner*
  [{:keys [file-id]}]
  (let [ctx         (mf/deref branch-context)
        comparing?  (some? (mf/deref refs/compare-mode))
        merged?     (= "merged" (:status ctx))
        archived?   (= "archived" (:status ctx))

        ;; it shares its level with the palettes: only one of them is open
        has-bar?    (some? ctx)
        vport       (mf/deref refs/workspace-vport)
        rulers?     (mf/deref refs/rulers?)
        bottom-bar  (mf/deref refs/bottom-bar)
        collapsed?  (and (some? bottom-bar) (not= :branch bottom-bar))
        on-toggle   (mf/use-fn #(st/emit! (dwlo/toggle-bottom-bar :branch)))

        ;; persistence status drives a refetch of the change counts on save
        persistence (mf/deref refs/persistence)
        pstatus     (:status persistence)

        ;; with branch reviews enabled the merge action moves behind the
        ;; kebab menu and requesting a review becomes the primary action
        ;; (or opening the branch's already-open branch review)
        prs-enabled? (dwbr/enabled?)
        ;; read on every render, whatever is shown: hooks keep their order
        reviews-data (:data (mf/deref refs/branch-reviews))
        open-pr      (when prs-enabled?
                       (->> reviews-data
                            (filter #(and (= "open" (:status %))
                                          (= (:id ctx) (:file-branch-id %))))
                            (first)))
        open-pr      (brui/use-live-verdicts open-pr)
        ;; the last review closed by hand, for its author or an admin to
        ;; reopen while no other one is open
        closed-pr    (when (and prs-enabled? (nil? open-pr))
                       (->> reviews-data
                            (filter #(and (= "closed" (:status %))
                                          (= (:id ctx) (:file-branch-id %))))
                            (sort-by :updated-at)
                            (last)))

        profile      (mf/deref refs/profile)
        team         (mf/deref refs/team)
        pr-author?   (and (some? open-pr) (= (:created-by open-pr) (:id profile)))
        admin?       (boolean (get-in team [:permissions :is-admin]))
        can-edit?    (boolean (get-in team [:permissions :can-edit]))
        allowed      {:reviews prs-enabled?
                      :can-edit can-edit?
                      :can-close (or pr-author? admin?)
                      :reopen (and (some? closed-pr)
                                   (or admin? (= (:created-by closed-pr) (:id profile))))}

        ;; the one action an open branch offers as its primary button, most
        ;; pressing first; the options menu leaves it out
        primary      (banner-primary ctx open-pr allowed)
        menu-ids     (banner-menu ctx open-pr primary allowed)

        menu-open*     (mf/use-state false)
        menu-open?     (deref menu-open*)
        on-toggle-menu (mf/use-fn #(swap! menu-open* not))
        on-menu-change (mf/use-fn #(reset! menu-open* %))

        on-compare   (mf/use-fn (mf/deps ctx) #(st/emit! (dwcp/enter ctx)))
        on-update    (mf/use-fn (mf/deps ctx) #(brc/confirm-update! ctx))
        on-open-main (mf/use-fn (mf/deps ctx) #(st/emit! (dwb/open-branch (:source-file-id ctx))))
        on-restore   (mf/use-fn (mf/deps ctx) #(confirm-archive! ctx false))
        on-materialize (mf/use-fn (mf/deps ctx) #(confirm-materialize! ctx))
        on-resolve   (mf/use-fn (mf/deps ctx) #(st/emit! (dwcp/enter ctx) (dwcp/start-resolve)))

        on-open-review
        (mf/use-fn
         (mf/deps open-pr)
         #(st/emit! (dwbr/open-branch-review open-pr)))

        ;; the same options as the branch's entry in the branch list;
        ;; deleting the open branch lands on the file it comes from
        on-menu-action
        (mf/use-fn
         (mf/deps ctx open-pr closed-pr)
         (fn [action]
           (case action
             "info"           (modal/show! :branch-info {:branch ctx})
             "update"         (brc/confirm-update! ctx)
             "request-review" (modal/show! :create-branch-review {:branch ctx})
             "open-review"    (st/emit! (dwbr/open-branch-review open-pr))
             "reopen-review"  (st/emit! (dwbr/reopen-branch-review (:id closed-pr)))
             "review-details" (modal/show! :branch-review-info {:pr open-pr})
             "merge"          (brc/open-apply-dialog ctx)
             "close-review"  (brui/confirm-close! open-pr)
             "rename"         (modal/show! :rename-branch {:branch ctx})
             "archive"        (confirm-archive! ctx true)
             "materialize"    (confirm-materialize! ctx)
             "end"            (modal/show! :end-branch {:branch ctx})
             "delete"         (confirm-delete! ctx (:source-file-id ctx))
             nil)))

        status     (banner-status ctx open-pr)
        integrating (integration-label (mf/deref branch-integration) ctx)

        ;; a branch an apply took whole into main says so, and offers to end
        merges     (:data (mf/deref branch-merges))
        fully-applied (fully-applied? ctx merges)
        on-end     (mf/use-fn (mf/deps ctx) #(modal/show! :end-branch {:branch ctx}))

        handle-label (if collapsed?
                       (tr "workspace.branches.banner.expand")
                       (tr "workspace.branches.banner.collapse"))

        ;; the tasks of the open review that still need the user's work
        tasks      (mf/deref refs/tasks)
        my-tasks   (mf/with-memo [tasks open-pr profile]
                     (when (some? open-pr)
                       (count (dwtk/tasks-for (dwtk/review-tasks (vals tasks) (:id open-pr))
                                              (:id profile)))))

        on-my-tasks
        (mf/use-fn
         (fn [_]
           (st/emit! (dwrv/set-panel-tab :tasks)
                     (dwrv/set-task-filter :mine)
                     (dwd/select-for-drawing :comments))))]

    ;; the applies of the branch tell a fully applied branch from a new one,
    ;; and they only matter once nothing is ahead
    (mf/with-effect [file-id (:id ctx) (:ahead ctx)]
      (when (and (= "open" (:status ctx)) (= 0 (:ahead ctx)))
        (st/emit! (dwb/fetch-branch-merges))))

    (mf/with-effect [file-id]
      (when (contains? cf/flags :branching)
        (st/emit! (dwb/fetch-branch-context)
                  ;; what the command that led to this file has to say
                  (dwb/show-kept-toast file-id)))
      ;; the primary action depends on whether the branch already has an
      ;; open branch review, and the bar counts the tasks for the user
      (when (dwbr/enabled?)
        (st/emit! (dwbr/fetch-branch-reviews)
                  (dwtk/fetch-tasks))))

    ;; refresh the change counts every time a save settles (and when
    ;; returning to the tab, so "main advanced" is surfaced too)
    (mf/with-effect [pstatus]
      (when (and (= :saved pstatus) (contains? cf/flags :branching))
        (st/emit! (dwb/fetch-branch-context))
        ;; an edit of the branch makes the verdicts given before it stale
        (when (some? open-pr)
          (st/emit! (dwbr/fetch-branch-reviews)))))

    ;; and now and then, so main moving on shows while the user works
    (mf/with-effect [file-id]
      (when (contains? cf/flags :branching)
        (st/emit! (dwb/watch-source))
        (fn [] (st/emit! (dwb/stop-watching-source)))))

    (mf/with-effect []
      (let [key (events/listen globals/window "focus"
                               (fn [_]
                                 (when (contains? cf/flags :branching)
                                   (st/emit! (dwb/fetch-branch-context)))))]
        (fn [] (events/unlistenByKey key))))

    ;; a file that is not a branch has no bar, and the palettes stay as ever
    (mf/with-effect [has-bar?]
      (when has-bar?
        (st/emit! (dwlo/mount-bottom-bars))
        (fn [] (st/emit! (dwlo/unmount-bottom-bars)))))

    (when ctx
      [:div {:id "branch-banner"
             :style (when (some? vport)
                      ;; never wider than the canvas: the text of the
                      ;; banner gives way first
                      #js {"insetInlineStart" (dm/str (brui/canvas-center vport rulers?) "px")
                           "maxInlineSize" (dm/str (- (:width vport) banner-margin) "px")})
             :class (stl/css-case :branch-banner true
                                  :branch-banner-merged (or merged? archived?)
                                  :is-collapsed collapsed?)}
       [:button {:class (stl/css :branch-banner-handle)
                 :title handle-label
                 :aria-label handle-label
                 :on-click on-toggle}
        [:div {:class (stl/css :branch-banner-handle-btn)}]]
       ;; the header row names the branch; the banner says where it
       ;; stands and offers what to do next. While it is compared with
       ;; main, the banner belongs to the comparison
       (cond
         ;; nothing to offer while the branch is being updated or applied
         (some? integrating)
         [:div {:class (stl/css :branch-banner-content)
                :role "status"}
          [:div {:class (stl/css :branch-banner-icon)}
           [:> i/icon* {:icon-id i/status-update}]]
          [:div {:class (stl/css :branch-banner-text)}
           [:span {:class (stl/css :branch-banner-title)} integrating]]]

         comparing?
         [:> compare-banner-content* {}]

         :else
         [:div {:class (stl/css :branch-banner-content)}
          [:div {:class (stl/css-case :branch-banner-icon true
                                      :branch-banner-icon-warning (contains? #{:conflicts :counts-error :changes-requested} (:id status)))}
           [:> i/icon* {:icon-id (:icon status)}]]
          [:div {:class (stl/css :branch-banner-text)}
           [:span {:class (stl/css :branch-banner-title)
                   :title (:label status)}
            (:label status)]
           (when fully-applied
             [:span {:class (stl/css :fully-applied-badge)}
              (tr "workspace.branches.fully-applied")])
           (when (some? open-pr)
             [:span {:class (stl/css :branch-banner-review)} (:title open-pr)])]
          [:div {:class (stl/css :branch-banner-separator)}]

          (when (pos? (or my-tasks 0))
            [:*
             [:> brui/banner-button* {:class (stl/css :branch-banner-tasks)
                                      :on-click on-my-tasks}
              [:> i/icon* {:icon-id i/view-as-list :size "s"}]
              (tr "workspace.tasks.for-you-count" (i18n/c my-tasks))]
             [:div {:class (stl/css :branch-banner-separator)}]])

          [:div {:class (stl/css :branch-banner-actions)}
           (cond
             merged?
             [:> button* {:variant "secondary"
                          :icon i/arrow-up-right
                          :on-click on-open-main}
              (tr "workspace.branches.banner.view-main")]

             ;; an archived branch was set aside unmerged and is read-only: it
             ;; can be compared with main, brought back to work, or taken out
             ;; as an ordinary file
             archived?
             [:*
              [:> button* {:variant "secondary"
                           :icon i/git-compare-arrows
                           :on-click on-compare}
               (tr "workspace.branches.compare")]
              (when can-edit?
                [:*
                 [:> button* {:variant "secondary"
                              :icon i/git-branch-minus
                              :on-click on-materialize}
                  (tr "workspace.branches.materialize.action")]
                 [:> button* {:variant "primary"
                              :icon i/history
                              :on-click on-restore}
                  (tr "workspace.branches.menu.restore")]])]

             :else
             [:*
              [:> button* {:variant (if (= primary :compare) "primary" "secondary")
                           :icon i/git-compare-arrows
                           :on-click on-compare}
               (tr "workspace.branches.compare")]

              (when (and fully-applied can-edit?)
                [:> button* {:variant "secondary"
                             :on-click on-end}
                 (tr "workspace.branches.end.action")])

              ;; with branch reviews enabled the primary flow is asking for a
              ;; review (merging moves to the options menu)
              (case primary
                :resolve
                [:> button* {:variant "primary"
                             :icon i/git-merge-conflict
                             :on-click on-resolve}
                 (tr "workspace.branches.conflicts.resolve")]

                :update
                [:> button* {:variant "primary"
                             :icon i/status-update
                             :on-click on-update}
                 (tr "workspace.branches.update")]

                :open-review
                [:> button* {:variant "primary"
                             :icon i/git-pull-request-arrow
                             :on-click on-open-review}
                 (tr "workspace.branch-review.actions.open-review")]


                nil)])

           ;; the branch's options, minus what the banner already offers as
           ;; a button; the banner sits at the bottom of the canvas, so the
           ;; menu opens upwards
           [:div {:class (stl/css :branch-banner-menu)}
            [:> menu* {:is-open menu-open?
                       :on-open-change on-menu-change
                       :on-action on-menu-action
                       :placement "top end"
                       :trigger
                       (mf/html
                        [:> icon-button* {:variant "ghost"
                                          :icon i/menu
                                          :aria-label (tr "labels.options")
                                          :aria-pressed menu-open?
                                          :on-click on-toggle-menu}])}
             (for [id menu-ids]
               (if (= "separator" id)
                 [:> menu-separator* {:key id}]
                 [:> menu-item* {:key id :id id}
                  (menu-label id false)]))]]]])])))
