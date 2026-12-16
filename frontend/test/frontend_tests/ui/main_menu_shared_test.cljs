;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.main-menu-shared-test
  "The File menu offers to publish the file as a shared library only on a
  file that can be one: a branch cannot, since the files that use a
  library read main, and the server refuses it."
  (:require
   [app.main.ui.workspace.main-menu :as mm]
   [cljs.test :as t :include-macros true]))

(t/deftest an-editor-can-share-a-file-that-is-not-a-branch
  (t/is (true? (mm/offers-add-shared? true nil))))

(t/deftest a-branch-is-not-offered-as-a-shared-library
  (t/is (false? (mm/offers-add-shared? true {:id :branch :status "open"}))))

(t/deftest a-viewer-is-not-offered-to-share
  (t/is (false? (mm/offers-add-shared? false nil))))
