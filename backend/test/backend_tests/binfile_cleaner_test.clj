;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.binfile-cleaner-test
  (:require
   [app.binfile.cleaner :as cleaner]
   [app.binfile.v3 :as v3]
   [app.common.json :as json]
   [app.common.schema :as sm]
   [app.common.types.shape :as cts]
   [clojure.data.json :as cjson]
   [clojure.test :as t]))

(defn- clean-v3
  [shape]
  (cleaner/clean-v3-shape-post-decode shape))

(t/deftest repairs-strokes-without-overwriting-explicit-caps
  (let [shape {:type :path
               :strokes [{:stroke-color "#000000" :stroke-cap-round true}
                         {:stroke-width 2 :stroke-cap-round true :stroke-cap-start :square}
                         {:stroke-width 3 :stroke-cap-round true :stroke-cap-end nil}
                         {:stroke-width 4}]}
        expected {:type :path
                  :strokes [{:stroke-color "#000000" :stroke-cap-start :round :stroke-cap-end :round}
                            {:stroke-width 2 :stroke-cap-start :square :stroke-cap-end :round}
                            {:stroke-width 3 :stroke-cap-start :round :stroke-cap-end nil}
                            {:stroke-width 4}]}
        cleaned (clean-v3 shape)]
    (t/is (= expected cleaned))
    (t/is (= cleaned (clean-v3 cleaned)))))

(t/deftest repairs-non-path-shapes-and-leaves-healthy-shapes-alone
  (t/is (= {:type :rect :strokes [{:stroke-width 1 :stroke-cap-start :round :stroke-cap-end :round}]}
           (clean-v3 {:type :rect :strokes [{:stroke-width 1 :stroke-cap-round true}]})))
  (t/is (= {:type :rect} (clean-v3 {:type :rect}))))

(t/deftest unknown-and-non-true-values-remain-invalid
  (let [strokes [{:stroke-width 1 :stroke-cap-round false}
                 {:stroke-width 1 :stroke-cap-round nil}
                 {:stroke-width 1 :stroke-cap-round "true"}
                 {:stroke-width 1 :stroke-cap-round true :unknown true}]
        cleaned (:strokes (clean-v3 {:strokes strokes}))]
    (t/is (= (take 3 strokes) (take 3 cleaned)))
    (t/is (= true (:unknown (last cleaned))))
    (t/is (not-any? (sm/validator cts/schema:stroke-attrs) cleaned))))

(t/deftest json-decoding-preserves-unknown-stroke-key
  (let [raw (cjson/read-str "{\"type\":\"rect\",\"strokes\":[{\"strokeWidth\":1,\"strokeCapRound\":true}]}"
                            :key-fn json/read-kebab-key)
        decoded (v3/decode-shape raw)]
    (t/is (= true (get-in decoded [:strokes 0 :stroke-cap-round])))
    (t/is (= :round (get-in (clean-v3 decoded) [:strokes 0 :stroke-cap-start])))))

(t/deftest file-gc-cleaner-does-not-repair-v3-strokes
  (let [shape {:strokes [{:stroke-width 1 :stroke-cap-round true}]}
        file {:data {:pages-index {:page {:objects {:shape shape}}}}}]
    (t/is (= shape (get-in (cleaner/clean-file file)
                           [:data :pages-index :page :objects :shape])))))
