;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.rust-test
  (:require
   [clojure.test :as t]
   [kitchen.rust :as rust]))

(t/deftest a-shape-type-variant-names-its-experiment-and-type
  (t/is (= "ExpStarStar" (rust/get-variant-name "exp.star/star")))
  (t/is (= "ExpRoundShapesRoundedStar" (rust/get-variant-name "exp.round-shapes/rounded-star"))))

(t/deftest a-variant-key-in-javascript-is-kebab-case
  (t/is (= "exp-star-star" (rust/get-shared-key "ExpStarStar")))
  (t/is (= "exp-star2-star" (rust/get-shared-key "ExpStar2Star"))))

(def ^:private shared
  (str "export const RawBlurType = {\n  \"layer-blur\": 0,\n};\n\n"
       "export const RawShapeType = {\n  \"frame\": 0,\n  \"svg-raw\": 7,\n};\n\n"
       "export const RawStrokeStyle = {\n  \"solid\": 0,\n};\n"))

(t/deftest shared-values-join-the-raw-shape-type
  (t/is (= (str "export const RawBlurType = {\n  \"layer-blur\": 0,\n};\n\n"
                "export const RawShapeType = {\n  \"frame\": 0,\n  \"svg-raw\": 7,\n"
                "  \"exp-star-star\": 8,\n  \"exp-dot-dot\": 9,\n};\n\n"
                "export const RawStrokeStyle = {\n  \"solid\": 0,\n};\n")
           (rust/add-shared-values shared {"exp-dot-dot" 9 "exp-star-star" 8}))))

(t/deftest shared-values-need-the-raw-shape-type
  (t/is (thrown? clojure.lang.ExceptionInfo
                 (rust/add-shared-values "export const Other = {\n};\n" {"exp-star-star" 8}))))
