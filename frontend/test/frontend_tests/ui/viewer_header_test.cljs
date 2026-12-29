;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.viewer-header-test
  (:require
   ["react-dom/server" :as rds]
   [app.main.refs :as refs]
   [app.main.ui.hooks :as hooks]
   [app.main.ui.viewer.header :as header]
   [app.util.i18n :as i18n]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [frontend-tests.helpers.mock :as mock]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(defn- render-header-options
  [permissions]
  (with-redefs [refs/export (l/atom nil)
                refs/profile (l/atom nil)
                header/fullscreen-ref (l/atom false)
                i18n/tr (mock/stub (fn [key] key))
                hooks/use-portal-container (mock/stub (fn [_] nil))]
    (rds/renderToStaticMarkup
     (mf/element header/header-options
                 #js {:section :design
                      :zoom 1
                      :page {}
                      :file {:data {:pages []}}
                      :permissions permissions}))))

(t/deftest read-only-member-does-not-see-share-button
  (let [permissions {:type :membership
                     :in-team true
                     :can-edit false
                     :is-admin false
                     :can-read true
                     :is-logged true}
        markup      (render-header-options permissions)]
    (t/is (not (str/includes? markup "labels.share")))))

(t/deftest editor-sees-share-button
  (let [permissions {:type :membership
                     :in-team true
                     :can-edit true
                     :is-admin false
                     :can-read true
                     :is-logged true}
        markup      (render-header-options permissions)]
    (t/is (str/includes? markup "labels.share"))))

(t/deftest admin-sees-share-button
  (let [permissions {:type :membership
                     :in-team true
                     :can-edit true
                     :is-admin true
                     :can-read true
                     :is-logged true}
        markup      (render-header-options permissions)]
    (t/is (str/includes? markup "labels.share"))))

(t/deftest share-link-viewer-does-not-see-share-button
  (let [permissions {:type :share-link
                     :in-team false
                     :can-edit false
                     :can-read true
                     :is-logged false
                     :who-comment "all"
                     :who-inspect "all"}
        markup      (render-header-options permissions)]
    (t/is (not (str/includes? markup "labels.share")))))
