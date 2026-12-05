;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.test-config-boundary-test
  (:require
   [app.config :as cf]
   [backend-tests.helpers :as th]
   [clojure.test :as t :refer [is]]
   [environ.core :refer [env]]
   [integrant.core :as ig]))

(t/deftest test-database-uri-falls-back-to-legacy-default
  (with-redefs [env {}]
    (let [config (cf/read-config :prefix "penpot-test"
                                 :default (merge cf/default th/default))]
      (is (= "postgresql://postgres/penpot_test" (str (:database-uri config)))))))

(t/deftest test-database-environment-overrides-defaults
  (with-redefs [env {:penpot-test-database-uri "postgresql://example/test"
                     :penpot-test-database-username "test-user"
                     :penpot-test-database-password "test-password"}]
    (let [config (cf/read-config :prefix "penpot-test"
                                 :default (merge cf/default th/default))]
      (is (= "postgresql://example/test" (str (:database-uri config))))
      (is (= "test-user" (:database-username config)))
      (is (= "test-password" (:database-password config))))))

(t/deftest test-database-uri-uses-environment-or-default
  (is (= (or (:penpot-test-database-uri env) (:database-uri th/default))
         (some-> (:database-uri th/config) str))))

(t/deftest explicit-test-credentials-are-preserved
  (is (= (or (:penpot-test-database-username env) (:database-username cf/default))
         (:database-username th/config)))
  (is (= (or (:penpot-test-database-password env) (:database-password cf/default))
         (:database-password th/config))))

(t/deftest config-only-fixture-does-not-require-a-database
  (with-redefs [th/config (dissoc th/config :database-uri)
                ig/load-namespaces (fn [_] (throw (ex-info "system started" {})))]
    (is (= :ran (th/init-config (constantly :ran))))))

(t/deftest system-fixture-does-not-reject-missing-test-database-early
  (with-redefs [th/config (dissoc th/config :database-uri)
                ig/load-namespaces (fn [_] (throw (ex-info "system started" {})))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"system started"
                          (th/init-system (constantly :ran))))))
