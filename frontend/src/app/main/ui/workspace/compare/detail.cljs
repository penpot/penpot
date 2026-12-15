;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.compare.detail
  "The right sidebar of the compare mode: the navigator that goes
  through the list, the change or the conflict chosen in it with the
  verdict on it, and under it the comments and the tasks on its layer."
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data.macros :as dm]
   [app.common.files.branch-merge :as bm]
   [app.main.data.workspace.compare :as dwcp]
   [app.main.data.workspace.tasks :as dwtk]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.heading :refer [heading*]]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.main.ui.ds.product.empty-state :refer [empty-state*]]
   [app.main.ui.ds.product.progress-bar :refer [progress-bar*]]
   [app.main.ui.shortcuts :refer [shortcuts-keys*]]
   [app.main.ui.workspace.compare.common :as cc]
   [app.main.ui.workspace.review.panel :refer [thread-card*]]
   [app.main.ui.workspace.review.tasks :refer [task-list*]]
   [app.main.ui.workspace.sidebar.branch-compare.common :as brc]
   [app.main.ui.workspace.sidebar.branch-compare.detail :as brd]
   [app.util.i18n :refer [tr]]
   [rumext.v2 :as mf]))

(defn- on-resolve
  []
  (st/emit! (dwcp/start-resolve)))

(defn- on-attr
  [attr]
  (st/emit! (dwcp/set-attr attr)))

(mf/defc navigator*
  "Goes through the rows of the list one at a time: each arrow next to
  the key that does the same, the place of the row chosen between them,
  while resolving the key that goes to the next thing to decide and,
  under them, how far the review or the decisions are."
  {::mf/private true}
  [{:keys [comparison]}]
  (let [{:keys [rows selected phase model viewed conflicts]} comparison
        resolving?  (= phase :resolve)
        index       (or (cc/row-position rows selected) 0)
        total       (count rows)
        counted     (:counted model)
        done        (if resolving?
                      (count (:decided conflicts))
                      (count (filter #(contains? viewed (dwcp/item-key %)) counted)))
        goal        (if resolving? (count (:conflicts conflicts)) (count counted))
        on-previous (mf/use-fn (mf/deps comparison) #(cc/select-step comparison -1))
        on-next     (mf/use-fn (mf/deps comparison) #(cc/select-step comparison 1))]
    [:div {:class (stl/css :navigator)
           :role "region"
           :aria-label (if resolving?
                         (tr "workspace.compare.navigator.decisions")
                         (tr "workspace.compare.navigator.changes"))}
     ;; each arrow sits next to its key, the place in the list between
     ;; them; the buttons name their keys for assistive technology
     [:div {:class (stl/css :navigator-row)}
      [:div {:class (stl/css :navigator-side)}
       [:span {:aria-hidden true}
        [:> shortcuts-keys* {:content "k" :command :compare-step}]]
       [:> icon-button* {:variant "ghost"
                         :icon i/arrow-left
                         :aria-label (tr "workspace.review.changes.previous")
                         :aria-keyshortcuts "K"
                         :disabled (zero? total)
                         :on-click on-previous}]]
      [:> text* {:as "span" :typography t/body-small :class (stl/css :navigator-count)}
       (tr "workspace.review.changes.position" (inc index) total)]
      [:div {:class (stl/css :navigator-side :navigator-side-end)}
       [:> icon-button* {:variant "ghost"
                         :icon i/arrow-right
                         :aria-label (tr "workspace.review.changes.next")
                         :aria-keyshortcuts "J"
                         :disabled (zero? total)
                         :on-click on-next}]
       [:span {:aria-hidden true}
        [:> shortcuts-keys* {:content "j" :command :compare-step}]]]]
     (when resolving?
       [:div {:class (stl/css :navigator-pending-key) :aria-hidden true}
        [:> shortcuts-keys* {:content "n" :command :compare-next-pending}]
        [:> text* {:as "span" :typography t/body-small :class (stl/css :navigator-key-label)}
         (tr "workspace.compare.navigator.next-key")]])
     [:> progress-bar* {:value done
                        :total goal
                        :class (stl/css :navigator-progress)
                        :aria-label (if resolving?
                                      (tr "workspace.compare.bar.decided" (str done) (str goal))
                                      (tr "workspace.branches.compare.footer.viewed"
                                          (str done) (str goal)))}]]))

(mf/defc viewed-verdict*
  "Marks the change chosen as viewed and goes to the next one not viewed
  yet; on a change viewed already it clears the mark. The button shows
  its key."
  {::mf/private true}
  [{:keys [comparison]}]
  (let [{:keys [item]} comparison
        viewed?   (cc/viewed? comparison)
        on-toggle (mf/use-fn (mf/deps comparison) #(cc/toggle-viewed comparison))]
    ;; once viewed the button steps back: the mark is done, clearing it
    ;; is the rare way back
    [:> button* {:variant (if viewed? "secondary" "primary")
                 :class (stl/css :wide-action)
                 :aria-keyshortcuts "R"
                 :disabled (nil? item)
                 :on-click on-toggle}
     (if viewed?
       (tr "workspace.compare.navigator.mark-not-viewed")
       (tr "workspace.compare.navigator.mark-viewed"))
     ;; `aria-keyshortcuts` names the key for assistive technology
     [:span {:aria-hidden true}
      [:> shortcuts-keys* {:content "r" :command :compare-mark-viewed}]]]))

(mf/defc keep-verdict*
  "Keeps main or the branch for the property in turn of the conflict
  chosen, and goes to the next thing to decide."
  {::mf/private true}
  [{:keys [comparison]}]
  (let [on-keep-main   (mf/use-fn (mf/deps comparison) #(cc/keep-side comparison :source))
        on-keep-branch (mf/use-fn (mf/deps comparison) #(cc/keep-side comparison :branch))]
    [:div {:class (stl/css :keep-choices)}
     [:> button* {:variant "secondary" :class (stl/css :wide-action) :on-click on-keep-main}
      (tr "workspace.compare.verdict.keep-main")]
     [:> button* {:variant "secondary" :class (stl/css :wide-action) :on-click on-keep-branch}
      (tr "workspace.compare.verdict.keep-branch")]]))

(mf/defc change*
  "The change chosen while comparing, with what can be done about it."
  {::mf/private true}
  [{:keys [comparison]}]
  (let [{:keys [item model data copies incoming excluded]} comparison
        objects     (get-in data [:pages-index (:page-id item) :objects])
        ;; only a layer the open file has can be edited
        editable?   (and (= :shape (:kind item)) (contains? objects (:id item)))
        selectable? (brc/selectable-item? item)
        on-edit     (mf/use-fn (mf/deps item) #(st/emit! (dwcp/edit-layer item)))
        on-toggle   (mf/use-fn (mf/deps comparison) #(cc/toggle-excluded comparison))]
    [:> brd/change-detail* {:item item
                            :items (:items model)
                            :inner (get (:cascades model) (dwcp/item-key item))
                            :copies copies
                            :data data
                            ;; the mode only opens on the branch file
                            :open-side :branch
                            :incoming incoming
                            :excluded (and selectable? (contains? excluded (:key item)))
                            :navigator (mf/html [:> navigator* {:comparison comparison}])
                            :verdict (mf/html [:> viewed-verdict* {:comparison comparison}])
                            :on-edit (when editable? on-edit)
                            :on-toggle (when selectable? on-toggle)
                            :toggle-key "x"
                            :on-resolve (when (brc/conflict? item) on-resolve)}]))

(mf/defc conflict*
  "The conflict chosen while resolving."
  {::mf/private true}
  [{:keys [comparison is-review]}]
  (let [{:keys [item res attr branch data copies]} comparison
        ;; the buttons decide the property in turn; once every property
        ;; has a choice, the outcome offers the way back instead
        keep?     (and (brc/per-attr? item) (not (bm/conflict-resolved? item res)))
        on-pick   (mf/use-fn (mf/deps comparison) #(cc/pick-attr comparison %1 %2))
        on-choose (mf/use-fn (mf/deps comparison) #(cc/choose-side comparison %))
        on-clear  (mf/use-fn (mf/deps comparison) #(cc/clear-choice comparison))]
    [:> brd/conflict-detail* {:conflict item
                              :res res
                              :attr (brc/pending-attr item res attr)
                              :branch-name (:name branch)
                              :is-review is-review
                              :copies copies
                              :data data
                              :navigator (mf/html [:> navigator* {:comparison comparison}])
                              :verdict (when keep?
                                         (mf/html [:> keep-verdict* {:comparison comparison}]))
                              :on-pick on-pick
                              :on-choose on-choose
                              :on-clear on-clear
                              :on-attr on-attr}]))

(defn layer-threads
  "The comment threads of `threads` (by id) on the layer `layer-id` that
  wait for an answer, in the order they were opened."
  [threads layer-id]
  (->> (vals threads)
       (filter #(and (= layer-id (:shape-id %)) (not (:is-resolved %))))
       (sort-by :seqn)
       (vec)))

(defn layer-tasks
  "The tasks of `tasks` (by id) on the layer `layer-id` still to be done
  or verified."
  [tasks layer-id]
  (->> (vals tasks)
       (filter #(and (= layer-id (:shape-id %)) (not (dwtk/closed? %))))
       (vec)))

(mf/defc context-head*
  {::mf/private true}
  [{:keys [icon label]}]
  [:> heading* {:level 3 :typography t/body-small :class (stl/css :context-head)}
   [:> i/icon* {:icon-id icon :size "s" :class (stl/css :context-icon)}]
   label])

(mf/defc layer-context*
  "What else the layer of `item` carries: the comments that wait for an
  answer and the tasks still open on it, for the context of its change.
  Nothing for an entry that is no layer, or a layer without them."
  {::mf/private true}
  [{:keys [item data]}]
  (let [threads  (mf/deref refs/threads)
        tasks    (mf/deref refs/tasks)
        clocal   (mf/deref refs/comments-local)
        layer-id (when (= :shape (:kind item)) (:id item))
        on-layer (mf/with-memo [threads layer-id]
                   (if layer-id (layer-threads threads layer-id) []))
        todo     (mf/with-memo [tasks layer-id]
                   (if layer-id (layer-tasks tasks layer-id) []))
        objects  (dm/get-in data [:pages-index (:page-id item) :objects])]
    (when (or (seq on-layer) (seq todo))
      [:div {:class (stl/css :context)}
       (when (seq on-layer)
         [:section {:class (stl/css :context-group)}
          [:> context-head* {:icon i/comments
                             :label (tr "workspace.compare.layer.comments" (count on-layer))}]
          (for [thread on-layer]
            [:> thread-card* {:key (dm/str (:id thread))
                              :thread thread
                              :objects objects
                              :show-review true
                              :is-open (= (:id thread) (:open clocal))}])])
       (when (seq todo)
         [:section {:class (stl/css :context-group)}
          [:> context-head* {:icon i/view-as-list
                             :label (tr "workspace.compare.layer.tasks" (count todo))}]
          [:> task-list* {:tasks todo :show-review true}]])])))

(mf/defc compare-detail*
  []
  (let [comparison (cc/use-comparison)
        preview    (mf/deref refs/branch-review-preview)
        review?    (some? preview)
        {:keys [item phase status rows]} comparison
        resolving? (= phase :resolve)
        first-key  (some-> (first rows) dwcp/item-key)
        on-first   (mf/use-fn (mf/deps first-key) #(st/emit! (dwcp/select first-key)))]
    (cond
      (nil? item)
      [:div {:class (stl/css :empty)}
       (when (or (= status :loaded) resolving?)
         [:*
          [:> empty-state* {:icon i/git-compare-arrows
                            :text (tr "workspace.branches.compare.select-hint")}]
          (when (some? first-key)
            [:> button* {:variant "secondary" :class (stl/css :first-action) :on-click on-first}
             (if resolving?
               (tr "workspace.compare.navigator.review-first-conflict")
               (tr "workspace.compare.navigator.review-first"))])])]

      (= phase :resolve)
      [:div {:class (stl/css :compare-detail)}
       [:> conflict* {:comparison comparison :is-review review?}]
       [:> layer-context* {:item item :data (:data comparison)}]]

      :else
      [:div {:class (stl/css :compare-detail)}
       [:> change* {:comparison comparison}]
       [:> layer-context* {:item item :data (:data comparison)}]])))
