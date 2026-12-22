;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.viewer-viewport-test
  "The wasm viewport of the viewer hands the renderer a key for the shapes
  it holds: a page whose objects change, as when the viewer lays out its
  texts after showing it, must get a new one, or the renderer draws the
  shapes it loaded before. The document comes from jsdom since the runner
  has no DOM."
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   [app.common.geom.point :as gpt]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.shapes :as cths]
   [app.main.render-viewer-wasm :as rwv]
   [app.main.ui.viewer.viewport-wasm :refer [viewport-wasm*]]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [rumext.v2 :as mf]))

(defn- next-immediate
  "Resolves after the tasks React's scheduler queued with `setImmediate`
  so far have run."
  []
  (js/Promise. (fn [resolve] (js/setImmediate resolve))))

(def ^:private size
  {:x 0 :y 0 :width 100 :height 100 :base-width 100 :base-height 100
   :vbox "0 0 100 100"})

(def ^:private offset (gpt/point 0 0))

(defn- props
  [page frame]
  #js {:page page
       :frame frame
       :base frame
       :offset offset
       :size size})

(defn- ^:async with-mounted-viewport
  "Mounts `viewport-wasm*` and calls `run` with a `render` function that
  renders it again with a page and a frame. Resolves once `run` settles and
  the root is unmounted."
  [run]
  (let [window    (.-window (JSDOM. "<!doctype html><div id=\"root\"></div>"))
        container (.getElementById (.-document window) "root")
        root      (rdc/createRoot container)
        previous  (.-window js/globalThis)
        render    (fn [page frame]
                    (rd/flushSync
                     #(.render root (mf/element viewport-wasm* (props page frame)))))]
    (set! (.-window js/globalThis) window)
    (try
      (try
        (await (run render))
        (finally
          (rd/flushSync #(.unmount root))))
      (await (next-immediate))
      (finally
        (set! (.-window js/globalThis) previous)
        (.close window)))))

(t/deftest ^:async a-page-whose-objects-change-gets-a-new-renderer-key
  (let [keys     (atom [])
        file     (-> (cthf/sample-file :file)
                     (ctho/add-frame :frame :width 82 :height 43))
        ;; The frame reflowed: the same page, with other objects
        file'    (cths/update-shape file :frame :width 96)
        before   (atom nil)]
    (await
     (mock/with-mocks*
       {rwv/use-viewer-wasm-viewport!
        (fn [page-key & _]
          (swap! keys conj page-key))}
       (await (with-mounted-viewport
                (fn [render]
                  (render (cthf/current-page file) (cths/get-shape file :frame))
                  (render (cthf/current-page file) (cths/get-shape file :frame))
                  (reset! before @keys)
                  (render (cthf/current-page file') (cths/get-shape file' :frame))
                  (js/Promise.resolve nil))))))
    (let [old-keys @before
          new-key  (last @keys)]
      (t/is (seq old-keys))
      (t/is (every? #(identical? (first old-keys) %) old-keys) "the same objects keep the key")
      (t/is (> (count @keys) (count old-keys)) "the reflowed page renders")
      (t/is (not (identical? (first old-keys) new-key)) "other objects of the page get a new key"))))
