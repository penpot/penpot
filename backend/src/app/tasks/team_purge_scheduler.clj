;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.team-purge-scheduler
  (:require
   [app.common.schema :as sm]
   [app.jobs :as jobs]
   [app.tasks.purge-queue :as queue]
   [integrant.core :as ig]))

(defmethod ig/init-key ::job-def
  [_ cfg]
  (let [schema [:map {:closed true}]]
    {::jobs/name :team-purge-scheduler
     ::jobs/schema schema
     ::jobs/decoder (sm/decoder schema sm/json-transformer)
     ::jobs/validator (sm/validator schema)
     ::jobs/result-schema [:map [:admitted ::sm/int]]
     ::jobs/handler (fn [_ _]
                      (queue/run-discovery cfg :team
                                           #(queue/admit-hierarchy-with-collector %1 :team false %2)))}))
