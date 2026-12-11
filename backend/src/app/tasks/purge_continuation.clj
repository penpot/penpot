;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.purge-continuation
  (:require
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.config :as cf]
   [app.db :as db]
   [app.features.library-purge :as libraries]
   [app.features.profile-purge :as profile-purge]
   [app.jobs :as jobs]
   [app.tasks.purge-queue :as queue]
   [integrant.core :as ig]))

(defn- get-job-name
  [object]
  (case object
    :project :purge-project
    :team :purge-team
    :profile :purge-profile))

(defn- get-object-id
  [object params]
  (case object
    :project (:project-id params)
    :team (:team-id params)
    :profile (:profile-id params)))

(defn register
  "Record a waiting parent in its business transaction. The whole payload is
   the identity, so different reasons never suppress one another. The parent
   must call forget on every non-waiting exit, including a stale payload.
   Acquire the purge admission lock before touching this row when both are
   needed in the same transaction."
  [{:keys [::db/conn] :as cfg} object params]
  (let [job-def (jobs/get-job-def (jobs/get-defs cfg) (get-job-name object))
        params  (jobs/validate-params job-def params)
        id      (get-object-id object params)]
    (db/exec-one! conn ["INSERT INTO purge_continuation (tenant, object_type, object_id, params, next_attempt_at)
                         VALUES (?, ?, ?, ?, clock_timestamp() + interval '30 seconds')
                         ON CONFLICT (tenant, object_type, object_id, params) DO UPDATE
                           SET next_attempt_at = EXCLUDED.next_attempt_at"
                        (cf/get :tenant) (name object) id (db/json params)])))

(defn forget
  "Retire this exact parent payload in the same transaction as its result."
  [{:keys [::db/conn]} object params]
  (db/exec-one! conn ["DELETE FROM purge_continuation
                        WHERE tenant = ? AND object_type = ? AND object_id = ? AND params = ?"
                      (cf/get :tenant) (name object) (get-object-id object params) (db/json params)]))

(defn- enabled?
  [object]
  (case object
    :project (libraries/project-jobs-enabled?)
    :team (libraries/team-jobs-enabled?)
    :profile (profile-purge/jobs-enabled?)))

(defn- get-decoded-params
  [job-def raw-params]
  (try
    (jobs/decode-params job-def raw-params)
    (catch Exception _ nil)))

(defn run-pass
  "Admit a bounded, fair page without consuming requests. Each request stays
   durable until the corresponding parent clears it, including after an abort.
   Capacity and row locks are transaction-scoped."
  [cfg]
  (db/tx-run! cfg
              (fn [{:keys [::db/conn] :as cfg}]
                (db/exec-one! conn ["SET LOCAL lock_timeout = '3s'"])
                (db/exec-one! conn ["SET LOCAL statement_timeout = '30s'"])
                (let [tenant (cf/get :tenant)
                      due    (:due (db/exec-one! conn ["SELECT EXISTS (
                                                          SELECT 1 FROM purge_continuation
                                                           WHERE tenant = ? AND next_attempt_at <= clock_timestamp()
                                                        ) AS due" tenant]))]
                  (when due
                    (db/exec-one! conn ["INSERT INTO purge_discovery_cursor (object_type, waiting_at, heartbeat_at)
                                         VALUES ('continuation', clock_timestamp(), clock_timestamp())
                                         ON CONFLICT (object_type) DO UPDATE
                                           SET waiting_at = COALESCE(purge_discovery_cursor.waiting_at, clock_timestamp()),
                                               heartbeat_at = clock_timestamp()"]))
                  (when-not due
                    (db/exec-one! conn ["UPDATE purge_discovery_cursor SET waiting_at = NULL, heartbeat_at = NULL
                                          WHERE object_type = 'continuation'"]))
                  (let [free   (when due (queue/get-free-slots conn tenant))
                        oldest (when (some? free)
                                 (:object-type (db/exec-one! conn ["SELECT object_type FROM purge_discovery_cursor
                                                                     WHERE waiting_at IS NOT NULL
                                                                       AND heartbeat_at > clock_timestamp() - interval '5 minutes'
                                                                     ORDER BY waiting_at, object_type LIMIT 1"])))]
                    (if-not (and (pos? (or free 0)) (= oldest "continuation"))
                      {:admitted 0}
                      (let [page (db/exec! conn ["SELECT object_type, object_id, params
                                                FROM purge_continuation
                                               WHERE tenant = ? AND next_attempt_at <= clock_timestamp()
                                               ORDER BY next_attempt_at, object_type, object_id, params
                                               LIMIT ? FOR UPDATE SKIP LOCKED"
                                                 tenant (min 4 free)])
                            admitted
                            (reduce (fn [total {:keys [object-type object-id params]}]
                                      (let [object (keyword object-type)
                                            job-def (jobs/get-job-def (jobs/get-defs cfg) (get-job-name object))
                                            raw-params (if (db/pgobject? params)
                                                         (db/decode-json-pgobject params)
                                                         params)
                                            params (get-decoded-params job-def raw-params)
                                            valid  (and params (= object-id (get-object-id object params))
                                                        ((::jobs/validator job-def) params))
                                            _ (when-not valid
                                                (l/wrn :hint "invalid purge continuation payload"
                                                       :object-type object-type
                                                       :object-id (str object-id)))
                                            id (when (and valid (or (:reason params) (enabled? object)))
                                                 (queue/submit-hierarchy cfg object object-id params))]
                                        (db/exec-one! conn ["UPDATE purge_continuation
                                                            SET next_attempt_at = clock_timestamp() + interval '30 seconds'
                                                          WHERE tenant = ? AND object_type = ? AND object_id = ? AND params = ?"
                                                            tenant object-type object-id (db/json raw-params)])
                                        (if id (inc total) total)))
                                    0 page)
                            more (:due (db/exec-one! conn ["SELECT EXISTS (
                                                           SELECT 1 FROM purge_continuation
                                                            WHERE tenant = ? AND next_attempt_at <= clock_timestamp()
                                                         ) AS due" tenant]))]
                        (db/exec-one! conn ["UPDATE purge_discovery_cursor
                                            SET waiting_at = CASE WHEN ? THEN clock_timestamp() ELSE NULL END,
                                                heartbeat_at = CASE WHEN ? THEN clock_timestamp() ELSE NULL END
                                          WHERE object_type = 'continuation'" more more])
                        {:admitted admitted})))))))

(defmethod ig/init-key ::job-def
  [_ cfg]
  (let [schema [:map {:closed true}]]
    {::jobs/name :purge-continuation
     ::jobs/schema schema
     ::jobs/decoder (sm/decoder schema sm/json-transformer)
     ::jobs/validator (sm/validator schema)
     ::jobs/result-schema [:map [:admitted ::sm/int]]
     ::jobs/handler (queue/with-purge-transaction cfg (fn [cfg _] (run-pass cfg)))}))
