;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.purge-team-font-scheduler
  "Run every three hours without parameters to find font variants due for
  deletion independently of team visibility and profile defaults.

  Submit `:purge-team-font` with the team ID, variant ID and the variant as
  deletion source. `app.features.purge/schedule-candidates` counts new jobs
  and leaves an active team-driven purge unchanged. The scan takes no
  ownership locks; the worker repeats the relevant checks before deleting the
  variant."
  (:require
   [app.common.schema :as sm]
   [app.features.purge :as purge]
   [app.jobs :as jobs]
   [integrant.core :as ig]))

(def ^:private sql:get-fonts
  "Only the variant deadline matters. The worker locks and rechecks its team."
  "SELECT id, team_id FROM team_font_variant WHERE deleted_at <= ? ORDER BY id")

(defn- submit-font
  "Record the observed team as the expected path, not as the deletion
  source. The variant's deadline cannot authorize deleting its siblings
  or following the variant into a different team."
  [cfg {:keys [id team-id]}]
  (purge/submit-job cfg :team-font-variant id
                    {:team-id team-id :font-variant-id id
                     :deletion-source {:type :font-variant :id id}}))

(defmethod ig/init-key ::job-def
  [_ cfg]
  (let [schema [:map {:closed true}]]
    {::jobs/name :purge-team-font-scheduler
     ::jobs/schema schema
     ::jobs/decoder (sm/decoder schema sm/json-transformer)
     ::jobs/validator (sm/validator schema)
     ::jobs/result-schema [:map [:admitted ::sm/int]]
     ::jobs/handler (fn [{job-id :id} _]
                      (purge/schedule-candidates cfg job-id #(vector sql:get-fonts %) submit-font))}))
