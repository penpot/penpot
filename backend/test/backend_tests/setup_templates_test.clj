;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.setup-templates-test
  (:require
   [app.setup :as-alias setup]
   [app.setup.templates :as tmpl]
   [clojure.test :as t]
   [mockery.core :refer [with-mocks]]))

(t/deftest get-template-stream-closes-body-on-unexpected-status
  (let [closed?     (atom false)
        body        (proxy [java.io.ByteArrayInputStream] [(byte-array 0)]
                      (close []
                        (reset! closed? true)))
        template-id "remote-template-test-missing"
        cfg         {::setup/templates
                     [{:id template-id
                       :name "Remote template"
                       :file-uri "https://example.com/template.penpot"}]}]
    (with-mocks [http-mock {:target 'app.http.client/req-with-redirects
                            :return {:status 404 :headers {} :body body}}]
      (let [error (try
                    (tmpl/get-template-stream cfg template-id)
                    nil
                    (catch Exception cause
                      cause))]
        (t/is (= 1 (:call-count @http-mock)))
        (t/is (= :unexpected-status-code (:code (ex-data error))))
        (t/is (true? @closed?))))))
