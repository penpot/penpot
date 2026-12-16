;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.json-test
  (:require
   [app.common.json :as json]
   [clojure.test :as t]))

(defn- roundtrip
  [data]
  (-> data
      (json/encode :key-fn json/write-camel-key)
      (json/decode :key-fn json/read-kebab-key)))

(t/deftest core-keys-turn-camel-and-back
  (t/is (= "{\"fillColor\":\"rect\"}"
           (json/encode {:fill-color :rect} :key-fn json/write-camel-key)))
  (t/is (= {:fill-color "rect"} (roundtrip {:fill-color :rect}))))

(t/deftest experiment-keys-keep-their-namespace
  (t/is (= {"exp.star/inner-ratio" 0.5}
           (-> (json/encode {:exp.star/inner-ratio 0.5} :key-fn json/write-camel-key)
               (json/decode :key-fn identity))))
  (t/is (= {:exp.star/inner-ratio 0.5 :points 3}
           (roundtrip {:exp.star/inner-ratio 0.5 :points 3}))))

(t/deftest experiment-values-keep-their-namespace
  (t/is (= {:type "exp.star/star" :types ["exp.star/star" "rect"]}
           (roundtrip {:type :exp.star/star :types [:exp.star/star :rect]}))))

(t/deftest other-keys-with-a-slash-stay-strings
  (t/is (= {"colors/primary" 1}
           (json/decode "{\"colors/primary\":1}" :key-fn json/read-kebab-key))))

(t/deftest other-qualified-keywords-lose-their-namespace
  (t/is (= "{\"name\":\"name\"}"
           (json/encode {:ns/name :ns/name} :key-fn json/write-camel-key))))
