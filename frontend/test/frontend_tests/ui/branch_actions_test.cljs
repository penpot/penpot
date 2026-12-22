;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.branch-actions-test
  "The bottom banner of a branch and the menu of a branch row offer only
  what the user can do. Someone who can only view keeps what reads the
  branch: its information, the comparison with main and its review. The
  actions that write, which the server refuses to a viewer, are left out."
  (:require
   [app.main.ui.workspace.sidebar.branches :as brs]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]))

(def ^:private ahead-branch {:status "open" :ahead 3 :behind 0 :conflicts 0})
(def ^:private behind-branch {:status "open" :ahead 3 :behind 2 :conflicts 0})
(def ^:private archived-branch {:status "archived" :ahead 3 :behind 0 :conflicts 0})
(def ^:private review {:id :review})

(def ^:private writes
  #{"update" "request-review" "merge" "merge-review" "rename" "archive"
    "materialize" "end" "delete"})

(defn- writes-in
  [ids]
  (filter writes ids))

;; --- Banner: its primary button

(t/deftest a-branch-with-changes-is-compared-first
  (t/is (= :compare
           (brs/banner-primary ahead-branch nil {:reviews true :can-edit true}))
        "the review is requested from the comparison")
  (t/is (= :compare
           (brs/banner-primary ahead-branch nil {:reviews false :can-edit true}))
        "and so is the apply"))

(t/deftest a-viewer-can-compare-a-branch-with-changes
  (t/is (= :compare (brs/banner-primary ahead-branch nil {:reviews true :can-edit false})))
  (t/is (= :compare (brs/banner-primary behind-branch nil {:reviews true :can-edit false}))
        "no update from main, which writes"))

(t/deftest a-viewer-can-still-open-the-review
  (t/is (= :open-review
           (brs/banner-primary ahead-branch review {:reviews true :can-edit false}))))

(t/deftest an-editor-behind-main-is-asked-to-update
  (t/is (= :update
           (brs/banner-primary behind-branch nil {:reviews true :can-edit true}))))

;; --- Banner: its options menu

(t/deftest an-editor-gets-every-option-of-the-banner
  (let [ids (brs/banner-menu ahead-branch nil :compare
                             {:reviews true :can-edit true})]
    (t/is (= ["info" "request-review" "merge" "rename" "archive" "materialize"
              "separator" "end"]
             ids))
    (t/is (not-any? #{"delete"} ids) "an open branch ends rather than being deleted")))

(t/deftest an-archived-branch-is-still-deleted-from-the-banner
  (t/is (= ["info" "separator" "delete"]
           (brs/banner-menu archived-branch nil nil {:reviews true :can-edit true}))))

(t/deftest a-viewer-gets-only-the-options-that-read
  (t/is (= ["info"]
           (brs/banner-menu behind-branch nil nil {:reviews true :can-edit false})))
  (t/is (= ["info" "open-review" "review-details"]
           (brs/banner-menu ahead-branch review nil {:reviews true :can-edit false}))))

;; --- Branch row: its options menu

(t/deftest an-editor-gets-every-option-of-a-row
  (t/is (= ["info" "open" "update" "request-review" "rename" "archive"
            "materialize" "separator" "end"]
           (brs/entry-menu behind-branch nil {:reviews true :can-edit true}))))

(t/deftest an-archived-row-is-still-deleted
  (t/is (= "delete" (last (brs/entry-menu archived-branch nil {:can-edit true})))))

(t/deftest a-viewer-gets-only-the-options-of-a-row-that-read
  (t/is (empty? (writes-in (brs/entry-menu behind-branch review
                                           {:reviews true :can-edit false}))))
  (t/is (= ["info" "open" "open-review" "review-details"]
           (brs/entry-menu behind-branch review {:reviews true :can-edit false}))))

(t/deftest the-open-branch-is-compared-not-opened
  (t/is (some #{"compare"}
              (brs/entry-menu ahead-branch nil {:current true :can-edit false}))))

(t/deftest an-archived-row-offers-restore-only-to-an-editor
  (t/is (some #{"archive"} (brs/entry-menu archived-branch nil {:can-edit true}))
        "the archive entry reads Restore on an archived branch")
  (t/is (empty? (writes-in (brs/entry-menu archived-branch nil {:can-edit false})))))

(t/deftest the-author-of-a-review-may-close-it-even-without-edition
  (t/is (some #{"close-review"}
              (brs/entry-menu ahead-branch review {:can-edit false :can-close true}))))

;; --- Banner: what it says

(def ^:private work-key "workspace.branches.banner.status.work")

(defn- says-work?
  [ctx]
  (str/includes? (:label (brs/banner-status ctx nil)) work-key))

(t/deftest new-changes-in-main-do-not-hide-the-work-of-the-branch
  (t/is (= :behind (:id (brs/banner-status behind-branch nil))) "main still comes first")
  (t/is (says-work? behind-branch)))

(t/deftest conflicts-do-not-hide-the-work-of-the-branch
  (t/is (= :conflicts (:id (brs/banner-status (assoc behind-branch :conflicts 1) nil))))
  (t/is (says-work? (assoc behind-branch :conflicts 1))))

(t/deftest a-branch-without-work-speaks-of-main-alone
  (t/is (not (says-work? (assoc behind-branch :ahead 0)))))

;;; --- While an update or an apply is in flight

(t/deftest the-banner-says-what-it-waits-for
  (let [ctx {:id :branch}]
    (t/is (= "workspace.branches.banner.updating"
             (brs/integration-label {:branch-id :branch :op :update} ctx)))
    (t/is (= "workspace.branches.banner.applying"
             (brs/integration-label {:branch-id :branch :op :apply} ctx)))
    (t/is (nil? (brs/integration-label {:branch-id :other :op :update} ctx))
          "another branch's")
    (t/is (nil? (brs/integration-label nil ctx)) "nothing in flight")))

;;; --- Reviews: what is offered

(t/deftest a-branch-without-changes-offers-no-review
  (let [clean (assoc ahead-branch :ahead 0)]
    (t/is (not-any? #{"request-review"}
                    (brs/banner-menu clean nil nil {:reviews true :can-edit true})))
    (t/is (not-any? #{"request-review"}
                    (brs/entry-menu clean nil {:reviews true :can-edit true})))))

(t/deftest a-review-closed-by-hand-can-be-reopened-from-the-banner
  (t/is (some #{"reopen-review"}
              (brs/banner-menu ahead-branch nil :compare {:reviews true :can-edit true :reopen true})))
  (t/is (not-any? #{"reopen-review"}
                  (brs/banner-menu ahead-branch review nil {:reviews true :can-edit true :reopen true}))
        "not while another review is open")
  (t/is (not-any? #{"reopen-review"}
                  (brs/banner-menu ahead-branch nil :compare {:reviews true :can-edit true}))
        "not for who cannot reopen it"))

(t/deftest the-banner-says-that-changes-were-requested
  (let [pr {:overall-verdict "changes-requested"
            :reviews [{:verdict "changes-requested" :stale false}]}]
    (t/is (= :changes-requested (:id (brs/banner-status ahead-branch pr))))
    (t/is (= :review (:id (brs/banner-status ahead-branch (assoc pr :overall-verdict "in-review"))))
          "a review without that verdict is only in review")
    (t/is (= :conflicts (:id (brs/banner-status (assoc ahead-branch :conflicts 1) pr)))
          "conflicts still come first")))
