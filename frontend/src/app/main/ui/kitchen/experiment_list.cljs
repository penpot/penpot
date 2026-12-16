;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.kitchen.experiment-list
  "The installed experiments, each with a switch to turn it on or off
  and a select for its variant. Turning one on turns on what it
  requires; one that is incompatible with an experiment the user has
  on can't be turned on, nor one the kill switch turns off, with what
  requires it. Inside a file, the experiments the file uses stay on
  and those it leaves out stay off."
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.kitchen :as kitchen]
   [app.common.kitchen.installed :as installed]
   [app.main.data.kitchen :as dk]
   [app.main.store :as st]
   [app.main.ui.ds.controls.select :refer [select*]]
   [app.main.ui.ds.controls.switch :refer [switch*]]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.heading :refer [heading*]]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.util.i18n :refer [tr]]
   [cuerdas.core :as str]
   [rumext.v2 :as mf]))

(defn- get-names
  [ids]
  (->> ids
       (keep #(:name (kitchen/get-experiment installed/experiments %)))
       (str/join ", ")))

(defn get-file-lock
  "Returns `:required` when the file's Kitchen data `file` makes the
  experiment `id` stay on, `:excluded` when it makes it stay off, or
  nil."
  [file id]
  (cond
    (contains? (:required file) id) :required
    (contains? (set (:excluded file)) id) :excluded))

(mf/defc note*
  {::mf/private true}
  [{:keys [test-id children]}]
  [:> text* {:as "p"
             :typography t/body-small
             :class (stl/css :experiment-note)
             :data-testid test-id}
   children])

(mf/defc experiment*
  {::mf/private true}
  [{:keys [experiment variant blockers turned-off file-lock]}]
  (let [id       (:id experiment)
        variants (:variants experiment)
        enabled  (some? variant)
        off      (seq turned-off)
        blocked  (and (not enabled) (seq blockers))

        options
        (mf/with-memo [variants]
          (mapv (fn [variant]
                  {:id (name (:id variant)) :label (:name variant)})
                variants))

        on-toggle
        (mf/use-fn
         (mf/deps id)
         (fn [checked]
           (st/emit! (if checked
                       (dk/enable-experiment id)
                       (dk/disable-experiment id)))))

        on-variant-change
        (mf/use-fn
         (mf/deps id)
         (fn [variant-id]
           (st/emit! (dk/select-experiment-variant id (keyword variant-id)))))]

    [:li {:class (stl/css :experiment)
          :data-testid (str "experiment-" (name id))}
     [:div {:class (stl/css :experiment-info)}
      [:> heading* {:level 3
                    :typography t/headline-small
                    :class (stl/css :experiment-name)}
       (:name experiment)]
      [:> text* {:as "p"
                 :typography t/body-medium
                 :class (stl/css :experiment-description)}
       (:description experiment)]
      (when-let [requires (seq (:requires experiment))]
        [:> note* {:test-id "experiment-requires"}
         (tr "settings.experiments.requires" (get-names requires))])
      (when blocked
        [:> note* {:test-id "experiment-blockers"}
         (tr "settings.experiments.blocked" (get-names blockers))])
      (when off
        [:> note* {:test-id "experiment-turned-off"}
         (tr "settings.experiments.turned-off" (get-names turned-off))])
      (case file-lock
        :required [:> note* {:test-id "experiment-file-required"}
                   (tr "kitchen.experiments.file-required")]
        :excluded [:> note* {:test-id "experiment-file-excluded"}
                   (tr "kitchen.experiments.file-excluded")]
        nil)]

     [:div {:class (stl/css :experiment-controls)}
      (when (> (count variants) 1)
        [:> select* {:options options
                     :class (stl/css :variant-select)
                     :default-selected (name (or variant (kitchen/get-default-variant experiment)))
                     :disabled (or (not enabled) (some? file-lock))
                     :aria-label (tr "settings.experiments.variant")
                     :on-change on-variant-change}])
      ;; The switch keeps its own state: the key remounts it when
      ;; turning another experiment on or off changes this one.
      [:> switch* {:key (if enabled "on" "off")
                   :aria-label (:name experiment)
                   :default-checked enabled
                   :disabled (boolean (or blocked off file-lock))
                   :on-change on-toggle}]]]))

(mf/defc experiment-list*
  "The installed experiments. `user` is the user's experiments,
  `disabled` the ids the kill switch turns off and `file`, inside a
  file, its Kitchen data."
  [{:keys [user disabled file class]}]
  (let [active (mf/with-memo [user disabled file]
                 (kitchen/get-active-experiments installed/experiments {:user user
                                                                        :file file
                                                                        :disabled disabled}))]
    [:ul {:class [class (stl/css :experiment-list)]}
     (for [experiment installed/experiments
           :let [id (:id experiment)]]
       [:> experiment* {:key (name id)
                        :experiment experiment
                        :variant (get active id)
                        :blockers (kitchen/get-blockers installed/experiments user id)
                        :turned-off (kitchen/get-turned-off installed/experiments disabled id)
                        :file-lock (get-file-lock file id)}])]))
