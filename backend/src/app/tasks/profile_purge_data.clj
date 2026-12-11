;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.profile-purge-data
  (:require
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.deletion-model :as deletion-model]
   [app.features.deletion-order :as orders]
   [app.features.profile-purge :as profile-purge]
   [app.tasks.delete-object :as dobj]
   [app.tasks.purge-storage :as storage]))

(defn own-order?
  [profile-id generation {:keys [root-type root-id] :as order}]
  (and (= :profile root-type) (= profile-id root-id) (= generation (:generation order))))

(defn prepare-deleted-profile
  "Return the blocker or persist the verified handoff and return nil.
   The caller holds the profile write lock through the final delete."
  [{:keys [::db/conn] :as cfg} {:keys [id deleted-at default-project-id] :as row} existing]
  (let [order (or existing {:root-type :profile :root-id id :generation (uuid/next)})
        gen   (:generation order)]
    (cond
      (deletion-model/registered? conn :profile id)
      :root-only-profile

      (and existing (not (own-order? id gen existing)))
      :unverified-profile-order

      :else
      (let [{:keys [blocked targets]} (profile-purge/get-locked-targets cfg row existing)
            team-ids (mapv :id targets)]
        (cond
          blocked blocked

          (and (:propagated-at existing) (some #(nil? (:deleted-at %)) targets))
          :profile-scope-changed

          :else
          (do
            (if existing
              (dobj/execute-delete-object cfg {:object :profile :id id :generation gen
                                               ::dobj/target-team-ids team-ids})
              ;; Fresh legacy handoff: ownership is locked, dates are not proof.
              (do
                (when (and default-project-id (some #{(:default-team-id row)} team-ids))
                  (orders/record-order conn :project default-project-id order))
                (binding [dobj/*order* order]
                  (doseq [{team-id :id prior :deleted-at} targets]
                    (orders/record-order conn :team team-id order)
                    (dobj/delete-object cfg {:object :team :id team-id :deleted-at (or prior deleted-at)})
                    (orders/record-propagation conn :team team-id gen)))))
            (doseq [team-id team-ids]
              (when-not (own-order? id gen (orders/get-deletion-order conn :team team-id))
                (throw (ex-info "profile purge targets changed during handoff"
                                {:profile-id id :team-id team-id}))))
            (profile-purge/record-targets cfg row gen team-ids)
            nil))))))

(defn- get-released-chunk-ids
  [conn ids]
  (when (seq ids)
    (mapv :object-id
          (db/exec! conn ["DELETE FROM upload_session_chunk WHERE session_id = ANY(?) RETURNING object_id"
                          (db/create-array conn "uuid" ids)]))))

(defn purge-upload-session
  "Reclaim one locked upload session whose own deadline has passed."
  [{:keys [::db/conn] :as cfg} id]
  (storage/touch-released cfg (get-released-chunk-ids conn [id]))
  (db/get-update-count (db/delete! conn :upload-session {:id id})))

(defn delete-profile
  "Reclaim a locked account and its sessions after verifying the handoff."
  [{:keys [::db/conn] :as cfg} {:keys [id photo-id]}]
  (let [sessions (mapv :id (db/exec! conn ["SELECT id FROM upload_session WHERE profile_id = ?
                                            ORDER BY id FOR UPDATE NOWAIT" id]))
        released (into [] (get-released-chunk-ids conn sessions))]
    (storage/touch-released cfg (cond-> released photo-id (conj photo-id)))
    (when (seq sessions)
      (db/exec-one! conn ["DELETE FROM upload_session WHERE id = ANY(?)" (db/create-array conn "uuid" sessions)]))
    (db/delete! conn :profile {:id id})
    (orders/forget-orders cfg :profile [id])
    (inc (count sessions))))
