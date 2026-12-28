;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.nitrate.organization-helper
  "Shared Nitrate organization query helpers."
  (:require
   [app.db :as db]
   [app.nitrate :as nitrate]))

;; The org role chosen for a person invited to an organization: the one
;; of their organization invitation or, without one, the last one the
;; organization owner chose on their pending team invitations.
(def ^:private sql:chosen-organization-role
  "SELECT CASE WHEN c.team_id IS NULL THEN c.role ELSE c.org_role END AS org_role
     FROM team_invitation AS c
    WHERE c.email_to = %s
      AND c.valid_until >= now()
      AND (c.org_id = ? OR c.team_id = ANY(?))
      AND (c.team_id IS NULL OR c.org_role IS NOT NULL)
    ORDER BY (c.team_id IS NULL) DESC, c.updated_at DESC
    LIMIT 1")

;; Without a chosen org role, the person joins with the one their pending
;; team invitations imply: Viewer when all of them are viewer invitations,
;; Editor when any is an editor or admin one, as an org Editor can be a
;; viewer in some teams. Null without pending team invitations.
(def ^:private sql:implied-organization-role
  "SELECT CASE bool_and(i.role = 'viewer')
            WHEN true THEN 'viewer'
            WHEN false THEN 'editor'
          END AS org_role
     FROM team_invitation AS i
    WHERE i.email_to = %s
      AND i.valid_until >= now()
      AND i.team_id = ANY(?)")

(def ^:private sql:get-organization-invitations
  (str "SELECT DISTINCT ON (email_to)
               ti.id,
               ti.org_id AS organization_id,
               ti.email_to AS email,
               ti.created_at AS sent_at,
               p.fullname AS name,
               p.id AS profile_id,
               p.photo_id,
               COALESCE(chosen.org_role, implied.org_role) AS org_role
          FROM team_invitation AS ti
     LEFT JOIN profile AS p
            ON p.email = ti.email_to
           AND p.deleted_at IS NULL
     LEFT JOIN LATERAL ("
       (format sql:chosen-organization-role "ti.email_to")
       ") AS chosen ON true
     LEFT JOIN LATERAL ("
       (format sql:implied-organization-role "ti.email_to")
       ") AS implied ON true
         WHERE ti.valid_until >= now()
           AND (ti.org_id = ? OR ti.team_id = ANY(?))
         ORDER BY ti.email_to, ti.valid_until DESC, ti.created_at DESC;"))

(def ^:private sql:get-chosen-organization-role
  (format sql:chosen-organization-role "lower(?)"))

(def ^:private sql:get-chosen-organization-roles
  (str "SELECT e.email, chosen.org_role
          FROM unnest(?::text[]) AS e(email)
          JOIN LATERAL ("
       (format sql:chosen-organization-role "e.email")
       ") AS chosen ON true"))

(def ^:private sql:get-pending-organization-role
  (str "SELECT COALESCE(("
       (format sql:chosen-organization-role "lower(?)")
       "), ("
       (format sql:implied-organization-role "lower(?)")
       ")) AS org_role"))

(def ^:private sql:get-team-invitation-emails
  "SELECT DISTINCT ON (email_to)
          ti.email_to AS email
     FROM team_invitation AS ti
    WHERE ti.team_id = ?
      AND ti.valid_until >= now()
    ORDER BY ti.email_to, ti.valid_until DESC, ti.created_at DESC;")

(defn get-organization-team-ids
  "Return team ids for an organization.

  Accepts either `cfg` and `organization-id` (fetches the organization summary from
  Nitrate) or an already-resolved organization summary map."
  ([cfg organization-id]
   (get-organization-team-ids (nitrate/call cfg :get-organization-summary {:organization-id organization-id})))
  ([organization-summary]
   (->> (:teams organization-summary)
        (map :id)
        (filter uuid?)
        (vec))))

(defn get-organization-invitations
  "Fetch valid organization-level and team-level invitations for an
  organization, one per email, each with the `:org-role` the person would
  join the organization with."
  [conn organization-id team-ids]
  (let [ids-array (db/create-array conn "uuid" team-ids)]
    (->> (db/exec! conn [sql:get-organization-invitations
                         organization-id ids-array
                         ids-array
                         organization-id ids-array])
         (mapv #(update % :org-role keyword)))))

(defn get-chosen-organization-role
  "The org role chosen for `email` in its pending invitations to the
  organization or to its `team-ids`, as a keyword, or nil when nobody
  chose one: see `sql:chosen-organization-role`."
  [conn organization-id team-ids email]
  (let [ids-array (db/create-array conn "uuid" team-ids)]
    (some-> (db/exec-one! conn [sql:get-chosen-organization-role email organization-id ids-array])
            :org-role
            keyword)))

(defn get-chosen-organization-roles
  "Like `get-chosen-organization-role`, for several `emails` at once,
  written as stored (lowercase): a map of email to org role, without the
  emails nobody chose one for."
  [conn organization-id team-ids emails]
  (let [emails-array (db/create-array conn "text" emails)
        ids-array    (db/create-array conn "uuid" team-ids)]
    (into {}
          (map (juxt :email (comp keyword :org-role)))
          (db/exec! conn [sql:get-chosen-organization-roles
                          emails-array organization-id ids-array]))))

(defn get-pending-organization-role
  "The org role `email` joins the organization with, as a keyword, after
  its pending invitations to the organization or to its `team-ids`: the
  chosen one or, without one, the one its team invitations imply.
  Nil without pending invitations. The same org role that
  `get-organization-invitations` shows."
  [conn organization-id team-ids email]
  (let [ids-array (db/create-array conn "uuid" team-ids)]
    (some-> (db/exec-one! conn [sql:get-pending-organization-role
                                email organization-id ids-array
                                email ids-array])
            :org-role
            keyword)))

(defn get-team-invitation-emails
  "Return distinct valid team invitation recipient emails."
  [conn team-id]
  (db/exec! conn [sql:get-team-invitation-emails team-id]))
