;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.purge-preview
  "Manual preview of the purge queue. Neither discovery nor execution deletes data."
  (:require
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.tasks.purge-authorization :as authorization]
   [integrant.core :as ig]))

(def ^:private page-size 64)

(def ^:private schema:params
  [:map {:closed true}
   [:file-id ::sm/uuid]
   [:generation {:optional true} ::sm/uuid]])

(defn- preview-file
  [cfg {:keys [file-id]}]
  (db/tx-run! cfg
              (fn [{:keys [::db/conn]}]
                {:eligible (some? (authorization/get-locked-authorization
                                   conn :file {:file-id file-id
                                               :reason {:version 1 :root {:type :file :id file-id}}}))})))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name :preview-file-purge
   ::jobs/schema schema:params
   ::jobs/decoder (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator (sm/validator schema:params)
   ::jobs/result-schema [:map [:eligible :boolean]]
   ::jobs/handler (fn [_ params] (preview-file cfg params))})

(def ^:private sql:get-page
  "SELECT id, deleted_at
     FROM file
    WHERE deleted_at IS NOT NULL AND deleted_at <= ?
      AND (?::timestamptz IS NULL OR (deleted_at, id) > (?::timestamptz, ?::uuid))
    ORDER BY deleted_at, id LIMIT ?")

(def ^:private sql:get-attempts
  "SELECT label, count(*) AS total,
          bool_and(status = 'aborted') AS aborted, max(modified_at) AS modified_at
     FROM job
     WHERE tenant = ? AND name = 'preview-file-purge' AND delivery_mode = 'postgres'
       AND (queue = 'maintenance'
            OR (queue IN ('postgres/cron', 'postgres/purge')
                AND status IN ('completed', 'failed', 'cancelled', 'aborted')))
      AND label = ANY(?)
     GROUP BY label")

(defn- get-label
  [id]
  (str "file:" id))

(defn- try-admit-page
  [{:keys [::db/conn] :as cfg} [after-at after-id]]
  (let [now      (ct/now)
        retry-at (ct/minus now (ct/duration "5m"))
        rows     (db/exec! conn [sql:get-page now after-at after-at after-id page-size])
        labels   (mapv (comp get-label :id) rows)
        attempts (when (seq labels)
                   (into {} (map (juxt :label identity))
                         (db/exec! conn [sql:get-attempts (cf/get :tenant) (db/create-array conn "text" labels)])))
        job-ids  (into []
                       (keep (fn [{:keys [id]}]
                               (let [label   (get-label id)
                                     attempt (get attempts label)]
                                 (when (or (nil? attempt)
                                           (and (:aborted attempt) (= 1 (:total attempt))
                                                (not (ct/is-after? (:modified-at attempt) retry-at))))
                                   (jobs/submit cfg {::jobs/name :preview-file-purge
                                                     ::jobs/queue :cron
                                                     ::jobs/label label
                                                     ::jobs/skip-if-active true
                                                     ::jobs/max-retries 1
                                                     ::jobs/params {:file-id id}})))))
                       rows)]
    {:status :scanned
     :job-ids job-ids
     :next (when (= page-size (count rows))
             (let [{:keys [id deleted-at]} (peek rows)]
               [deleted-at id]))}))

(defn reconcile-preview
  "Manually admit one bounded page of preview jobs. Pass its :next value
   to continue scanning; it does not track progress of any deletion.
   A production collector must not use this preview as purge authority."
  [cfg after]
  (db/tx-run! cfg try-admit-page after))
