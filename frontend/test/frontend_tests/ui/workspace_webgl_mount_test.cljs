;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.workspace-webgl-mount-test
  (:require
   [app.common.uuid :as uuid]
   [app.main.ui.workspace :as workspace]
   [app.main.ui.workspace.viewport :as viewport]
   [app.main.ui.workspace.viewport-wasm :as viewport-wasm]
   [cljs.test :as t :include-macros true]))

(def ^:private file-a (uuid/next))
(def ^:private file-b (uuid/next))
(def ^:private page-a (uuid/next))
(def ^:private page-b (uuid/next))

(t/deftest content-mount-key-is-file-scoped-for-wasm
  (t/is (= (workspace/content-mount-key true file-a page-a)
           (workspace/content-mount-key true file-a page-b)))
  (t/is (not= (workspace/content-mount-key true file-a page-a)
              (workspace/content-mount-key true file-b page-a)))
  (t/is (not= (workspace/content-mount-key false file-a page-a)
              (workspace/content-mount-key false file-a page-b))))

(t/deftest viewport-mount-key-is-file-scoped-for-wasm
  (t/is (= (viewport/viewport-mount-key true file-a page-a 1)
           (viewport/viewport-mount-key true file-a page-b 1)))
  (t/is (not= (viewport/viewport-mount-key true file-a page-a 1)
              (viewport/viewport-mount-key true file-a page-a 2)))
  (t/is (not= (viewport/viewport-mount-key false file-a page-a 1)
              (viewport/viewport-mount-key false file-a page-b 1))))

(t/deftest canvas-mount-key-follows-file
  (t/is (= (viewport-wasm/canvas-mount-key file-a)
           (str "render-" file-a)))
  (t/is (not= (viewport-wasm/canvas-mount-key file-a)
              (viewport-wasm/canvas-mount-key file-b))))

(t/deftest shapes-reload-kind-classifies-page-switches
  (t/is (= :initial
           (viewport-wasm/shapes-reload-kind false page-a nil 1 nil)))
  (t/is (= :page
           (viewport-wasm/shapes-reload-kind true page-b page-a 1 1)))
  (t/is (= :vern
           (viewport-wasm/shapes-reload-kind true page-a page-a 2 1)))
  (t/is (nil? (viewport-wasm/shapes-reload-kind true page-a page-a 1 1))))
