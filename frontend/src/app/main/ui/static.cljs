;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.static
  (:require-macros [app.main.style :as stl])
  (:require
   ["rxjs" :as rxjs]
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.uuid :as uuid]
   [app.main.data.auth :as da :refer [is-authenticated?]]
   [app.main.data.common :as dcm]
   [app.main.data.nitrate :as dnt]
   [app.main.errors :as errors]
   [app.main.refs :as refs]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.main.ui.auth.login :refer [login-dialog*]]
   [app.main.ui.auth.recovery-request :refer [recovery-request-page* recovery-sent-page*]]
   [app.main.ui.auth.register :as register]
   [app.main.ui.dashboard.sidebar :refer [sidebar*]]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.foundations.assets.icon :refer [icon*] :as i]
   [app.main.ui.ds.foundations.assets.raw-svg :refer [raw-svg*]]
   [app.main.ui.ds.product.loader :refer [loader*]]
   [app.main.ui.viewer.header :as viewer.header]
   [app.util.dom :as dom]
   [app.util.i18n :refer [tr]]
   [app.util.timers :as tm]
   [app.util.webapi :as wapi]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]
   [rumext.v2 :as mf]))

;; FIXME: this is a workaround until we export this class on beicon library
(def TimeoutError rxjs/TimeoutError)

(defn go-back-event
  "The navigation of the error page header. A team scoped page goes to
  the dashboard of the team on screen, which `dcm/go-to-dashboard-recent`
  resolves from the store, then the route, then the profile default: an
  error inside a file returns to the team that owns it. The other pages
  go to the profile's default team, and without a profile to the root."
  [profile is-team-scoped]
  (let [default-team-id (:default-team-id profile)]
    (cond
      (nil? (:id profile))    (rt/nav-root)
      is-team-scoped          (dcm/go-to-dashboard-recent)
      (some? default-team-id) (dcm/go-to-dashboard-recent :team-id default-team-id)
      :else                   (rt/nav-root))))

(mf/defc error-container*
  [{:keys [children is-team-scoped]}]
  (let [profile     (mf/deref refs/profile)
        profile-id  (:id profile)
        on-nav-root (mf/use-fn
                     (mf/deps profile is-team-scoped)
                     (fn []
                       (st/emit! (go-back-event profile is-team-scoped))))]
    [:section {:class (stl/css :exception-layout)}
     [:button
      {:class (stl/css :exception-header)
       :on-click on-nav-root}
      [:> raw-svg* {:id "penpot-logo-icon" :class (stl/css :penpot-logo)}]
      (when profile-id
        [:div {:class (stl/css :go-back-wrapper)}
         [:> icon* {:icon-id i/arrow :class (stl/css :back-arrow)}]
         [:span (if is-team-scoped
                  (tr "labels.internal-error.go-to-team")
                  (tr "not-found.no-permission.go-dashboard"))]])]
     [:div {:class (stl/css :deco-before)} [:> raw-svg* {:id "logo-error-screen"}]]
     (when-not profile-id
       [:button {:class (stl/css :login-header)
                 :on-click on-nav-root}
        (tr "labels.login")])

     [:div {:class (stl/css :exception-content)}
      [:div {:class (stl/css :container)} children]]

     [:div {:class (stl/css :deco-after2)}
      [:span (tr "labels.copyright-period")]
      [:> raw-svg* {:id "logo-error-screen"}]
      [:span (tr "not-found.made-with-love")]]]))

(mf/defc invalid-token
  [{:keys [reason]}]
  ;; Map the specific failure reason to actionable copy. Falls back to
  ;; the generic invitation-invalid message when the reason is missing
  ;; or unknown so the UX never regresses for unhandled cases.
  ;;
  ;; The branches use `tr` with literal keys (instead of `(tr key-var)`)
  ;; so the i18n usage scanner can statically track every key.
  [:> error-container* {}
   (case reason
     :email-mismatch
     [:*
      [:div {:class (stl/css :main-message)} (tr "errors.invite-email-mismatch")]]

     :token-expired
     [:*
      [:div {:class (stl/css :main-message)} (tr "errors.invite-expired")]]

     [:*
      [:div {:class (stl/css :main-message)} (tr "errors.invite-invalid")]
      [:div {:class (stl/css :desc-message)} (tr "errors.invite-invalid.info")]])])

(mf/defc login-modal*
  {::mf/private true}
  []
  (let [current-section  (mf/use-state :login)
        user-email       (mf/use-state "")
        register-token   (mf/use-state "")

        set-section
        (mf/use-fn
         (fn [event]
           (let [section (-> (dom/get-current-target event)
                             (dom/get-data "section")
                             (keyword))]
             (reset! current-section section))))

        set-section-recovery
        (mf/use-fn
         #(reset! current-section :recovery-request))

        set-section-login
        (mf/use-fn
         #(reset! current-section :login))

        success-login
        (mf/use-fn
         #(st/emit! (rt/reload true)))

        success-register
        (mf/use-fn
         (fn [data]
           (cond
             (:invitation-token data)
             (st/emit! (da/login-from-register
                        {:invitation-token (:invitation-token data)}))

             (:is-active data)
             (st/emit! (rt/reload true))

             :else
             (do
               (reset! user-email (:email data))
               (reset! current-section :register-email-sent)))))

        register-email-sent
        (mf/use-fn
         (fn [data]
           (reset! user-email (if (string? data) data (:email data)))
           (reset! current-section :register-email-sent)))

        recovery-email-sent
        (mf/use-fn
         (fn [email]
           (reset! user-email email)
           (reset! current-section :recovery-email-sent)))

        on-nav-root
        (mf/use-fn #(st/emit! (rt/nav :auth-login {})))]

    [:div {:class (stl/css :overlay)}
     [:div {:class (stl/css :dialog-login)}
      [:div {:class (stl/css :modal-close)}
       [:> icon-button* {:variant "ghost"
                         :aria-label (tr "labels.close")
                         :on-click on-nav-root
                         :icon i/close}]]
      [:div {:class (stl/css :login)}
       [:div {:class (stl/css :logo)}
        [:> raw-svg*  {:id "penpot-logo"
                       :class (stl/css :logo-icon)}]]

       (case @current-section
         :login
         [:*
          [:div {:class (stl/css :logo-title)} (tr "labels.login")]
          [:div {:class (stl/css :logo-subtitle)} (tr "not-found.login.free")]
          [:> login-dialog* {:on-recovery-request set-section-recovery
                             :on-success-callback success-login
                             :handle-redirect true}]
          [:hr {:class (stl/css :separator)}]
          [:div {:class (stl/css :change-section)}
           (tr "auth.register")
           " "
           [:button {:type "button"
                     :class (stl/css :link)
                     :data-section "register"
                     :on-click set-section}
            (tr "auth.register-submit")]]]

         :register
         [:*
          [:div {:class (stl/css :logo-title)} (tr "not-found.login.signup-free")]
          [:div {:class (stl/css :logo-subtitle)} (tr "not-found.login.start-using")]
          [:> register/register-methods* {:on-success-callback success-register :hide-separator true}]
          #_[:hr {:class (stl/css :separator)}]
          [:div {:class (stl/css :separator)}]
          [:div {:class (stl/css :change-section)}
           (tr "auth.already-have-account")
           " "
           [:button {:type "button"
                     :class (stl/css :link)
                     :data-section "login"
                     :on-click set-section}
            (tr "auth.login-here")]]
          [:div {:class (stl/css :links)}
           [:hr {:class (stl/css :separator)}]
           [:> register/terms-service-privacy-policy*]]]

         :register-validate
         [:div {:class (stl/css :form-container)}
          [:> register/register-form*
           {:params {:token @register-token}
            :on-success-callback register-email-sent}]
          [:div {:class (stl/css :links)}
           [:div {:class (stl/css :register)}
            [:a {:data-section "register"
                 :on-click set-section}
             (tr "labels.go-back")]]]]

         :register-email-sent
         [:div {:class (stl/css :form-container)}
          [:> register/register-success-page* {:params {:email @user-email :hide-logo true}}]]

         :recovery-request
         [:> recovery-request-page* {:go-back-callback set-section-login
                                     :on-success-callback recovery-email-sent}]

         :recovery-email-sent
         [:div {:class (stl/css :form-container)}
          [:> recovery-sent-page* {:email @user-email}]])]]]))

(mf/defc request-dialog*
  [{:keys [title content button-text on-button-click cancel-text on-close]}]
  (let [on-click (or on-button-click on-close)]
    [:div {:class (stl/css :overlay)}
     [:div {:class (stl/css :dialog)}
      [:div {:class (stl/css :modal-close)}
       [:> icon-button* {:variant "ghost"
                         :aria-label (tr "labels.close")
                         :on-click on-close
                         :icon i/close}]]
      [:div {:class (stl/css :dialog-title)} title]
      (for [[index content] (d/enumerate content)]
        [:div {:key index} content])
      [:div {:class (stl/css :sign-info)}
       (when cancel-text
         [:> button* {:variant "secondary"
                      :type "button"
                      :on-click on-close}
          cancel-text])
       [:> button* {:variant "primary" :on-click on-click} button-text]]]]))

(mf/defc request-access*
  [{:keys [file-id team-id is-default is-workspace profile]}]
  (let [requested*  (mf/use-state {:sent false :already-requested false})
        requested   (deref requested*)

        on-close
        (mf/use-fn
         (mf/deps profile)
         (fn []
           (let [team-id (:default-team-id profile)]
             (st/emit! (dcm/go-to-dashboard-recent :team-id team-id)))))

        on-success
        (mf/use-fn
         #(reset! requested* {:sent true :already-requested false}))

        on-error
        (mf/use-fn
         #(reset! requested* {:sent true :already-requested true}))

        on-request-access
        (mf/use-fn
         (mf/deps file-id team-id is-workspace)
         (fn []
           (let [params (if (some? file-id)
                          {:file-id file-id
                           :is-viewer (not is-workspace)}
                          {:team-id team-id})
                 mdata  {:on-success on-success
                         :on-error on-error}]
             (st/emit! (dcm/create-team-access-request
                        (with-meta params mdata))))))]

    (cond
      is-default
      [:> request-dialog* {:title (tr "not-found.no-permission.project")
                           :button-text (tr "not-found.no-permission.go-dashboard")
                           :on-close on-close}]

      (and (some? file-id) (:already-requested requested))
      [:> request-dialog* {:title (tr "not-found.no-permission.already-requested.file")
                           :content [(tr "not-found.no-permission.already-requested.or-others.file")]
                           :button-text (tr "not-found.no-permission.go-dashboard")
                           :on-close on-close}]

      (:already-requested requested)
      [:> request-dialog* {:title (tr "not-found.no-permission.already-requested.project")
                           :content [(tr "not-found.no-permission.already-requested.or-others.project")]
                           :button-text (tr "not-found.no-permission.go-dashboard")
                           :on-close on-close}]

      (:sent requested)
      [:> request-dialog* {:title (tr "not-found.no-permission.done.success")
                           :content [(tr "not-found.no-permission.done.remember")]
                           :button-text (tr "not-found.no-permission.go-dashboard")
                           :on-close on-close}]

      (some? file-id)
      [:> request-dialog* {:title (tr "not-found.no-permission.file")
                           :content [(tr "not-found.no-permission.you-can-ask.file")
                                     (tr "not-found.no-permission.if-approves")]
                           :button-text (tr "not-found.no-permission.ask")
                           :on-button-click on-request-access
                           :cancel-text (tr "not-found.no-permission.go-dashboard")
                           :on-close on-close}]

      (some? team-id)
      [:> request-dialog* {:title (tr "not-found.no-permission.project")
                           :content [(tr "not-found.no-permission.you-can-ask.project")
                                     (tr "not-found.no-permission.if-approves")]
                           :button-text (tr "not-found.no-permission.ask")
                           :on-button-click on-request-access
                           :cancel-text (tr "not-found.no-permission.go-dashboard")
                           :on-close on-close}])))

(mf/defc not-found*
  []
  [:> error-container* {}
   [:div {:class (stl/css :main-message)} (tr "labels.not-found.main-message")]
   [:div {:class (stl/css :desc-message)} (tr "not-found.desc-message.error")]
   [:div {:class (stl/css :desc-message)} (tr "not-found.desc-message.doesnt-exist")]])

(mf/defc bad-gateway*
  []
  (let [handle-retry
        (mf/use-fn
         (fn [] (st/emit! (rt/assign-exception nil))))]
    [:> error-container* {}
     [:div {:class (stl/css :main-message)} (tr "labels.bad-gateway.main-message")]
     [:div {:class (stl/css :desc-message)} (tr "labels.bad-gateway.desc-message")]
     [:div {:class (stl/css :sign-info)}
      [:> button* {:variant "primary" :on-click handle-retry} (tr "labels.retry")]]]))

(mf/defc service-unavailable*
  []
  (let [on-click (mf/use-fn #(st/emit! (rt/assign-exception nil)))]
    [:> error-container* {}
     [:div {:class (stl/css :main-message)} (tr "labels.service-unavailable.main-message")]
     [:div {:class (stl/css :desc-message)} (tr "labels.service-unavailable.desc-message")]
     [:div {:class (stl/css :sign-info)}
      [:> button* {:variant "primary" :on-click on-click} (tr "labels.retry")]]]))

(mf/defc nitrate-unavailable*
  []
  [:section {:class (stl/css :nitrate-unavailable-layout)}
   [:div {:class (stl/css :nitrate-unavailable-content)}
    [:> raw-svg* {:id "logo-nitrate-unavailable" :class (stl/css :nitrate-unavailable-logo)}]
    [:p {:class (stl/css :nitrate-unavailable-message)}
     (tr "labels.nitrate-unavailable.main-message")]]
   [:p {:class (stl/css :nitrate-unavailable-footer)}
    (tr "labels.copyright-period")]])

(mf/defc nitrate-not-configured-page*
  []
  [:section {:class (stl/css :nitrate-unavailable-layout)}
   [:div {:class (stl/css :nitrate-unavailable-content)}
    [:> raw-svg* {:id "logo-nitrate-unavailable" :class (stl/css :nitrate-unavailable-logo)}]
    [:div {:class (stl/css :nitrate-unavailable-message)}
     (tr "labels.nitrate-not-configured.main-message")]
    [:div {:class (stl/css :nitrate-not-configured-message)}
     (tr "labels.nitrate-not-configured.desc-message")]
    [:div {:class (stl/css :nitrate-not-configured-message)}
     [:span
      (tr "labels.nitrate-not-configured.learn-more")
      " "
      [:a {:href "https://help.penpot.app/technical-guide/getting-started/docker/#update-penpot"
           :target "_blank"
           :rel "noopener noreferrer"}
       (tr "labels.nitrate-not-configured.technical-guide")]]]]

   [:p {:class (stl/css :nitrate-unavailable-footer)}
    (tr "labels.copyright-period")]])

(mf/defc webgl-context-lost*
  []
  (let [on-reload (mf/use-fn #(js/location.reload))]
    [:> error-container* {}
     [:div {:class (stl/css :main-message)} (tr "errors.webgl-context-lost.main-message")]
     [:div {:class (stl/css :desc-message)} (tr "errors.webgl-context-lost.desc-message")]
     [:div {:class (stl/css :buttons-container)}
      [:> button* {:variant "primary" :on-click on-reload}
       (tr "labels.reload-page")]]]))

(mf/defc module-load-error*
  []
  (let [on-reload (mf/use-fn #(js/location.reload))]
    [:> error-container* {}
     [:div {:class (stl/css :main-message)} (tr "errors.module-load.main-message")]
     [:div {:class (stl/css :desc-message)} (tr "errors.module-load.desc-message")]
     [:div {:class (stl/css :buttons-container)}
      [:> button* {:variant "primary" :on-click on-reload}
       (tr "labels.reload-page")]]]))

(mf/defc internal-error*
  [{:keys [on-reset report] :as props}]
  (let [report-uri (mf/use-ref nil)
        on-reset   (or on-reset #(st/emit! (rt/assign-exception nil)))

        support-contact-click
        (mf/use-fn
         (mf/deps on-reset report)
         (fn []
           (tm/schedule on-reset)
           (let [error-report-id (uuid/next)
                 error-href (rt/get-current-href)]
             (set! errors/last-report {:id error-report-id :content report})
             (st/emit!
              (rt/nav :settings-feedback {:type "issue"
                                          :error-report-id error-report-id
                                          :error-href error-href})))))

        on-download
        (mf/use-fn
         (fn [event]
           (dom/prevent-default event)
           (when-let [uri (mf/ref-val report-uri)]
             (dom/trigger-download-uri "report" "text/plain" uri))))]

    (mf/with-effect [report]
      (when (some? report)
        (set! errors/last-report report)
        (let [report (wapi/create-blob report "text/plain")
              uri    (wapi/create-uri report)]
          (mf/set-ref-val! report-uri uri)
          (fn []
            (wapi/revoke-uri uri)))))

    [:> error-container* {:is-team-scoped true}
     [:div {:class (stl/css :main-message)} (tr "labels.internal-error.main-message")]

     [:div {:class (stl/css :desc-message)}
      [:p {:class (stl/css :desc-text)} (tr "labels.internal-error.desc-message-first")]
      [:p {:class (stl/css :desc-text)} (tr "labels.internal-error.desc-message-second")]]

     (when (some? report)
       [:button {:type "button"
                 :class (stl/css :download-link)
                 :on-click on-download}
        (tr "labels.download" "report.txt")])

     [:div {:class (stl/css :buttons-container)}
      [:> button* {:variant "secondary"
                   :type "button"
                   :class (stl/css :support-btn)
                   :on-click support-contact-click} (tr "labels.contact-support")]
      [:> button* {:variant "primary"
                   :type "button"
                   :class (stl/css :retry-btn)
                   :on-click on-reset} (tr "labels.retry")]]]))

(defn- load-info
  "Load exception page info"
  [path-params]
  (let [default {:loaded true}
        stream  (cond
                  (:file-id path-params)
                  (->> (rp/cmd! :get-file-info {:id (:file-id path-params)})
                       (rx/map (fn [info]
                                 {:loaded true
                                  :file-id (:id info)})))

                  (:team-id path-params)
                  (->> (rp/cmd! :get-team-info {:id (:team-id path-params)})
                       (rx/map (fn [info]
                                 {:loaded true
                                  :team-id (:id info)
                                  :team-default (:is-default info)})))

                  :else
                  (rx/of default))]

    (->> stream
         (rx/timeout 3000)
         (rx/catch (fn [cause]
                     (if (instance? TimeoutError cause)
                       (rx/of default)
                       (rx/throw cause)))))))

(mf/defc context-wrapper*
  [{:keys [is-workspace is-dashboard is-viewer profile children]}]
  [:*
   (cond
     is-workspace
     [:div {:class (stl/css :workspace)}
      [:div {:class (stl/css :workspace-left)}
       [:> raw-svg* {:id "penpot-logo-icon"}]
       [:div
        [:div {:class (stl/css :project-name)} (tr "not-found.no-permission.project-name")]
        [:div {:class (stl/css :file-name)} (tr "not-found.no-permission.penpot-file")]]]
      [:div {:class (stl/css :workspace-right)}]]

     is-viewer
     [:div {:class (stl/css :viewer)}
      ;; FIXME: the viewer header was never designed to be reused
      ;; from other parts of the application, and this code looks
      ;; like a fast workaround reusing it as-is without a proper
      ;; component adaptation for be able to use it easily it on
      ;; viewer context or static error page context
      [:& viewer.header/header {:project
                                {:name (tr "not-found.no-permission.project-name")}
                                :index 0
                                :file {:name (tr "not-found.no-permission.penpot-file")}
                                :page nil
                                :frame nil
                                :permissions {:is-logged true}
                                :zoom 1
                                :section :interactions
                                :shown-thumbnails false
                                :interactions-mode nil}]]

     is-dashboard
     [:div {:class (stl/css :dashboard)}
      [:div {:class (stl/css :dashboard-sidebar)}
       [:> sidebar*
        {:team nil
         :projects []
         :project (:default-project-id profile)
         :profile profile
         :section :dashboard-projects
         :search-term ""}]]])

   children])

(mf/defc sso-error-section*
  "Shown in place of the dashboard/workspace (same static skeleton and
  `request-dialog*` used by the no-permission dialogs) when the organization
  SSO exchange with the identity provider fails."
  {::mf/private true}
  [{:keys [organization-id team-id profile is-workspace is-dashboard organization-name]}]
  (let [clean-token
        (mf/with-memo []
          (-> (rt/get-current-token)
              (dom/remove-query-param :sso-error)
              (dom/remove-query-param :organization-id)))

        clean-url (rt/token->url clean-token)

        _ (mf/with-effect []
            ;; Consume the marker once: scrub it from the URL bar so a
            ;; browser refresh doesn't keep re-showing this dialog.
            (dom/replace-history-state! clean-url))

        on-close
        (mf/use-fn
         (mf/deps profile)
         (fn []
           ;; Land on the user's own default team
           (st/emit! (rt/assign-exception nil)
                     (dcm/go-to-dashboard-recent :team-id (:default-team-id profile)))))

        on-retry
        (mf/use-fn
         (mf/deps organization-id team-id clean-token)
         (fn []
           (st/emit! (rt/assign-exception nil))
           (if (or team-id organization-id)
             ;; Retry with team-id and/or organization-id to trigger SSO check
             (st/emit! (dnt/retry-organization-sso {:team-id team-id
                                                    :organization-id organization-id
                                                    :query-string (rt/token->query-string clean-token)}))
             ;; Fallback: just navigate to clean URL
             (st/emit! (rt/nav-raw :uri clean-url)))))]

    [:> context-wrapper* {:is-dashboard (or is-dashboard (not is-workspace))
                          :is-workspace is-workspace
                          :profile profile}
     [:> request-dialog* {:title (tr "labels.sso-error.title", organization-name)
                          :content [(tr "labels.sso-error.desc-message")]
                          :button-text (tr "labels.sso-error.retry")
                          :on-button-click on-retry
                          :cancel-text (tr "not-found.no-permission.go-dashboard")
                          :on-close on-close}]]))

(mf/defc exception-section*
  {::mf/private true}
  [{:keys [data] :as props}]
  (let [type        (get data :type)
        cause       (get data ::errors/instance)
        environment (errors/environment-error? cause)

        report      (mf/with-memo [cause]
                      (when (ex/exception? cause)
                        (errors/generate-report cause {:format (if environment :compact :full)})))

        props       (mf/spread-props props {:report report})]

    (mf/with-effect [report type cause]
      (when (and (ex/exception? cause)
                 (not (contains? #{:not-found :authentication} type)))
        ;; Environment pages are audit-only: they use the canonical
        ;; `handled-exception` event instead of `exception-page`.
        (errors/submit-report :event-name (if environment "handled-exception" "exception-page")
                              :report report
                              :hint (ex/get-hint cause)
                              :cause cause)))

    (case type
      :not-found
      [:> not-found* {}]

      :authentication
      [:> not-found* {}]

      :bad-gateway
      [:> bad-gateway* props]

      :service-unavailable
      [:> service-unavailable*]

      :nitrate-unavailable
      [:> nitrate-unavailable*]

      :nitrate-not-configured
      [:> nitrate-not-configured-page*]

      :module-load
      [:> module-load-error*]

      :sso-error
      [:> sso-error-section* {:organization-id (get data :organization-id)
                              :organization-name (get data :organization-name)
                              :team-id (get data :team-id)
                              :profile (mf/deref refs/profile)
                              :is-workspace (get data :is-workspace false)
                              :is-dashboard (get data :is-dashboard true)}]

      [:> internal-error* props])))

(defn screen-kind
  "Classify the `screen` query param for the exception page.

  The param carries the route name (`?screen=<name>&params`), so the
  viewer is \"viewer\" and every team dashboard is \"dashboard-*\". Returns
  `:workspace`, `:dashboard`, `:viewer`, or nil when the screen is not a
  request-access candidate. Reads the param with `rt/get-query-param`
  because a repeated param arrives as a vector."
  [query-params]
  (let [screen (rt/get-query-param query-params :screen)]
    (cond
      (= screen "workspace")
      :workspace

      (and (string? screen)
           (str/starts-with? screen "dashboard"))
      :dashboard

      (= screen "viewer")
      :viewer)))

(mf/defc exception-page*
  [{:keys [data route] :as props}]

  (let [type        (:type data)
        params      (:query-params route)

        kind        (screen-kind params)
        workspace?  (= kind :workspace)
        dashboard?  (= kind :dashboard)
        view?       (= kind :viewer)

        ;; We store the request access info int this state
        info*       (mf/use-state nil)
        info        (deref info*)

        profile     (mf/deref refs/profile)

        auth-error? (= type :authentication)
        not-found?  (= type :not-found)

        authenticated? (is-authenticated? profile)

        ;; Keeps whether the user was authenticated when this component first mounted.
        initial-authenticated? (mf/with-memo [] authenticated?)

        request-access?
        (and
         (or workspace? dashboard? view?)
         (or (some? (:file-id info))
             (some? (:team-id info))))]

    (mf/with-effect [params info]
      (when-not (:loaded info)
        (->> (load-info params)
             (rx/subs! (partial reset! info*)
                       (partial reset! info* {:loaded true})))))


    (if (or auth-error? not-found?)
      (cond
        (not authenticated?)
        [:> context-wrapper*
         {:is-workspace workspace?
          :is-dashboard dashboard?
          :is-viewer view?
          :profile profile}
         [:> login-modal* {}]]

        ;; The user was not authenticated when exception-page first
        ;; mounted, but they have just logged in via the login modal.
        ;; Show a loading indicator to prevent briefly flashing the
        ;; "no permission" dialog.
        (not initial-authenticated?)
        [:> loader* {:title (tr "labels.loading") :overlay true}]

        :else
        (when (get info :loaded false)
          (if request-access?
            [:> context-wrapper* {:is-workspace workspace?
                                  :is-dashboard dashboard?
                                  :is-viewer view?
                                  :profile profile}
             [:> request-access* {:file-id (:file-id info)
                                  :team-id  (:team-id info)
                                  :is-default (:team-default info)
                                  :profile profile
                                  :is-workspace workspace?}]]
            [:> exception-section* props])))

      [:> exception-section* props])))
