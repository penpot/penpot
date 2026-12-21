;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.purge-team-font-variant-scheduler
  (:require
   [app.common.schema :as sm]
   [app.jobs :as jobs]
   [app.tasks.purge-queue :as queue]
   [integrant.core :as ig]))

(def ^:private sql:get-fonts
  "SELECT f.id, f.team_id
     FROM team_font_variant AS f
     JOIN team AS t ON t.id = f.team_id
    WHERE f.deleted_at <= ?
      AND (t.deleted_at IS NULL OR t.deleted_at > ? OR NOT (
        EXISTS (SELECT 1 FROM profile AS p WHERE p.default_team_id = t.id)
        OR EXISTS (SELECT 1 FROM profile AS p JOIN project AS j ON j.id = p.default_project_id
                    WHERE j.team_id = t.id)
        OR EXISTS (SELECT 1 FROM team_profile_rel AS r JOIN profile AS p ON p.id = r.profile_id
                    WHERE r.team_id = t.id AND r.is_owner AND p.deleted_at IS NOT NULL)
      ))
      AND NOT EXISTS (
        SELECT 1 FROM team_profile_rel AS owner
        JOIN profile AS p ON p.id = owner.profile_id
        WHERE owner.team_id = t.id AND owner.is_owner AND p.deleted_at IS NOT NULL
          AND NOT EXISTS (SELECT 1 FROM team_profile_rel AS member
                          WHERE member.team_id = owner.team_id AND member.profile_id <> owner.profile_id)
      )
    ORDER BY f.id")

(defn- submit-font
  [cfg {:keys [id team-id]}]
  (queue/submit-hierarchy cfg :team-font-variant id
                          {:team-id team-id :font-variant-id id
                           :reason {:version 1 :root {:type :font-variant :id id}}}))

(defmethod ig/init-key ::job-def
  [_ cfg]
  (let [schema [:map {:closed true}]]
    {::jobs/name :purge-team-font-variant-scheduler
     ::jobs/schema schema
     ::jobs/decoder (sm/decoder schema sm/json-transformer)
     ::jobs/validator (sm/validator schema)
     ::jobs/result-schema [:map [:admitted ::sm/int]]
     ::jobs/handler (fn [{job-id :id} _]
                      (queue/schedule-roots-with cfg job-id #(vector sql:get-fonts % %) submit-font))}))
