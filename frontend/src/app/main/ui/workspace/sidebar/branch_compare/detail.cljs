;; This Source Code Form is subject to the terms of the Mozilla Public
;; License v. 2.0. If a copy of the MPL was not distributed with this
;; file You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.sidebar.branch-compare.detail
  "The detail of the entry chosen in a comparison, in blocks under a
  line as the design tab draws its sections. A change says what it did,
  property by property, as `before → after`, and what else comes with
  it. A conflict shows the properties both sides changed, main's value
  beside the branch's: while resolving each one is a segmented control
  that keeps one value. What one side changed alone, and what the copy
  rule decided, merges as it is, in a block of its own."
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data.macros :as dm]
   [app.common.files.branch-merge :as bm]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.heading :refer [heading*]]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.main.ui.ds.product.branch-pill :refer [branch-pill*]]
   [app.main.ui.ds.product.tag :refer [tag*]]
   [app.main.ui.shortcuts :refer [shortcuts-keys*]]
   [app.main.ui.workspace.sidebar.branch-compare.common :as brc]
   [app.main.ui.workspace.sidebar.branch-compare.facts :as brf]
   [app.main.ui.workspace.sidebar.branch-compare.layout :as brl]
   [app.util.clipboard :as clipboard]
   [app.util.i18n :as i18n :refer [tr]]
   [cuerdas.core :as str]
   [rumext.v2 :as mf]))

;; --- Head

(defn- place
  "Where entry `item` is, in words: its page and top board for a layer,
  the name of its type for anything else."
  [item data]
  (if (= :shape (:kind item))
    (let [page  (get-in data [:pages-index (:page-id item)])
          board (brc/top-board (:objects page) (:id item))]
      (str/join " / " (remove nil? [(:name page) (:name board)])))
    (brc/type-label item)))

(defn toggle-label
  "The label of the button that leaves a change out of the integration,
  or brings it back in when `excluded`: the apply for the branch's own
  changes, the update for main's (`incoming`)."
  [excluded incoming]
  (cond
    (and excluded incoming) (tr "workspace.compare.action.include-update")
    excluded                (tr "workspace.compare.action.include-apply")
    incoming                (tr "workspace.compare.action.leave-out-update")
    :else                   (tr "workspace.compare.action.leave-out-apply")))

(mf/defc detail-head*
  "The name of the entry with its tags (`children`) and, under them, where
  it is and what happened to it. A `navigator` goes over them all."
  {::mf/private true}
  [{:keys [title place summary navigator children]}]
  [:div {:class (stl/css :head)}
   navigator
   [:div {:class (stl/css :head-row)}
    [:> heading* {:level 3 :typography t/body-large :class (stl/css :title)} title]
    children]
   [:> text* {:as "p" :typography t/body-small :class (stl/css :summary)}
    (str/join " - " (remove str/blank? [place summary]))]])

(mf/defc status-tag*
  {::mf/private true}
  [{:keys [status]}]
  (case status
    :added    [:> tag* {:tone "success"} (tr "workspace.branches.status.added")]
    :deleted  [:> tag* {:tone "error"} (tr "workspace.branches.status.deleted")]
    :conflict [:> tag* {:tone "warning"} (tr "workspace.branches.status.conflict")]
    :settled  [:> tag* {} (tr "workspace.branches.compare.copies.settled-tag")]
    [:> tag* {:tone "info"} (tr "workspace.branches.status.modified")]))

;; --- Blocks

(mf/defc copies-note*
  "On a conflict about a component's main: how many copies the choice
  also decides, since they follow the main the merge keeps."
  {::mf/private true}
  [{:keys [n]}]
  (when (and (some? n) (pos? n))
    [:> text* {:as "p" :typography t/body-small :class (stl/css :summary)}
     (tr "workspace.branches.compare.copies.affected" (i18n/c n))]))

(defn- choice-rows
  "The properties of `conflict` both sides changed, the ones a choice
  is about. A text is chosen as any other value, unless each side edited
  a paragraph of its own (`brc/loses-work?`): then it asks apart, with its
  paragraphs."
  [conflict]
  (when (brc/per-attr? conflict)
    (filterv #(not (and (= :content (:attr %)) (brc/loses-work? conflict)))
             (brc/conflict-choices conflict))))

(defn- from-label
  "Who gave the value of a row that merges as it is, or nil for a value
  the copy rule decided: the block already says so, and its value box
  takes the width of one side of a changed row."
  [from]
  (case from
    :source (tr "workspace.branches.compare.main")
    :branch (tr "workspace.branches.compare.branch")
    nil))

(mf/defc merged-block*
  "What merges as it is with a conflict (`brc/merged-rows`): each
  property with the value it keeps, or the token it comes from, and who
  gave it. `res` are the choices made so far: they can leave a value
  without its token. It opens folded unless `is-open-at-start`."
  {::mf/private true}
  [{:keys [conflict res is-open-at-start]}]
  (let [rows      (mf/with-memo [conflict res] (brc/merged-rows conflict res))
        open*     (mf/use-state (boolean is-open-at-start))
        on-toggle (mf/use-fn #(swap! open* not))]
    (when (seq rows)
      [:> brl/block* {:title (tr "workspace.compare.section.merges")
                      :total (count rows)
                      :is-open @open*
                      :on-toggle on-toggle}
       (for [[index {:keys [label value token text side from]}] (map-indexed vector rows)]
         (let [from-text  (from-label from)
               side-label (or text
                              (when (and (nil? value) (nil? token))
                                (brc/side-label side)))]
           [:> brl/prop-row* {:key index :label label}
            (if from-text
              [:*
               [:> brl/field* {:value value :token token :title token :label side-label}]
               [:> brl/from* {} from-text]]
              [:> brl/values* {}
               ;; the name of a token takes the row: half would cut it
               [:> brl/field* {:value value :token token :title token :label side-label
                               :is-half (nil? token)}]])]))])))

;; --- A change

(mf/defc changed-block*
  "What a change did, property by property (`brc/prop-rows`), as
  `before → after`. `incoming` says the change is the source's, going to
  the branch: its new value is then the source's."
  {::mf/private true}
  [{:keys [rows incoming]}]
  [:> brl/block* {:title (tr "workspace.compare.section.changed")}
   (for [{:keys [key label source branch]} rows]
     (let [before   (if incoming branch source)
           after    (if incoming source branch)
           stacked? (brc/stacked-step? before after)]
       [:> brl/prop-row* {:key key :label label :is-stacked stacked?}
        [:> brl/step* {:before before :after after :is-stacked stacked?}]]))])

(mf/defc in-conflict-block*
  "The properties of a conflict both sides changed, main's value beside
  the branch's, while comparing: the choice comes when resolving."
  {::mf/private true}
  [{:keys [conflict branch-name is-review]}]
  (let [rows (mapv (fn [{:keys [sides] :as row}]
                     (assoc row :stacked (brc/stacked-step? (:source sides) (:branch sides))))
                   (choice-rows conflict))]
    [:> brl/block* {:title (tr "workspace.compare.section.in-conflict")
                    :total (max 1 (count rows))
                    :is-strong true}
     (if (seq rows)
       [:*
        ;; the names head the columns; a row of two lines names its own
        (when-not (every? :stacked rows)
          [:div {:class (stl/css :sides)}
           [:> brl/side-name* {:class (stl/css :side-column) :side :source}]
           [:> brl/side-name* {:class (stl/css :side-column)
                               :side :branch
                               :branch-name branch-name
                               :is-review is-review}]])
        (for [{:keys [attr label sides stacked]} rows]
          [:> brl/prop-row* {:key (str attr) :label label :is-stacked stacked}
           [:> brl/sides* {:sides sides
                           :branch-name branch-name
                           :is-review is-review
                           :is-stacked stacked}]])]
       [:> text* {:as "p" :typography t/body-small :class (stl/css :summary)}
        (or (brc/conflict-reason-label (:reason conflict))
            (tr "workspace.branches.resolve.intro-whole"))])
     [:> copies-note* {:n (:copies-affected conflict)}]]))

(mf/defc change-detail*
  "What the change `item` did. `on-edit` leaves the comparison to edit its
  layer, `on-toggle` leaves the change out of the merge or takes it
  back in and `on-resolve` goes to resolve the conflicts; each button
  shows only with its handler, and the one of `on-toggle` shows its key
  (`toggle-key`) when it has one. The caller may put a `navigator` over
  the head and a `verdict` before the buttons."
  [{:keys [item items inner copies data open-side incoming excluded branch-name is-review
           navigator verdict toggle-key on-edit on-toggle on-resolve]}]
  (let [rows      (mf/with-memo [item data]
                    (brc/prop-rows (:changed-attrs item)
                                   (get-in data [:pages-index (:page-id item) :objects (:id item)])))
        conflict? (brc/conflict? item)
        settled?  (bm/settled? item)
        copies-of (mf/with-memo [copies item data]
                    (brc/copies-entry copies item
                                      (get-in data [:pages-index (:page-id item) :objects])))]
    [:div {:class (stl/css :detail)}
     [:> detail-head* {:title (:label item)
                       :place (place item data)
                       :summary (when-not settled? (brc/change-summary item incoming))
                       :navigator navigator}
      [:> status-tag* {:status (:status item)}]
      (when excluded
        [:> tag* {:tone "neutral"} (tr "workspace.branches.compare.row.left-out")])]

     (cond
       conflict?
       [:*
        [:> in-conflict-block* {:conflict item :branch-name branch-name :is-review is-review}]
        [:> merged-block* {:conflict item}]]

       ;; a copy the copy rule settled changes nothing: its facts below
       ;; say what the rule decided instead
       settled?
       nil

       (seq rows)
       [:> changed-block* {:rows rows :incoming incoming}]

       (= :modified (:status item))
       [:> text* {:as "p" :typography t/body-small :class (stl/css :summary)}
        (tr "workspace.branches.compare.no-props")])

     ;; the copy rule on a change: what it decided on this copy, and
     ;; which copies follow the component
     (when (and (:settled item) (not conflict?))
       [:> brf/settled-facts* {:settled (:settled item) :is-settled settled?}])
     (when copies-of
       [:> brf/copies-facts* {:entry copies-of :copies copies :data data}])

     ;; an entry without a before and after says what it is, where it
     ;; lands and what it affects instead
     (when-not conflict?
       (case (:kind item)
         :page
         (when (contains? #{:added :deleted} (:status item))
           [:> brf/page-facts* {:item item :data data :incoming incoming}])

         :shape
         (when (contains? #{:added :deleted} (:status item))
           [:> brf/shape-facts* {:item item :items items :data data :inner inner
                                 :open-side open-side :incoming incoming}])

         (:component :color :typography :token)
         [:> brf/usage-facts* {:item item :data data}]

         nil))

     (when (or verdict on-edit on-toggle on-resolve)
       [:div {:class (stl/css :actions-block)}
        verdict
        (when (or on-edit on-toggle on-resolve)
          [:div {:class (stl/css :actions-row)}
           (when on-edit
             [:> button* {:variant "secondary" :class (stl/css :row-action) :on-click on-edit}
              (tr "workspace.compare.action.edit-layer")])
           (when on-toggle
             (let [label (toggle-label excluded incoming)]
               [:> button* {:variant "secondary"
                            :class (stl/css :row-action)
                            :title label
                            :aria-label label
                            :aria-keyshortcuts (some-> toggle-key str/upper)
                            :on-click on-toggle}
                (if excluded
                  (tr "workspace.compare.action.include")
                  (tr "workspace.compare.action.leave-out"))
                (when toggle-key
                  [:span {:aria-hidden true}
                   [:> shortcuts-keys* {:content toggle-key :command :compare-toggle-excluded}]])]))
           (when on-resolve
             [:> button* {:variant "secondary" :class (stl/css :row-action) :on-click on-resolve}
              (tr "workspace.compare.action.resolve")])])])]))

;; --- A choice between the two sides

(mf/defc side-pill*
  "The name of a side: main, or the branch by its name."
  {::mf/private true}
  [{:keys [side branch-name is-review]}]
  (if (= side :source)
    [:> branch-pill* {:label (tr "workspace.branches.main") :is-main true}]
    [:> branch-pill* {:label (or branch-name (tr "workspace.branches.compare.side.branch"))
                      :is-review (boolean is-review)}]))

(mf/defc option-card*
  "One of the two texts of a text conflict, as a radio card: the side
  it keeps, what that side holds (`children`) and what keeping it costs
  (`warning`)."
  {::mf/private true}
  [{:keys [side branch-name is-review is-chosen warning on-choose children]}]
  (let [on-click (mf/use-fn (mf/deps side on-choose) #(on-choose side))]
    [:button {:class (stl/css-case :option true :is-chosen is-chosen)
              :role "radio"
              :aria-checked (boolean is-chosen)
              :on-click on-click}
     [:> side-pill* {:side side :branch-name branch-name :is-review is-review}]
     children
     (when warning
       [:span {:class (stl/css :option-warning)}
        [:> i/icon* {:icon-id i/triangle-alert :size "s"}]
        [:> text* {:as "span" :typography t/body-small} warning]])]))

(mf/defc text-options*
  "The two texts of a conflict where each side edited a paragraph of its
  own, to keep one whole: Penpot keeps one text, so each card lists its
  paragraphs and quotes the edits of the other side it loses."
  {::mf/private true}
  [{:keys [conflict res branch-name is-review on-pick]}]
  (let [choice    (brc/attr-choice res :content)
        on-choose (mf/use-fn (mf/deps on-pick) #(on-pick [:content] %))]
    [:div {:class (stl/css :options) :role "radiogroup"}
     (for [side [:source :branch]
           :let [rows (brc/paragraph-rows conflict side)
                 lost (brc/dropped-paragraphs conflict side)]]
       [:> option-card* {:key (name side)
                         :side side
                         :branch-name branch-name
                         :is-review is-review
                         :is-chosen (= choice side)
                         :warning (when (seq lost)
                                    (tr "workspace.branches.resolve.loses-text"
                                        (str/join "\", \"" (map :text lost))))
                         :on-choose on-choose}
        [:div {:class (stl/css :paragraphs)}
         (for [{:keys [index text status]} rows]
           [:> text* {:key index
                      :as "span"
                      :typography t/body-small
                      :class (stl/css-case :paragraph true
                                           :is-kept (= status :kept)
                                           :is-dropped (= status :dropped))}
            (dm/str "¶" (inc index) " " text)])]])]))

(mf/defc segment*
  "One side of a choice in a segmented control: the side, then what
  keeping it gives (`children`). A click keeps it."
  {::mf/private true}
  [{:keys [side branch-name is-review is-chosen on-choose children]}]
  (let [on-click (mf/use-fn (mf/deps side on-choose) #(on-choose side))]
    [:button {:class (stl/css-case :segment true :is-chosen is-chosen)
              :role "radio"
              :aria-checked (boolean is-chosen)
              :on-click on-click}
     [:> brl/side-name* {:side side :branch-name branch-name :is-review is-review}]
     [:span {:class (stl/css :segment-value)}
      children]]))

(mf/defc attr-choice*
  "A property both sides changed, with its two values as a segmented
  control: a click keeps one, with the token it comes from. The sides go
  one over the other when half a row would cut them."
  {::mf/private true}
  [{:keys [row res branch-name is-review on-pick]}]
  (let [{:keys [attrs label sides]} row
        stacked?  (brc/stacked-step? (:source sides) (:branch sides))
        choice    (brc/row-choice res row)
        on-choose (mf/use-fn (mf/deps attrs on-pick) #(on-pick attrs %))]
    [:div {:class (stl/css :choice)}
     [:> text* {:as "span" :typography t/body-small :class (stl/css :choice-name)}
      label]
     [:div {:class (stl/css-case :segmented true :is-stacked stacked?)
            :role "radiogroup"
            :aria-label label}
      (for [side [:source :branch]]
        [:> segment* {:key (name side)
                      :side side
                      :branch-name branch-name
                      :is-review is-review
                      :is-chosen (= choice side)
                      :on-choose on-choose}
         (if stacked?
           [:> brl/step-field* {:side (get sides side) :is-stacked true}]
           [:> brl/value* {:value (get-in sides [side :value])}])])]]))

(mf/defc whole-choice*
  "The choice for a conflict that cannot be split by property: one side
  deleted the entity, or both added it differently."
  {::mf/private true}
  [{:keys [conflict res branch-name is-review on-choose]}]
  [:div {:class (stl/css :segmented) :role "radiogroup" :aria-label (:label conflict)}
   (for [side [:source :branch]]
     [:> segment* {:key (name side)
                   :side side
                   :branch-name branch-name
                   :is-review is-review
                   :is-chosen (= res side)
                   :on-choose on-choose}
      [:> text* {:as "span" :typography t/body-small :class (stl/css :segment-text)}
       (cond
         (nil? (get conflict side)) (tr "workspace.branches.resolve.deletes-it")
         (= side :source)           (tr "workspace.branches.resolve.keep-main-version")
         :else                      (tr "workspace.branches.resolve.keep-branch-version"))]])])

;; --- A conflict

(mf/defc conflict-detail*
  "The conflict `conflict` under resolution `res`: what needs a choice,
  then what merges as it is. `on-pick` keeps a side for a question (the
  `:attrs` of its row in `brc/conflict-choices`) and
  `on-choose` for the whole entity. The caller may put a `navigator`
  over the head."
  [{:keys [conflict res branch-name is-review copies data navigator on-pick on-choose]}]
  (let [rows       (choice-rows conflict)
        per-attr?  (brc/per-attr? conflict)
        text?      (brc/text-conflict? conflict)
        paragraphs? (brc/loses-work? conflict)
        ;; the side whose text a choice leaves out
        dropped    (case (brc/attr-choice res :content)
                     :source branch-name
                     :branch (tr "workspace.branches.main")
                     nil)
        copies-of  (mf/with-memo [copies conflict data]
                     (brc/copies-entry copies conflict
                                       (get-in data [:pages-index (:page-id conflict) :objects])))
        conflict-n (if per-attr?
                     (count (brc/conflict-choices conflict))
                     1)
        resolved?  (bm/conflict-resolved? conflict res)
        split      (when per-attr? (brc/split-tokens conflict res))
        lost       (when text?
                     (some->> (brc/attr-choice res :content)
                              (brc/dropped-paragraphs conflict)))
        on-copy    (mf/use-fn
                    (mf/deps lost)
                    (fn []
                      (-> (clipboard/to-clipboard (str/join "\n" (map :text lost)))
                          (.catch (constantly nil)))))]
    [:div {:class (stl/css :detail)}
     [:> detail-head*
      {:title (:label conflict)
       :place (place conflict data)
       :summary (if per-attr?
                  (tr "workspace.branches.resolve.tag.conflicts" (i18n/c conflict-n))
                  (brc/conflict-reason-label (:reason conflict)))
       :navigator navigator}
      (if resolved?
        [:> tag* {:tone "success"} (tr "workspace.branches.resolve.decided")]
        [:> tag* {:tone "warning"} (tr "workspace.branches.status.conflict")])]

     [:> brl/block* {:title (tr "workspace.compare.section.needs-choice")
                     :total conflict-n
                     :is-strong true}
      (cond
        (not per-attr?)
        [:> whole-choice* {:conflict conflict :res res
                           :branch-name branch-name :is-review is-review
                           :on-choose on-choose}]

        paragraphs?
        [:> text-options* {:conflict conflict :res res
                           :branch-name branch-name :is-review is-review
                           :on-pick on-pick}])

      (for [row rows]
        [:> attr-choice* {:key (str (:attr row))
                          :row row
                          :res res
                          :branch-name branch-name
                          :is-review is-review
                          :on-pick on-pick}])
      ;; the text left out can be kept safe: Penpot keeps one
      (when (and text? (seq lost) (some? dropped))
        [:div {:class (stl/css :actions)}
         [:> button* {:variant "secondary" :on-click on-copy}
          (tr "workspace.branches.resolve.copy-text-of" dropped)]])
      (when (seq split)
        [:> brl/warning-line* {:title (tr "workspace.branches.resolve.split-tokens" (str/join ", " split))}
         (tr "workspace.branches.resolve.split-tokens-why")])
      [:> copies-note* {:n (:copies-affected conflict)}]]

     [:> merged-block* {:conflict conflict :res res :is-open-at-start true}]
     (when copies-of
       [:> brf/copies-facts* {:entry copies-of :copies copies :data data}])]))
