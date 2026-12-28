;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.page-export-ready-test
  "Export readiness follows the WASM page load, and a reload announces it
  again once the renderer is usable."
  (:require
   [app.common.render-wasm.serialize-shape :as serialize-shape]
   [app.common.render-wasm.wasm :as wasm]
   [app.common.test-helpers.files :as cthf]
   [app.main.store :as st]
   [app.plugins.utils :as u]
   [app.render-wasm.api :as wasm.api]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as thasync]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.state :as ths]
   [potok.v2.core :as ptk]))

(defn- fake-module
  []
  #js {"_set_canvas_background" (fn [])
       "_set_view"              (fn [])
       "_init_shapes_pool"      (fn [])
       "_set_view_end"          (fn [])
       "_begin_loading"         (fn [])
       "_end_loading"           (fn [])
       "_read_error_code"       (fn [] 0)
       "_render"                (fn [] 0)})

(defn- install-live-module
  []
  (set! wasm/internal-module (fake-module))
  (set! wasm/context-initialized? true)
  (reset! wasm/context-lost? false)
  (reset! wasm/reloading? false))

(defn- page-objects
  [file]
  (:objects (cthf/current-page file)))

(t/use-fixtures :each
  {:before (fn []
             (install-live-module)
             (wasm.api/reset-page-export-ready))
   :after  (fn []
             (wasm.api/reset-page-export-ready)
             (reset! wasm/reloading? false)
             (set! wasm/context-initialized? false))})

(defn- setup-store
  []
  (let [file  (cthf/sample-file :file1 :page-label :page1)
        store (ths/setup-store file)]
    (set! st/state store)
    (set! st/stream (ptk/input-stream store))
    {:file file
     :store store
     :page-id (cthf/current-page-id file)}))

(t/deftest ^:async wait-resolves-after-reload-announces-readiness
  (let [{:keys [page-id]} (setup-store)
        resolved? (atom false)]
    (reset! wasm/reloading? true)
    (wasm.api/mark-page-export-ready page-id)
    (t/is (false? (wasm.api/page-export-ready? page-id)))
    (-> (u/wait-page-export-ready page-id)
        (.then (fn [_] (reset! resolved? true))))
    (await (thasync/settle))
    (t/is (false? @resolved?))
    (reset! wasm/reloading? false)
    (await (thasync/settle))
    (t/is (false? @resolved?)
          "clearing reload alone does not replay the dropped ready event")
    (wasm.api/announce-page-export-ready)
    (await (thasync/wait-for #(true? @resolved?) "export wait after reload"))
    (t/is (true? @resolved?))))

(t/deftest failed-reload-does-not-announce-readiness
  (let [{:keys [page-id]} (setup-store)]
    (wasm.api/mark-page-export-ready page-id)
    (t/is (true? (wasm.api/page-export-ready? page-id)))
    (wasm.api/reset-page-export-ready)
    (wasm.api/announce-page-export-ready)
    (t/is (false? (wasm.api/page-export-ready? page-id)))))

(t/deftest ^:async wait-resolves-when-page-is-already-ready
  (let [{:keys [page-id]} (setup-store)
        resolved? (atom false)]
    (wasm.api/mark-page-export-ready page-id)
    (t/is (true? (wasm.api/page-export-ready? page-id)))
    (-> (u/wait-page-export-ready page-id)
        (.then (fn [_] (reset! resolved? true))))
    (await (thasync/wait-for #(true? @resolved?) "export wait on a ready page"))
    (t/is (true? @resolved?))))

(t/deftest ^:async sync-load-marks-page-ready-after-resources
  (let [{:keys [file page-id]} (setup-store)
        held (atom nil)]
    (await
     (mock/with-mocks*
       {serialize-shape/serialize-shapes-batch
        (fn [shapes _opts] (vec shapes))
        wasm.api/process-pending
        (fn [_shapes _thumbnails _full _fonts on-complete]
          (reset! held on-complete))
        wasm.api/request-render
        (fn [_requester] nil)}
       (wasm.api/initialize-viewport (page-objects file) 1 {:x 0 :y 0}
                                     :page-id page-id)
       (t/is (fn? @held))
       (t/is (false? (wasm.api/page-export-ready? page-id)))
       (@held)
       (t/is (true? (wasm.api/page-export-ready? page-id)))))))

(t/deftest ^:async stale-load-does-not-mark-page-ready
  (let [{:keys [file page-id]} (setup-store)
        held (atom nil)]
    (await
     (mock/with-mocks*
       {serialize-shape/serialize-shapes-batch
        (fn [shapes _opts] (vec shapes))
        wasm.api/process-pending
        (fn [_shapes _thumbnails _full _fonts on-complete]
          (reset! held on-complete))
        wasm.api/request-render
        (fn [_requester] nil)}
       (wasm.api/initialize-viewport (page-objects file) 1 {:x 0 :y 0}
                                     :page-id page-id)
       (t/is (fn? @held))
       (wasm.api/clear-canvas)
       (install-live-module)
       (@held)
       (t/is (false? (wasm.api/page-export-ready? page-id)))))))

(t/deftest ^:async load-without-page-id-does-not-mark-ready
  (let [{:keys [file page-id]} (setup-store)]
    (await
     (mock/with-mocks*
       {serialize-shape/serialize-shapes-batch
        (fn [shapes _opts] (vec shapes))
        wasm.api/request-render
        (fn [_requester] nil)}
       (wasm.api/initialize-viewport (page-objects file) 1 {:x 0 :y 0})
       (await (thasync/settle))
       (t/is (false? (wasm.api/page-export-ready? page-id)))))))
