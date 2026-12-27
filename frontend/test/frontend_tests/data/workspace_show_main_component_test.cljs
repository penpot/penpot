;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-show-main-component-test
  "The shortcut that shows the main component of the selected copy."
  (:require
   [app.common.data :as d]
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.main.data.workspace.libraries :as dwl]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.state :as ths]
   [potok.v2.core :as ptk]))

(defn- emitted-types
  "The types of the events the shortcut emits with `labels` selected."
  [file libraries labels]
  (let [state  (-> @(ths/setup-store file {:libraries libraries})
                   (assoc-in [:workspace-local :selected]
                             (into (d/ordered-set) (map cthi/id) labels)))
        result (atom nil)]
    (->> (ptk/watch dwl/show-selected-main-component state (rx/empty))
         (rx/map ptk/type)
         (rx/reduce conj [])
         (rx/subs! #(reset! result %)))
    @result))

(t/deftest selected-copy-of-a-local-component-goes-to-its-main
  (let [file (-> (cthf/sample-file :file)
                 (ctho/add-simple-component-with-copy :component :main-root :main-child :copy-root))]
    (t/is (= [::dwl/go-to-local-component]
             (emitted-types file [] [:copy-root])))))

(t/deftest selected-copy-of-a-library-component-opens-the-library
  (let [library (-> (cthf/sample-file :library)
                    (ctho/add-simple-component :component :main-root :main-child))
        file    (-> (cthf/sample-file :file)
                    (cthc/instantiate-component :component :copy-root :library library))]
    (t/is (= [::dwl/nav-to-component-file]
             (emitted-types file [library] [:copy-root])))))

(t/deftest nothing-happens-without-a-single-selected-copy
  (let [file (-> (cthf/sample-file :file)
                 (ctho/add-simple-component-with-copy :component :main-root :main-child :copy-root)
                 (cthc/instantiate-component :component :copy-root-2))]
    (t/testing "the main itself"
      (t/is (= [] (emitted-types file [] [:main-root]))))
    (t/testing "a copy and its main"
      (t/is (= [] (emitted-types file [] [:copy-root :main-root]))))
    (t/testing "two copies"
      (t/is (= [] (emitted-types file [] [:copy-root :copy-root-2]))))
    (t/testing "nothing selected"
      (t/is (= [] (emitted-types file [] []))))))
