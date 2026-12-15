;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.kitchen.file-experiments-modal
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.kitchen :as kitchen]
   [app.common.kitchen.installed :as installed]
   [app.main.data.kitchen :as dkit]
   [app.main.data.modal :as modal]
   [app.main.store :as st]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.heading :refer [heading*]]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.util.i18n :refer [tr]]
   [cuerdas.core :as str]
   [rumext.v2 :as mf]))

(defn- get-name
  "The experiment's name when this build has it, else its id."
  [id]
  (or (:name (kitchen/get-experiment installed/experiments id))
      (name id)))

(defn- get-names
  [ids]
  (str/join ", " (map get-name (sort ids))))

(defn- state-label
  [state]
  (case state
    :active   (tr "kitchen.file-experiments.state.active")
    :disabled (tr "kitchen.file-experiments.state.disabled")
    :broken   (tr "kitchen.file-experiments.state.broken")
    :removed  (tr "kitchen.file-experiments.state.removed")
    (tr "kitchen.file-experiments.state.unknown")))

#_{:clojure-lsp/ignore [:clojure-lsp/unused-public-var]}
(mf/defc file-experiments-modal*
  "Lists the experiments the file requires, with their variant and
  whether they can run here, and those it keeps out. An editor can
  remove experiments from the file, which deletes their data and keeps
  them out, and let an excluded experiment in again."
  {::mf/register modal/components
   ::mf/register-as :kitchen-file-experiments}
  ;; The modal wrapper passes the props map without camelCasing its keys,
  ;; so every prop of this component must be a one-word name.
  [{:keys [file editor]}]
  (let [status*  (mf/use-state nil)
        status   (deref status*)
        pending* (mf/use-state nil)
        pending  (deref pending*)
        busy*    (mf/use-state false)
        busy     (deref busy*)

        kitchen  (:kitchen status)
        states   (when status (dkit/get-file-states {:kitchen kitchen} status))
        excluded (sort (:excluded kitchen))
        variants (:required kitchen)

        load
        (mf/use-fn
         (mf/deps file)
         (fn []
           (st/emit! (dkit/fetch-file-status file #(reset! status* %)))))

        ask-removal
        (mf/use-fn
         (mf/deps kitchen)
         (fn [ids]
           (reset! pending* (kitchen/get-removal-ids installed/experiments kitchen ids))))

        on-remove-all
        (mf/use-fn
         (mf/deps states ask-removal)
         #(ask-removal (map :id states)))

        on-cancel
        (mf/use-fn #(reset! pending* nil))

        on-confirm
        (mf/use-fn
         (mf/deps file pending load)
         (fn []
           (reset! busy* true)
           (st/emit! (dkit/remove-file-experiments
                      file pending
                      :on-success (fn [_]
                                    (reset! busy* false)
                                    (reset! pending* nil)
                                    (load))
                      :on-error (fn [_]
                                  (reset! busy* false))))))

        on-close
        (mf/use-fn #(st/emit! (modal/hide)))]

    (mf/with-effect [load]
      (load))

    [:div {:class (stl/css :modal-overlay)}
     [:div {:class (stl/css :modal-dialog)
            :role "dialog"
            :aria-modal true
            :aria-labelledby "kitchen-file-experiments-title"}
      [:> heading* {:id "kitchen-file-experiments-title"
                    :level 2
                    :typography t/title-medium
                    :class (stl/css :modal-title)}
       (tr "kitchen.file-experiments.title")]

      (if (empty? states)
        [:> text* {:as "p" :typography t/body-large}
         (tr "kitchen.file-experiments.none")]
        [:*
         [:> text* {:as "p" :typography t/body-large}
          (tr "kitchen.file-experiments.required")]
         [:ul {:class (stl/css :experiments)}
          (for [{:keys [id state]} states]
            [:li {:key (name id) :class (stl/css :experiment)}
             [:div {:class (stl/css :experiment-info)}
              [:> text* {:as "span" :typography t/body-medium :class (stl/css :experiment-name)}
               (get-name id)]
              [:> text* {:as "span" :typography t/body-small}
               (str (state-label state)
                    (when-let [variant (get-in variants [id :variant])]
                      (str " · " (tr "kitchen.file-experiments.variant" (name variant)))))]]
             (when editor
               [:> button* {:on-click #(ask-removal [id])
                            :disabled (or busy (some? pending))
                            :variant "secondary"}
                (tr "kitchen.file-experiments.remove")])])]])

      (when (seq excluded)
        [:*
         [:> text* {:as "p" :typography t/body-large}
          (tr "kitchen.file-experiments.excluded")]
         [:ul {:class (stl/css :experiments)}
          (for [id excluded]
            [:li {:key (name id) :class (stl/css :experiment)}
             [:> text* {:as "span" :typography t/body-medium :class (stl/css :experiment-name)}
              (get-name id)]
             (when editor
               [:> button* {:on-click #(st/emit! (dkit/include-file-experiment file id :on-success load))
                            :disabled busy
                            :variant "secondary"}
                (tr "kitchen.file-experiments.include")])])]])

      (when (some? pending)
        [:div {:class (stl/css :confirm)}
         [:> text* {:as "p" :typography t/body-medium}
          (tr "kitchen.file-experiments.confirm" (get-names pending))]
         [:div {:class (stl/css :confirm-actions)}
          [:> button* {:on-click on-cancel :disabled busy :variant "secondary"}
           (tr "labels.cancel")]
          [:> button* {:on-click on-confirm :disabled busy :variant "destructive"}
           (tr "kitchen.file-experiments.remove")]]])

      [:footer {:class (stl/css :modal-footer)}
       (when (and editor (> (count states) 1))
         [:> button* {:on-click on-remove-all
                      :disabled (or busy (some? pending))
                      :variant "secondary"}
          (tr "kitchen.file-experiments.remove-all")])
       [:> button* {:on-click on-close :variant "primary"}
        (tr "labels.close")]]]]))
