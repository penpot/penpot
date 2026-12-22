;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.compare-navigator-test
  "Where the navigator of the compare mode goes next: after a change is
  marked as viewed or loses the mark, and between the conflicts while
  they are resolved."
  (:require
   [app.main.data.workspace.compare :as dwcp]
   [app.main.store :as st]
   [app.main.ui.workspace.compare.common :as cc]
   [app.main.ui.workspace.compare.overlays :as ov]
   [app.main.ui.workspace.sidebar.branch-compare.common :as brc]
   [app.util.i18n :as i18n]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

;; --- Keys

(t/deftest the-key-that-shows-main-works-only-while-comparing-the-branch
  (t/is (cc/can-peek? {:phase :compare :mode {}}))
  (t/is (not (cc/can-peek? {:phase :resolve :mode {}}))
        "resolving, the canvas shows the choices made")
  (t/is (not (cc/can-peek? {:phase :compare :incoming true :mode {}}))
        "listing main's changes, the canvas shows them brought in")
  (t/is (not (cc/can-peek? {:phase :compare :mode {:hidden true}}))
        "with the changes hidden, the canvas shows the branch"))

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
     :resolutions resolutions}))

(t/deftest the-next-key-comes-back-to-a-conflict-left-half-decided
  (let [[first-attr] (brc/conflicting-attrs (brc/conflict-attr-rows card))
        res          {:card {first-attr :source}}
        comparison   (resolving [card header gone] res :card)]
    (t/is (= {:key (dwcp/item-key header)} (cc/pending-target comparison))
          "a conflict with a property still to decide is left")
    (t/is (= {:key (dwcp/item-key card)}
             (cc/pending-target (resolving [card header gone] res :footer)))
          "the round comes back to it, as it still waits")))

(t/deftest stepping-back-goes-to-the-conflict-before-whatever-waits
  (let [{:keys [rows]} (resolving [card header gone] {} :card)
        key-of         #(dwcp/item-key (some (fn [row] (when (= % (:id row)) row)) rows))]
    (t/is (= (key-of :card) (brc/step rows (key-of :header) -1))
          "the card waits on two properties and is still reached")
    (t/is (= (key-of :footer) (brc/step rows (key-of :card) -1))
          "going round at the start")
    (t/is (= (key-of :header) (brc/step rows (key-of :card) 1)))))

(t/deftest choosing-another-conflict-keeps-the-choices-made
  (let [[first-attr] (brc/conflicting-attrs (brc/conflict-attr-rows card))
        resolutions  {:card {first-attr :source} :header :branch}
        state        {:workspace-compare {:selected (dwcp/item-key card)}
                      :workspace-branch-diff {:resolutions resolutions}}
        state'       (ptk/update (dwcp/select (dwcp/item-key header)) state)]
    (t/is (= (dwcp/item-key header) (get-in state' [:workspace-compare :selected])))
    (t/is (= resolutions (get-in state' [:workspace-branch-diff :resolutions])))))

(t/deftest keeping-the-last-property-goes-to-the-next-conflict
  (let [[_ other-attr] (brc/conflicting-attrs (brc/conflict-attr-rows card))
        res            {:card {other-attr :source :width :branch}}
        comparison     (resolving [card header] res :card)]
    (t/is (= {:key (dwcp/item-key header)} (cc/pending-target comparison)))))

(t/deftest keeping-a-side-of-a-whole-conflict-goes-to-the-next-conflict
  (let [comparison (resolving [gone header] {} :footer)]
    (t/is (= {:key (dwcp/item-key header)} (cc/pending-target comparison)))))

(t/deftest keeping-the-last-choice-goes-nowhere
  (let [res        {:header (brc/choose-side header :source)}
        comparison (resolving [gone header] res :footer)]
    (t/is (nil? (cc/pending-target comparison)))))

(t/deftest the-next-key-leaves-a-conflict-with-two-properties-to-decide
  (let [[first-attr second-attr] (brc/conflicting-attrs (brc/conflict-attr-rows card))
        comparison               (resolving [card header] {} :card)]
    (t/is (some? first-attr))
    (t/is (some? second-attr) "the card waits for a choice on two properties")
    (t/is (= {:key (dwcp/item-key header)} (cc/pending-target comparison)))))

(t/deftest keeping-the-rest-does-not-touch-what-was-picked-by-hand
  (let [emitted (atom {})
        by-hand {:card {:rx :branch} :footer :branch}]
    (with-redefs [st/emit! (mock/stub (fn [event] (reset! emitted (ptk/update event {}))))]
      (cc/keep-rest {:conflicts {:conflicts [card header gone]} :by-hand by-hand} :source))
    (t/is (= {:card   {:rx :branch :fills :source :width :branch}
              :header {:rx :source :fills :source :width :branch}
              :footer :branch}
             (get-in @emitted [:workspace-branch-diff :resolutions])))
    (t/is (empty? (get-in @emitted [:workspace-branch-diff :by-hand]))
          "a side kept for the rest is not a pick by hand")))

(t/deftest picking-a-side-is-remembered-as-made-by-hand
  (let [emitted (atom {})
        pick    (fn [f]
                  (with-redefs [st/emit! (mock/stub (fn [event] (reset! emitted (ptk/update event {}))))]
                    (f))
                  (get-in @emitted [:workspace-branch-diff :by-hand]))]
    (t/is (= {:card {:fills :source :rx :branch}}
             (pick #(cc/pick-attrs {:item card :by-hand {:card {:fills :source}}} [:rx] :branch))))
    (t/is (= {:footer :source} (pick #(cc/choose-side {:item gone} :source))))))

(t/deftest the-tag-of-a-board-takes-the-place-of-its-name
  (let [board {:label "M1 Lobby" :status :conflict :board true}
        layer {:label "Two palms, two floors" :status :conflict :board false}]
    (with-redefs [i18n/tr (fn ([key] key) ([key & args] (apply str key (map #(str "|" %) args))))]
      (t/is (re-find #"M1 Lobby" (ov/mark-label board true)))
      (t/is (not (re-find #"Two palms" (ov/mark-label layer true)))
            "a layer inside says its status alone"))
    (t/is (= (ov/mark-label board false) (ov/mark-label layer false))
          "not chosen, every tag says the status")))

(t/deftest the-board-chosen-goes-without-its-name-on-the-canvas
  (let [board-id (random-uuid)
        objects  {board-id {:id board-id :type :frame :parent-id #uuid "00000000-0000-0000-0000-000000000000"
                            :name "M1 Lobby"}}
        diff-st  {:diff {:changes [{:kind :shape :id board-id :key "board"}]}}]
    (t/is (= "" (get-in (cc/titled-objects {:selected "board"} diff-st objects) [board-id :name])))
    (t/is (= objects (cc/titled-objects {:selected "board" :hidden true} diff-st objects))
          "with the changes hidden there is no tag")
    (t/is (= objects (cc/titled-objects {} diff-st objects)) "nothing chosen")))

;; --- The main action on the entry chosen

(t/deftest a-conflict-is-resolved-not-marked-as-viewed
  (t/is (= :resolve (cc/verdict {:kind :shape :status :conflict :id :floor})))
  (t/is (= :viewed (cc/verdict (change :title)))))
