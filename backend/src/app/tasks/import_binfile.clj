;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.import-binfile
  "Import a package submitted through `create-import-binfile-job`.
  Check the job owner, assemble the owner's upload into a temporary file
  and consume the session in a separate transaction before parsing. Detect
  the format if omitted, check that it is enabled and save the version
  and available v3 manifest fields for audit.

  Lock the destination project, recheck edit permission and verify that
  the project still belongs to the recorded team when supplied. Run the
  v1 or v3 importer with the requested names and progress reporting.
  Validate the new file IDs and any library resolution, check the attempt
  and update the project timestamp before committing the files.

  Emit `create-file` events after that commit. The terminal hook records
  the import outcome separately, so a later failure cannot undo the files.
  Neither the consumed upload nor the import is safe to replay. Remove the
  temporary input on exit, including preparation failures."
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.jobs :as bfj]
   [app.binfile.v1 :as bf.v1]
   [app.binfile.v3 :as bf.v3]
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.file-lifecycle :as lifecycle]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.loggers.webhooks :as-alias webhooks]
   [app.metrics :as mtx]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.media :as media]
   [app.rpc.commands.projects :as projects]
   [app.rpc.commands.teams :as teams]
   [app.storage :as sto]
   [app.worker :as-alias wrk]
   [datoteka.fs :as fs]
   [integrant.core :as ig]))

(def schema:params
  "An import requires an upload session ID, a project and a name. The
  worker detects the version when absent and records manifest metadata
  for audit. Older jobs may lack the destination team ID."
  [:map {:title "import-binfile-params" :closed true}
   [:project-id   ::sm/uuid]
   [:team-id      {:optional true} ::sm/uuid]
   [:name         [:or [:string {:max 250}]
                   [:map-of ::sm/uuid [:string {:max 250}]]]]
   [:version      {:optional true} [:enum 1 3]]
   [:upload-id    ::sm/uuid]
   [:generated-by {:optional true} [:maybe ::sm/text]]
   [:referer      {:optional true} [:maybe ::sm/text]]])

(def schema:create-params
  "The business params of an import as the creation command receives
  them: where the package goes and its name. The version is optional;
  the worker detects it from the package header when absent. Manifest
  metadata is never sent by the caller."
  [:map {:title "import-binfile-create-params" :closed true}
   [:project-id ::sm/uuid]
   [:name       [:or [:string {:max 250}]
                 [:map-of ::sm/uuid [:string {:max 250}]]]]
   [:version    {:optional true} [:enum 1 3]]])

(def schema:candidate
  "A library of the instance whose slugified name matches the one the package
  used and is therefore offered to the user as a replacement."
  [:map
   [:id           ::sm/uuid]
   [:name         :string]
   [:project-id   ::sm/uuid]
   [:project-name :string]])

(def schema:done-entry
  "A library of the package that was linked while it was read."
  [:map
   [:id        ::sm/uuid]
   [:name      :string]
   [:linked-to ::sm/uuid]])

(def schema:pending-entry
  "A library of the package that needs the user to choose a replacement:
  candidates are the libraries of the instance with the same slugified name
  (`bfc/find-shared-files-by-slug`)."
  [:map
   [:id         ::sm/uuid]
   [:name       :string]
   [:candidates [:vector schema:candidate]]])

(def schema:resolution-entry
  "The libraries one imported file uses, split in the ones already linked
  and the ones pending resolution."
  [:map
   [:id      ::sm/uuid]
   [:name    :string]
   [:done    [:vector schema:done-entry]]
   [:pending [:vector schema:pending-entry]]])

(def schema:resolution
  "The resolution of every imported file, keyed by its new file id. The key
  is a uuid, so the map needs this schema to come back typed: the result
  column is plain JSON, and without a decoder every key of the map would be
  read back as a keyword."
  [:map-of ::sm/uuid schema:resolution-entry])

(def schema:result
  "What the job stores when the import succeeds: the files it created and
  how the libraries of the package were resolved."
  [:map {:title "import-binfile-result" :closed true}
   [:file-ids   [:vector ::sm/uuid]]
   [:resolution {:optional true} schema:resolution]
   [:name       [:or [:string {:max 250}]
                 [:map-of ::sm/uuid [:string {:max 250}]]]]
   [:version    [:enum 1 3]]])

(def ^:private check-result
  (sm/check-fn schema:result
               :hint "invalid result of an import job"
               :type :validation
               :code :invalid-result))

(defn- check-job-owner
  "Reject a detached job before consuming its upload. This is a point-in-time
  check, not a profile lock: the job can still lose its owner during import,
  in which case completion cannot publish the result."
  [cfg {:keys [id profile-id]}]
  ;; The foreign key guarantees the profile exists while it is associated.
  (when-not (and (uuid? profile-id)
                 (= profile-id
                    (jobs/get-job-owner-id cfg id)))
    (ex/raise :type :not-found :code :job-owner-unavailable
              ::wrk/non-retryable true)))

(defn- touch-project
  "Mark the destination project as modified.

  An import adds files, and the triggers of the schema only touch the
  project on an update, so a project that just received files keeps its
  old date and stays where it was in the list."
  [cfg project-id]
  (lifecycle/update-project-modified-at cfg project-id (ct/now)))

(defn- import-package
  "Select the reader for the version accepted during preparation. Reject
  unsupported versions rather than interpreting them as legacy packages."
  [cfg version]
  (case (int version)
    1 (bf.v1/import-files! cfg)
    3 (bf.v3/import-files! cfg)
    (ex/raise :type :validation
              :code :unsupported-version
              :hint "unsupported binfile version"
              :version version)))

(defn- import-files
  "Hold the destination project lock from permission and team checks
  through insertion so a concurrent move cannot redirect the import.
  Validate the result and protect the attempt in the caller's transaction:
  a detected cancellation or invalid result must roll back the file writes
  rather than leave files the caller cannot identify."
  [cfg context params input]
  (let [job-id     (:id context)
        profile-id (:profile-id context)
        project-id (:project-id params)
        project    (projects/get-project-for-update cfg project-id)
        _          (when job-id (bfj/check-active cfg context))
        _          (projects/check-edition-permissions! cfg profile-id project-id)
        team       (teams/get-team cfg :profile-id profile-id :project-id project-id)]
    (bfc/check-import-team (:team-id params) (:team-id project))
    (let [version    (:version params)
          import-cfg (bfc/import-cfg cfg {:profile-id profile-id
                                          :project-id project-id
                                          :team       team
                                          :name       (:name params)
                                          :input      input})
          run        #(import-package % version)
          result     (if job-id
                       (bfj/run (bfj/check-active import-cfg context) context run)
                       (run import-cfg))
          result     (-> result
                         (assoc :name (:name params) :version version)
                         (check-result))]
      ;; Leave the job row available for lease renewal while the reader runs.
      (when job-id
        (jobs/protect-attempt cfg job-id))
      (touch-project cfg project-id)
      {:team team :result result})))

(defn- submit-import-event
  "Submit the `import-binfile` audit event with the outcome of the job.

  The event shares the terminal transition's transaction. The job runs
  outside any request, so the event carries no request context."
  [cfg {:keys [params status result] :as job}]
  (let [{:keys [project-id team-id name version generated-by referer]} params
        ;; Fallback for older jobs without a team-id; remove in 2.21.0.
        team-id  (or team-id (:team-id (db/get* cfg :project {:id project-id})))
        file-ids (:file-ids result)
        props    (cond-> {:project-id   project-id
                          :name         name
                          :version      version
                          :generated-by generated-by
                          :referer      referer
                          :job-id       (:id job)
                          :team-id      team-id
                          :status       status}
                   (= status "completed")
                   (assoc :file-ids file-ids :file-count (count file-ids)))]
    (audit/submit cfg {:type             "command"
                       :name             "import-binfile"
                       :profile-id       (or (:profile-id job) uuid/zero)
                       :props            (d/without-nils props)
                       :context          {:triggered-by "import-binfile-job"}
                       ::webhooks/event? true})))

(defn- submit-file-created-events
  "Import bypasses the file creation RPC. Emit its per-file events together
  after the files commit, using the destination team from the import rather
  than looking it up again after a possible project move."
  [cfg context team file-ids]
  (let [params {::rpc/profile-id (:profile-id context)}]
    (db/tx-run! cfg (fn [cfg]
                      (doseq [file-id file-ids]
                        (audit/submit-file-created-event cfg params file-id
                                                         {:team-id (:id team)}))))))

(def ^:private valid-audit-text?
  (sm/validator [::sm/text {:max 250}]))

(def ^:private sql:merge-job-metadata
  "Preserve submission parameters while recording discoveries for
  terminal audit, even if the import later rolls back."
  "UPDATE job SET params = params || ?::jsonb WHERE id = ?")

(defn- persist-preparation
  "Merge discovered fields into the stored params so the terminal audit
  hook can read them even if parsing later fails. Commit independently of
  file creation, but never let a stale attempt overwrite job metadata."
  [cfg context metadata]
  (when-let [job-id (:id context)]
    (db/tx-run! (db/own-transaction cfg)
                (fn [tx-cfg]
                  (jobs/protect-attempt tx-cfg job-id)
                  (db/exec-one! tx-cfg
                                [sql:merge-job-metadata (db/json metadata) job-id])))
    nil))

(defn- prepare-upload
  "Return the assembled path and enriched params. Consume the owned upload
  only after assembly and an attempt check. Record the accepted version
  before reading the manifest so even a rejected manifest has a version
  for audit. On failure remove the temporary file here: the caller has
  not yet received its path."
  [cfg context params]
  (let [job-id      (:id context)
        profile-id  (:profile-id context)
        upload-id   (:upload-id params)
        check       #(when job-id (bfj/check-active cfg context))
        signal      #(when job-id (jobs/heartbeat cfg :job-id job-id))
        first-chunk (volatile! true)
        on-chunk    (fn []
                      (check)
                      ;; Only a previous completed read counts as progress.
                      (if @first-chunk
                        (vreset! first-chunk false)
                        (signal)))
        _           (check)
        chunks      (db/tx-run! cfg media/validate-upload-session profile-id upload-id)
        input       (try
                      (:path (media/assemble-upload-chunks cfg chunks on-chunk))
                      (catch Exception cause
                        (ex/rethrow-interruption cause)
                        ;; Cancellation can retire the upload during a read.
                        (check)
                        (throw cause)))]
    (try
      (try
        (db/tx-run! cfg
                    (fn [{:keys [::db/conn] :as tx-cfg}]
                      ;; Terminal transitions also lock the upload before the job.
                      (when-not (= chunks (media/validate-upload-session tx-cfg profile-id upload-id))
                        (ex/raise :type :validation :code :upload-session-changed
                                  :hint "upload chunks changed during assembly"))
                      (when job-id
                        (jobs/protect-attempt tx-cfg job-id))
                      (media/consume-upload-session conn profile-id upload-id)))
        (catch clojure.lang.ExceptionInfo cause
          ;; Cancellation can remove the session during the last successful
          ;; read. Check the attempt only after the session transaction ends.
          (let [{:keys [code table]} (ex-data cause)]
            (when (and (= :object-not-found code) (= :upload-session table))
              (check)))
          (throw cause)))
      (let [_        (check)
            _        (signal)
            version  (try
                       (or (:version params)
                           (case (bfc/parse-file-format input)
                             :binfile-v3 3
                             1))
                       (catch Throwable cause
                         (throw (ex-info "invalid binfile package"
                                         {:type :validation :code :invalid-binfile
                                          :hint "invalid binfile package"}
                                         cause))))
            _        (bfc/check-import-version version)
            _        (persist-preparation cfg context {:version version})
            _        (check)
            _        (signal)
            manifest (when (= version 3)
                       (try
                         (bf.v3/get-manifest cfg input)
                         (catch Throwable cause
                           (let [{:keys [type code max]} (ex-data cause)]
                             (if (and (= type :validation)
                                      (contains? #{:binfile-text-entry-too-large
                                                   :binfile-text-total-too-large
                                                   :binfile-binary-entry-too-large
                                                   :too-many-zip-entries} code))
                               (throw (ex-info "binfile import limit exceeded"
                                               (cond-> {:type :validation
                                                        :code code
                                                        :hint "binfile import limit exceeded"}
                                                 (number? max) (assoc :max max))
                                               cause))
                               (throw (ex-info "invalid binfile package"
                                               {:type :validation :code :invalid-binfile
                                                :hint "invalid binfile package"}
                                               cause)))))))
            _        (check)
            referer  (or (:referer manifest) (:refer manifest))
            metadata (cond-> {:version version}
                       (valid-audit-text? (:generated-by manifest))
                       (assoc :generated-by (:generated-by manifest))
                       (valid-audit-text? referer)
                       (assoc :referer referer))]
        (persist-preparation cfg context metadata)
        [input (merge params metadata)])
      (catch Throwable cause
        (fs/delete input)
        (throw cause)))))

(defn execute
  "Return the validated import result after recording file creation events.
  Upload consumption commits before parsing, and file creation commits
  before those events. A failure here can therefore leave a consumed
  upload or even committed files; retrying the whole handler is unsafe.
  Always discard the local copy and leave chunk reclamation to upload GC."
  [cfg context params]
  (let [cfg            (db/own-transaction cfg)
        _              (when (:id context) (check-job-owner cfg context))
        [input params] (prepare-upload cfg context params)]
    (try
      (let [{:keys [team result]}
            (db/tx-run! cfg
                        (fn [tx-cfg]
                          (bfc/set-transaction-idle-timeout tx-cfg)
                          (import-files tx-cfg context params input)))]
        (submit-file-created-events cfg context team (:file-ids result))
        result)
      (finally
        (fs/delete input)))))

(defmethod ig/assert-key ::job-def
  [_ params]
  (assert (db/pool? (::db/pool params)) "expected a valid database pool")
  (assert (sto/valid-storage? (::sto/storage params)) "expected valid storage to be provided")
  (assert (mtx/metrics? (::mtx/metrics params)) "expected valid metrics"))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name          :import-binfile
   ::jobs/family        :import
   ::jobs/schema        schema:params
   ::jobs/handler       (fn [context params]
                          (execute cfg context params))
   ::jobs/on-terminal   submit-import-event
   ::jobs/decoder       (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator     (sm/validator schema:params)
   ;; The resolution is keyed by file id: without the result schema the
   ;; keys come back as keywords and the dashboard wizard can no longer
   ;; match them with the file ids it holds. The substrate compiles the
   ;; decoder from it and checks the result against it before storing it.
   ::jobs/result-schema schema:result})
