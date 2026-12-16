;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.settings.change-email
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.schema :as sm]
   [app.common.types.profile :as profile]
   [app.main.data.modal :as modal]
   [app.main.data.notifications :as ntf]
   [app.main.data.profile :as du]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.components.forms :as fm]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.main.ui.notifications.context-notification :refer [context-notification]]
   [app.util.i18n :as i18n :refer [tr]]
   [beicon.v2.core :as rx]
   [rumext.v2 :as mf]))

(defn- on-error
  [form cause]
  (let [{:keys [code] :as error} (ex-data cause)]
    (case code
      (:email-already-exists :email-domain-is-not-allowed)
      (let [message (if (= :email-already-exists code)
                      (tr "errors.email-already-exists")
                      (tr "errors.email-domain-not-allowed"))]
        (swap! form assoc-in [:extra-errors :email-1] {:message message})
        (rx/empty))

      :profile-is-muted
      (rx/of (ntf/error (tr "errors.profile-is-muted")))

      (:email-has-permanent-bounces
       :email-has-complaints)
      (rx/of (ntf/error (tr "errors.email-has-permanent-bounces" (:email error))))

      (rx/throw cause))))

(defn- on-success
  [{:keys [changed email-to]}]
  (if changed
    (st/emit! (du/refresh-profile)
              (modal/hide))
    (let [message (tr "notifications.validation-email-sent" email-to)]
      (st/emit! (ntf/info message)
                (modal/hide)))))

(defn- on-submit
  [form _event]
  (let [params {:email (get-in @form [:clean-data :email-1])}
        mdata  {:on-error (partial on-error form)
                :on-success on-success}]
    (st/emit! (du/request-email-change (with-meta params mdata)))))

(def ^:private schema:email-change-form
  [:and
   [:map {:title "EmailChangeForm"}
    [:email-1 ::sm/email]
    [:email-2 ::sm/email]]
   [:fn {:error/fn #(tr "errors.invalid-email-confirmation")
         :error/field :email-2}
    (fn [data]
      (let [email-1 (:email-1 data)
            email-2 (:email-2 data)]
        (= email-1 email-2)))]])

(mf/defc change-email-modal
  {::mf/register modal/components
   ::mf/register-as :change-email}
  []
  (let [profile  (mf/deref refs/profile)
        unbound? (profile/dingtalk-email-unbound? profile)
        form     (fm/use-form :schema schema:email-change-form)]

    [:div {:class (stl/css :modal-overlay)}
     [:div {:class (stl/css :modal-container)}
      [:& fm/form {:form form
                   :on-submit on-submit}

       [:div {:class (stl/css :modal-header)}
        [:h2 {:class (stl/css :modal-title)
              :data-testid "change-email-title"}
         (if unbound?
           (tr "settings.profile.add-email")
           (tr "modals.change-email.title"))]
        [:> icon-button* {:variant "ghost"
                          :tooltip-class (stl/css :modal-close-btn)
                          :aria-label (tr "labels.close")
                          :icon i/close
                          :on-click modal/hide!}]]

       [:div {:class (stl/css :modal-content)}
        [:& context-notification
         {:level :info
          :content (if unbound?
                     (tr "modals.change-email.add-info")
                     (tr "modals.change-email.info" (:email profile)))}]

        [:div {:class (stl/css :fields-row)}
         [:& fm/input {:type "email"
                       :name :email-1
                       :label (tr "modals.change-email.new-email")
                       :trim true
                       :show-success? true}]]

        [:div {:class (stl/css :fields-row)}
         [:& fm/input {:type "email"
                       :name :email-2
                       :label (tr "modals.change-email.confirm-email")
                       :trim true
                       :show-success? true}]]]

       [:div {:class (stl/css :modal-footer)}
        [:div {:class (stl/css :action-buttons)
               :data-testid "change-email-submit"}
         [:> fm/submit-button*
          {:label (if unbound?
                    (tr "modals.change-email.send-confirmation")
                    (tr "modals.change-email.submit"))
           :class (stl/css :submit-button)}]]]]]]))



