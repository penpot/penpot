;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.purge-project-scheduler
  "Run every three hours without parameters to find projects whose own
  deletion deadline has passed. `app.features.purge/schedule-expired-objects`
  streams IDs at one cutoff and submits `:purge-project` with the project as
  its own deletion source. The scan neither marks files nor waits for them to
  expire.

  An active project job, including one submitted by `:purge-team`, keeps
  its source. Return the number of newly admitted jobs. The worker checks
  the project under lock and arranges file purges if it is still eligible."
  (:require
   [app.common.schema :as sm]
   [app.features.purge :as purge]
   [app.jobs :as jobs]
   [integrant.core :as ig]))

(defmethod ig/init-key ::job-def
  [_ cfg]
  (let [schema [:map {:closed true}]]
    {::jobs/name :purge-project-scheduler
     ::jobs/schema schema
     ::jobs/decoder (sm/decoder schema sm/json-transformer)
     ::jobs/validator (sm/validator schema)
     ::jobs/result-schema [:map [:admitted ::sm/int]]
     ;; A direct project source follows the project, not its team at scan time.
     ::jobs/handler (fn [{job-id :id} _]
                      (purge/schedule-expired-objects cfg job-id :project))}))
