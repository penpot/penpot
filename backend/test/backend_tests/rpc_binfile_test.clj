;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-binfile-test
  (:require
   [app.common.uuid :as uuid]
   [app.rpc :as rpc]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(t/deftest legacy-import-rpc-is-not-registered
  (let [methods (::rpc/methods th/*system*)]
    (t/is (not (contains? methods :import-binfile)))
    (t/is (contains? methods :create-import-binfile-job))))

(t/deftest legacy-import-rpc-returns-not-found
  (let [handler (rpc/make-rpc-handler (::rpc/methods th/*system*))
        request (assoc (th/make-dummy-request {:method :post})
                       :path-params {:method-name "import-binfile"}
                       :params {})
        error   (try (handler request)
                     (catch Exception cause cause))]
    (t/is (th/ex-of-type? error :not-found))))

(t/deftest create-import-binfile-job-rejects-v1-by-default
  (let [profile (th/create-profile* 1 {:is-active true})
        out     (th/command!
                 {::th/type :create-import-binfile-job
                  ::rpc/profile-id (:id profile)
                  :params {:project-id (:default-project-id profile)
                           :name "imported"
                           :version 1}
                  :upload-id (uuid/random)})]
    (t/is (th/ex-of-code? (:error out) :binfile-v1-disabled))))
