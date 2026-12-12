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
   [app.tasks.file-purge-data :as purge-data]
   [app.tasks.purge-queue :as queue]
   [integrant.core :as ig]))

(def ^:private page-size 64)

(def ^:private schema:params
  [:map {:closed true}
   [:file-id ::sm/uuid]
   [:generation ::sm/uuid]])

(defn- preview-file
  [cfg params]
  (db/tx-run! cfg
              (fn [{:keys [::db/conn]}]
                {:eligible (some? (purge-data/get-locked-target conn params :preview))})))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name :preview-file-purge
   ::jobs/schema schema:params
   ::jobs/decoder (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator (sm/validator schema:params)
   ::jobs/result-schema [:map [:eligible :boolean]]
   ::jobs/handler (fn [_ params] (preview-file cfg params))})

(def ^:private sql:get-page
  "WITH page AS MATERIALIZED (
     SELECT id, project_id, deleted_at
       FROM file
      WHERE deleted_at IS NOT NULL AND deleted_at <= ?
        AND (?::timestamptz IS NULL OR (deleted_at, id) > (?::timestamptz, ?::uuid))
      ORDER BY deleted_at, id LIMIT ?
   )
   SELECT f.id, f.deleted_at, d.generation
     FROM page AS f
     JOIN project AS p ON (p.id = f.project_id)
     JOIN team AS t ON (t.id = p.team_id)
     LEFT JOIN object_deletion_order AS d
       ON (d.object_type = 'file' AND d.object_id = f.id
           AND d.root_type = 'file' AND d.root_id = f.id AND d.propagated_at IS NOT NULL
           AND p.deleted_at IS NULL AND t.deleted_at IS NULL)
    ORDER BY f.deleted_at, f.id")

(def ^:private sql:get-attempts
  "SELECT label, params->>'generation' AS generation, count(*) AS total,
          bool_and(status = 'aborted') AS aborted, max(modified_at) AS modified_at
     FROM job
    WHERE tenant = ? AND queue = 'purge' AND name = 'preview-file-purge'
      AND label = ANY(?)
    GROUP BY label, params->>'generation'")

(defn- get-label
  [id]
  (str "file:" id))

(defn- try-admit-page
  [{:keys [::db/conn] :as cfg} tenant free [after-at after-id :as after]]
  (let [now      (ct/now)
        retry-at (ct/minus now (ct/duration "5m"))
        rows     (db/exec! conn [sql:get-page now after-at after-at after-id page-size])
        labels   (into [] (keep (fn [{:keys [id generation]}] (when generation (get-label id)))) rows)
        attempts (when (seq labels)
                   (into {} (map (juxt (juxt :label :generation) identity))
                         (db/exec! conn [sql:get-attempts tenant (db/create-array conn "text" labels)])))]
    (loop [[row & remaining :as pending] rows, cursor after, job-ids []]
      (if (and row (< (count job-ids) free))
        (let [{:keys [id deleted-at generation]} row
              label   (get-label id)
              attempt (get attempts [label (str generation)])
              job-id  (when (and generation
                                 (or (nil? attempt)
                                     (and (:aborted attempt) (= 1 (:total attempt))
                                          (not (ct/is-after? (:modified-at attempt) retry-at)))))
                        (jobs/submit cfg {::jobs/name :preview-file-purge
                                          ::jobs/queue :purge
                                          ::jobs/label label
                                          ::jobs/skip-if-active true
                                          ::jobs/max-retries 1
                                          ::jobs/params {:file-id id :generation generation}}))]
          (recur remaining [deleted-at id] (cond-> job-ids job-id (conj job-id))))
        {:status :scanned
         :job-ids job-ids
         :next (when (or (seq pending) (= page-size (count rows))) cursor)}))))

(defn reconcile-preview
  "Manually admit one bounded page of preview jobs. Pass its :next value
   to continue scanning; it does not track progress of any deletion.
   A production collector must not use this preview as purge authority."
  [cfg after]
  (db/tx-run! cfg
              (fn [{:keys [::db/conn] :as cfg}]
                (let [tenant (cf/get :tenant)
                      free   (queue/get-free-slots conn tenant)]
                  (cond
                    (nil? free)  {:status :busy :next after}
                    (zero? free) {:status :full :next after}
                    :else        (try-admit-page cfg tenant free after))))))
