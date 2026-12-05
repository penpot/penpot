;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.initialize-viewport-test
  "Cold initialize-viewport uploads into a per-page WASM pool."
  (:require
   [app.common.render-wasm.wasm :as wasm]
   [app.common.uuid :as uuid]
   [app.render-wasm.api :as api]
   [cljs.test :as t :include-macros true]))

(defn- recording-module
  [calls]
  (letfn [(record [name]
            (fn [& _]
              (swap! calls conj name)
              nil))]
    #js {"_set_active_page" (record :set-active-page)
         "_set_canvas_background" (record :set-canvas-background)
         "_set_view" (record :set-view)
         "_init_shapes_pool" (record :init-shapes-pool)
         "_clear_page_pools" (record :clear-page-pools)}))

(t/deftest initialize-viewport-uploads-into-page-pool
  (let [calls (atom [])
        page-id (random-uuid)
        root uuid/zero
        objects {root {:id root :type :frame :shapes []}}]
    (with-redefs [wasm/live? (constantly true)
                  wasm/internal-module (recording-module calls)
                  api/stop-progressive-render! (fn []
                                                 (swap! calls conj :stop-progressive)
                                                 nil)
                  api/set-objects (fn
                                    ([_]
                                     (swap! calls conj :set-objects)
                                     nil)
                                    ([_ _]
                                     (swap! calls conj :set-objects)
                                     nil)
                                    ([_ _ _]
                                     (swap! calls conj :set-objects)
                                     nil)
                                    ([_ _ _ _]
                                     (swap! calls conj :set-objects)
                                     nil)
                                    ([_ _ _ _ _]
                                     (swap! calls conj :set-objects)
                                     nil)
                                    ([_ _ _ _ _ _]
                                     (swap! calls conj :set-objects)
                                     nil))]
      (#'api/clear-page-registry)
      (api/initialize-viewport objects 1 {:x 0 :y 0 :width 100 :height 100}
                               :background "#FFFFFF"
                               :page-id page-id
                               :force-reset? true))
    (t/is (= [:stop-progressive
              :set-canvas-background
              :set-view
              :clear-page-pools
              :set-active-page
              :init-shapes-pool
              :set-objects]
             @calls))))
