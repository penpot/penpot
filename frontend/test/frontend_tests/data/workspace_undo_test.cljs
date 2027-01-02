;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-undo-test
  "Tests for the undo groups of commits and history entries, forgetting them
  after a rollback, and merging the changes of an undo transaction."
  (:require
   [app.common.files.changes :as cpc]
   [app.common.files.changes-builder :as pcb]
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.shape :as cts]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.comments :as dcmt]
   [app.main.data.fonts :as df]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence :as dps]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.pages :as dwpg]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.undo :as dwu]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.worker :as mw]
   [app.render-wasm.api :as wasm.api]
   [app.render-wasm.shape :as wasm.shape]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.persistence :as thp]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.tokens.helpers.state :as tohs]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each {:before cthi/reset-idmap!})

(defn- rename-page
  "Commits a page rename, with `params` for `commit-changes`."
  [page-id name & {:as params}]
  (dch/commit-changes (merge {:redo-changes [{:type :mod-page :id page-id :name name}]
                              :undo-changes [{:type :mod-page :id page-id :name "Page 1"}]}
                             params)))

(defn- run-commits
  "Runs `events` on a store of a sample file and calls `check` with the
  undo groups of the commits made and the final state."
  [done events check]
  (let [file   (cthf/sample-file :file1 :page-label :page1)
        store  (ths/setup-store file)
        groups (atom [])
        sub    (->> (ptk/input-stream store)
                    (rx/filter dch/commit?)
                    (rx/subs! #(swap! groups conj (:undo-group (deref %)))))]
    (ths/run-store store done (events (cthf/current-page-id file))
                   (fn [state]
                     (rx/dispose! sub)
                     (check @groups state)))))

;; Scenario: an action commits twice inside one undo transaction (as applying
;; a token to several shapes does). Proves: both commits carry the undo group
;; of the transaction, which its history entry takes too, so a rejected save
;; reverts the whole Ctrl+Z step, not half of it.
(t/deftest commits-inside-a-transaction-share-its-undo-group
  (t/async
    done
    (let [tx       (js/Symbol)
          tx-group (atom nil)
          spy      (ptk/reify ::spy-transaction
                     ptk/EffectEvent
                     (effect [_ state _]
                       (reset! tx-group (get-in state [:workspace-undo :transaction :commit-group]))))]
      (run-commits done
                   (fn [page-id]
                     [(dwu/start-undo-transaction tx)
                      spy
                      (rename-page page-id "A")
                      (rename-page page-id "B")
                      (dwu/commit-undo-transaction tx)])
                   (fn [groups _]
                     (t/is (some? @tx-group) "the transaction has its own group")
                     (t/is (= [@tx-group @tx-group] groups)))))))

;; Scenario: commits made with no transaction open. Proves: each one keeps
;; its own undo group.
(t/deftest commits-outside-a-transaction-get-their-own-undo-group
  (t/async
    done
    (run-commits done
                 (fn [page-id]
                   [(rename-page page-id "A")
                    (rename-page page-id "B")])
                 (fn [groups _]
                   (t/is (= 2 (count (distinct groups))))))))

;; Scenario: inside a transaction, a commit names its undo group (e.g. a
;; component update that also writes the library). Proves: the explicit group
;; is kept.
(t/deftest an-explicit-undo-group-is-kept-inside-a-transaction
  (t/async
    done
    (let [tx    (js/Symbol)
          group (uuid/next)]
      (run-commits done
                   (fn [page-id]
                     [(dwu/start-undo-transaction tx)
                      (rename-page page-id "A" :undo-group group)
                      (dwu/commit-undo-transaction tx)])
                   (fn [groups _]
                     (t/is (= [group] groups)))))))

;; Scenario: a rollback forgets undo groups while a transaction is open, then
;; the transaction commits again. Proves: the later commit keeps the group of
;; the earlier one, so the transaction stays one rollback unit.
(t/deftest a-transaction-keeps-its-undo-group-after-forget-undo-groups
  (t/async
    done
    (let [tx (js/Symbol)]
      (run-commits done
                   (fn [page-id]
                     [(dwu/start-undo-transaction tx)
                      (rename-page page-id "A")
                      (ptk/reify ::forget-the-transaction-group
                        ptk/UpdateEvent
                        (update [_ state]
                          (let [group (get-in state [:workspace-undo :transaction :commit-group])]
                            ;; The transaction holds the first commit, as `append-undo` records it
                            (->> (assoc-in state [:workspace-undo :transaction :undo-groups] #{group})
                                 (ptk/update (dwu/forget-undo-groups #{group} nil))))))
                      (rename-page page-id "B")
                      (dwu/commit-undo-transaction tx)])
                   (fn [[first-group second-group :as groups] _]
                     (t/is (= 2 (count groups)))
                     (t/is (some? first-group))
                     (t/is (= first-group second-group)))))))

(defn- entry
  [page-id name group]
  {:undo-changes [{:type :mod-page :id page-id :name "Page 1"}]
   :redo-changes [{:type :mod-page :id page-id :name name}]
   :undo-group group
   :tags #{}
   :translation false})

(defn- for-destination
  [entry file-id vern]
  (let [page-id   (:id (first (:redo-changes entry)))
        page-name [file-id :page page-id :name]]
    (assoc entry
           :origins #{[file-id vern (:undo-group entry)]}
           :contributions [(assoc (select-keys entry [:undo-group :undo-changes :redo-changes])
                                  :file-id file-id :file-vern vern
                                  ::dch/undo-footprint {:reads #{} :writes #{page-name} :unproved #{}})])))

;; Scenario: inside one transaction, a commit names another undo group (as a
;; component update does). Proves: the history entry records both groups,
;; so a rollback of either one finds it.
(t/deftest a-transaction-entry-records-every-group-it-holds
  (let [page-id (uuid/next)
        [g1 g2] (repeatedly 2 uuid/next)
        tx      (js/Symbol)
        state   (reduce #(ptk/update %2 %1)
                        {}
                        [(dwu/start-undo-transaction tx)
                         (dwu/append-undo (entry page-id "A" g1) false)
                         (dwu/append-undo (entry page-id "B" g2) false)
                         (dwu/commit-undo-transaction tx)])]
    (t/is (= #{g1 g2} (get-in state [:workspace-undo :items 0 :undo-groups])))))

;; Scenario: a commit stacks onto the last history entry. Proves: the entry
;; records the stacked commit's group too.
(t/deftest a-stacked-commit-adds-its-group-to-the-entry
  (let [page-id (uuid/next)
        [g1 g2] (repeatedly 2 uuid/next)
        state   (reduce #(ptk/update %2 %1)
                        {}
                        [(dwu/append-undo (entry page-id "A" g1) false)
                         (dwu/append-undo (entry page-id "B" g2) true)])]
    (t/is (= 1 (count (get-in state [:workspace-undo :items]))))
    (t/is (= #{g1 g2} (get-in state [:workspace-undo :items 0 :undo-groups])))))

;; Scenario: a commit stacks onto the last history entry. Proves: it takes
;; that entry's undo group, so the commits it starts (e.g. a component sync)
;; inherit it, and one undo reverts the whole action.
(t/deftest a-stacked-commit-takes-the-undo-group-of-its-entry
  (t/async
    done
    (let [group (uuid/next)]
      (run-commits done
                   (fn [page-id]
                     [#(assoc % :workspace-undo {:items [(entry page-id "A" group)] :index 0})
                      (rename-page page-id "B" :stack-undo? true)])
                   (fn [groups _]
                     (t/is (= [group] groups)))))))

;; Scenario: after an undo, the undo index sits below the end of the history
;; when a commit stacks onto it. Proves: the commit takes the group of the
;; entry at the index, where `append-undo` stacks it, not the group of the
;; undone entry at the end.
(t/deftest a-stacked-commit-after-an-undo-takes-the-group-of-the-entry-at-the-index
  (t/async
    done
    (let [[group-a group-b] (repeatedly 2 uuid/next)]
      (run-commits done
                   (fn [page-id]
                     [#(assoc % :workspace-undo {:items [(entry page-id "A" group-a)
                                                         (entry page-id "B" group-b)]
                                                 :index 0})
                      (rename-page page-id "C" :stack-undo? true)])
                   (fn [groups _]
                     (t/is (= [group-a] groups)))))))

;; Scenario: a commit stacks onto an empty undo history. Proves: with no
;; entry to join, it gets a group of its own.
(t/deftest a-stacked-commit-on-an-empty-history-gets-its-own-undo-group
  (t/async
    done
    (run-commits done
                 (fn [page-id]
                   [#(assoc % :workspace-undo {})
                    (rename-page page-id "A" :stack-undo? true)])
                 (fn [[group :as groups] _]
                   (t/is (= 1 (count groups)))
                   (t/is (some? group))))))

;; Scenario: the user edits the font size of a main text, which then resizes
;; itself in its own undo transaction with a stacked commit (`resize-text`).
;; Proves: the resize takes the group of the user's edit, not the one the
;; transaction was opened with. Before, the component sync that the resize
;; starts got a group of its own, and the first Ctrl+Z undid only that sync.
(t/deftest a-stacked-commit-in-an-empty-transaction-takes-the-group-of-its-entry
  (t/async
    done
    (let [group (uuid/next)
          tx    (js/Symbol)]
      (run-commits done
                   (fn [page-id]
                     [#(assoc % :workspace-undo {:items [(entry page-id "A" group)] :index 0})
                      (dwu/start-undo-transaction tx)
                      (rename-page page-id "B" :stack-undo? true)
                      (dwu/commit-undo-transaction tx)])
                   (fn [groups _]
                     (t/is (= [group] groups)))))))

;; Scenario: an open transaction already holds changes when a stacked commit
;; arrives. Proves: the stacked commit joins the transaction and its group,
;; not the group of the last history entry.
(t/deftest a-stacked-commit-in-a-transaction-with-changes-takes-its-group
  (t/async
    done
    (let [[entry-group tx-group] (repeatedly 2 uuid/next)]
      (run-commits done
                   (fn [page-id]
                     (let [held (entry page-id "B" tx-group)]
                       [#(assoc % :workspace-undo
                                {:items       [(entry page-id "A" entry-group)]
                                 :index       0
                                 :transaction (select-keys held [:undo-changes :redo-changes :undo-group])})
                        (rename-page page-id "C" :stack-undo? true)]))
                   (fn [groups _]
                     (t/is (= [tx-group] groups)))))))

;; Scenario: an automatic heal commits with `:stack-undo? true` and
;; `:save-undo? false` (the auto-grow text heals). Proves: it does not take
;; the group of the user's last action, the rollback unit, since it never
;; joins that history entry. Inside an empty transaction it takes the
;; transaction's group.
(t/deftest a-stacked-commit-without-undo-keeps-its-own-undo-group
  (t/async
    done
    (let [group    (uuid/next)
          tx       (js/Symbol)
          tx-group (atom nil)
          spy      (ptk/reify ::spy-heal-transaction
                     ptk/EffectEvent
                     (effect [_ state _]
                       (reset! tx-group (get-in state [:workspace-undo :transaction :commit-group]))))]
      (run-commits done
                   (fn [page-id]
                     [#(assoc % :workspace-undo {:items [(entry page-id "A" group)] :index 0})
                      (rename-page page-id "B" :stack-undo? true :save-undo? false)
                      (dwu/start-undo-transaction tx)
                      spy
                      (rename-page page-id "C" :stack-undo? true :save-undo? false)
                      (dwu/commit-undo-transaction tx)])
                   (fn [[heal-group tx-heal-group] _]
                     (t/is (some? heal-group))
                     (t/is (not= group heal-group))
                     (t/is (= @tx-group tx-heal-group)))))))

(defn- run-edit-resize-and-sync
  "Runs the user's edit of a main text (rename to A), its resize in its own
  undo transaction with a stacked commit (B) and the component sync the
  resize starts (C), which inherits the resize's group. Then runs
  `then-events` and calls `check` with the page id and the final state."
  [done then-events check]
  (let [file       (cthf/sample-file :file1 :page-label :page1)
        page-id    (cthf/current-page-id file)
        store      (ths/setup-store file)
        last-group (atom nil)
        sub        (->> (ptk/input-stream store)
                        (rx/filter dch/commit?)
                        (rx/subs! #(reset! last-group (:undo-group (deref %)))))
        tx         (js/Symbol)
        ;; The component sync: commits with the group of the commit it
        ;; follows, as `components-changed` does
        sync       (ptk/reify ::sync
                     ptk/WatchEvent
                     (watch [_ _ _]
                       (rx/of (rename-page page-id "C"
                                           :undo-changes [{:type :mod-page :id page-id :name "B"}]
                                           :undo-group @last-group))))]
    (ths/run-store store done
                   (concat [(tohs/watch-undo-stack)
                            (rename-page page-id "A")
                            (dwu/start-undo-transaction tx)
                            (rename-page page-id "B"
                                         :undo-changes [{:type :mod-page :id page-id :name "A"}]
                                         :stack-undo? true)
                            (dwu/commit-undo-transaction tx)
                            sync]
                           then-events)
                   (fn [state]
                     (rx/dispose! sub)
                     (check page-id state)))))

;; Scenario: the user edits a main text; the text resizes itself in its own
;; undo transaction with a stacked commit, and that resize starts a component
;; sync that inherits the resize's group. Proves: one Ctrl+Z reverts the
;; edit, the resize and the sync. Before, the sync was an undo entry of its
;; own and the first Ctrl+Z undid only the sync.
(t/deftest one-undo-reverts-an-edit-its-stacked-resize-and-their-sync
  (t/async
    done
    (run-edit-resize-and-sync done
                              [dwu/undo]
                              (fn [page-id state]
                                (t/is (= 2 (count (get-in state [:workspace-undo :items]))))
                                (t/is (= -1 (get-in state [:workspace-undo :index])))
                                (t/is (= "Page 1" (:name (dsh/lookup-page state page-id))))))))

;; Scenario: the same action as above is undone and then redone. Proves: one
;; redo restores the edit, the resize and the sync together.
(t/deftest one-redo-restores-an-edit-its-stacked-resize-and-their-sync
  (t/async
    done
    (run-edit-resize-and-sync done
                              [dwu/undo dwu/redo]
                              (fn [page-id state]
                                (t/is (= 1 (get-in state [:workspace-undo :index])))
                                (t/is (= "C" (:name (dsh/lookup-page state page-id))))))))

;; Scenario: an ungroup commits (g1), the layout update after it stacks onto
;; its entry with a group of its own (g2), and the component sync that update
;; causes commits later under g2 without stacking. Proves: the sync joins the
;; same entry, so one Ctrl+Z undoes all three; a separate entry under g2
;; would be undone alone, as undo walks entries by their own group.
(t/deftest a-delayed-commit-joins-the-entry-its-group-was-stacked-into
  (let [page-id (uuid/next)
        [g1 g2] (repeatedly 2 uuid/next)
        state   (reduce #(ptk/update %2 %1)
                        {}
                        [(dwu/append-undo (entry page-id "A" g1) false)
                         (dwu/append-undo (entry page-id "B" g2) true)
                         (dwu/append-undo (entry page-id "C" g2) false)])]
    (t/is (= 1 (count (get-in state [:workspace-undo :items]))))
    (t/is (= ["A" "B" "C"] (mapv :name (get-in state [:workspace-undo :items 0 :redo-changes]))))))

;; Scenario: two commits of one group in a row, without stacking. Proves:
;; they keep separate entries, which undo walks together by their group.
(t/deftest adjacent-commits-of-one-group-keep-their-entries
  (let [page-id (uuid/next)
        g1      (uuid/next)
        state   (reduce #(ptk/update %2 %1)
                        {}
                        [(dwu/append-undo (entry page-id "A" g1) false)
                         (dwu/append-undo (entry page-id "B" g1) false)])]
    (t/is (= 2 (count (get-in state [:workspace-undo :items]))))))

;; Scenario: the user presses Ctrl+Z on a page rename. Proves: the commit it
;; makes can be undone (its undo changes redo the rename) and names the index
;; the history moved from, so a rollback can put both back.
(t/deftest an-undo-commit-can-be-undone
  (t/async
    done
    (let [file    (cthf/sample-file :file1 :page-label :page1)
          page-id (cthf/current-page-id file)
          store   (ths/setup-store file)
          commits (atom [])
          sub     (->> (ptk/input-stream store)
                       (rx/filter dch/commit?)
                       (rx/subs! #(swap! commits conj (deref %))))
          item    (for-destination (entry page-id "A" (uuid/next)) (:id file) (:vern file))]
      (ths/run-store store done
                     [(dwu/append-undo item false)
                      dwu/undo]
                     (fn [state]
                       (rx/dispose! sub)
                       (let [[commit] @commits]
                         (t/is (= 1 (count @commits)))
                         (t/is (= (:undo-changes item) (:redo-changes commit)))
                         (t/is (= (:redo-changes item) (:undo-changes commit)))
                         (t/is (= 1 (count (get-in commit [:undo-index :applied]))))
                         (t/is (= -1 (get-in state [:workspace-undo :index])))))))))

;; Forgetting the undo groups of a rollback.

(defn- entry-of-groups
  "An undo entry holding commits of `groups`, the first one naming it."
  [& groups]
  {:undo-group (first groups) :undo-groups (set groups)})

(defn- forget
  "The undo state after forgetting `groups` from `undo-state`."
  [undo-state groups undo-index]
  (:workspace-undo (ptk/update (dwu/forget-undo-groups groups undo-index)
                               {:workspace-undo undo-state})))

(t/deftest forgetting-undo-groups-cuts-the-history-at-the-first-match
  (let [[g1 g2 g3] (repeatedly 3 uuid/next)
        undo       (forget {:items [(entry-of-groups g1) (entry-of-groups g2) (entry-of-groups g3)]
                            :index 2
                            :transaction {:undo-group g3 :undo-changes [{:type :mod-page}]}}
                           #{g2 g3} nil)]
    (t/is (= [g1] (mapv :undo-group (:items undo))))
    (t/is (= 0 (:index undo)))
    (t/is (empty? (get-in undo [:transaction :undo-changes])) "the open transaction is emptied")
    (t/is (= g3 (get-in undo [:transaction :commit-group]))
          "its later commits keep the group of its earlier ones")))

(t/deftest forgetting-undo-groups-matches-any-group-an-entry-holds
  (let [[g1 g2 g3] (repeatedly 3 uuid/next)
        undo       (forget {:items [(entry-of-groups g1) (entry-of-groups g2 g3)] :index 1}
                           #{g3} nil)]
    (t/is (= [g1] (mapv :undo-group (:items undo))))
    (t/is (= 0 (:index undo)))))

(t/deftest forgetting-undo-groups-keeps-the-history-without-a-match
  (let [[g1 g2] (repeatedly 2 uuid/next)
        tx      {:undo-group g2 :undo-groups #{g2} :undo-changes [{:type :mod-page}]}
        undo    (forget {:items [(entry-of-groups g1)] :index 0 :transaction tx}
                        #{(uuid/next)} nil)]
    (t/is (= [g1] (mapv :undo-group (:items undo))))
    (t/is (= 0 (:index undo)))
    (t/is (= tx (:transaction undo)) "an unrelated open transaction stays")))

(t/deftest forgetting-undo-groups-empties-a-transaction-that-holds-one
  (let [[g1 g2] (repeatedly 2 uuid/next)
        tx      {:undo-group g2 :undo-groups #{g2} :undo-changes [{:type :mod-page}]}
        undo    (forget {:items [(entry-of-groups g1)] :index 0 :transaction tx}
                        #{g2} nil)]
    (t/is (= [g1] (mapv :undo-group (:items undo))) "the history stays")
    (t/is (empty? (get-in undo [:transaction :undo-changes])))
    (t/is (= g2 (get-in undo [:transaction :commit-group])))))

(t/deftest forgetting-undo-groups-points-back-to-the-index-of-an-undone-undo
  (let [[g1 g2 g3] (repeatedly 3 uuid/next)
        undo-state {:items [(entry-of-groups g1) (entry-of-groups g2) (entry-of-groups g3)]
                    :index 0}]
    (t/is (= 2 (:index (forget undo-state #{(uuid/next)} 2))))
    (t/is (= 0 (:index (forget undo-state #{g2} 2)))
          "a cut history cannot point past its end")))

(t/deftest replacing-a-library-cuts-a-stacked-action-even-in-redo-history
  (let [consumer (uuid/next)
        library  (uuid/next)
        page-id  (uuid/next)
        [earlier group stacked later] (repeatedly 4 uuid/next)
        add      (fn [state page-id name id file-id vern stack?]
                   (ptk/update (dwu/append-undo (for-destination (entry page-id name id) file-id vern)
                                                stack?)
                               state))
        state    (-> {}
                     (add (uuid/next) "Earlier" earlier consumer 0 false)
                     (add page-id "Start group" group consumer 0 false)
                     (add page-id "Continue group" group consumer 0 false)
                     (add page-id "Update library" stacked library 19 true)
                     (add (uuid/next) "Later" later consumer 0 false))
        with-redo (assoc-in state [:workspace-undo :index] -1)
        cut      (:workspace-undo (dwu/forget-other-file-versions with-redo library 20))]
    (t/is (= [earlier group group later] (mapv :undo-group (get-in state [:workspace-undo :items]))))
    (t/is (= [earlier later] (mapv :undo-group (:items cut))))
    (t/is (= -1 (:index cut)) "the retained entries are still in redo history")))

(t/deftest replacing-a-library-discards-an-open-transaction-without-cutting-unrelated-history
  (let [consumer (uuid/next)
        library  (uuid/next)
        page-id  (uuid/next)
        earlier  (for-destination (entry (uuid/next) "Earlier" (uuid/next)) consumer 0)
        group    (uuid/next)
        edit     (for-destination (entry page-id "Edit library" group) library 19)
        tx       (js/Symbol)
        state    (ptk/update (dwu/append-undo earlier false) {})
        open     (->> state
                      (ptk/update (dwu/start-undo-transaction tx))
                      (ptk/update (dwu/append-undo edit false)))
        cut      (dwu/forget-other-file-versions open library 20)
        closed   (ptk/update (dwu/commit-undo-transaction tx) cut)]
    (t/is (empty? (get-in cut [:workspace-undo :transaction :undo-changes])))
    (t/is (= group (get-in cut [:workspace-undo :transaction :commit-group])))
    (t/is (= (get-in state [:workspace-undo :items]) (get-in closed [:workspace-undo :items]))
          "closing the discarded transaction does not re-add its edits")
    (t/is (= 0 (get-in closed [:workspace-undo :index])))))

(t/deftest replacing-a-library-cuts-an-action-recorded-in-a-closed-transaction
  (let [consumer (uuid/next)
        library  (uuid/next)
        page-id  (uuid/next)
        [g1 g2]  (repeatedly 2 uuid/next)
        local    (for-destination (entry page-id "Consumer" g1) consumer 0)
        external (for-destination (entry page-id "Library" g2) library 19)
        tx       (js/Symbol)
        state    (->> {}
                      (ptk/update (dwu/start-undo-transaction tx))
                      (ptk/update (dwu/append-undo local false))
                      (ptk/update (dwu/append-undo external false))
                      (ptk/update (dwu/commit-undo-transaction tx)))
        cut      (:workspace-undo (dwu/forget-other-file-versions state library 20))]
    (t/is (= 1 (count (get-in state [:workspace-undo :items]))))
    (t/is (= [0 -1] [(count (:items cut)) (:index cut)]))))

(t/deftest replacing-a-library-keeps-history-of-the-installed-version
  (let [library (uuid/next)
        page-id (uuid/next)
        group   (uuid/next)
        tx      (js/Symbol)
        edit    (for-destination (entry page-id "Installed version" group) library 19)
        state   (->> {}
                     (ptk/update (dwu/append-undo edit false))
                     (ptk/update (dwu/start-undo-transaction tx))
                     (ptk/update (dwu/append-undo edit false)))]
    (t/is (= state (dwu/forget-other-file-versions state library 19))
          "unaffected undo and an unaffected open transaction stay intact")))

(defn- scoped-entry
  [group file-id version page-id footprint]
  (-> (for-destination (entry page-id "Name" group) file-id version)
      (assoc-in [:contributions 0 ::dch/undo-footprint] footprint)))

(t/deftest library-replacement-follows-transitive-tree-dependencies-across-the-cursor
  (let [[consumer library other-lib page p q survivor] (repeatedly 7 uuid/next)
        [removed old-edit dependent downstream unrelated other] (repeatedly 6 uuid/next)
        parent   [consumer :page page :object p]
        child    [consumer :page page :object q]
        name     [consumer :page page :object survivor :attr :name]
        db       [(scoped-entry old-edit consumer 0 page {:writes #{(conj parent :attr :name)}})
                  (scoped-entry removed library 19 page {:writes #{[library]}})
                  (scoped-entry removed consumer 0 page {:writes #{parent}})
                  (scoped-entry unrelated consumer 0 page {:writes #{name}})
                  (scoped-entry dependent consumer 0 page {:reads #{(conj parent :tree)} :writes #{child}})
                  (scoped-entry downstream consumer 0 page {:reads #{(conj child :tree)}})
                  (for-destination (entry page "Another library" other) other-lib 0)]
        state    {:workspace-undo {:items db :index 3}}
        compact  (:workspace-undo (dwu/forget-other-file-versions state library 20))]
    (t/is (= [unrelated other] (mapv :undo-group (:items compact))))
    (t/is (= 0 (:index compact)) "the earlier inverse and the dependent redo both disappear")))

(t/deftest a-sync-that-only-writes-the-consumer-still-depends-on-its-library
  (let [[consumer library page changed unrelated] (repeatedly 5 uuid/next)
        [sync edit] (repeatedly 2 uuid/next)
        prefix      [consumer :page page :object]
        db          [(scoped-entry sync consumer 0 page {:reads #{[library]}
                                                         :writes #{(conj prefix changed :attr :name)}})
                     (scoped-entry edit consumer 0 page {:writes #{(conj prefix unrelated :attr :name)}})]
        state       {:workspace-undo {:items db}}
        compact     (:workspace-undo (dwu/forget-other-file-versions state library 20))]
    (t/is (= [edit] (mapv :undo-group (:items compact))))
    (t/is (= 0 (:index compact)) "a missing cursor starts at the last applied entry")))

(t/deftest rollback-translates-the-applied-prefix-after-library-compaction
  (let [[consumer library page generation] (repeatedly 4 uuid/next)
        add       (fn [file-id page-id]
                    (assoc (for-destination (entry page-id "Name" (uuid/next)) file-id 0)
                           :history-id (uuid/next)))
        earlier   (add consumer (uuid/next))
        removed   (add library page)
        later     (add consumer page)
        entries   [earlier removed later]
        state     {:workspace-undo {:items entries :index 0 :history-generation generation}}
        cursor    {:generation generation :applied #{(:history-id earlier) (:history-id removed)}
                   :entries (into #{} (map :history-id) entries)}
        compact   (dwu/forget-other-file-versions state library 20)
        rolled    (ptk/update (dwu/forget-undo-groups #{} cursor) compact)]
    (t/is (= [earlier later] (get-in rolled [:workspace-undo :items])))
    (t/is (= 0 (get-in rolled [:workspace-undo :index])) "the pending rollback does not redo the later entry")))

(t/deftest keeping-an-unrelated-transaction-does-not-change-how-it-closes
  (let [[consumer library lib-page page] (repeatedly 4 uuid/next)
        tx      (js/Symbol)
        old     (for-destination (entry lib-page "Library" (uuid/next)) library 19)
        local   (for-destination (entry page "Design" (uuid/next)) consumer 0)
        state   (->> {}
                     (ptk/update (dwu/append-undo old false))
                     (ptk/update (dwu/start-undo-transaction tx))
                     (ptk/update (dwu/append-undo local false)))
        compact (dwu/forget-other-file-versions state library 20)
        closed  (ptk/update (dwu/commit-undo-transaction tx) compact)]
    (t/is (= (:undo-group local) (get-in closed [:workspace-undo :items 0 :undo-group])))
    (t/is (= 0 (get-in closed [:workspace-undo :index])))))

(defn- linked-history
  []
  (let [file     (-> (cthf/sample-file :design :page-label :shared-page)
                     (cths/add-sample-shape :shared-shape :name "Original"))
        id       (:id file)
        lib      (assoc file :id (uuid/next) :vern 19)
        lib-id   (:id lib)
        page-id  (cthf/current-page-id file)
        store    (ths/setup-store file {:renderer :svg :libraries [lib]})
        group    (uuid/next)
        names    #(mapv (fn [id] (:name (dsh/lookup-page @store id page-id))) [id lib-id])
        index    #(get-in @store [:workspace-undo :index])
        change   (fn [name file-id & {:as opts}]
                   (dch/commit-changes
                    (merge {:file-id file-id :undo-group group
                            :redo-changes [{:type :mod-page :id page-id :name name}]
                            :undo-changes [{:type :mod-page :id page-id :name "Page 1"}]}
                           opts)))]
    {:store store :id id :lib-id lib-id :group group :names names :index index :change change}))

(t/deftest ^:async a-transaction-replays-interleaved-contributions-on-their-own-files
  (let [{:keys [store id lib-id names index change]} (linked-history)
        tx      (js/Symbol)
        applied (atom [])
        requests (atom [])
        sub     (->> (ptk/input-stream store)
                     (rx/filter dch/commit?)
                     (rx/map deref)
                     (rx/filter (complement :save-undo?))
                     (rx/subs! #(swap! applied conj [(:file-id %) (:undo-group %) (names) (index)])))]
    (try
      (await
       (mock/with-mocks*
         {mw/ask! (mock/stub (fn [request] (swap! requests conj request) (rx/empty)))}
         (ptk/emit! store (tohs/watch-undo-stack)
                    (dwu/start-undo-transaction tx :timeout 0)
                    (change "Design first" id)
                    (change "Library" lib-id)
                    (change "Design final" id
                            :undo-changes [{:type :mod-page :id (:current-page-id @store) :name "Design first"}])
                    (dwu/commit-undo-transaction tx))
         (await (async/wait-for-store store #(= 0 (index)) "the transaction is recorded"))
         (t/is (= [[id 0] [lib-id 19] [id 0]]
                  (mapv (juxt :file-id :file-vern) (get-in @store [:workspace-undo :items 0 :contributions]))))
         (reset! requests [])
         (ptk/emit! store dwu/undo)
         (await (async/wait-for #(= 3 (count @applied)) "the replay emits all three commits"))
         (await (async/settle))
         (t/is (= [id lib-id id] (mapv first @applied)))
         (t/is (= 1 (count (into #{} (map second) @applied))) "rollback uses one fresh group")
         (t/is (every? #(= [["Page 1" "Page 1"] -1] (subvec % 2)) @applied)
               "all data and the cursor are already installed at the first publication")
         (t/is (= 2 (count @requests)) "the library does not update the shared page's selection index")
         (ptk/emit! store dwu/redo)
         (await (async/wait-for #(= 6 (count @applied)) "redo publishes once per contribution"))
         (t/is (= ["Design final" "Library"] (names)))
         (t/is (= 0 (index)))))
      (finally
        (rx/dispose! sub)
        (rx/dispose! store)))))

(t/deftest ^:async an-intermediate-history-row-selects-the-end-of-the-whole-action
  (let [{:keys [store id lib-id names index change]} (linked-history)]
    (try
      (ptk/emit! store (tohs/watch-undo-stack)
                 (change "Design" id)
                 (change "Library" lib-id))
      (await (async/wait-for-store store #(= 1 (index)) "the shared action has two rows"))
      (ptk/emit! store dwu/undo)
      (await (async/wait-for-store store #(= -1 (index)) "the whole action can be undone"))
      (let [row (get-in @store [:workspace-undo :items 0 :history-id])]
        (ptk/emit! store (dwu/undo-to-index 0 row))
        (await (async/wait-for-store store #(= 1 (index)) "the click includes both rows"))
        (t/is (= ["Design" "Library"] (names)))
        (ptk/emit! store (dwu/undo-to-index 0 row))
        (await (async/settle))
        (t/is (= ["Design" "Library"] (names)))
        (t/is (= 1 (index))))
      (finally
        (rx/dispose! store)))))

(defn- ^:async with-page-copy-history
  [scenario]
  (let [library  (-> (cthf/sample-file :library)
                     (ctho/add-simple-component :component :main :main-child)
                     (assoc :vern 19))
        file     (-> (cthf/sample-file :design :page-label :independent)
                     (cthf/add-sample-page :copies :name "Copies")
                     (cthc/instantiate-component :component :copy :library library
                                                 :children-labels [:copy-child]))
        lib-id   (:id library)
        restored (assoc library :vern 20 :revn 1)
        store    (ths/setup-store file {:renderer :svg :libraries [library]})
        copies   (cthi/id :copies)
        page-id  (cthi/id :independent)
        reads    (atom [])
        pages    #(:pages (dsh/lookup-file-data @store))
        index    #(get-in @store [:workspace-undo :index])]
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub (fn [cmd params]
                               (case cmd
                                 :get-file
                                 (do (swap! reads conj [(:id params) (::rp/cache (meta params))])
                                     (rx/observe-on :asap (rx/of restored)))
                                 (rx/empty))))
          mw/ask! (mock/stub (constantly (rx/empty)))}
         (ptk/emit! store #(assoc % :current-page-id page-id)
                    (tohs/watch-undo-stack)
                    (dwpg/rename-page page-id "Independent"))
         (await (async/wait-for-store store #(= 0 (index)) "the independent rename is recorded"))
         (await (scenario store copies pages index))
         (let [before (pages)]
           (ptk/emit! store (dps/reconcile-restored-library {:file-id lib-id :vern 20 :revn 1}))
           (await (async/wait-for-store store #(= 20 (get-in @store [:files lib-id :vern]))
                                        "the restored library installs"))
           (t/is (= [[lib-id "no-store"]] @reads))
           (t/is (= before (pages)) "history invalidation does not change the consumer")
           (t/is (= 1 (count (get-in @store [:workspace-undo :items]))))
           (ptk/emit! store dwu/undo)
           (await (async/wait-for-store store #(= -1 (index)) "the independent rename can be undone"))
           (t/is (= before (pages)) "undo does not reinstall the deleted page")
           (ptk/emit! store dwu/redo)
           (await (async/wait-for-store store #(= 0 (index)) "the independent rename can be redone"))
           (ptk/emit! store dwu/redo)
           (await (async/settle))
           (t/is (= before (pages)) "redo does not reinstall the duplicate")
           (t/is (= "Independent" (:name (dsh/lookup-page @store (:id file) page-id)))))))
      (finally (rx/dispose! store)))))

(t/deftest ^:async library-restore-keeps-independent-validated-edits
  (let [library   (-> (cthf/sample-file :library)
                      (ctho/add-simple-component :external :external-main :external-child
                                                 :child-params {:opacity 1})
                      (assoc :revn 0 :vern 0))
        file      (-> (cthf/sample-file :design)
                      (ctho/add-simple-component :local :local-main :local-child
                                                 :child-params {:opacity 1})
                      (cthc/instantiate-component :external :copy :library library
                                                  :children-labels [:copy-child])
                      (cths/add-sample-shape :independent :type :rect :name "Original"))
        file-id   (:id file)
        lib-id    (:id library)
        page-id   (cthf/current-page-id file)
        local     (cthi/id :local-child)
        external  (cthi/id :copy-child)
        other     (cthi/id :independent)
        store     (ths/setup-store file {:renderer :svg :libraries [library]})
        items     #(get-in @store [:workspace-undo :items])
        index     #(get-in @store [:workspace-undo :index])
        opacity   #(thp/shape-attr store file-id page-id local :opacity)
        name      #(thp/shape-name store file-id page-id other)
        edit      (fn [id]
                    (dwsh/update-shapes [id] #(assoc % :opacity 0.5)
                                        {:attrs #{:opacity} :undo-group (uuid/next)}))]
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub (fn [cmd params]
                               (if (= :get-file cmd)
                                 (do (t/is (= lib-id (:id params)))
                                     (rx/observe-on :asap (rx/of (assoc library :vern 1 :revn 1))))
                                 (rx/empty))))
          mw/ask! (mock/stub (constantly (rx/empty)))}
         (ptk/emit! store (tohs/watch-undo-stack)
                    (edit local) (edit external)
                    (dwsh/update-shapes [other] #(assoc % :name "Edited")
                                        {:attrs #{:name} :undo-group (uuid/next)}))
         (await (async/wait-for-store store #(= 2 (index)) "all three actions enter history"))
         (let [[local-entry _ other-entry] (items)
               rows [(:history-id local-entry) (:history-id other-entry)]]
           (t/is (some #(= :validate-shapes (:type %)) (:redo-changes local-entry)))
           (ptk/emit! store dwu/undo)
           (await (async/wait-for-store store #(= 1 (index)) "the independent rename is in the redo suffix"))
           (ptk/emit! store (dps/reconcile-restored-library {:file-id lib-id :vern 1 :revn 1}))
           (await (async/wait-for-store store #(= 1 (get-in @store [:files lib-id :vern]))
                                        "the restored library is installed"))
           (t/is (= rows (mapv :history-id (items))) "only the action that reads the library is removed")
           (t/is (= 0 (index)))
           (when (= rows (mapv :history-id (items)))
             (t/is (some #(= :validate-shapes (:type %)) (:redo-changes (first (items)))))
             (ptk/emit! store dwu/undo)
             (await (async/wait-for-store store #(= -1 (index)) "the local component edit can be undone"))
             (t/is (= [1 "Original"] [(opacity) (name)]))
             (ptk/emit! store dwu/redo)
             (await (async/wait-for-store store #(= 0 (index)) "the local component edit can be redone"))
             (t/is (= [0.5 "Original"] [(opacity) (name)]))
             (ptk/emit! store (dwu/undo-to-index 1 (:history-id other-entry)))
             (await (async/wait-for-store store #(= 1 (index)) "History reaches the independent redo row"))
             (t/is (= [0.5 "Edited"] [(opacity) (name)]))))))
      (finally (rx/dispose! store)))))

(t/deftest ^:async undo-of-a-deleted-page-cannot-reinstall-copies-of-a-replaced-library
  (await
   (with-page-copy-history
     (^:async fn [store copies pages index]
       (ptk/emit! store (dwpg/delete-page copies))
       (await (async/wait-for-store store #(= 1 (index)) "the page deletion is recorded"))
       (t/is (not-any? #{copies} (pages)))
       (let [entry (get-in @store [:workspace-undo :items 1])]
         (t/is (= [:del-page] (mapv :type (:redo-changes entry))))
         (t/is (= copies (get-in entry [:undo-changes 0 :page :id]))))))))

(t/deftest ^:async redo-of-a-duplicated-page-cannot-reinstall-copies-of-a-replaced-library
  (await
   (with-page-copy-history
     (^:async fn [store copies pages index]
       (ptk/emit! store (dwpg/duplicate-page copies))
       (await (async/wait-for-store store #(= 1 (index)) "the duplicated page is recorded"))
       (t/is (= 3 (count (pages))))
       (let [entry (get-in @store [:workspace-undo :items 1])]
         (t/is (= [:del-page] (mapv :type (:undo-changes entry))))
         (t/is (= (last (pages)) (get-in entry [:redo-changes 0 :page :id]))))
       (ptk/emit! store dwu/undo)
       (await (async/wait-for-store store #(= 0 (index)) "the duplicate is undone"))
       (t/is (= 2 (count (pages))))))))

(defn- file-with-copy
  [child-labels]
  (-> (cthf/sample-file :design)
      (ctho/add-component-with-many-children :component :main child-labels)
      (cthc/instantiate-component :component :copy)))

(defn- ^:async check-deleted-copy-replay
  [child-labels]
  (let [file    (file-with-copy child-labels)
        store   (ths/setup-store file {:renderer :svg})
        copy-id (cthi/id :copy)
        tree    #(let [objects (dsh/lookup-page-objects @store)
                       root    (get objects copy-id)]
                   (when root
                     [(select-keys root [:shapes :component-id :component-file :shape-ref :parent-id :frame-id])
                      (mapv (fn [id] (select-keys (get objects id) [:id :shape-ref :parent-id :frame-id]))
                            (:shapes root))
                      (get-in objects [(:parent-id root) :shapes])]))
        before  (tree)
        index   #(get-in @store [:workspace-undo :index])
        commits (atom [])
        sub     (->> (ptk/input-stream store)
                     (rx/filter dch/commit?)
                     (rx/subs! #(swap! commits conj [(index) (tree) @%])))]
    (try
      (await
       (mock/with-mocks*
         {mw/ask! (mock/stub (constantly (rx/empty)))}
         (ptk/emit! store (tohs/watch-undo-stack) (dwsh/delete-shapes #{copy-id}))
         (await (async/wait-for-store store #(= 0 (index)) "the deletion is in History"))
         (t/is (nil? (tree)))
         (let [row (first (get-in @store [:workspace-undo :items]))]
           (ptk/emit! store dwu/undo)
           (await (async/wait-for #(= 2 (count @commits)) "undo publishes the restored copy"))
           (t/is (= [-1 before] (subvec (peek @commits) 0 2)))
           (t/is (= (:undo-changes row) (:redo-changes (get-in @commits [1 2]))))
           (ptk/emit! store dwu/redo)
           (await (async/wait-for #(= 3 (count @commits)) "redo publishes the deletion"))
           (t/is (= [0 nil] (subvec (peek @commits) 0 2)))
           (ptk/emit! store (dwu/undo-to-index -1))
           (await (async/wait-for #(= 4 (count @commits)) "History publishes the restored copy"))
           (t/is (= [-1 before] (subvec (peek @commits) 0 2)))
           (ptk/emit! store (dwu/undo-to-index 0 (:history-id row)))
           (await (async/wait-for #(= 5 (count @commits)) "History publishes the deletion by identity"))
           (t/is (= [0 nil] (subvec (peek @commits) 0 2))))))
      (finally
        (rx/dispose! sub)
        (rx/dispose! store)))))

(t/deftest ^:async undo-of-a-copy-with-one-child-accepts-the-redundant-copy-move
  (await (check-deleted-copy-replay [:child])))

(t/deftest ^:async undo-of-a-copy-with-several-children-restores-the-exact-order
  (await (check-deleted-copy-replay [:child-a :child-b :child-c])))

(t/deftest ^:async redo-of-an-unsatisfied-copy-reorder-publishes-nothing
  (let [file    (file-with-copy [:child-a :child-b :child-c])
        store   (ths/setup-store file {:renderer :svg})
        file-id (:id file)
        page-id (cthf/current-page-id file)
        copy-id (cthi/id :copy)
        objects #(dsh/lookup-page-objects @store)
        root    (get (objects) copy-id)
        child   (first (:shapes root))
        index   #(get-in @store [:workspace-undo :index])
        name    #(:name (dsh/lookup-page @store file-id page-id))
        change  (fn [index] {:type :mov-objects :page-id page-id :parent-id copy-id
                             :shapes [child] :index index})
        link    (fn [ref] (dch/rebase-commits file-id {:remote [(thp/set-attr page-id copy-id :shape-ref ref)]}))]
    (try
      (await
       (mock/with-mocks*
         {mw/ask! (mock/stub (constantly (rx/empty)))
          st/ongoing-tasks (atom #{})}
         (ptk/emit! store (dps/initialize-persistence) (tohs/watch-undo-stack) (link nil))
         (ptk/emit! store
                    (rename-page page-id "Edited"
                                 :redo-changes [{:type :mod-page :id page-id :name "Edited"} (change 3)]
                                 :undo-changes [(change 0) {:type :mod-page :id page-id :name (name)}]))
         (await (async/wait-for-store store #(= 0 (index)) "the unrestricted reorder is recorded"))
         (t/is (not= (:shapes root) (get-in (objects) [copy-id :shapes])))
         (ptk/emit! store dwu/undo)
         (await (async/wait-for-store store #(= -1 (index)) "undo restores the original order"))
         (t/is (= (:shapes root) (get-in (objects) [copy-id :shapes])))
         (ptk/emit! store (link (:shape-ref root)))
         (await (async/wait-for-store store #(= (:shape-ref root) (get-in (objects) [copy-id :shape-ref]))
                                      "the parent is a copy again"))
         (let [before  (dsh/lookup-file-data @store)
               pending #(select-keys (:persistence @store) [:buffer :queue :index])
               queue   (pending)]
           (t/is (seq (:buffer queue)) "the preceding commits reached persistence")
           (ptk/emit! store dwu/redo)
           (await (async/settle))
           (t/is (= before (dsh/lookup-file-data @store)))
           (t/is (= -1 (index)))
           (t/is (= queue (pending))))))
      (finally (rx/dispose! store)))))

(defn- rename-shape
  [file-id page-id shape-id from to group]
  (dch/commit-changes {:file-id file-id :undo-group group
                       :redo-changes [(thp/rename page-id shape-id to)]
                       :undo-changes [(thp/rename page-id shape-id from)]}))

(defn- ^:async check-replay-with-missing-object
  [navigation]
  (let [{:keys [store id lib-id group index]} (linked-history)
        page-id  (:current-page-id @store)
        shape-id (cthi/id :shared-shape)
        effects  (atom [])
        sub      (->> (ptk/input-stream store)
                      (rx/filter dch/commit?)
                      (rx/subs! #(swap! effects conj [:commit (:id @%)])))
        record   (fn [effect] (fn [& _] (swap! effects conj effect) nil))
        data     #(mapv (partial dsh/lookup-file-data @store) [id lib-id])]
    (try
      (await
       (mock/with-mocks*
         {mw/ask! (mock/stub (fn [request] (swap! effects conj request) (rx/empty)))
          wasm.api/initialized? (mock/stub (constantly true))
          wasm.api/process-objects (mock/stub (record :wasm-objects))
          wasm.api/request-render (mock/stub (record :wasm-render))
          wasm.shape/process-shape-changes! (mock/stub (record :wasm-shapes))}
         ;; Undo/History replay newest first; redo replays oldest first.
         (ptk/emit! store (tohs/watch-undo-stack))
         (doseq [target (if (= navigation dwu/redo) [id lib-id] [lib-id id])]
           (ptk/emit! store (rename-shape target page-id shape-id "Original" "Edited" group)))
         (await (async/wait-for-store store #(= 1 (index)) "the two files' edits are recorded"))
         (when (= navigation dwu/redo)
           (ptk/emit! store dwu/undo)
           (await (async/wait-for-store store #(= -1 (index)) "the two files' edits are undone")))
         (ptk/emit! store (dch/rebase-commits lib-id {:remote [{:type :del-obj :page-id page-id :id shape-id}]})
                    #(-> %
                         (update :features conj "render-wasm/v1")
                         (assoc-in [:workspace-local :selected] #{shape-id})))
         (await (async/wait-for-store store #(nil? (thp/shape-name store lib-id page-id shape-id))
                                      "a peer deletes the library shape on the same version"))
         (await (async/settle))
         (let [before (data)
               cursor (index)]
           (reset! effects [])
           (ptk/emit! store navigation)
           (await (async/settle))
           (t/is (= before (data)))
           (t/is (= cursor (index)))
           (t/is (= #{shape-id} (get-in @store [:workspace-local :selected])))
           (t/is (= 19 (get-in @store [:files lib-id :vern])))
           (t/is (empty? @effects)))))
      (finally
        (rx/dispose! sub)
        (rx/dispose! store)))))

(t/deftest ^:async undo-cannot-apply-one-file-when-a-peer-deleted-the-other-target
  (await (check-replay-with-missing-object dwu/undo)))

(t/deftest ^:async redo-cannot-apply-one-file-when-a-peer-deleted-the-other-target
  (await (check-replay-with-missing-object dwu/redo)))

(t/deftest ^:async history-cannot-apply-one-file-when-a-peer-deleted-the-other-target
  (await (check-replay-with-missing-object (dwu/undo-to-index -1))))

(t/deftest ^:async redo-cannot-reparent-an-inserted-object-to-root-when-its-parent-is-gone
  (let [file     (-> (cthf/sample-file :design)
                     (ctho/add-frame-with-child :board :child))
        store    (ths/setup-store file {:renderer :svg})
        page-id  (cthf/current-page-id file)
        parent   (cthi/id :board)
        shape-id (uuid/next)
        shape    (cts/setup-shape {:id shape-id :type :rect :parent-id parent :frame-id parent})
        index    #(get-in @store [:workspace-undo :index])]
    (try
      (ptk/emit! store (tohs/watch-undo-stack)
                 (dch/commit-changes
                  {:redo-changes [{:type :add-obj :page-id page-id :id shape-id :obj shape
                                   :parent-id parent :frame-id parent}]
                   :undo-changes [{:type :del-obj :page-id page-id :id shape-id}]}))
      (await (async/wait-for-store store #(= 0 (index)) "the insertion is recorded"))
      (ptk/emit! store dwu/undo)
      (await (async/wait-for-store store #(= -1 (index)) "the insertion is undone"))
      (ptk/emit! store (dch/rebase-commits (:id file) {:remote [{:type :del-obj :page-id page-id :id parent}]}))
      (await (async/wait-for-store store #(nil? (get (dsh/lookup-page-objects @store) parent)) "the parent is gone"))
      (ptk/emit! store dwu/redo)
      (await (async/settle))
      (t/is (nil? (get (dsh/lookup-page-objects @store) shape-id)))
      (t/is (= -1 (index)))
      (finally (rx/dispose! store)))))

(t/deftest ^:async redo-cannot-apply-part-of-an-action-when-a-move-would-create-a-cycle
  (let [file (-> (cthf/sample-file :design)
                 (ctho/add-frame :moving)
                 (ctho/add-frame :destination))
        store (ths/setup-store file {:renderer :svg})
        file-id (:id file)
        page-id (cthf/current-page-id file)
        moving (cthi/id :moving)
        destination (cthi/id :destination)
        index #(get-in @store [:workspace-undo :index])
        name-of #(:name (dsh/lookup-page @store file-id page-id))
        original (name-of)
        move (fn [shape-id parent-id]
               {:type :mov-objects :page-id page-id :parent-id parent-id :shapes [shape-id]})
        rename (fn [name] {:type :mod-page :id page-id :name name})]
    (try
      (ptk/emit! store (tohs/watch-undo-stack)
                 (dch/commit-changes {:redo-changes [(rename "Edited") (move moving destination)]
                                      :undo-changes [(move moving uuid/zero) (rename original)]}))
      (await (async/wait-for-store store #(= 0 (index)) "the original move is recorded"))
      (ptk/emit! store dwu/undo)
      (await (async/wait-for-store store #(= -1 (index)) "undo returns both frames to the root"))
      (ptk/emit! store (dch/rebase-commits file-id {:remote [(move destination moving)]}))
      (t/is (= moving (:parent-id (get (dsh/lookup-page-objects @store) destination))))
      (ptk/emit! store dwu/redo)
      (await (async/settle))
      (t/is (= original (name-of)) "the page rename is just as ineligible as the move")
      (t/is (= -1 (index)))
      (finally (rx/dispose! store)))))

(t/deftest ^:async redo-can-modify-a-shape-inserted-earlier-in-the-same-batch
  (let [{:keys [store id group index]} (linked-history)
        page-id  (:current-page-id @store)
        shape-id (uuid/next)
        shape    (cts/setup-shape {:id shape-id :type :rect :name "Inserted"
                                   :parent-id uuid/zero :frame-id uuid/zero})]
    (try
      (ptk/emit! store (tohs/watch-undo-stack)
                 (dch/commit-changes
                  {:undo-group group
                   :redo-changes [{:type :add-obj :page-id page-id :id shape-id :obj shape
                                   :parent-id uuid/zero :frame-id uuid/zero}]
                   :undo-changes [{:type :del-obj :page-id page-id :id shape-id}
                                  {:type :reg-objects :page-id page-id :shapes [shape-id]}]})
                 (rename-shape id page-id shape-id "Inserted" "Renamed" group))
      (await (async/wait-for-store store #(= 1 (index)) "both edits are recorded"))
      (ptk/emit! store dwu/undo)
      (await (async/wait-for-store store #(= -1 (index)) "registration after deletion stays valid"))
      (ptk/emit! store dwu/redo)
      (await (async/wait-for-store store #(= 1 (index)) "the full batch can be redone"))
      (t/is (= "Renamed" (thp/shape-name store id page-id shape-id)))
      (finally (rx/dispose! store)))))

(t/deftest ^:async an-idempotent-assignment-can-still-undo-the-other-destination
  (let [{:keys [store id lib-id group index]} (linked-history)
        page-id  (:current-page-id @store)
        shape-id (cthi/id :shared-shape)]
    (try
      (ptk/emit! store (tohs/watch-undo-stack)
                 (rename-shape lib-id page-id shape-id "Original" "Library" group)
                 (rename-shape id page-id shape-id "Original" "Design" group))
      (await (async/wait-for-store store #(= 1 (index)) "both edits are recorded"))
      (ptk/emit! store (dch/rebase-commits lib-id {:remote [(thp/rename page-id shape-id "Original")]}))
      (await (async/wait-for-store store #(= "Original" (thp/shape-name store lib-id page-id shape-id))
                                   "the peer already installed the undo value"))
      (ptk/emit! store dwu/undo)
      (await (async/wait-for-store store #(= -1 (index)) "the valid assignment did not block undo"))
      (t/is (= "Original" (thp/shape-name store id page-id shape-id)))
      (finally (rx/dispose! store)))))

(defn- ^:async check-trimming-a-multi-file-action
  [rows]
  (let [{:keys [store id lib-id names index change group]} (linked-history)
        page-id (:current-page-id @store)
        items   #(get-in @store [:workspace-undo :items])
        n       (- 51 rows)
        base    (if (= rows 2) "Design" "Final")]
    (try
      (ptk/emit! store (tohs/watch-undo-stack) (change "Design" id) (change "Library" lib-id))
      (when (= rows 3)
        (ptk/emit! store (change base id :undo-changes [{:type :mod-page :id page-id :name "Design"}])))
      (await (async/wait-for-store store #(= rows (count (items))) "the action has all its rows"))
      (let [removed-id (:history-id (first (items)))
            rename     #(str "Independent " %)]
        (doseq [i (range n)]
          (ptk/emit! store
                     (change (rename i) id :undo-group (uuid/next)
                             :undo-changes [{:type :mod-page :id page-id
                                             :name (if (zero? i) base (rename (dec i)))}])))
        (await (async/wait-for-store store #(= [(rename (dec n)) "Library"] (names))
                                     "all independent edits applied"))
        (await (async/settle))
        (t/is (= n (count (items))))
        (t/is (= (dec n) (index)))
        (let [survivor-id (:history-id (first (items)))]
          (ptk/emit! store (dwu/undo-to-index 0 removed-id))
          (await (async/settle))
          (t/is (= (dec n) (index)) "the cut row cannot use a survivor's index")
          (ptk/emit! store (dwu/undo-to-index 0 survivor-id))
          (await (async/wait-for-store store #(= 0 (index)) "History can select the first survivor"))
          (t/is (= [(rename 0) "Library"] (names)))
          (ptk/emit! store dwu/undo)
          (await (async/settle))
          (t/is (= -1 (index)))
          (t/is (= [base "Library"] (names)) "undo stops after the discarded action")
          (ptk/emit! store dwu/redo)
          (await (async/wait-for-store store #(>= (index) 0) "the first survivor can be redone"))
          (t/is (= [(rename 0) "Library"] (names))))
        ;; A delayed producer still names the original local action explicitly.
        (ptk/emit! store (change "Derived" lib-id ::dch/undo-origin group))
        (await (async/wait-for-store store #(= "Derived" (second (names))) "the late data is accepted"))
        (await (async/settle))
        (t/is (= n (count (items))))
        (t/is (= 0 (index))))
      (finally (rx/dispose! store)))))

(t/deftest ^:async trimming-two-rows-leaves-forty-nine-complete-actions
  (await (check-trimming-a-multi-file-action 2)))

(t/deftest ^:async trimming-three-rows-leaves-forty-eight-complete-actions
  (await (check-trimming-a-multi-file-action 3)))

(t/deftest ^:async replay-renders-only-the-open-file-with-coincident-page-and-shape-ids
  (let [{:keys [store id lib-id group index]} (linked-history)
        page-id  (:current-page-id @store)
        shape-id (uuid/next)
        entry    (fn [file-id vern name]
                   (let [shape (cts/setup-shape {:id shape-id :type :rect :name name
                                                 :parent-id uuid/zero :frame-id uuid/zero})]
                     (for-destination
                      {:undo-group group :tags #{} :translation false
                       :redo-changes [{:type :add-obj :id shape-id :obj shape :page-id page-id
                                       :parent-id uuid/zero :frame-id uuid/zero}]
                       :undo-changes [{:type :del-obj :id shape-id :page-id page-id}]}
                      file-id vern)))
        renders  (atom [])]
    (try
      (ptk/emit! store (dwu/append-undo (entry id 0 "Design object") false)
                 (dwu/append-undo (entry lib-id 19 "Library object") false)
                 #(assoc-in % [:workspace-undo :index] -1))
      (await
       (mock/with-mocks*
         {wasm.api/initialized?    (mock/stub (constantly true))
          wasm.api/process-objects  (mock/stub (fn [shapes _objects] (swap! renders conj (mapv :name shapes))))
          wasm.api/request-render   (mock/stub (constantly nil))
          wasm.shape/process-shape-changes! (mock/stub (constantly nil))
          mw/ask!                   (mock/stub (constantly (rx/empty)))}
         (ptk/emit! store #(update % :features conj "render-wasm/v1") dwu/redo)
         (await (async/wait-for-store store #(= 1 (index)) "both files have replayed the insertion"))
         (await (async/settle))
         (t/is (= [["Design object"]] @renders) "library structure never reaches the open renderer")
         (t/is (= "Design object" (get-in (dsh/lookup-page-objects @store id page-id) [shape-id :name])))
         (t/is (= "Library object" (get-in (dsh/lookup-page-objects @store lib-id page-id) [shape-id :name])))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async a-late-contribution-to-the-current-action-retains-its-library-origin
  (let [{:keys [store id lib-id group index change]} (linked-history)]
    (try
      (ptk/emit! store (tohs/watch-undo-stack) (dwu/start-action group) (change "Design" id)
                 (dwu/finish-action group {:late? true}) (change "Library" lib-id))
      (await (async/wait-for-store store
                                   #(= 2 (count (get-in @store [:workspace-undo :items 0 :contributions])))
                                   "the late change joins the original entry"))
      (t/is (= #{[id 0 group] [lib-id 19 group]} (get-in @store [:workspace-undo :items 0 :origins])))
      (ptk/emit! store #(dwu/forget-other-file-versions % lib-id 20))
      (await (async/wait-for-store store #(= -1 (index)) "the late library write invalidates the whole action"))
      (t/is (empty? (get-in @store [:workspace-undo :items])))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async a-failure-preparing-the-second-target-does-not-apply-the-first
  (let [{:keys [store id lib-id names index change]} (linked-history)
        process  cpc/process-changes
        seen     (atom 0)
        lib-data #(dsh/lookup-file-data @store lib-id)
        sub      (->> (ptk/input-stream store)
                      (rx/filter dch/commit?)
                      (rx/map deref)
                      (rx/filter (complement :save-undo?))
                      (rx/subs! (fn [_] (swap! seen inc))))]
    (try
      (ptk/emit! store (tohs/watch-undo-stack) (change "Library" lib-id) (change "Design" id))
      (await (async/wait-for-store store #(= 1 (index)) "both edits are recorded"))
      (await
       (mock/with-mocks*
         {cpc/process-changes (mock/stub (fn [data changes verify? libraries admit?]
                                           (if (identical? data (lib-data))
                                             (throw (js/Error. "Cannot prepare the library edit"))
                                             (process data changes verify? libraries admit?))))}
         (ptk/emit! store dwu/undo)
         (await (async/settle))
         (t/is (= ["Design" "Library"] (names)))
         (t/is (= 1 (index)))
         (t/is (zero? @seen))))
      (finally
        (rx/dispose! sub)
        (rx/dispose! store)))))

(t/deftest ^:async a-restore-demand-between-preparation-and-admission-blocks-the-entire-replay
  (let [{:keys [store id lib-id names index change]} (linked-history)
        collected (atom [])
        sub       (->> (ptk/input-stream store)
                       (rx/filter dch/commit?)
                       (rx/map deref)
                       (rx/filter (complement :save-undo?))
                       (rx/subs! #(swap! collected conj %)))]
    (try
      (ptk/emit! store (tohs/watch-undo-stack) (change "Library" lib-id) (change "Design" id))
      (await (async/wait-for-store store #(= 1 (index)) "the action is recorded"))
      (let [state @store
            link  (get-in state [:files lib-id :library-link-id])
            value (atom nil)]
        (rx/subs! #(reset! value %) (ptk/watch dwu/undo state (rx/empty)))
        (t/is (ptk/type? ::dch/replay-undo @value) "the replay is already prepared")
        (ptk/emit! store #(assoc-in % [:persistence :library-restores lib-id]
                                    {:library-consumer id
                                     :load-id (:workspace-load-id state)
                                     :library-link-id link :vern 20})
                   @value)
        (await (async/settle))
        (t/is (= 19 (get-in @store [:files lib-id :vern])))
        (t/is (= ["Design" "Library"] (names)))
        (t/is (= 1 (index)))
        (t/is (empty? @collected)))
      (finally
        (rx/dispose! sub)
        (rx/dispose! store)))))

(defn- ^:async check-changed-library-at-replay-admission
  [attr value]
  (let [{:keys [store id lib-id names index change]} (linked-history)
        replay (atom nil)]
    (try
      (ptk/emit! store (tohs/watch-undo-stack) (change "Library" lib-id) (change "Design" id))
      (await (async/wait-for-store store #(= 1 (index)) "the action is recorded"))
      (rx/subs! #(reset! replay %) (ptk/watch dwu/undo @store (rx/empty)))
      (t/is (ptk/type? ::dch/replay-undo @replay))
      (ptk/emit! store #(assoc-in % (into [:files lib-id] attr) value) @replay)
      (await (async/settle))
      (t/is (= ["Design" "Library"] (names)))
      (t/is (= 1 (index)))
      (finally (rx/dispose! store)))))

(t/deftest ^:async replay-rechecks-the-library-link-after-preparation
  (await (check-changed-library-at-replay-admission [:library-link-id] (uuid/next))))

(t/deftest ^:async replay-rechecks-the-library-permission-after-preparation
  (await (check-changed-library-at-replay-admission [:permissions :can-edit] false)))

(t/deftest ^:async replay-rechecks-the-library-version-after-preparation
  (await (check-changed-library-at-replay-admission [:vern] 20)))

(t/deftest ^:async a-waiting-history-click-does-not-reuse-the-index-of-a-removed-action
  (let [{:keys [store id lib-id group names index change]} (linked-history)]
    (try
      (ptk/emit! store (tohs/watch-undo-stack)
                 (change "Library" lib-id)
                 (change "Design" id :undo-group (uuid/next)))
      (await (async/wait-for-store store #(= 1 (index)) "the library and independent rename are recorded"))
      (ptk/emit! store (dwu/start-action group) (dwu/undo-to-index 0))
      (await (async/settle))
      (ptk/emit! store #(dwu/forget-other-file-versions % lib-id 20)
                 (ptk/data-event ::dps/reconciliation-result {}))
      (await (async/settle))
      (t/is (= ["Design" "Library"] (names)) "compaction does not apply edits")
      (t/is (= 0 (index)) "the retained rename remains applied")
      ;; A deferred commit with an invalidated group no longer has a history entry.
      (ptk/emit! store (change "Derived" id :stack-undo? true) (dwu/finish-action group))
      (await (async/wait-for-store store #(= "Derived" (first (names))) "the deferred model change arrives"))
      (t/is (= 1 (count (get-in @store [:workspace-undo :items]))))
      (t/is (= "Design" (get-in @store [:workspace-undo :items 0 :redo-changes 0 :name])))
      (finally
        (rx/dispose! store)))))

;; Scenario: the workspace opens and then reloads twice (a peer's restore,
;; the rollback fallback), each reload running `initialize-workspace` again
;; without leaving the workspace, and each loaded file starting the edit
;; watchers that record undo entries (the file load is mocked, so the test
;; starts them); then one commit is made. Proves: each reload replaces the
;; workspace streams, so the commit adds one undo entry, not one per reload.
(t/deftest ^:async a-workspace-reload-adds-one-undo-entry-per-commit
  (let [file    (cthf/sample-file :file1 :page-label :page1)
        team-id (uuid/next)
        store   (ths/setup-store file {:renderer :svg})
        loaded  (fn [type] (mock/stub (fn [& _] (ptk/data-event type {}))))]
    (await
     (mock/with-mocks*
       {dw/initialize-file             (loaded ::file-requested)
        dcmt/retrieve-comment-threads  (loaded ::threads-requested)
        dcmt/fetch-profiles            (loaded ::profiles-requested)
        df/fetch-fonts                 (loaded ::fonts-requested)}
       (try
         (ptk/emit! store
                    #(assoc % :current-team-id team-id)
                    (dw/initialize-workspace team-id (:id file))
                    (dw/initialize-edit-watchers)
                    (ptk/event ::dw/reload-current-file)
                    (dw/initialize-edit-watchers)
                    (ptk/event ::dw/reload-current-file)
                    (dw/initialize-edit-watchers))
         (await (async/settle))
         (ptk/emit! store (rename-page (cthf/current-page-id file) "Renamed"))
         (await (async/wait-for-store store #(seq (get-in @store [:workspace-undo :items]))
                                      "the commit reaches the undo history"))
         (await (async/settle))
         (t/is (= 1 (count (get-in @store [:workspace-undo :items]))))
         (finally
           (rx/dispose! store)))))))

;; ---- The undo action a late commit belongs to

(defn- history-entry
  "A history entry of the undo groups `groups` that changed the shapes
  `ids`."
  [groups ids]
  {:undo-group (first groups)
   :undo-groups (set groups)
   :redo-changes (mapv (fn [id] {:type :mod-obj :id id :operations []}) ids)
   :undo-changes []})

(defn- undo-state
  [undo]
  {:workspace-undo undo})

(t/deftest the-newest-action-that-changed-the-shapes-is-picked
  ;; Fresh groups each time: a choice made from a set of groups would
  ;; pick the older action in some runs
  (dotimes [_ 20]
    (let [shape-id (uuid/next)
          older    (uuid/next)
          newer    (uuid/next)
          state    (undo-state {:items [(history-entry [older] [shape-id])
                                        (history-entry [newer] [shape-id])]
                                :index 1
                                :actions #{older newer}})]
      (t/is (= newer (dch/action-undo-group state #{shape-id}))))))

(t/deftest an-older-action-is-picked-when-the-newer-did-not-change-the-shapes
  (let [shape-id (uuid/next)
        older    (uuid/next)
        newer    (uuid/next)
        state    (undo-state {:items [(history-entry [older] [shape-id])
                                      (history-entry [newer] [(uuid/next)])
                                      (history-entry [(uuid/next)] [(uuid/next)])]
                              :index 2
                              :actions #{older newer}})]
    (t/is (= older (dch/action-undo-group state #{shape-id}))
          "edits on other shapes made since do not count")))

(t/deftest an-edit-made-since-on-the-same-shapes-is-seen-at-any-depth
  (let [shape-id (uuid/next)
        action   (uuid/next)
        state    (undo-state {:items [(history-entry [action] [shape-id])
                                      (history-entry [(uuid/next)] [shape-id])
                                      (history-entry [(uuid/next)] [(uuid/next)])]
                              :index 2
                              :actions #{action}})]
    (t/is (nil? (dch/action-undo-group state #{shape-id}))
          "an edit two entries back on the same shape is newer than the action")))

(t/deftest an-undone-action-is-not-picked
  (let [shape-id (uuid/next)
        action   (uuid/next)
        before   (uuid/next)
        state    (undo-state {:items [(history-entry [before] [shape-id])
                                      (history-entry [action] [shape-id])]
                              :index 0
                              :actions #{action}})]
    (t/is (nil? (dch/action-undo-group state #{shape-id})))))

(t/deftest a-late-action-is-picked-like-a-pending-one
  (let [shape-id (uuid/next)
        action   (uuid/next)
        state    (undo-state {:items [(history-entry [action] [shape-id])]
                              :index 0
                              :late-actions #{action}})]
    (t/is (= action (dch/action-undo-group state #{shape-id})))))

;; --- Merging the changes of a transaction

(defn- text-file
  "A file with the texts :text-a and :text-b, both reading \"Hello\"."
  []
  (-> (cthf/sample-file :file1 :page-label :page1)
      (ctho/add-text :text-a "Hello")
      (ctho/add-text :text-b "Hello")))

(defn- copy-text-file
  "A file with a component whose main has a text, and a copy of it whose
  text is :copy-text."
  []
  (-> (cthf/sample-file :file1 :page-label :page1)
      (ctho/add-frame-with-text :main-root :main-text "Hello")
      (cthc/make-component :component :main-root)
      (cthc/instantiate-component :component :copy-root :children-labels [:copy-text])))

(defn- get-shape
  [file label]
  (cths/get-shape-by-id file (cthi/id label)))

(defn- text-content
  "The content of the text `label` changed to read `text`."
  [file label text]
  (txt/change-text (:content (get-shape file label)) text))

(defn- commit-attrs
  "Sets `attrs` on the shape `label` of `file` as `dwsh/update-shapes` does.
  Returns the file after the change and the undo entry of that commit."
  [file label attrs & {:as options}]
  (let [page    (cthf/current-page file)
        changes (-> (pcb/empty-changes nil (:id page))
                    (pcb/with-objects (:objects page))
                    (pcb/update-shapes [(cthi/id label)] #(merge % attrs) options))]
    [(update file :data cpc/process-changes (:redo-changes changes))
     (for-destination {:undo-changes (vec (:undo-changes changes))
                       :redo-changes (:redo-changes changes)
                       :undo-group   (uuid/next)
                       :tags         #{}
                       :translation  false}
                      (:id file) (:vern file))]))

(defn- run-transaction
  "Runs `commits` (each `[file -> [file entry]]`) in one undo transaction.
  Returns the resulting file, its history entry and the undo entries."
  [file commits]
  (let [tx (js/Symbol)
        [file entries]
        (reduce (fn [[file entries] commit]
                  (let [[file entry] (commit file)]
                    [file (conj entries entry)]))
                [file []]
                commits)
        state (reduce #(ptk/update %2 %1)
                      {}
                      (concat [(dwu/start-undo-transaction tx)]
                              (map #(dwu/append-undo % false) entries)
                              [(dwu/commit-undo-transaction tx)]))]
    [file (get-in state [:workspace-undo :items 0]) entries]))

(defn- apply-changes
  [file changes]
  (update file :data cpc/process-changes changes))

(defn- set-text
  [label text]
  (fn [file]
    (commit-attrs file label {:content (text-content file label text)})))

;; Scenario: a text is edited key by key in one transaction. Proves: the entry
;; holds one change each way, not one per key, and undoes and redoes it all.
(t/deftest consecutive-sets-of-a-shape-become-one-change
  (let [file                   (text-file)
        [edited entry entries] (run-transaction file [(set-text :text-a "Hel")
                                                      (set-text :text-a "Hello W")
                                                      (set-text :text-a "Hello World")])
        undone                 (apply-changes edited (:undo-changes entry))
        redone                 (apply-changes undone (:redo-changes entry))]
    (t/is (= 1 (count (:undo-changes entry))))
    (t/is (= 1 (count (:redo-changes entry))))
    (t/is (= (:content (get-shape file :text-a))
             (:content (get-shape undone :text-a))))
    (t/is (= (:content (get-shape edited :text-a))
             (:content (get-shape redone :text-a))))
    (t/is (= (into #{} (map :undo-group) entries) (:undo-groups entry)))))

(t/deftest merged-transaction-preserves-origins-for-restore
  (let [file-id   (uuid/next)
        add-origin (fn [text]
                     (fn [file]
                       (let [[file entry] ((set-text :text-a text) file)]
                         [file (for-destination entry file-id 19)])))
        [_ entry entries] (run-transaction (text-file) [(add-origin "First")
                                                        (add-origin "Second")])
        state     {:workspace-undo {:items [entry] :index 0}}
        cut       (dwu/forget-other-file-versions state file-id 20)]
    (t/is (= 1 (count (:undo-changes entry))))
    (t/is (= 1 (count (:redo-changes entry))))
    (t/is (= (into #{} (mapcat :origins) entries) (:origins entry)))
    (t/is (empty? (get-in cut [:workspace-undo :items])))))

;; Scenario: a later edit also renames the shape (the editor names a text
;; after its content). Proves: the merged change sets both attributes, and
;; undo restores the name the shape had before.
(t/deftest a-later-set-of-another-attribute-joins-the-change
  (let [file             (text-file)
        name             (:name (get-shape file :text-a))
        [edited entry _] (run-transaction file [(set-text :text-a "Hi")
                                                #(commit-attrs % :text-a {:content (text-content % :text-a "Hi there")
                                                                          :name "Hi there"})])
        undone           (apply-changes edited (:undo-changes entry))]
    (t/is (= 1 (count (:redo-changes entry))))
    (t/is (= #{:content :name} (into #{} (map :attr) (-> entry :redo-changes first :operations))))
    (t/is (= name (:name (get-shape undone :text-a))))
    (t/is (= (:content (get-shape file :text-a))
             (:content (get-shape undone :text-a))))))

(t/deftest sets-of-different-shapes-are-not-merged
  (let [[_ entry _] (run-transaction (text-file) [(set-text :text-a "A")
                                                  (set-text :text-b "B")])]
    (t/is (= 2 (count (:undo-changes entry))))
    (t/is (= 2 (count (:redo-changes entry))))))

;; Only adjacent changes are merged: the edit of :text-b sits between both
;; edits of :text-a.
(t/deftest a-set-of-another-shape-in-between-stops-the-merge
  (let [file             (text-file)
        [edited entry _] (run-transaction file [(set-text :text-a "A")
                                                (set-text :text-b "B")
                                                (set-text :text-a "AA")])
        undone           (apply-changes edited (:undo-changes entry))]
    (t/is (= 3 (count (:redo-changes entry))))
    (t/is (= (:content (get-shape file :text-a))
             (:content (get-shape undone :text-a))))))

(t/deftest a-commit-with-several-changes-is-not-merged
  (let [file        (text-file)
        both        (fn [name]
                      (fn [file]
                        (let [page    (cthf/current-page file)
                              changes (-> (pcb/empty-changes nil (:id page))
                                          (pcb/with-objects (:objects page))
                                          (pcb/update-shapes [(cthi/id :text-a) (cthi/id :text-b)]
                                                             #(assoc % :name name)))]
                          [(apply-changes file (:redo-changes changes))
                           {:undo-changes (vec (:undo-changes changes))
                            :redo-changes (:redo-changes changes)
                            :undo-group   (uuid/next)
                            :tags         #{}
                            :translation  false}])))
        [_ entry _] (run-transaction file [(both "One") (both "Two")])]
    (t/is (= 4 (count (:redo-changes entry))))))

(t/deftest a-change-with-other-operations-is-not-merged
  (let [page-id (uuid/next)
        id      (uuid/next)
        entry   (fn [touched]
                  {:undo-changes [{:type :mod-obj :id id :page-id page-id
                                   :operations [{:type :set-touched :touched nil}]}]
                   :redo-changes [{:type :mod-obj :id id :page-id page-id
                                   :operations [{:type :set-touched :touched touched}]}]
                   :undo-group   (uuid/next)
                   :tags         #{}
                   :translation  false})
        tx      (js/Symbol)
        state   (reduce #(ptk/update %2 %1)
                        {}
                        [(dwu/start-undo-transaction tx)
                         (dwu/append-undo (entry #{:geometry-group}) false)
                         (dwu/append-undo (entry #{:fill-group}) false)
                         (dwu/commit-undo-transaction tx)])]
    (t/is (= 2 (count (get-in state [:workspace-undo :items 0 :redo-changes]))))))

;; Scenario: the same attribute is set once marking the copy as touched and
;; once not. Proves: the changes are kept apart, so each one keeps its flag.
(t/deftest sets-with-different-flags-are-not-merged
  (let [[_ entry _] (run-transaction (text-file)
                                     [(set-text :text-a "A")
                                      #(commit-attrs % :text-a {:content (text-content % :text-a "AA")}
                                                     :ignore-touched true)])]
    (t/is (= 2 (count (:redo-changes entry))))))

;; Scenario: the text of a component copy is edited key by key. Proves: undo
;; leaves the copy as it was, touched marks included.
(t/deftest undoing-merged-sets-restores-the-touched-marks-of-a-copy
  (let [file             (copy-text-file)
        [edited entry _] (run-transaction file [(set-text :copy-text "Hel")
                                                (set-text :copy-text "Hello World")])
        undone           (apply-changes edited (:undo-changes entry))]
    (t/is (seq (:touched (get-shape edited :copy-text))) "the edit marks the copy")
    (t/is (= (:touched (get-shape file :copy-text))
             (:touched (get-shape undone :copy-text))))
    (t/is (= (:content (get-shape file :copy-text))
             (:content (get-shape undone :copy-text))))))

;; Scenario: a copy's text is edited, put back, then undone and redone.
;; Proves: redo marks the copy by the net change only, which is none.
(t/deftest redoing-merged-sets-marks-a-copy-by-the-net-change
  (let [file             (copy-text-file)
        [edited entry _] (run-transaction file [(set-text :copy-text "Hello!")
                                                (set-text :copy-text "Hello")])
        undone           (apply-changes edited (:undo-changes entry))
        redone           (apply-changes undone (:redo-changes entry))]
    (t/is (= (:content (get-shape file :copy-text))
             (:content (get-shape redone :copy-text))))
    (t/is (= (:touched (get-shape file :copy-text))
             (:touched (get-shape redone :copy-text))))))

(defn- source-change
  [file-id library-id]
  {:type :set-tokens-source :file-id file-id :library-id library-id})

(defn- switch-source
  [file-id from to]
  (dch/commit-changes {:file-id file-id
                       :redo-changes [(source-change file-id to)]
                       :undo-changes [(source-change file-id from)]}))

(defn- ^:async assert-refused-replay
  [store action]
  (let [before  @store
        commits (atom [])
        sub     (->> (ptk/input-stream store)
                     (rx/filter dch/commit?)
                     (rx/subs! #(swap! commits conj %)))]
    (try
      (ptk/emit! store action)
      (await (async/settle))
      (t/is (identical? (:workspace-undo before) (:workspace-undo @store)))
      (t/is (identical? (:files before) (:files @store)))
      (t/is (empty? @commits))
      (finally (rx/dispose! sub)))))

(t/deftest ^:async undo-cannot-reselect-a-marked-source
  (let [{:keys [store id lib-id index]} (linked-history)]
    (try
      (ptk/emit! store (tohs/watch-undo-stack)
                 (switch-source id nil lib-id) (switch-source id lib-id id)
                 #(assoc-in % [:files lib-id :deleted-at] (js/Date.)))
      (await (async/wait-for-store store #(= 1 (index)) "both switches are recorded"))
      (await (assert-refused-replay store dwu/undo))
      (ptk/emit! store #(update-in % [:files lib-id] dissoc :deleted-at) dwu/undo)
      (await (async/wait-for-store store #(= 0 (index)) "undo works after restoration"))
      (t/is (= lib-id (:tokens-source (dsh/lookup-file-data @store))))
      (finally (rx/dispose! store)))))

(defn- ^:async check-unavailable-replay-source
  [navigation unavailable]
  (let [{:keys [store id lib-id group index]} (linked-history)
        page    (:current-page-id @store)
        redo?   (= navigation dwu/redo)
        shape   (if redo?
                  (cts/setup-shape {:id (uuid/next) :type :rect :parent-id uuid/zero :frame-id uuid/zero})
                  (get (dsh/lookup-page-objects @store) (cthi/id :shared-shape)))
        add     {:type :add-obj :id (:id shape) :obj shape :page-id page
                 :parent-id uuid/zero :frame-id uuid/zero}
        remove  {:type :del-obj :id (:id shape) :page-id page}
        effects (atom [])]
    (try
      (await
       (mock/with-mocks*
         {mw/ask! (mock/stub (constantly (rx/empty)))
          st/ongoing-tasks (atom #{})
          wasm.api/initialized? (mock/stub (constantly true))
          wasm.api/request-render (mock/stub (fn [& _] (swap! effects conj :render)))
          wasm.shape/process-shape-changes! (mock/stub (fn [& _] (swap! effects conj :shapes)))
          wasm.api/process-objects (mock/stub (fn [& _] (swap! effects conj :objects)))}
         ;; Both directions select the library between two local states.
         (ptk/emit! store (dps/initialize-persistence) (tohs/watch-undo-stack)
                    (dch/commit-changes {:file-id id :undo-group group
                                         :redo-changes [(source-change id lib-id) (source-change id id)]
                                         :undo-changes [(source-change id lib-id) (source-change id nil)]})
                    (dch/commit-changes {:file-id id :undo-group group
                                         :redo-changes [(if redo? add remove)]
                                         :undo-changes [(if redo? remove add)]}))
         (await (async/wait-for-store store #(= 1 (index)) "the whole group is recorded"))
         (when redo?
           (ptk/emit! store dwu/undo)
           (await (async/wait-for-store store #(= -1 (index)) "the installed source permits undo")))
         (ptk/emit! store #(-> %
                               (update :features conj "render-wasm/v1")
                               (update :files unavailable lib-id)))
         (await (async/settle))
         (let [pending #(select-keys (:persistence @store) [:buffer :queue :index])
               before  (pending)]
           (t/is (seq (:buffer before)))
           (await (assert-refused-replay store navigation))
           (t/is (= before (pending)))
           (t/is (empty? @effects)))))
      (finally (rx/dispose! store)))))

(defn- without-data
  [files id]
  (update files id dissoc :data))

(t/deftest ^:async undo-refuses-an-absent-intermediate-source
  (await (check-unavailable-replay-source dwu/undo dissoc)))

(t/deftest ^:async undo-refuses-an-unloaded-intermediate-source
  (await (check-unavailable-replay-source dwu/undo without-data)))

(t/deftest ^:async redo-refuses-an-absent-intermediate-source
  (await (check-unavailable-replay-source dwu/redo dissoc)))

(t/deftest ^:async redo-refuses-an-unloaded-intermediate-source
  (await (check-unavailable-replay-source dwu/redo without-data)))

(t/deftest ^:async history-jump-refuses-an-absent-intermediate-source
  (await (check-unavailable-replay-source (dwu/undo-to-index -1) dissoc)))

(t/deftest ^:async history-jump-refuses-an-unloaded-intermediate-source
  (await (check-unavailable-replay-source (dwu/undo-to-index -1) without-data)))

(t/deftest ^:async undo-refuses-a-source-from-a-previous-opening
  (await (check-unavailable-replay-source
          dwu/undo #(assoc-in %1 [%2 :library-link-id] [(uuid/next) (uuid/next)]))))

(t/deftest ^:async redo-cannot-reselect-a-marked-source
  (let [{:keys [store id lib-id index]} (linked-history)]
    (try
      (ptk/emit! store (tohs/watch-undo-stack) (switch-source id nil lib-id))
      (await (async/wait-for-store store #(= 0 (index)) "the switch is recorded"))
      (ptk/emit! store #(assoc-in % [:files lib-id :deleted-at] (js/Date.)) dwu/undo)
      (await (async/wait-for-store store #(= -1 (index)) "undo can return to local tokens"))
      (await (assert-refused-replay store dwu/redo))
      (ptk/emit! store #(update-in % [:files lib-id] dissoc :deleted-at) dwu/redo)
      (await (async/wait-for-store store #(= 0 (index)) "redo can select the live source again"))
      (t/is (= lib-id (:tokens-source (dsh/lookup-file-data @store))))
      (finally (rx/dispose! store)))))

(t/deftest ^:async history-can-return-to-the-local-file-without-the-external-library
  (let [{:keys [store id lib-id index]} (linked-history)]
    (try
      (ptk/emit! store (tohs/watch-undo-stack) (switch-source id id lib-id))
      (await (async/wait-for-store store #(= 0 (index)) "the external source is recorded"))
      (ptk/emit! store #(update % :files dissoc lib-id) (dwu/undo-to-index -1))
      (await (async/wait-for-store store #(= -1 (index)) "the local file is still selectable"))
      (t/is (nil? (:tokens-source (dsh/lookup-file-data @store))))
      (finally (rx/dispose! store)))))

(t/deftest ^:async history-jump-rejects-an-intermediate-marked-source-even-when-it-ends-local
  (let [{:keys [store id lib-id index change]} (linked-history)]
    (try
      (ptk/emit! store (tohs/watch-undo-stack)
                 (switch-source id nil lib-id) (switch-source id lib-id id)
                 (change "Later edit" id))
      (await (async/wait-for-store store #(= 2 (index)) "the page rename follows both switches"))
      (ptk/emit! store #(assoc-in % [:files lib-id :deleted-at] (js/Date.)))
      (await (assert-refused-replay store (dwu/undo-to-index -1)))
      (ptk/emit! store dwu/undo)
      (await (async/wait-for-store store #(= 1 (index)) "the independent rename can still be undone"))
      (finally (rx/dispose! store)))))

(defn- ^:async check-source-at-admission
  [invalidate]
  (let [{:keys [store id lib-id index]} (linked-history)]
    (try
      (ptk/emit! store (tohs/watch-undo-stack)
                 (switch-source id nil lib-id) (switch-source id lib-id id))
      (await (async/wait-for-store store #(= 1 (index)) "both switches are recorded"))
      (let [state   @store
            replay  (await (async/->promise (ptk/watch dwu/undo state (rx/empty))))
            changed (update state :files invalidate lib-id)]
        (t/is (ptk/type? ::dch/replay-undo replay))
        (t/is (identical? (dsh/lookup-file-data state) (dsh/lookup-file-data changed)))
        (t/is (identical? changed (ptk/update replay changed)))
        (let [refused (await (async/->promise (ptk/watch dwu/undo changed (rx/empty))))]
          (t/is (identical? state (ptk/update refused state))
                "restoration cannot revive an action refused at preparation")))
      (finally (rx/dispose! store)))))

(t/deftest ^:async a-source-mark-between-preparation-and-admission-blocks-a-consumer-only-replay
  (await (check-source-at-admission #(assoc-in %1 [%2 :deleted-at] (js/Date.)))))

(t/deftest ^:async losing-the-source-between-preparation-and-admission-blocks-replay
  (await (check-source-at-admission dissoc)))

(t/deftest ^:async losing-source-data-between-preparation-and-admission-blocks-replay
  (await (check-source-at-admission without-data)))

(t/deftest ^:async a-marked-library-write-blocks-the-whole-group-even-with-edit-permission
  (let [{:keys [store id lib-id index change]} (linked-history)]
    (try
      (ptk/emit! store (tohs/watch-undo-stack) (change "Library" lib-id) (change "Design" id))
      (await (async/wait-for-store store #(= 1 (index)) "both files are in history"))
      (ptk/emit! store #(update-in % [:files lib-id] assoc :deleted-at (js/Date.) :permissions {:can-edit true}))
      (await (assert-refused-replay store dwu/undo))
      (finally (rx/dispose! store)))))

(t/deftest ^:async replay-rechecks-the-library-mark-after-preparation
  (await (check-changed-library-at-replay-admission [:deleted-at] (js/Date.))))

(t/deftest ^:async a-later-step-selecting-a-marked-source-blocks-the-earlier-shape-and-wasm-edits
  (let [{:keys [store id lib-id group index]} (linked-history)
        source  (uuid/next)
        page    (:current-page-id @store)
        effects (atom [])]
    (try
      (ptk/emit! store (tohs/watch-undo-stack)
                 #(-> %
                      (assoc-in [:files source] {:id source :library-of id :data {:id source}
                                                 :library-link-id [(:workspace-load-id %) (uuid/next)]})
                      (assoc-in [:files lib-id :data :tokens-source] source))
                 (dch/commit-changes {:file-id lib-id :undo-group group
                                      :redo-changes [(source-change lib-id nil)]
                                      :undo-changes [(source-change lib-id source)]})
                 (rename-shape id page (cthi/id :shared-shape) "Original" "Edited" group))
      (await (async/wait-for-store store #(= 1 (index)) "both contributions are recorded"))
      (ptk/emit! store #(-> %
                            (update :features conj "render-wasm/v1")
                            (assoc-in [:files source :deleted-at] (js/Date.))))
      (await
       (mock/with-mocks*
         {wasm.shape/process-shape-changes! (mock/stub (fn [& _] (swap! effects conj :shapes)))
          wasm.api/process-objects (mock/stub (fn [& _] (swap! effects conj :objects)))}
         (await (assert-refused-replay store dwu/undo))
         (t/is (empty? @effects))))
      (finally (rx/dispose! store)))))
