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
   [app.common.files.tokens :as cfo]
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.types.shape :as cts]
   [app.common.types.text :as txt]
   [app.common.types.tokens-lib :as tokens]
   [app.common.types.tokens-status :as status]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.comments :as dcmt]
   [app.main.data.fonts :as df]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence :as dps]
   [app.main.data.persistence.commits :as pcm]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.pages :as dwpg]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.undo :as dwu]
   [app.main.data.workspace.undo-history :as history]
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

(defn- with-contribution
  [entry file-id vern]
  (assoc entry
         :origins #{[file-id vern (:undo-group entry)]}
         :contributions [(assoc (select-keys entry [:undo-group :undo-changes :redo-changes])
                                :file-id file-id :file-vern vern)]))

(defn- for-destination
  [entry file-id vern]
  (let [page-id   (:id (first (:redo-changes entry)))
        page-name [file-id :page page-id :name]]
    (assoc-in (with-contribution entry file-id vern)
              [:contributions 0 ::dch/undo-footprint]
              {:reads #{} :writes #{page-name} :unproved #{}})))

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

(defn- assignment
  [file-id page-id shape-id attr]
  (let [group  (uuid/next)
        change {:type :mod-obj :page-id page-id :id shape-id}
        patch  {:type :patch-applied-tokens}]
    (with-contribution
      {:undo-group group :tags #{} :translation false
       :redo-changes [(assoc change :operations [(assoc patch :set {attr "Local"})])]
       :undo-changes [(assoc change :operations [(assoc patch :remove [attr])])]}
      file-id 0)))

(defn- tracked-history
  [data & actions]
  (let [file-id (cthi/new-id! :file)
        state   {:files {file-id {:data data :vern 0}}}]
    (reduce (fn [undo [redo inverse]]
              (let [group (uuid/next)
                    entry (with-contribution
                            {:undo-group group :tags #{} :translation false
                             :redo-changes [redo] :undo-changes [inverse]}
                            file-id 0)]
                (:workspace-undo (ptk/update (dwu/append-undo entry false)
                                             (assoc state :workspace-undo undo)))))
            {} actions)))

(defn- kept-actions
  [before after & actions]
  (let [undo (apply tracked-history before actions)]
    (mapv (comp first :redo-changes)
          (:items (history/reconcile undo (cthi/id :file) 0 before after [])))))

(t/deftest a-page-rename-conflicts-only-with-a-write-to-its-own-field
  (let [page   (uuid/next)
        before (thp/file-data page (uuid/next) "Shape")
        rename [{:type :mod-page :id page :name "Page"} {:type :mod-page :id page :name "Old"}]
        grid   [{:type :mod-page :id page :pixel-grid-opacity nil}
                {:type :mod-page :id page :pixel-grid-opacity 0}]]
    (t/is (= [(first grid)]
             (kept-actions before (assoc-in before [:pages-index page :name] "Peer") rename grid)))
    (t/is (= [(first rename)]
             (kept-actions before (assoc-in before [:pages-index page :pixel-grid-opacity] 0.5) rename grid)))))

(t/deftest a-page-replacement-invalidates-the-conflicting-shape-undo-but-not-the-title
  (let [[page id] (repeatedly 2 uuid/next)
        before (thp/file-data page id "Mine")
        value  (assoc-in (get-in before [:pages-index page]) [:objects id :name] "Peer")
        after  (:data (cpc/process-file-changes {:data before}
                                                [{:type :patch-entry :section :pages-index :id page :op :replace
                                                  :value value}]
                                                :exact))
        shape  [(thp/rename page id "Mine") (thp/rename page id "Old shape")]
        title  [{:type :mod-page :id page :name "Mine"} {:type :mod-page :id page :name "Old page"}]]
    (t/is (= [(first title)] (kept-actions before after shape title)))))

(t/deftest redo-cannot-replace-a-page-restored-by-a-peer
  (let [page   (uuid/next)
        after  (thp/file-data page (uuid/next) "Peer")
        before {:pages [] :pages-index {}}
        undo   (tracked-history before [{:type :add-page :page (get-in after [:pages-index page])}
                                        {:type :del-page :id page}])]
    (t/is (empty? (:items (history/reconcile (assoc undo :index -1) (cthi/id :file) 0 before after []))))))

(t/deftest page-moves-depend-on-order-not-the-page-title
  (let [page   (uuid/next)
        before (update (thp/file-data page (uuid/next) "Shape") :pages conj (uuid/next))
        move   [{:type :mov-page :id page :index 0} {:type :mov-page :id page :index 1}]]
    (t/is (empty? (kept-actions before (update before :pages #(vec (reverse %))) move)))
    (t/is (= [(first move)] (kept-actions before (assoc-in before [:pages-index page :name] "Peer") move)))))

(t/deftest removing-a-page-creation-keeps-a-later-rename-but-not-redo-after-deletion
  (let [page   (uuid/next)
        child  (uuid/next)
        before (thp/file-data page child "Mine")
        create [{:type :add-page :id page :name "New"} {:type :del-page :id page}]
        rename [{:type :mod-page :id page :name "Page"} {:type :mod-page :id page :name "New"}]
        undo   (tracked-history before create rename)
        file   (cthi/id :file)]
    (t/is (= [(first rename)]
             (kept-actions before (assoc-in before [:pages-index page :objects child :name] "Peer") create rename)))
    (t/is (empty? (:items (history/reconcile (assoc undo :index 0) file 0 before {:pages [] :pages-index {}} []))))))

(defn- tree-data
  [page parent group leaf]
  (let [frame (fn [id pid child]
                (cts/setup-shape {:type :frame :id id :parent-id pid :frame-id uuid/zero :shapes [child]}))]
    {:pages [page]
     :pages-index {page {:id page :objects {uuid/zero (frame uuid/zero nil parent)
                                            parent (frame parent uuid/zero group)
                                            group (frame group parent leaf)
                                            leaf {:type :rect :id leaf :parent-id group :name "Old"}}}}}))

(t/deftest a-container-deletion-would-also-delete-an-edited-grandchild
  (let [[page parent group leaf] (repeatedly 4 uuid/next)
        before (tree-data page parent group leaf)
        path   [:pages-index page :objects]
        add    [{:type :add-obj :page-id page :id parent :parent-id uuid/zero :frame-id uuid/zero
                 :obj (get-in before (conj path parent))}
                {:type :del-obj :page-id page :id parent}]
        rename [(thp/rename page parent "Mine") (thp/rename page parent "Old")]]
    (t/is (= [(first rename)] (kept-actions before (assoc-in before (conj path leaf :name) "Peer") add rename)))
    (t/is (= (mapv first [add rename]) (kept-actions before (assoc-in before (conj path uuid/zero :name) "Peer")
                                                     add rename)))))

(t/deftest a-move-needs-both-parent-orders-and-the-moved-shape
  (let [[page parent group leaf] (repeatedly 4 uuid/next)
        before (tree-data page parent group leaf)
        path   [:pages-index page :objects]
        move   [{:type :mov-objects :page-id page :shapes [leaf] :parent-id group :index 0}
                {:type :mov-objects :page-id page :shapes [leaf] :parent-id parent :after-shape group}]]
    (t/is (empty? (kept-actions before (update-in before (conj path parent :shapes) conj (uuid/next)) move)))
    (t/is (empty? (kept-actions before (update-in before (conj path group :shapes) conj (uuid/next)) move)))
    (t/is (empty? (kept-actions before (assoc-in before (conj path leaf :parent-id) parent) move)))
    (t/is (= [(first move)] (kept-actions before (assoc-in before (conj path leaf :name) "Peer") move)))))

(t/deftest redo-cannot-delete-a-subtree-after-discarding-the-move-out-of-it
  (let [[page parent nested leaf] (repeatedly 4 uuid/next)
        before (tree-data page parent nested leaf)
        path   [:pages-index page :objects]
        move   [{:type :mov-objects :page-id page :shapes [leaf] :parent-id uuid/zero}
                {:type :mov-objects :page-id page :shapes [leaf] :parent-id nested}]
        delete [{:type :del-obj :page-id page :id parent}
                {:type :add-obj :page-id page :id parent :parent-id uuid/zero
                 :frame-id uuid/zero
                 :obj (get-in before (conj path parent))}]
        undo   (assoc (tracked-history before move delete) :index -1)
        after  (update-in before (conj path uuid/zero :shapes) conj (uuid/next))]
    (t/is (empty? (:items (history/reconcile undo (cthi/id :file) 0 before after []))))))

(t/deftest a-move-within-a-subtree-does-not-vacate-its-ancestor
  (let [[page parent nested leaf] (repeatedly 4 uuid/next)
        before (tree-data page parent nested leaf)
        path   [:pages-index page :objects]
        move   [{:type :mov-objects :page-id page :shapes [leaf] :parent-id parent}
                {:type :mov-objects :page-id page :shapes [leaf] :parent-id nested}]
        delete [{:type :del-obj :page-id page :id parent}
                {:type :add-obj :page-id page :id parent :parent-id uuid/zero
                 :frame-id uuid/zero
                 :obj (get-in before (conj path parent))}]
        undo   (assoc (tracked-history before move delete) :index -1)
        ;; An unsafe action in the same group removes the move without
        ;; any actual edit inside this subtree.
        other  (uuid/next)
        file   (cthi/id :file)
        group  (get-in undo [:items 0 :undo-group])
        action {:undo-groups #{group}
                :targets {[other 0 [:pages-index page]] #{:name}}}
        undo   (update undo :items #(into [action] %))
        result (history/reconcile undo other 0 {:pages-index {page {:name "Old"}}}
                                  {:pages-index {page {:name "Peer"}}} [])]
    (t/is (= [delete] (mapv #(vector (first (:redo-changes %)) (first (:undo-changes %))) (:items result))))
    (t/is (= file (ffirst (:origins (first (:items result))))))))

(t/deftest reordering-children-under-another-parent-is-independent
  (let [[page parent group leaf] (repeatedly 4 uuid/next)
        other  (uuid/next)
        path   [:pages-index page :objects group :shapes]
        before (update-in (tree-data page parent group leaf) path conj other)
        order  (fn [id ids] {:type :reorder-children :page-id page :parent-id id :shapes ids})
        outer  [(order parent [group]) (order parent [group])]
        inner  [(order group [leaf other]) (order group [other leaf])]]
    (t/is (= [(first outer)] (kept-actions before (assoc-in before path [other leaf]) outer inner)))))

(t/deftest a-discarded-cross-file-action-removes-transitive-undo-and-its-late-continuation
  (let [[file library page other third] (repeatedly 5 uuid/next)
        data   {:pages-index {page {:name "Mine"} other {:name "Other"} third {:name "Third"}}}
        start  {:files {file {:data data} library {:data data}}}
        group  (uuid/next)
        append (fn [state file page group stack]
                 (let [entry (with-contribution (entry page "Mine" group) file 0)]
                   (ptk/update (dwu/append-undo entry stack) state)))
        state  (-> start
                   (append file third (uuid/next) false)
                   (append file other (uuid/next) false)
                   (append file other (uuid/next) false)
                   (append file page (uuid/next) true)
                   (append file page group false)
                   (append library page group false))
        undo   (:workspace-undo state)
        after  (assoc-in data [:pages-index page :name] "Peer")
        kept   (history/reconcile undo library 0 data after [])
        late   (append (assoc state :workspace-undo kept) library page group false)]
    (t/is (= [(first (:items undo))] (:items kept)))
    (t/is (= 0 (:index kept)))
    (t/is (= kept (:workspace-undo late)))))

(t/deftest a-conflict-in-an-open-transaction-does-not-discard-an-independent-entry
  (let [[page other] (repeatedly 2 uuid/next)
        before {:pages-index {page {:name "Mine"} other {:name "Other"}}}
        action (fn [id] [{:type :mod-page :id id :name "Mine"} {:type :mod-page :id id :name "Old"}])
        undo   (tracked-history before (action other) (action page))
        tx     (peek (:items undo))
        open   (assoc undo :items (pop (:items undo)) :index 0 :transaction tx)
        result (history/reconcile open (cthi/id :file) 0 before (assoc-in before [:pages-index page :name] "Peer") [])]
    (t/is (= (:items open) (:items result)))
    (t/is (empty? (get-in result [:transaction :undo-changes])))
    (t/is (true? (get-in result [:transaction :invalidated])))
    (t/is (contains? (:invalidated-groups result) (:undo-group tx)))))

(t/deftest every-editor-change-and-operation-has-an-explicit-history-policy
  (let [types   #(into #{} (map first) (drop 2 %))
        id      (uuid/next)
        sample  {:id id :page-id id :parent-id id :shapes [id] :object-type :page :object-id id
                 :object {:id id} :color {:id id} :typography {:id id} :name "Old"}
        targets (fn [change]
                  (:targets (history/track (with-contribution {:undo-group id :redo-changes [change]} id 0)
                                           {})))
        policies (into {} (map (juxt identity #(targets (assoc sample :type %))))
                       (types cpc/schema:editor-change))]
    (t/is (= #{:assign :set :set-token-values :set-touched :set-remote-synced :patch-applied-tokens}
             (types cpc/schema:operation)))
    (t/is (= #{:validate-shapes}
             (into #{} (keep (fn [[type result]] (when (empty? result) type))) policies)))
    (t/is (= #{}
             (into #{} (keep (fn [[type result]] (when (some ::history/unknown (vals result)) type))) policies)))))

(t/deftest replacing-a-color-conflicts-with-remote-plugin-data-not-another-color
  (let [color  (fn [] {:id (uuid/next) :name "Red" :color "#ff0000" :opacity 1})
        red    (color)
        other  (color)
        before {:colors {(:id red) red (:id other) other}}
        add    [{:type :add-color :color other} {:type :del-color :id (:id other)}]
        edit   [{:type :mod-color :color red} {:type :mod-color :color (assoc red :name "Old")}]]
    (t/is (= [(first add)] (kept-actions before (assoc-in before [:colors (:id red) :plugin-data] {:x {"k" "v"}})
                                         edit add)))
    (t/is (= [(first edit)] (kept-actions before (update before :colors dissoc (:id other)) edit add)))))

(t/deftest a-media-merge-needs-the-fields-it-writes-and-the-original-record
  (let [id     (uuid/next)
        image  {:id id :media-id (uuid/next) :name "Image" :width 10 :height 10 :mtype "image/png"}
        before {:media {id image}}
        edit   [{:type :mod-media :object image} {:type :mod-media :object (assoc image :name "Old")}]]
    (t/is (empty? (kept-actions before (assoc-in before [:media id :width] 11) edit)))
    (t/is (= [(first edit)] (kept-actions before (assoc-in before [:media id :is-local] true) edit)))
    (t/is (empty? (kept-actions before {} edit)))))

(t/deftest a-typography-deletion-cannot-overwrite-a-restored-style
  (let [id     (uuid/next)
        style  {:id id :name "Header" :font-id "a" :font-family "A" :font-variant-id "a"
                :font-size "16" :font-weight "400" :font-style "normal" :line-height "1"
                :letter-spacing "0" :text-transform "none"}
        remove [{:type :del-typography :id id} {:type :add-typography :typography style}]]
    (t/is (empty? (kept-actions {} {:typographies {id style}} remove)))))

(t/deftest component-metadata-does-not-replace-the-stored-objects
  (let [id     (uuid/next)
        page   (uuid/next)
        before {:components {id {:id id :name "New" :deleted true :objects {}}}}
        rename [{:type :mod-component :id id :name "New"} {:type :mod-component :id id :name "Old"}]
        remove [{:type :del-component :id id} {:type :restore-component :id id :page-id page}]]
    (t/is (= [(first rename)] (kept-actions before (assoc-in before [:components id :objects (uuid/next)] {})
                                            rename remove)))
    (t/is (empty? (kept-actions before (assoc-in before [:components id :name] "Peer") rename)))))

(t/deftest a-full-read-compares-token-order-and-status-by-value
  (let [a      (tokens/make-token-set :name "A")
        b      (tokens/make-token-set :name "B")
        lib    (tokens/make-tokens-lib)
        ordered #(-> lib (tokens/add-set %1) (tokens/add-set %2))
        ids    #{(tokens/get-id a) (tokens/get-id b)}
        before {:tokens-lib (ordered a b) :tokens-status (status/make-tokens-status :active-set-ids ids)}
        reread (transit/decode-str (transit/encode-str before))
        whole  [{:type :set-tokens-lib :tokens-lib (:tokens-lib before)} {:type :set-tokens-lib :tokens-lib nil}]
        active [{:type :set-tokens-status :theme-ids #{} :set-ids ids}
                {:type :set-tokens-status :theme-ids #{} :set-ids #{}}]]
    (t/is (= (mapv first [whole active]) (kept-actions before reread whole active)))
    (t/is (= [(first active)] (kept-actions before (assoc reread :tokens-lib (ordered b a)) whole active)))
    (t/is (= [(first whole)] (kept-actions before (dissoc reread :tokens-status) whole active)))))

(t/deftest token-edits-are-scoped-by-set-and-token-id
  (let [[set-id a b] (repeatedly 3 uuid/next)
        put    (fn [id name] {:type :set-token :set-id set-id :token-id id
                              :attrs {:id id :name name :type :color :value "#ff0000"}})
        add    (fn [id name] [(put id name) (assoc (put id name) :attrs nil)])
        first' (add a "A")
        second' (add b "B")
        before (cpc/process-changes {} [{:type :set-token-set :id set-id :attrs {:id set-id :name "Colors"}}
                                        (first first') (first second')])
        after  (cpc/process-changes before [(put b "Changed")])]
    (t/is (= [(first first')] (kept-actions before after first' second')))))

(t/deftest undo-cannot-restore-a-token-when-its-name-was-reused
  (let [[set-id a b] (repeatedly 3 uuid/next)
        put    (fn [id] {:type :set-token :set-id set-id :token-id id
                         :attrs {:id id :name "A" :type :color :value "#ff0000"}})
        before (cpc/process-changes {} [{:type :set-token-set :id set-id :attrs {:id set-id :name "Colors"}}])
        remove [(assoc (put a) :attrs nil) (put a)]]
    (t/is (empty? (kept-actions before (cpc/process-changes before [(put b)]) remove)))
    (t/is (empty? (kept-actions before {} remove)))))

(defn- set-definition
  [id name]
  {:type :set-token-set :id id :attrs {:id id :name name}})

(defn- theme-definition
  [id set-name]
  {:type :set-token-theme :id id :attrs {:id id :name "Theme" :sets #{set-name}}})

(defn- without-definition
  [change]
  (assoc change :attrs nil))

(defn- apply-history-changes
  [state file-id changes]
  (update-in state [:files file-id] cpc/process-file-changes changes))

(defn- append-token-action
  ([state file-id builder stack?]
   (append-token-action state file-id builder stack? (uuid/next)))
  ([state file-id builder stack? group]
   (let [vern  (get-in state [:files file-id :vern])
         entry (with-contribution
                 {:redo-changes (vec (:redo-changes builder)) :undo-changes (vec (:undo-changes builder))
                  :undo-group group :tags #{} :translation false}
                 file-id vern)]
     (ptk/update (dwu/append-undo entry stack?)
                 (apply-history-changes state file-id (:redo-changes builder))))))

(defn- library-import
  [data lib]
  (-> (pcb/empty-changes)
      (pcb/with-library-data data)
      (pcb/set-tokens-lib lib)
      (pcb/set-tokens-status (cfo/make-tokens-status-from-lib lib))))

(defn- theme-edit
  [data id theme]
  (-> (pcb/empty-changes)
      (pcb/with-library-data data)
      (pcb/set-token-theme id theme)))

(defn- get-entry-changes
  [entry direction]
  (let [contributions (:contributions entry)]
    (into [] (mapcat direction)
          (if (= direction :undo-changes) (rseq contributions) contributions))))

(defn- undo-token-actions
  [state _file-id n]
  (let [items (get-in state [:workspace-undo :items])]
    (-> (reduce (fn [state {:keys [file-id undo-changes]}]
                  (apply-history-changes state file-id undo-changes))
                state (mapcat (comp rseq :contributions) (take n (rseq items))))
        (assoc-in [:workspace-undo :index] (- (count items) n 1)))))

(defn- import-history
  [original-binding]
  (let [[file-id local-id imported-id stable-id other-id] (repeatedly 5 uuid/next)
        brand    (tokens/make-token-set :id local-id :name "Color/Brand")
        imported (tokens/make-token-set :id imported-id :name "Color/Brand")
        stable   (tokens/make-token-set :id stable-id :name "Stable")
        other    (tokens/make-token-set :id other-id :name "Peer")
        before   (cond-> (-> (tokens/make-tokens-lib)
                             (tokens/add-set stable)
                             (tokens/add-set other))
                   (= original-binding :different-id) (tokens/add-set brand)
                   (= original-binding :different-name) (tokens/add-set (tokens/rename imported "Old/Brand")))
        after    (-> (tokens/make-tokens-lib)
                     (tokens/add-set other)
                     (tokens/add-set imported)
                     (tokens/add-set (tokens/make-token-set :id stable-id :name "Stable"
                                                            :description "Imported" :modified-at (ct/inst 1000))))
        state    {:files {file-id {:id file-id :vern 3 :data {:tokens-lib before}}}
                  :workspace-local {:selected #{(uuid/next)}}}]
    {:file-id file-id :state state :before before :after after :other-id other-id
     :brand brand :imported imported}))

(defn- reconcile-library-conflict
  [state file-id other-id]
  (let [{:keys [data vern]} (get-in state [:files file-id])
        attrs {:id other-id :name "Peer" :description "Peer edit"}
        after (cpc/process-changes data [{:type :set-token-set :id other-id :attrs attrs}])]
    (t/is (= (tokens/get-id (tokens/get-set-by-name (:tokens-lib data) "Color/Brand"))
             (tokens/get-id (tokens/get-set-by-name (:tokens-lib after) "Color/Brand"))))
    (history/reconcile (:workspace-undo state) file-id vern data after [])))

(defn- append-theme
  [state file-id theme]
  (append-token-action state file-id (theme-edit (get-in state [:files file-id :data]) (:id theme) theme) false))

(defn- check-discarded-import-redo
  [original-binding]
  (let [{:keys [state file-id after other-id]} (import-history original-binding)
        data   (get-in state [:files file-id :data])
        brand  (tokens/make-token-theme :name "Imported theme" :sets #{"Color/Brand"})
        stable (tokens/make-token-theme :name "Unrelated theme" :sets #{"Stable"})
        state  (-> state
                   (append-token-action file-id (library-import data after) false)
                   (append-theme file-id brand)
                   (append-theme file-id stable)
                   (undo-token-actions file-id 3))
        undo   (:workspace-undo state)
        kept   (reconcile-library-conflict state file-id other-id)]
    (t/is (= -1 (:index undo) (:index kept)))
    (t/is (= 3 (count (:items undo))))
    (t/is (= [(peek (:items undo))] (:items kept)))
    (t/is (= (:history-generation undo) (:history-generation kept)))
    (t/is (= (:history-id (peek (:items undo))) (:history-id (peek (:items kept)))))))

(t/deftest redo-cannot-use-the-original-set-instead-of-the-imported-set
  (check-discarded-import-redo :different-id))

(t/deftest redo-cannot-restore-a-theme-whose-set-the-import-would-create
  (check-discarded-import-redo :missing))

(t/deftest redo-needs-the-imported-set-at-the-name-the-theme-references
  (check-discarded-import-redo :different-name))

(t/deftest undo-cannot-restore-a-theme-using-the-imported-set-instead-of-the-original-set
  (let [{:keys [state file-id before after other-id brand]} (import-history :different-id)
        theme  (tokens/make-token-theme :name "Original theme" :sets #{"Color/Brand"})
        state  (assoc-in state [:files file-id :data :tokens-lib] (tokens/add-theme before theme))
        data   (get-in state [:files file-id :data])
        state  (append-token-action state file-id (theme-edit data (:id theme) nil) false)
        state  (append-token-action state file-id (library-import (get-in state [:files file-id :data]) after) false)
        undo   (:workspace-undo state)
        kept   (reconcile-library-conflict state file-id other-id)
        normal (get-in (undo-token-actions state file-id 2) [:files file-id :data :tokens-lib])]
    (t/is (= 1 (:index undo)))
    (t/is (empty? (:items kept)))
    (t/is (= -1 (:index kept)))
    (t/is (= #{"Color/Brand"} (:sets (tokens/get-theme normal (:id theme)))))
    (t/is (= (tokens/get-id brand) (tokens/get-id (tokens/get-set-by-name normal "Color/Brand"))))))

(t/deftest redo-can-use-a-set-from-an-import-that-is-still-applied
  (let [{:keys [state file-id after other-id imported]} (import-history :different-id)
        theme (tokens/make-token-theme :name "Imported theme" :sets #{"Color/Brand"})
        state (-> state
                  (append-token-action file-id (library-import (get-in state [:files file-id :data]) after) false)
                  (append-theme file-id theme)
                  (undo-token-actions file-id 1))
        kept  (reconcile-library-conflict state file-id other-id)]
    (t/is (= -1 (:index kept)))
    (t/is (= [(:id theme)] (mapv (comp :id first :redo-changes) (:items kept))))
    (t/is (= (tokens/get-id imported)
             (tokens/get-id (tokens/get-set-by-name (get-in state [:files file-id :data :tokens-lib]) "Color/Brand"))))))

(t/deftest redoing-a-theme-deletion-does-not-read-the-sets-of-its-inverse
  (let [{:keys [state file-id before after other-id]} (import-history :different-id)
        theme (tokens/make-token-theme :name "Theme" :sets #{"Color/Brand"})
        state (assoc-in state [:files file-id :data :tokens-lib] (tokens/add-theme before theme))
        state (append-token-action state file-id
                                   (library-import (get-in state [:files file-id :data]) (tokens/add-theme after theme)) false)
        state (-> state
                  (append-token-action file-id (theme-edit (get-in state [:files file-id :data]) (:id theme) nil) false)
                  (undo-token-actions file-id 2))
        kept  (reconcile-library-conflict state file-id other-id)]
    (t/is (= [[{:type :set-token-theme :id (:id theme) :attrs nil}]]
             (mapv :redo-changes (:items kept))))))

(t/deftest discarding-successive-imports-keeps-a-theme-with-the-original-binding
  (let [{:keys [state file-id before after other-id]} (import-history :different-id)
        edit  #(library-import (get-in %1 [:files file-id :data]) %2)
        theme (tokens/make-token-theme :name "Theme" :sets #{"Color/Brand"})
        state (append-token-action state file-id (edit state after) false)
        state (-> (append-token-action state file-id (edit state before) false)
                  (append-theme file-id theme)
                  (undo-token-actions file-id 3))
        kept  (reconcile-library-conflict state file-id other-id)]
    (t/is (= [(:id theme)] (mapv (comp :id first :redo-changes) (:items kept))))))

(defn- append-token-builder
  [state file-id build & args]
  (let [data    (get-in state [:files file-id :data])
        builder (-> (pcb/empty-changes)
                    (pcb/with-library-data data))]
    (append-token-action state file-id (apply build builder args) false)))

(defn- import-library
  [state file-id lib]
  (append-token-action state file-id (library-import (get-in state [:files file-id :data]) lib) false))

(defn- reconcile-and-replay-tokens
  [state file-id peer-id direction]
  (let [{:keys [data vern]} (get-in state [:files file-id])
        lib   (:tokens-lib data)
        peer  (tokens/set-description (tokens/get-set lib peer-id) "Peer edit")
        edit  (-> (pcb/empty-changes)
                  (pcb/with-library-data data)
                  (pcb/set-token-set peer-id peer))
        after (cpc/process-changes data (:redo-changes edit))
        kept  (history/reconcile (:workspace-undo state) file-id vern data after [])
        items (if (= direction :undo-changes)
                (reverse (take (inc (:index kept)) (:items kept)))
                (drop (inc (:index kept)) (:items kept)))
        steps (mapv #(get-entry-changes % direction) items)
        lib   (:tokens-lib (reduce cpc/process-changes after steps))]
    (t/is (= "Peer edit" (tokens/get-description (tokens/get-set lib peer-id))))
    {:history kept :steps steps :lib lib}))

(defn- check-group-rename-after-discarded-import
  [binding]
  (let [{:keys [state file-id after other-id brand imported]} (import-history binding)
        same?    (= binding :same-id)
        brand    (if same? imported brand)
        state    (cond-> state same? (update-in [:files file-id :data :tokens-lib] tokens/add-set brand))
        theme    (tokens/make-token-theme :name "Imported theme" :sets #{"Palette/Brand"})
        stable   (tokens/make-token-theme :name "Independent" :sets #{"Stable"})
        state    (-> state
                     (import-library file-id after)
                     (append-token-builder file-id pcb/rename-token-set-group ["Color"] "Palette")
                     (append-theme file-id theme)
                     (append-theme file-id stable)
                     (undo-token-actions file-id 4))
        undo     (:workspace-undo state)
        boundary (history/boundary undo 3)
        {:keys [history steps lib]} (reconcile-and-replay-tokens state file-id other-id :redo-changes)]
    (t/is (= (if same?
               [:rename-token-set-group :set-token-theme :set-token-theme]
               [:set-token-theme])
             (mapv (comp :type first) steps)))
    (t/is (= (:history-id (peek (:items undo))) (:history-id (peek (:items history)))))
    (t/is (= (if same? 2 0) (history/resolve-boundary history boundary)))
    (t/is (= -1 (:index history)))
    (t/is (= (when same? #{"Palette/Brand"}) (:sets (tokens/get-theme lib (:id theme)))))
    (t/is (= (when (not= binding :missing) (tokens/get-id brand))
             (tokens/get-id (tokens/get-set-by-name lib (if same? "Palette/Brand" "Color/Brand")))))
    (t/is (nil? (tokens/get-set-by-name lib (if same? "Color/Brand" "Palette/Brand"))))))

(t/deftest redo-cannot-rename-a-group-with-the-wrong-set-after-discarding-an-import
  (check-group-rename-after-discarded-import :different-id))

(t/deftest redo-cannot-rename-a-group-whose-source-would-be-missing
  (check-group-rename-after-discarded-import :missing))

(t/deftest redo-can-rename-a-group-that-still-contains-the-same-set
  (check-group-rename-after-discarded-import :same-id))

(t/deftest redo-requires-all-members-of-a-nested-group-to-match
  (let [{:keys [state file-id before other-id]} (import-history :different-id)
        local    (tokens/make-token-set :name "Color/Nested/Accent")
        imported (tokens/make-token-set :name "Color/Nested/Accent")
        state    (-> state
                     (update-in [:files file-id :data :tokens-lib] tokens/add-set local)
                     (import-library file-id (tokens/add-set before imported))
                     (append-token-builder file-id pcb/rename-token-set-group ["Color"] "Palette")
                     (undo-token-actions file-id 2))
        {:keys [steps lib]} (reconcile-and-replay-tokens state file-id other-id :redo-changes)]
    (t/is (empty? steps))
    (t/is (= (tokens/get-id local) (tokens/get-id (tokens/get-set-by-name lib "Color/Nested/Accent"))))))

(t/deftest an-unsafe-group-rename-does-not-remove-an-independent-path-change
  (let [{:keys [state file-id after other-id]} (import-history :different-id)
        state (-> state
                  (import-library file-id after)
                  (append-token-builder file-id pcb/rename-token-set-group ["Color"] "Palette")
                  (append-token-builder file-id pcb/move-token-set
                                        {:from-path ["Stable"] :to-path ["Other" "Stable"]})
                  (undo-token-actions file-id 3))
        {:keys [steps lib]} (reconcile-and-replay-tokens state file-id other-id :redo-changes)]
    (t/is (= [:move-token-set] (mapv (comp :type first) steps)))
    (t/is (some? (tokens/get-set-by-name lib "Other/Stable")))
    (t/is (some? (tokens/get-set-by-name lib "Color/Brand")))))

(t/deftest undo-cannot-rename-an-imported-group-instead-of-restoring-the-original
  (let [{:keys [state file-id before after other-id brand]} (import-history :different-id)
        theme (tokens/make-token-theme :name "Original theme" :sets #{"Color/Brand"})
        state (-> state
                  (assoc-in [:files file-id :data :tokens-lib] (tokens/add-theme before theme))
                  (append-token-builder file-id pcb/set-token-theme (:id theme) nil)
                  (append-token-builder file-id pcb/rename-token-set-group ["Color"] "Palette")
                  (import-library file-id (tokens/rename-set-group after ["Color"] "Palette")))
        normal (get-in (undo-token-actions state file-id 3) [:files file-id :data :tokens-lib])
        {:keys [steps lib]} (reconcile-and-replay-tokens state file-id other-id :undo-changes)]
    (t/is (= #{"Color/Brand"} (:sets (tokens/get-theme normal (:id theme)))))
    (t/is (= (tokens/get-id brand) (tokens/get-id (tokens/get-set-by-name normal "Color/Brand"))))
    (t/is (empty? steps))
    (t/is (nil? (tokens/get-theme lib (:id theme))))
    (t/is (nil? (tokens/get-set-by-name lib "Color/Brand")))
    (t/is (some? (tokens/get-set-by-name lib "Palette/Brand")))))

(defn- check-theme-after-rename-between-imports
  [conflict]
  (let [{:keys [state file-id before other-id brand]} (import-history :different-id)
        id      (tokens/get-id brand)
        spacing (tokens/make-token :name "spacing" :type :spacing :value "8px")
        old-ref (#{:original-reference :mixed-write} conflict)
        initial (-> before
                    (tokens/update-set id #(-> %
                                               (tokens/rename "Color/Old")
                                               (tokens/add-token- spacing))))
        imported (-> initial
                     (tokens/update-set other-id #(tokens/set-description % "Imported"))
                     (cond-> (#{:imported-content :original-reference :mixed-write} conflict)
                       (tokens/update-set id #(tokens/add-token- % (assoc spacing :value "16px")))))
        second  (-> imported
                    (cond-> (not old-ref)
                      (tokens/update-set id #(tokens/rename % "Color/Brand")))
                    (tokens/update-set other-id #(tokens/set-description % "Imported again")))
        ref     (if old-ref "Color/Old" "Color/Brand")
        theme   (tokens/make-token-theme :name "Set reference" :sets #{ref})
        stable  (tokens/make-token-theme :name "Independent" :sets #{"Stable"})
        state   (-> state
                    (assoc-in [:files file-id :data :tokens-lib] initial)
                    (import-library file-id imported)
                    (append-token-builder file-id pcb/rename-token-set id "Color/Brand")
                    (import-library file-id second)
                    (append-theme file-id theme))
        state   (if (= conflict :mixed-write)
                  (let [data (get-in state [:files file-id :data])
                        move (-> (pcb/empty-changes)
                                 (pcb/with-library-data data)
                                 (pcb/rename-token-set-group ["Color"] "Palette"))]
                    (append-token-action state file-id move true))
                  state)
        state   (-> state (append-theme file-id stable) (undo-token-actions file-id 5))
        {:keys [steps lib]} (reconcile-and-replay-tokens state file-id (if (= conflict :peer-set) id other-id)
                                                         :redo-changes)]
    (t/is (= (cond
               (= conflict :original-reference) [:set-token-theme :set-token-theme]
               conflict [:set-token-theme]
               :else [:set-token-set :set-token-theme :set-token-theme])
             (mapv (comp :type first) steps)))
    (t/is (= (when (or (= conflict :original-reference) (nil? conflict)) #{ref})
             (:sets (tokens/get-theme lib (:id theme)))))
    (t/is (= id (tokens/get-id (tokens/get-set-by-name lib (if conflict "Color/Old" "Color/Brand")))))
    (t/is (= "8px" (-> (tokens/get-set lib id) (tokens/get-token-by-name- "spacing") :value)))
    (t/is (= #{"Stable"} (:sets (tokens/get-theme lib (:id stable)))))))

(t/deftest redo-keeps-a-theme-whose-set-is-renamed-between-discarded-imports
  (check-theme-after-rename-between-imports nil))

(t/deftest redo-does-not-use-a-rename-that-was-discarded-to-protect-a-peer-edit
  (check-theme-after-rename-between-imports :peer-set))

(t/deftest redo-of-a-rename-does-not-restore-content-from-a-discarded-import
  (check-theme-after-rename-between-imports :imported-content))

(t/deftest a-theme-using-the-original-name-survives-skipping-an-unsafe-rename
  (check-theme-after-rename-between-imports :original-reference))

(t/deftest a-safe-theme-read-does-not-hide-a-stacked-write-to-the-same-name
  (check-theme-after-rename-between-imports :mixed-write))

(defn- check-rename-round-trip-after-import
  [extra-name]
  (let [{:keys [state file-id before other-id brand]} (import-history :different-id)
        extra    (when extra-name (tokens/make-token-set :name extra-name))
        theme    (when extra (tokens/make-token-theme :name "Independent" :sets #{extra-name}))
        initial  (cond-> before extra (tokens/add-set extra) theme (tokens/add-theme theme))
        imported (tokens/update-set before other-id #(tokens/set-description % "Imported"))
        state    (-> state
                     (assoc-in [:files file-id :data :tokens-lib] initial)
                     (import-library file-id imported)
                     (append-token-builder file-id pcb/rename-token-set-group ["Color"] "Palette")
                     (undo-token-actions file-id 2))
        {:keys [history lib steps]} (reconcile-and-replay-tokens state file-id other-id :redo-changes)
        reverted (:tokens-lib (reduce cpc/process-changes {:tokens-lib lib} (map :undo-changes (reverse (:items history)))))]
    (t/is (= (if extra [] [:rename-token-set-group]) (mapv (comp :type first) steps)))
    (t/is (= (tokens/get-id brand) (tokens/get-id (tokens/get-set-by-name lib (if extra "Color/Brand" "Palette/Brand")))))
    (t/is (= (tokens/get-id brand) (tokens/get-id (tokens/get-set-by-name reverted "Color/Brand"))))
    (t/is (= "Peer edit" (tokens/get-description (tokens/get-set reverted other-id))))
    (when extra
      (t/is (= extra-name (tokens/get-name (tokens/get-set reverted (tokens/get-id extra)))))
      (t/is (= #{extra-name} (:sets (tokens/get-theme reverted (:id theme))))))))

(t/deftest redo-cannot-expose-an-inverse-that-would-rename-an-extra-set
  (check-rename-round-trip-after-import "Palette/Extra"))

(t/deftest redo-cannot-expose-an-inverse-that-would-rename-an-extra-nested-set
  (check-rename-round-trip-after-import "Palette/Nested/Extra"))

(t/deftest a-safe-group-rename-can-still-be-redone-and-undone
  (check-rename-round-trip-after-import nil))

(defn- check-token-edit-after-discarded-import
  [variant]
  (let [{:keys [state file-id before other-id brand]} (import-history :different-id)
        id       (tokens/get-id brand)
        spacing  (tokens/make-token :name "spacing" :type :spacing :value "8px")
        imported (case variant
                   :other-id (tokens/reid (assoc spacing :value "16px") (uuid/next))
                   :other-value (assoc spacing :value "16px")
                   :occupied (tokens/reid spacing (uuid/next))
                   :create (tokens/make-token :name "gap" :type :spacing :value "4px")
                   spacing)
        before   (tokens/update-set before id #(-> % (tokens/rename "Color/Old") (tokens/add-token- spacing)))
        lib      (cond-> (tokens/update-set before other-id #(tokens/set-description % "Imported"))
                   (#{:other-id :other-value} variant) (tokens/update-set id #(tokens/add-token- % imported))
                   (= variant :occupied) (tokens/delete-token id (:id spacing)))
        edit     (tokens/set-description imported "Edited description")
        theme    (tokens/make-token-theme :name "Independent" :sets #{"Stable"})
        safe?    (#{:same :create} variant)
        state    (-> state
                     (assoc-in [:files file-id :data :tokens-lib] before)
                     (import-library file-id lib)
                     (cond-> (#{:other-id :other-value} variant)
                       (append-token-builder file-id pcb/rename-token-set id "Color/Brand"))
                     (append-token-builder file-id pcb/set-token id (:id edit) edit)
                     (append-theme file-id theme))
        state    (undo-token-actions state file-id (count (get-in state [:workspace-undo :items])))
        {:keys [steps lib]} (reconcile-and-replay-tokens state file-id other-id :redo-changes)
        token    (tokens/get-token-by-name lib "Color/Old" (:name edit))]
    (t/is (= (if safe? [:set-token :set-token-theme] [:set-token-theme]) (mapv (comp :type first) steps)))
    (t/is (= (:id spacing) (:id (tokens/get-token-by-name lib "Color/Old" "spacing"))))
    (t/is (= "8px" (:value (tokens/get-token-by-name lib "Color/Old" "spacing"))))
    (t/is (= (if safe? "Edited description" "") (:description token)))
    (t/is (= #{"Stable"} (:sets (tokens/get-theme lib (:id theme)))))))

(t/deftest redo-cannot-restore-a-token-imported-under-an-existing-name
  (check-token-edit-after-discarded-import :other-id))

(t/deftest redo-cannot-restore-an-imported-value-with-the-same-token-id
  (check-token-edit-after-discarded-import :other-value))

(t/deftest redo-can-edit-the-same-token-with-the-same-definition
  (check-token-edit-after-discarded-import :same))

(t/deftest redo-can-create-a-token-at-a-free-name
  (check-token-edit-after-discarded-import :create))

(t/deftest redo-cannot-create-a-token-at-a-name-the-import-would-free
  (check-token-edit-after-discarded-import :occupied))

(t/deftest undo-of-a-token-edit-does-not-replace-the-current-imported-token
  (let [{:keys [state file-id before other-id brand]} (import-history :different-id)
        id       (tokens/get-id brand)
        spacing  (tokens/make-token :name "spacing" :type :spacing :value "8px")
        other    (tokens/reid (assoc spacing :value "16px") (uuid/next))
        initial  (tokens/add-token before id spacing)
        state    (-> state
                     (assoc-in [:files file-id :data :tokens-lib] initial)
                     (append-token-builder file-id pcb/set-token id (:id spacing) (tokens/set-description spacing "Edited"))
                     (import-library file-id (tokens/add-token before id other)))
        {:keys [steps lib]} (reconcile-and-replay-tokens state file-id other-id :undo-changes)]
    (t/is (empty? steps))
    (t/is (nil? (tokens/get-token lib id (:id spacing))))
    (t/is (= "16px" (:value (tokens/get-token lib id (:id other)))))))

(t/deftest a-token-deletion-needs-the-token-id-not-just-the-name
  (let [{:keys [state file-id before other-id brand]} (import-history :different-id)
        id       (tokens/get-id brand)
        spacing  (tokens/make-token :name "spacing" :type :spacing :value "8px")
        other    (tokens/reid spacing (uuid/next))
        state    (-> state
                     (assoc-in [:files file-id :data :tokens-lib] (tokens/add-token before id spacing))
                     (import-library file-id (tokens/add-token before id other))
                     (append-token-builder file-id pcb/set-token id (:id other) nil)
                     (undo-token-actions file-id 2))
        {:keys [steps lib]} (reconcile-and-replay-tokens state file-id other-id :redo-changes)]
    (t/is (empty? steps))
    (t/is (= (:id spacing) (:id (tokens/get-token-by-name lib "Color/Brand" "spacing"))))))

(t/deftest a-later-token-edit-uses-the-definition-and-name-left-by-an-earlier-edit
  (let [{:keys [state file-id before other-id brand]} (import-history :different-id)
        id       (tokens/get-id brand)
        spacing  (tokens/make-token :name "spacing" :type :spacing :value "8px")
        gap      (tokens/rename (assoc spacing :value "12px") "gap")
        before   (tokens/add-token before id spacing)
        imported (tokens/update-set before other-id #(tokens/set-description % "Imported"))
        state    (-> state
                     (assoc-in [:files file-id :data :tokens-lib] before)
                     (import-library file-id imported)
                     (append-token-builder file-id pcb/set-token id (:id spacing) gap)
                     (append-token-builder file-id pcb/set-token id (:id spacing) (tokens/set-description gap "Edited"))
                     (undo-token-actions file-id 3))
        {:keys [steps lib]} (reconcile-and-replay-tokens state file-id other-id :redo-changes)]
    (t/is (= [:set-token :set-token] (mapv (comp :type first) steps)))
    (t/is (nil? (tokens/get-token-by-name lib "Color/Brand" "spacing")))
    (t/is (= "12px" (:value (tokens/get-token-by-name lib "Color/Brand" "gap"))))
    (t/is (= "Edited" (:description (tokens/get-token-by-name lib "Color/Brand" "gap"))))))

(t/deftest redo-does-not-overwrite-a-group-destination-left-by-a-discarded-import
  (let [{:keys [state file-id before other-id brand]} (import-history :different-id)
        id     (tokens/get-id brand)
        extra  (tokens/make-token-set :name "Palette/Nested/Existing")
        state  (-> state
                   (update-in [:files file-id :data :tokens-lib] tokens/add-set extra)
                   (import-library file-id before)
                   (append-token-builder file-id pcb/move-token-set-group
                                         {:from-path ["Color"] :to-path ["Palette"]})
                   (undo-token-actions file-id 2))
        {:keys [steps lib]} (reconcile-and-replay-tokens state file-id other-id :redo-changes)]
    (t/is (empty? steps))
    (t/is (= id (tokens/get-id (tokens/get-set-by-name lib "Color/Brand"))))
    (t/is (= (tokens/get-id extra) (tokens/get-id (tokens/get-set-by-name lib "Palette/Nested/Existing"))))))

(t/deftest redo-does-not-move-a-set-using-a-different-anchor
  (let [{:keys [state file-id before other-id brand]} (import-history :different-id)
        imported (tokens/add-set before (tokens/make-token-set :name "Stable"))
        state    (-> state
                     (import-library file-id imported)
                     (append-token-builder file-id pcb/move-token-set
                                           {:from-path ["Color" "Brand"] :to-path ["Brand"]
                                            :before-path ["Stable"] :before-group? false})
                     (undo-token-actions file-id 2))
        {:keys [steps lib]} (reconcile-and-replay-tokens state file-id other-id :redo-changes)]
    (t/is (empty? steps))
    (t/is (= (tokens/get-id brand) (tokens/get-id (tokens/get-set-by-name lib "Color/Brand"))))
    (t/is (nil? (tokens/get-set-by-name lib "Brand")))))

(defn- token-builder
  [state file-id]
  (-> (pcb/empty-changes)
      (pcb/with-library-data (get-in state [:files file-id :data]))))

(defn- check-edits-around-a-discarded-token-import
  [imported-value]
  (let [{:keys [state file-id before other-id brand]} (import-history :different-id)
        set-id   (tokens/get-id brand)
        spacing  (tokens/make-token :name "spacing" :type :spacing :value "16px")
        token-id (:id spacing)
        smaller  (assoc spacing :value "8px")
        initial  (tokens/add-token before set-id spacing)
        imported (-> initial
                     (tokens/add-token set-id (assoc spacing :value imported-value))
                     (tokens/update-set other-id #(tokens/set-description % "Imported")))
        edit     (tokens/set-description (tokens/get-token imported set-id token-id) "Edited")
        state    (-> state
                     (assoc-in [:files file-id :data :tokens-lib] initial)
                     (append-token-builder file-id pcb/set-token set-id token-id smaller)
                     (import-library file-id imported)
                     (append-token-builder file-id pcb/set-token set-id token-id edit)
                     (undo-token-actions file-id 3))
        {:keys [steps lib]} (reconcile-and-replay-tokens state file-id other-id :redo-changes)
        final    (tokens/get-token-by-name lib "Color/Brand" "spacing")
        safe?    (= imported-value "8px")]
    (t/is (= (if safe? [["8px" ""] ["8px" "Edited"]] [["8px" ""]])
             (mapv (comp (juxt :value :description) :attrs first) steps)))
    (t/is (= [token-id "8px" (if safe? "Edited" "")] ((juxt :id :value :description) final)))))

(t/deftest a-token-edit-cannot-recover-an-imported-value-after-a-surviving-edit
  (check-edits-around-a-discarded-token-import "16px"))

(t/deftest a-token-edit-can-use-the-same-value-from-a-surviving-edit
  (check-edits-around-a-discarded-token-import "8px"))

(t/deftest a-token-can-reuse-a-name-that-a-surviving-rename-vacated
  (let [{:keys [state file-id before other-id brand]} (import-history :different-id)
        set-id   (tokens/get-id brand)
        spacing  (tokens/make-token :name "spacing" :type :spacing :value "8px")
        gap      (tokens/rename spacing "gap")
        new      (tokens/make-token :name "spacing" :type :spacing :value "4px")
        initial  (tokens/add-token before set-id spacing)
        imported (-> before
                     (tokens/add-token set-id gap)
                     (tokens/update-set other-id #(tokens/set-description % "Imported")))
        state    (-> state
                     (assoc-in [:files file-id :data :tokens-lib] initial)
                     (append-token-builder file-id pcb/set-token set-id (:id spacing) gap)
                     (import-library file-id imported)
                     (append-token-builder file-id pcb/set-token set-id (:id new) new)
                     (undo-token-actions file-id 3))
        {:keys [steps lib]} (reconcile-and-replay-tokens state file-id other-id :redo-changes)]
    (t/is (= [(:id gap) (:id new)] (mapv (comp :token-id first) steps)))
    (t/is (= (:id gap) (:id (tokens/get-token-by-name lib "Color/Brand" "gap"))))
    (t/is (= (:id new) (:id (tokens/get-token-by-name lib "Color/Brand" "spacing"))))))

(defn- check-theme-round-trip-after-omitting-a-rename
  [direction occupied?]
  (let [{:keys [state file-id before other-id brand]} (import-history :different-id)
        set-id    (tokens/get-id brand)
        spacing   (tokens/make-token :name "spacing" :type :spacing :value "8px")
        stable    (tokens/make-token-theme :name "Existing theme" :sets #{"Stable"})
        old       (assoc stable :sets #{"Color/Old"})
        redo?     (= direction :redo-changes)
        occupant  (when occupied? (tokens/make-token-set :name "Color/Brand"))
        initial   (cond-> (-> before
                              (tokens/update-set set-id #(tokens/rename % "Color/Old"))
                              (tokens/add-token set-id spacing)
                              (tokens/add-theme (if redo? old stable)))
                    occupant (tokens/add-set occupant))
        state     (assoc-in state [:files file-id :data :tokens-lib] initial)
        import    (fn [state]
                    (let [lib (get-in state [:files file-id :data :tokens-lib])
                          lib (cond-> (tokens/add-token lib set-id (assoc spacing :value "16px"))
                                occupant (tokens/delete-set (tokens/get-id occupant)))]
                      (import-library state file-id lib)))
        rename    #(append-token-builder % file-id pcb/rename-token-set set-id "Color/Brand")
        edit      #(append-theme % file-id (if redo? stable old))
        state     (if redo?
                    (-> state import rename edit (undo-token-actions file-id 3))
                    (-> state edit rename import))
        {:keys [history lib steps]} (reconcile-and-replay-tokens state file-id other-id direction)
        opposite  (if redo? :undo-changes :redo-changes)
        entries   (cond-> (:items history) redo? reverse)
        reverted  (:tokens-lib (reduce cpc/process-changes {:tokens-lib lib} (map opposite entries)))]
    (t/is (empty? steps))
    (t/is (= (if redo? #{"Color/Old"} #{"Color/Brand"}) (:sets (tokens/get-theme reverted (:id stable)))))
    (t/is (= set-id (tokens/get-id (tokens/get-set-by-name reverted (if redo? "Color/Old" "Color/Brand")))))
    (when occupant
      (t/is (= (tokens/get-id occupant) (tokens/get-id (tokens/get-set-by-name reverted "Color/Brand")))))))

(t/deftest redo-cannot-leave-a-theme-inverse-with-an-unbound-set-name
  (check-theme-round-trip-after-omitting-a-rename :redo-changes false))

(t/deftest redo-cannot-leave-a-theme-inverse-pointing-to-another-set
  (check-theme-round-trip-after-omitting-a-rename :redo-changes true))

(t/deftest undo-cannot-leave-a-theme-redo-with-an-unbound-set-name
  (check-theme-round-trip-after-omitting-a-rename :undo-changes false))

(t/deftest a-theme-edit-can-round-trip-when-the-reference-on-return-is-intact
  (let [{:keys [state file-id before other-id brand]} (import-history :different-id)
        id       (tokens/get-id brand)
        spacing  (tokens/make-token :name "spacing" :type :spacing :value "8px")
        theme    (tokens/make-token-theme :name "Existing theme" :sets #{"Color/Old"})
        initial  (-> before
                     (tokens/update-set id #(tokens/rename % "Color/Old"))
                     (tokens/add-token id spacing)
                     (tokens/add-theme theme))
        imported (tokens/add-token initial id (assoc spacing :value "16px"))
        state    (-> state
                     (assoc-in [:files file-id :data :tokens-lib] initial)
                     (import-library file-id imported)
                     (append-token-builder file-id pcb/rename-token-set id "Color/Brand")
                     (import-library file-id imported)
                     (append-theme file-id (assoc theme :sets #{"Stable"}))
                     (undo-token-actions file-id 4))
        {:keys [history lib steps]} (reconcile-and-replay-tokens state file-id other-id :redo-changes)
        reverted (:tokens-lib (reduce cpc/process-changes {:tokens-lib lib} (map :undo-changes (reverse (:items history)))))]
    (t/is (= [:set-token-theme] (mapv (comp :type first) steps)))
    (t/is (= #{"Stable"} (:sets (tokens/get-theme lib (:id theme)))))
    (t/is (= #{"Color/Old"} (:sets (tokens/get-theme reverted (:id theme)))))
    (t/is (= id (tokens/get-id (tokens/get-set-by-name reverted "Color/Old"))))))

(t/deftest a-stacked-theme-inverse-uses-a-name-restored-earlier-in-its-return-vector
  (let [{:keys [state file-id before other-id brand]} (import-history :different-id)
        id      (tokens/get-id brand)
        theme   (tokens/make-token-theme :name "Existing theme" :sets #{"Color/Brand"})
        initial (tokens/add-theme before theme)
        state   (-> state
                    (assoc-in [:files file-id :data :tokens-lib] initial)
                    (import-library file-id (tokens/update-set initial other-id #(tokens/set-description % "Imported")))
                    (append-theme file-id (assoc theme :sets #{"Stable"})))
        rename  (pcb/rename-token-set (token-builder state file-id) id "Color/Next")
        state   (-> state
                    (append-token-action file-id rename true)
                    (undo-token-actions file-id 2))
        {:keys [history lib steps]} (reconcile-and-replay-tokens state file-id other-id :redo-changes)
        reverted (:tokens-lib (reduce cpc/process-changes {:tokens-lib lib} (map :undo-changes (reverse (:items history)))))]
    (t/is (= [[:set-token-theme :set-token-set]] (mapv #(mapv :type %) steps)))
    (t/is (nil? (tokens/get-set-by-name lib "Color/Brand")))
    (t/is (= #{"Color/Brand"} (:sets (tokens/get-theme reverted (:id theme)))))
    (t/is (= id (tokens/get-id (tokens/get-set-by-name reverted "Color/Brand"))))))

(defn- check-theme-return-with-extra-set
  [binding stack?]
  (let [{:keys [state file-id before other-id brand]} (import-history :different-id)
        id       (tokens/get-id brand)
        spacing  (tokens/make-token :name "spacing" :type :spacing :value "8px")
        extra    (tokens/make-token-set :name "Extra")
        prior    (case binding
                   :missing nil
                   :different (tokens/reid extra (uuid/next))
                   :same extra)
        theme    (tokens/make-token-theme :name "Existing theme" :sets #{"Color/Old"})
        side     (tokens/make-token-theme :name "Independent" :sets #{"Stable"})
        initial  (cond-> (-> before
                             (tokens/update-set id #(tokens/rename % "Color/Old"))
                             (tokens/add-token id spacing)
                             (tokens/add-theme theme))
                   prior (tokens/add-set prior))
        imported (tokens/add-token initial id (assoc spacing :value "16px"))
        returns  #{"Color/Old" "Extra"}
        next-lib (-> imported
                     (tokens/add-set extra)
                     (tokens/update-theme (:id theme) #(assoc % :sets returns)))
        state    (-> state
                     (assoc-in [:files file-id :data :tokens-lib] initial)
                     (import-library file-id imported)
                     (append-token-builder file-id pcb/rename-token-set id "Color/Brand")
                     (import-library file-id next-lib))
        edit     (pcb/set-token-theme (token-builder state file-id) (:id theme) (assoc theme :sets #{"Stable"}))
        state    (append-token-action state file-id edit false)
        state    (if stack?
                   (let [rename (pcb/rename-token-set (token-builder state file-id) (tokens/get-id extra) "Spare")]
                     (append-token-action state file-id rename true))
                   state)
        state    (-> state (append-theme file-id side) (undo-token-actions file-id 5))
        {:keys [history lib steps]} (reconcile-and-replay-tokens state file-id other-id :redo-changes)
        undo     (mapv :undo-changes (reverse (:items history)))
        reverted (:tokens-lib (reduce cpc/process-changes {:tokens-lib lib} undo))
        safe?    (= binding :same)]
    (t/is (= returns (-> edit :undo-changes first :attrs :sets)))
    (when-not safe?
      (t/is (= [[:set-token-theme]] (mapv #(mapv :type %) steps))))
    (t/is (= #{"Stable"} (:sets (tokens/get-theme lib (:id side)))))
    (t/is (= (if safe? #{"Stable"} #{"Color/Old"}) (:sets (tokens/get-theme lib (:id theme)))))
    (t/is (= (if safe? returns #{"Color/Old"}) (:sets (tokens/get-theme reverted (:id theme)))))
    (t/is (= (some-> prior tokens/get-id) (tokens/get-id (tokens/get-set-by-name reverted "Extra"))))
    (t/is (= id (tokens/get-id (tokens/get-set-by-name reverted "Color/Old"))))
    (when safe?
      (t/is (= (if stack?
                 [[:set-token-theme :set-token-set] [:set-token-theme]]
                 [[:set-token-theme] [:set-token-theme]])
               (mapv #(mapv :type %) steps))))
    (when stack?
      (t/is (nil? (tokens/get-set-by-name lib "Extra")))
      (t/is (= [:set-token-set :set-token-theme] (mapv :type (peek undo)))))))

(t/deftest redo-cannot-leave-a-theme-inverse-with-another-unbound-set-name
  (check-theme-return-with-extra-set :missing false))

(t/deftest redo-cannot-leave-a-theme-inverse-with-another-set-bound-to-the-wrong-id
  (check-theme-return-with-extra-set :different false))

(t/deftest redo-and-undo-can-restore-all-the-themes-set-references
  (check-theme-return-with-extra-set :same false))

(t/deftest a-stacked-theme-return-check-sees-the-set-name-restored-earlier
  (check-theme-return-with-extra-set :same true))

(t/deftest a-theme-read-within-one-commit-uses-the-name-at-that-step
  (let [{:keys [state file-id before other-id brand]} (import-history :different-id)
        imported (tokens/update-set before other-id #(tokens/set-description % "Imported"))
        theme    (tokens/make-token-theme :name "Before rename" :sets #{"Color/Brand"})
        state    (import-library state file-id imported)
        create   (pcb/set-token-theme (token-builder state file-id) (:id theme) theme)
        renamed  (-> (apply-history-changes state file-id (:redo-changes create))
                     (token-builder file-id)
                     (pcb/rename-token-set-group ["Color"] "Palette"))
        state    (-> state
                     (append-token-action file-id (pcb/concat-changes create renamed) false)
                     (undo-token-actions file-id 2))
        {:keys [steps lib]} (reconcile-and-replay-tokens state file-id other-id :redo-changes)]
    (t/is (= [[:set-token-theme :rename-token-set-group]] (mapv #(mapv :type %) steps)))
    (t/is (= #{"Palette/Brand"} (:sets (tokens/get-theme lib (:id theme)))))
    (t/is (= (tokens/get-id brand) (tokens/get-id (tokens/get-set-by-name lib "Palette/Brand"))))))

(t/deftest a-discarded-stacked-entry-does-not-publish-its-safe-prefix
  (let [{:keys [state file-id after other-id]} (import-history :different-id)
        stable (tokens/get-id (tokens/get-set-by-name after "Stable"))
        theme  (tokens/make-token-theme :name "Needs the prefix" :sets #{"Palette/Stable"})
        state  (import-library state file-id after)
        rename (pcb/rename-token-set (token-builder state file-id) stable "Palette/Stable")
        state  (append-token-action state file-id rename false)
        group  (pcb/rename-token-set-group (token-builder state file-id) ["Color"] "Other")
        state  (-> state
                   (append-token-action file-id group true)
                   (append-theme file-id theme)
                   (undo-token-actions file-id 3))
        {:keys [steps lib]} (reconcile-and-replay-tokens state file-id other-id :redo-changes)]
    (t/is (empty? steps))
    (t/is (nil? (tokens/get-theme lib (:id theme))))
    (t/is (nil? (tokens/get-set-by-name lib "Palette/Stable")))))

(t/deftest both-swaps-in-one-discarded-stack-count-in-the-original-sequence
  (let [{:keys [state file-id after before other-id]} (import-history :different-id)
        theme  (tokens/make-token-theme :name "Original set" :sets #{"Palette/Brand"})
        state  (import-library state file-id after)
        second (library-import (get-in state [:files file-id :data]) before)
        state  (-> state
                   (append-token-action file-id second true)
                   (append-token-builder file-id pcb/rename-token-set-group ["Color"] "Palette")
                   (append-theme file-id theme)
                   (undo-token-actions file-id 3))
        {:keys [steps lib]} (reconcile-and-replay-tokens state file-id other-id :redo-changes)]
    (t/is (= [:rename-token-set-group :set-token-theme] (mapv (comp :type first) steps)))
    (t/is (= #{"Palette/Brand"} (:sets (tokens/get-theme lib (:id theme)))))))

(t/deftest undo-checks-a-stacked-theme-before-the-inverse-rename
  (let [{:keys [state file-id before other-id brand]} (import-history :different-id)
        theme (tokens/make-token-theme :name "Original theme" :sets #{"Palette/Brand"})
        state (-> state
                  (assoc-in [:files file-id :data :tokens-lib]
                            (tokens/add-theme (tokens/rename-set-group before ["Color"] "Palette") theme))
                  (append-token-builder file-id pcb/rename-token-set-group ["Palette"] "Color"))
        drop  (pcb/set-token-theme (token-builder state file-id) (:id theme) nil)
        state (append-token-action state file-id drop true)
        lib   (get-in state [:files file-id :data :tokens-lib])
        state (import-library state file-id (tokens/update-set lib other-id #(tokens/set-description % "Imported")))
        {:keys [steps lib]} (reconcile-and-replay-tokens state file-id other-id :undo-changes)]
    (t/is (= [[:set-token-theme :rename-token-set-group]] (mapv #(mapv :type %) steps)))
    (t/is (= #{"Palette/Brand"} (:sets (tokens/get-theme lib (:id theme)))))
    (t/is (= (tokens/get-id brand) (tokens/get-id (tokens/get-set-by-name lib "Palette/Brand"))))))

(t/deftest an-omitted-swap-does-not-change-a-binding-in-another-vern
  (let [{:keys [state file-id before after other-id]} (import-history :different-id)
        theme (tokens/make-token-theme :name "Theme in other version" :sets #{"Color/Brand"})
        state (import-library state file-id after)
        old   (-> state
                  (assoc-in [:files file-id :vern] 2)
                  (assoc-in [:files file-id :data :tokens-lib] before)
                  (append-theme file-id theme))
        state (-> (assoc state :workspace-undo (:workspace-undo old))
                  (assoc-in [:files file-id :data :tokens-lib] before)
                  (assoc-in [:workspace-undo :index] -1))
        kept  (reconcile-library-conflict state file-id other-id)]
    (t/is (= [(:id theme)] (mapv (comp :id first :redo-changes) (:items kept))))))

(t/deftest a-group-discard-rechecks-the-prefix-in-the-other-file
  (let [{:keys [state file-id before after other-id]} (import-history :different-id)
        [linked g1 g2] (repeatedly 3 uuid/next)
        state   (assoc-in state [:files linked] {:id linked :vern 3 :data {:tokens-lib before}})
        import  (fn [state id lib stack? group]
                  (append-token-action state id (library-import (get-in state [:files id :data]) lib) stack? group))
        bridge  (fn [state group stack? name]
                  (let [theme (tokens/make-token-theme :name name)]
                    (append-token-action state file-id (pcb/set-token-theme (token-builder state file-id) (:id theme) theme)
                                         stack? group)))
        state   (-> state
                    (import file-id after false g1)
                    (import linked after false g2)
                    (import linked before false g1)
                    (bridge g1 false "First action")
                    (bridge g2 true "Second action")
                    (append-token-builder linked pcb/rename-token-set-group ["Color"] "Palette"))
        undo    (:workspace-undo state)
        ;; Each inverse uses its own file, even though history shares one cursor.
        state   (undo-token-actions state file-id 5)
        base    (get-in state [:files file-id :data])
        peer    (tokens/set-description (tokens/get-set (:tokens-lib base) other-id) "Peer edit")
        patch   (pcb/set-token-set (token-builder state file-id) other-id peer)
        after   (cpc/process-changes base (:redo-changes patch))
        kept    (history/reconcile (assoc undo :index -1) file-id 3 base after [] {:files (:files state)})]
    (t/is (= [(peek (:items undo))] (:items kept)))
    (t/is (= #{g1 g2} (:invalidated-groups kept)))))

(t/deftest a-pending-token-edit-does-not-prove-the-content-of-a-saved-rename
  (let [{:keys [state file-id before other-id brand]} (import-history :different-id)
        id       (tokens/get-id brand)
        spacing  (tokens/make-token :name "spacing" :type :spacing :value "8px")
        before   (tokens/update-set before id #(tokens/add-token- % spacing))
        imported (tokens/update-set before other-id #(tokens/set-description % "Imported"))
        theme    (tokens/make-token-theme :name "Renamed set" :sets #{"Palette/Brand"})
        state    (-> state
                     (assoc-in [:files file-id :data :tokens-lib] before)
                     (import-library file-id imported)
                     (append-token-builder file-id pcb/rename-token-set id "Palette/Brand")
                     (append-theme file-id theme)
                     (undo-token-actions file-id 3))
        data     (get-in state [:files file-id :data])
        peer     (tokens/set-description (tokens/get-set before other-id) "Peer edit")
        patch    (pcb/set-token-set (token-builder state file-id) other-id peer)
        pending  (pcb/set-token (token-builder state file-id) id (:id spacing) (assoc spacing :value "4px"))
        after    (cpc/process-changes data (:redo-changes patch))
        result   (history/reconcile (:workspace-undo state) file-id 3 data after [pending])]
    (t/is (empty? (:items result)))
    (t/is (= "4px" (-> (cpc/process-changes after (:redo-changes pending))
                       :tokens-lib
                       (tokens/get-token id (:id spacing))
                       :value)))))

(t/deftest a-stacked-import-only-invalidates-references-to-its-own-library
  (let [{:keys [state file-id before after other-id]} (import-history :different-id)
        other  (uuid/next)
        a      (tokens/make-token-theme :name "Imported theme" :sets #{"Color/Brand"})
        b      (tokens/make-token-theme :name "Other file" :sets #{"Color/Brand"})
        side   (tokens/make-token-theme :name "Stacked theme")
        state  (assoc-in state [:files other] {:id other :vern 3 :data {:tokens-lib before}})
        state  (-> (append-token-action state other (theme-edit (get-in state [:files other :data]) (:id side) side) false)
                   (append-token-action file-id (library-import (get-in state [:files file-id :data]) after) true)
                   (append-theme file-id a)
                   (append-theme other b))
        undo   (:workspace-undo state)
        stacked (first (:items undo))
        ;; Reverse each commit in its own file; the stack just shares a cursor.
        state  (undo-token-actions state file-id 3)
        kept   (reconcile-library-conflict state file-id other-id)]
    (t/is (= 2 (count (:origins stacked))))
    (t/is (= [(peek (:items undo))] (:items kept)))
    (t/is (= -1 (:index kept)))))

(t/deftest redo-cannot-restore-a-theme-reference-to-a-missing-or-different-set
  (let [[set-id theme-id other-id] (repeatedly 3 uuid/next)
        put   (set-definition set-id "Brand")
        theme (theme-definition theme-id "Brand")
        data  (cpc/process-changes {} [put])
        undo  (assoc (tracked-history data [theme (without-definition theme)]) :index -1)
        check (fn [changes]
                (:items (history/reconcile undo (cthi/id :file) 0 data (cpc/process-changes data changes) [])))]
    (t/is (empty? (check [(without-definition put)])))
    (t/is (empty? (check [(set-definition set-id "Renamed")])))
    (t/is (empty? (check [(without-definition put) (set-definition other-id "Brand")])))
    (t/is (= [theme] (mapv (comp first :redo-changes) (check [(set-definition other-id "Independent")]))))))

(t/deftest redo-cannot-restore-a-theme-when-its-set-creation-was-discarded
  (let [[set-id theme-id] (repeatedly 2 uuid/next)
        put   (set-definition set-id "Brand")
        theme (theme-definition theme-id "Brand")
        data  (cpc/process-changes {} [(set-definition (uuid/next) "Independent")])
        undo  (assoc (tracked-history data [put (without-definition put)] [theme (without-definition theme)]) :index -1)
        after (cpc/process-changes data [(set-definition set-id "Peer")])
        kept  (history/reconcile undo (cthi/id :file) 0 data after [])]
    (t/is (empty? (:items kept)))))

(t/deftest a-reference-can-follow-the-same-set-through-undo-of-a-rename
  (let [[set-id theme-id] (repeatedly 2 uuid/next)
        put    (set-definition set-id "Brand")
        rename (set-definition set-id "Renamed")
        before (cpc/process-changes {} [put rename])
        after  (cpc/process-changes before [(theme-definition theme-id "Renamed")])
        keep   (kept-actions before after [put (without-definition put)] [rename put])
        result (cpc/process-changes after [put])]
    (t/is (= [rename] keep))
    (t/is (= #{"Brand"} (:sets (tokens/get-theme (:tokens-lib result) theme-id))))))

(t/deftest undo-cannot-delete-a-set-after-discarding-the-removal-of-its-theme-reference
  (let [[set-id theme-id] (repeatedly 2 uuid/next)
        put    (set-definition set-id "Brand")
        theme  (theme-definition theme-id "Brand")
        before (cpc/process-changes {} [put theme])
        after  (cpc/process-changes before [(assoc-in theme [:attrs :description] "Peer")])]
    (t/is (empty? (kept-actions before after [put (without-definition put)] [theme (without-definition theme)])))))

(t/deftest undo-of-a-group-move-keeps-a-reference-to-the-same-set
  (let [[set-id theme-id] (repeatedly 2 uuid/next)
        put    (set-definition set-id "Old/Brand")
        move   {:type :move-token-set-group :from-path ["Old"] :to-path ["New"]
                :before-path nil :before-group nil}
        undo   (assoc move :from-path ["New"] :to-path ["Old"])
        before (cpc/process-changes {} [put move])
        after  (cpc/process-changes before [(theme-definition theme-id "New/Brand")])
        result (cpc/process-changes after [undo])]
    (t/is (= [move] (kept-actions before after [move undo])))
    (t/is (= #{"Old/Brand"} (:sets (tokens/get-theme (:tokens-lib result) theme-id))))))

(t/deftest undo-of-a-rename-cannot-bind-a-peer-reference-at-the-old-name
  (let [[set-id theme-id] (repeatedly 2 uuid/next)
        put    (set-definition set-id "Brand")
        rename (set-definition set-id "Renamed")
        before (cpc/process-changes {} [put rename])
        after  (cpc/process-changes before [(theme-definition theme-id "Brand")])]
    (t/is (empty? (kept-actions before after [rename put])))))

(t/deftest a-set-reorder-does-not-change-a-theme-reference
  (let [[set-id theme-id other-id] (repeatedly 3 uuid/next)
        before (cpc/process-changes {} [(set-definition set-id "Brand")
                                        (set-definition other-id "Other")])
        move   {:type :move-token-set :from-path ["Brand"] :to-path ["Brand"]
                :before-path ["Other"] :before-group false}
        after  (cpc/process-changes before [(theme-definition theme-id "Brand")])]
    (t/is (= [move] (kept-actions before after [move (assoc move :before-path nil)])))))

(t/deftest removing-one-theme-action-does-not-remove-a-theme-that-reads-the-same-set
  (let [[set-id light-id dark-id] (repeatedly 3 uuid/next)
        light  (assoc-in (theme-definition light-id "Brand") [:attrs :name] "Light")
        dark   (assoc-in (theme-definition dark-id "Brand") [:attrs :name] "Dark")
        before (cpc/process-changes {} [(set-definition set-id "Brand") light dark])
        after  (cpc/process-changes before [(assoc-in light [:attrs :description] "Peer")])]
    (t/is (= [dark] (kept-actions before after [light (without-definition light)] [dark (without-definition dark)])))))

(t/deftest a-save-that-creates-both-set-and-token-proves-both-dates
  (let [[id token-id] (repeatedly 2 uuid/next)
        put    {:type :set-token-set :id id :attrs {:id id :name "Brand"}}
        color  {:type :set-token :set-id id :token-id token-id
                :attrs {:id token-id :type :color :name "Paint" :value "#000000"}}
        before (cpc/process-changes {} [put color])
        date   (js/Date. 12000)
        lib    (tokens/update-set (:tokens-lib before) id
                                  #(tokens/map->token-set
                                    :id id :name "Brand" :description "" :modified-at date
                                    :tokens {"Paint" (assoc (tokens/get-token- % token-id) :modified-at date)}))
        undo   (tracked-history before [put (assoc put :attrs nil)] [color (assoc color :attrs nil)])
        clocks (history/confirmed-clocks [{:redo-changes [put color]}]
                                         #{}
                                         [{:type :patch-data :set {:tokens-lib lib}}])
        read   (fn [clocks]
                 (history/reconcile undo (cthi/id :file) 0 before (assoc before :tokens-lib lib) [] {:clocks clocks}))]
    (t/is (= undo (read clocks)))
    (t/is (empty? (:items (read {}))))))

(t/deftest a-resource-clock-comes-from-the-final-structural-replacement
  (let [id      (uuid/next)
        date    (js/Date. 12000)
        color   {:id id :name "Brand" :color "#000000"}
        commits [{:redo-changes [{:type :mod-color :color color}]}]
        entry   {:type :patch-entry :section :colors :id id}
        changes [(assoc entry :op :replace :value (assoc color :modified-at date))]]
    (t/is (= {[:colors id] date} (history/confirmed-clocks commits #{} changes)))
    (t/is (empty? (history/confirmed-clocks commits #{} (conj changes (assoc entry :op :delete)))))))

(t/deftest deleting-a-set-protects-its-activation-and-not-an-unrelated-theme
  (let [[id theme] (repeatedly 2 uuid/next)
        active {:type :set-tokens-status :set-ids #{id} :theme-ids #{}}
        put    {:type :set-token-theme :id theme :attrs {:id theme :name "Theme" :sets #{}}}
        set    (set-definition id "A")
        before (cpc/process-changes {} [set put active])
        after  (cpc/process-changes before [(without-definition set)])
        toggle [active (assoc active :set-ids #{})]
        create [put (assoc put :attrs nil)]]
    (t/is (= [put] (kept-actions before after toggle create)))
    (t/is (= [active] (kept-actions before (cpc/process-changes before [(assoc put :attrs nil)]) toggle create)))))

(t/deftest guide-and-plugin-data-changes-only-cover-their-own-key
  (let [[page id] (repeatedly 2 uuid/next)
        before (thp/file-data page id "Leaf")
        plugin {:type :set-plugin-data :object-type :shape :object-id id :page-id page
                :namespace :test :key "key" :value nil}
        guide  {:type :set-guide :page-id page :id (uuid/next) :params nil}
        edit   [plugin (assoc plugin :value "Old")]
        remove [guide (assoc guide :params {:id (:id guide) :axis :x :position 20})]]
    (t/is (= [(first remove)] (kept-actions before (cpc/process-changes before [(assoc plugin :value "Peer")])
                                            edit remove)))
    (t/is (= [(first edit)] (kept-actions before (cpc/process-changes before [(second remove)]) edit remove)))))

(defn- rejected-jump
  [done index event conflict expected]
  (let [file    (cthf/sample-file :file1 :page-label :page1)
        file-id (:id file)
        page    (cthf/current-page-id file)
        id      (uuid/next)
        store   (ths/setup-store (assoc file :vern 0 :data (thp/file-data page id "Leaf")))
        items   (mapv #(assignment file-id page id %) [:fill :stroke-color :opacity :r1])
        commits (atom [])
        sub     (->> (ptk/input-stream store)
                     (rx/filter dch/commit?)
                     (rx/subs! #(swap! commits conj @%)))
        remote  (dch/rebase-commits file-id {:separate-steps true
                                             :remote [{:type :patch-entry :op :modify :page-id page :id id
                                                       :tokens {:set {conflict "Peer"}}}]})]
    (ths/run-store
     store done
     (concat (map #(dwu/append-undo % false) items)
             [#(assoc-in % [:workspace-undo :index] index) event remote])
     (fn [state]
       (rx/dispose! sub)
       (let [head   (pcm/queue-entry @commits)
             plan   (pcm/rollback-plan {:index {(:id head) head} :queue [(:id head)]}
                                       head {:commit-ids (mapv :id @commits) :files (:files state)})
             reset  (dwu/forget-undo-groups (:groups plan) (:undo-index plan))
             result (:workspace-undo (ptk/update reset state))]
         (t/is (= 1 (count @commits)))
         (t/is (map? (:undo-index plan)))
         (t/is (= 3 (count (:items result))))
         (t/is (= expected (:index result))))))))

(t/deftest rejected-undo-translates-its-cursor-after-a-peer-write
  (t/async done (rejected-jump done 2 dwu/undo :fill 1)))

(t/deftest rejected-redo-translates-a-removed-boundary
  (t/async done (rejected-jump done 1 dwu/redo :stroke-color 0)))

(t/deftest rejected-jump-keeps-the-following-redo
  (t/async done (rejected-jump done 2 (dwu/undo-to-index -1) :stroke-color 1)))

(t/deftest rejected-redo-from-the-empty-prefix-stays-at-the-start
  (t/async done (rejected-jump done -1 dwu/redo :r1 -1)))

(t/deftest filtering-follows-stacked-groups-across-files-and-then-field-dependencies
  (let [[id lib page shape] (repeatedly 4 uuid/next)
        fill        (assignment id page shape :fill)
        stroke      (assignment id page shape :stroke-color)
        linked      (assignment lib page shape :fill)
        other       (assignment id page shape :r1)
        dependent   (assignment lib page shape :fill)
        separate    (assignment id page shape :opacity)
        tx-stroke   (assignment id page shape :stroke-color)
        before      {:files {id {:vern 0 :data (thp/file-data page shape "Local")}
                             lib {:vern 0 :data (thp/file-data page shape "Library")}}}
        setup       [(dwu/append-undo fill false)
                     (dwu/append-undo stroke false)
                     (dwu/append-undo linked true)
                     (dwu/append-undo other false)
                     (dwu/append-undo dependent false)
                     (dwu/append-undo separate false)
                     #(assoc-in % [:workspace-undo :index] 2)
                     (dwu/start-undo-transaction :tx)
                     (dwu/append-undo tx-stroke false)]
        before-peer (reduce #(ptk/update %2 %1) before setup)
        remote      (dch/rebase-commits id {:separate-steps true
                                            :remote [{:type :patch-entry :op :modify :id shape :page-id page
                                                      :tokens {:set {:stroke-width-top "Peer"}}}]})
        events      [remote
                     (dwu/commit-undo-transaction :tx)
                     (dwu/append-undo linked false)]
        state       (reduce #(ptk/update %2 %1) before-peer events)
        undo        (:workspace-undo state)]
    (t/is (= 5 (count (get-in before-peer [:workspace-undo :items]))))
    (t/is (= (:undo-group tx-stroke) (get-in before-peer [:workspace-undo :transaction :undo-group])))
    (t/is (= (mapv :undo-group [fill other separate]) (mapv :undo-group (:items undo))))
    (t/is (= 1 (:index undo)))
    (t/is (= 3 (count (into #{} (keep :history-id) (:items undo)))))
    (t/is (= "Peer" (get-in state [:files id :data :pages-index page :objects shape
                                   :applied-tokens :stroke-width-top])))))

(t/deftest rejected-undo-cannot-rewind-a-reinitialized-history
  (let [page  (uuid/next)
        add   (dwu/append-undo (entry page "New" (uuid/next)) false)
        old   (ptk/update add {})
        start (history/boundary (:workspace-undo old) -1)
        state (reduce #(ptk/update %2 %1) old [dwu/reinitialize-undo add
                                               (dwu/forget-undo-groups #{} start)])]
    (t/is (= 0 (get-in state [:workspace-undo :index])))))

(t/deftest an-older-positional-boundary-is-scoped-to-its-original-generation
  (let [generation (uuid/next)
        undo       {:generation generation :items [{:position 2} {:position 5}]}]
    (t/is (= 0 (history/resolve-boundary undo [generation 4])))
    (t/is (nil? (history/resolve-boundary undo [(uuid/next) 4])))))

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
        lib      (assoc file :id (uuid/next) :vern 19 :library-of id :library-link-id (uuid/next))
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

(t/deftest ^:async linked-shape-edits-patch-token-assignments-without-file-order
  (let [{:keys [store id lib-id]} (linked-history)
        page  (:current-page-id @store)
        shape (cthi/id :shared-shape)
        edit  (dwsh/update-shapes [shape] #(assoc % :applied-tokens {:fill "Local"})
                                  {:file-id lib-id :page-id page :attrs [:applied-tokens]})]
    (try
      (ptk/emit! store (tohs/watch-undo-stack) edit)
      (await (async/wait-for-store store #(some? (get-in @store [:workspace-undo :items 0]))
                                   "the linked edit has an undo contribution"))
      (let [part (get-in @store [:workspace-undo :items 0 :contributions 0])]
        (t/is (= lib-id (:file-id part)))
        (t/is (some #(= :patch-applied-tokens (:type %)) (mapcat :operations (:redo-changes part))))
        (t/is (some #(= :patch-applied-tokens (:type %)) (mapcat :operations (:undo-changes part))))
        (t/is (nil? (thp/shape-attr store id page shape :applied-tokens))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async undo-of-a-rebased-pending-leaf-restores-the-peer-value
  (let [file    (cthf/sample-file :file1 :page-label :page1)
        file-id (:id file)
        page    (cthf/current-page-id file)
        shape   (uuid/next)
        store   (ths/setup-store (assoc file :vern 0 :data (thp/file-data page shape "Original"))
                                 {:renderer :svg})
        base-id (uuid/next)
        field   [page shape :name]
        commits (atom [])
        sub     (->> (ptk/input-stream store)
                     (rx/filter dch/commit?)
                     (rx/map deref)
                     (rx/subs! #(swap! commits conj %)))]
    (try
      (ptk/emit! store (tohs/watch-undo-stack)
                 #(assoc-in % [:persistence :file-order file-id]
                            {:vern 0 :base-id base-id})
                 (dch/commit-changes {:redo-changes [(thp/rename page shape "Local")]
                                      :undo-changes [(thp/rename page shape "Original")]}))
      (await (async/wait-for-store store #(= 0 (get-in @store [:workspace-undo :index]))
                                   "the local rename is in the history"))
      (let [commit  (first @commits)
            pending (:commits (pcm/queue-entry [commit]))
            remote  {:type :patch-entry :op :modify :page-id page :id shape :set {:name "Peer"}}]
        (t/is (= {field "Original"} (get-in commit [:replay-proof :before])))
        (ptk/emit! store
                   (dch/rebase-commits file-id {:separate-steps true :undo pending :redo pending :remote [remote]}))
        (await (async/wait-for-store store
                                     #(= "Peer" (get-in @store [:workspace-undo :items 0
                                                                :undo-changes 0 :operations 0 :val]))
                                     "the rebased history records the peer predecessor"))
        (t/is (= "Local" (thp/shape-name store file-id page shape)))
        (ptk/emit! store dwu/undo)
        (await (async/wait-for-store store #(= 2 (count @commits)) "undo publishes the repaired contribution"))
        (t/is (= -1 (get-in @store [:workspace-undo :index])))
        (t/is (= "Peer" (thp/shape-name store file-id page shape)))
        (t/is (= "Original" (get-in pending [0 :undo-changes 0 :operations 0 :val])))
        (t/is (= {field "Local"} (get-in (peek @commits) [:replay-proof :before])))
        (t/is (= {field "Peer"} (get-in (peek @commits) [:replay-proof :after]))))
      (finally
        (rx/dispose! sub)
        (rx/dispose! store)))))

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
        library  (assoc library :library-of (:id file) :library-link-id (uuid/next))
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
         (ptk/emit! store #(assoc % :workspace-load-id (uuid/next) :current-page-id page-id)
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
        linked    (assoc library :library-of file-id :library-link-id (uuid/next))
        store     (ths/setup-store file {:renderer :svg :libraries [linked]})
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
                                     (rx/observe-on :asap (rx/of (assoc linked :vern 1 :revn 1))))
                                 (rx/empty))))
          mw/ask! (mock/stub (constantly (rx/empty)))}
         (ptk/emit! store #(assoc % :workspace-load-id (uuid/next))
                    (tohs/watch-undo-stack)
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
        ;; The multi-arity dispatcher looks up the current var, even when saved before mocking it.
        process  (unchecked-get cpc/process-file-changes "cljs$core$IFn$_invoke$arity$6")
        prepared (atom [])
        seen     (atom 0)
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
         {cpc/process-file-changes
          (mock/stub (fn [{:keys [id] :as file} changes mode valid-target?]
                       (swap! prepared conj id)
                       (if (= id lib-id)
                         (throw (js/Error. "Cannot prepare the library edit"))
                         (process file changes mode valid-target? nil nil))))}
         (ptk/emit! store dwu/undo)
         (await (async/settle))
         (t/is (= [id lib-id] @prepared))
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

(t/deftest an-annotation-alone-does-not-prove-a-component-clock
  (let [annotation-id (uuid/next)
        dated-id      (uuid/next)
        commits       [{:redo-changes [{:type :mod-component :id annotation-id :annotation "A note"}
                                       {:type :mod-component :id dated-id :modified-at (ct/inst 1000)}]}]]
    (t/is (= #{[:components dated-id]} (history/get-resource-clock-paths commits)))))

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
