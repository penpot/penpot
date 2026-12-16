;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.util-modules-test
  (:require
   [app.config :as cf]
   [app.util.modules :as mod]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [promesa.core :as p]
   [shadow.esm :as esm]))

(def ^:private chrome-message
  "Failed to fetch dynamically imported module: http://localhost/js/main-auth.js")

(def ^:private firefox-message
  "error loading dynamically imported module: http://localhost/js/main-auth.js")

(def ^:private safari-message
  "Importing a module script failed.")

(defn- fetch-error
  []
  (js/TypeError. chrome-message))

(defn- fake-import
  "Returns an import fn that fails with the next error of `errors` per
  attempt and resolves with `:accessor` once they run out. Records each
  attempt number in `calls`."
  [calls errors]
  (let [errors (atom errors)]
    (fn [n]
      (swap! calls conj n)
      (if-let [error (first @errors)]
        (do (swap! errors rest)
            (p/rejected error))
        (p/resolved :accessor)))))

(defn- run-retry
  "Runs the private retry loop and returns a promise of `[:ok value]` or
  `[:error cause]`. The var call lives in a plain fn because inside an
  `^:async` fn it would be awaited."
  [import-fn delays]
  (-> (#'mod/load-with-retry import-fn delays "main-auth")
      (p/then (fn [value] [:ok value]))
      (p/catch (fn [cause] [:error cause]))))

(defn- run-load
  "Runs `mod/load-by-name` and returns a promise of `[:ok value]` or
  `[:error cause]`."
  [the-name]
  (-> (mod/load-by-name the-name)
      (p/then (fn [value] [:ok value]))
      (p/catch (fn [cause] [:error cause]))))

(t/deftest module-fetch-error-matches-chrome-message
  (t/is (true? (mod/module-fetch-error? (js/TypeError. chrome-message)))))

(t/deftest module-fetch-error-matches-firefox-message
  (t/is (true? (mod/module-fetch-error? (js/TypeError. firefox-message)))))

(t/deftest module-fetch-error-matches-safari-message
  (t/is (true? (mod/module-fetch-error? (js/TypeError. safari-message)))))

(t/deftest module-fetch-error-rejects-other-type-errors
  (t/is (false? (mod/module-fetch-error? (js/TypeError. "x is not a function")))))

(t/deftest module-fetch-error-rejects-other-error-classes
  (t/is (false? (mod/module-fetch-error? (js/Error. chrome-message))))
  (t/is (false? (mod/module-fetch-error? (js/SyntaxError. chrome-message))))
  (t/is (false? (mod/module-fetch-error? nil))))

(t/deftest ^:async fetch-failure-then-success-resolves-after-one-retry
  (let [calls  (atom [])
        result (await (run-retry (fake-import calls [(fetch-error)]) [0 0]))]
    (t/is (= [:ok :accessor] result))
    (t/is (= [0 1] @calls))))

(t/deftest ^:async repeated-fetch-failures-reject-with-module-load-error
  (let [calls   (atom [])
        cause   (fetch-error)
        result  (await (run-retry (fake-import calls [cause cause cause]) [0 0]))
        [kind error] result]
    (t/is (= :error kind))
    (t/is (= [0 1 2] @calls))
    (t/is (= :module-load (:type (ex-data error))))
    (t/is (= "js/main-auth.js" (:uri (ex-data error))))
    (t/is (identical? cause (ex-cause error)))))

(t/deftest ^:async non-fetch-error-rejects-unchanged-without-retry
  (let [calls  (atom [])
        cause  (js/SyntaxError. "unexpected token")
        result (await (run-retry (fake-import calls [cause]) [0 0]))]
    (t/is (= [:error cause] result))
    (t/is (= [0] @calls))))

(t/deftest ^:async retry-imports-the-module-under-a-versioned-retry-url
  (let [loadable-name "test.ns/page*"
        accessor      (fn [] :page)
        urls          (atom [])]
    (unchecked-set esm/loadables loadable-name #js {"module" "main-test" "get" accessor})
    (try
      (let [result (await (mock/with-mocks*
                            {esm/load-by-name (fn [_] (p/rejected (fetch-error)))
                             esm/dynamic-import (fn [url]
                                                  (swap! urls conj url)
                                                  (p/resolved nil))
                             cf/version-tag "v-test"}
                            (run-load loadable-name)))]
        (t/is (= ["./main-test.js?version=v-test&retry=1"] @urls))
        (t/is (= [:ok accessor] result)))
      (finally
        (js-delete esm/loadables loadable-name)))))
