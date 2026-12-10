;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.changes-wasm-sync-test
  "A page can hold an id-less stub `{:shapes [...]}` (#13243). The renderer
  must never receive it: writing its nil id crashes (#13529)."
  (:require
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.render-wasm.api :as wasm.api]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(def ^:private page-id (uuid/custom 1 1))
(def ^:private stub-id (uuid/custom 1 2))
(def ^:private shape {:id (uuid/custom 1 3) :type :rect :parent-id stub-id})

(t/deftest structural-sync-skips-a-stub-parent
  (let [objects {stub-id {:shapes [(:id shape)]} (:id shape) shape}
        state   {:current-file-id uuid/zero
                 :current-page-id page-id
                 :files {uuid/zero {:data {:pages-index {page-id {:objects objects}}}}}}
        change  {:type :mov-objects :parent-id stub-id :shapes [(:id shape)]}
        synced  (atom nil)]
    (with-redefs [wasm.api/initialized?    (constantly true)
                  wasm.api/process-objects #(reset! synced %)
                  wasm.api/request-render  mock/noop]
      (ptk/effect (#'dch/sync-wasm-structural-changes {:redo-changes [change]}) state nil))
    (t/is (= [] @synced))))

(t/deftest page-load-skips-a-stub-root
  (let [shape (assoc shape :parent-id uuid/zero)]
    (t/is (= [shape]
             (#'wasm.api/shapes-in-tree-order {uuid/zero  {:shapes [(:id shape)]}
                                               (:id shape) shape})))))
