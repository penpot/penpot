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
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.comments :as dcmt]
   [app.main.data.fonts :as df]
   [app.main.data.helpers :as dsh]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.undo :as dwu]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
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
        ;; follows, as `component-changed` does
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
          item    (assoc (entry page-id "A" (uuid/next)) :undo-groups #{})]
      (ths/run-store store done
                     [#(assoc % :workspace-undo {:items [item] :index 0})
                      dwu/undo]
                     (fn [state]
                       (rx/dispose! sub)
                       (let [[commit] @commits]
                         (t/is (= 1 (count @commits)))
                         (t/is (= (:undo-changes item) (:redo-changes commit)))
                         (t/is (= (:redo-changes item) (:undo-changes commit)))
                         (t/is (= 0 (:undo-index commit)))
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
        add      (fn [state name id file-id vern stack?]
                   (ptk/update (dwu/append-undo (assoc (entry page-id name id)
                                                       :origins #{[file-id vern id]})
                                                stack?)
                               state))
        state    (-> {}
                     (add "Earlier" earlier consumer 0 false)
                     (add "Start group" group consumer 0 false)
                     (add "Continue group" group consumer 0 false)
                     (add "Update library" stacked library 19 true)
                     (add "Later" later consumer 0 false))
        with-redo (ptk/update (dwu/materialize-undo [] -1) state)
        cut      (:workspace-undo (dwu/forget-other-file-versions with-redo library 20))]
    (t/is (= [earlier group group later] (mapv :undo-group (get-in state [:workspace-undo :items]))))
    (t/is (= [earlier] (mapv :undo-group (:items cut))))
    (t/is (= -1 (:index cut)) "the retained entry is still in redo history")))

(t/deftest replacing-a-library-discards-an-open-transaction-without-cutting-unrelated-history
  (let [consumer (uuid/next)
        library  (uuid/next)
        page-id  (uuid/next)
        earlier  (entry page-id "Earlier" (uuid/next))
        group    (uuid/next)
        edit     (assoc (entry page-id "Edit two files" group) :origins #{[consumer 0 group] [library 19 group]})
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
        local    (assoc (entry page-id "Consumer" g1) :origins #{[consumer 0 g1]})
        external (assoc (entry page-id "Library" g2) :origins #{[library 19 g2]})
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
        edit    (assoc (entry page-id "Installed version" group) :origins #{[library 19 group]})
        state   (->> {}
                     (ptk/update (dwu/append-undo edit false))
                     (ptk/update (dwu/start-undo-transaction tx))
                     (ptk/update (dwu/append-undo edit false)))]
    (t/is (= state (dwu/forget-other-file-versions state library 19))
          "unaffected undo and an unaffected open transaction stay intact")))

;; Scenario: the workspace opens and then reloads twice (a peer's restore,
;; the rollback fallback), each reload running `initialize-workspace` again
;; without leaving the workspace; then one commit is made. Proves: each
;; reload replaces the workspace streams, so the commit adds one undo entry,
;; not one per reload.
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
                    (ptk/event ::dw/reload-current-file)
                    (ptk/event ::dw/reload-current-file))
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
     {:undo-changes (vec (:undo-changes changes))
      :redo-changes (:redo-changes changes)
      :undo-group   (uuid/next)
      :tags         #{}
      :translation  false}]))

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
                         [file (assoc entry :origins #{[file-id 19 (:undo-group entry)]})])))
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
