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
   [app.common.kitchen :as ckit]
   [app.common.schema :as sm]
   [app.db :as db]
   [app.kitchen :as kitchen]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.files :as files]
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
   [:experiments {:optional true} [:map-of :keyword :keyword]]
   ;; With a file: what it requires and excludes
   [:kitchen {:optional true} [:maybe ckit/schema:file-kitchen]]])

(defn- get-file-status
  "Returns the file's own active set and its Kitchen data."
  [cfg profile-id file-id share-id]
  (db/run! cfg
           (fn [cfg]
             (when-not (perms/get-file-read-permissions cfg profile-id file-id share-id)
               (ex/raise :type :not-found
                         :code :object-not-found
                         :hint "object not found"))
             (let [file (bfc/get-file cfg file-id :load-data? false :read-only? true)]
               {:experiments (kitchen/get-file-only-experiments cfg file)
                :kitchen     (:kitchen file)}))))

(sv/defmethod ::get-kitchen-status
  "Returns the instance's Kitchen state the client needs to tell what
  a file's required experiments are: the ones the kill switch turns off
  and the ones the registry dropped. With `file-id`, also the file's own
  active set, for pages without a user, like the render page, and what
  the file requires and excludes.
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
    (merge (get-file-status cfg profile-id file-id share-id))))

;; ---- Removing experiments from a file

(def ^:private schema:remove-file-experiments
  [:map {:title "remove-file-experiments"}
   [:file-id ::sm/uuid]
   [:ids [::sm/set {:min 1} :keyword]]
   ;; False when the registry dropped the experiments: there is
   ;; nothing to keep out
   [:exclude {:optional true} ::sm/boolean]])

(def ^:private schema:remove-file-experiments-result
  [:map {:title "remove-file-experiments-result"}
   ;; The experiments removed, with those that require them
   [:ids [::sm/set :keyword]]
   [:kitchen ckit/schema:file-kitchen]])

(sv/defmethod ::remove-file-experiments
  "Removes experiments from a file, with the experiments that require
  them: takes a snapshot, deletes all their data and, unless `exclude`
  is false, keeps them out of the file. Clients that have the file
  open reload it."
  {::doc/added "2.17"
   ::doc/module :kitchen
   ::sm/params schema:remove-file-experiments
   ::sm/result schema:remove-file-experiments-result
   ::db/transaction true}
  [{:keys [::db/conn] :as cfg} {:keys [::rpc/profile-id file-id ids exclude]}]
  (files/check-edition-permissions! conn profile-id file-id)
  (kitchen/remove-experiments cfg file-id ids profile-id
                              :exclude (if (some? exclude) exclude true)))

(def ^:private schema:include-file-experiment
  [:map {:title "include-file-experiment"}
   [:file-id ::sm/uuid]
   [:id :keyword]])

(sv/defmethod ::include-file-experiment
  "Lifts a file's exclusion of an experiment, so its data can come
  back. Clients that have the file open reload it."
  {::doc/added "2.17"
   ::doc/module :kitchen
   ::sm/params schema:include-file-experiment
   ::sm/result ckit/schema:file-kitchen
   ::db/transaction true}
  [{:keys [::db/conn] :as cfg} {:keys [::rpc/profile-id file-id id]}]
  (files/check-edition-permissions! conn profile-id file-id)
  (kitchen/include-experiment cfg file-id id))
