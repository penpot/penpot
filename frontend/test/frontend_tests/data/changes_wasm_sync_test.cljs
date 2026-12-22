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
   [app.common.geom.rect :as grc]
   [app.common.types.page :as ctp]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.workspace.tokens.lookup :as lookup]
   [app.main.worker :as mw]
   [app.render-wasm.api :as wasm.api]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.persistence :as thp]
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

(t/deftest ^:async a-resolved-shape-deletion-resyncs-the-renderer-and-worker-after-installation
  (let [file-id  (uuid/next)
        shape-id (uuid/next)
        data     (thp/file-data page-id shape-id "Removed")
        store    (ptk/store {:state {:current-file-id file-id :current-page-id page-id
                                     :workspace-load-id (uuid/next)
                                     :features #{"render-wasm/v1"}
                                     :workspace-local {:zoom 1 :vbox (grc/make-rect 0 0 200 200)}
                                     :files {file-id {:id file-id :vern 0 :data data}}}
                             :on-error #(t/is false (str %))})
        rendered (atom [])
        worker   (atom [])
        changes  [{:type :patch-entry :op :modify :page-id page-id :id uuid/zero :set {:shapes []}}
                  {:type :patch-entry :op :delete :page-id page-id :id shape-id}]]
    (await
     (mock/with-mocks*
       {wasm.api/initialized? (constantly true)
        wasm.api/initialize-viewport (fn [objects _zoom _vbox & _options] (swap! rendered conj objects))
        mw/ask! (mock/stub (fn [message] (swap! worker conj message) (rx/empty)))}
       (ptk/emit! store (dch/rebase-commits file-id {:remote-steps [changes] :separate-steps true}))
       (await (async/wait-for #(and (seq @rendered) (seq @worker)) "the accepted page reaches both consumers"))
       (let [page (get-in @store [:files file-id :data :pages-index page-id])]
         (t/is (= #{uuid/zero} (set (keys (:objects page)))))
         (t/is (= [] (get-in page [:objects uuid/zero :shapes])))
         (t/is (= [(:objects page)] @rendered))
         (t/is (= [{:cmd :index/resync :page-id page-id :page page}] @worker))
         (t/is (nil? (:workspace-undo @store))))))))

(t/deftest ^:async a-resolved-token-assignment-does-not-request-an-index-rebuild
  (let [file-id  (uuid/next)
        shape-id (uuid/next)
        data     (thp/file-data page-id shape-id "Token target" :applied-tokens {:fill "Old"})
        _        (lookup/token-shape-ids (get-in data [:pages-index page-id :objects]))
        store    (ptk/store {:state {:current-file-id file-id :current-page-id page-id
                                     :files {file-id {:id file-id :vern 0 :data data}}}
                             :on-error #(t/is false (str %))})
        worker   (atom [])
        changes  [{:type :patch-entry :op :modify :page-id page-id :id shape-id :tokens {:set {:fill "Brand"}}}]]
    (await
     (mock/with-mocks*
       {mw/ask! (mock/stub (fn [message] (swap! worker conj message) (rx/empty)))}
       (ptk/emit! store (dch/rebase-commits file-id {:remote-steps [changes] :separate-steps true}))
       (await (async/wait-for #(seq @worker) "the accepted effect reaches the worker"))
       (t/is (= {:fill "Brand"} (thp/shape-attr store file-id page-id shape-id :applied-tokens)))
       (let [objects (get-in @store [:files file-id :data :pages-index page-id :objects])]
         (t/is (= #{shape-id} (lookup/shapes-using objects ["Brand"])))
         (t/is (empty? (lookup/shapes-using objects ["Old"]))))
       (t/is (= [{:cmd :index/update :page-id page-id :changes changes}] @worker))))))
