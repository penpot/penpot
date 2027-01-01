;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.comments
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.geom.point :as gpt]
   [app.common.logging :as log]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.types.shape-tree :as ctst]
   [app.common.uuid :as uuid]
   [app.main.data.event :as ev]
   [app.main.data.helpers :as dsh]
   [app.main.data.notifications :as ntf]
   [app.main.data.team :as dtm]
   [app.main.repo :as rp]
   [app.util.i18n :as i18n :refer [tr]]
   [app.util.storage :as storage]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]
   [potok.v2.core :as ptk]))

(def ^:private schema:comment-thread
  [:map {:title "CommentThread"}
   [:id ::sm/uuid]
   [:page-id ::sm/uuid]
   [:file-id ::sm/uuid]
   [:project-id ::sm/uuid]
   [:owner-id ::sm/uuid]
   [:owner-fullname {:optional true} ::sm/text]
   [:owner-email {:optional true} ::sm/email]
   [:page-name {:optional true} ::sm/text]
   [:file-name ::sm/text]
   [:seqn :int]
   [:content :string]
   [:participants ::sm/set-of-uuid]
   [:created-at ::ct/inst]
   [:modified-at ::ct/inst]
   [:position ::gpt/point]
   [:count-unread-comments {:optional true} :int]
   [:count-comments {:optional true} :int]])

(def ^:private schema:comment
  [:map {:title "Comment"}
   [:id ::sm/uuid]
   [:thread-id ::sm/uuid]
   [:file-id ::sm/uuid]
   [:owner-id ::sm/uuid]
   [:owner-fullname {:optional true} ::sm/text]
   [:owner-email {:optional true} ::sm/email]
   [:created-at ::ct/inst]
   [:modified-at ::ct/inst]
   [:content :string]])

(def check-comment-thread!
  (sm/check-fn schema:comment-thread))

(def check-comment!
  (sm/check-fn schema:comment))

(declare create-draft-thread)
(declare retrieve-comment-threads)
(declare sync-comment-thread)

(def r-mentions #"@\[([^\]]*)\]\(([^\)]*)\)")

(defn valid-comment-content?
  [content]
  (when (string? content)
    (let [content (str/trim content)]
      (and (not (str/blank? content))
           (not= content "\u200b")))))

(defn extract-mentions
  "Retrieves the mentions in the content as an array of uuids"
  [content]
  (->> (re-seq r-mentions content)
       (mapv (fn [[_ _ id]] (uuid/parse id)))))

(defn update-mentions
  "Updates the params object with the mentiosn"
  [{:keys [content] :as props}]
  (assoc props :mentions (extract-mentions content)))

;; The text of the replies and editions that were not sent yet, by the id of
;; the thread or the comment. It is kept out of the components because they go
;; away when the thread closes, and a drag of its bubble closes it.

(defn update-unsent
  [id content]
  (ptk/reify ::update-unsent
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:comments-unsent id] content))))

(defn- drop-unsent
  [state id]
  (d/update-when state :comments-unsent dissoc id))

(defn discard-unsent
  [id]
  (ptk/reify ::discard-unsent
    ptk/UpdateEvent
    (update [_ state]
      (drop-unsent state id))))

(defn- restore-unsent
  "Puts back a text that could not be sent, unless the user wrote another one
  meanwhile."
  [id content]
  (ptk/reify ::restore-unsent
    ptk/UpdateEvent
    (update [_ state]
      (update-in state [:comments-unsent id]
                 #(if (valid-comment-content? %) % content)))))

(defn- drop-blank-unsent
  [state]
  (d/update-when state :comments-unsent
                 (fn [unsent]
                   (into {} (filter #(valid-comment-content? (val %))) unsent))))

(defn- remove-thread
  "Takes a thread away with everything that depends on it."
  [state thread-id]
  (let [{:keys [file-id page-id]} (dm/get-in state [:comment-threads thread-id])
        comment-ids (keys (dm/get-in state [:comments thread-id]))]
    (-> (reduce drop-unsent state (cons thread-id comment-ids))
        (d/update-when :comments dissoc thread-id)
        (d/update-when :comment-threads dissoc thread-id)
        (dsh/update-page (or file-id (:current-file-id state))
                         (or page-id (:current-page-id state))
                         #(d/update-when % :comment-thread-positions dissoc thread-id))
        (cond-> (= thread-id (dm/get-in state [:comments-local :open]))
          (update :comments-local dissoc :open :options)))))

;; A read of a thread can cross a change of the same thread made in this
;; session, and bring the data from before it. `:comments-revs` tells it: for
;; each thread, `:rev` grows with every change and `:pending` counts the writes
;; the server did not answer yet.

(defn- bump-rev
  [state thread-id]
  (update-in state [:comments-revs thread-id :rev] (fnil inc 0)))

(defn- pending-write?
  [state thread-id]
  (pos? (dm/get-in state [:comments-revs thread-id :pending] 0)))

(defn- fresh-read?
  "True when the thread did not change since `revs` was taken, just before
  the read."
  [state revs thread-id]
  (and (not (pending-write? state thread-id))
       (= (dm/get-in revs [thread-id :rev])
          (dm/get-in state [:comments-revs thread-id :rev]))))

(defn- write-started
  [thread-id]
  (ptk/reify ::write-started
    ptk/UpdateEvent
    (update [_ state]
      (-> (bump-rev state thread-id)
          (update-in [:comments-revs thread-id :pending] (fnil inc 0))))))

(defn- write-ended
  [thread-id]
  (ptk/reify ::write-ended
    ptk/UpdateEvent
    (update [_ state]
      (-> (bump-rev state thread-id)
          (update-in [:comments-revs thread-id :pending] dec)))

    ptk/WatchEvent
    (watch [_ state _]
      (if (and (dm/get-in state [:comments-revs thread-id :stale])
               (not (pending-write? state thread-id)))
        (rx/of (sync-comment-thread (:current-file-id state) thread-id))
        (rx/empty)))))

(defn track-write
  "Wraps the request that writes a thread, so the reads that cross it are not
  used."
  [thread-id request]
  (rx/concat
   (rx/of (write-started thread-id))
   (rx/catch (fn [cause]
               (rx/concat (rx/of (write-ended thread-id))
                          (rx/throw cause)))
             request)
   (rx/of (write-ended thread-id))))

(defn created-thread-on-workspace
  ([params]
   (created-thread-on-workspace params true))
  ([{:keys [id comment page-id] :as thread} open?]
   (ptk/reify ::created-thread-on-workspace
     ptk/UpdateEvent
     (update [_ state]
       (let [position (select-keys thread [:position :frame-id])
             page-id  (or page-id (:current-page-id state))]
         (-> state
             (update :comment-threads assoc id (dissoc thread :comment))
             (dsh/update-page page-id #(update % :comment-thread-positions assoc id position))
             (cond-> open?
               (update :comments-local assoc :open id))
             (update :comments-local assoc :options nil)
             (update :comments-local dissoc :draft)
             (update-in [:comments id] assoc (:id comment) comment))))

     ptk/WatchEvent
     (watch [it _ _]
       (rx/of (ev/event
               (merge {::ev/name "create-comment-thread"
                       ::ev/origin "workspace"
                       :id id
                       :content-size (count (:content comment))}
                      (meta it))))))))

(def ^:private
  schema:create-thread-on-workspace
  [:map {:title "created-thread-on-workspace"}
   [:page-id ::sm/uuid]
   [:file-id ::sm/uuid]
   [:position ::gpt/point]
   [:content :string]])

(defn create-thread-on-workspace
  ([params]
   (create-thread-on-workspace params identity true))
  ([params on-thread-created open?]
   (dm/assert! (sm/check schema:create-thread-on-workspace params))

   (ptk/reify ::create-thread-on-workspace
     ptk/WatchEvent
     (watch [it state _]
       (let [page-id (:current-page-id state)
             objects (dsh/lookup-page-objects state page-id)
             frame-id (ctst/get-frame-id-by-position objects (:position params))
             params (-> params
                        (update-mentions)
                        (assoc :frame-id frame-id))]
         (->> (rp/cmd! :create-comment-thread params)
              (rx/mapcat #(rp/cmd! :get-comment-thread {:file-id (:file-id %) :id (:id %)}))
              (rx/tap on-thread-created)
              (rx/map
               (fn [data]
                 (-> (created-thread-on-workspace data open?)
                     (with-meta (meta it)))))
              (rx/catch (fn [{:keys [type code] :as cause}]
                          (if (and (= type :restriction)
                                   (= code :max-quote-reached))
                            (rx/throw cause)
                            (rx/throw {:type :comment-error}))))))))))

(defn created-thread-on-viewer
  [{:keys [id comment page-id] :as thread}]
  (ptk/reify ::created-thread-on-viewer
    ptk/UpdateEvent
    (update [_ state]
      (let [position (select-keys thread [:position :frame-id])]
        (-> state
            (update :comment-threads assoc id (dissoc thread :comment))
            (update-in [:viewer :pages page-id :comment-thread-positions] assoc id position)
            (update :comments-local assoc :open id)
            (update :comments-local assoc :options nil)
            (update :comments-local dissoc :draft)
            (update-in [:comments id] assoc (:id comment) comment))))

    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (ev/event
              {::ev/name "create-comment-thread"
               ::ev/origin "viewer"
               :id id
               :content-size (count (:content comment))})))))

(def ^:private
  schema:create-thread-on-viewer
  [:map {:title "created-thread-on-viewer"}
   [:page-id ::sm/uuid]
   [:file-id ::sm/uuid]
   [:frame-id ::sm/uuid]
   [:position ::gpt/point]
   [:content :string]])

(defn create-thread-on-viewer
  [params]
  (dm/assert!
   (sm/check schema:create-thread-on-viewer params))

  (ptk/reify ::create-thread-on-viewer
    ptk/WatchEvent
    (watch [_ state _]
      (let [share-id (-> state :viewer-local :share-id)
            frame-id (:frame-id params)
            params (-> params
                       (update-mentions)
                       (assoc :share-id share-id :frame-id frame-id))]
        (->> (rp/cmd! :create-comment-thread params)
             (rx/mapcat #(rp/cmd! :get-comment-thread {:file-id (:file-id %) :id (:id %) :share-id share-id}))
             (rx/map created-thread-on-viewer)
             (rx/catch (fn [{:keys [type code] :as cause}]
                         (if (and (= type :restriction)
                                  (= code :max-quote-reached))
                           (rx/throw cause)
                           (rx/throw {:type :comment-error})))))))))

(defn update-comment-thread-status
  [thread-id]
  (ptk/reify ::update-comment-thread-status
    ptk/WatchEvent
    (watch [_ state _]
      (let [done #(d/update-in-when % [:comment-threads thread-id] assoc :count-unread-comments 0)
            share-id (-> state :viewer-local :share-id)]
        (->> (rp/cmd! :update-comment-thread-status {:id thread-id :share-id share-id})
             (rx/map (constantly done))
             (rx/catch #(rx/throw {:type :comment-error})))))))

(defn update-comment-thread
  [{:keys [id is-resolved] :as thread}]

  (dm/assert!
   "expected valid comment thread"
   (check-comment-thread! thread))

  (ptk/reify ::update-comment-thread
    IDeref
    (-deref [_] {:is-resolved is-resolved})

    ptk/UpdateEvent
    (update [_ state]
      (d/update-in-when state [:comment-threads id] assoc :is-resolved is-resolved))

    ptk/WatchEvent
    (watch [it state _]
      (let [share-id (-> state :viewer-local :share-id)]
        (rx/concat
         (when is-resolved
           (rx/of (ev/event
                   (-> {::ev/name "resolve-comment-thread" :thread-id id}
                       (merge (meta it))))))
         (->> (rp/cmd! :update-comment-thread {:id id :is-resolved is-resolved :share-id share-id})
              (rx/catch (fn [{:keys [type code] :as cause}]
                          (if (and (= type :restriction)
                                   (= code :max-quote-reached))
                            (rx/throw cause)
                            (rx/throw {:type :comment-error}))))
              (rx/ignore)
              (track-write id)))))))

(defn add-comment
  [thread content]

  (dm/assert!
   "expected valid comment thread"
   (check-comment-thread! thread))

  (dm/assert!
   "expected valid content"
   (string? content))

  (ptk/reify ::create-comment
    ev/Event
    (-data [_]
      {:thread-id (:id thread)
       :file-id (:file-id thread)
       :content-size (count content)})

    ptk/UpdateEvent
    (update [_ state]
      (drop-unsent state (:id thread)))

    ptk/WatchEvent
    (watch [_ state _]
      (let [share-id (-> state :viewer-local :share-id)
            created  (fn [comment state]
                       (update-in state [:comments (:id thread)] assoc (:id comment) comment))

            params
            (-> {:thread-id (:id thread)
                 :content content
                 :share-id share-id}
                (update-mentions))]
        (rx/concat
         (->> (rp/cmd! :create-comment params)
              (rx/map (fn [comment] (partial created comment)))
              (rx/catch (fn [{:keys [type code] :as cause}]
                          (rx/concat
                           (rx/of (restore-unsent (:id thread) content))
                           (if (and (= type :restriction)
                                    (= code :max-quote-reached))
                             (rx/throw cause)
                             (rx/throw {:type :comment-error})))))
              (track-write (:id thread)))
         (rx/of (sync-comment-thread (:file-id thread) (:id thread))))))))

(defn update-comment
  [{:keys [id content thread-id file-id] :as comment}]
  (dm/assert!
   "expected valid comment"
   (check-comment! comment))

  (ptk/reify ::update-comment
    ev/Event
    (-data [_]
      {:thread-id thread-id
       :id id
       :content-size (count content)})

    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (drop-unsent id)
          (d/update-in-when [:comments thread-id id] assoc :content content)))

    ptk/WatchEvent
    (watch [_ state _]
      (let [share-id (-> state :viewer-local :share-id)
            params   {:id id :content content :share-id share-id}
            params   (update-mentions params)]
        (->> (rp/cmd! :update-comment params)
             (rx/map #(retrieve-comment-threads file-id))
             (rx/catch #(rx/concat
                         (rx/of (restore-unsent id content))
                         (rx/throw {:type :comment-error})))
             (track-write thread-id))))))

(defn delete-comment-thread-on-workspace
  ([params]
   (delete-comment-thread-on-workspace params identity))
  ([{:keys [id] :as thread} on-delete]
   (dm/assert! (uuid? id))

   (ptk/reify ::delete-comment-thread-on-workspace
     ptk/UpdateEvent
     (update [_ state]
       (remove-thread state id))

     ptk/WatchEvent
     (watch [it _ _]
       (rx/concat
        (->> (rp/cmd! :delete-comment-thread {:id id})
             (rx/catch #(rx/throw {:type :comment-error}))
             (rx/tap on-delete)
             (rx/ignore)
             (track-write id))
        (rx/of (ev/event
                (merge
                 {::ev/name "delete-comment-thread"
                  ::ev/origin "workspace"
                  :id id}
                 (meta it)))))))))

(defn delete-comment-thread-on-viewer
  [{:keys [id] :as thread}]
  (dm/assert!
   "expected valid comment thread"
   (check-comment-thread! thread))
  (ptk/reify ::delete-comment-thread-on-viewer
    ptk/UpdateEvent
    (update [_ state]
      (let [page-id (:current-page-id state)]
        (-> state
            (update-in [:viewer :pages page-id :comment-thread-positions] dissoc id)
            (remove-thread id))))

    ptk/WatchEvent
    (watch [_ state _]
      (let [share-id (-> state :viewer-local :share-id)]
        (rx/concat
         (->> (rp/cmd! :delete-comment-thread {:id id :share-id share-id})
              (rx/catch #(rx/throw {:type :comment-error}))
              (rx/ignore))
         (rx/of (ev/event
                 {::ev/name "delete-comment-thread"
                  ::ev/origin "viewer"
                  :id id})))))))
(defn delete-comment
  [{:keys [id thread-id] :as comment}]
  (dm/assert!
   "expected valid comment"
   (check-comment! comment))
  (ptk/reify ::delete-comment
    ev/Event
    (-data [_]
      {:thread-id thread-id})

    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (drop-unsent id)
          (d/update-in-when [:comments thread-id] dissoc id)
          (d/update-in-when [:comment-threads thread-id :count-comments] dec)))

    ptk/WatchEvent
    (watch [_ state _]
      (let [share-id (-> state :viewer-local :share-id)]
        (->> (rp/cmd! :delete-comment {:id id :share-id share-id})
             (rx/catch #(rx/throw {:type :comment-error}))
             (rx/ignore)
             (track-write thread-id))))))

(defn- set-page-position
  [state {:keys [id file-id page-id position frame-id]}]
  (let [set-position #(update-in % [:comment-thread-positions id]
                                 assoc :position position :frame-id frame-id)]
    (cond-> (dsh/update-page state file-id page-id set-position)
      ;; A version preview keeps the live file apart and puts it back at the end
      (= file-id (dm/get-in state [:workspace-versions :backup :id]))
      (d/update-in-when [:workspace-versions :backup :data :pages-index page-id] set-position))))

(defn- store-thread
  [state {:keys [id] :as thread}]
  (-> state
      (bump-rev id)
      (update :comment-threads assoc id thread)
      (set-page-position thread)))

(defn- comment-threads-stored
  [threads gone]
  (ptk/reify ::comment-threads-stored
    ptk/UpdateEvent
    (update [_ state]
      (let [state (reduce #(-> (remove-thread %1 %2) (bump-rev %2)) state gone)]
        (reduce store-thread state threads)))))

(defn- comment-threads-fetched
  "Stores the answer of a read. `before` is the state when the read started.
  `known` are the ids it asked for: the ones without an answer are gone. The
  threads that changed here meanwhile are read again."
  [before file-id known threads]
  (ptk/reify ::comment-threads-fetched
    ptk/WatchEvent
    (watch [_ state _]
      (let [fresh?  (partial fresh-read? state (:comments-revs before))
            gone    (remove (into #{} (map :id) threads) known)
            crossed (into [] (remove fresh?) (concat (map :id threads) gone))]
        (rx/concat
         (rx/of (comment-threads-stored (filterv (comp fresh? :id) threads)
                                        (filterv fresh? gone)))
         (->> (rx/from crossed)
              (rx/map #(sync-comment-thread file-id %))))))))

(defn retrieve-comment-threads
  "Reads all the threads of the file. The ones already there stay until the
  answer replaces them, so their bubbles do not blink. A `background` read
  is one the user did not ask for, so its failure is only logged."
  [file-id & {:keys [background]}]
  (ptk/reify ::retrieve-comment-threads
    ptk/UpdateEvent
    (update [_ state]
      (d/update-when state :comment-threads
                     (fn [threads]
                       (into {} (filter #(= file-id (:file-id (val %)))) threads))))

    ptk/WatchEvent
    (watch [_ state stream]
      (let [share-id (-> state :viewer-local :share-id)
            known    (keys (:comment-threads state))]
        (rx/merge
         (->> (rp/cmd! :get-comment-threads {:file-id file-id :share-id share-id})
              (rx/map #(comment-threads-fetched state file-id known %))
              ;; Without the backend the threads are fetched the next time
              (rx/catch (fn [cause]
                          (if (or background (rp/retryable-error? cause))
                            (do
                              (log/warn :hint "unable to fetch the comment threads"
                                        :file-id (str file-id))
                              (rx/empty))
                            (rx/throw cause))))
              (rx/take-until (rx/filter (ptk/type? ::retrieve-comment-threads) stream)))

         (when (:workspace-local state)
           (rx/of (dtm/fetch-members))))))))

(defn- comments-fetched
  [thread-id comments]
  (ptk/reify ::comments-fetched
    ptk/UpdateEvent
    (update [_ state]
      (update state :comments assoc thread-id (d/index-by :id comments)))))

(defn retrieve-comments
  [thread-id]
  (dm/assert! (uuid? thread-id))
  (ptk/reify ::retrieve-comments
    ptk/WatchEvent
    (watch [_ state _]
      (let [share-id (-> state :viewer-local :share-id)]
        (->> (rp/cmd! :get-comments {:thread-id thread-id :share-id share-id})
             (rx/map #(comments-fetched thread-id %))
             (rx/catch #(rx/throw {:type :comment-error})))))))

(defn- open-thread-id
  [state]
  (dm/get-in state [:comments-local :open]))

(defn- comments-synced
  "Stores the comments of a thread, or reads it again when it changed here
  since the read started."
  [before file-id thread-id comments]
  (ptk/reify ::comments-synced
    ptk/WatchEvent
    (watch [_ state _]
      (rx/of (if (fresh-read? state (:comments-revs before) thread-id)
               (comments-fetched thread-id comments)
               (sync-comment-thread file-id thread-id))))))

(defn sync-comment-thread
  "Reads again a thread that another session changed, with its comments when
  it is open. Only the answer to the last read is used. While this session
  writes the thread, it waits for the end of the write."
  [file-id thread-id]
  (ptk/reify ::sync-comment-thread
    IDeref
    (-deref [_] {:thread-id thread-id})

    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:comments-revs thread-id :stale] (pending-write? state thread-id)))

    ptk/WatchEvent
    (watch [_ state stream]
      (if (pending-write? state thread-id)
        (rx/empty)
        (let [share-id (-> state :viewer-local :share-id)]
          (->> (rp/cmd! :get-comment-thread {:file-id file-id :id thread-id :share-id share-id})
               (rx/mapcat
                (fn [thread]
                  (rx/concat
                   (if (and (some? thread) (= thread-id (open-thread-id state)))
                     (->> (rp/cmd! :get-comments {:thread-id thread-id :share-id share-id})
                          (rx/map #(comments-synced state file-id thread-id %)))
                     (rx/empty))
                   (rx/of (comment-threads-fetched state file-id [thread-id]
                                                   (if (some? thread) [thread] []))))))
               ;; The user did not ask for this read, so a failure shows
               ;; nothing. A reconnection reads all the threads again.
               (rx/catch (fn [cause]
                           (log/wrn :hint "unable to sync the comment thread"
                                    :thread-id (dm/str thread-id)
                                    :cause cause)
                           (rx/empty)))
               (rx/take-until (->> stream
                                   (rx/filter (ptk/type? ::sync-comment-thread))
                                   (rx/filter #(= thread-id (:thread-id (deref %))))))))))))

(defn- sync-open-comments
  "Reads again the comments of the open thread, if there is one."
  [file-id]
  (ptk/reify ::sync-open-comments
    ptk/WatchEvent
    (watch [_ state _]
      (if-let [thread-id (open-thread-id state)]
        (->> (rp/cmd! :get-comments {:thread-id thread-id})
             (rx/map #(comments-synced state file-id thread-id %))
             (rx/catch (fn [cause]
                         (log/wrn :hint "unable to sync the open comment thread"
                                  :thread-id (dm/str thread-id)
                                  :cause cause)
                         (rx/empty))))
        (rx/empty)))))

(defn resync-comments
  "Reads again the threads of the file and then the comments of the open one,
  which by then is closed if it was deleted."
  [file-id]
  (ptk/reify ::resync-comments
    ptk/WatchEvent
    (watch [_ _ stream]
      (rx/merge
       (->> stream
            (rx/filter (ptk/type? ::comment-threads-stored))
            (rx/take 1)
            (rx/map (fn [_] (sync-open-comments file-id)))
            (rx/take-until (rx/filter (ptk/type? ::resync-comments) stream)))
       (rx/of (retrieve-comment-threads file-id :background true))))))

(defn handle-comment-change
  "Notes a thread that another session changed. The changes that arrive
  together, as when a board with many threads moves, are read at once by
  `sync-changed-threads`."
  [{:keys [thread-id]}]
  (ptk/reify ::handle-comment-change
    ptk/UpdateEvent
    (update [_ state]
      (update state :comments-changed (fnil conj #{}) thread-id))))

(defn sync-changed-threads
  [file-id]
  (let [changed (volatile! nil)]
    (ptk/reify ::sync-changed-threads
      ptk/UpdateEvent
      (update [_ state]
        (vreset! changed (:comments-changed state))
        (dissoc state :comments-changed))

      ptk/WatchEvent
      (watch [_ _ _]
        (case (count @changed)
          0 (rx/empty)
          1 (rx/of (sync-comment-thread file-id (first @changed)))
          (rx/of (resync-comments file-id)))))))

(defn retrieve-unread-comment-threads
  "A event used mainly in dashboard for retrieve all unread threads of a team."
  [team-id]
  (dm/assert! (uuid? team-id))
  (ptk/reify ::retrieve-unread-comment-threads
    ptk/WatchEvent
    (watch [_ _ _]
      (let [fetched-comments #(assoc %2 :comment-threads (d/index-by :id %1))]
        (->> (rp/cmd! :get-unread-comment-threads {:team-id team-id})
             (rx/map #(partial fetched-comments %))
             (rx/catch #(rx/throw {:type :comment-error})))))))

;; Has to fit in the limit of the backend rpc
;; (backend/src/app/rpc/commands/comments.clj).
(def ^:private mark-all-threads-batch-size 500)

(defn mark-all-threads-batches
  "Splits the thread ids into the batches that the backend accepts on a
  single call."
  [thread-ids]
  (->> thread-ids
       (partition-all mark-all-threads-batch-size)
       (mapv vec)))

(defn mark-all-threads-as-read
  "Mark all threads as read"
  [team-id]
  (ptk/reify ::mark-all-threads-as-read
    ev/Event
    (-data [_] {})
    ptk/WatchEvent
    (watch [_ state _]
      (let [threads       (-> state :comment-threads vals)
            batches       (mark-all-threads-batches (mapv :id threads))
            refresh-event (retrieve-unread-comment-threads team-id)]
        (rx/concat
         (->> (rx/from batches)
              (rx/mapcat (fn [batch]
                           (rp/cmd! :mark-all-threads-as-read {:threads batch})))
              (rx/reduce (fn [_ _] nil) nil)
              (rx/map (fn [_] refresh-event))
              ;; Each batch commits on the server on its own, so a failure in
              ;; a later batch leaves the previous ones already marked as
              ;; read. The unread list is re-read anyway and the error is
              ;; propagated afterwards, so the success toast below stays
              ;; limited to a full success.
              (rx/catch (fn [_]
                          (rx/concat (rx/of refresh-event)
                                     (rx/throw {:type :comment-error})))))
         (rx/of (ntf/show {:level :info
                           :type :toast
                           :content (tr "dashboard.mark-all-as-read.success")
                           :timeout 7000})))))))




;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Local State
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn open-thread
  [{:keys [id] :as thread}]
  (dm/assert!
   "expected valid comment thread"
   (check-comment-thread! thread))
  (ptk/reify ::open-comment-thread
    ev/Event
    (-data [_]
      {:thread-id id})

    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (drop-blank-unsent)
          (update :comments-local assoc :open id)
          (update :comments-local assoc :options nil)
          (update :comments-local dissoc :draft :expanded)))))

(defn close-thread
  []
  (ptk/reify ::close-comment-thread
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (update :comments-local dissoc :open :draft :options :expanded)))))

(defn expand-comment-group
  "Temporarily mark a proximity cluster of threads as expanded so its bubbles
   can be laid out visually without altering their stored positions."
  [thread-ids]
  (ptk/reify ::expand-comment-group
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (update :comments-local assoc :expanded (set thread-ids))
          (update :comments-local dissoc :open :draft :options)))))

(defn collapse-comment-group
  []
  (ptk/reify ::collapse-comment-group
    ptk/UpdateEvent
    (update [_ state]
      (update state :comments-local dissoc :expanded))))

(def ^:private hide-resolved-comments-storage-key
  :app.main.data.comments/hide-resolved-comments?)

(defn- load-hide-resolved-comments?
  []
  (= true (get @storage/user hide-resolved-comments-storage-key)))

(defn- persist-hide-resolved-comments!
  [hide?]
  (swap! storage/user assoc hide-resolved-comments-storage-key hide?))

(defn merge-persisted-filters
  "Merge persisted hide-resolved preference into comments local state."
  [local]
  (let [local (or local {})]
    (if (contains? local :show)
      local
      (assoc local :show (if (load-hide-resolved-comments?)
                           :pending
                           :all)))))

(defn initialize-comments-filters
  "Load persisted comment filter preferences into `:comments-local`."
  []
  (ptk/reify ::initialize-comments-filters
    ptk/UpdateEvent
    (update [_ state]
      (update state :comments-local merge-persisted-filters))))

(defn update-filters
  [{:keys [mode show list] :as params}]
  (ptk/reify ::update-filters
    ptk/UpdateEvent
    (update [_ state]
      (update state :comments-local
              (fn [local]
                (cond-> local
                  (some? mode)
                  (assoc :mode mode)

                  (some? show)
                  (assoc :show show)

                  (some? list)
                  (assoc :list list)))))

    ptk/EffectEvent
    (effect [_ _ _]
      (when (some? show)
        (persist-hide-resolved-comments! (= :pending show))))))

(defn update-options
  [params]
  (ptk/reify ::update-options
    ptk/UpdateEvent
    (update [_ state]
      (update state :comments-local merge params))))

(def ^:private
  schema:create-draft
  [:map {:title "create-draft"}
   [:page-id ::sm/uuid]
   [:file-id ::sm/uuid]
   [:position ::gpt/point]])

(defn create-draft
  [params]
  (dm/assert!
   (sm/check schema:create-draft params))
  (ptk/reify ::create-draft
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (update :comments-local assoc :draft params)))))

(defn update-draft-thread
  [data]
  (ptk/reify ::update-draft-thread
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (d/update-in-when [:comments-local :draft] merge data)))))

(defn toggle-comment-options
  [comment-id]
  (ptk/reify ::toggle-comment-options
    ptk/UpdateEvent
    (update [_ state]
      (update-in state [:comments-local :options] #(if (=  comment-id %) nil comment-id)))))

(defn hide-comment-options
  []
  (ptk/reify ::hide-comment-options
    ptk/UpdateEvent
    (update [_ state]
      (update-in state [:comments-local :options] (constantly nil)))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Helpers
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn get-owner
  [thread-or-comment]
  {:id (:owner-id thread-or-comment)
   :fullname (:owner-fullname thread-or-comment)
   :email (:owner-email thread-or-comment)
   :photo-id (:owner-photo-id thread-or-comment)})

(defn group-threads-by-page
  [threads]
  (letfn [(group-by-page [result thread]
            (let [current (first result)]
              (if (= (:page-id current) (:page-id thread))
                (cons (update current :items conj thread)
                      (rest result))
                (cons {:page-id (:page-id thread)
                       :page-name (:page-name thread)
                       :items [thread]}
                      result))))]
    (reverse
     (reduce group-by-page nil threads))))


(defn group-threads-by-file-and-page
  [threads]
  (letfn [(group-by-file-and-page [result thread]
            (let [current (first result)]
              (if (and (= (:page-id current) (:page-id thread))
                       (= (:file-id current) (:file-id thread)))
                (cons (update current :items conj thread)
                      (rest result))
                (cons {:page-id (:page-id thread)
                       :page-name (:page-name thread)
                       :file-id (:file-id thread)
                       :file-name (:file-name thread)
                       :items [thread]}
                      result))))]
    (reverse
     (reduce group-by-file-and-page nil threads))))

(defn apply-filters
  [cstate profile threads]
  (let [{:keys [show mode]} cstate]
    (cond->> threads
      (= :pending show)
      (filter (comp not :is-resolved))

      (= :yours mode)
      (filter #(contains? (:participants %) (:id profile)))

      (= :mentions mode)
      (filter #(contains? (set (:mentions %)) (:id profile))))))

(defn update-comment-thread-frame
  ([thread]
   (update-comment-thread-frame thread uuid/zero))

  ([thread frame-id]
   (dm/assert!
    "expected valid comment thread"
    (check-comment-thread! thread))

   (ptk/reify ::update-comment-thread-frame
     ptk/UpdateEvent
     (update [_ state]
       (let [thread-id (:id thread)]
         (assoc-in state [:comment-threads thread-id :frame-id] frame-id)))

     ptk/WatchEvent
     (watch [_ _ _]
       (let [thread-id (:id thread)]
         (->> (rp/cmd! :update-comment-thread-frame {:id thread-id  :frame-id frame-id})
              (rx/catch #(rx/throw {:type :comment-error :code :update-comment-thread-frame}))
              (rx/ignore)
              (track-write thread-id)))))))

(defn detach-comment-thread
  "Detach comment threads that are inside a frame when that frame is deleted"
  [ids]
  (assert (sm/check-coll-of-uuid ids))

  (ptk/reify ::detach-comment-thread
    ptk/WatchEvent
    (watch [_ state _]
      (let [objects (dsh/lookup-page-objects state)
            is-frame? (fn [id] (= :frame (get-in objects [id :type])))
            frame-ids? (into #{} (filter is-frame?) ids)]

        (->> state
             :comment-threads
             (vals)
             (filter (fn [comment] (some #(= % (:frame-id comment)) frame-ids?)))
             (map update-comment-thread-frame)
             (rx/from))))))

(defn fetch-profiles
  "Fetch or refresh all profile data for comments of the current file"
  []
  (ptk/reify ::fetch-profiles
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id (:current-file-id state)
            share-id (or (-> state :viewer-local :share-id)
                         (:current-share-id state))]
        (->> (rp/cmd! :get-profiles-for-file-comments {:file-id file-id :share-id share-id})
             (rx/map (fn [profiles]
                       #(update % :profiles merge (d/index-by :id profiles)))))))))

