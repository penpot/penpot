;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-exporter-render-test
  (:require
   [app.common.features :as cfeat]
   [app.common.uuid :as uuid]
   [app.http.session :as session]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once (t/compose-fixtures th/init-config th/init-system))
(t/use-fixtures :each th/database-reset)

(defn- service-request
  [data]
  (with-meta data
    {:app.http/request (assoc (th/make-dummy-request)
                              ::session/service {:type :exporter
                                                 :job-id (uuid/next)
                                                 :profile-id (uuid/next)})}))

(t/deftest exporter-reads-page-without-profile-permissions
  (let [owner (th/create-profile* 1)
        team (th/create-team* 1 {:profile-id (:id owner)})
        project (th/create-project* 1 {:profile-id (:id owner) :team-id (:id team)})
        file (th/create-file* 1 {:profile-id (:id owner) :project-id (:id project)})
        out (th/command! (service-request {::th/type :get-page
                                           :file-id (:id file)
                                           :features cfeat/supported-features}))]
    (t/is (nil? (:error out)))
    (t/is (map? (get-in out [:result :objects])))))

(t/deftest exporter-reads-fonts-by-file
  (let [owner (th/create-profile* 1)
        team (th/create-team* 1 {:profile-id (:id owner)})
        project (th/create-project* 1 {:profile-id (:id owner) :team-id (:id team)})
        file (th/create-file* 1 {:profile-id (:id owner) :project-id (:id project)})
        out (th/command! (service-request {::th/type :get-font-variants :file-id (:id file)}))]
    (t/is (nil? (:error out)))
    (t/is (empty? (:result out)))))

(t/deftest exporter-cannot-read-fonts-by-mixed-scope
  (let [out (th/command! (service-request {::th/type :get-font-variants
                                           :file-id (uuid/next)
                                           :team-id (uuid/next)}))]
    (t/is (= :service-access-denied (-> out :error ex-data :code)))))
