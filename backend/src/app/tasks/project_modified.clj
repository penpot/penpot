;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.project-modified
  (:require
   [app.common.schema :as sm]
   [app.db :as db]
   [app.jobs :as jobs]
   [integrant.core :as ig]))

(def ^:private page-size 128)

(defn run-pass
  "Apply one bounded page. Skip locked projects and pending rows so a busy
   save or project cannot prevent the rest of the page from making progress."
  [cfg]
  (db/tx-run!
   cfg
   (fn [{:keys [::db/conn]}]
     ;; A save may hold a pending row while finishing its transaction.
     ;; Do not hold project locks indefinitely while waiting for that row.
     (db/exec-one! conn ["SET LOCAL lock_timeout = '1s'"])
     (let [pending (db/exec! conn ["SELECT r.project_id, r.modified_at, r.token
                                      FROM project_modified_pending AS r
                                      JOIN project AS p ON p.id = r.project_id
                                     ORDER BY r.modified_at, r.project_id
                                     LIMIT ? FOR NO KEY UPDATE OF p SKIP LOCKED
                                             FOR UPDATE OF r SKIP LOCKED" page-size])]
       (doseq [{:keys [project-id modified-at token]} pending]
         (db/exec-one! conn ["UPDATE project SET modified_at = GREATEST(modified_at, ?)
                                WHERE id = ?"
                             modified-at project-id])
         (db/exec-one! conn ["DELETE FROM project_modified_pending
                               WHERE project_id = ? AND token = ?" project-id token]))
       (let [missing (db/exec! conn ["DELETE FROM project_modified_pending
                                       WHERE project_id IN
                                         (SELECT r.project_id FROM project_modified_pending AS r
                                           WHERE NOT EXISTS (SELECT 1 FROM project AS p WHERE p.id = r.project_id)
                                           LIMIT ? FOR UPDATE OF r SKIP LOCKED)
                                   RETURNING project_id" page-size])]
         {:processed (+ (count pending) (count missing))})))))

(defn drain
  "Process full pages immediately, committing each page independently.
   A partial page stops the pass, including when remaining projects are locked."
  [cfg]
  (let [cfg (db/own-transaction cfg)]
    (loop [total 0]
      (let [{:keys [processed]} (run-pass cfg)
            total (+ total processed)]
        (if (< processed page-size)
          {:processed total}
          (do
            (jobs/heartbeat cfg)
            (recur total)))))))

(defmethod ig/init-key ::job-def
  [_ cfg]
  (let [schema [:map {:closed true}]]
    {::jobs/name :project-modified
     ::jobs/schema schema
     ::jobs/decoder (sm/decoder schema sm/json-transformer)
     ::jobs/validator (sm/validator schema)
     ::jobs/result-schema [:map [:processed ::sm/int]]
     ::jobs/handler (fn [_ _] (drain cfg))}))
