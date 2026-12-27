;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-show-component-in-assets-test
  (:require
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.variants :as thv]
   [app.main.data.workspace :as dw]
   [app.util.dom :as dom]
   [app.util.timers :as tm]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.pages :as thp]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each
  {:before thp/reset-idmap!})

(defn- effect-state
  [file]
  {:current-file-id (:id file)
   :files {(:id file) file}})

(t/deftest ^:async show-component-in-assets-scrolls-to-a-plain-component
  ;; A plain component has no primary variant: resolving the scroll target
  ;; through the variant only left it nil and the assets panel never
  ;; scrolled to it.
  (let [file      (-> (thf/sample-file :file1)
                      (tho/add-simple-component :c01 :m01 :r01))
        component (thc/get-component file :c01)
        element   ::element
        ids       (atom [])
        scrolled  (atom [])]

    (await
     (mock/with-mocks*
       {tm/schedule-on-idle            mock/schedule-on-idle-mock
        dom/get-element                (mock/stub (fn [id] (swap! ids conj id) element))
        dom/scroll-into-view-if-needed! (mock/stub (fn [el] (swap! scrolled conj el)))}

       (ptk/effect (dw/show-component-in-assets (:id component))
                   (effect-state file)
                   nil)

       (t/is (= [(str "component-shape-id-" (:id component))] @ids))
       (t/is (= [element] @scrolled))))))

(t/deftest ^:async show-component-in-assets-scrolls-to-the-primary-variant
  ;; Selecting a secondary variant shows the primary one in the assets
  ;; panel, so the effect must scroll to the primary.
  (let [file      (-> (thf/sample-file :file1)
                      (thv/add-variant :v01 :c01 :m01 :c02 :m02))
        primary   (thc/get-component file :c01)
        secondary (thc/get-component file :c02)
        element   ::element
        ids       (atom [])
        scrolled  (atom [])]

    (await
     (mock/with-mocks*
       {tm/schedule-on-idle            mock/schedule-on-idle-mock
        dom/get-element                (mock/stub (fn [id] (swap! ids conj id) element))
        dom/scroll-into-view-if-needed! (mock/stub (fn [el] (swap! scrolled conj el)))}

       (ptk/effect (dw/show-component-in-assets (:id secondary))
                   (effect-state file)
                   nil)

       (t/is (= [(str "component-shape-id-" (:id primary))] @ids))
       (t/is (= [element] @scrolled))))))
