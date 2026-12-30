;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.features-test
  (:require
   [app.common.features :as cfeat]
   [app.common.types.shape :as cts]
   [clojure.test :as t]))

;; A newer version, behind a flag, enables "token-values/v1" and adds it
;; to the files it opens and to their team. Both versions can share a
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

;; Files stored while the component overrides had features of their own.

(def ^:private features-with-removed-ones
  (conj cfeat/default-features "components/swap-group" "components/text-overrides"))

(t/deftest removed-features-are-dropped-from-a-file
  (t/is (= cfeat/default-features
           (cfeat/migrate-legacy-features features-with-removed-ones))))

(t/deftest file-with-removed-features-opens
  (let [enabled (cfeat/get-team-enabled-features #{} {:features cfeat/default-features})]
    (t/is (= enabled
             (cfeat/check-file-features! enabled features-with-removed-ones)))))

;; The same newer version saves the resolved token values on the shapes
;; (`:token-values`). They are declared here so this version validates
;; and keeps them.

(def ^:private shape
  (cts/setup-shape {:type :rect :name "Rect" :x 0 :y 0 :width 10 :height 10}))

(t/deftest shape-accepts-token-values
  (t/is (cts/valid-shape? (assoc shape :token-values {:fill "#ff0000" :r1 4})))
  (t/is (not (cts/valid-shape? (assoc shape :token-values "#ff0000")))))

(defn- incompatibility
  "The code of the error raised when moving files between two teams
  with the given features, or nil when they are compatible."
  [source-features destination-features]
  (try
    (cfeat/check-teams-compatibility! {:features source-features}
                                      {:features destination-features})
    nil
    (catch #?(:clj Exception :cljs :default) cause
      (:code (ex-data cause)))))

(t/deftest teams-with-the-same-features-are-compatible
  (t/is (nil? (incompatibility cfeat/default-features cfeat/default-features))))

(t/deftest a-feature-only-one-team-has-makes-them-incompatible
  (let [features (conj cfeat/default-features "test/unknown")]
    (t/is (= :team-feature-mismatch (incompatibility features cfeat/default-features)))
    (t/is (= :team-feature-mismatch (incompatibility cfeat/default-features features)))))

(t/deftest ephimeral-features-left-on-a-team-are-ignored
  (let [features (conj cfeat/default-features "ephimeral/migration")]
    (t/is (nil? (incompatibility features cfeat/default-features)))
    (t/is (nil? (incompatibility cfeat/default-features features)))))
