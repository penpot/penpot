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
   [app.main.ui.workspace.compare.common :as cc]
   [cljs.test :as t :include-macros true]))

(def ^:private three-changes
  {:counted [{:key "a"} {:key "b"} {:key "c"}] :decisions 0 :kept 3 :left-out 0})

(defn- comparison
  "A loaded comparison of the branch with main. `incoming` lists main's
  changes, as an update does; `writable` says whether the user can act
  on the branch."
  [& {:keys [incoming writable model] :or {model three-changes}}]
  {:branch {:id :branch :status "open"}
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
