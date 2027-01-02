;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.expire-demo-profile
  "Mark a demo account for deletion when its lifetime ends.
  `create-demo-profile` submits `:expire-demo-profile` on `:maintenance` with the profile
  ID and a delay set by `:expires-in` or the configured deletion delay.
  This is a delayed job, not a periodic scan.

  Lock the profile even if already marked, preserve any existing deadline
  or set it to the current time, and check the attempt before committing.
  A missing profile needs no work. Replaying the job cannot extend the
  deadline. `:purge-profile-scheduler` discovers the mark later; this
  handler neither deletes the account nor queues work for its teams."
  (:require
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.db :as db]
   [app.jobs :as jobs]
   [integrant.core :as ig]))

(def schema:expire-demo-profile-params
  [:map
   [:profile-id ::sm/uuid]])
(declare execute)

(defmethod ig/assert-key ::job-def
  [_ params]
  (assert (db/pool? (::db/pool params)) "expected a valid database pool"))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name      :expire-demo-profile
   ::jobs/replay-safe true
   ::jobs/schema    schema:expire-demo-profile-params
   ::jobs/handler
   (fn [_context params]
     (execute cfg params))
   ::jobs/decoder   (sm/decoder schema:expire-demo-profile-params sm/json-transformer)
   ::jobs/validator (sm/validator schema:expire-demo-profile-params)})

(defn execute
  "Make an unmarked demo profile due immediately: the job delay already
  accounts for its lifetime. Preserve any earlier decision about the
  deadline, even a future one. Check the attempt while the profile write
  can still roll back, so a stale worker cannot expire the account."
  [cfg params]
  (let [profile-id (:profile-id params)
        now        (ct/now)]
    (l/trc :hint "expire-demo-profile" :profile-id (str profile-id))

    (db/tx-run! cfg
                (fn [{:keys [::db/conn] :as cfg}]
                  (when-let [profile (db/get* conn :profile {:id profile-id}
                                              {::db/for-update true ::db/remove-deleted false})]
                    (let [deleted-at (or (:deleted-at profile) now)]
                      (db/update! conn :profile
                                  {:deleted-at deleted-at}
                                  {:id profile-id}
                                  {::db/return-keys false})
                      (jobs/protect-attempt cfg)
                      nil))))))
