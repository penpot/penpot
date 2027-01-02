;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.purge-params-test
  (:require
   [app.common.schema :as sm]
   [app.features.purge :as purge]
   [clojure.test :as t]))

(def profile-id #uuid "00000000-0000-0000-0000-000000000001")
(def team-id #uuid "00000000-0000-0000-0000-000000000002")
(def project-id #uuid "00000000-0000-0000-0000-000000000003")
(def file-id #uuid "00000000-0000-0000-0000-000000000004")
(def font-variant-id #uuid "00000000-0000-0000-0000-000000000005")

(defn- valid?
  [schema value]
  ((sm/validator schema) value))

(t/deftest deletion-source-is-closed
  (let [value {:type :file :id file-id}]
    (t/is (valid? purge/schema:deletion-source value))
    (t/is (not (valid? purge/schema:deletion-source (assoc value :version 2))))
    (t/is (not (valid? purge/schema:deletion-source (assoc value :type :snapshot))))
    (t/is (not (valid? purge/schema:deletion-source (assoc value :id "bad"))))
    (t/is (not (valid? purge/schema:deletion-source (assoc value :extra true))))
    (t/is (not (valid? purge/schema:deletion-source (assoc value :root value))))))

(t/deftest json-deletion-source-decoding
  (let [decode (sm/decoder purge/schema:deletion-source sm/json-transformer)
        value  (decode {:type "project" :id (str project-id)})]
    (t/is (= {:type :project :id project-id} value))
    (t/is (valid? purge/schema:deletion-source value))))

(t/deftest file-payload-requires-a-deletion-source-and-rejects-extra-fields
  (let [params {:file-id file-id :deletion-source {:type :file :id file-id}}]
    (t/is (valid? purge/schema:file-params params))
    (t/is (not (valid? purge/schema:file-params (dissoc params :deletion-source))))
    (t/is (not (valid? purge/schema:file-params (assoc params :deletion-source nil))))
    (t/is (not (valid? purge/schema:file-params (assoc params :generation file-id))))))

(t/deftest project-payload-requires-a-deletion-source-and-rejects-extra-fields
  (let [params {:project-id project-id :deletion-source {:type :project :id project-id}}]
    (t/is (valid? purge/schema:project-params params))
    (t/is (not (valid? purge/schema:project-params (dissoc params :deletion-source))))
    (t/is (not (valid? purge/schema:project-params (assoc params :legacy true))))))

(t/deftest team-payload-requires-a-deletion-source-and-rejects-extra-fields
  (let [params {:team-id team-id :deletion-source {:type :team :id team-id}}]
    (t/is (valid? purge/schema:team-params params))
    (t/is (not (valid? purge/schema:team-params (dissoc params :deletion-source))))
    (t/is (not (valid? purge/schema:team-params (assoc params :extra true))))))

(t/deftest profile-payload-requires-a-deletion-source-and-rejects-extra-fields
  (let [params {:profile-id profile-id :deletion-source {:type :profile :id profile-id}}]
    (t/is (valid? purge/schema:profile-params params))
    (t/is (not (valid? purge/schema:profile-params (dissoc params :deletion-source))))
    (t/is (not (valid? purge/schema:profile-params (assoc params :extra true))))))

(t/deftest font-variant-payload-requires-a-deletion-source-and-rejects-extra-fields
  (let [params {:team-id team-id :font-variant-id font-variant-id
                :deletion-source {:type :font-variant :id font-variant-id}}]
    (t/is (valid? purge/schema:font-variant-params params))
    (t/is (not (valid? purge/schema:font-variant-params (dissoc params :deletion-source))))
    (t/is (not (valid? purge/schema:font-variant-params (assoc params :extra true))))))

(t/deftest compatible-ancestor-paths
  (t/is (valid? purge/schema:profile-params
                {:profile-id profile-id
                 :deletion-source {:type :profile :id profile-id}}))
  (t/is (valid? purge/schema:team-params
                {:team-id team-id
                 :deletion-source {:type :profile :id profile-id}}))
  (t/is (valid? purge/schema:project-params
                {:team-id team-id :project-id project-id
                 :deletion-source {:type :team :id team-id}}))
  (t/is (valid? purge/schema:file-params
                {:team-id team-id :project-id project-id :file-id file-id
                 :deletion-source {:type :profile :id profile-id}}))
  (t/is (valid? purge/schema:font-variant-params
                {:team-id team-id :font-variant-id file-id
                 :deletion-source {:type :team :id team-id}})))

(t/deftest incompatible-root-and-path-are-rejected
  (let [params {:team-id team-id :project-id project-id :file-id file-id}]
    (t/is (not (valid? purge/schema:file-params
                       (assoc params :deletion-source {:type :team :id profile-id}))))
    (t/is (not (valid? purge/schema:file-params
                       (assoc (dissoc params :project-id) :deletion-source {:type :team :id team-id}))))
    (t/is (not (valid? purge/schema:team-params
                       {:team-id team-id
                        :deletion-source {:type :project :id project-id}})))
    (t/is (not (valid? purge/schema:profile-params
                       {:profile-id profile-id
                        :deletion-source {:type :team :id team-id}})))))

(t/deftest compatibility-rejects-invalid-sources-and-targets
  (let [params {:file-id file-id
                :deletion-source {:type :file :id file-id :version 1}}]
    (t/is (not (purge/valid-deletion-path? :file params)))
    (t/is (not (purge/valid-deletion-path? :snapshot (update params :deletion-source dissoc :version))))))

(t/deftest job-json-decoding
  (let [decode (sm/decoder purge/schema:file-params sm/json-transformer)
        value  (decode {:file-id (str file-id)
                        :deletion-source {:type "file" :id (str file-id)}})]
    (t/is (= {:file-id file-id
              :deletion-source {:type :file :id file-id}}
             value))
    (t/is (valid? purge/schema:file-params value))))

(t/deftest decoding-does-not-accept-a-payload-without-deletion-source
  (let [decode (sm/decoder purge/schema:file-params sm/json-transformer)
        value  (decode {:file-id (str file-id) :generation (str file-id)})]
    (t/is (not (valid? purge/schema:file-params value)))))
