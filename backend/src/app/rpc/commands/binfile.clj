;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.binfile
  (:refer-clojure :exclude [assert])
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.v3 :as bf.v3]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uri :as u]
   [app.config :as cf]
   [app.http.sse :as sse]
   [app.loggers.audit :as-alias audit]
   [app.loggers.webhooks :as-alias webhooks]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.files :as files]
   [app.rpc.doc :as-alias doc]
   [app.rpc.helpers :as rph]
   [app.rpc.permissions :as perms]
   [app.storage :as sto]
   [app.storage.tmp :as tmp]
   [app.tasks.file-gc]
   [app.util.services :as sv]
   [datoteka.fs :as fs]))

(set! *warn-on-reflection* true)

;; --- Command: export-binfile

(def ^:private
  schema:export-binfile
  [:map {:title "export-binfile"}
   [:file-id ::sm/uuid]
   [:type {:optional true} [::sm/one-of #{:include-libraries :merge-libraries :detach-libraries :link-later}]]
   [:include-libraries {:optional true} ::sm/boolean]
   [:embed-assets {:optional true} ::sm/boolean]
   [:variant {:optional true} bfc/schema:variant]])

(defn- export-binfile
  [{:keys [::sto/storage] :as cfg} {:keys [::rpc/profile-id file-id] :as params}]
  (let [output (tmp/tempfile*)]

    (try
      (-> (bfc/export-cfg cfg {:file-ids    #{file-id}
                               :export-type (bfc/resolve-export-type params)
                               :variant     (:variant params)
                               :output      output})
          (bf.v3/export-files!))

      (let [data   (sto/content output)
            object (sto/put-object! storage
                                    {::sto/content data
                                     ::sto/touched-at (ct/in-future {:minutes 60})
                                     :content-type "application/zip"
                                     :bucket sto/tempfile-bucket
                                     :profile-id profile-id})]

        (-> (cf/get :public-uri)
            (u/ensure-path-slash)
            (u/join "assets/by-id/")
            (u/join (str (:id object)))))

      (finally
        (fs/delete output)))))

(sv/defmethod ::export-binfile
  "Export a penpot file in a binary format."
  {::doc/added "1.15"
   ::doc/changes [["2.12" "Remove version parameter, only one version is supported"]
                  ["2.19" "Deprecated `include-libraries` and `embed-assets` params"]
                  ["2.21" "Add optional `variant` param to choose the layout of the package"]]
   ::webhooks/event? true
   ::sm/params schema:export-binfile}
  [cfg {:keys [::rpc/profile-id file-id] :as params}]
  (files/check-read-permissions! cfg profile-id file-id)
  (let [team-id (perms/get-team-id-for-file cfg file-id)]
    (rph/with-meta (sse/response (partial export-binfile cfg params))
      {::audit/props {:team-id team-id}})))
