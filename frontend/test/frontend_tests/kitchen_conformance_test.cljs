;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.kitchen-conformance-test
  "The plugin API conformance check, on a demo experiment that passes it
  and on one without a contribution."
  (:require
   [cljs.test :as t :include-macros true]
   [frontend-tests.kitchen.conformance :as conformance]))

(def ^:private contributions
  [{:experiment :demo-notes
    :plugin {:context (fn [_] #js {:list (fn [] #js [])})
             :shape (fn [_ _ _ _] #js {:note nil})}}])

(def ^:private failures
  (atom []))

(defmethod t/report [::capture :pass] [_])

(defmethod t/report [::capture :fail] [{:keys [message]}]
  (swap! failures conj message))

(defmethod t/report [::capture :error] [{:keys [message]}]
  (swap! failures conj message))

(defn- run-check
  "Runs `check` with a reporter of its own, and returns the messages of
  the failures it reports."
  [check]
  (let [env (t/get-current-env)]
    (reset! failures [])
    (t/set-env! (assoc env :reporter ::capture))
    (try
      (check)
      (finally
        (t/set-env! env)))
    @failures))

(t/deftest a-demo-plugin-api-passes
  (t/is (= [] (run-check #(conformance/check-plugin-api contributions :demo-notes)))))

(t/deftest an-experiment-without-a-plugin-contribution-fails
  (t/is (= ["other has a plugin contribution"]
           (run-check #(conformance/check-plugin-api contributions :other)))))
