;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.setup-templates-test
  (:require
   [app.setup :as-alias setup]
   [app.setup.templates :as tmpl]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.test :as t]
   [datoteka.fs :as fs]))

(def ^:private template-path
  (-> "backend_tests/test_files/template.penpot" io/resource fs/path))

(defn- get-builtin-cfg
  "The real builtin list, with a local file in place of the downloads."
  []
  {::setup/templates (->> (io/resource "app/onboarding.edn")
                          (slurp)
                          (edn/read-string)
                          (mapv #(assoc % :path template-path)))})

(t/deftest legacy-template-ids-resolve-to-their-replacement
  (let [cfg (get-builtin-cfg)]
    (doseq [id ["wireframing-kit" "whiteboarding-kit" "prototype-examples" "lucide-icons"]]
      (t/testing id
        (t/is (not-any? #(= id (:id %)) (::setup/templates cfg)))
        (with-open [stream (tmpl/get-template-stream cfg id)]
          (t/is (some? stream)))))))

(t/deftest unknown-template-id-returns-nil
  (t/is (nil? (tmpl/get-template-stream (get-builtin-cfg) "unknown"))))
