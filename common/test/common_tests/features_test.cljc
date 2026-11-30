;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.features-test
  (:require
   [app.common.features :as cfeat]
   [app.common.schema :as sm]
   [app.common.types.file :as ctf]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

;; A newer version enables "token-values/v1" by default and adds it to
;; the files it opens and to their team. Both versions can share a
;; database, so this one must open those files and the other files of
;; that team, without enabling the feature itself.

(def ^:private team-features
  (conj cfeat/default-features "token-values/v1"))

(t/deftest token-values-feature-is-known
  (t/is (contains? cfeat/supported-features "token-values/v1"))
  (t/is (not (contains? cfeat/default-features "token-values/v1"))))

(t/deftest file-without-token-values-opens-in-a-team-with-it
  (let [enabled (cfeat/get-team-enabled-features #{} {:features team-features})]
    (t/is (= enabled
             (cfeat/check-file-features! enabled cfeat/default-features)))))

(t/deftest file-with-token-values-opens-in-a-team-with-it
  (let [enabled (cfeat/get-team-enabled-features #{} {:features team-features})]
    (t/is (= enabled
             (cfeat/check-file-features! enabled team-features)))))

;; The same newer version saves the resolved token values on the shapes
;; (`:token-values`) and in the file data (`:tokens-resolved`). They are
;; declared here so this version validates and keeps them.

(def ^:private shape
  (cts/setup-shape {:type :rect :name "Rect" :x 0 :y 0 :width 10 :height 10}))

(t/deftest shape-accepts-token-values
  (t/is (cts/valid-shape? (assoc shape :token-values {:fill "#ff0000" :r1 4})))
  (t/is (not (cts/valid-shape? (assoc shape :token-values "#ff0000")))))

(t/deftest file-data-accepts-tokens-resolved
  (let [data (ctf/make-file-data (uuid/next))]
    (t/is (sm/validate ctf/schema:data
                       (assoc data :tokens-resolved {"color.primary" "#ff0000"})))
    (t/is (not (sm/validate ctf/schema:data
                            (assoc data :tokens-resolved "#ff0000"))))))
