;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.changes-wasm-sync-test
  "A page that lost its root keeps an id-less stub `{:shapes [...]}` under
  `uuid/zero` (#13243). The renderer must get a rebuilt root instead: a
  nil id crashes it (#13529)."
  (:require
   [app.common.types.page :as ctp]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.render-wasm.api :as wasm.api]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(def ^:private page-id (uuid/custom 1 1))
(def ^:private stub-id (uuid/custom 1 2))
(def ^:private shape {:id (uuid/custom 1 3) :type :rect :parent-id uuid/zero})
(def ^:private objects {uuid/zero {:shapes [(:id shape)]} (:id shape) shape})

(t/deftest structural-sync-rebuilds-a-stub-root
  (let [file-id uuid/zero
        state   {:current-file-id file-id
                 :current-page-id page-id
                 :files {file-id {:data {:pages-index {page-id {:objects (assoc objects stub-id {})}}}}}}
        changes [{:type :mov-objects :page-id page-id :parent-id uuid/zero :shapes [(:id shape)]}
                 {:type :mov-objects :page-id page-id :parent-id stub-id :shapes []}
                 {:type :mov-objects :page-id page-id :parent-id uuid/zero :shapes [(:id shape)]}]
        synced  (atom nil)]
    (with-redefs [wasm.api/initialized?    (constantly true)
                  wasm.api/process-objects (fn [shapes _objects] (reset! synced shapes))
                  wasm.api/request-render  mock/noop]
      (ptk/effect (#'dch/sync-wasm-structural-changes
                   {:file-id file-id :page-id page-id :redo-changes changes})
                  state nil))
    (t/is (= [(ctp/make-root-shape objects)] @synced))))

(t/deftest page-load-rebuilds-a-stub-root
  (let [unlisted        {:id (uuid/custom 1 4) :type :rect :parent-id uuid/zero}
        objects         (assoc objects (:id unlisted) unlisted)
        [root & shapes] (#'wasm.api/shapes-in-tree-order objects)]
    (t/is (= uuid/zero (:id root)))
    (t/is (= [(:id unlisted) (:id shape)] (:shapes root)))
    (t/is (= [unlisted shape] shapes))))

(t/deftest page-load-without-root-keeps-the-children-of-a-stub
  (let [shape (assoc shape :parent-id stub-id)]
    (t/is (= [shape]
             (#'wasm.api/shapes-in-tree-order {stub-id     {:shapes [(:id shape)]}
                                               (:id shape) shape})))))
