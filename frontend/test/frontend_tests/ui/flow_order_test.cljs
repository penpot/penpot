;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.flow-order-test
  (:require
   ["react" :as react]
   ["react-dom/server" :as rds]
   [app.common.uuid :as uuid]
   [app.main.ui.components.dropdown :as dropdown]
   [app.main.ui.viewer.interactions :as viewer]
   [app.main.ui.workspace.sidebar.options.menus.interactions :as workspace]
   [cljs.test :as t :include-macros true]
   [rumext.v2 :as mf]))

(def ^:private first-id (uuid/custom 1 1))
(def ^:private second-id (uuid/custom 1 2))
(def ^:private board-id (uuid/custom 2 1))

(defn- get-flows
  []
  {second-id {:id second-id :name "Beta" :starting-frame board-id}
   first-id {:id first-id :name "Alpha" :starting-frame board-id}})

(defn- get-viewer-markup
  [flows]
  (with-redefs [dropdown/dropdown (fn [props] (.-children ^js props))]
    (rds/renderToStaticMarkup
     (mf/element viewer/flows-menu*
                 #js {:page {:flows flows :frames [{:id board-id}]} :index 0}))))

(defn- get-workspace-markup
  [flows]
  (with-redefs [workspace/flow-item* (fn [props]
                                       (react/createElement "span" nil (:name (.-flow ^js props))))]
    (rds/renderToStaticMarkup (mf/element workspace/page-flows* #js {:flows flows}))))

(t/deftest viewer-menu-renders-the-ordered-flows
  (let [markup (get-viewer-markup (get-flows))
        renamed (get-viewer-markup (assoc-in (get-flows) [second-id :name] "Aardvark"))]
    (t/is (= [">Alpha</span>" ">Beta</span>"]
             (mapv first (re-seq #">(Alpha|Beta)</span>" (subs markup (.indexOf markup "<ul"))))))
    (t/is (= [">Aardvark</span>" ">Alpha</span>"]
             (mapv first (re-seq #">(Aardvark|Alpha)</span>" (subs renamed (.indexOf renamed "<ul"))))))))

(t/deftest workspace-menu-renders-the-ordered-flows
  (let [markup (get-workspace-markup (get-flows))
        renamed (get-workspace-markup (assoc-in (get-flows) [second-id :name] "Aardvark"))]
    (t/is (= [">Alpha</span>" ">Beta</span>"]
             (mapv first (re-seq #">(Alpha|Beta)</span>" markup))))
    (t/is (= [">Aardvark</span>" ">Alpha</span>"]
             (mapv first (re-seq #">(Aardvark|Alpha)</span>" renamed))))))
