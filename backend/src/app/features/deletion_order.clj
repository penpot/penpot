;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.deletion-order
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]))

(defn enabled?
  []
  (contains? cf/flags :deletion-generations))

(defn get-deletion-order
  "Read the last recorded generation and its origin. Nil means no recorded
   order, not proof of a legacy order. A record alone does not authorize a
   cascade: check the entity state and ownership under lock."
  [cfg object-type object-id]
  (let [sql "SELECT generation, root_type, root_id, propagated_at
               FROM object_deletion_order
              WHERE object_type = ? AND object_id = ?"]
    (some-> (db/exec-one! cfg [sql (name object-type) object-id])
            (update :root-type keyword))))

(def ^:private sql:record-order
  "INSERT INTO object_deletion_order
     (object_type, object_id, generation, root_type, root_id)
   VALUES (?, ?, ?, ?, ?)
   ON CONFLICT (object_type, object_id)
   DO UPDATE SET generation = EXCLUDED.generation,
                 root_type = EXCLUDED.root_type,
                  root_id = EXCLUDED.root_id,
                  propagated_at = NULL,
                  purge_checked_at = NULL,
                  purge_scan_file_id = NULL")

(defn record-order
  "Record an order for an entity already locked for writing."
  [cfg object id {:keys [generation root-type root-id]}]
  (db/exec-one! cfg [sql:record-order (name object) id generation (name root-type) root-id]))

(defn record-propagation
  "Complete the order in the same transaction as its soft cascade."
  [cfg object id generation]
  (db/update! cfg :object-deletion-order
              {:propagated-at (ct/now)}
              {:object-type (name object) :object-id id :generation generation}
              {::db/return-keys false}))

(defn get-pending-ids
  "Only use this scan after locking the objects. Pending propagation must
   finish before their hard-delete collector removes them."
  [{:keys [::db/conn]} object ids]
  (let [sql "SELECT object_id FROM object_deletion_order
              WHERE object_type = ? AND object_id = ANY(?) AND propagated_at IS NULL"]
    (into #{} (map :object-id)
          (db/exec! conn [sql (name object) (db/create-array conn "uuid" ids)]))))

(defn forget-orders
  "Retire orders and root-only markers after deleting their objects in the same transaction."
  [{:keys [::db/conn]} object ids]
  (let [ids (db/create-array conn "uuid" ids)]
    (when (contains? #{:project :team} object)
      (db/exec-one! conn ["DELETE FROM purge_scan_cursor WHERE parent_type = ? AND parent_id = ANY(?)"
                          (name object) ids]))
    (db/exec-one! conn ["DELETE FROM object_deletion_order WHERE object_type = ? AND object_id = ANY(?)"
                        (name object) ids])
    (db/exec-one! conn ["DELETE FROM root_only_deletion_marker WHERE object_type = ? AND object_id = ANY(?)"
                        (name object) ids])))

(defn admit-delete
  "Build job params for a new deletion whose mark the caller already wrote.
   Uses the same transaction as that mark. Never call for replays."
  [cfg object id deleted-at]
  (if (enabled?)
    (let [generation (uuid/next)]
      (record-order cfg object id {:generation generation :root-type object :root-id id})
      {:object object :id id :generation generation})
    {:object object :id id :deleted-at deleted-at}))

(defn submit-delete
  "Admit and enqueue a deletion together with the caller's new mark."
  [cfg object id deleted-at]
  (jobs/submit cfg {::jobs/name :delete-object
                    ::jobs/params (admit-delete cfg object id deleted-at)}))
