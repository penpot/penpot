;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.auth-register-test
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react" :as react]
   ["react-dom/client" :as rdc]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.ui.auth.register :as register]
   [app.util.globals :as globals]
   [app.util.i18n :refer [tr]]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]
   [rumext.v2 :as mf]))

(defn- ^:async submit-registration
  [response]
  (let [window       (.-window (JSDOM. "<!doctype html><div id='root'></div>"))
        document     (.-document window)
        container    (.getElementById document "root")
        previous-win (.-window js/globalThis)
        previous-doc (.-document js/globalThis)
        previous-act (.-IS_REACT_ACT_ENVIRONMENT js/globalThis)
        state        (atom {})]
    (set! (.-window js/globalThis) window)
    (set! (.-document js/globalThis) document)
    (set! (.-IS_REACT_ACT_ENVIRONMENT js/globalThis) true)
    (try
      (await
       (mock/with-mocks*
         {globals/window window
          globals/document document
          rp/cmd! (mock/stub (fn [_ _] (rx/observe-on :async response)))
          st/emit! (mock/stub (fn [event]
                                (swap! state #(ptk/update event %))))}
         (let [root (rdc/createRoot container)]
           (try
             (await (react/act
                     #(.render root
                               (mf/element register/register-validate-form*
                                           #js {:params {:token "token" :fullname "Example User"}
                                                :onSuccessCallback (fn [profile]
                                                                     (swap! state assoc :profile profile))}))))
             (await (react/act
                     (^:async fn []
                       (.click (.querySelector container "button[type='submit']"))
                       (await (async/wait-for #(seq @state) "registration result")))))
             (finally
               (await (react/act #(.unmount root))))))))
      @state
      (finally
        (.close window)
        (set! (.-window js/globalThis) previous-win)
        (set! (.-document js/globalThis) previous-doc)
        (set! (.-IS_REACT_ACT_ENVIRONMENT js/globalThis) previous-act)))))

(t/deftest ^:async sso-registration-reports-an-existing-email
  (let [cause (ex-info "Email already exists" {:type :validation :code :email-already-exists})
        state (await (submit-registration (rx/throw cause)))]
    (t/is (= (tr "errors.email-already-exists") (get-in state [:notification :content])))
    (t/is (= :error (get-in state [:notification :level])))))

(t/deftest ^:async registration-dialog-receives-activation-status-for-a-dingtalk-account
  (let [account {:is-active true :email "example@dingtalk.invalid"}
        state   (await (submit-registration (rx/of account)))]
    (t/is (= account (:profile state)))))
