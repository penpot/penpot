;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.worker
  "Conventions shared by job runners.

   A handler failure can be retried with exponential backoff only when the
   job permits replay and has budget left. Binfile handlers can suspend
   before publishing anything if the owner lock is busy, without consuming that
   budget. A handler can mark a permanent failure with `::non-retryable`
   in ex-data. Submission and invocation live in `app.jobs`."
  (:require
   [app.common.data :as d]))

(defn queue-key
  "The Redis list used for ephemeral job requests:
  `penpot.worker.queue:<tenant>:<queue>`.

  The tenant prefix separates instances sharing one Redis. Durable jobs
  never use this key."
  [tenant queue]
  (str "penpot.worker.queue:" tenant ":" (d/name queue)))

(defn owner-busy-retry?
  "True when a binfile handler reports owner contention before publication."
  [{:keys [name]} {:keys [type strategy code]}]
  (and (= ::retry type)
       (= ::noop strategy)
       (= :job-owner-busy code)
       (contains? #{"import-binfile" "export-binfile"} name)))
