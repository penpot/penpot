;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.jobs
  "Creation of durable, user-facing jobs.

  One command per job type. The creation schema defines what the caller may
  send; the job-def schema defines the params stored for the runner. A command
  may add server-owned params after validating the request. Creating a job
  never runs it: it freezes what the job will do, and the work belongs to the
  runner."
  (:require
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.loggers.audit :as-alias audit]
   [app.loggers.webhooks :as-alias webhooks]
   [app.rpc :as-alias rpc]
   [app.rpc.climit :as-alias climit]
   [app.rpc.commands.files :as files]
   [app.rpc.commands.media :as media]
   [app.rpc.commands.projects :as projects]
   [app.rpc.doc :as-alias doc]
   [app.rpc.permissions :as perms]
   [app.rpc.quotes :as quotes]
   [app.tasks.export-binfile :as export-binfile]
   [app.tasks.import-binfile :as import-binfile]
   [app.util.services :as sv]))

(def ^:private schema:create-export-binfile-job
  "The `.penpot` package of the files frozen in the params, produced by
  the backend runner; the caller's params are the public subset of the
  `:export-binfile` job-def params."
  [:map {:title "create-export-binfile-job" :closed true}
   [:params export-binfile/schema:create-params]])

(def ^:private schema:create-import-binfile-job
  "The `.penpot` package the caller uploaded, imported into a project by
  the backend runner; the business params are what the `:import-binfile`
  job-def declares for creation."
  [:map {:title "create-import-binfile-job" :closed true}
   [:params import-binfile/schema:create-params]
   ;; the package arrives as a chunked upload and never as a caller path
   [:upload-id ::sm/uuid]])

(def ^:private schema:job-summary
  "What the caller gets when a job is created: enough to follow it, and
  nothing about the work it will do."
  [:map {:title "job-summary"}
   [:id ::sm/uuid]
   [:status ::sm/text]
   [:name ::sm/text]
   [:created-at ::ct/inst]
   [:expires-at [:maybe ::ct/inst]]])

(defn- resolve-job-def
  "The job the caller named, refused when it is not a job of `family`: the
  registry is the source of truth, and a name that is not one of its jobs
  is rejected before anything is read or stored.

  The job-def is returned because the caller needs it right away: it is
  what decodes and validates the business params."
  [cfg family name]
  (let [job-def (get (jobs/get-defs cfg) (keyword name))]
    (when-not (= family (::jobs/family job-def))
      (ex/raise :type :validation
                :code :not-a-job-of-the-family
                :hint "the job name is not a registered job of that family"
                :name (d/name name)
                :family (d/name family)))
    job-def))

(defn- get-job-summary
  [cfg job-id]
  (let [job (jobs/get-job cfg job-id)]
    {:id         (:id job)
     :status     (jobs/get-user-status (:status job))
     :name       (:name job)
     :created-at (:created-at job)
     :expires-at (:expires-at job)}))

(defn- submit-job
  "Create the job row with what every user job shares: the queue its
  job-def routes the heavy work to (`::jobs/queue-name`, `:binfile` when
  the def says nothing), no automatic retry and the expiry of the ledger."
  [cfg job-def name params profile-id & {:keys [resource-id]}]
  (jobs/submit cfg (cond-> {::jobs/name        name
                            ::jobs/params      params
                            ::jobs/queue       (or (::jobs/queue-name job-def)
                                                   :binfile)
                            ::jobs/profile-id  profile-id
                            ::jobs/max-retries 0
                            ::jobs/expires-at  (ct/plus (ct/now)
                                                        (cf/get-jobs-user-ttl))}
                     (some? resource-id)
                     (assoc ::jobs/resource-id resource-id))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; EXPORT
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- single-team-id
  "The team id when every `file-ids` entry resolves and they share one
  team. Otherwise nil."
  [cfg file-ids]
  (when (seq file-ids)
    (db/run! cfg
             (fn [{:keys [::db/conn]}]
               (let [arr   (db/create-array conn "uuid" file-ids)
                     rows  (db/exec! conn
                                     ["SELECT f.id AS file_id, t.id AS team_id
                                         FROM file AS f
                                         JOIN project AS p ON (p.id = f.project_id)
                                         JOIN team AS t ON (t.id = p.team_id)
                                        WHERE f.id = ANY(?)" arr])
                     teams (into #{} (map :team-id) rows)]
                 (when (and (= (count file-ids) (count rows))
                            (= 1 (count teams)))
                   (first teams)))))))

(defn- check-export-files
  "Raises the error of an export of `file-ids` that has no files or a file
  the profile may not read (:not-found)."
  [cfg profile-id file-ids]
  (when (empty? file-ids)
    (ex/raise :type :validation
              :code :no-files-to-export
              :hint "expected at least one file to export"))

  (doseq [file-id file-ids]
    (files/check-read-permissions! cfg profile-id file-id)))

(defn- check-export-quota
  "Raises when `profile-id` has spent its export job quota."
  [cfg profile-id]
  (quotes/check! cfg {::quotes/id ::quotes/export-jobs-per-profile
                      ::quotes/profile-id profile-id}))

(defn- prepare-create-export-binfile-job
  "Preparation of create-export-binfile-job: checks read access to every
  file and returns one file reference per file. It does not check the
  export quota, which can notify and stays in the handler."
  [cfg {:keys [::rpc/profile-id params] :as envelope}]
  (let [file-ids (:file-ids params)]
    (check-export-files cfg profile-id file-ids)
    (let [team-ids (perms/get-team-ids-for-files cfg file-ids :include-deleted? true)]
      {:params   envelope
       :context  {:file-ids file-ids}
       :sso-refs (mapv (fn [file-id]
                         {:type    :file
                          :id      file-id
                          :team-id (get team-ids file-id)})
                       file-ids)})))

(sv/defmethod ::create-export-binfile-job
  "Create a durable job that exports a set of files as a `.penpot`
   package.

   Its params are `:file-ids`, the set of files to export, and
   `:export-type`, how the libraries of those files are handled: what
   the job-def declares, and nothing more. There is no default for the
   type, because a caller that does not say it would get a package that
   is not the one it asked for.

   The job is created, not run: the caller follows it by its id. The
   read permission of every file is checked in the preparation phase so
   a refusal arrives synchronously, and the export worker checks it again
   before reading. The export quota is checked in the handler."
  {::doc/added "2.20"
   ::webhooks/event? true
   ::sm/params schema:create-export-binfile-job
   ::rpc/prepare prepare-create-export-binfile-job
   ::sm/result schema:job-summary}
  [cfg {:keys [::rpc/profile-id] :as envelope}]
  (let [job-def   (resolve-job-def cfg :export :export-binfile)
        ;; The job runs after the request, so the base its download link
        ;; must use travels in the frozen params instead of a thread binding.
        base      (when (-> (meta envelope)
                            (get :app.http/request)
                            (:app.http/trusted-origin))
                    (str (cf/get :public-uri)))
        ;; The RPC decoded the public creation params. Validate them against
        ;; the stored job schema before adding the backend-owned base URI.
        params    (cond-> (jobs/validate-params job-def (:params envelope))
                    (some? base) (assoc :public-uri base))
        file-ids  (:file-ids params)]

    (check-export-quota cfg profile-id)

    (let [summary (get-job-summary cfg (submit-job cfg job-def :export-binfile
                                                   params profile-id))
          team-id (single-team-id cfg file-ids)]
      (with-meta summary
        {::audit/props (cond-> {:job-id      (:id summary)
                                :files       (count file-ids)
                                :export-type (d/name (:export-type params))}
                         team-id (assoc :team-id team-id))}))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; IMPORT
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- prepare-create-import-binfile-job
  "Preparation of create-import-binfile-job: checks edit access to the
  destination project and returns its reference."
  [cfg {:keys [::rpc/profile-id params] :as envelope}]
  (let [project-id (:project-id params)
        {:keys [team-id]} (perms/authorize cfg profile-id
                                           {:resource [:project project-id]
                                            :access   :edit})]
    {:params   envelope
     :context  {:project-id project-id
                :team-id    team-id}
     :sso-refs [{:type :project :id project-id :team-id team-id}]}))

(sv/defmethod ::create-import-binfile-job
  "Create a durable job that imports a `.penpot` package into a project.

  The caller supplies an owned, complete chunked upload. The worker
  assembles and checks its package; this command never reads a caller
  supplied path or the uploaded blobs."
  {::doc/added "2.20"
   ::webhooks/event? true
   ::sm/params schema:create-import-binfile-job
   ::rpc/prepare prepare-create-import-binfile-job
   ::sm/result schema:job-summary
   ::climit/id [[:create-import-binfile-job/by-profile ::rpc/profile-id]
                [:create-import-binfile-job/global]]}
  [cfg {:keys [::rpc/profile-id] :as envelope}]
  (let [job-def    (resolve-job-def cfg :import :import-binfile)
        ;; the RPC layer decoded the params against the create schema
        ;; before the command ran
        given      (:params envelope)
        project-id (:project-id given)]

    ;; The preparation already checked edition before the SSO gate; this
    ;; check refuses an edition revoked since then, before the quota check
    ;; and the upload assembly. The transaction checks it again under the
    ;; project lock before writing.
    (projects/check-edition-permissions! cfg profile-id project-id)

    (quotes/check! cfg {::quotes/id ::quotes/import-jobs-per-profile
                        ::quotes/profile-id profile-id})

    (let [{:keys [summary team-id]}
          (db/tx-run! cfg
                      (fn [tx-cfg]
                        (let [_       (media/validate-upload-session tx-cfg profile-id (:upload-id envelope))
                              project (projects/get-project-for-update tx-cfg project-id)
                              _       (projects/check-edition-permissions! tx-cfg profile-id project-id)
                              team-id (:team-id project)
                              params  (assoc given :team-id team-id :upload-id (:upload-id envelope))
                              params  (jobs/validate-params job-def params)
                              job-id  (submit-job tx-cfg job-def :import-binfile params profile-id)]
                          {:summary (get-job-summary tx-cfg job-id)
                           :team-id team-id})))]
      (with-meta summary
        {::audit/props {:job-id (:id summary)
                        :team-id team-id}}))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; READ
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private schema:get-job
  [:map {:title "get-job" :closed true}
   [:id ::sm/uuid]])

(def ^:private schema:job-detail
  "The summary of a job plus what only exists once it is over: the result
  it produced or, when it failed, its public error."
  [:map {:title "job-detail"}
   [:id ::sm/uuid]
   [:status ::sm/text]
   [:name ::sm/text]
   [:created-at ::ct/inst]
   [:expires-at [:maybe ::ct/inst]]
   [:result {:optional true} :any]
   [:error {:optional true} :any]])

(defn- get-owned-job
  "The job `job-id` when `profile-id` owns it. A job that does not exist
  and a job of another profile raise the same error: the caller cannot
  tell them apart."
  [cfg profile-id job-id]
  (let [job (jobs/get-job cfg job-id)]
    (when-not (and (some? job) (= profile-id (:profile-id job)))
      (ex/raise :type :not-found
                :code :job-not-found
                :hint "the job does not exist or belongs to another profile"
                :job-id job-id))
    job))

(defn- get-job-detail
  "The job the caller owns, as the answer of `get-job`."
  [cfg profile-id job-id]
  (let [job (get-owned-job cfg profile-id job-id)]
    (cond-> {:id         (:id job)
             :status     (jobs/get-user-status (:status job))
             :name       (:name job)
             :created-at (:created-at job)
             :expires-at (:expires-at job)}
      (some? (:result job))
      (assoc :result (:result job))

      (some? (:error job))
      (assoc :error (jobs/decode-job-error (:error job))))))

(defn- get-job-params-refs
  "Returns the prepared SSO references of the resources stored in the
  params of `job` that `profile-id` can still reach. A resource that no
  longer exists, or moved to a team the profile cannot reach, is skipped
  with no SSO data for its team."
  [cfg profile-id job]
  (case (keyword (:name job))
    :export-binfile
    (let [file-ids (into [] (keep uuid/coerce) (-> job :params :file-ids))
          team-ids (perms/get-team-ids-for-files cfg file-ids :include-deleted? true)]
      (->> file-ids
           (keep (fn [file-id]
                   (when-let [team-id (get team-ids file-id)]
                     (when (or (files/has-read-permissions? cfg profile-id file-id)
                               (some? (perms/get-team-read-permissions cfg profile-id team-id)))
                       {:type    :file
                        :id      file-id
                        :team-id team-id}))))
           vec))

    :import-binfile
    (let [project-id (uuid/coerce (-> job :params :project-id))
          team-id    (when project-id
                       (perms/get-team-id-for-resource cfg [:project project-id] :include-deleted? true))]
      (if (and team-id
               (or (projects/has-read-permissions? cfg profile-id project-id)
                   (some? (perms/get-team-read-permissions cfg profile-id team-id))))
        [{:type    :project
          :id      project-id
          :team-id team-id}]
        []))

    []))

(defn- prepare-job
  "Preparation of get-job and cancel-job: checks that `profile-id` owns the
  job, then resolves the stored resources it reaches. An ownership error
  carries no SSO references."
  [cfg {:keys [::rpc/profile-id id] :as params}]
  (let [job (get-owned-job cfg profile-id id)]
    {:params   params
     :context  nil
     :sso-refs (get-job-params-refs cfg profile-id job)}))

(sv/defmethod ::get-job
  "Read a job the caller created: its state and, once it is over, what it
  produced or why it failed.

  The result of a finished job is the JSON the row holds, decoded with the
  result schema its job-def declares: a job that keys its result by uuid
  (the import resolution) answers with the types it stored, and a job whose
  job-def declares no schema answers with the JSON as it is on disk, where a
  uuid is text and a uuid used as a map key is a keyword. A result that does
  not conform to the declared schema never reaches the column: the substrate
  validates it when the job is completed. The progress and the history of
  the job are not part of the answer: a client that follows a job takes its
  progress from the websocket, and the event log still has no read surface."
  {::doc/added "2.20"
   ::sm/params schema:get-job
   ::rpc/prepare prepare-job
   ::sm/result schema:job-detail}
  [cfg {:keys [::rpc/profile-id] :as params}]
  (get-job-detail cfg profile-id (:id params)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; CANCEL
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private schema:cancel-job
  [:map {:title "cancel-job" :closed true}
   [:id ::sm/uuid]])

(sv/defmethod ::cancel-job
  "Cancel a job the caller created, whether it is still waiting or
  already running.

  A running job stops at its next beat and rolls its work back; a job
  that already finished between the request and the update is answered
  with the state it is in, never an error. Like every other command
  here, a job of another profile is indistinguishable from one that does
  not exist."
  {::doc/added "2.20"
   ::sm/params schema:cancel-job
   ::rpc/prepare prepare-job
   ::sm/result schema:job-summary}
  [cfg {:keys [::rpc/profile-id] :as params}]
  (let [job-id (:id params)]
    (get-owned-job cfg profile-id job-id)
    (jobs/cancel cfg job-id)
    ;; the answer names the outcome of this call, not the collapsed
    ;; user status: a job the caller just cancelled reads "cancelled"
    (assoc (get-job-summary cfg job-id)
           :status (:status (jobs/get-job cfg job-id)))))
