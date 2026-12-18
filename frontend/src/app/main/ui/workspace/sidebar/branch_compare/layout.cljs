;; This Source Code Form is subject to the terms of the Mozilla Public
;; License v. 2.0. If a copy of the MPL was not distributed with this
;; file You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.sidebar.branch-compare.layout
  "The small pieces the list and the detail of a comparison share: the
  heading of a group, a property value, and the blocks the
  detail lays out as the design tab draws its sections: a block under a
  line, a row per property and the boxes of its values."
  (:require-macros [app.main.style :as stl])
  (:require
   [app.main.ui.components.title-bar :refer [title-bar*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.main.ui.workspace.sidebar.branch-compare.common :as brc]
   [app.util.i18n :refer [tr]]
   [rumext.v2 :as mf]))

(mf/defc group-head*
  "The heading of a group in a list: a fold toggle, the group name and
  count with an optional `icon` before them, and an optional control at
  each end (a checkbox at the `start`)."
  [{:keys [label icon is-open on-toggle start end]}]
  [:div {:class (stl/css :group-head)}
   start
   [:button {:class (stl/css :group-toggle)
             :aria-expanded (boolean is-open)
             :on-click on-toggle}
    [:> i/icon* {:icon-id (if is-open i/arrow-down i/arrow-right)
                 :size "s"
                 :class (stl/css :group-chevron)}]
    (when icon
      [:> i/icon* {:icon-id icon :size "s" :class (stl/css :group-chevron)}])
    [:> text* {:as "span" :typography t/body-small :class (stl/css :group-label)}
     label]]
   end])

(mf/defc value-chip*
  "A property value in a framed box, with a swatch when it is a colour.
  `is-old` draws the value the change replaced, quieter."
  [{:keys [value is-old]}]
  (let [hex (brc/hex-color value)]
    [:span {:class (stl/css-case :value-chip true :is-old is-old)}
     (when hex
       [:span {:class (stl/css :value-swatch)
               :style {:background-color hex}}])
     (if (and hex (not (sequential? value)))
       hex
       (brc/display-val value))]))

;; --- Blocks of the detail

(mf/defc block-head*
  "The head of a block: its uppercase title and how many entries it
  holds."
  [{:keys [title total is-strong]}]
  [:*
   [:> text* {:as "span"
              :typography t/headline-small
              :class (stl/css-case :block-title true :is-strong is-strong)}
    title]
   (when (some? total)
     [:> text* {:as "span" :typography t/body-small :class (stl/css :block-total)}
      (str total)])])

(mf/defc block*
  "A block of the detail under a line, as the design tab draws its
  sections: an uppercase `title` with how many entries it holds
  (`total`). `is-strong` draws the title in the primary colour, for the
  block that asks for something. With `on-toggle` its head is the title
  bar the design tab folds its sections with (`is-open`)."
  [{:keys [title total is-strong is-open on-toggle children]}]
  [:section {:class (stl/css :block)}
   (if on-toggle
     [:> title-bar* {:collapsable true
                     :collapsed (not is-open)
                     :on-collapsed on-toggle
                     :aria-expanded (boolean is-open)
                     :title title}
      (when (some? total)
        [:> text* {:as "span" :typography t/body-small :class (stl/css :block-total)}
         (str total)])]
     [:div {:class (stl/css :block-head)}
      [:> block-head* {:title title :total total :is-strong is-strong}]])
   (when (or (nil? on-toggle) is-open)
     children)])

(mf/defc prop-row*
  "One property of a block: its name, then its values (`children`)."
  [{:keys [label children]}]
  [:div {:class (stl/css :prop-row)}
   [:> text* {:as "span" :typography t/body-small :class (stl/css :prop-name)}
    label]
   children])

(mf/defc value*
  "A property value in words, after a swatch when it is a colour."
  [{:keys [value]}]
  (let [hex (brc/hex-color value)]
    [:*
     (when hex
       [:span {:class (stl/css :swatch)
               :style #js {:backgroundColor hex}}])
     [:> text* {:as "span" :typography t/body-small :class (stl/css :value-text)}
      (if (and hex (not (sequential? value)))
        hex
        (brc/display-val value))]]))

(mf/defc field*
  "A value in the box of a design tab input, or `label` (or `children`)
  in its place.
  `is-old` draws the value a change replaced, quieter. `is-half` gives
  it the width of one side of a `step*`, at the end of the row, for a
  lone value in a `values*` that should line up with those rows."
  [{:keys [value label is-old is-half children]}]
  [:span {:class (stl/css-case :field true :is-old is-old :is-half is-half)}
   (cond
     (some? children) children
     (some? label)    [:> text* {:as "span" :typography t/body-small :class (stl/css :value-text)}
                       label]
     :else            [:> value* {:value value}])])

(mf/defc side-name*
  "A side by its icon and name: main, muted, or the branch in the
  accent colour (the info blue for the branch of a branch review)."
  [{:keys [class side branch-name is-review]}]
  (let [main? (= side :source)]
    [:span {:class [class (stl/css-case :side-name true
                                        :is-branch (not main?)
                                        :is-review (and is-review (not main?)))]}
     [:> i/icon* {:icon-id (if main? i/git-commit-vertical i/git-branch)
                  :size "s"
                  :class (stl/css :side-icon)}]
     [:> text* {:as "span" :typography t/body-small :class (stl/css :side-label)}
      (if main?
        (tr "workspace.branches.main")
        (or branch-name (tr "workspace.branches.compare.side.branch")))]]))

(mf/defc values*
  "The values of a property row, side by side (`children`)."
  [{:keys [children]}]
  [:span {:class (stl/css :prop-values)}
   children])

(mf/defc step*
  "A property as `before → after`, the value replaced quieter."
  [{:keys [before after]}]
  [:span {:class (stl/css :prop-values)}
   [:> field* {:value before :is-old true}]
   [:> i/icon* {:icon-id i/arrow-long-right :size "s" :class (stl/css :step-arrow)}]
   [:> field* {:value after}]])

(mf/defc from*
  "Who gave the value of a property row, after its values."
  [{:keys [children]}]
  [:> text* {:as "span" :typography t/body-small :class (stl/css :prop-from)}
   children])

(mf/defc warning-line*
  "A risk the entry carries, as one line with a warning icon instead of
  a boxed notice: `title` first, then the rest (`children`)."
  [{:keys [title children]}]
  [:p {:class (stl/css :warning-line)}
   [:> i/icon* {:icon-id i/triangle-alert :size "s" :class (stl/css :warning-icon)}]
   [:> text* {:as "span" :typography t/body-small :class (stl/css :warning-text)}
    (when title
      [:span {:class (stl/css :warning-title)} title])
    (when (and title children) " ")
    children]])
