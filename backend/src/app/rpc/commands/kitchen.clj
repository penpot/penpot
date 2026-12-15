;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.kitchen
  "Kitchen RPC commands."
  (:require
   [app.binfile.common :as bfc]
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.db :as db]
   [app.kitchen :as kitchen]
   [app.rpc :as-alias rpc]
   [app.rpc.doc :as-alias doc]
   [app.rpc.permissions :as perms]
   [app.util.services :as sv]))

(def ^:private schema:get-kitchen-status
  [:map {:title "get-kitchen-status"}
   [:file-id {:optional true} ::sm/uuid]
   [:share-id {:optional true} ::sm/uuid]])

(def ^:private schema:get-kitchen-status-result
  [:map {:title "get-kitchen-status-result"}
   ;; Experiments the kill switch turns off
   [:disabled [::sm/set :keyword]]
   ;; Experiments the registry dropped
   [:removed [::sm/set :keyword]]
   ;; With a file: its own active set, from experiment id to variant
   [:experiments {:optional true} [:map-of :keyword :keyword]]])

(defn- get-file-experiments
  [cfg profile-id file-id share-id]
  (db/run! cfg
           (fn [cfg]
             (when-not (perms/get-file-read-permissions cfg profile-id file-id share-id)
               (ex/raise :type :not-found
                         :code :object-not-found
                         :hint "object not found"))
             (let [file (bfc/get-file cfg file-id :load-data? false :read-only? true)]
               (kitchen/get-file-only-experiments cfg file)))))

(sv/defmethod ::get-kitchen-status
  "Returns the instance's Kitchen state the client needs to tell what
  a file's required experiments are: the ones the kill switch turns off
  and the ones the registry dropped. With `file-id`, also the file's own
  active set, for pages without a user, like the render page.
  Share-link visitors need it too, so it needs no session."
  {::rpc/auth false
   ::doc/added "2.17"
   ::doc/module :kitchen
   ::sm/params schema:get-kitchen-status
   ::sm/result schema:get-kitchen-status-result}
  [cfg {:keys [::rpc/profile-id file-id share-id]}]
  (cond-> {:disabled (kitchen/get-disabled cfg)
           :removed  (kitchen/get-removed cfg)}
    (some? file-id)
    (assoc :experiments (get-file-experiments cfg profile-id file-id share-id))))
