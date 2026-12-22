;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.notifications
  (:require-macros [app.main.style :as stl])
  (:require
   [app.main.data.notifications :as ntf]
   [app.main.store :as st]
   [app.main.ui.ds.notifications.toast :refer [toast*]]
   [app.main.ui.notifications.context-notification :refer [context-notification]]
   [app.main.ui.notifications.inline-notification :refer [inline-notification]]
   [app.util.dom :as dom]
   [app.util.keyboard :as kbd]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(def ^:private ref:notification
  (l/derived :notification st/state))

(def ^:private ref:editor-notifications
  (l/derived ntf/get-editor-notifications st/state))

(mf/defc notice-toast*
  {::mf/private true}
  [{:keys [notification class]}]
  (let [id       (::ntf/id notification)
        on-close (mf/use-fn
                  (mf/deps id)
                  #(st/emit! (ntf/hide :id id)))
        content  (or (:content notification) "")]
    [:> toast*
     {:class (or class "")
      :level (or (:level notification) :info)
      :type (:type notification)
      :is-html (boolean (:is-html notification))
      :detail (:detail notification)
      :on-close on-close}
     (if-let [links (seq (:links notification))]
       [:div {:class (stl/css :toast-body)}
        [:div content]
        [:nav {:class (stl/css :toast-links)}
         (for [[index {:keys [label callback]}] (map-indexed vector links)]
           [:a {:key (str "link-" index)
                :class (stl/css :toast-link)
                :href "#"
                :on-click (fn [^js event]
                            (.preventDefault event)
                            (when (or (nil? id)
                                      (some #(= id (::ntf/id %)) (ntf/get-notifications @st/state)))
                              (callback event)))}
            label])]]
       content)]))

(defn- keep-native-notice-keys
  [event]
  ;; Keep native focus and activation instead of running workspace shortcuts.
  (when (or (kbd/tab? event) (kbd/enter? event))
    (dom/stop-propagation event)))

(mf/defc current-notification*
  []
  (let [notification (mf/deref ref:notification)
        stack        (mf/deref ref:editor-notifications)
        renderer     (some-> notification ntf/renderer)
        stacked?     (boolean (seq stack))
        sync-layout? (and stacked? (= :inline renderer) (= :sync-dialog (:tag notification)))]
    (when (or notification stacked?)
      [:div {:class (stl/css-case :notice-layout true
                                  :with-sync-dialog sync-layout?)
             :on-key-down (when sync-layout? keep-native-notice-keys)}
       (case renderer
         :toast
         [:> notice-toast* {:notification notification}]

         :inline
         [:& inline-notification
          {:accept (:accept notification)
           :cancel (:cancel notification)
           :links (:links notification)
           :content (:content notification)
           :in-stack sync-layout?}]

         :context
         [:& context-notification
          {:level (or (:level notification) :info)
           :links (:links notification)
           :content (:content notification)}]

         nil)
       (when stacked?
         [:div {:class (stl/css :toast-stack)}
          (for [notice stack]
            [:> notice-toast* {:key (str (::ntf/id notice))
                               :class (stl/css :stacked-toast)
                               :notification notice}])])])))
