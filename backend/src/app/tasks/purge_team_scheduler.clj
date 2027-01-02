;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.purge-team-scheduler
  "Run every three hours without parameters to find teams whose own deletion
  deadline has passed. `app.features.purge/schedule-expired-objects` streams
  their IDs at one cutoff and submits `:purge-team` with a team source. Teams
  eligible only through an expired owner profile reach the same worker through
  `:purge-profile` instead.

  Count newly admitted jobs, leaving any active purge and its source
  unchanged. The team worker checks the current deadline and profile
  references under lock before scheduling project and font cleanup."
  (:require
   [app.common.schema :as sm]
   [app.features.purge :as purge]
   [app.jobs :as jobs]
   [integrant.core :as ig]))

(defmethod ig/init-key ::job-def
  [_ cfg]
  (let [schema [:map {:closed true}]]
    {::jobs/name :purge-team-scheduler
     ::jobs/schema schema
     ::jobs/decoder (sm/decoder schema sm/json-transformer)
     ::jobs/validator (sm/validator schema)
     ::jobs/result-schema [:map [:admitted ::sm/int]]
     ;; Only a team source can bypass a marked owner's block on a shared team.
     ::jobs/handler (fn [{job-id :id} _]
                      (purge/schedule-expired-objects cfg job-id :team))}))
