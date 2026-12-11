;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.dashboard.drag
  "Local drag token for the dashboard.

  A file drop is accepted only when its drag started in this dashboard.
  The source card writes the token in the DataTransfer and keeps the same
  token in `active-token`; the drop targets compare them. A drop from
  another window, or a synthetic one, has no matching token and does
  nothing."
  (:require
   [app.common.uuid :as uuid]
   [app.util.dom.dnd :as dnd]))

(def ^:private token-type "x-penpot-dashboard-drag")

(defonce ^:private active-token (atom nil))

(defn begin-drag
  "Start a local drag and return its token."
  []
  (let [token (str (uuid/next))]
    (reset! active-token token)
    token))

(defn write-token
  "Write the drag token in the event's DataTransfer as opaque text."
  [event token]
  (dnd/set-data! event token-type token))

(defn read-token
  "Read the drag token from the event's DataTransfer as opaque text."
  [event]
  (some-> (.-dataTransfer event)
          (.getData token-type)))

(defn end-drag
  "Clear the token of the local drag, if any."
  []
  (reset! active-token nil))

(defn active-drag?
  "True when `token` belongs to the drag active in this dashboard."
  [token]
  (and (some? token)
       (= token @active-token)))
