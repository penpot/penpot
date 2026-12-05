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

(t/deftest test-database-uri-comes-only-from-test-environment
  (is (= (:penpot-test-database-uri env) (some-> (:database-uri th/config) str))))

(t/deftest explicit-test-credentials-are-preserved
  (is (= (or (:penpot-test-database-username env) (:database-username cf/default))
         (:database-username th/config)))
  (is (= (or (:penpot-test-database-password env) (:database-password cf/default))
         (:database-password th/config))))

(t/deftest config-only-fixture-does-not-require-a-database
  (with-redefs [th/config (dissoc th/config :database-uri)
                ig/load-namespaces (fn [_] (throw (ex-info "system started" {})))]
    (is (= :ran (th/init-config (constantly :ran))))))

(t/deftest system-fixture-rejects-missing-test-database
  (with-redefs [th/config (dissoc th/config :database-uri)
                ig/load-namespaces (fn [_] (throw (ex-info "system started" {})))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"scripts/test-postgres"
                          (th/init-system (constantly :ran))))))

(t/deftest system-fixture-rejects-blank-test-database
  (with-redefs [th/config (assoc th/config :database-uri "")
                ig/load-namespaces (fn [_] (throw (ex-info "system started" {})))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"PENPOT_TEST_DATABASE_URI"
                          (th/init-system (constantly :ran))))))
