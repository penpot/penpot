;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.settings-email-test
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react-dom/server" :as rds]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.settings.change-email :as change-email]
   [app.main.ui.settings.profile :as profile]
   [app.util.forms :as forms]
   [app.util.globals :as globals]
   [app.util.i18n :as i18n]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [frontend-tests.helpers.async :as async]
   [okulary.core :as l]
   [potok.v2.core :as ptk]
   [rumext.v2 :as mf]))

(defn- render-settings
  [email]
  (let [account {:auth-backend "dingtalk" :fullname "Ada" :email email}
        window  (.-window (JSDOM. "<!doctype html>"))]
    (try
      (with-redefs [refs/profile (l/atom account)
                    globals/document (.-document window)
                    globals/window window
                    i18n/tr (fn ([key] key) ([key & args] (str/join "|" (into [key] args))))]
        [(rds/renderToStaticMarkup (mf/element @#'profile/profile-form* #js {}))
         (rds/renderToStaticMarkup (mf/element change-email/change-email-modal #js {}))])
      (finally
        (.close window)))))

(t/deftest first-email-binding-keeps-the-primary-email-and-explains-where-to-confirm
  (let [email          "example@dingtalk.invalid"
        [profile form] (render-settings email)]
    (t/is (str/includes? profile email))
    (t/is (str/includes? profile "dashboard.change-email"))
    (t/is (str/includes? form "settings.profile.add-email"))
    (t/is (str/includes? form "modals.change-email.add-info"))
    (t/is (str/includes? form "modals.change-email.send-confirmation"))
    (t/is (not (str/includes? form email)))))

(t/deftest a-linked-dingtalk-account-keeps-the-usual-email-change-flow
  (let [email          "ada@example.org"
        [profile form] (render-settings email)]
    (t/is (str/includes? profile email))
    (t/is (str/includes? profile "dashboard.change-email"))
    (t/is (str/includes? form (str "modals.change-email.info|" email)))))

(t/deftest the-confirmation-notification-names-the-recipient-returned-by-the-server
  (let [state (atom {})]
    (with-redefs [st/emit! (fn [notification & _others]
                             (swap! state #(ptk/update notification %)))
                  i18n/tr (fn [_key & args] (first args))]
      (#'change-email/on-success {:email-to "new@example.org"})
      (t/is (= "new@example.org" (get-in @state [:notification :content]))))))

(t/deftest ^:async an-occupied-address-stays-a-field-error-until-edited
  (let [form  (atom {})
        cause (ex-info "Email already exists" {:type :validation :code :email-already-exists})]
    (await (async/observe (#'change-email/on-error form cause)))
    (t/is (= (i18n/tr "errors.email-already-exists")
             (get-in @form [:extra-errors :email-1 :message])))
    (forms/on-input-change form :email-1 "another@example.org")
    (t/is (nil? (get-in @form [:extra-errors :email-1])))))
