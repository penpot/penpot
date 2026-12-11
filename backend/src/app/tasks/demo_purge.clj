;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.demo-purge
  "Task handler for delayed demo profile deletion. Submitted at demo
   creation time with a delay matching the configured deletion-delay."
  (:require
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.db :as db]
   [app.features.deletion-model :as deletion-model]
   [app.features.deletion-order :as deletion-order]
   [app.jobs :as jobs]
   [integrant.core :as ig]))

(def schema:demo-purge-params
  [:map
   [:profile-id ::sm/uuid]])
(declare execute-demo-purge)

(defmethod ig/assert-key ::job-def
  [_ params]
  (assert (db/pool? (::db/pool params)) "expected a valid database pool"))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name      :demo-purge
   ::jobs/schema    schema:demo-purge-params
   ::jobs/handler
   (fn [_context params]
     (execute-demo-purge cfg params))
   ::jobs/decoder   (sm/decoder schema:demo-purge-params sm/json-transformer)
   ::jobs/validator (sm/validator schema:demo-purge-params)})

(defn execute-demo-purge
  "Mark the demo profile for deletion using its selected deletion model."
  [cfg params]
  (let [profile-id (:profile-id params)
        now        (ct/now)]
    (l/trc :hint "demo-purge" :profile-id (str profile-id))

    (db/tx-run! cfg
                (fn [{:keys [::db/conn] :as cfg}]
                  (when-let [profile (db/get* conn :profile {:id profile-id}
                                              {::db/for-update true ::db/remove-deleted false})]
                    (let [deleted-at (or (:deleted-at profile) now)]
                      (db/update! conn :profile
                                  {:deleted-at deleted-at}
                                  {:id profile-id}
                                  {::db/return-keys false})
                      (cond
                        (and (:deleted-at profile) (deletion-model/registered? cfg :profile profile-id)) nil
                        (nil? (:deleted-at profile))
                        (deletion-model/record cfg :profile profile-id)
                        :else (deletion-order/submit-delete cfg :profile profile-id deleted-at))))))))
