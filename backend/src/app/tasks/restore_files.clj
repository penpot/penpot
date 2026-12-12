;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.restore-files
  (:require
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.rpc.commands.files :as files]
   [app.tasks.delete-object :as delete-object]
   [app.worker :as-alias wrk]
   [integrant.core :as ig]))

(def ^:private schema:params
  [:map {:closed true}
   [:profile-id ::sm/uuid]
   [:team-id ::sm/uuid]
   [:selection
    [:vector
     [:map {:closed true}
      [:id ::sm/uuid]
      [:project-id ::sm/uuid]
      [:file-deleted-at {:optional true} [:maybe ::ct/inst]]
      [:project-deleted-at {:optional true} [:maybe ::ct/inst]]
      [:file-generation {:optional true} [:maybe ::sm/uuid]]
      [:project-generation {:optional true} [:maybe ::sm/uuid]]
      [:file-marker-id [:maybe ::sm/uuid]]
      [:project-marker-id [:maybe ::sm/uuid]]]]]])

(def ^:private schema:result [::sm/set ::sm/uuid])

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name :restore-deleted-team-files
   ::jobs/schema schema:params
   ::jobs/decoder (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator (sm/validator schema:params)
   ::jobs/result-schema schema:result
   ::jobs/handler
   (fn [{job-id :id} params]
     (try
       (db/tx-run! cfg
                   (fn [cfg]
                     (db/exec-one! cfg ["SET LOCAL lock_timeout = '3s'"])
                     (let [result (files/apply-restore-order cfg job-id params)]
                       (jobs/complete-with-write cfg job-id result))))
       (catch clojure.lang.ExceptionInfo cause
         (let [{:keys [code] :as data} (ex-data cause)]
           (if (= :restore-deadline-expired code)
             (throw (ex-info (ex-message cause) (assoc data ::wrk/non-retryable true) cause))
             (throw cause))))))})

(def ^:private schema:propagation-params
  [:map {:closed true}
   [:generation ::sm/uuid]])

(def ^:private sql:get-pending-files
  "SELECT object_id
     FROM object_deletion_order
    WHERE generation = ? AND object_type = 'file' AND propagated_at IS NULL")

(defn- propagate-file-deletions
  "Stream only the orders recorded by the restore. Each file has its own
   write transaction, so a retry skips any file that already propagated."
  [cfg generation]
  (db/tx-run! (assoc cfg ::db/read-only true)
              (fn [{:keys [::db/conn]}]
                (run! (fn [{:keys [object-id]}]
                        (jobs/heartbeat cfg)
                        (db/tx-run! cfg delete-object/execute-delete-object
                                    {:object :file :id object-id :generation generation}))
                      (db/plan conn [sql:get-pending-files generation] {:fetch-size 128})))))

(defmethod ig/init-key ::propagation-job-def
  [_ cfg]
  {::jobs/name :propagate-restore-file-deletions
   ::jobs/schema schema:propagation-params
   ::jobs/decoder (sm/decoder schema:propagation-params sm/json-transformer)
   ::jobs/validator (sm/validator schema:propagation-params)
   ::jobs/handler
   (fn [_ {:keys [generation]}]
     (propagate-file-deletions cfg generation))})
