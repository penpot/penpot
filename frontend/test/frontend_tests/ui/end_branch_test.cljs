;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.end-branch-test
  "Ending a branch is one step, and the branch's state decides what it
  does. With nothing left to apply it ends as a merge does: open tasks
  move to main and nothing is lost. With changes main lacks, ahead of it
  or in conflict with it, the confirmation names what goes with it and
  offers Apply first. A branch that could not be compared with main
  promises nothing. A branch that an apply took whole into main says so
  with a Fully applied badge."
  (:require
   [app.main.ui.workspace.sidebar.branches :as brs]
   [cljs.test :as t :include-macros true]))

(def ^:private branch-id :feature)

(def ^:private applied
  [{:file-branch-id branch-id :kind "apply"}])

(t/deftest a-branch-with-nothing-ahead-ends-without-loss
  (t/is (= {:kind :applied :changes 0 :open-tasks 2}
           (brs/end-dialog {:ahead 0 :conflicts 0} {:open-tasks 2 :threads 3}))))

(t/deftest a-branch-with-changes-ends-with-loss
  (t/is (= {:kind :unapplied :changes 4 :open-tasks 1}
           (brs/end-dialog {:ahead 4} {:open-tasks 1 :threads 0}))))

(t/deftest a-branch-with-only-conflicts-ends-with-loss
  (t/is (= {:kind :unapplied :changes 1 :open-tasks 0}
           (brs/end-dialog {:ahead 0 :conflicts 1} {:open-tasks 0 :threads 0}))
        "an end deletes the conflicting changes too"))

(t/deftest the-changes-lost-count-the-conflicts
  (t/is (= {:kind :unapplied :changes 3 :open-tasks 0}
           (brs/end-dialog {:ahead 2 :conflicts 1} nil))))

(t/deftest a-branch-that-could-not-be-compared-promises-nothing
  (t/is (= {:kind :unknown :open-tasks 1}
           (brs/end-dialog {:diff-error true} {:open-tasks 1 :threads 0}))))

(t/deftest a-branch-without-counts-promises-nothing
  (t/is (= {:kind :unknown :open-tasks 0}
           (brs/end-dialog {} nil))))

(t/deftest counts-that-did-not-load-read-as-none
  (t/is (= {:kind :unapplied :changes 4 :open-tasks 0}
           (brs/end-dialog {:ahead 4} nil))))

(t/deftest an-applied-branch-with-nothing-ahead-is-fully-applied
  (t/is (true? (brs/fully-applied? {:id branch-id :status "open" :ahead 0 :conflicts 0} applied))))

(t/deftest an-applied-branch-with-conflicts-is-not-fully-applied
  (t/is (false? (brs/fully-applied? {:id branch-id :status "open" :ahead 0 :conflicts 1} applied))
        "the conflicting changes are not in main"))

(t/deftest a-branch-that-could-not-be-compared-is-not-fully-applied
  (t/is (false? (brs/fully-applied? {:id branch-id :status "open" :diff-error true} applied)))
  (t/is (false? (brs/fully-applied? {:id branch-id :status "open"} applied))
        "counts not read yet"))

(t/deftest a-new-branch-with-nothing-ahead-is-not-fully-applied
  (t/is (false? (brs/fully-applied? {:id branch-id :status "open" :ahead 0} []))
        "without an apply, nothing of it reached main"))

(t/deftest a-branch-with-work-ahead-is-not-fully-applied
  (t/is (false? (brs/fully-applied? {:id branch-id :status "open" :ahead 2} applied))))

(t/deftest the-apply-of-another-branch-does-not-count
  (t/is (false? (brs/fully-applied? {:id branch-id :status "open" :ahead 0}
                                    [{:file-branch-id :other :kind "apply"}]))))

(t/deftest a-merge-record-does-not-count-as-an-apply
  (t/is (false? (brs/fully-applied? {:id branch-id :status "open" :ahead 0}
                                    [{:file-branch-id branch-id :kind "merge"}]))))

(t/deftest the-apply-dialog-offers-to-end-only-with-nothing-left-out
  (t/is (true? (brs/offers-end? {:action :apply} 0 true)))
  (t/is (false? (brs/offers-end? {:action :apply} 2 true)) "changes left out")
  (t/is (false? (brs/offers-end? {:action :update} 0 true)) "behind main")
  (t/is (false? (brs/offers-end? {:action :apply} 0 false)) "a viewer")
  (t/is (false? (brs/offers-end? {:action :apply :empty true} 0 true))
        "nothing to apply"))
