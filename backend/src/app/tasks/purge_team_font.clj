;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.purge-team-font
  "Delete one font variant identified by its variant and team IDs.
  `:purge-team-font-scheduler` supplies an expired variant as the source;
  `:purge-team` passes down a team or profile source instead. Lock the
  current path and check the source deadline, not necessarily the variant's.

  Independent expiry ignores team visibility. A team purge applies the
  team's profile blockers; a profile purge protects defaults belonging to
  other accounts.

  Delete the variant and touch its WOFF, WOFF2, OTF and TTF objects for
  later Storage GC. The audit event commits with the delete, before job completion."
  (:require
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.db :as db]
   [app.features.logical-deletion :as ldel]
   [app.features.purge :as purge]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.storage :as sto]
   [integrant.core :as ig]))

(def ^:private schema:params purge/schema:font-variant-params)

(defn- profile-references-block?
  "Protect other accounts' defaults anywhere in the team. The source
  profile's own defaults may still point here while its child jobs run,
  so they must not prevent removal of the last font variant."
  [conn team-id profile-id]
  ;; Lock projects to prevent concurrent default-project references.
  (purge/lock-team-projects conn team-id)
  (purge/other-team-default? conn profile-id team-id))

(def ^:private sql:get-font-files
  "Capture every format while the variant is locked so deleting it cannot
  strand a storage reference."
  "SELECT woff1_file_id, woff2_file_id, otf_file_id, ttf_file_id
     FROM team_font_variant WHERE id = ?")

(defn- execute
  "Capture every available font format before deleting the variant."
  [{:keys [::db/conn] :as cfg} {:keys [team-id font-variant-id deletion-source] :as params}]
  (let [{source-type :type source-id :id} deletion-source]
    (if-let [path (purge/get-locked-authorization conn :font-variant params)]
      (do
        (when (case source-type
                :profile (profile-references-block? conn team-id source-id)
                :team (ldel/purge-blocked-by-profile? conn source-type path)
                false)
          (ex/raise :type :conflict :code :team-font-purge-blocked
                    :hint "team font deletion is waiting for its account or a lock"))
        (let [{:keys [woff1-file-id woff2-file-id otf-file-id ttf-file-id]}
              (db/exec-one! conn [sql:get-font-files font-variant-id])]
          (db/disable-deletion-protection conn)
          (db/delete! conn :team-font-variant {:id font-variant-id})
          (sto/touch-released cfg (into [] (remove nil?) [woff1-file-id woff2-file-id otf-file-id ttf-file-id]))
          (audit/submit-hard-delete-event cfg "purge-team-font-variant" :font-variant-ids [font-variant-id] deletion-source)
          {:deleted true}))
      {:deleted false})))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name :purge-team-font
   ::jobs/replay-safe true
   ::jobs/schema schema:params
   ::jobs/decoder (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator (sm/validator schema:params)
   ::jobs/result-schema [:map [:deleted :boolean]]
   ::jobs/handler (purge/wrap-handler cfg execute)})
