;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.features-test
  (:require
   [app.common.features :as cfeat]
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
