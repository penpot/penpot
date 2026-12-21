;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.common-test
  (:require
   [app.common.uuid :as uuid]
   [app.main.data.common :as dc]
   [app.main.repo :as rp]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.state :as ths]
   [potok.v2.core :as ptk]))

(defn- make-share-link
  []
  {:id (uuid/next)
   :flags :view
   :type "view"})

(t/deftest ^:async delete-share-link-removes-the-link-after-success
  (let [link  (make-share-link)
        store (ptk/store {:state {:share-links [link]}})]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [_cmd _params] (rx/of nil)))}
       (let [state (await (ths/run-store-promise store [(dc/delete-share-link link)]))]
         (t/is (empty? (:share-links state))
               "the deleted link is no longer in the store"))))))

(t/deftest ^:async delete-share-link-keeps-the-link-when-the-request-fails
  (let [link   (make-share-link)
        cause  (ex-info "http error" {:type :authorization
                                      :code :not-share-link-owner
                                      :hint "You can only delete share links you created"})
        errors (atom [])
        store  (ptk/store {:state {:share-links [link]}
                           :on-error #(swap! errors conj %)})]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [_cmd _params] (rx/throw cause)))}
       (let [state (await (ths/run-store-promise store [(dc/delete-share-link link)]))]
         (t/is (= [link] (:share-links state))
               "a failed deletion keeps the link in the store")
         (t/is (= [cause] @errors)
               "the failure reaches the store error handler"))))))
