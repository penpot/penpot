;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.auth.login
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.logging :as log]
   [app.common.math :as math]
   [app.common.schema :as sm]
   [app.config :as cf]
   [app.main.data.auth :as da]
   [app.main.data.notifications :as ntf]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.main.ui.components.button-link :as bl]
   [app.main.ui.components.forms :as fm]
   [app.main.ui.components.link :as lk]
   [app.main.ui.ds.foundations.assets.raw-svg :refer [raw-svg*] :as raw-icons]
   [app.main.ui.ds.notifications.context-notification :refer [context-notification*]]
   [app.util.dom :as dom]
   [app.util.i18n :refer [tr]]
   [app.util.storage :as s]
   [beicon.v2.core :as rx]
   [rumext.v2 :as mf]))

(def ^:const show-sso-login-buttons?
  (some (partial contains? cf/flags)
        [:login-with-google
         :login-with-dingtalk
         :login-with-github
         :login-with-gitlab
         :login-with-oidc]))

(mf/defc demo-warning*
  []
  [:> context-notification*
   {:level :warning}
   (tr "auth.demo-warning")])

(defn create-demo-profile
  []
  (st/emit! (da/create-demo-profile)))

(defn- store-login-redirect
  [callback-url]
  (binding [s/*sync* true]
    ;; Save the current login raw uri for later redirect user back to
    ;; the same page, we need it to be synchronous because the user is
    ;; going to be redirected instantly to the oidc provider uri
    (swap! s/session assoc :login-redirect (or callback-url (rt/get-current-href)))))

(defn- clear-login-redirect
  []
  (binding [s/*sync* true]
    (swap! s/session dissoc :login-redirect)))

(defn- login-with-sso
  [provider params]
  (let [params (assoc params :provider provider)]
    (st/emit! (da/login-with-sso params))))

(def ^:private schema:login-form
  [:map {:title "LoginForm"}
   [:email [::sm/email {:error/fn #(tr "errors.invalid-email")}]]
   [:password {:optional true} [:string {:min 1}]]
   [:invitation-token {:optional true}
    [:string {:min 1}]]])

(mf/defc login-form*
  [{:keys [params handle-redirect on-success-callback on-recovery-request origin hide-recovery-link] :as props}]
  (let [initial (mf/with-memo [params] params)

        form    (fm/use-form :schema schema:login-form
                             :initial initial)

        error   (mf/use-state false)

        show-password-field* (mf/use-state #(not (contains? cf/flags :login-with-custom-sso)))
        show-password-field? (deref show-password-field*)

        callback-url (:callback-url params)

        on-error
        (fn [cause]
          (let [cause (ex-data cause)]
            (cond
              (and (= :restriction (:type cause))
                   (= :profile-blocked (:code cause)))
              (reset! error (tr "errors.profile-blocked"))

              (and (= :restriction (:type cause))
                   (= :ldap-not-initialized (:code cause)))
              (st/emit! (ntf/error (tr "errors.ldap-disabled")))

              (and (= :restriction (:type cause))
                   (= :admin-only-profile (:code cause)))
              (reset! error (tr "errors.profile-blocked"))

              (and (= :validation (:type cause))
                   (= :wrong-credentials (:code cause)))
              (reset! error (tr "errors.wrong-credentials"))

              (and (= :validation (:type cause))
                   (= :account-without-password (:code cause)))
              (reset! error (tr "errors.wrong-credentials"))

              (and (= :rate-limit (:type cause))
                   (= :account-locked (:code cause)))
              (let [minutes (max 1 (int (math/ceil (/ (:ttl cause) 60))))]
                (reset! error (tr "errors.account-locked" minutes)))

              :else
              (reset! error (tr "errors.generic")))))

        on-success
        (fn [data]
          (when (fn? on-success-callback)
            (on-success-callback data)))

        on-submit
        (mf/use-fn
         (mf/deps show-password-field? params)
         (fn [form _event]
           (reset! error nil)

           (let [data (:clean-data @form)]
             (if show-password-field?
               (let [params (-> (merge params data)
                                (with-meta {:on-error on-error
                                            :on-success on-success}))]
                 (st/emit! (da/login params)))

               (let [params (merge params data)]
                 (->> (rp/cmd! :get-sso-provider {:email (:email params)})
                      (rx/map :id)
                      (rx/catch (fn [cause]
                                  (log/error :hint "error on retrieving sso provider"
                                             :cause cause)
                                  (rx/of nil)))
                      (rx/subs! (fn [sso-provider-id]
                                  (if sso-provider-id
                                    (let [params {:provider sso-provider-id}]
                                      (st/emit! (da/login-with-sso params)))
                                    (reset! show-password-field* true))))))))))

        on-submit-ldap
        (mf/use-fn
         (mf/deps form)
         (fn [event]
           (dom/prevent-default event)
           (dom/stop-propagation event)

           (reset! error nil)
           (let [params (:clean-data @form)
                 params (with-meta params
                          {:on-error on-error
                           :on-success on-success})]
             (st/emit! (da/login-with-ldap params)))))

        on-recovery-request
        (or on-recovery-request
            #(st/emit! (rt/nav :auth-recovery-request)))]


    (mf/with-effect [handle-redirect callback-url]
      (if (or handle-redirect callback-url)
        (store-login-redirect callback-url)
        (clear-login-redirect)))

    [:*
     (when-let [message @error]
       [:> context-notification*
        {:level :error} message])

     [:& fm/form {:on-submit on-submit
                  :class (stl/css :form)
                  :form form}

      [:div {:class (stl/css :form-row)}
       [:& fm/input {:name :email
                     :type "email"
                     :label (tr "auth.work-email")
                     :class (stl/css :form-field)}]]

      (when show-password-field?
        [:div {:class (stl/css :form-row)}
         [:& fm/input {:type "password"
                       :name :password
                       :auto-focus? true
                       :label (tr "auth.password")
                       :class (stl/css :form-field)}]])

      (when (and (not hide-recovery-link)
                 (not= origin :viewer)
                 (or (contains? cf/flags :login)
                     (contains? cf/flags :login-with-password)))
        [:div {:class (stl/css :form-row :forgot-password-row)}
         [:> lk/link* {:action on-recovery-request
                       :class (stl/css :forgot-password-link)
                       :data-testid "forgot-password"}
          (tr "auth.forgot-password")]])

      [:div {:class (stl/css :form-submit-buttons)}
       (when (or (contains? cf/flags :login)
                 (contains? cf/flags :login-with-password))
         [:> fm/submit-button* {:label (tr "labels.continue")
                                :data-testid "login-submit"
                                :class (stl/css :form-submit-btn)}])

       (when (contains? cf/flags :login-with-ldap)
         [:> fm/submit-button* {:label (tr "auth.login-with-ldap-submit")
                                :class (stl/css :form-submit-btn)
                                :on-click on-submit-ldap}])]]]))

(defn raw-icon
  [id]
  (mf/html
   [:> raw-svg* {:id id :class (stl/css :sso-icon)}]))

(mf/defc sso-buttons*
  [{:keys [params] :as props}]
  (let [login-with-google
        (mf/use-fn
         (mf/deps params)
         #(login-with-sso "google" params))

        login-with-dingtalk
        (mf/use-fn
         (mf/deps params)
         #(login-with-sso "dingtalk" params))

        login-with-github
        (mf/use-fn
         (mf/deps params)
         #(login-with-sso "github" params))

        login-with-gitlab
        (mf/use-fn
         (mf/deps params)
         #(login-with-sso "gitlab" params))

        login-with-oidc
        (mf/use-fn
         (mf/deps params)
         #(login-with-sso "oidc" params))]

    [:div {:class (stl/css :sso-row)}
     (when (contains? cf/flags :login-with-google)
       [:> bl/button-link* {:on-click login-with-google
                            :icon (raw-icon raw-icons/brand-google)
                            :label (tr "auth.login-with-google-submit")
                            :class (stl/css :sso-btn)}])

     (when (contains? cf/flags :login-with-dingtalk)
       [:> bl/button-link* {:on-click login-with-dingtalk
                            :label (tr "auth.login-with-dingtalk-submit")
                            :class (stl/css :sso-btn)}])

     (when (contains? cf/flags :login-with-github)
       [:> bl/button-link* {:on-click login-with-github
                            :icon (raw-icon raw-icons/brand-github)
                            :label (tr "auth.login-with-github-submit")
                            :class (stl/css :sso-btn)}])

     (when (contains? cf/flags :login-with-gitlab)
       [:> bl/button-link* {:on-click login-with-gitlab
                            :icon (raw-icon raw-icons/brand-gitlab)
                            :label (tr "auth.login-with-gitlab-submit")
                            :class (stl/css :sso-btn)}])

     (when (contains? cf/flags :login-with-oidc)
       [:> bl/button-link* {:on-click login-with-oidc
                            :icon (raw-icon raw-icons/brand-openid)
                            :label (or (not-empty cf/oidc-name) (tr "auth.login-with-oidc-submit"))
                            :class (stl/css :sso-btn)}])]))

(mf/defc login-dialog*
  [{:keys [params] :as props}]
  [:*
   (when show-sso-login-buttons?
     [:*
      [:> sso-buttons* {:params params}]

      (when (or (contains? cf/flags :login)
                (contains? cf/flags :login-with-password)
                (contains? cf/flags :login-with-ldap))
        [:hr {:class (stl/css :separator)}])])

   (when (or (contains? cf/flags :login)
             (contains? cf/flags :login-with-password)
             (contains? cf/flags :login-with-ldap))
     [:> login-form* props])])

(mf/defc login-page*
  [{:keys [params]}]
  (let [go-register
        (mf/use-fn
         #(st/emit! (rt/nav :auth-register params)))]

    [:div {:class (stl/css :wrapper)}
     [:h1 {:class (stl/css :title)
           :data-testid "login-title"} (tr "auth.login-account-title")]

     [:p {:class (stl/css :tagline)}
      (tr "auth.login-tagline")]

     (when (contains? cf/flags :demo-warning)
       [:> demo-warning*])

     [:> login-dialog* {:params params}]

     [:hr {:class (stl/css :separator)}]

     [:div {:class (stl/css :links)}
      (when (contains? cf/flags :registration)
        [:div {:class (stl/css :register-row)}
         [:span {:class (stl/css :register-text)}
          (tr "auth.register") " "]
         [:> lk/link* {:action go-register
                       :class (stl/css :register-link)
                       :data-testid "register-submit"}
          (tr "auth.register-submit")]])]]))
