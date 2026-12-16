;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.kitchen-rpc-test
  "Kitchen in the RPC layer: the experiments' commands."
  (:require
   [app.common.kitchen.runtime :as ckr]
   [app.kitchen.rpc :as krpc]
   [app.util.services :as sv]
   [clojure.test :as t]))

;; Commands of an experiment `demo`, scanned from this namespace

(sv/defmethod ::demo-get-greeting
  {}
  [_cfg {:keys [name]}]
  (str "hello " name))

(sv/defmethod ::get-unprefixed
  {}
  [_cfg _params]
  :unprefixed)

(def ^:private commands
  [{:experiment :demo :namespace 'backend-tests.kitchen-rpc-test}])

(defn- process-method
  "Core's `process-method`, without its logging."
  [cfg wrap [f mdata]]
  [(keyword (::sv/name mdata)) [mdata (partial (wrap cfg f mdata) cfg)]])

(defn- wrap
  [_cfg f _mdata]
  f)

(defn- get-methods
  []
  (krpc/get-experiment-methods {} commands process-method wrap))

(defn- call
  [methods method-name params]
  (let [[_ f] (get methods method-name)]
    (f params)))

(t/deftest an-experiment-command-runs-while-its-experiment-is-active
  (binding [ckr/*active* {:demo :default}]
    (t/is (= "hello Ana" (call (get-methods) :demo-get-greeting {:name "Ana"})))))

(t/deftest an-experiment-command-fails-while-its-experiment-is-off
  (binding [ckr/*active* {:other :default}]
    (let [cause (try
                  (call (get-methods) :demo-get-greeting {:name "Ana"})
                  nil
                  (catch clojure.lang.ExceptionInfo cause
                    cause))]
      (t/is (= :restriction (:type (ex-data cause))))
      (t/is (= :experiment-not-active (:code (ex-data cause))))
      (t/is (= :demo (:experiment (ex-data cause)))))))

(t/deftest a-command-without-the-experiment-prefix-is-left-out
  (t/is (= #{:demo-get-greeting} (set (keys (get-methods))))))

(t/deftest core-commands-win-a-name-both-have
  (let [resolve (krpc/extend-resolve-methods
                 (fn [_cfg] {:demo-get-greeting [{} (constantly :core)]})
                 commands process-method wrap)
        [_ f]   (get (resolve {}) :demo-get-greeting)]
    (t/is (= :core (f {})))))
