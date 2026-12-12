;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.paste-without-formatting-menu-test
  (:require
   ["react-dom/server" :as rds]
   [app.main.features :as features]
   [app.main.refs :as refs]
   [app.main.ui.workspace.context-menu :as ctx-menu]
   [app.util.i18n :as i18n]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [frontend-tests.helpers.mock :as mock]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(defn- render-menu
  "Markup of the context `menu` with the `enabled` features."
  ([enabled] (render-menu @#'ctx-menu/text-context-menu* #js {:mdata {:kind :text}} enabled))
  ([menu props enabled]
   (with-redefs [features/use-feature            (fn [feature] (contains? enabled feature))
                 refs/custom-shortcuts           (l/atom {})
                 refs/workspace-focus-selected   (l/atom #{})
                 i18n/tr                         (mock/stub (fn [key] key))]
     (rds/renderToStaticMarkup (mf/element menu props)))))

(defn- render-canvas-menu
  [enabled]
  (render-menu ctx-menu/viewport-context-menu* #js {} enabled))

(t/deftest text-menu-offers-paste-and-without-formatting-with-the-v3-editor
  (let [markup (render-menu #{"text-editor-wasm/v1"})]
    (t/is (str/includes? markup "workspace.shape.menu.paste"))
    (t/is (str/includes? markup "workspace.shape.menu.paste-without-formatting"))))

(t/deftest text-menu-hides-paste-and-without-formatting-without-the-v3-editor
  (let [markup (render-menu #{})]
    (t/is (str/includes? markup "workspace.shape.menu.paste"))
    (t/is (not (str/includes? markup "workspace.shape.menu.paste-without-formatting")))))

(t/deftest canvas-menu-offers-paste-and-without-formatting-with-the-v3-editor
  (t/is (str/includes? (render-canvas-menu #{"text-editor-wasm/v1"})
                       "workspace.shape.menu.paste-without-formatting")))

(t/deftest canvas-menu-hides-paste-and-without-formatting-without-the-v3-editor
  (t/is (not (str/includes? (render-canvas-menu #{})
                            "workspace.shape.menu.paste-without-formatting"))))
