;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-align-test
  "The layout update that align and distribute ask for once they move
  shapes. A layout update also lays out every layout inside the shapes it
  names, so they ask it only for the moved shapes whose place a layout
  decides."
  (:require
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.transforms :as dwt]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.state :as ths]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each {:before cthi/reset-idmap!})

(defn- ids
  [& labels]
  (mapv cthi/id labels))

(defn- watch-events
  "A promise of the events `event` emits when it runs on a store of `file`."
  [file event]
  (let [state  @(ths/setup-store file)
        events (atom [])]
    (-> (async/observe (ptk/watch event state nil)
                       :on-next #(swap! events conj %))
        (.then (fn [_] @events)))))

(defn- layout-update-ids
  "The ids of each `:layout/update` among `events`."
  [events]
  (into []
        (comp (filter #(= :layout/update (ptk/type %)))
              (map (comp :ids deref)))
        events))

(defn- moves-shapes?
  [events]
  (boolean (some #(= ::dwt/position-shapes (ptk/type %)) events)))

(defn- root-boards-file
  "Three boards on the root, apart from each other."
  []
  (-> (cthf/sample-file :file1)
      (ctho/add-frame :board-1 :x 0 :y 0 :width 100 :height 100)
      (ctho/add-frame :board-2 :x 200 :y 50 :width 100 :height 100)
      (ctho/add-frame :board-3 :x 500 :y 20 :width 100 :height 100)))

(defn- flex-file
  "A flex row board holding three rectangles."
  []
  (-> (cthf/sample-file :file1)
      (ctho/add-frame :flex
                      :x 0 :y 0 :width 400 :height 100
                      :layout :flex
                      :layout-flex-dir :row)
      (cths/add-sample-shape :rect-1
                             :type :rect :parent-label :flex
                             :x 0 :y 0 :width 50 :height 50)
      (cths/add-sample-shape :rect-2
                             :type :rect :parent-label :flex
                             :x 60 :y 10 :width 50 :height 50)
      (cths/add-sample-shape :rect-3
                             :type :rect :parent-label :flex
                             :x 200 :y 20 :width 50 :height 50)))

(defn- grouped-flex-file
  "A flex row board holding a group of two rectangles."
  []
  (-> (cthf/sample-file :file1)
      (ctho/add-frame :flex
                      :x 0 :y 0 :width 400 :height 100
                      :layout :flex
                      :layout-flex-dir :row)
      (ctho/add-group :group :parent-label :flex)
      (cths/add-sample-shape :rect-1
                             :type :rect :parent-label :group
                             :x 0 :y 0 :width 50 :height 50)
      (cths/add-sample-shape :rect-2
                             :type :rect :parent-label :group
                             :x 60 :y 10 :width 50 :height 50)))

;; Scenario: two boards on the root are aligned. Proves: they move, and no
;; layout update lays out everything inside them again.
(t/deftest ^:async aligning-root-boards-asks-for-no-layout-update
  (let [events (await (watch-events (root-boards-file)
                                    (dw/align-objects :hleft (ids :board-1 :board-2))))]
    (t/is (moves-shapes? events))
    (t/is (= [] (layout-update-ids events)))))

;; Scenario: two children of a flex board are aligned. Proves: the layout
;; update names them, so their layout puts them back.
(t/deftest ^:async aligning-flex-children-asks-for-their-layout-update
  (let [events (await (watch-events (flex-file)
                                    (dw/align-objects :vtop (ids :rect-1 :rect-2))))]
    (t/is (moves-shapes? events))
    (t/is (= [(ids :rect-1 :rect-2)] (layout-update-ids events)))))

;; Scenario: one child of a flex board is aligned to the board. Proves: the
;; layout update names it.
(t/deftest ^:async aligning-a-flex-child-to-its-board-asks-for-its-layout-update
  (let [events (await (watch-events (flex-file)
                                    (dw/align-objects :vbottom (ids :rect-2))))]
    (t/is (moves-shapes? events))
    (t/is (= [(ids :rect-2)] (layout-update-ids events)))))

;; Scenario: two shapes in a group inside a flex board are aligned. Proves:
;; the layout update names them, as the group they change sits in a layout.
(t/deftest ^:async aligning-shapes-grouped-in-a-flex-board-asks-for-their-layout-update
  (let [events (await (watch-events (grouped-flex-file)
                                    (dw/align-objects :hleft (ids :rect-1 :rect-2))))]
    (t/is (moves-shapes? events))
    (t/is (= [(ids :rect-1 :rect-2)] (layout-update-ids events)))))

;; Scenario: three boards on the root are distributed. Proves: they move,
;; and no layout update lays out everything inside them again.
(t/deftest ^:async distributing-root-boards-asks-for-no-layout-update
  (let [events (await (watch-events (root-boards-file)
                                    (dw/distribute-objects :horizontal
                                                           (ids :board-1 :board-2 :board-3))))]
    (t/is (moves-shapes? events))
    (t/is (= [] (layout-update-ids events)))))

;; Scenario: three children of a flex board are distributed. Proves: the
;; layout update names them.
(t/deftest ^:async distributing-flex-children-asks-for-their-layout-update
  (let [events (await (watch-events (flex-file)
                                    (dw/distribute-objects :horizontal
                                                           (ids :rect-1 :rect-2 :rect-3))))]
    (t/is (moves-shapes? events))
    (t/is (= [(ids :rect-1 :rect-2 :rect-3)] (layout-update-ids events)))))
