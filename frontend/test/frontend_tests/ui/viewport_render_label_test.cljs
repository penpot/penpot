;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.viewport-render-label-test
  (:require
   ["react-dom/server" :as rds]
   [app.main.features :as features]
   [app.main.ui.workspace.viewport :as viewport]
   [app.main.ui.workspace.viewport-wasm :as viewport.wasm]
   [app.util.i18n :as i18n]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [frontend-tests.helpers.mock :as mock]
   [rumext.v2 :as mf]))

(defn- render-viewport
  [render-wasm? layout]
  (with-redefs [features/use-feature        (fn [_] render-wasm?)
                viewport/viewport-classic*  (fn [_] nil)
                viewport.wasm/viewport*     (fn [_] nil)
                i18n/tr                     (mock/stub (fn [key] key))]
    (rds/renderToStaticMarkup
     (mf/element viewport/viewport* #js {:file {} :page {} :layout layout}))))

(t/deftest the-svg-renderer-shows-the-deprecation-label
  (t/is (str/includes? (render-viewport false #{})
                       "workspace.viewport.deprecated-render")))

(t/deftest the-webgl-renderer-shows-no-label
  (t/is (= "" (render-viewport true #{}))))

(t/deftest hiding-the-ui-hides-the-deprecation-label
  (t/is (= "" (render-viewport false #{:hide-ui}))))
