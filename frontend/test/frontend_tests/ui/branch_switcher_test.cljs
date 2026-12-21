;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.branch-switcher-test
  "The switcher lists the branches of a file with the open one first and
  the archived ones apart. Main is no branch: it is never in the list,
  so it never counts as one."
  (:require
   [app.main.ui.workspace.branch-switcher :as bsw]
   [cljs.test :as t :include-macros true]))

(def ^:private lobby {:id 1 :name "new-lobby" :status "open"})
(def ^:private onboarding {:id 2 :name "onboarding-v2" :status "open"})
(def ^:private dark {:id 3 :name "dark-mode" :status "archived"})
(def ^:private main {:name "main" :is-main true})

(def ^:private rows [dark onboarding lobby])

(t/deftest the-open-branch-goes-first
  (t/is (= {:open [lobby onboarding] :archived [dark]}
           (bsw/switcher-branches rows lobby ""))))

(t/deftest on-main-every-branch-keeps-its-order-and-main-is-not-one
  (t/is (= {:open [onboarding lobby] :archived [dark]}
           (bsw/switcher-branches rows main ""))))

(t/deftest the-open-branch-shows-while-the-others-load
  (t/is (= {:open [lobby] :archived []}
           (bsw/switcher-branches nil lobby ""))))

(t/deftest an-open-archived-branch-goes-first-and-only-once
  (t/is (= {:open [dark onboarding lobby] :archived []}
           (bsw/switcher-branches rows dark ""))))

(t/deftest the-search-goes-over-every-branch
  (t/is (= {:open [onboarding] :archived []}
           (bsw/switcher-branches rows lobby "BOARD")))
  (t/is (= {:open [] :archived [dark]}
           (bsw/switcher-branches rows lobby "dark"))))
