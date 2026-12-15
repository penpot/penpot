;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.compare-navigator-test
  "Where the navigator of the compare mode goes next: after a change is
  marked as viewed or loses the mark, and after a side is kept for the
  conflict in turn."
  (:require
   [app.main.data.workspace.compare :as dwcp]
   [app.main.ui.workspace.compare.common :as cc]
   [app.main.ui.workspace.sidebar.branch-compare.common :as brc]
   [cljs.test :as t :include-macros true]))

;; --- Changes

(defn- change
  [id]
  {:kind :shape :status :modified :id id :label (name id)})

(def ^:private changes
  [(change :title) (change :icon) (change :path) (change :card)])

(defn- k
  [id]
  (dwcp/item-key (change id)))

(t/deftest the-position-of-a-row-counts-from-zero
  (t/is (= 0 (cc/row-position changes (k :title))))
  (t/is (= 2 (cc/row-position changes (k :path))))
  (t/is (nil? (cc/row-position changes "missing")))
  (t/is (nil? (cc/row-position changes nil))))

(t/deftest marking-as-viewed-goes-to-the-next-change-not-viewed
  (t/is (= (k :card)
           (cc/next-unviewed {:rows changes
                              :selected (k :title)
                              :viewed #{(k :icon) (k :path)}}))))

(t/deftest marking-as-viewed-goes-round-the-list
  (t/is (= (k :title)
           (cc/next-unviewed {:rows changes
                              :selected (k :card)
                              :viewed #{(k :icon) (k :path)}}))))

(t/deftest marking-the-last-change-as-viewed-goes-nowhere
  (t/is (nil? (cc/next-unviewed {:rows changes
                                 :selected (k :title)
                                 :viewed #{(k :icon) (k :path) (k :card)}}))))

(t/deftest the-viewed-key-marks-a-change-and-goes-to-the-next-one
  (t/is (= {:mark true :key (k :card)}
           (cc/viewed-target {:rows changes
                              :selected (k :path)
                              :viewed #{(k :icon)}}))))

(t/deftest the-viewed-key-clears-the-mark-and-stays
  (let [comparison {:rows changes
                    :selected (k :icon)
                    :viewed #{(k :icon) (k :path)}}]
    (t/is (cc/viewed? comparison))
    (t/is (= {:mark false} (cc/viewed-target comparison)))))

;; --- Conflicts

(def ^:private card
  "Both sides edited the card: the radius and the fill on both, the
  width on the branch alone."
  {:kind :shape
   :status :conflict
   :reason :modify-modify
   :id :card
   :label "Card"
   :base   {:rx 8 :width 320 :fills :a}
   :source {:rx 12 :width 320 :fills :b}
   :branch {:rx 4 :width 360 :fills :c}
   :changed-attrs {:rx    {:source 12 :branch 4}
                   :width {:source 320 :branch 360}
                   :fills {:source :b :branch :c}}})

(def ^:private header
  (assoc card :id :header :label "Header"))

(def ^:private gone
  "Main deleted the footer the branch edited: it does not split by
  property."
  (assoc card :id :footer :label "Footer" :reason :delete-modify :source nil))

(defn- resolving
  "The comparison while resolving `conflicts` under `resolutions`, with
  the conflict `id` chosen."
  [conflicts resolutions id]
  (let [{:keys [rows]} (brc/conflict-model conflicts resolutions)
        item           (some #(when (= id (:id %)) %) rows)]
    {:rows rows
     :selected (dwcp/item-key item)
     :item item
     :res (get resolutions id)
     :attr nil
     :resolutions resolutions}))

(t/deftest keeping-a-side-goes-to-the-next-property-of-the-conflict
  (let [comparison           (resolving [card header] {} :card)
        [in-turn other-attr] (brc/conflicting-attrs (brc/conflict-attr-rows card))]
    (t/is (= in-turn (brc/pending-attr card nil nil)))
    (t/is (= {:attr other-attr} (cc/pending-target comparison)))))

(t/deftest keeping-the-last-property-goes-to-the-next-conflict
  (let [[in-turn other-attr] (brc/conflicting-attrs (brc/conflict-attr-rows card))
        res                  {:card {other-attr :source :width :branch}}
        comparison           (assoc (resolving [card header] res :card) :attr in-turn)]
    (t/is (= {:key (dwcp/item-key header)} (cc/pending-target comparison)))))

(t/deftest keeping-a-side-of-a-whole-conflict-goes-to-the-next-conflict
  (let [comparison (resolving [gone header] {} :footer)]
    (t/is (= {:key (dwcp/item-key header)} (cc/pending-target comparison)))))

(t/deftest keeping-the-last-choice-goes-nowhere
  (let [res        {:header (brc/choose-side header :source)}
        comparison (resolving [gone header] res :footer)]
    (t/is (nil? (cc/pending-target comparison)))))
