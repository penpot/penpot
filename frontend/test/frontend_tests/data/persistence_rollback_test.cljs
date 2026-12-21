;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.persistence-rollback-test
  "Tests for the rollback of a save the server partly rejected
  (`app.main.data.persistence`): which commits are reverted, how peers'
  changes survive, and how the UI state follows. The pure plan behind it
  is tested in `frontend-tests.data.persistence-commits-test`."
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.geom.point :as gpt]
   [app.common.time :as ct]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.modal :as-alias modal]
   [app.main.data.persistence :as dps]
   [app.main.data.persistence.page-replay :as pr]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.comments :as dwcm]
   [app.main.data.workspace.undo :as dwu]
   [app.main.errors :as errors]
   [app.main.worker :as mw]
   [app.util.i18n :as i18n]
   [app.worker.impl :as wi]
   [app.worker.index :as idx]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.persistence :as thp]
   [potok.v2.core :as ptk]))

(defn- grouped
  "`commit` with its undo group set to `group`: one action that makes
  several commits gives them the same undo group."
  [commit group]
  (ptk/data-event ::dch/commit (assoc @commit :undo-group group)))

(defn- add-shape-commit
  "A local commit of `file-id` that adds `shape` to the root of `page-id`."
  [file-id page-id {:keys [id] :as shape}]
  (ptk/data-event ::dch/commit
                  {:id (uuid/next)
                   :file-id file-id
                   :file-revn 0
                   :file-vern 0
                   :source :local
                   :features #{}
                   :undo-group (uuid/next)
                   :redo-changes [{:type :add-obj :id id :page-id page-id
                                   :parent-id uuid/zero :frame-id uuid/zero :obj shape}]
                   :undo-changes [{:type :del-obj :id id :page-id page-id}]}))

(defn- sent-changes
  "The changes of each group of the `n`th save request."
  [requests n]
  (mapv :changes (get-in (nth @requests n) [1 :changes-with-metadata])))

(t/deftest ^:async a-last-page-delete-noop-keeps-worker-indexes-during-replay
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id requests store]}]
       (let [id   (uuid/next)
             data (thp/file-data id (uuid/next) "Rectangle")
             page (get-in data [:pages-index id])
             prev @idx/state]
         (try
           (reset! idx/state {:pages-index {}})
           (wi/handler {:cmd :index/initialize :page page})
           (await
            (mock/with-mocks*
              {mw/ask! (mock/stub (fn [message]
                                    (wi/handler message)
                                    (rx/empty)))}
              (ptk/emit! store
                         (thp/open-file file-id id data)
                         (dch/commit {:file-id file-id
                                      :file-revn 0
                                      :file-vern 0
                                      :source :local
                                      :redo-changes [{:type :del-page :id id}]
                                      :undo-changes [{:type :add-page :page page :if-absent true}]}))
              (await (async/wait-for #(seq (get-in @store [:persistence :buffer]))
                                     "the ineffective delete is pending"))
              (ptk/emit! store (thp/remote-commit file-id 1 [{:type :mod-page :id id :name "Edited"}]))
              (await (async/wait-for #(= "Edited" (get-in @store [:files file-id :data :pages-index id :name]))
                                     "the remote edit is applied and the delete is replayed"))
              (ptk/emit! store ::dps/force-persist)
              (await (async/wait-for #(= 1 (count @requests)) "the ineffective delete enters the queue"))
              (ptk/emit! store (thp/remote-commit file-id 2 [{:type :mod-page :id id :name "Edited again"}]))
              (await (async/wait-for #(= "Edited again" (get-in @store [:files file-id :data :pages-index id :name]))
                                     "the queued delete is replayed"))
              (await (async/settle))
              (t/is (contains? (:pages-index @idx/state) id))
              (t/is (contains? (::idx/selection @idx/state) id))
              (t/is (contains? (::idx/snap @idx/state) id))))
           (finally
             (reset! idx/state prev))))))))

(t/deftest ^:async undo-of-a-page-delete-noop-preserves-a-remote-edit-across-replays
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id requests response store]}]
       (let [a      (uuid/next)
             b      (uuid/next)
             c      (uuid/next)
             base   (thp/file-data a (uuid/next) "Rectangle")
             page-b (get-in (thp/file-data b (uuid/next) "Rectangle B") [:pages-index b])
             data   (-> base (update :pages conj b) (assoc-in [:pages-index b] page-b))
             page-a (get-in data [:pages-index a])
             delete (pcb/del-page (pcb/empty-changes nil) (assoc page-a :index 0))
             commit (dch/commit {:file-id file-id
                                 :file-revn 0
                                 :file-vern 0
                                 :undo-group (uuid/next)
                                 :redo-changes (:redo-changes delete)
                                 :undo-changes (vec (:undo-changes delete))})
             page-name #(get-in @store [:files file-id :data :pages-index a :name])
             pages     #(get-in @store [:files file-id :data :pages])]
         (ptk/emit! store
                    (thp/open-file file-id a data)
                    #(assoc-in % [:files file-id :vern] 0)
                    #(assoc % :workspace-undo {:items [(thp/undo-entry commit)] :index 0})
                    commit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the local delete is sent"))
         (t/is (= [b] (pages)))

         (ptk/emit! store (thp/remote-commit file-id 1 [{:type :del-page :id b}
                                                        {:type :mod-page :id a :name "Remote edit"}]))
         (await (async/wait-for #(= "Remote edit" (page-name)) "the local delete replays as a no-op"))
         (t/is (= [a] (pages)))
         (ptk/emit! store (thp/remote-commit file-id 2 [{:type :mod-page :id a :name "New remote edit"}]))
         (await (async/wait-for #(= "New remote edit" (page-name)) "the next replay preserves the edit"))
         (rx/push! response {:revn 2})
         (await (async/wait-for #(= :saved (get-in @store [:persistence :status]))
                                "the ineffective delete is acknowledged"))

         (ptk/emit! store dwu/undo)
         (await (async/wait-for #(= -1 (get-in @store [:workspace-undo :index]))
                                "Ctrl+Z moves undo history"))
         (ptk/emit! store (thp/remote-commit file-id 4 [{:type :add-page :id c :name "Third"}]))
         (await (async/wait-for #(= [a c] (pages)) "the first peer commit after undo adds another page"))
         (ptk/emit! store (thp/remote-commit file-id 5 [{:type :mod-page :id c :name "Edited third"}]))
         (await (async/wait-for #(= "Edited third" (get-in @store [:files file-id :data :pages-index c :name]))
                                "the second peer commit after undo is applied"))
         (t/is (= [a c] (pages)))
         (t/is (= "New remote edit" (page-name)))
         (t/is (empty? (get-in @store [:persistence :buffer]))
               (t/is (= 1 (count @requests)) "Ctrl+Z did not queue an ineffective page restoration")))))))

(t/deftest ^:async early-undo-replays-with-the-remotely-edited-page
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id requests store]}]
       (let [a       (uuid/next)
             b       (uuid/next)
             c       (uuid/next)
             base    (thp/file-data a (uuid/next) "Rectangle")
             page-a  (get-in base [:pages-index a])
             page-b  (get-in (thp/file-data b (uuid/next) "Other rectangle") [:pages-index b])
             data    (-> base (update :pages conj b) (assoc-in [:pages-index b] page-b))
             delete  (pcb/del-page (pcb/empty-changes nil) (assoc page-a :index 0))
             commit  (dch/commit {:file-id file-id
                                  :file-revn 0
                                  :file-vern 0
                                  :undo-group (uuid/next)
                                  :redo-changes (:redo-changes delete)
                                  :undo-changes (vec (:undo-changes delete))})
             current #(get-in @store [:files file-id :data])]
         (ptk/emit! store
                    (thp/open-file file-id a data)
                    #(assoc % :workspace-undo {:items [(thp/undo-entry commit)] :index 0})
                    commit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the deletion is in flight"))
         (ptk/emit! store dwu/undo)
         (await (async/wait-for #(= [a b] (:pages (current))) "the local undo restores A"))
         (await (async/wait-for #(seq (get-in @store [:persistence :buffer])) "the restore is pending"))
         (ptk/emit! store (thp/remote-commit file-id 1 [{:type :del-page :id b}
                                                        {:type :mod-page :id a :name "Remote edit"}]))
         (await (async/wait-for #(= [a] (:pages (current))) "the peer removes B"))
         (ptk/emit! store (thp/remote-commit file-id 3 [{:type :add-page :id c :name "Third"}]))
         (await (async/wait-for #(some #{c} (:pages (current))) "the peer adds C before the save reply"))
         (t/is (= [a c] (:pages (current))))
         (t/is (= "Remote edit" (get-in (current) [:pages-index a :name])))
         (ptk/emit! store (thp/remote-commit file-id 4 [{:type :mod-page :id c :name "Edited third"}]))
         (await (async/wait-for #(= "Edited third" (get-in (current) [:pages-index c :name]))
                                "a second replay keeps the peer's later update"))
         (t/is (= "Remote edit" (get-in (current) [:pages-index a :name]))))))))

(t/deftest ^:async acknowledging-a-skipped-delete-restores-the-authoritative-order
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id requests response store]}]
       (let [a        (uuid/next)
             b        (uuid/next)
             c        (uuid/next)
             shape-id (uuid/next)
             session  (uuid/next)
             peer     (uuid/next)
             first    (thp/file-data a shape-id "Earlier edit")
             page-a   (get-in first [:pages-index a])
             page-b   (get-in (thp/file-data b (uuid/next) "Rectangle B") [:pages-index b])
             data     (-> first (update :pages conj b) (assoc-in [:pages-index b] page-b))
             earlier  (thp/rename-commit file-id a shape-id "Rectangle" "Earlier edit")
             delete   (pcb/del-page (pcb/empty-changes nil) (assoc page-a :index 0))
             commit   (dch/commit {:file-id file-id
                                   :file-revn 0
                                   :file-vern 0
                                   :undo-group (uuid/next)
                                   :redo-changes (:redo-changes delete)
                                   :undo-changes (vec (:undo-changes delete))})
             remote   [{:type :del-page :id b} {:type :mod-page :id a :name "Remote edit"}]
             pages    #(get-in @store [:files file-id :data :pages])]
         (ptk/emit! store
                    (thp/open-file file-id a data)
                    #(assoc-in % [:files file-id :vern] 0)
                    #(assoc % :session-id session
                            :workspace-undo {:items [(thp/undo-entry earlier) (thp/undo-entry commit)]
                                             :index 1})
                    commit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the local deletion is in flight"))
         (ptk/emit! store dwu/undo)
         (await (async/wait-for #(= [a b] (pages)) "Ctrl+Z restores A locally"))
         (ptk/emit! store ::dps/force-persist)
         (await (async/wait-for #(= 2 (count (get-in @store [:persistence :queue])))
                                "the restore is queued after the deletion"))
         (ptk/emit! store (thp/remote-commit file-id 1 remote))
         (await (async/wait-for #(= [a] (pages)) "the pending deletion is a no-op"))
         (ptk/emit! store (thp/remote-commit file-id 3 [{:type :add-page :id c :name "Third"}]))
         (await (async/wait-for #(some #{c} (pages)) "C arrives before the save answer"))
         (let [history (:workspace-undo @store)]
           (rx/push! response {:revn 1
                               :lagged [{:session-id peer :revn 1 :changes remote}
                                        {:session-id session :revn 2 :changes []}]})
           (await (async/wait-for #(= :saved (get-in @store [:persistence :status]))
                                  "the skipped deletion and its unsent inverse leave the queue"))
           (t/is (= history (:workspace-undo @store))))
         (t/is (= 1 (count @requests)) "the skipped deletion does not send its queued inverse")
         (ptk/emit! store (thp/remote-commit file-id 4 [{:type :mod-page :id c :name "Edited third"}]))
         (await (async/wait-for #(= "Edited third" (get-in @store [:files file-id :data :pages-index c :name]))
                                "the next remote revision keeps the authoritative state"))
         (t/is (= [a c] (pages)))
         (t/is (= "Remote edit" (get-in @store [:files file-id :data :pages-index a :name])))
         (ptk/emit! store dwu/undo)
         (await (async/wait-for #(= "Rectangle" (thp/shape-name store file-id a shape-id))
                                "the earlier unrelated edit can still be undone")))))))

(t/deftest ^:async a-retry-omission-cannot-cancel-an-undo-of-an-unconfirmed-attempt
  (let [replies (atom [])
        ticks   (rx/subject)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id requests store]}]
         (let [a       (uuid/next)
               b       (uuid/next)
               sid     (uuid/next)
               shape   (uuid/next)
               base    (thp/file-data a (uuid/next) "A")
               page-a  (get-in base [:pages-index a])
               page-b  (get-in (thp/file-data b shape "B") [:pages-index b])
               data    (-> base (update :pages conj b) (assoc-in [:pages-index b] page-b))
               delete  (pcb/del-page (pcb/empty-changes nil) (assoc page-a :index 0))
               commit  (dch/commit {:file-id file-id :file-revn 0 :file-vern 0
                                    :redo-changes (:redo-changes delete)
                                    :undo-changes (vec (:undo-changes delete))})
               rename  (thp/rename b shape "Retained edit")
               pages   #(get-in @store [:files file-id :data :pages])]
           (await
            (mock/with-mocks*
              {rx/timer (mock/stub (fn [ms] (if (= 10000 ms) ticks (rx/of :tick))))}
              (ptk/emit! store
                         (thp/open-file file-id a data)
                         #(-> %
                              (assoc :session-id sid
                                     :workspace-undo {:items [(thp/undo-entry commit)] :index 0})
                              (assoc-in [:files file-id :vern] 0))
                         commit ::dps/force-persist)
              (await (async/wait-for #(= 1 (count @requests)) "the delete is sent"))
              (ptk/emit! store dwu/undo)
              (await (async/wait-for #(= [a b] (pages)) "the pending undo restores the page"))
              (ptk/emit! store (dch/commit {:file-id file-id :file-revn 0 :file-vern 0
                                            :redo-changes [rename]
                                            :undo-changes [(thp/rename b shape "B")]})
                         ::dps/force-persist)
              (await (async/wait-for #(= 2 (count (get-in @store [:persistence :queue])))
                                     "the undo and unrelated edit are queued"))
              (rx/push! (first @replies) ::timeout)
              (await (async/wait-for #(= 2 (count @requests)) "the unconfirmed delete is retried"))
              ;; The retry confirms only its own empty delta. A peer's
              ;; later revision was seen but the previous deletion was not.
              (ptk/emit! store (thp/remote-commit file-id 2 [{:type :mod-page :id b :name "Peer"}]))
              (rx/push! (second @replies) {:revn 2 :lagged [{:session-id sid :revn 3 :changes []}]})
              (await (async/wait-for #(= :get-file (first (nth @requests 2 nil)))
                                     "a gap in the file revisions requires a fresh base"))
              (rx/push! (nth @replies 2) ::read-failed)
              (await (async/settle))
              (t/is (= 3 (count @requests)) "the queue does not advance after a failed reconciliation read")
              (t/is (not= :saved (get-in @store [:persistence :status])))
              (rx/push! ticks :tick)
              (await (async/wait-for #(= :get-file (first (nth @requests 3 nil)))
                                     "the read is attempted again, not the already accepted write"))
              (ptk/emit! store (dch/commit {:file-id file-id :file-revn 2 :file-vern 0
                                            :redo-changes [(thp/set-attr b shape :opacity 0.7)]
                                            :undo-changes [(thp/set-attr b shape :opacity nil)]}))
              (await (async/wait-for #(seq (get-in @store [:persistence :buffer]))
                                     "a later edit is buffered during the read"))
              (rx/push! (nth @replies 3) {:id file-id :revn 3 :vern 0 :data {:pages [b] :pages-index {b page-b}}})
              (await (async/wait-for #(= 5 (count @requests)) "the speculative inverse is sent"))
              (let [[[restore] [other]] (sent-changes requests 4)]
                (t/is (= [:add-page a true] [(:type restore) (get-in restore [:page :id]) (:if-absent restore)]))
                (t/is (= rename other)))
              (t/is (= "Retained edit" (thp/shape-name store file-id b shape)))
              (t/is (= 0.7 (thp/shape-attr store file-id b shape :opacity)))))))
       (fn [_ _]
         (let [reply (rx/subject)]
           (swap! replies conj reply)
           (->> reply
                (rx/observe-on :async)
                (rx/mapcat (fn [value]
                             (case value
                               ::timeout (rx/throw (ex-info "Timed out" {:type :network :code :save-request-timeout}))
                               ::read-failed (rx/throw (ex-info "Read failed" {:type :network}))
                               (rx/of value)))))))))))

(t/deftest omission-correlation-keeps-the-effective-occurrence-and-its-inverse
  (let [page-id (uuid/next)
        page    (get-in (thp/file-data page-id (uuid/next) "Page") [:pages-index page-id])
        first   (pcb/del-page (pcb/empty-changes nil) page)
        second  (pcb/del-page (pcb/empty-changes nil) page)
        commits [(assoc first :id (uuid/next))
                 (assoc second :id (uuid/next))]
        changes [(-> first :redo-changes peek (with-meta nil))]
        result  (pr/reconcile commits changes)]
    (t/is (= [(:undo-changes first) []] (mapv :undo-changes (:commits result))))
    (t/is (= #{(-> second :redo-changes peek pr/pair-id)} (:pairs result)))))

(t/deftest ^:async a-save-ahead-of-a-page-delete-and-a-late-peer-revision-keep-their-order
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id requests response store]}]
       (let [a       (uuid/next)
             b       (uuid/next)
             c       (uuid/next)
             shape   (uuid/next)
             sid     (uuid/next)
             peer    (uuid/next)
             base    (thp/file-data a shape "Before")
             page-a  (get-in base [:pages-index a])
             page-b  (get-in (thp/file-data b (uuid/next) "B") [:pages-index b])
             data    (-> base (update :pages conj b) (assoc-in [:pages-index b] page-b))
             earlier (dch/commit {:file-id file-id :file-revn 0 :file-vern 0
                                  :redo-changes [(thp/rename a shape "Saved locally")]
                                  :undo-changes [(thp/rename a shape "Before")]})
             delete  (pcb/del-page (pcb/empty-changes nil) (assoc page-a :index 0))
             before-own [(thp/set-attr a shape :opacity 0.5)]
             first-peer [{:type :del-page :id b} {:type :mod-page :id a :name "First"}]
             last-peer  [{:type :add-page :id c :name "C"} {:type :mod-page :id a :name "Second"}]
             file       #(get-in @store [:files file-id :data])]
         (ptk/emit! store (thp/open-file file-id a data)
                    #(-> % (assoc :session-id sid) (assoc-in [:files file-id :vern] 0))
                    earlier ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the earlier edit is in flight"))
         (rx/push! response {:revn 1 :lagged [{:session-id peer :revn 1 :changes before-own}
                                              {:session-id sid :revn 2 :changes (:redo-changes @earlier)}]})
         (await (async/wait-for #(= 1 (some ::dps/awaiting (vals (get-in @store [:persistence :index]))))
                                "the ordinary save waits for the earlier peer revision"))
         (ptk/emit! store (dch/commit {:file-id file-id :file-revn 0 :file-vern 0
                                       :redo-changes (:redo-changes delete)
                                       :undo-changes (vec (:undo-changes delete))})
                    ::dps/force-persist)
         (await (async/wait-for #(= [b] (:pages (file))) "the later delete is projected"))
         (ptk/emit! store (thp/remote-commit file-id 1 before-own))
         (await (async/wait-for #(= 2 (count @requests)) "the earlier edit settles before the deletion is sent"))
         (ptk/emit! store (thp/remote-commit file-id 5 last-peer))
         (await (async/wait-for #(some #{c} (:pages (file))) "the later peer revision arrives first"))
         (rx/push! response {:revn 3 :lagged [{:session-id peer :revn 3 :changes first-peer}
                                              {:session-id sid :revn 4 :changes []}]})
         (await (async/wait-for #(= :saved (get-in @store [:persistence :status]))
                                "the save incorporates both peer revisions in order"))
         (ptk/emit! store (thp/remote-commit file-id 3 first-peer))
         (await (async/settle))
         (t/is (= [a c] (:pages (file))))
         (t/is (= "Second" (get-in (file) [:pages-index a :name])))
         (t/is (= "Saved locally" (thp/shape-name store file-id a shape)))
         (t/is (= 0.5 (thp/shape-attr store file-id a shape :opacity)))
         (t/is (= 2 (count @requests)) "no fallback read or resend was needed"))))))

(t/deftest ^:async a-late-save-reply-cannot-move-the-applied-revision-back
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id requests response store]}]
       (let [a       (uuid/next)
             b       (uuid/next)
             shape   (uuid/next)
             sid     (uuid/next)
             peer    (uuid/next)
             base    (thp/file-data a shape "A")
             page-b  (get-in (thp/file-data b (uuid/next) "B") [:pages-index b])
             data    (-> base (update :pages conj b) (assoc-in [:pages-index b] page-b))
             params  {:file-id file-id :file-revn 0 :file-vern 0}
             earlier (dch/commit (assoc params
                                        :redo-changes [(thp/rename a shape "Saved locally")]
                                        :undo-changes [(thp/rename a shape "A")]))
             move    {:type :mov-page :id b :index 0}]
         (ptk/emit! store (thp/open-file file-id a data)
                    #(-> % (assoc :session-id sid) (assoc-in [:files file-id :vern] 0))
                    earlier ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the ordinary save is in flight"))
         (ptk/emit! store (thp/remote-commit file-id 1 [{:type :mod-page :id a :name "Earlier peer"}])
                    (thp/remote-commit file-id 3 [{:type :mod-page :id a :name "Later peer"}]))
         (await (async/wait-for #(= 3 (get-in @store [:persistence :remote-revn file-id]))
                                "the newer peer revision is already applied"))
         (rx/push! response {:revn 1 :lagged [{:session-id peer :revn 1 :changes []}
                                              {:session-id sid :revn 2 :changes (:redo-changes @earlier)}]})
         (await (async/wait-for #(= :saved (get-in @store [:persistence :status])) "the earlier response settles"))
         (ptk/emit! store (dch/commit (assoc params :file-revn 3 :redo-changes [move]
                                             :undo-changes [{:type :mov-page :id b :index 2}]))
                    ::dps/force-persist)
         (await (async/wait-for #(= 2 (count @requests)) "the move is sent from revision 3"))
         (rx/push! response {:revn 3 :lagged [{:session-id sid :revn 4 :changes [move]}]})
         (await (async/wait-for #(= :saved (get-in @store [:persistence :status]))
                                "there is no false gap requiring another file read"))
         (t/is (= [b a] (get-in @store [:files file-id :data :pages])))
         (t/is (= "Later peer" (get-in @store [:files file-id :data :pages-index a :name])))
         (t/is (= 2 (count @requests))))))))

(t/deftest ^:async a-reconciliation-read-can-discover-a-restore-without-a-websocket-notice
  (let [reloads   (atom 0)
        original  (get-method ptk/resolve ::dw/reload-current-file)]
    (try
      (-add-method ptk/resolve ::dw/reload-current-file
                   (fn [_ _] #(do (swap! reloads inc) %)))
      (await
       (thp/with-persistence
         (^:async fn [{:keys [file-id requests response store]}]
           (let [other  (uuid/next)
                 a      (uuid/next)
                 b      (uuid/next)
                 sid    (uuid/next)
                 base   (thp/file-data a (uuid/next) "Original")
                 page-b (get-in (thp/file-data b (uuid/next) "B") [:pages-index b])
                 data   (-> base (update :pages conj b) (assoc-in [:pages-index b] page-b))
                 update-page (dch/commit {:file-id file-id :file-revn 0 :file-vern 41
                                          :redo-changes [{:type :mov-page :id a :index 2}]
                                          :undo-changes [{:type :mov-page :id a :index 0}]})
                 restored (assoc-in base [:pages-index a :name] "Restored")]
             (ptk/emit! store (thp/open-file file-id a data)
                        #(-> % (assoc :session-id sid) (assoc-in [:files file-id :vern] 41))
                        update-page ::dps/force-persist)
             (await (async/wait-for #(= 1 (count @requests)) "the move is sent"))
             (ptk/emit! store (dch/commit {:file-id file-id :file-revn 0 :file-vern 41
                                           :redo-changes [{:type :mod-page :id a :name "Old pending edit"}]
                                           :undo-changes [{:type :mod-page :id a :name "Page"}]})
                        ::dps/force-persist)
             (await (async/wait-for #(= 2 (count (get-in @store [:persistence :queue])))
                                    "a later edit of the old version is queued"))
             (ptk/emit! store (thp/local-commit other) ::dps/force-persist)
             (await (async/wait-for #(= 3 (count (get-in @store [:persistence :queue])))
                                    "another file is also waiting for the shared queue"))
             (rx/push! response {:revn 1 :lagged [{:session-id sid :revn 2 :changes [{:type :mov-page :id a :index 2}]}]})
             (await (async/wait-for #(= :get-file (first (nth @requests 1 nil))) "the gap triggers a fresh read"))
             (rx/push! response {:id file-id :revn 3 :vern 7 :data restored})
             (await (async/wait-for #(= other (get-in (nth @requests 2 nil) [1 :id]))
                                    "the other file is sent without replaying old-version edits"))
             (t/is (= 1 @reloads))
             (t/is (= 7 (get-in @store [:files file-id :vern])))
             (t/is (= "Restored" (get-in @store [:files file-id :data :pages-index a :name])))))))
      (finally
        (-add-method ptk/resolve ::dw/reload-current-file original)))))

(t/deftest ^:async a-delete-and-undo-sent-together-follow-the-effective-server-row
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id requests response store]}]
       (let [a       (uuid/next)
             b       (uuid/next)
             sid     (uuid/next)
             data    (thp/file-data a (uuid/next) "A")
             page-a  (get-in data [:pages-index a])
             page-b  (get-in (thp/file-data b (uuid/next) "B") [:pages-index b])
             data    (-> data (update :pages conj b) (assoc-in [:pages-index b] page-b))
             delete  (pcb/del-page (pcb/empty-changes nil) (assoc page-a :index 0))
             commit  (dch/commit {:file-id file-id :file-revn 0 :file-vern 0
                                  :redo-changes (:redo-changes delete)
                                  :undo-changes (vec (:undo-changes delete))})
             remote  [{:type :del-page :id b} {:type :mod-page :id a :name "Peer"}]
             current #(get-in @store [:files file-id :data])]
         (ptk/emit! store (thp/open-file file-id a data)
                    #(-> %
                         (assoc :session-id sid :workspace-undo {:items [(thp/undo-entry commit)] :index 0})
                         (assoc-in [:files file-id :vern] 0))
                    commit)
         (await (async/wait-for #(= [b] (:pages (current))) "the local delete is still buffered"))
         (ptk/emit! store dwu/undo)
         (await (async/wait-for #(= 2 (count (get-in @store [:persistence :buffer]))) "both operations are buffered"))
         (ptk/emit! store ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "both operations have been sent"))
         (t/is (= [:del-page :add-page] (mapv (comp :type first) (sent-changes requests 0))))
         (ptk/emit! store (ptk/data-event ::dps/error))
         (rx/push! response {:revn 1 :lagged [{:session-id (uuid/next) :revn 1 :changes remote}
                                              {:session-id sid :revn 2 :changes []}]})
         (await (async/wait-for #(some ::dps/acknowledged (vals (get-in @store [:persistence :index])))
                                "the two omitted changes are reconciled even without a runner"))
         (t/is (= 1 (count (get-in @store [:persistence :queue]))))
         (ptk/emit! store (dps/initialize-persistence))
         (await (async/wait-for #(= :saved (get-in @store [:persistence :status]))
                                "the restarted runner acknowledges the reconciled entry without replaying it"))
         (t/is (= [a] (:pages (current))))
         (t/is (= "Peer" (get-in (current) [:pages-index a :name])))
         (t/is (= 1 (count @requests)) "the already sent restore is not retried"))))))

(t/deftest ^:async a-page-projection-starts-with-the-peer-edits-needed-for-rollback
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id requests response store]}]
       (let [a     (uuid/next)
             b     (uuid/next)
             shape (uuid/next)
             base  (thp/file-data a shape "Before")
             page  (get-in (thp/file-data b (uuid/next) "B") [:pages-index b])
             data  (-> base (update :pages conj b) (assoc-in [:pages-index b] page))
             edit  (dch/commit {:file-id file-id :file-revn 0 :file-vern 0
                                :redo-changes [(thp/rename a shape "Local")]
                                :undo-changes [(thp/rename a shape "Before")]})]
         (ptk/emit! store (thp/open-file file-id a data)
                    #(assoc-in % [:files file-id :vern] 0)
                    edit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the ordinary edit is in flight"))
         (ptk/emit! store (thp/remote-commit file-id 1 [(thp/rename a shape "Peer")]))
         (await (async/wait-for #(= 1 (get-in @store [:persistence :remote-revn file-id]))
                                "the peer edit is already under the ordinary projection"))
         (ptk/emit! store (dch/commit {:file-id file-id :file-revn 1 :file-vern 0
                                       :redo-changes [{:type :mov-page :id b :index 0}]
                                       :undo-changes [{:type :mov-page :id b :index 2}]}))
         (await (async/wait-for #(= [b a] (get-in @store [:files file-id :data :pages]))
                                "the later move starts a page projection"))
         (rx/push! response (assoc (thp/rejection (:id @edit)) :revn 1))
         (await (async/wait-for #(= :saved (get-in @store [:persistence :status]))
                                "the rejected edit and later move have been rolled back"))
         (t/is (= "Peer" (thp/shape-name store file-id a shape)))
         (t/is (= [a b] (get-in @store [:files file-id :data :pages]))))))))

(t/deftest ^:async a-partial-rejection-keeps-only-effective-inverses-for-later-compensation
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id requests response store]}]
       (let [library  (uuid/next)
             a        (uuid/next)
             b        (uuid/next)
             shape    (uuid/next)
             sid      (uuid/next)
             g1       (uuid/next)
             g2       (uuid/next)
             base     (thp/file-data a shape "Before")
             page-a   (get-in base [:pages-index a])
             page-b   (get-in (thp/file-data b (uuid/next) "B") [:pages-index b])
             data     (-> base (update :pages conj b) (assoc-in [:pages-index b] page-b))
             delete   (pcb/del-page (pcb/empty-changes nil) (assoc page-a :index 0))
             params   {:file-id file-id :file-revn 0 :file-vern 0}
             deletion (dch/commit (assoc params :undo-group g1 :redo-changes (:redo-changes delete)
                                         :undo-changes (vec (:undo-changes delete))))
             accepted [(thp/rename a shape "Accepted")]
             edit     (dch/commit (assoc params :undo-group g2 :redo-changes accepted
                                         :undo-changes [(thp/rename a shape "Before")]))
             rejected (dch/commit (assoc params :undo-group g2 :redo-changes [(thp/rename a shape "Rejected")]
                                         :undo-changes [(thp/rename a shape "Accepted")]))
             other    (grouped (thp/local-commit library) g1)]
         (ptk/emit! store (thp/open-file file-id a data)
                    #(-> %
                         (assoc :session-id sid)
                         (assoc-in [:files file-id :vern] 0))
                    deletion edit rejected ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the three commits are in flight"))
         (ptk/emit! store other ::dps/force-persist)
         (await (async/wait-for #(= 2 (count (get-in @store [:persistence :queue]))) "the other file is queued"))
         (let [remote [{:type :del-page :id b}]]
           (ptk/emit! store (thp/remote-commit file-id 1 remote))
           (await (async/wait-for #(= [a] (get-in @store [:files file-id :data :pages]))
                                  "the pending deletion no longer applies"))
           (rx/push! response (assoc (thp/rejection (:id @rejected))
                                     :revn 1 :lagged [{:session-id (uuid/next) :revn 1 :changes remote}
                                                      {:session-id sid :revn 2 :changes accepted}])))
         (await (async/wait-for #(= 2 (count @requests))
                                "the accepted prefix settles and the other file is sent"))
         (let [saved (some #(when (= (:id @deletion) (:id %)) %) (get-in @store [:persistence :saved]))]
           (t/is (some? saved) "the first group is still pending in another file")
           (t/is (empty? (:redo-changes saved)))
           (t/is (empty? (:undo-changes saved))
                 "a future compensation cannot restore the page whose deletion was omitted")))))))

(t/deftest ^:async compensating-a-page-delete-noop-does-not-queue-its-inverse
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id store]}]
       (let [a      (uuid/next)
             data   (thp/file-data a (uuid/next) "Rectangle")
             page   (get-in data [:pages-index a])
             delete (pcb/del-page (pcb/empty-changes nil) (assoc page :index 0))]
         (ptk/emit! store
                    (thp/open-file file-id a data)
                    (dch/commit-changes {:file-id file-id
                                         :redo-changes (:undo-changes delete)
                                         :undo-changes (:redo-changes delete)
                                         :save-undo? false
                                         :ignore-save-lock true}))
         (await (async/settle))
         (t/is (empty? (get-in @store [:persistence :buffer])))
         (t/is (= [a] (get-in @store [:files file-id :data :pages]))))))))

(t/deftest ^:async reloading-a-page-restores-its-worker-indexes-without-navigation
  (let [file-id (uuid/next)
        page-id (uuid/next)
        data    (thp/file-data page-id (uuid/next) "Rectangle")
        event   (#'dw/bundle-fetched {:file-id file-id
                                      :file {:id file-id :data data :vern 0}
                                      :thumbnails {}})
        before  {:current-file-id file-id
                 :current-page-id page-id
                 :files {file-id {:id file-id :data {:pages [] :pages-index {}}}}}
        store   (ptk/store {:state before :on-error #(t/is false (str %))})
        old     @idx/state]
    (try
      (reset! idx/state {:pages-index {}})
      (await
       (mock/with-mocks*
         {mw/ask! (mock/stub (fn [message]
                               (wi/handler message)
                               (rx/empty)))}
         (ptk/emit! store event)
         (await (async/settle))
         (t/is (= page-id (:current-page-id @store)))
         (t/is (contains? (:pages-index @idx/state) page-id))
         (t/is (contains? (::idx/selection @idx/state) page-id))
         (t/is (contains? (::idx/snap @idx/state) page-id))))
      (finally
        (rx/dispose! store)
        (reset! idx/state old)))))

(t/deftest ^:async a-fetched-file-is-stored-under-the-routed-file-id
  (let [routed-id (uuid/next)
        file-id   (uuid/next)
        page-id   (uuid/next)
        data      (thp/file-data page-id (uuid/next) "Rectangle")
        event     (#'dw/bundle-fetched {:file-id routed-id
                                        :file {:id file-id :data data :vern 0}
                                        :thumbnails {}})
        store     (ptk/store {:state {:current-file-id routed-id
                                      :current-page-id page-id
                                      :files {routed-id {:id routed-id :revn 0}}}
                              :on-error #(t/is false (str %))})]
    (ptk/emit! store event)
    (await (async/settle))
    (t/is (= data (get-in @store [:files routed-id :data])))
    (t/is (nil? (get-in @store [:files file-id])))
    (rx/dispose! store)))

;; Scenario: the first save carries two commits; while it is in flight a
;; third one is queued, an edit of another file is queued too, and a fourth
;; one waits in the buffer. The server keeps the first commit and rejects
;; the second. The file goes back to the first commit: the rejected one and
;; every later one of that file are undone and dropped from the queue, the
;; buffer and the undo history, while the other file's edit is still sent.
;; Proves: a rejection leaves the file as the server holds it and the queue
;; keeps going.
(t/deftest ^:async a-rejected-save-undoes-the-rejected-commit-and-every-later-one
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id response requests store failures]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             other-id (uuid/next)
             commit1  (thp/rename-commit file-id page-id shape-id "A" "B")
             commit2  (thp/rename-commit file-id page-id shape-id "B" "C")
             commit3  (thp/rename-commit file-id page-id shape-id "C" "D")
             commit4  (thp/rename-commit file-id page-id shape-id "D" "E")
             other    (thp/local-commit other-id)]
         ;; The local data already holds the four renames
         (ptk/emit! store
                    (thp/open-file file-id page-id (thp/file-data page-id shape-id "E"))
                    #(-> %
                         (assoc-in [:files other-id] {:id other-id :revn 0})
                         (assoc :workspace-undo {:items (mapv thp/undo-entry [commit1 commit2 commit3 commit4])
                                                 :index 3})
                         (assoc-in [:workspace-local :selected] #{shape-id})))
         (ptk/emit! store commit1 commit2 ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the first two commits are sent"))
         (ptk/emit! store commit3 other ::dps/force-persist)
         (await (async/wait-for #(= 3 (count (get-in @store [:persistence :queue])))
                                "the third commit and the other file's edit are queued"))
         (ptk/emit! store commit4)
         (await (async/wait-for #(seq (get-in @store [:persistence :buffer]))
                                "the fourth commit is buffered"))

         (rx/push! response (thp/rejection (:id @commit2)))
         (await (async/wait-for #(= 2 (count @requests)) "the other file's edit is sent next"))

         (t/is (= "B" (thp/shape-name store file-id page-id shape-id))
               "the file holds the commits the server kept")
         (t/is (= [other-id] (mapv #(get-in @store [:persistence :index % :file-id])
                                   (get-in @store [:persistence :queue])))
               "only the other file's edit is still queued")
         (t/is (empty? (get-in @store [:persistence :buffer])))
         (t/is (= [(:undo-group @commit1)]
                  (mapv :undo-group (get-in @store [:workspace-undo :items]))))
         (t/is (= 0 (get-in @store [:workspace-undo :index])))
         (t/is (= 1 (count @failures)) "the user is told once")
         (t/is (= other-id (get-in (second @requests) [1 :id])))
         (rx/push! response {:revn 1})
         (await (async/wait-for #(= :saved (get-in @store [:persistence :status]))
                                "the queue drains")))))))

;; Scenario: an edit is buffered while a save is in flight and the save comes
;; back rejected, so the rollback drops the edit; the 200 ms pending notice
;; of that edit fires afterwards. Proves: with nothing left to save the
;; notice is ignored and the status stays :saved, so waiters such as "Pin
;; this version" are not left hanging.
(t/deftest ^:async a-pending-notice-after-a-rollback-leaves-the-status-saved
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id response requests store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             commit1  (thp/rename-commit file-id page-id shape-id "A" "B")
             commit2  (thp/rename-commit file-id page-id shape-id "B" "C")]
         (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "C")))
         (ptk/emit! store commit1 ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the first commit is sent"))
         (ptk/emit! store commit2)
         (rx/push! response (thp/rejection (:id @commit1)))
         (await (async/wait-for #(and (= :saved (get-in @store [:persistence :status]))
                                      (empty? (get-in @store [:persistence :buffer])))
                                "the rollback drops both commits"))
         ;; The notice the dropped edit scheduled
         (ptk/emit! store (#'dps/update-status :pending))
         (await (async/settle))
         (t/is (= :saved (get-in @store [:persistence :status]))))))))

;; Scenario: two edits wait in the buffer, the second one changing the
;; opacity, when a peer's opacity change arrives. The server keeps the first
;; edit and rejects the second. The server holds the peer's opacity, so the
;; local file must too, not the opacity from before the rejected edit.
;; Proves: the rollback applies the peer's changes again over the undone
;; commits.
(t/deftest ^:async a-rollback-keeps-a-peer-change-to-the-same-attribute
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id response requests store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             commit1  (thp/rename-commit file-id page-id shape-id "A" "B")
             commit2  (thp/attr-commit file-id page-id shape-id :opacity 0.5 0.9)]
         (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "B" :opacity 0.9)))
         (ptk/emit! store commit1 commit2)
         (await (async/wait-for #(= 2 (count (get-in @store [:persistence :buffer])))
                                "both edits are buffered"))
         (ptk/emit! store (thp/remote-commit file-id 1 [(thp/set-attr page-id shape-id :opacity 0.3)]))
         (await (async/settle))
         (t/is (= 0.9 (thp/shape-attr store file-id page-id shape-id :opacity))
               "the local edit stays on top of the peer's while pending")
         (ptk/emit! store ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the edits are sent"))
         (rx/push! response (thp/rejection (:id @commit2)))
         (await (async/wait-for #(= :saved (get-in @store [:persistence :status]))
                                "the rollback settles"))
         (t/is (= 0.3 (thp/shape-attr store file-id page-id shape-id :opacity))
               "the peer's opacity, as on the server")
         (t/is (= "B" (thp/shape-name store file-id page-id shape-id))
               "the kept edit stays"))))))

;; Scenario: a peer's opacity change arrives while an opacity edit is
;; pending; that edit is saved (on the server it lands after the peer's).
;; Later two new edits are sent and the second is rejected. The rollback
;; must not apply the old peer change again, which would undo the saved
;; edit. Proves: remote changes older than the oldest pending commit are
;; forgotten once the commits pending before them are saved.
(t/deftest ^:async a-rollback-ignores-peer-changes-older-than-the-pending-commits
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id response requests store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             commit0  (thp/attr-commit file-id page-id shape-id :opacity 0.5 0.7)
             commit1  (thp/rename-commit file-id page-id shape-id "A" "B")
             commit2  (thp/rename-commit file-id page-id shape-id "B" "C")]
         (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "A" :opacity 0.7)))
         (ptk/emit! store commit0)
         (await (async/wait-for #(seq (get-in @store [:persistence :buffer])) "the edit is buffered"))
         (ptk/emit! store (thp/remote-commit file-id 1 [(thp/set-attr page-id shape-id :opacity 0.3)]))
         (ptk/emit! store ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the opacity edit is sent"))
         (rx/push! response {:revn 1})
         (await (async/wait-for #(= :saved (get-in @store [:persistence :status]))
                                "the opacity edit is saved"))
         (t/is (empty? (get-in @store [:persistence :remote-changes file-id]))
               "nothing pending, nothing kept")
         (ptk/emit! store
                    #(assoc-in % [:files file-id :data :pages-index page-id :objects shape-id :name] "C")
                    commit1 commit2 ::dps/force-persist)
         (await (async/wait-for #(= 2 (count @requests)) "the renames are sent"))
         (rx/push! response (thp/rejection (:id @commit2)))
         (await (async/wait-for #(= "B" (thp/shape-name store file-id page-id shape-id))
                                "the rejected rename is undone"))
         (t/is (= 0.7 (thp/shape-attr store file-id page-id shape-id :opacity))
               "the saved opacity edit stays"))))))

;; Undo groups across files and saves.

;; Scenario: one action makes a commit in this file and one in a library
;; (as updating a main component from a copy does). The library also has an
;; unrelated edit before the action and another after it. This file's save
;; comes back with the action's commit rejected while the library's commits
;; are still queued. Proves: the rejection reverts the whole action, so the
;; library drops its commit of the action and every later one, and keeps
;; the edit made before it.
(t/deftest ^:async a-rejection-reverts-the-pending-commits-of-the-same-action-in-other-files
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id response requests store]}]
       (let [lib-id    (uuid/next)
             page-id   (uuid/next)
             shape-id  (uuid/next)
             lshape-id (uuid/next)
             group     (uuid/next)
             commit1   (thp/rename-commit file-id page-id shape-id "A" "B")
             commit2   (grouped (thp/rename-commit file-id page-id shape-id "B" "C") group)
             before    (thp/rename-commit lib-id page-id lshape-id "X" "Y")
             linked    (grouped (thp/rename-commit lib-id page-id lshape-id "Y" "Z") group)
             after     (thp/rename-commit lib-id page-id lshape-id "Z" "W")]
         (ptk/emit! store (thp/open-file-with-library file-id lib-id page-id
                                                      (thp/file-data page-id shape-id "C")
                                                      (thp/file-data page-id lshape-id "W")))
         (ptk/emit! store commit1 commit2 before linked after ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "this file's save is sent"))
         (rx/push! response (thp/rejection (:id @commit2)))
         (await (async/wait-for #(= 2 (count @requests)) "the library's save is sent next"))
         (t/is (= "B" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= "Y" (thp/shape-name store lib-id page-id lshape-id))
               "the library goes back to the edit made before the action")
         (t/is (= lib-id (get-in (second @requests) [1 :id])))
         (t/is (= [[(thp/rename page-id lshape-id "Y")]] (sent-changes requests 1))
               "only the library's edit made before the action is saved")
         (rx/push! response {:revn 1})
         (await (async/wait-for #(= :saved (get-in @store [:persistence :status]))
                                "the queue drains")))))))

;; Scenario: one action makes a commit in a library and one in this file.
;; The library's is saved first; then this file's save comes back with the
;; action's commit rejected. The library's commit can no longer be dropped.
;; Proves: a new commit undoes the saved part of the rejected action.
(t/deftest ^:async a-rejection-undoes-the-saved-commits-of-the-same-action-with-a-new-commit
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id response requests store]}]
       (let [lib-id    (uuid/next)
             page-id   (uuid/next)
             shape-id  (uuid/next)
             lshape-id (uuid/next)
             group     (uuid/next)
             linked    (grouped (thp/rename-commit lib-id page-id lshape-id "X" "Y") group)
             commit    (grouped (thp/rename-commit file-id page-id shape-id "A" "B") group)]
         (ptk/emit! store (thp/open-file-with-library file-id lib-id page-id
                                                      (thp/file-data page-id shape-id "B")
                                                      (thp/file-data page-id lshape-id "Y")))
         (ptk/emit! store linked commit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the library's save is sent first"))
         (t/is (= lib-id (get-in (first @requests) [1 :id])))
         (rx/push! response {:revn 1})
         (await (async/wait-for #(= 2 (count @requests)) "this file's save is sent"))
         (rx/push! response (thp/rejection (:id @commit)))
         (await (async/wait-for #(seq (get-in @store [:persistence :buffer]))
                                "a new commit undoes the library's"))
         (ptk/emit! store ::dps/force-persist)
         (await (async/wait-for #(= 3 (count @requests)) "the new commit is sent"))
         (t/is (= lib-id (get-in (nth @requests 2) [1 :id])))
         (t/is (= [[(thp/rename page-id lshape-id "X")]] (sent-changes requests 2)))
         (t/is (= "A" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= "X" (thp/shape-name store lib-id page-id lshape-id)))
         (rx/push! response {:revn 2})
         (await (async/wait-for #(= :saved (get-in @store [:persistence :status]))
                                "the queue drains")))))))

;; Scenario: as above, while the user has an undo transaction open. Proves:
;; the undo commit gets its own group, not the transaction's, so a later
;; rejection in the transaction does not revert it.
(t/deftest ^:async the-undo-of-a-saved-commit-stays-out-of-an-open-transaction
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id response requests store]}]
       (let [lib-id    (uuid/next)
             page-id   (uuid/next)
             shape-id  (uuid/next)
             lshape-id (uuid/next)
             group     (uuid/next)
             linked    (grouped (thp/rename-commit lib-id page-id lshape-id "X" "Y") group)
             commit    (grouped (thp/rename-commit file-id page-id shape-id "A" "B") group)]
         (ptk/emit! store (thp/open-file-with-library file-id lib-id page-id
                                                      (thp/file-data page-id shape-id "B")
                                                      (thp/file-data page-id lshape-id "Y")))
         (ptk/emit! store linked commit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the library's save is sent first"))
         (rx/push! response {:revn 1})
         (await (async/wait-for #(= 2 (count @requests)) "this file's save is sent"))
         (ptk/emit! store (dwu/start-undo-transaction (js/Symbol) :timeout 0))
         (let [tx-group (get-in @store [:workspace-undo :transaction :commit-group])]
           (rx/push! response (thp/rejection (:id @commit)))
           (await (async/wait-for #(seq (get-in @store [:persistence :buffer]))
                                  "a new commit undoes the library's"))
           (t/is (some? tx-group))
           (t/is (not= tx-group (get-in @store [:persistence :buffer 0 :undo-group])))
           (ptk/emit! store ::dps/force-persist)
           (await (async/wait-for #(= 3 (count @requests)) "the new commit is sent"))
           (rx/push! response {:revn 2})
           (await (async/wait-for #(= :saved (get-in @store [:persistence :status]))
                                  "the queue drains"))))))))

;; Scenario: as above, but the library is no longer loaded when this file's
;; save comes back. Proves: the undo of the library's saved commit is still
;; sent, without touching local data the library no longer has.
(t/deftest ^:async a-rejection-queues-the-undo-of-a-saved-commit-of-a-file-not-loaded
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id response requests store]}]
       (let [lib-id    (uuid/next)
             page-id   (uuid/next)
             shape-id  (uuid/next)
             lshape-id (uuid/next)
             group     (uuid/next)
             linked    (grouped (thp/rename-commit lib-id page-id lshape-id "X" "Y") group)
             commit    (grouped (thp/rename-commit file-id page-id shape-id "A" "B") group)]
         (ptk/emit! store (thp/open-file-with-library file-id lib-id page-id
                                                      (thp/file-data page-id shape-id "B")
                                                      (thp/file-data page-id lshape-id "Y")))
         (ptk/emit! store linked commit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the library's save is sent first"))
         (rx/push! response {:revn 1})
         (await (async/wait-for #(= 2 (count @requests)) "this file's save is sent"))
         (ptk/emit! store #(update % :files dissoc lib-id))
         (rx/push! response (thp/rejection (:id @commit)))
         (await (async/wait-for #(= 3 (count @requests)) "the undo is queued and sent"))
         (t/is (= lib-id (get-in (nth @requests 2) [1 :id])))
         (t/is (= [[(thp/rename page-id lshape-id "X")]] (sent-changes requests 2)))
         (t/is (empty? (get-in @store [:persistence :buffer])))
         (t/is (nil? (get-in @store [:files lib-id])) "no local data is made up")
         (t/is (= "A" (thp/shape-name store file-id page-id shape-id)))
         (rx/push! response {:revn 2})
         (await (async/wait-for #(= :saved (get-in @store [:persistence :status]))
                                "the queue drains")))))))

;; Scenario: one action makes two commits in this file and the save keeps
;; the first and rejects the second. Proves: the kept commit of the action
;; is undone too, with a new commit, so no action is left half done.
(t/deftest ^:async a-rejection-undoes-the-kept-commits-of-the-same-action
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id response requests store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             group    (uuid/next)
             commit1  (grouped (thp/rename-commit file-id page-id shape-id "A" "B") group)
             commit2  (grouped (thp/attr-commit file-id page-id shape-id :opacity 1 0.5) group)]
         (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "B" :opacity 0.5)))
         (ptk/emit! store commit1 commit2 ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the action is sent"))
         (rx/push! response (thp/rejection (:id @commit2)))
         (await (async/wait-for #(seq (get-in @store [:persistence :buffer]))
                                "a new commit undoes the kept one"))
         (ptk/emit! store ::dps/force-persist)
         (await (async/wait-for #(= 2 (count @requests)) "the new commit is sent"))
         (t/is (= [[(thp/rename page-id shape-id "A")]] (sent-changes requests 1)))
         (t/is (= "A" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= 1 (thp/shape-attr store file-id page-id shape-id :opacity)))
         (rx/push! response {:revn 1})
         (await (async/wait-for #(= :saved (get-in @store [:persistence :status]))
                                "the queue drains")))))))

;; Scenario: applying a token to five shapes makes three commits inside one
;; undo transaction, all sent in one save; the server keeps the first two
;; and rejects the third. Proves: the whole action is reverted, the kept
;; commits by a new commit, so opacity and applied tokens are back to their
;; starting values on every shape.
(t/deftest ^:async a-rejection-reverts-every-commit-of-an-undo-transaction
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id response requests store]}]
       (let [page-id   (uuid/next)
             shape-ids (into [] (repeatedly 5 uuid/next))
             shapes    (map #(cts/setup-shape {:id % :type :rect :name "R" :opacity 1
                                               :parent-id uuid/zero :frame-id uuid/zero})
                            shape-ids)
             apply-to  (fn [ids]
                         (dch/commit-changes
                          {:redo-changes (into []
                                               (mapcat (fn [id]
                                                         [(thp/set-attr page-id id :opacity 0.5)
                                                          (thp/set-attr page-id id :applied-tokens {:opacity "half"})]))
                                               ids)
                           :undo-changes (into []
                                               (mapcat (fn [id]
                                                         [(thp/set-attr page-id id :opacity 1)
                                                          (thp/set-attr page-id id :applied-tokens nil)]))
                                               ids)}))
             tx-id     (js/Symbol)]
         (ptk/emit! store (thp/open-file file-id page-id
                                         {:pages [page-id]
                                          :pages-index {page-id {:id page-id
                                                                 :name "Page"
                                                                 :objects (into {uuid/zero (cts/setup-shape {:id uuid/zero :type :frame
                                                                                                             :shapes shape-ids})}
                                                                                (map (juxt :id identity))
                                                                                shapes)}}}))
         (ptk/emit! store
                    (dwu/start-undo-transaction tx-id :timeout 0)
                    (apply-to (subvec shape-ids 0 2))
                    (apply-to (subvec shape-ids 2 4))
                    (apply-to (subvec shape-ids 4 5))
                    (dwu/commit-undo-transaction tx-id)
                    ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the action is sent"))
         (let [groups (get-in (first @requests) [1 :changes-with-metadata])]
           (t/is (= 3 (count groups)) "the save carries the three commits")
           (rx/push! response (thp/rejection (:commit-id (nth groups 2)))))
         (await (async/wait-for #(seq (get-in @store [:persistence :buffer]))
                                "a new commit undoes the kept ones"))
         (ptk/emit! store ::dps/force-persist)
         (await (async/wait-for #(= 2 (count @requests)) "the new commit is sent"))
         (doseq [id shape-ids]
           (t/is (= 1 (thp/shape-attr store file-id page-id id :opacity)))
           (t/is (nil? (thp/shape-attr store file-id page-id id :applied-tokens))))
         (t/is (= #{1}
                  (into #{}
                        (comp (mapcat :changes)
                              (mapcat :operations)
                              (filter #(= :opacity (:attr %)))
                              (map :val))
                        (get-in (second @requests) [1 :changes-with-metadata])))
               "the new commit puts the kept opacity back on the server")
         (rx/push! response {:revn 1})
         (await (async/wait-for #(= :saved (get-in @store [:persistence :status]))
                                "the queue drains")))))))

;; UI state after a rollback.

;; Scenario: the rejected commit added the text being edited. Proves: the
;; rollback leaves edition mode, so the editor does not keep pointing at a
;; shape that no longer exists.
(t/deftest ^:async a-rollback-leaves-the-edition-of-a-removed-shape
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id response requests store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             text-id  (uuid/next)
             text     (cts/setup-shape {:id text-id :type :text :parent-id uuid/zero :frame-id uuid/zero})
             commit   (add-shape-commit file-id page-id text)]
         (ptk/emit! store
                    (thp/open-file file-id page-id (-> (thp/file-data page-id shape-id "A")
                                                       (thp/add-shape page-id text)))
                    #(assoc-in % [:workspace-local :edition] text-id))
         (ptk/emit! store commit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the new text is sent"))
         (rx/push! response (thp/rejection (:id @commit)))
         (await (async/wait-for #(nil? (get-in @store [:workspace-local :edition]))
                                "the rollback leaves edition mode"))
         (t/is (nil? (thp/shape-attr store file-id page-id text-id :id))))))))

;; Scenario: the user edits the nodes of a saved path and the rejected commit
;; changed that path. The path editor works on its own copy of the shape,
;; which still holds the rejected content. Proves: the rollback leaves the
;; edition and drops that copy, so the editor neither shows nor saves the
;; reverted content.
(t/deftest ^:async a-rollback-leaves-the-edition-of-a-changed-path
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id response requests store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             commit   (thp/rename-commit file-id page-id shape-id "A" "B")]
         (ptk/emit! store
                    (thp/open-file file-id page-id (thp/file-data page-id shape-id "B"))
                    #(-> %
                         (assoc-in [:workspace-local :edition] shape-id)
                         (assoc-in [:workspace-local :edit-path shape-id]
                                   {:edit-mode :move :old-content [:rejected]})
                         (assoc-in [:workspace-drawing :object]
                                   {:id shape-id :content [:rejected]})))
         (ptk/emit! store commit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the edit is sent"))
         (rx/push! response (thp/rejection (:id @commit)))
         (await (async/wait-for #(nil? (get-in @store [:workspace-local :edition]))
                                "the rollback leaves edition mode"))
         (t/is (= "A" (thp/shape-name store file-id page-id shape-id)))
         (t/is (nil? (get-in @store [:workspace-local :edit-path shape-id]))
               "the editor's state is dropped")
         (t/is (nil? (get-in @store [:workspace-drawing :object]))
               "the editor's copy of the path is dropped")
         (await (async/settle))
         (t/is (= 1 (count @requests)) "closing the editor saves nothing"))))))

;; Scenario: a rollback changes a shape other than the one being edited.
;; Proves: the edition stays open.
(t/deftest ^:async a-rollback-keeps-the-edition-of-an-unchanged-shape
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id response requests store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             other-id (uuid/next)
             other    (cts/setup-shape {:id other-id :type :rect :name "Other"
                                        :parent-id uuid/zero :frame-id uuid/zero})
             commit   (thp/rename-commit file-id page-id shape-id "A" "B")]
         (ptk/emit! store
                    (thp/open-file file-id page-id (-> (thp/file-data page-id shape-id "B")
                                                       (thp/add-shape page-id other)))
                    #(assoc-in % [:workspace-local :edition] other-id))
         (ptk/emit! store commit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the edit is sent"))
         (rx/push! response (thp/rejection (:id @commit)))
         (await (async/wait-for #(= "A" (thp/shape-name store file-id page-id shape-id))
                                "the rollback lands"))
         (await (async/settle))
         (t/is (= other-id (get-in @store [:workspace-local :edition]))))))))

;; Scenario: the color picker is open on a new rectangle when the save that
;; created it is rejected. Proves: the rollback closes the picker, which
;; would otherwise edit a shape that no longer exists.
(t/deftest ^:async a-rollback-closes-the-color-picker-of-a-removed-shape
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id response requests store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             rect-id  (uuid/next)
             rect     (cts/setup-shape {:id rect-id :type :rect :parent-id uuid/zero :frame-id uuid/zero})
             commit   (add-shape-commit file-id page-id rect)]
         (ptk/emit! store
                    (thp/open-file file-id page-id (-> (thp/file-data page-id shape-id "A")
                                                       (thp/add-shape page-id rect)))
                    #(-> %
                         (assoc-in [:workspace-local :selected] #{rect-id})
                         (assoc ::modal/modal {:id (uuid/next) :type :colorpicker :props {}})))
         (ptk/emit! store commit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the new rectangle is sent"))
         (rx/push! response (thp/rejection (:id @commit)))
         (await (async/wait-for #(empty? (get-in @store [:workspace-local :selected]))
                                "the rollback deselects the removed shape"))
         (t/is (nil? (::modal/modal @store)) "the color picker is closed"))))))

;; Scenario: the user undoes a rename with Ctrl+Z and the server rejects the
;; commit the undo makes. Proves: the rollback puts the rename back on
;; screen and the history back where it was, instead of clearing it.
(t/deftest ^:async a-rejected-undo-puts-the-change-and-the-history-back
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id response requests store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             item     (thp/undo-entry (thp/rename-commit file-id page-id shape-id "A" "B"))]
         (ptk/emit! store
                    (thp/open-file file-id page-id (thp/file-data page-id shape-id "B"))
                    #(assoc % :workspace-undo {:items [item] :index 0}))
         (ptk/emit! store dwu/undo)
         (await (async/wait-for #(= "A" (thp/shape-name store file-id page-id shape-id))
                                "the rename is undone"))
         (t/is (= -1 (get-in @store [:workspace-undo :index])))
         (ptk/emit! store ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the undo is sent"))
         (rx/push! response (thp/rejection
                             (get-in (first @requests) [1 :changes-with-metadata 0 :commit-id])))
         (await (async/wait-for #(= "B" (thp/shape-name store file-id page-id shape-id))
                                "the rename is back"))
         (t/is (= [item] (get-in @store [:workspace-undo :items])) "the history stays")
         (t/is (= 0 (get-in @store [:workspace-undo :index])) "it points at the rename again")
         (await (async/wait-for #(= :saved (get-in @store [:persistence :status]))
                                "the rollback settles")))))))

;; Version restores.

(defn- restore-version
  "The load of `file-id` that a peer's restore causes: another version
  with `data`."
  [file-id data]
  (#'dw/bundle-fetched {:file {:id file-id :revn 0 :vern 1 :data data}
                        :file-id file-id
                        :thumbnails {}}))

;; Scenario: the undo of a rejected rename cannot be applied, so the
;; rollback reloads the file. Proves: `::rolled-back` waits for the
;; reloaded data, so a listener that reads the listed shapes sees the
;; server data, never the rejected one.
(t/deftest ^:async a-rollback-that-reloads-the-file-is-reported-after-the-reload
  (let [reloads  (atom 0)
        original (get-method ptk/resolve ::dw/reload-current-file)]
    (-add-method ptk/resolve ::dw/reload-current-file
                 (fn [_ _]
                   (swap! reloads inc)
                   (ptk/data-event ::reloaded {})))
    (try
      (await
       (thp/with-persistence
         (^:async fn [{:keys [file-id response requests store]}]
           (let [page-id  (uuid/next)
                 shape-id (uuid/next)
                 ;; A change type with no handler, so its undo throws
                 commit   (ptk/data-event ::dch/commit
                                          (update @(thp/rename-commit file-id page-id shape-id "A" "B")
                                                  :undo-changes #(into [{:type :debug-fail}] %)))
                 seen     (atom [])
                 sub      (->> (ptk/input-stream store)
                               (rx/filter (ptk/type? ::dps/rolled-back))
                               (rx/subs! (fn [event]
                                           (swap! seen conj
                                                  [(:shape-ids @event)
                                                   (thp/shape-name store file-id page-id shape-id)]))))]
             (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "B")))
             (ptk/emit! store commit ::dps/force-persist)
             (await (async/wait-for #(= 1 (count @requests)) "the rename is sent"))
             (rx/push! response (thp/rejection (:id @commit)))
             (await (async/wait-for #(= 1 @reloads) "the rollback reloads the file"))
             (await (async/settle))
             (t/is (empty? @seen) "nothing is reported before the reload")
             (ptk/emit! store (#'dw/bundle-fetched {:file {:id file-id :revn 0
                                                           :data (thp/file-data page-id shape-id "A")}
                                                    :file-id file-id
                                                    :thumbnails {}}))
             (await (async/wait-for #(seq @seen) "the rollback is reported"))
             (t/is (= [[#{shape-id} "A"]] @seen) "the listener reads the reloaded data")
             (rx/dispose! sub)))))
      (finally
        (-add-method ptk/resolve ::dw/reload-current-file original)))))

;; Scenario: a save of two renames is in flight and a third rename waits in
;; the queue when a peer restores an earlier version; the file reloads to
;; it and a peer's change to it arrives. The answer then comes: the server
;; kept the first rename and rejected the second, before the restore.
;; Proves: neither the peer's change, the answer nor its rollback replays
;; the renames on the reloaded data, the user gets no rejection warning,
;; and the queued rename, made on the replaced version, is dropped unsent.
(t/deftest ^:async an-answer-from-before-a-restore-leaves-the-reloaded-file-alone
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id response requests store failures]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             commit1  (thp/rename-commit file-id page-id shape-id "A" "B")
             commit2  (thp/rename-commit file-id page-id shape-id "B" "C")
             commit3  (thp/rename-commit file-id page-id shape-id "C" "D")]
         (ptk/emit! store
                    (thp/open-file file-id page-id (thp/file-data page-id shape-id "D"))
                    #(assoc-in % [:files file-id :vern] 0))
         (ptk/emit! store commit1 commit2 ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the first two renames are sent"))
         (ptk/emit! store commit3 ::dps/force-persist)
         (await (async/wait-for #(= 2 (count (get-in @store [:persistence :queue])))
                                "the third rename is queued"))

         (ptk/emit! store (restore-version file-id (thp/file-data page-id shape-id "Restored")))
         (ptk/emit! store (thp/remote-commit file-id 1 [(thp/set-attr page-id shape-id :opacity 0.5)]))
         (await (async/settle))
         (t/is (= "Restored" (thp/shape-name store file-id page-id shape-id))
               "a peer's change does not replay the renames")
         (rx/push! response (thp/rejection (:id @commit2)))
         (await (async/wait-for #(and (= :saved (get-in @store [:persistence :status]))
                                      (empty? (get-in @store [:persistence :queue])))
                                "the queue drains"))
         (t/is (= "Restored" (thp/shape-name store file-id page-id shape-id))
               "the file keeps the restored version")
         (t/is (= 0.5 (thp/shape-attr store file-id page-id shape-id :opacity)))
         (t/is (empty? @failures) "no rejection warning for a replaced version")
         (t/is (= 1 (count @requests)) "the rename made on the replaced version is not sent"))))))

;; Scenario: a save is in flight when a peer restores an earlier version and
;; the file reloads; the server handled the save after the restore, so it
;; refuses it for its old version. Proves: the failure of a save made on a
;; replaced version drops it instead of halting the queue and locking the
;; workspace.
(t/deftest ^:async a-save-refused-after-a-restore-is-dropped
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id response requests store failures]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)]
         (ptk/emit! store
                    (thp/open-file file-id page-id (thp/file-data page-id shape-id "B"))
                    #(assoc-in % [:files file-id :vern] 0))
         (ptk/emit! store (thp/rename-commit file-id page-id shape-id "A" "B") ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the rename is sent"))
         (ptk/emit! store (restore-version file-id (thp/file-data page-id shape-id "Restored")))
         (rx/error! response (ex-info "A different version has been restored for the file."
                                      {:type :validation :code :vern-conflict}))
         (await (async/wait-for #(and (= :saved (get-in @store [:persistence :status]))
                                      (empty? (get-in @store [:persistence :queue])))
                                "the refused save is dropped"))
         (t/is (empty? @failures))
         (t/is (nil? (get-in @store [:workspace-global :persistence-lock])))
         (t/is (= "Restored" (thp/shape-name store file-id page-id shape-id))))))))

(defn- comment-thread
  "A comment thread of `file-id` on `page-id`, pinned on `frame-id`."
  [file-id page-id frame-id position]
  {:id (uuid/next) :page-id page-id :file-id file-id :project-id (uuid/next)
   :owner-id (uuid/next) :file-name "File" :seqn 1 :content "Note"
   :participants #{} :created-at (ct/now) :modified-at (ct/now)
   :position position :frame-id frame-id})

;; Scenario: comment #1 sits on board Y. During a save Y is moved, which
;; moves pin #1 in the same action, and board R is drawn and gets comment
;; #2. The server rejects the move, so the move, the pin move and R are
;; rolled back. Comment positions are saved by their own requests, so the
;; server already holds the moved pin and #2 on R. Proves: pin #1 goes back
;; to its spot on screen and on the server, and #2, whose board is gone,
;; moves to the page root, as deleting the board does.
(t/deftest ^:async a-rollback-puts-comment-pins-back-and-detaches-them-from-removed-boards
  (let [answer   (rx/subject)
        respond  (fn [cmd _]
                   (if (= :update-file cmd)
                     (->> answer (rx/take 1) (rx/observe-on :async))
                     (rx/of nil)))]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id requests store]}]
         (let [page-id  (uuid/next)
               shape-id (uuid/next)
               board-y  (cts/setup-shape {:id (uuid/next) :type :frame :name "Y"
                                          :parent-id uuid/zero :frame-id uuid/zero})
               board-r  (cts/setup-shape {:id (uuid/next) :type :frame :name "R"
                                          :parent-id uuid/zero :frame-id uuid/zero})
               [p0 p1 p2] [(gpt/point 610 10) (gpt/point 760 10) (gpt/point 20 20)]
               thread-1 (comment-thread file-id page-id (:id board-y) p1)
               thread-2 (comment-thread file-id page-id (:id board-r) p2)
               group    (uuid/next)
               move     (grouped (thp/rename-commit file-id page-id (:id board-y) "Y" "Y moved") group)
               pin      (grouped (ptk/data-event
                                  ::dch/commit
                                  {:id (uuid/next) :file-id file-id :file-revn 0 :file-vern 0
                                   :source :local :features #{}
                                   :redo-changes [{:type :set-comment-thread-position :page-id page-id
                                                   :comment-thread-id (:id thread-1)
                                                   :frame-id (:id board-y) :position p1}]
                                   :undo-changes [{:type :set-comment-thread-position :page-id page-id
                                                   :comment-thread-id (:id thread-1)
                                                   :frame-id (:id board-y) :position p0}]})
                                 group)
               draw     (add-shape-commit file-id page-id board-r)
               data     (-> (thp/file-data page-id shape-id "A")
                            (thp/add-shape page-id (assoc board-y :name "Y moved"))
                            (thp/add-shape page-id board-r)
                            (assoc-in [:pages-index page-id :comment-thread-positions]
                                      {(:id thread-1) {:frame-id (:id board-y) :position p1}
                                       (:id thread-2) {:frame-id (:id board-r) :position p2}}))
               sent     (fn [cmd] (into [] (comp (filter #(= cmd (first %))) (map second)) @requests))]
           ;; The local data and the rendered pins already hold the edits
           (ptk/emit! store
                      (thp/open-file file-id page-id data)
                      #(assoc % :comment-threads {(:id thread-1) thread-1 (:id thread-2) thread-2})
                      (dwcm/watch-comment-thread-position-changes (rx/subject)))
           (ptk/emit! store move pin draw ::dps/force-persist)
           (await (async/wait-for #(seq (sent :update-file)) "the edits are sent"))
           (rx/push! answer (thp/rejection (:id @move)))
           (await (async/wait-for #(seq (sent :update-comment-thread-frame))
                                  "the rollback updates the comments"))
           (t/is (nil? (thp/shape-attr store file-id page-id (:id board-r) :id)) "R is gone")
           (t/is (= p0 (get-in @store [:comment-threads (:id thread-1) :position]))
                 "pin #1 is back on screen")
           (t/is (= [{:id (:id thread-1) :position p0 :frame-id (:id board-y)}]
                    (sent :update-comment-thread-position))
                 "and on the server")
           (t/is (= uuid/zero (get-in @store [:comment-threads (:id thread-2) :frame-id]))
                 "comment #2 leaves the removed board")
           (t/is (= p2 (get-in @store [:comment-threads (:id thread-2) :position]))
                 "and keeps its spot")
           (t/is (= [{:id (:id thread-2) :frame-id uuid/zero}]
                    (sent :update-comment-thread-frame)))
           (rx/end! answer)))
       respond))))


(defn- rejection-notice
  "Saves a rename of the open file and answers it with `answer` applied to
  a rejection of it, after `prepare` updates the state (given the file
  id) while the save is in flight. Resolves with the params the notice was
  flashed with; `tr` answers each key with its arguments."
  [prepare answer]
  (let [flashes (atom [])]
    (-> (thp/with-persistence
          (^:async fn [{:keys [file-id response requests store]}]
            (await
             (mock/with-mocks*
               {errors/flash (fn [& {:as params}]
                               (swap! flashes conj params)
                               (js/Promise.resolve nil))
                i18n/tr      (fn ([key] [key]) ([key & args] (into [key] args)))}
               (let [page-id  (uuid/next)
                     shape-id (uuid/next)
                     commit1  (thp/rename-commit file-id page-id shape-id "A" "B")]
                 (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "B")))
                 (ptk/emit! store commit1 ::dps/force-persist)
                 (await (async/wait-for #(= 1 (count @requests)) "the rename is sent"))
                 (ptk/emit! store #(prepare % file-id))
                 (rx/push! response (answer (thp/rejection (:id @commit1))))
                 (await (async/wait-for #(seq @flashes) "the notice is flashed")))))))
        (.then (fn [_] (first @flashes))))))

;; Scenario: an edit made while the save was in flight is undone with the
;; rejected one. Proves: the notice says the latest changes were undone,
;; and goes away by itself.
(t/deftest ^:async a-rejection-notice-says-the-latest-changes-were-undone
  (let [{:keys [hint tag timeout]} (await (rejection-notice (fn [state _] state) identity))]
    (t/is (= ["errors.save-rejected-changes-undone"] hint))
    (t/is (= dps/rejected-tag tag))
    (t/is (some? timeout))))

;; Scenario: the user went to another file before the answer came back.
;; Proves: the notice names the file it is about.
(t/deftest ^:async a-rejection-in-a-file-not-open-names-it
  (let [{:keys [hint]} (await (rejection-notice
                               (fn [state file-id]
                                 (-> state
                                     (assoc-in [:files file-id :name] "Brand kit")
                                     (assoc :current-file-id (uuid/next))))
                               identity))]
    (t/is (= ["errors.save-rejected-changes-undone-in-file" "Brand kit"] hint))))

;; Scenario: the page holds data that was invalid before the change, so the
;; backend flags the rejection. Proves: the notice says the data is damaged.
(t/deftest ^:async a-rejection-on-damaged-data-says-so
  (let [{:keys [hint]} (await (rejection-notice
                               (fn [state _] state)
                               #(assoc-in % [:rejected :preexisting-damage] true)))]
    (t/is (= ["errors.save-rejected-damaged-data"] hint))))

;; Scenario: the repair notice of the open file is still on screen when a
;; save of it comes back rejected. The store holds one toast. Proves: the
;; notice tells both, and stays like the repair notice did.
(t/deftest ^:async a-rejection-keeps-the-repair-notice-on-screen
  (let [{:keys [hint tag timeout]}
        (await (rejection-notice
                (fn [state _]
                  (assoc state :notification {:content "repaired" :tag dps/file-repaired-tag}))
                identity))]
    (t/is (= ["workspace.notifications.file-repaired-changes-undone"] hint))
    (t/is (= dps/repaired-rejected-tag tag))
    (t/is (nil? timeout))))
