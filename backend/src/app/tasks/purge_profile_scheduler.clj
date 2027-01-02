;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.purge-profile-scheduler
  "Run every three hours without parameters to find profiles whose deletion
  deadline has passed, including accounts marked by `:expire-demo-profile`.
  `app.features.purge/schedule-expired-objects` streams the IDs at one cutoff
  and submits each profile as both target and source of a `:purge-profile`
  job.

  Return the number admitted. An active job keeps its place while it waits
  for teams. If a previous job finished without deleting the profile, a
  later pass can submit it again. The worker checks current ownership and
  defaults; this scan never infers eligibility from a previous outcome."
  (:require
   [app.common.schema :as sm]
   [app.features.purge :as purge]
   [app.jobs :as jobs]
   [integrant.core :as ig]))

(defmethod ig/init-key ::job-def
  [_ cfg]
  (let [schema [:map {:closed true}]]
    {::jobs/name :purge-profile-scheduler
     ::jobs/schema schema
     ::jobs/decoder (sm/decoder schema sm/json-transformer)
     ::jobs/validator (sm/validator schema)
     ::jobs/result-schema [:map [:admitted ::sm/int]]
     ;; The profile is a purge target, not the owner of the submitted job.
     ::jobs/handler (fn [{job-id :id} _]
                      (purge/schedule-expired-objects cfg job-id :profile))}))
