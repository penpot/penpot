;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.page-painted-test
  "Unit tests for `emit-page-painted`: the signal vern reloads and page
  transitions use so deleted-font scans wait until shapes are in WASM."
  (:require
   [app.common.uuid :as uuid]
   [app.main.store :as st]
   [app.render-wasm.api :as wasm.api]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(t/deftest ^:async emit-page-painted-emits-typed-event-for-page-id
  (let [page-id (uuid/next)
        emitted (atom [])]
    (await
     (mock/with-mocks*
       {st/emit! (mock/stub (fn [& events]
                              (swap! emitted into events)
                              nil))}
       (wasm.api/emit-page-painted page-id)
       (t/is (= 1 (count @emitted)))
       (t/is (ptk/type? ::wasm.api/page-painted (first @emitted)))
       (t/is (= page-id @(first @emitted)))))))

(t/deftest ^:async emit-page-painted-uses-current-page-when-omitted
  (let [page-id (uuid/next)
        emitted (atom [])]
    (await
     (mock/with-mocks*
       {st/state (atom {:current-page-id page-id})
        st/emit! (mock/stub (fn [& events]
                              (swap! emitted into events)
                              nil))}
       (wasm.api/emit-page-painted)
       (t/is (= 1 (count @emitted)))
       (t/is (ptk/type? ::wasm.api/page-painted (first @emitted)))
       (t/is (= page-id @(first @emitted)))))))

(t/deftest ^:async emit-page-painted-noops-without-current-page
  (let [emitted (atom [])]
    (await
     (mock/with-mocks*
       {st/state (atom {})
        st/emit! (mock/stub (fn [& events]
                              (swap! emitted into events)
                              nil))}
       (wasm.api/emit-page-painted)
       (t/is (empty? @emitted))))))
