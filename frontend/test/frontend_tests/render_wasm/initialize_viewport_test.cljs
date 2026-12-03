;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.initialize-viewport-test
  "Page switches keep WebGL; initialize-viewport must still drop the previous
   page's GPU resources before reloading shapes."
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
    #js {"_reset_page_resources" (record :reset-page-resources)
         "_set_canvas_background" (record :set-canvas-background)
         "_set_view" (record :set-view)
         "_init_shapes_pool" (record :init-shapes-pool)}))

(t/deftest initialize-viewport-resets-page-resources-before-shapes
  (let [calls (atom [])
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
                                     nil))]
      (api/initialize-viewport objects 1 {:x 0 :y 0 :width 100 :height 100}
                               :background "#FFFFFF"))
    (t/is (= [:reset-page-resources
              :stop-progressive
              :set-canvas-background
              :set-view
              :init-shapes-pool
              :set-objects]
             @calls))))
