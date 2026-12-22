;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.apply-dialog-test
  "The apply dialog only applies. A branch with conflicts resolves them on
  the branch first, and a branch behind main is updated first: the main
  button takes the user there instead of staying disabled. Without an
  open review the dialog also offers to request one, and with one it
  counts the reviewers who have not answered."
  (:require
   [app.main.ui.workspace.sidebar.branches :as brs]
   [cljs.test :as t :include-macros true]))

(def ^:private ready {:ahead 3 :behind 0 :conflicts 0})

(def ^:private review
  {:id :review
   :reviews [{:profile-id :penelope :verdict "approved"}
             {:profile-id :achilles :verdict nil}
             {:profile-id :cassandra :verdict nil}]})

(t/deftest a-ready-branch-is-applied
  (t/is (= :apply (:action (brs/apply-dialog ready nil {:reviews true})))))

(t/deftest a-branch-with-conflicts-resolves-them-first
  (t/is (= :resolve (:action (brs/apply-dialog (assoc ready :conflicts 2 :behind 1)
                                               nil {:reviews true})))))

(t/deftest a-branch-behind-main-is-updated-first
  (t/is (= :update (:action (brs/apply-dialog (assoc ready :behind 4) nil {:reviews true})))))

(t/deftest without-a-review-the-dialog-offers-to-request-one
  (t/is (true? (:request-review (brs/apply-dialog ready nil {:reviews true}))))
  (t/is (false? (:request-review (brs/apply-dialog ready nil {:reviews false})))
        "not with reviews off")
  (t/is (false? (:request-review (brs/apply-dialog (assoc ready :behind 1) nil {:reviews true})))
        "not before the branch is updated"))

(t/deftest with-a-review-the-dialog-counts-who-has-not-answered
  (let [state (brs/apply-dialog ready review {:reviews true})]
    (t/is (= 2 (:pending state)))
    (t/is (false? (:request-review state)) "the review exists already")))

(t/deftest a-branch-with-nothing-ahead-has-nothing-to-apply
  (t/is (true? (:empty (brs/apply-dialog (assoc ready :ahead 0) nil {:reviews true}))))
  (t/is (false? (:empty (brs/apply-dialog ready nil {:reviews true})))))

;;; --- How many changes go in

(def ^:private branch {:id :branch})

(def ^:private diff
  {:changes [{:kind :color :status :modified :id 1 :key "color//a/1"}
             {:kind :color :status :added :id 2 :key "color//a/2"}
             {:kind :color :status :deleted :id 3 :key "color//a/3"}]
   :conflicts []})

(def ^:private loaded
  {:branch-id :branch :direction :branch->source :status :loaded :diff diff})

(t/deftest the-comparison-of-the-branch-gives-its-diff
  (t/is (= diff (brs/compared-diff branch {:branch branch} loaded))))

(t/deftest a-diff-left-by-a-closed-comparison-does-not-count
  (t/is (nil? (brs/compared-diff branch nil loaded))))

(t/deftest the-comparison-of-another-branch-does-not-count
  (t/is (nil? (brs/compared-diff branch {:branch {:id :other}} (assoc loaded :branch-id :other)))))

(t/deftest the-changes-of-main-do-not-count
  (t/is (nil? (brs/compared-diff branch {:branch branch}
                                 (assoc loaded :direction :source->branch)))))

(t/deftest a-diff-that-is-loading-does-not-count
  (t/is (nil? (brs/compared-diff branch {:branch branch}
                                 {:branch-id :branch :status :loading}))))

(t/deftest an-apply-counts-what-goes-in-and-what-stays
  (t/is (= {:going-in 3 :left-out 0} (brs/apply-counts diff #{})))
  (t/is (= {:going-in 2 :left-out 1} (brs/apply-counts diff #{"color//a/2"}))))

(t/deftest a-selection-of-a-change-that-is-gone-counts-nothing
  (t/is (= {:going-in 3 :left-out 0} (brs/apply-counts diff #{"color//a/9"}))))

(t/deftest without-a-diff-the-selection-still-says-something-stays
  (t/is (= {:going-in nil :left-out 1} (brs/apply-counts nil #{"color//a/2"}))
        "so the end of the branch is not offered"))

(t/deftest after-a-partial-apply-of-a-review-a-new-review-is-offered
  (t/is (true? (brs/offers-new-review? review 2))))

(t/deftest a-full-apply-offers-no-new-review
  (t/is (false? (brs/offers-new-review? review 0))))

(t/deftest an-apply-without-a-review-offers-no-new-review
  (t/is (false? (brs/offers-new-review? nil 2))))

(t/deftest a-reviewer-without-a-verdict-has-not-answered
  (t/is (= :not-answered (brs/reviewer-state {:verdict nil}))))

(t/deftest a-current-verdict-shows-as-given
  (t/is (= :approved (brs/reviewer-state {:verdict "approved" :stale false})))
  (t/is (= :changes-requested (brs/reviewer-state {:verdict "changes-requested" :stale false}))))

(t/deftest a-verdict-on-an-earlier-version-is-stale
  (t/is (= :stale (brs/reviewer-state {:verdict "approved" :stale true}))))

;;; --- How many changes come in from main

(t/deftest an-update-counts-what-comes-in-what-stays-and-the-conflicts
  (let [incoming (assoc diff :conflicts [{:kind :shape :status :conflict :id 4 :key "shape//b/4"}])]
    (t/is (= {:coming-in 2 :left-out 1 :conflicts 1}
             (select-keys (brs/update-counts incoming #{"color//a/2"}) [:coming-in :left-out :conflicts])))
    (t/is (= {:coming-in nil :left-out 1 :conflicts nil}
             (brs/update-counts nil #{"color//a/2"}))
          "without the diff the selection still says something stays")))

(t/deftest the-update-counts-main-s-changes-of-the-comparison
  (let [incoming (assoc loaded :direction :source->branch)]
    (t/is (= diff (brs/compared-diff branch {:branch branch} incoming :source->branch)))
    (t/is (nil? (brs/compared-diff branch {:branch branch} loaded :source->branch))
          "the changes of the branch are not main's")))
