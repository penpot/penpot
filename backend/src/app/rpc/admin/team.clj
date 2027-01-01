;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.admin.team
  (:require
   [app.common.exceptions :as ex]
   [app.common.schema :as-alias sm]
   [app.common.time :as ct]
   [app.db :as db]
   [app.rpc.doc :as-alias doc]
   [app.util.services :as sv]))

(def ^:private schema:get-team-params
  [:map {:title "get-team-params" :closed true}
   [:id ::sm/uuid]])

(def ^:private schema:team
  [:map
   [:id ::sm/uuid]
   [:name ::sm/text]
   [:created-at ct/schema:inst]
   [:modified-at ct/schema:inst]])

(sv/defmethod ::get-team
  {::doc/added "2.20"
   ::sm/params schema:get-team-params
   ::sm/result schema:team}
  [cfg {:keys [id]}]
  (if-let [team (db/get* cfg :team {:id id}
                         {:columns [:id :name :created-at :modified-at :deleted-at]})]
    (dissoc team :deleted-at)
    (ex/raise :type :not-found
              :code :team-not-found
              :hint "team not found")))
