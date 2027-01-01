;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.comments-sync-test
  "A comment thread that another session changed reaches the open file."
  (:require
   [app.common.geom.point :as gpt]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.main.data.comments :as dcmt]
   [app.main.data.websocket :as dws]
   [app.main.data.workspace.comments :as dwcm]
   [app.main.data.workspace.notifications :as dwntf]
   [app.main.repo :as rp]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(def ^:private file-id (uuid/next))
(def ^:private page-id (uuid/next))
(def ^:private team-id (uuid/next))
(def ^:private thread-id (uuid/next))
(def ^:private other-id (uuid/next))

(defn- thread
  [id & {:as attrs}]
  (merge {:id id
          :file-id file-id
          :page-id page-id
          :frame-id uuid/zero
          :position (gpt/point 10 10)
          :count-comments 1
          :count-unread-comments 0}
         attrs))

(defn- state-with
  [& threads]
  {:current-file-id file-id
   :current-page-id page-id
   :comment-threads (into {} (map (juxt :id identity)) threads)
   :files {file-id {:id file-id
                    :data {:pages-index
                           {page-id {:id page-id
                                     :comment-thread-positions
                                     (into {}
                                           (map (juxt :id #(select-keys % [:position :frame-id])))
                                           threads)}}}}}})

(defn- positions
  [state]
  (get-in state [:files file-id :data :pages-index page-id :comment-thread-positions]))

(defn- change-message
  [id]
  {:type :comment-change
   :topic file-id
   :file-id file-id
   :thread-id id
   :profile-id (uuid/next)
   :session-id (uuid/next)})

(defn- ^:async run-with
  "Runs `body` with a store subscribed to the file and answers each command
  with `(respond cmd params)`. Returns the last state, all the states the
  store went through and the commands that were sent."
  [state respond body]
  (let [states   (atom [])
        commands (atom [])]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [cmd params]
                             (swap! commands conj [cmd params])
                             (respond cmd params)))}
       (let [store (ptk/store {:state state :on-error #(throw %)})]
         (add-watch store ::states (fn [_ _ _ state] (swap! states conj state)))
         (ptk/emit! store (dwntf/initialize team-id file-id))
         (await (async/settle))
         (await (body store))
         (await (async/settle))
         (ptk/emit! store (dwntf/finalize file-id))
         (await (async/settle)))))
    {:state (last @states)
     :states @states
     :commands @commands}))

(defn- wait-ms
  "Resolves after the time that groups the changes that arrive together."
  [ms]
  (js/Promise. (fn [resolve] (js/setTimeout resolve ms))))

(defn- receive
  [store & messages]
  (doseq [message messages]
    (ptk/emit! store (ptk/data-event ::dws/message message)))
  (wait-ms 80))

(t/deftest ^:async a-remote-change-updates-only-its-thread
  (let [changed (thread thread-id
                        :position (gpt/point 50 60)
                        :is-resolved true
                        :count-unread-comments 1)
        other   (thread other-id)
        result  (await (run-with (state-with (thread thread-id) other)
                                 (fn [cmd _]
                                   (case cmd :get-comment-thread (rx/of changed)))
                                 #(receive % (change-message thread-id))))]
    (t/is (= {thread-id changed other-id other}
             (:comment-threads (:state result))))
    (t/is (= {:position (gpt/point 50 60) :frame-id uuid/zero}
             (get (positions (:state result)) thread-id))
          "a later drag of its board starts from the new position")
    (t/is (every? #(contains? (:comment-threads %) thread-id) (:states result))
          "the bubble is never taken away while the thread is read")
    (t/is (= [[:get-comment-thread {:file-id file-id :id thread-id :share-id nil}]]
             (:commands result)))))

(t/deftest ^:async a-remote-reply-reaches-the-open-thread
  (let [comment-1 {:id (uuid/next) :thread-id thread-id :content "one"}
        comment-2 {:id (uuid/next) :thread-id thread-id :content "two"}
        result    (await (run-with (assoc (state-with (thread thread-id))
                                          :comments {thread-id {(:id comment-1) comment-1}}
                                          :comments-local {:open thread-id})
                                   (fn [cmd _]
                                     (case cmd
                                       :get-comment-thread (rx/of (thread thread-id :count-comments 2))
                                       :get-comments       (rx/of [comment-1 comment-2])))
                                   #(receive % (change-message thread-id))))]
    (t/is (= {(:id comment-1) comment-1
              (:id comment-2) comment-2}
             (get-in result [:state :comments thread-id])))))

(t/deftest ^:async a-thread-deleted-by-a-peer-goes-away-and-closes
  (let [result (await (run-with (assoc (state-with (thread thread-id) (thread other-id))
                                       :comments {thread-id {}}
                                       :comments-local {:open thread-id :show :all})
                                (fn [cmd _]
                                  (case cmd :get-comment-thread (rx/of nil)))
                                #(receive % (change-message thread-id))))
        state  (:state result)]
    (t/is (= #{other-id} (set (keys (:comment-threads state)))))
    (t/is (= #{other-id} (set (keys (positions state)))))
    (t/is (not (contains? (:comments state) thread-id)))
    (t/is (= {:show :all} (:comments-local state)))))

(t/deftest ^:async the-answer-to-an-older-change-does-not-win
  (let [answers (atom [])
        result  (await (run-with (state-with (thread thread-id))
                                 (fn [_ _]
                                   (let [answer (rx/subject)]
                                     (swap! answers conj answer)
                                     answer))
                                 (^:async fn [store]
                                   (await (receive store (change-message thread-id)))
                                   (await (receive store (change-message thread-id)))
                                   (let [[older newer] @answers]
                                     (rx/push! newer (thread thread-id :count-comments 3))
                                     (rx/push! older (thread thread-id :count-comments 2)))
                                   (await (async/settle)))))]
    (t/is (= 3 (get-in result [:state :comment-threads thread-id :count-comments])))))

(t/deftest ^:async a-failed-read-keeps-the-thread
  (let [result (await (run-with (state-with (thread thread-id))
                                (fn [_ _] (rx/throw (ex-info "offline" {:type :offline})))
                                #(receive % (change-message thread-id))))]
    (t/is (contains? (get-in result [:state :comment-threads]) thread-id))))

(t/deftest ^:async a-resync-reads-the-threads-again-without-emptying-them
  (let [added   (uuid/next)
        comment {:id (uuid/next) :thread-id thread-id :content "missed"}
        result  (await (run-with (assoc (state-with (thread thread-id) (thread other-id))
                                        :comments-local {:open thread-id})
                                 (fn [cmd _]
                                   (case cmd
                                     :get-comment-threads (rx/of [(thread thread-id) (thread added)])
                                     :get-comment-thread  (rx/of (thread thread-id))
                                     :get-comments        (rx/of [comment])))
                                 (^:async fn [store]
                                   (ptk/emit! store (dcmt/resync-comments file-id))
                                   (await (async/settle)))))]
    (t/is (= #{thread-id added}
             (set (keys (get-in result [:state :comment-threads]))))
          "it adds the missed threads and drops the deleted ones")
    (t/is (= [:get-comment-threads :get-comments] (mapv first (:commands result)))
          "each read is made once")
    (t/is (every? #(contains? (:comment-threads %) thread-id) (:states result)))
    (t/is (= {(:id comment) comment} (get-in result [:state :comments thread-id])))))

(t/deftest reading-the-threads-of-a-file-drops-the-ones-of-another-file
  (let [foreign (thread other-id :file-id (uuid/next))
        state   (ptk/update (dcmt/retrieve-comment-threads file-id)
                            (state-with (thread thread-id) foreign))]
    (t/is (= #{thread-id} (set (keys (:comment-threads state)))))))

(t/deftest ^:async a-thread-deleted-while-disconnected-closes-without-an-error
  (let [result (await (run-with (assoc (state-with (thread thread-id) (thread other-id))
                                       :comments-local {:open thread-id})
                                (fn [cmd _]
                                  (case cmd
                                    :get-comment-threads (rx/of [(thread other-id)])
                                    :get-comment-thread  (rx/of nil)))
                                (^:async fn [store]
                                  (ptk/emit! store (dcmt/resync-comments file-id))
                                  (await (async/settle)))))]
    (t/is (= #{other-id} (set (keys (get-in result [:state :comment-threads])))))
    (t/is (nil? (get-in result [:state :comments-local :open])))))

(t/deftest ^:async many-changes-at-once-are-read-together
  (let [result (await (run-with (state-with (thread thread-id) (thread other-id))
                                (fn [cmd _]
                                  (case cmd
                                    :get-comment-threads
                                    (rx/of [(thread thread-id :count-comments 2)
                                            (thread other-id :count-comments 3)])))
                                #(receive %
                                          (change-message thread-id)
                                          (change-message other-id)
                                          (change-message thread-id))))]
    (t/is (= [:get-comment-threads] (mapv first (:commands result))))
    (t/is (= [2 3] (map #(get-in result [:state :comment-threads % :count-comments])
                        [thread-id other-id])))))

(def ^:private required-attrs
  {:project-id (uuid/next)
   :owner-id (uuid/next)
   :file-name "file"
   :seqn 1
   :content "hello"
   :participants #{}
   :created-at (ct/now)
   :modified-at (ct/now)})

(t/deftest ^:async a-read-that-crosses-an-own-change-does-not-undo-it
  ;; The read starts first and answers last, with the data from before the
  ;; change of this session.
  (let [reads  (atom [])
        write  (rx/subject)
        before (merge (thread thread-id) required-attrs {:is-resolved false})
        after  (assoc before :is-resolved true)
        result (await (run-with (state-with before)
                                (fn [cmd _]
                                  (case cmd
                                    :update-comment-thread write
                                    :get-comment-thread    (let [read (rx/subject)]
                                                             (swap! reads conj read)
                                                             read)))
                                (^:async fn [store]
                                  (await (receive store (change-message thread-id)))
                                  (ptk/emit! store (dcmt/update-comment-thread after))
                                  (await (async/settle))
                                  (rx/push! (first @reads) before)
                                  (await (async/settle))
                                  (t/is (= 1 (count @reads)) "it waits for the write to end")
                                  (rx/push! write nil)
                                  (rx/end! write)
                                  (await (async/settle))
                                  (rx/push! (last @reads) (assoc after :count-comments 5))
                                  (await (async/settle)))))]
    (t/is (= 2 (count @reads)))
    (t/is (every? #(get-in % [:comment-threads thread-id :is-resolved])
                  (drop-while #(not (get-in % [:comment-threads thread-id :is-resolved]))
                              (:states result))))
    (t/is (= 5 (get-in result [:state :comment-threads thread-id :count-comments])))))

(t/deftest ^:async a-thread-created-during-a-full-read-is-kept
  (let [read   (rx/subject)
        result (await (run-with (state-with (thread thread-id))
                                (fn [cmd _] (case cmd :get-comment-threads read))
                                (^:async fn [store]
                                  (ptk/emit! store (dcmt/retrieve-comment-threads file-id))
                                  (await (async/settle))
                                  (ptk/emit! store (dcmt/created-thread-on-workspace
                                                    (thread other-id :comment {:id (uuid/next)})))
                                  (rx/push! read [(thread thread-id)])
                                  (await (async/settle)))))]
    (t/is (= #{thread-id other-id}
             (set (keys (get-in result [:state :comment-threads])))))))

(t/deftest ^:async a-full-read-that-starts-during-an-own-change-does-not-undo-it
  ;; The server reads before it commits the write, and answers after it.
  (let [read   (rx/subject)
        write  (rx/subject)
        before (merge (thread thread-id) required-attrs {:is-resolved false})
        after  (assoc before :is-resolved true)
        result (await (run-with (state-with before)
                                (fn [cmd _]
                                  (case cmd
                                    :update-comment-thread write
                                    :get-comment-threads   read
                                    :get-comment-thread    (rx/of after)))
                                (^:async fn [store]
                                  (ptk/emit! store (dcmt/update-comment-thread after))
                                  (await (async/settle))
                                  (ptk/emit! store (dcmt/retrieve-comment-threads file-id))
                                  (await (async/settle))
                                  (rx/push! write nil)
                                  (rx/end! write)
                                  (await (async/settle))
                                  (rx/push! read [before])
                                  (await (async/settle)))))]
    (t/is (true? (get-in result [:state :comment-threads thread-id :is-resolved])))))

(t/deftest ^:async a-read-that-crosses-an-own-reply-does-not-hide-it
  (let [reads  (atom [])
        create (rx/subject)
        opened (merge (thread thread-id) required-attrs)
        first* {:id (uuid/next) :thread-id thread-id :content "one"}
        reply  {:id (uuid/next) :thread-id thread-id :content "mine"}
        result (await (run-with (assoc (state-with opened)
                                       :comments {thread-id {(:id first*) first*}}
                                       :comments-local {:open thread-id})
                                (fn [cmd _]
                                  (case cmd
                                    :create-comment     create
                                    :get-comment-thread (rx/of opened)
                                    :get-comments       (let [read (rx/subject)]
                                                          (swap! reads conj read)
                                                          read)))
                                (^:async fn [store]
                                  (await (receive store (change-message thread-id)))
                                  (ptk/emit! store (dcmt/add-comment opened "mine"))
                                  (await (async/settle))
                                  (rx/push! create reply)
                                  (rx/end! create)
                                  (await (async/settle))
                                  (rx/push! (first @reads) [first*])
                                  (await (async/settle)))))]
    (t/is (contains? (get-in result [:state :comments thread-id]) (:id reply)))))

(t/deftest ^:async an-undo-does-not-bring-back-a-thread-a-peer-deleted
  (let [result (await (run-with (state-with (thread other-id))
                                (fn [_ _] (rx/throw (ex-info "not found" {:type :not-found})))
                                (^:async fn [store]
                                  (ptk/emit! store (#'dwcm/sync-comment-thread-position
                                                    {:comment-thread-id thread-id
                                                     :position (gpt/point 1 1)
                                                     :frame-id uuid/zero})
                                             identity)
                                  (await (async/settle)))))]
    (t/is (= [] (:commands result)))
    (t/is (= #{other-id} (set (keys (get-in result [:state :comment-threads])))))))

(t/deftest ^:async a-move-during-a-version-preview-reaches-the-live-file
  (let [moved  (thread thread-id :position (gpt/point 50 60))
        state  (state-with (thread thread-id))
        result (await (run-with (assoc state :workspace-versions
                                       {:backup (get-in state [:files file-id])})
                                (fn [cmd _]
                                  (case cmd :get-comment-thread (rx/of moved)))
                                #(receive % (change-message thread-id))))]
    (t/is (= (gpt/point 50 60)
             (get-in result [:state :workspace-versions :backup :data :pages-index page-id
                             :comment-thread-positions thread-id :position])))))

(t/deftest ^:async a-failed-resync-keeps-the-threads-and-is-not-reported
  (let [result (await (run-with (state-with (thread thread-id))
                                (fn [_ _] (rx/throw (ex-info "server" {:type :server-error})))
                                (^:async fn [store]
                                  (ptk/emit! store (dcmt/resync-comments file-id))
                                  (await (async/settle)))))]
    (t/is (contains? (get-in result [:state :comment-threads]) thread-id))))

(t/deftest ^:async a-resync-that-crosses-another-thread-still-gets-the-open-comments
  ;; The answer for the other thread is stored first, so the comments of the
  ;; open one are asked for before all the threads are stored.
  (let [threads (rx/subject)
        reads   (atom [])
        comment {:id (uuid/next) :thread-id thread-id :content "missed"}
        result  (await (run-with (assoc (state-with (thread thread-id) (thread other-id))
                                        :comments-local {:open thread-id})
                                 (fn [cmd {:keys [id]}]
                                   (case cmd
                                     :get-comment-threads threads
                                     :get-comment-thread  (rx/of (thread id))
                                     :get-comments        (let [read (rx/subject)]
                                                            (swap! reads conj read)
                                                            read)))
                                 (^:async fn [store]
                                   (ptk/emit! store (dcmt/resync-comments file-id))
                                   (await (async/settle))
                                   (ptk/emit! store (dcmt/sync-comment-thread file-id other-id))
                                   (await (async/settle))
                                   (rx/push! threads [(thread thread-id) (thread other-id)])
                                   (await (async/settle))
                                   (rx/push! (first @reads) [])
                                   (await (async/settle))
                                   (rx/push! (last @reads) [comment])
                                   (await (async/settle)))))]
    (t/is (= {(:id comment) comment} (get-in result [:state :comments thread-id])))))
