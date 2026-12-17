;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-admin-perms-test
  (:require
   [app.auth :as-alias auth]
   [app.common.uuid :as uuid]
   [app.rpc :as rpc]
   [app.rpc.admin.perms :as perms]
   [app.util.services :as-alias sv]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/deftest grantable-permissions-follow-method-registration
  (let [methods [[nil {::sv/name "get-team"}]
                 [nil {::sv/name "get-project"}]
                 [nil {::sv/name "create-admin-token" ::perms/session-only true}]]]
    (t/is (= #{"admin:get-team" "admin:get-project"}
             (perms/grantable-perms methods)))))

(t/deftest an-admin-token-permission-applies-only-to-its-method
  (let [id     (uuid/next)
        cfg    {::auth/superusers #{id}}
        params {::rpc/profile-id id
                ::rpc/auth-type :token
                ::rpc/token-type "admin"
                ::rpc/token-perms #{"admin:get-team"}}
        handler (fn [method]
                  (#'rpc/wrap-admin-authentication cfg (constantly :allowed)
                                                   {::sv/name method}))]
    (t/is (= :allowed ((handler "get-team") cfg params)))
    (t/is (= :missing-perms
             (try
               ((handler "get-project") cfg params)
               (catch clojure.lang.ExceptionInfo cause
                 (th/ex-code cause)))))))
