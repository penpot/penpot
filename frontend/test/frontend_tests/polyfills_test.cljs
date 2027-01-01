;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.polyfills-test
  (:require
   ["node:fs" :as fs]
   ["node:vm" :as vm]
   [cljs.test :as t]))

(defn- run-temporal-polyfill
  "The type of `Temporal` in a new JS context, which has its own
  `Object.prototype`, after running `setup` and the polyfill there."
  [globals setup]
  (let [context (vm/createContext globals)]
    (vm/runInContext setup context)
    (vm/runInContext (fs/readFileSync "resources/polyfills/temporal.js" "utf8") context)
    (vm/runInContext "typeof Temporal" context)))

(t/deftest removes-a-temporal-of-another-context
  (t/is (= "undefined" (run-temporal-polyfill #js {:Temporal #js {}} ""))))

(t/deftest keeps-the-temporal-of-the-page
  (t/is (= "object" (run-temporal-polyfill #js {} "globalThis.Temporal = {};"))))

(t/deftest accepts-a-browser-without-temporal
  (t/is (= "undefined" (run-temporal-polyfill #js {} "delete globalThis.Temporal;"))))

(t/deftest keeps-a-foreign-temporal-that-cannot-be-removed
  (t/is (= "object"
           (run-temporal-polyfill
            #js {:foreign #js {}}
            "Object.defineProperty(globalThis, 'Temporal', {value: foreign, configurable: false});"))))
