;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.setup-test
  (:require
   [app.config :as cf]
   [app.db :as db]
   [app.db :as-alias db]
   [app.loggers.audit :as audit]
   [app.setup :as setup]
   [app.setup.keys :as keys]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [integrant.core :as ig]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(t/deftest secret-key-is-required
  (t/testing "a missing key is rejected with the environment variable names"
    (let [err (try
                (#'setup/require-secret-key nil)
                nil
                (catch Exception e e))
          edata (ex-data err)]
      (t/is (some? err))
      (t/is (= :missing-secret-key (:code edata)))
      (t/is (= "PENPOT_SECRET_KEY or PENPOT_SECRET_KEY_FILE is required"
               (:hint edata)))))
  (t/testing "a blank key is rejected"
    (let [err (try
                (#'setup/require-secret-key "  \n\t")
                nil
                (catch Exception e e))]
      (t/is (some? err))))
  (t/testing "a configured key is returned unchanged"
    (t/is (= "configured" (#'setup/require-secret-key "configured")))))

(defn- init-props
  [events extra-config]
  (with-redefs [audit/submit (fn [_ event] (swap! events conj event))]
    (ig/init-key :app.setup/props
                 (merge {::db/pool        th/*pool*
                         :app.setup/key   "configured-secret"}
                        extra-config))))

(defn- assert-props-initialized
  [props]
  (t/testing "the configured secret is used verbatim"
    (t/is (= "configured-secret" (:secret-key props))))
  (t/testing "the token key derives from the configured secret"
    (t/is (= (vec (keys/derive "configured-secret" :salt "tokens"))
             (vec (:tokens-key props)))))
  (t/testing "the instance id is initialized and persisted"
    (t/is (some? (:instance-id props)))
    (let [row (db/get* th/*pool* :server-prop {:id "instance-id"})]
      (t/is (= (:instance-id props)
               (db/decode-transit-pgobject (:content row)))))))

(t/deftest props-emit-instance-start-by-default
  (let [events (atom [])
        props  (init-props events {})]
    (t/testing "exactly one instance-start trigger event is emitted"
      (t/is (= 1 (count @events)))
      (let [event (first @events)]
        (t/is (= "trigger" (:type event)))
        (t/is (= "instance-start" (:name event)))
        (t/is (= (:full cf/version) (get-in event [:props :version])))
        (t/is (= (mapv name cf/flags) (get-in event [:props :flags])))
        (t/is (= (str (cf/get :public-uri))
                 (get-in event [:props :public-uri])))))
    (assert-props-initialized props)))

(t/deftest props-skip-instance-start-when-opted-out
  (db/insert! th/*pool* :server-prop
              {:id "test-prop" :preload true :content (db/tjson "test-value")})
  (let [events (atom [])
        props  (init-props events {:app.setup/emit-instance-start? false})]
    (t/testing "no audit event is emitted"
      (t/is (empty? @events)))
    (t/testing "properties, keys and instance id are still initialized"
      (t/is (= "test-value" (:test-prop props)))
      (assert-props-initialized props))))
