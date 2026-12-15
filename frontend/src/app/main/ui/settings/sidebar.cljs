;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.settings.sidebar
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.kitchen.installed :as kitchen]
   [app.config :as cf]
   [app.main.data.common :as dcm]
   [app.main.data.event :as ev]
   [app.main.data.modal :as modal]
   [app.main.data.team :as dtm]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.main.ui.dashboard.sidebar :refer [profile-section*]]
   [app.main.ui.ds.foundations.assets.icon :refer [icon*] :as i]
   [app.util.i18n :as i18n :refer [tr]]
   [app.util.keyboard :as kbd]
   [rumext.v2 :as mf]))


;; FIXME: move to common
(def ^:private go-settings-profile
  #(st/emit! (rt/nav :settings-profile)))

(def ^:private go-settings-feedback
  #(st/emit! (rt/nav :settings-feedback)))

(def ^:private go-settings-password
  #(st/emit! (rt/nav :settings-password)))

(def ^:private go-settings-options
  #(st/emit! (rt/nav :settings-options)))

(def ^:private go-settings-subscription
  #(st/emit! (rt/nav :settings-subscription)))

(def ^:private go-settings-integrations
  #(st/emit! (rt/nav :settings-integrations)))

(def ^:private go-settings-notifications
  #(st/emit! (rt/nav :settings-notifications)))

(def ^:private go-settings-shortcuts
  #(st/emit! (rt/nav :settings-shortcuts)))

(def ^:private go-settings-experiments
  #(st/emit! (rt/nav :settings-experiments)))

(defn- show-release-notes
  [event]
  (let [version (:main cf/version)]
    (st/emit! (ev/event {::ev/name "show-release-notes" :version version}))

    (if (and (kbd/alt? event) (kbd/mod? event))
      (st/emit! (modal/show {:type :onboarding}))
      (st/emit! (modal/show {:type :release-notes :version version})))))

(mf/defc sidebar-content*
  [{:keys [profile section]}]
  (let [profile?       (= section :settings-profile)
        password?      (= section :settings-password)
        options?       (= section :settings-options)
        feedback?      (= section :settings-feedback)
        subscription?  (= section :settings-subscription)
        integrations?  (= section :settings-integrations)
        notifications? (= section :settings-notifications)
        shortcuts?     (= section :settings-shortcuts)
        experiments?   (= section :settings-experiments)
        team-id        (or (dtm/get-last-team-id)
                           (:default-team-id profile))

        go-dashboard
        (mf/use-fn
         (mf/deps team-id)
         #(st/emit! (dcm/go-to-dashboard-recent :team-id team-id)))]

    [:div {:class (stl/css :sidebar-content)}
     [:div {:class (stl/css :sidebar-content-section)}
      [:button {:class (stl/css :back-to-dashboard)
                :on-click go-dashboard}
       [:> icon* {:icon-id i/arrow-left
                  :class (stl/css :arrow-icon)}]
       [:span {:class (stl/css :back-text)} (tr "labels.dashboard")]]]

     [:hr {:class (stl/css :sidebar-separator)}]

     [:nav {:class (stl/css :sidebar-content-section)
            :aria-label (tr "labels.settings")}
      [:ul {:class (stl/css :sidebar-nav-settings)}
       [:li {:class (stl/css-case :current profile?
                                  :settings-item true)
             :on-click go-settings-profile}
        [:span {:class (stl/css :element-title)} (tr "labels.profile")]]

       [:li {:class (stl/css-case :current password?
                                  :settings-item true)
             :on-click go-settings-password}
        [:span {:class (stl/css :element-title)} (tr "labels.password")]]

       [:li {:class (stl/css-case :current notifications?
                                  :settings-item true)
             :on-click go-settings-notifications}
        [:span {:class (stl/css :element-title)} (tr "labels.notifications")]]

       (when (contains? cf/flags :custom-shortcuts)
         [:li {:class (stl/css-case :current shortcuts?
                                    :settings-item true)
               :on-click go-settings-shortcuts}
          [:span {:class (stl/css :element-title)} (tr "label.shortcuts")]])

       [:li {:class (stl/css-case :current options?
                                  :settings-item true)
             :on-click go-settings-options
             :data-testid "settings-profile"}
        [:span {:class (stl/css :element-title)} (tr "labels.settings")]]

       (when (or (contains? cf/flags :subscriptions)
                 (contains? cf/flags :admin-console))
         [:li {:class (stl/css-case :current subscription?
                                    :settings-item true)
               :on-click go-settings-subscription
               :data-testid "settings-subscription"}
          [:span {:class (stl/css :element-title)} (tr "subscription.labels")]])

       (when (or (contains? cf/flags :access-tokens)
                 (contains? cf/flags :mcp))
         [:li {:class (stl/css-case :current integrations?
                                    :settings-item true)
               :on-click go-settings-integrations
               :data-testid "settings-integrations"}
          [:span {:class (stl/css :element-title)} (tr "labels.integrations")]])

       (when (seq kitchen/experiments)
         [:li {:class (stl/css-case :current experiments?
                                    :settings-item true)
               :on-click go-settings-experiments
               :data-testid "settings-experiments"}
          [:span {:class (stl/css :element-title)} (tr "labels.experiments")]])

       [:hr {:class (stl/css :sidebar-separator)}]

       [:li {:on-click show-release-notes :data-testid "release-notes"
             :class (stl/css :settings-item)}
        [:span {:class (stl/css :element-title)} (tr "labels.release-notes")]]

       (when (contains? cf/flags :user-feedback)
         [:li {:class (stl/css-case :current feedback?
                                    :settings-item true)
               :on-click go-settings-feedback}
          [:> icon* {:icon-id i/feedback
                     :size "s"
                     :class (stl/css :feedback-icon)}]
          [:span {:class (stl/css :element-title)} (tr "labels.contact-us")]])]]]))

(mf/defc sidebar*
  {::mf/wrap [mf/memo]}
  [{:keys [profile section]}]
  [:aside {:class (stl/css :dashboard-sidebar :settings)}
   [:> sidebar-content* {:profile profile
                         :section section}]
   [:> profile-section* {:profile profile}]])
