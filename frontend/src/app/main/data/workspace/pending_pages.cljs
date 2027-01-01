;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.pending-pages
  "State of the pages that are still being downloaded after the workspace
  has been opened with only the page the user is looking at.

  While any page is pending the file data is incomplete, so local edits
  are refused and remote changes are queued until every page arrived."
  (:require
   [app.common.uuid :as uuid]
   [potok.v2.core :as ptk]))

(defn initial-page-id
  "The page to load first: the requested one when the file has it,
  otherwise the first page of the file. Route params carry the requested
  id as a string."
  [data requested-id]
  (let [requested-id (cond-> requested-id
                       (string? requested-id) uuid/parse*)]
    (if (contains? (:pages-index data) requested-id)
      requested-id
      (first (:pages data)))))

(defn loading?
  "True while the file `file-id` still has pages pending."
  [state file-id]
  (let [{pending-file-id :file-id ids :ids} (:workspace-pending-pages state)]
    (and (= pending-file-id file-id)
         (boolean (seq ids)))))

(defn pending-page?
  [state file-id page-id]
  (and (loading? state file-id)
       (contains? (get-in state [:workspace-pending-pages :ids]) page-id)))

(declare finish)

(defn start
  "Marks `page-ids` as pending and opens the workspace in read-only mode.
  Without any, drops what a previous load of the file left pending."
  [state file-id page-ids]
  (cond
    (seq page-ids)
    (-> state
        (assoc :workspace-pending-pages {:file-id file-id
                                         :ids (set page-ids)
                                         :changes []})
        (assoc-in [:workspace-global :read-only?] true))

    (contains? state :workspace-pending-pages)
    (finish state)

    :else
    state))

(defn queue-change
  "Keeps a remote change message to be applied once every page is loaded."
  [file-id msg]
  (ptk/reify ::queue-change
    ptk/UpdateEvent
    (update [_ state]
      (cond-> state
        (loading? state file-id)
        (update-in [:workspace-pending-pages :changes] conj msg)))))

(defn page-loaded
  [file-id page-id page]
  (ptk/reify ::page-loaded
    IDeref
    (-deref [_] page-id)

    ptk/UpdateEvent
    (update [_ state]
      (if (pending-page? state file-id page-id)
        (-> state
            (assoc-in [:files file-id :data :pages-index page-id] page)
            (update-in [:workspace-pending-pages :ids] disj page-id))
        state))))

(defn finish
  "Leaves the loading state. Read-only mode is kept if a version preview
  asked for it; after a lost canvas it is lifted when the canvas is back."
  [state]
  (let [state (dissoc state :workspace-pending-pages)]
    (cond
      (get-in state [:render-state :lost])
      (assoc-in state [:render-state :pre-context-lost-read-only?] false)

      (get-in state [:workspace-global :preview-id])
      state

      :else
      (update state :workspace-global dissoc :read-only?))))
