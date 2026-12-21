;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.purge-reason-test
  (:require
   [app.common.schema :as sm]
   [app.tasks.purge-reason :as reason]
   [clojure.test :as t]))

(def profile-id #uuid "00000000-0000-0000-0000-000000000001")
(def team-id #uuid "00000000-0000-0000-0000-000000000002")
(def project-id #uuid "00000000-0000-0000-0000-000000000003")
(def file-id #uuid "00000000-0000-0000-0000-000000000004")
(def generation #uuid "00000000-0000-0000-0000-000000000005")

(defn- valid?
  [schema value]
  ((sm/validator schema) value))

(t/deftest reason-is-versioned-and-closed
  (let [value {:version 1 :root {:type :file :id file-id}}]
    (t/is (valid? reason/schema:reason value))
    (t/is (not (valid? reason/schema:reason (assoc value :version 2))))
    (t/is (not (valid? reason/schema:reason (assoc-in value [:root :type] :snapshot))))
    (t/is (not (valid? reason/schema:reason (assoc-in value [:root :id] "bad"))))
    (t/is (not (valid? reason/schema:reason (assoc value :extra true))))
    (t/is (not (valid? reason/schema:reason (assoc-in value [:root :extra] true))))))

(t/deftest json-reason-decoding
  (let [decode (sm/decoder reason/schema:reason sm/json-transformer)
        value  (decode {:version 1 :root {:type "project" :id (str project-id)}})]
    (t/is (= {:version 1 :root {:type :project :id project-id}} value))
    (t/is (valid? reason/schema:reason value))))

(t/deftest legacy-and-versioned-jobs-coexist
  (let [legacy {:file-id file-id :generation generation}
        modern {:file-id file-id :reason {:version 1 :root {:type :file :id file-id}}}]
    (t/is (valid? reason/schema:file-params legacy))
    (t/is (valid? reason/schema:file-params modern))
    (t/is (not (valid? reason/schema:file-params (assoc modern :generation generation))))
    (t/is (not (valid? reason/schema:file-params {:file-id file-id})))
    (t/is (not (valid? reason/schema:file-params (assoc legacy :reason nil))))
    (t/is (not (valid? reason/schema:file-params (assoc modern :extra true))))))

(t/deftest compatible-ancestor-paths
  (t/is (valid? reason/schema:profile-params
                {:profile-id profile-id
                 :reason {:version 1 :root {:type :profile :id profile-id}}}))
  (t/is (valid? reason/schema:team-params
                {:team-id team-id
                 :reason {:version 1 :root {:type :profile :id profile-id}}}))
  (t/is (valid? reason/schema:project-params
                {:team-id team-id :project-id project-id
                 :reason {:version 1 :root {:type :team :id team-id}}}))
  (t/is (valid? reason/schema:file-params
                {:team-id team-id :project-id project-id :file-id file-id
                 :reason {:version 1 :root {:type :profile :id profile-id}}}))
  (t/is (valid? reason/schema:font-variant-params
                {:team-id team-id :font-variant-id file-id
                 :reason {:version 1 :root {:type :team :id team-id}}})))

(t/deftest incompatible-root-and-path-are-rejected
  (let [params {:team-id team-id :project-id project-id :file-id file-id}]
    (t/is (not (valid? reason/schema:file-params
                       (assoc params :reason {:version 1 :root {:type :team :id profile-id}}))))
    (t/is (not (valid? reason/schema:file-params
                       (assoc (dissoc params :project-id) :reason {:version 1 :root {:type :team :id team-id}}))))
    (t/is (not (valid? reason/schema:team-params
                       {:team-id team-id
                        :reason {:version 1 :root {:type :project :id project-id}}})))
    (t/is (not (valid? reason/schema:profile-params
                       {:profile-id profile-id
                        :reason {:version 1 :root {:type :team :id team-id}}})))))

(t/deftest compatibility-rejects-invalid-reasons-and-targets
  (let [params {:file-id file-id
                :reason {:version 2 :root {:type :file :id file-id}}}]
    (t/is (not (reason/compatible? :file params)))
    (t/is (not (reason/compatible? :snapshot (assoc-in params [:reason :version] 1))))))

(t/deftest versioned-job-json-decoding
  (let [decode (sm/decoder reason/schema:file-params sm/json-transformer)
        value  (decode {:file-id (str file-id)
                        :reason {:version 1 :root {:type "file" :id (str file-id)}}})]
    (t/is (= {:file-id file-id
              :reason {:version 1 :root {:type :file :id file-id}}}
             value))
    (t/is (valid? reason/schema:file-params value))))

(t/deftest legacy-job-json-decoding
  (let [decode (sm/decoder reason/schema:file-params sm/json-transformer)
        value  (decode {:file-id (str file-id) :generation (str generation)})]
    (t/is (= {:file-id file-id :generation generation} value))
    (t/is (valid? reason/schema:file-params value))))
