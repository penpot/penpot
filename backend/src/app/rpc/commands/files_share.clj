;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.files-share
  "Share link related rpc mutation methods."
  (:require
   [app.binfile.common :as bfc]
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.loggers.audit :as-alias audit]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.files :as files]
   [app.rpc.doc :as-alias doc]
   [app.rpc.helpers :as rph]
   [app.util.services :as sv]))

;; --- MUTATION: Create Share Link

(declare create-share-link)

(def ^:private schema:create-share-link
  [:map {:title "create-share-link"}
   [:file-id ::sm/uuid]
   [:who-comment [:string {:max 250}]]
   [:who-inspect [:string {:max 250}]]
   [:pages [:set ::sm/uuid]]])

(sv/defmethod ::create-share-link
  "Creates a share-link object.

  Share links are resources that allows external users access to specific
  pages of a file with specific permissions (who-comment and who-inspect)."
  {::doc/added "1.18"
   ::doc/module :files
   ::sm/params schema:create-share-link
   ::db/transaction true}
  [{:keys [::db/conn]} {:keys [::rpc/profile-id file-id] :as params}]
  (files/check-edition-permissions! conn profile-id file-id)
  (let [slink (create-share-link conn (assoc params :profile-id profile-id))]
    ;; The consumers key share scope by file, so the event carries
    ;; both ids; `:file-id` is already in params, `:share-id` is new.
    (rph/with-meta slink
      {::audit/props {:share-id (:id slink)}})))

(defn create-share-link
  [conn {:keys [profile-id file-id pages who-comment who-inspect]}]
  (let [pages (db/create-array conn "uuid" pages)
        slink (db/insert! conn :share-link
                          {:id (uuid/random)
                           :file-id file-id
                           :who-comment who-comment
                           :who-inspect who-inspect
                           :pages pages
                           :owner-id profile-id})]

    (update slink :pages db/decode-pgarray #{})))

(defn- check-share-link-owner
  [conn profile-id slink]
  (let [perms (bfc/get-file-permissions conn profile-id (:file-id slink))]
    (when-not (or (= (:owner-id slink) profile-id)
                  (:is-admin perms))
      (ex/raise :type :authorization
                :code :not-share-link-owner
                :hint "You can only manage share-links you created"))))

;; --- MUTATION: Update Share Link

(def ^:private schema:update-share-link
  [:map {:title "update-share-link"}
   [:id ::sm/uuid]
   [:who-comment [:string {:max 250}]]
   [:who-inspect [:string {:max 250}]]
   [:pages [:set ::sm/uuid]]])

(sv/defmethod ::update-share-link
  "Updates the permissions and pages granted by a share-link."
  {::doc/added "2.20"
   ::doc/module ::files
   ::sm/params schema:update-share-link
   ::db/transaction true}
  [{:keys [::db/conn]} {:keys [::rpc/profile-id id pages who-comment who-inspect]}]
  (let [slink (db/get-by-id conn :share-link id)]
    (files/check-edition-permissions! conn profile-id (:file-id slink))
    (check-share-link-owner conn profile-id slink)
    (db/update! conn :share-link
                {:pages (db/create-array conn "uuid" pages)
                 :who-comment who-comment
                 :who-inspect who-inspect}
                {:id id :file-id (:file-id slink)})
    (let [slink (-> (db/get-by-id conn :share-link id)
                    (update :pages db/decode-pgarray #{}))]
      (rph/with-meta slink
        {::audit/props {:file-id (:file-id slink)
                        :share-id id}}))))

;; --- MUTATION: Delete Share Link

(def ^:private schema:delete-share-link
  [:map {:title "delete-share-link"}
   [:id ::sm/uuid]])

(sv/defmethod ::delete-share-link
  {::doc/added "1.18"
   ::doc/module ::files
   ::sm/params schema:delete-share-link
   ::db/transaction true}
  [{:keys [::db/conn]} {:keys [::rpc/profile-id id]}]
  (let [slink (db/get-by-id conn :share-link id)]
    (files/check-edition-permissions! conn profile-id (:file-id slink))
    (check-share-link-owner conn profile-id slink)

    (db/delete! conn :share-link {:id id})
    ;; The delete params carry only the link id, so resolve the file
    ;; from the row fetched above before it is gone.
    (rph/with-meta (rph/wrap)
      {::audit/props {:file-id (:file-id slink)
                      :share-id id}})))
