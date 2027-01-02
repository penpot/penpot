;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.purge-file-scheduler
  "Run every three hours without parameters to discover files whose own
  restore deadline has passed. `app.features.purge/schedule-expired-objects`
  streams their IDs at one cutoff and submits `:purge-file` with each file as
  both target and deletion source. A file without its own mark can still reach
  that worker via a project purge; this scan does not walk projects.

  Return the number of new jobs admitted, not the number of files deleted.
  An active purge keeps its original source. The worker locks the current
  path and rechecks eligibility before deleting anything."
  (:require
   [app.common.schema :as sm]
   [app.features.purge :as purge]
   [app.jobs :as jobs]
   [integrant.core :as ig]))

(defmethod ig/init-key ::job-def
  [_ cfg]
  (let [schema [:map {:closed true}]]
    {::jobs/name :purge-file-scheduler
     ::jobs/schema schema
     ::jobs/decoder (sm/decoder schema sm/json-transformer)
     ::jobs/validator (sm/validator schema)
     ::jobs/result-schema [:map [:admitted ::sm/int]]
     ;; The scheduler attempt must still be current when the scan commits,
     ;; even if every file job it submitted would be safe to replay.
     ::jobs/handler (fn [{job-id :id} _]
                      (purge/schedule-expired-objects cfg job-id :file))}))
