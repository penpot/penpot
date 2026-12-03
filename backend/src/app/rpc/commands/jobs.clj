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
   [app.binfile.common :as bfc]
   [app.binfile.v3 :as bf.v3]
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.export :as export]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.jobs :as jobs]
   [app.jobs.storage :as js]
   [app.loggers.audit :as-alias audit]
   [app.loggers.webhooks :as-alias webhooks]
   [app.nitrate :as nitrate]
   [app.rpc :as-alias rpc]
   [app.rpc.climit :as-alias climit]
   [app.rpc.commands.files :as files]
   [app.rpc.commands.media :as media]
   [app.rpc.commands.projects :as projects]
   [app.rpc.doc :as-alias doc]
   [app.rpc.permissions :as perms]
   [app.rpc.quotes :as quotes]
   [app.storage :as sto]
   [app.tasks.export-binfile :as export-binfile]
   [app.tasks.import-binfile :as import-binfile]
   [app.util.pointer-map :as pmap]
   [app.util.services :as sv]
   [datoteka.fs :as fs]))

(def ^:private schema:create-export-binfile-job
  "The `.penpot` package of the files frozen in the params, produced by
  the backend runner; the caller's params are the public subset of the
  `:export-binfile` job-def params."
  [:map {:title "create-export-binfile-job" :closed true}
   [:params export-binfile/schema:create-params]])

(def ^:private schema:create-export-assets-job
  "The shapes and frames frozen in the params, rendered as image files
  by the external exporter worker; the business params are what the
  `:export-assets` job-def declares.

  `:transient` marks a single-use export (a clipboard image, a plugin
  shape export): the caller consumes the artifact in the same flow and
  never comes back for it, so its row and object live minutes, not the
  user ledger's days."
  [:map {:title "create-export-assets-job" :closed true}
   [:params export/schema:params]
   [:transient {:optional true} ::sm/boolean]])

(def ^:private schema:create-import-binfile-job
  "The `.penpot` package the caller uploaded, imported into a project by
  the backend runner; the business params are what the `:import-binfile`
  job-def declares for creation."
  [:map {:title "create-import-binfile-job" :closed true}
   [:params import-binfile/schema:create-params]
   ;; the package arrives as a chunked upload and never as a path the
   ;; caller names: see `assemble-upload`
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
  the def says nothing), no automatic retry and the expiry of the ledger
  (or the one the caller names, for a single-use job)."
  [cfg job-def name params profile-id & {:keys [resource-id expires-at]}]
  (jobs/submit cfg (cond-> {::jobs/name        name
                            ::jobs/params      params
                            ::jobs/queue       (or (::jobs/queue-name job-def)
                                                   :binfile)
                            ::jobs/profile-id  profile-id
                            ::jobs/max-retries 0
                            ::jobs/expires-at  (or expires-at
                                                   (ct/plus (ct/now)
                                                            (cf/get-jobs-user-ttl)))}
                     (some? resource-id)
                     (assoc ::jobs/resource-id resource-id))))

(def ^:private transient-job-ttl
  "How long a single-use export lives. The legacy tempfile paths these
  flows replace lived ten minutes, and the artifact is downloaded in the
  same flow: nothing reads it later."
  (ct/duration {:minutes 10}))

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

(defn- check-file-permissions
  "The files the job will read, checked before anything is stored: a
  refusal arrives synchronously. The handler checks it again before
  reading, because a permission can be revoked while the job waits.
  This is the binfile flavour: whole files, no share ids."
  [cfg profile-id file-ids]
  (when (empty? file-ids)
    (ex/raise :type :validation
              :code :no-files-to-export
              :hint "expected at least one file to export"))
  (doseq [file-id file-ids]
    (files/check-read-permissions! cfg profile-id file-id)))

(defn- check-items-scope
  "One job renders one batch: every item names the same file, page and
  share (a missing share-id is its own group). The worker groups by
  scale and type and renders each group against the page of its first
  item, so a mixed batch would render objects against the wrong page
  instead of failing. The legacy surface only took one file; refuse
  here, synchronously, the way permissions refuse."
  [items]
  (let [scopes (into #{} (map (juxt :file-id :page-id :share-id)) items)]
    (when (> (count scopes) 1)
      (ex/raise :type :validation
                :code :mixed-export-scope
                :hint "all the items of an export belong to the same file, page and share"))))

(defn- authorize-items
  [cfg profile-id request items]
  (check-items-scope items)
  (let [{:keys [file-id page-id share-id]} (first items)
        permissions (perms/get-file-read-permissions cfg profile-id file-id share-id)
        deny        (fn [] (ex/raise :type :not-found :code :object-not-found :hint "not found"))]
    (when-not (:can-read permissions)
      (deny))
    (when (and (= :share-link (:type permissions))
               (not (contains? (:pages permissions) page-id)))
      (deny))
    (when (contains? cf/flags :admin-console)
      (let [team-id (perms/resolve-team-id cfg {:file-id file-id})
            {:keys [authorized sso]} (nitrate/export-sso-session-authorized? cfg team-id request)]
        (when-not authorized
          (ex/raise :type :authentication
                    :code :nitrate-sso-required
                    :organization-id (:organization-id sso)
                    :team-id team-id
                    :hint "organization SSO authentication required"))))
    (let [file (bfc/get-file cfg file-id :read-only? true)]
      (fdata/with-pointers cfg
        (let [page (get-in file [:data :pages-index page-id])
              page (if (pmap/pointer-map? page) @page page)]
          (when-not (and (some #{page-id} (get-in file [:data :pages]))
                         page
                         (every? #(contains? (:objects page) (:object-id %)) items))
            (deny)))))))

(sv/defmethod ::create-export-binfile-job
  "Create a durable job that exports a set of files as a `.penpot`
   package.

   Its params are `:file-ids`, the set of files to export, and
   `:export-type`, how the libraries of those files are handled: what
   the job-def declares, and nothing more. There is no default for the
   type, because a caller that does not say it would get a package that
   is not the one it asked for.

   The job is created, not run: the caller follows it by its id. The
   read permission of every file is checked here so a refusal arrives
   synchronously, and the handler checks it again before reading."
  {::doc/added "2.20"
   ::webhooks/event? true
   ::sm/params schema:create-export-binfile-job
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

    (check-file-permissions cfg profile-id file-ids)

    (quotes/check! cfg {::quotes/id ::quotes/export-jobs-per-profile
                        ::quotes/profile-id profile-id})

    (let [summary (get-job-summary cfg (submit-job cfg job-def :export-binfile
                                                   params profile-id))
          team-id (single-team-id cfg file-ids)]
      (with-meta summary
        {::audit/props (cond-> {:job-id      (:id summary)
                                :files       (count file-ids)
                                :export-type (d/name (:export-type params))}
                         team-id (assoc :team-id team-id))}))))

(sv/defmethod ::create-export-assets-job
  "Create a durable job that renders shapes and frames as image files.

   Its params freeze the items to render (file, page, object, type,
   scale, name and the optional share id) the way the exporter receives
   them. The work runs on the external exporter worker, which consumes
   the queue the job-def names; the backend ships no runner for it.

   The job is created, not run: the caller follows it by its id. File,
   page, object and SSO authorization are checked before submission."
  {::doc/added "2.20"
   ::webhooks/event? true
   ::sm/params schema:create-export-assets-job
   ::sm/result schema:job-summary}
  [cfg {:keys [::rpc/profile-id] :as envelope}]
  (let [job-def (resolve-job-def cfg :export :export-assets)
        base    (when (-> (meta envelope)
                          (get :app.http/request)
                          (:app.http/trusted-origin))
                  (str (cf/get :public-uri)))
        ;; The RPC validates the closed public schema before the command.
        params  (cond-> (jobs/validate-params job-def (:params envelope))
                  (some? base) (assoc :public-uri base))]

    (authorize-items cfg profile-id (-> envelope meta :app.http/request) (:exports params))

    (quotes/check! cfg {::quotes/id ::quotes/export-jobs-per-profile
                        ::quotes/profile-id profile-id})

    (let [expires-at (when (:transient envelope)
                       (ct/plus (ct/now) transient-job-ttl))
          summary    (get-job-summary cfg (submit-job cfg job-def :export-assets
                                                      params profile-id
                                                      :expires-at expires-at))]
      (with-meta summary
        {::audit/replace-props {:job-id (:id summary)
                                :files  (count (:exports params))}}))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; IMPORT
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- assemble-upload
  "The package the caller uploaded, assembled into a local file that
  belongs to this call.

  The command only takes a chunked upload: a plain file upload would mean
  reading a path the caller named, and the server must never read a file
  it did not write itself."
  [cfg profile-id upload-id]
  (db/tx-run! cfg media/assemble-chunks profile-id upload-id))

(defn- resolve-version
  "The version of the package: what the caller says, or what the header
  of the file says."
  [path version]
  (or version
      (case (bfc/parse-file-format path)
        :binfile-v3 3
        1)))

(sv/defmethod ::create-import-binfile-job
  "Create a durable job that imports a `.penpot` package into a project.

  The package arrives as a chunked upload, which the server assembles
  itself: the command never reads a path the caller names. The package is
  then checked and stored as the resource of the job, so any worker can
  consume it by `resource_id`. The job is created, not run, and the caller
  follows it by its id."
  {::doc/added "2.20"
   ::webhooks/event? true
   ::sm/params schema:create-import-binfile-job
   ::sm/result schema:job-summary
   ;; assembling the upload and storing the package happens here, in the
   ;; request: the same limit the legacy import command declares
   ::climit/id [[:create-import-binfile-job/by-profile ::rpc/profile-id]
                [:create-import-binfile-job/global]]}
  [cfg {:keys [::rpc/profile-id] :as envelope}]
  (let [job-def    (resolve-job-def cfg :import :import-binfile)
        ;; the RPC layer decoded the params against the create schema
        ;; before the command ran
        given      (:params envelope)
        project-id (:project-id given)]

    ;; the edition permission is checked here so a refusal arrives
    ;; synchronously and before the upload is assembled; the handler
    ;; checks it again before writing
    (projects/check-edition-permissions! cfg profile-id project-id)

    (quotes/check! cfg {::quotes/id ::quotes/import-jobs-per-profile
                        ::quotes/profile-id profile-id})

    ;; the shape of what the caller sent is checked before the upload
    ;; is assembled: the version is known good here (the create schema
    ;; rejects one out of range, and the caller may omit it), so the
    ;; merged map below only adds what the package says
    (jobs/validate-params job-def (assoc given :version (or (:version given) 1)))

    (let [file (assemble-upload cfg profile-id (:upload-id envelope))
          path (:path file)]

      ;; everything that happens once the upload is on disk belongs to
      ;; this try: a failure anywhere in it must not leave the temporary
      ;; file behind
      ;;
      ;; the version and the manifest metadata are resolved here, in the
      ;; command, and not in the job: only the creation path reads the
      ;; package, and the job keeps what the audit will show
      (try
        (let [version  (resolve-version path (:version given))
              manifest (when (= 3 version)
                         (bf.v3/get-manifest cfg path))
              ;; the manifest may name the tool that produced the package
              ;; with either spelling: resolve it once, for the params and
              ;; for the audit
              referer  (or (:referer manifest) (:refer manifest))
              params   (cond-> (assoc given :version version)
                         manifest
                         (assoc :generated-by (:generated-by manifest)
                                :referer referer))]

          ;; the params are complete here: the version came from the
          ;; caller or from the package, and the manifest filled the audit
          (jobs/validate-params job-def params)

          (let [staged (js/put-resource cfg profile-id
                                        {:content  (sto/content path)
                                         :filename "package.penpot"
                                         :mtype    "application/zip"})]
            (try
              (let [{:keys [summary team-id]}
                    (db/tx-run! cfg
                                (fn [tx-cfg]
                                  (let [project (projects/get-project-for-update tx-cfg project-id)
                                        _       (projects/check-edition-permissions! tx-cfg profile-id project-id)
                                        team-id (:team-id project)
                                        params  (assoc params :team-id team-id)
                                        job-id  (submit-job tx-cfg job-def :import-binfile params profile-id
                                                            :resource-id (:resource-id staged))]
                                    {:summary (get-job-summary tx-cfg job-id)
                                     :team-id team-id})))]
                (with-meta summary
                  {::audit/props {:job-id      (:id summary)
                                  :team-id     team-id
                                  :generated-by (:generated-by manifest)
                                  :referer      referer}}))

              (catch Throwable cause
                ;; the job never came to own the package, so it must not be
                ;; left for the storage GC to find late
                (js/release-resource cfg (:resource-id staged))
                (throw cause)))))

        (finally
          ;; the assembled file belongs to this call: the package is
          ;; already in storage by the time we get here, or the creation
          ;; failed and it is of no use to anyone
          (fs/delete path))))))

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

(defn- get-job-detail
  "The job the caller owns, as the answer of `get-job`. A job that does
  not exist and a job of another profile get the same answer: the caller
  cannot tell them apart."
  [cfg profile-id job-id]
  (let [job (jobs/get-job cfg job-id)]
    (when-not (and (some? job) (= profile-id (:profile-id job)))
      (ex/raise :type :not-found
                :code :job-not-found
                :hint "the job does not exist or belongs to another profile"
                :job-id job-id))
    (cond-> {:id         (:id job)
             :status     (jobs/get-user-status (:status job))
             :name       (:name job)
             :created-at (:created-at job)
             :expires-at (:expires-at job)}
      (some? (:result job))
      (assoc :result (:result job))

      (some? (:error job))
      (assoc :error (jobs/decode-job-error (:error job))))))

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
   ::sm/result schema:job-summary}
  [cfg {:keys [::rpc/profile-id] :as params}]
  (let [job-id (:id params)
        job    (jobs/get-job cfg job-id)]
    (when-not (and (some? job) (= profile-id (:profile-id job)))
      (ex/raise :type :not-found
                :code :job-not-found
                :hint "the job does not exist or belongs to another profile"
                :job-id job-id))
    (jobs/cancel cfg job-id)
    ;; the answer names the outcome of this call, not the collapsed
    ;; user status: a job the caller just cancelled reads "cancelled"
    (assoc (get-job-summary cfg job-id)
           :status (:status (jobs/get-job cfg job-id)))))
