;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.settings-change-email-test
  (:require
   [app.main.ui.settings.change-email :as change-email]
   [app.util.i18n :as i18n]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.i18n :as i18n-helpers]))

(t/deftest domain-error-marks-new-email-field
  (let [form (atom {:errors {}})]
    (with-redefs [i18n/tr i18n-helpers/tr-stub]
      (@#'change-email/on-error
       form
       (ex-info "email domain is not allowed"
                {:type :restriction
                 :code :email-domain-is-not-allowed})))
    (t/is (= {:message "errors.email-domain-not-allowed"}
             (get-in @form [:errors :email-1])))))
