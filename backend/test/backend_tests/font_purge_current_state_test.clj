;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at https://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.font-purge-current-state-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.jobs :as jobs]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(t/deftest expired-font-of-future-deleted-team-is-scheduled
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 1 {:profile-id (:id profile)})
        font    (th/db-insert! :team-font-variant
                               {:id (uuid/next) :team-id (:id team) :font-id (uuid/next)
                                :font-family "Fixture" :font-weight 400 :font-style "normal"})]
    (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id (:id team)})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id (:id font)})
    (th/run-task! :purge-team-font-variant-scheduler {})
    (let [job        (first (th/db-query :job {:name "purge-team-font-variant" :status "new"}))
          definition (jobs/get-job-def (jobs/get-defs th/*system*) :purge-team-font-variant)]
      (t/is (some? job))
      (when job
        (t/is (= (:id font) (:font-variant-id (jobs/decode-params definition (:params job)))))))))
