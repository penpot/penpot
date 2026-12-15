;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.helpers.kitchen
  "Kitchen test helpers. Core ships no installed experiments, and the
  woven tree installs whatever its registry lists, so tests install
  their own."
  (:require
   [app.common.kitchen.installed :as installed]))

(def experiments
  "Experiments the tests install, in registry order."
  [{:id :font-change
    :name "Font change"
    :description "Test experiment with one variant."
    :variants [{:id :default :name "Default"}]}

   {:id :double-click-last-shape
    :name "Double click"
    :description "Test experiment with two variants."
    :variants [{:id :default-size :name "Default size"}
               {:id :last-size :name "Last size"}]}

   {:id :viewer-board-link
    :name "Viewer board link"
    :description "Test experiment with one variant."
    :variants [{:id :default :name "Default"}]}

   {:id :shape-notes
    :name "Shape notes"
    :description "Test experiment that others require."
    :variants [{:id :default :name "Default"}]}

   {:id :notes-list
    :name "Notes list"
    :description "Test experiment that requires another."
    :variants [{:id :default :name "Default"}]
    :requires [:shape-notes]}])

(defn with-installed
  "Calls `f` with the test experiments installed."
  [f]
  (with-redefs [installed/experiments experiments]
    (f)))
