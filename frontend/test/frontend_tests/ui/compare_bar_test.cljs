;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.compare-bar-test
  "The bar of the compare mode offers its main action only to who can
  take it: someone who can edit the branch, on a branch that is open.
  Someone who can only view, or anyone on an archived branch, keeps the
  comparison and the way out, without an action the server refuses."
  (:require
   [app.common.geom.point :as gpt]
   [app.common.uuid :as uuid]
   [app.main.ui.workspace.compare.common :as cc]
   [cljs.test :as t :include-macros true]))

(def ^:private three-changes
  {:counted [{:key "a"} {:key "b"} {:key "c"}] :decisions 0 :kept 3 :left-out 0})

(defn- comparison
  "A loaded comparison of the branch with main. `incoming` lists main's
  changes, as an update does; `writable` says whether the user can act
  on the branch."
  [& {:keys [incoming writable model reviews review profile-id] :or {model three-changes}}]
  {:branch {:id :branch :status "open"}
   :profile-id profile-id
   :reviews reviews
   :review review
   :phase :compare
   :status :loaded
   :incoming incoming
   :writable writable
   :model model
   :viewed #{}
   :excluded #{}})

(t/deftest an-editor-gets-the-update-of-main
  (t/is (some? (:action (cc/bar (comparison :incoming true :writable true))))))

(t/deftest a-viewer-gets-no-update
  (let [bar (cc/bar (comparison :incoming true :writable false))]
    (t/is (nil? (:action bar)))
    (t/is (some? (:exit bar)) "the way out stays")))

(t/deftest an-editor-gets-the-integration-of-the-branch
  (t/is (some? (:action (cc/bar (comparison :writable true))))))

(t/deftest a-branch-nobody-can-write-gets-no-integration
  (t/is (nil? (:action (cc/bar (comparison :writable false))))))

(t/deftest a-branch-nobody-can-write-gets-no-resolve
  (let [with-conflicts (assoc three-changes :decisions 2)]
    (t/is (nil? (:action (cc/bar (comparison :writable false :model with-conflicts)))))))

(t/deftest the-choices-on-conflicts-apply-only-for-who-can-write
  (let [resolving {:phase :resolve
                   :conflicts {:conflicts [{:id 1}] :decided #{1}}}]
    (t/is (some? (:action (cc/bar (assoc resolving :writable true)))))
    (t/is (nil? (:action (cc/bar (assoc resolving :writable false)))))))

(t/deftest a-branch-is-writable-only-open-and-for-an-editor
  (t/is (true? (cc/writable? {:status "open"} true)))
  (t/is (false? (cc/writable? {:status "open"} false)) "a viewer")
  (t/is (false? (cc/writable? {:status "archived"} true)) "an archived branch")
  (t/is (false? (cc/writable? {:status "merged"} true)) "a merged branch"))

(t/deftest without-a-review-the-comparison-asks-for-one-first
  (let [bar (cc/bar (comparison :writable true :reviews true))]
    (t/is (= :request-review (:id (:action bar))))
    (t/is (= :apply (:id (:secondary bar))) "applying stays one step away")))

(t/deftest with-a-review-open-the-comparison-applies
  (let [bar (cc/bar (comparison :writable true :reviews true :review {:id :review}))]
    (t/is (= :apply (:id (:action bar))))
    (t/is (nil? (:secondary bar)))))

(t/deftest a-reviewer-of-the-open-review-gets-the-verdict
  (let [review {:id :review :reviews [{:profile-id :zeus}]}
        bar    (cc/bar (comparison :writable true :reviews true :review review
                                   :profile-id :zeus))]
    (t/is (= :review (:id (:action bar))))
    (t/is (nil? (:secondary bar)))))

(t/deftest the-author-of-the-open-review-applies
  (let [review {:id :review :reviews [{:profile-id :zeus}]}
        bar    (cc/bar (comparison :writable true :reviews true :review review
                                   :profile-id :penelope))]
    (t/is (= :apply (:id (:action bar))))))

(t/deftest the-review-the-user-is-inside-is-the-open-one
  (let [branch {:id :branch}
        inside {:id :inside :status "open" :file-branch-id :branch}
        listed {:id :listed :status "open" :file-branch-id :branch}]
    (t/is (= inside (cc/open-review branch inside [listed])))
    (t/is (= listed (cc/open-review branch nil [listed]))
          "outside review mode, the open one of the file")
    (t/is (= listed (cc/open-review branch (assoc inside :status "closed") [listed]))
          "a closed review the user is inside is not the open one")
    (t/is (nil? (cc/open-review branch nil [(assoc listed :file-branch-id :other)])))))

(t/deftest without-reviews-the-comparison-applies
  (let [bar (cc/bar (comparison :writable true :reviews false))]
    (t/is (= :apply (:id (:action bar))))
    (t/is (nil? (:secondary bar)))))

(t/deftest a-viewer-is-not-asked-for-a-review
  (let [bar (cc/bar (comparison :writable false :reviews true))]
    (t/is (nil? (:action bar)))
    (t/is (nil? (:secondary bar)))))

(def ^:private nothing-to-apply
  {:counted [] :decisions 0 :kept 0 :left-out 0})

(t/deftest without-changes-the-comparison-offers-no-apply
  (let [bar (cc/bar (comparison :writable true :reviews true :model nothing-to-apply))]
    (t/is (nil? (:action bar)) "nothing to review either")
    (t/is (nil? (:secondary bar)) "no apply until there is a change to apply"))
  (let [bar (cc/bar (comparison :writable true :reviews false :model nothing-to-apply))]
    (t/is (nil? (:action bar)))
    (t/is (some? (:exit bar)) "the way out stays")))

(t/deftest without-changes-of-main-the-comparison-offers-no-update
  (let [bar (cc/bar (comparison :incoming true :writable true :reviews true
                                :model nothing-to-apply))]
    (t/is (nil? (:action bar)) "no update until main has a change to take")
    (t/is (nil? (:secondary bar)))
    (t/is (some? (:exit bar)) "the way out stays")))

(t/deftest listing-main-s-changes-the-bar-counts-them-once
  (let [bar (cc/bar (comparison :incoming true :writable true))]
    (t/is (= "" (:detail bar)) "the title already counts them"))
  (let [bar (cc/bar (comparison :incoming true :writable true
                                :model (assoc three-changes :left-out 1 :kept 2)))]
    (t/is (not (re-find #"3" (:detail bar))) "only what is left out")))

;;; --- The file the diff is downloaded as

(t/deftest the-diff-downloaded-names-ids-and-values-in-plain-text
  (let [id   (uuid/next)
        diff {:stats {:added 1}
              :changes [{:id id
                         :kind :shape
                         :status :added
                         :shape {:id id :points [(gpt/point 1 2)] :shapes [id] :flip-x nil}
                         :changed-attrs {:applied-tokens {:source {:fill "color.bg"} :branch {}}}}]
              :conflicts []
              :copies []
              :meta {:source-revn 4}}
        out  (js->clj (js/JSON.parse (cc/diff->json diff)))]
    (t/is (= {"stats" {"added" 1}
              "changes" [{"id" (str id)
                          "kind" "shape"
                          "status" "added"
                          "shape" {"id" (str id)
                                   "points" [{"x" 1 "y" 2}]
                                   "shapes" [(str id)]
                                   "flip-x" nil}
                          "changed-attrs" {"applied-tokens" {"source" {"fill" "color.bg"}
                                                             "branch" {}}}}]
              "conflicts" []
              "copies" []}
             out))))
