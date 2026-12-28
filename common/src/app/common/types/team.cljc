;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.types.team
  (:require
   [app.common.i18n :refer [tr]]
   [app.common.schema :as sm]))

(def valid-roles
  #{:owner :admin :editor :viewer})

(def permissions-for-role
  {:viewer {:can-edit false :is-admin false :is-owner false}
   :editor {:can-edit true :is-admin false :is-owner false}
   :admin  {:can-edit true :is-admin true :is-owner false}
   :owner  {:can-edit true :is-admin true :is-owner true}})

(def schema:role
  [::sm/one-of {:title "TeamRole"} valid-roles])

(def read-only-owner-flags
  "Membership flags of a read-only owner: the profile keeps the team (nobody
  else owns it) but works in it as a viewer. No role produces this
  combination; it marks the team membership of an organization Viewer in
  their Personal Projects team."
  {:is-owner true :is-admin false :can-edit false})

(defn read-only-owner?
  "True when the membership flags are exactly those of a read-only owner.
  Missing or nil flags never match, so partial maps and NULL columns keep
  their former meaning."
  [{:keys [is-owner is-admin can-edit]}]
  (and (true? is-owner) (false? is-admin) (false? can-edit)))

(defn derive-role-flags
  "Effective `{:is-owner :is-admin :can-edit}` of a profile from its
  membership rows (team, project or file relations). A flag holds when any
  row grants it; an owner is also an admin and an editor, and an admin is
  also an editor.

  A read-only owner row decides alone: the project and file rows that
  Penpot gives the creator of a project or file must not bring edition
  back to a Viewer's Personal Projects."
  [rows]
  (if (some read-only-owner? rows)
    read-only-owner-flags
    (let [is-owner (boolean (some :is-owner rows))
          is-admin (boolean (some :is-admin rows))
          can-edit (boolean (some :can-edit rows))]
      {:is-owner is-owner
       :is-admin (or is-owner is-admin)
       :can-edit (or is-owner is-admin can-edit)})))

(def schema:team-name
  [:and
   [::sm/text {:max 250}]
   [:fn {:error/fn #(tr "errors.team-name-invalid-chars")}
    (fn [s] (not (re-find #"[.:/]" s)))]])

;; FIXME: specify more fields
(def schema:team
  [:map {:title "Team"}
   [:id ::sm/uuid]
   [:name :string]])


