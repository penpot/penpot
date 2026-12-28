;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL
(ns frontend-tests.logic.swap-in-main-test
  (:require
   [app.common.files.validate :as cfv]
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.main.data.changes :as dch]
   [app.main.data.workspace.libraries :as dwl]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.pages :as thp]
   [frontend-tests.helpers.state :as ths]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each
  {:before (fn []
             (thp/reset-idmap!)
             (ths/stub-thumbnails))
   :after  ths/restore-thumbnails})

(defn- setup-file
  "Main X holds a copy of A (:nested-a); :copy-x is a copy of X on the same
  page."
  []
  (-> (cthf/sample-file :file1 :page-label :page-1)
      (ctho/add-simple-component :comp-a :frame-a :child-a :root-params {:name "a"})
      (ctho/add-simple-component :comp-b :frame-b :child-b :root-params {:name "b"})
      (ctho/add-frame :frame-x :name "x")
      (cthc/instantiate-component :comp-a :nested-a :parent-label :frame-x)
      (cthc/make-component :comp-x :frame-x)
      (cthc/instantiate-component :comp-x :copy-x :children-labels [:copy-x-nested-a])))

(t/deftest test-swap-in-main-syncs-copies-in-one-commit
  (t/async
    done
    (let [;; ==== Setup
          file    (setup-file)
          store   (ths/setup-store file)
          commits (atom [])

          sub     (->> (ptk/input-stream store)
                       (rx/filter dch/commit?)
                       (rx/subs! (fn [event] (swap! commits conj @event))))

          nested  (cths/get-shape file :nested-a)

          ;; ==== Action
          events  [(dwl/component-swap nested (:id file) (cthi/id :comp-b) false)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (rx/dispose! sub)
         (let [file'        (ths/get-file-from-state new-state)
               nested-id    (:id nested)
               copy-id      (cthi/id :copy-x-nested-a)
               touched-ids  (fn [commit]
                              (into #{} (keep :id) (:redo-changes commit)))
               swap-commits (filter #(contains? (touched-ids %) nested-id) @commits)]

           ;; ==== Check

           ;; One commit carries the swap and the sync of the copy
           (t/is (= 1 (count swap-commits)))
           (t/is (contains? (touched-ids (first swap-commits)) copy-id))

           ;; Main and copy point to the new component, and the file is valid
           (t/is (= (cthi/id :comp-b)
                    (:component-id (cths/get-shape file' :nested-a))))
           (t/is (= (cthi/id :comp-b)
                    (:component-id (cths/get-shape file' :copy-x-nested-a))))
           (t/is (nil? (cfv/validate-file file' {(:id file') file'})))))))))

(t/deftest test-swap-in-main-lays-out-copies-on-other-pages
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (setup-file)
                       (cthf/add-sample-page :page-2)
                       (cthc/instantiate-component :comp-x :copy-x-2
                                                   :children-labels [:copy-x-2-nested-a])
                       (cthf/switch-to-page :page-1))
          store    (ths/setup-store file)
          layouts  (atom [])

          sub      (->> (ptk/input-stream store)
                        (rx/filter (ptk/type? :layout/update))
                        (rx/subs! (fn [event] (swap! layouts conj @event))))

          nested   (cths/get-shape file :nested-a)

          ;; ==== Action
          events   [(dwl/component-swap nested (:id file) (cthi/id :comp-b) false)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (rx/dispose! sub)
         (let [file'   (ths/get-file-from-state new-state)
               page-2  (cthi/id :page-2)
               copy-2  (cths/get-shape file' :copy-x-2 :page-label :page-2)
               layout  (first (filter #(= page-2 (:page-id %)) @layouts))]

           ;; ==== Check

           ;; The copy on the other page follows the swap and is laid out
           (t/is (= (cthi/id :comp-b)
                    (:component-id (cths/get-shape file' :copy-x-2-nested-a :page-label :page-2))))
           (t/is (some? layout))
           (t/is (contains? (set (:ids layout)) (:id copy-2)))))))))
