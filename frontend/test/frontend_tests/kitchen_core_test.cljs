;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.kitchen-core-test
  (:require
   [app.kitchen.core :as kitchen]
   [cljs.test :as t :include-macros true]))

(def ^:private installed
  [{:id :one-variant
    :variants [{:id :default}]}
   {:id :two-variants
    :variants [{:id :first} {:id :second}]}])

(t/deftest active-experiments-ignore-experiments-not-installed
  (t/is (= {:one-variant :default}
           (kitchen/get-active-experiments installed {:one-variant {}
                                                      :not-installed {}}))))

(t/deftest active-experiments-are-empty-without-user-experiments
  (t/is (= {} (kitchen/get-active-experiments installed nil))))

(t/deftest active-experiment-without-variant-gets-the-first-one
  (t/is (= {:two-variants :first}
           (kitchen/get-active-experiments installed {:two-variants {}}))))

(t/deftest active-experiment-keeps-a-known-variant
  (t/is (= {:two-variants :second}
           (kitchen/get-active-experiments installed {:two-variants {:variant :second}}))))

(t/deftest active-experiment-with-unknown-variant-gets-the-first-one
  (t/is (= {:two-variants :first}
           (kitchen/get-active-experiments installed {:two-variants {:variant :removed}}))))

(t/deftest active-experiments-follow-build-order
  (t/is (= [:one-variant :two-variants]
           (keys (kitchen/get-active-experiments installed {:two-variants {}
                                                            :one-variant {}})))))

(t/deftest enable-adds-the-experiment
  (t/is (= {:two-variants {}}
           (kitchen/enable nil :two-variants))))

(t/deftest enable-keeps-the-chosen-variant
  (t/is (= {:two-variants {:variant :second}}
           (kitchen/enable {:two-variants {:variant :second}} :two-variants))))

(t/deftest disable-removes-the-experiment
  (t/is (= {:one-variant {}}
           (kitchen/disable {:one-variant {} :two-variants {}} :two-variants))))

(t/deftest select-variant-turns-the-experiment-on
  (t/is (= {:two-variants {:variant :second}}
           (kitchen/select-variant nil :two-variants :second))))

(t/deftest default-variant-is-the-first-one
  (t/is (= :first
           (kitchen/get-default-variant (kitchen/get-experiment installed :two-variants)))))
