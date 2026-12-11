;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.import-binfile
  "The `:import-binfile` job imports a resource or an owned upload session
  into the project frozen in its params."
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
   [app.jobs :as jobs]
   [app.jobs.storage :as js]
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
   [integrant.core :as ig])
  (:import java.sql.SQLException))

(def schema:params
  "Business params of an import: where the package goes, its name, the
  optional format version, upload session and manifest metadata kept for audit.
  Legacy jobs carry their input in the job resource instead."
  [:map {:title "import-binfile-params" :closed true}
   [:project-id   ::sm/uuid]
   [:team-id      {:optional true} ::sm/uuid]
   [:name         [:or [:string {:max 250}]
                   [:map-of ::sm/uuid [:string {:max 250}]]]]
   [:version      {:optional true} [:enum 1 3]]
   [:upload-id    {:optional true} ::sm/uuid]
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

(defn- lock-job-owner
  [{:keys [::db/conn]} {:keys [id profile-id]}]
  (when-not (uuid? profile-id)
    (ex/raise :type :not-found :code :job-owner-unavailable
              ::wrk/non-retryable true))
  (let [profile (try
                  (db/exec-one! conn ["SELECT id FROM profile WHERE id = ? FOR KEY SHARE NOWAIT" profile-id])
                  (catch SQLException cause
                    (if (= "55P03" (.getSQLState cause))
                      (throw (ex-info "job owner is busy"
                                      {:type ::wrk/retry :strategy ::wrk/noop :code :job-owner-busy}
                                      cause))
                      (throw cause))))
        job     (db/exec-one! conn ["SELECT profile_id FROM job WHERE id = ?" id])]
    (when-not (and profile (= profile-id (:profile-id job)))
      (ex/raise :type :not-found :code :job-owner-unavailable
                ::wrk/non-retryable true))))

(defn- touch-project
  "Mark the destination project as modified.

  An import adds files, and the triggers of the schema only touch the
  project on an update, so a project that just received files keeps its
  old date and stays where it was in the list."
  [cfg project-id]
  (db/update! cfg :project
              {:modified-at (ct/now)}
              {:id project-id}
              {::db/return-keys false}))

(defn- import-files
  "Run the core inside a transaction, so a cancellation detected between
  units rolls the whole import back, and check the result against its
  schema inside that same transaction: a result the contract does not
  accept rolls the import back instead of leaving half of a file
  imported."
  [cfg context params input]
  (let [profile-id (:profile-id context)
        project-id (:project-id params)]
    (db/tx-run! cfg (fn [tx-cfg]
                      (let [project (projects/get-project-for-update tx-cfg project-id)
                            _       (bfj/check-active tx-cfg context)
                            _       (projects/check-edition-permissions! tx-cfg profile-id project-id)
                            team    (teams/get-team tx-cfg :profile-id profile-id
                                                    :project-id project-id)]
                        (bfc/check-import-team (:team-id params) (:team-id project))
                        ;; the core joins this transaction: it is the one
                        ;; that decides whether the whole import is kept or
                        ;; rolled back
                        (-> (bfc/import-cfg tx-cfg {:profile-id profile-id
                                                    :project-id project-id
                                                    :team       team
                                                    :name       (:name params)
                                                    :input      input})
                            (bfj/check-active context)
                            (bfj/run context
                                     (fn [cfg]
                                       (let [result (case (int (:version params))
                                                      1 (bf.v1/import-files! cfg)
                                                      3 (bf.v3/import-files! cfg)
                                                      (ex/raise :type :validation
                                                                :code :unsupported-version
                                                                :hint "unsupported binfile version"
                                                                :version (:version params)))]
                                         (touch-project cfg project-id)
                                         result)))
                            (assoc :name (:name params))
                            (assoc :version (:version params))
                            (check-result)
                            (as-> result {:team team :result result})))))))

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
    (when-not (:profile-id job)
      (js/release-input cfg job))
    (audit/submit cfg {:type             "command"
                       :name             "import-binfile"
                       :profile-id       (or (:profile-id job) uuid/zero)
                       :props            (d/without-nils props)
                       :context          {:triggered-by "import-binfile-job"}
                       ::webhooks/event? true})))

(defn- submit-file-created-events
  "The imported files get no event from their own command, so emit one per
  file inside a single transaction, as the legacy RPC does."
  [cfg context team file-ids]
  (let [params {::rpc/profile-id (:profile-id context)}]
    (db/tx-run! cfg (fn [cfg]
                      (doseq [file-id file-ids]
                        (audit/submit-file-created-event cfg params file-id
                                                         {:team-id (:id team)}))))))

(def ^:private valid-audit-text?
  (sm/validator [::sm/text {:max 250}]))

(defn- persist-preparation
  "Persist discovered audit fields only while the job is active. The
  conditional update serializes with the terminal transition and hook."
  [cfg context metadata]
  (let [updated (db/exec-one! (::db/pool cfg)
                              ["UPDATE job SET params = params || ?::jsonb
                                 WHERE id = ? AND status IN ('new', 'scheduled', 'running', 'retry')
                                 RETURNING id"
                               (db/json metadata) (:id context)])]
    (when-not updated
      (bfj/check-active (db/own-transaction cfg) context))))

(defn- prepare-upload
  [cfg context params]
  (let [check (fn []
                (bfj/check-active (db/own-transaction cfg) context)
                (jobs/heartbeat cfg :job-id (:id context)))
        path  (volatile! nil)]
    (try
      (check)
      (let [input    (:path (db/tx-run! cfg media/assemble-chunks
                                        (:profile-id context) (:upload-id params)
                                        check #(vreset! path %)))
            _        (check)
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
            _        (persist-preparation cfg context {:version version})
            _        (check)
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
        (when (and @path (fs/exists? @path))
          (fs/delete @path))
        (throw cause)))))

(defn execute-import
  "Plain handler, importable and testable without integrant.

  The edition permission is checked again here, and not only when the job
  was created: it can be revoked while the job waits in its queue. The
  substrate checks the result again when the job is completed, which is
  the only net for a job that does not validate its own result.

  A completed import submits a `create-file` event per file it created.
  The terminal hook submits the import outcome.

  A legacy resource is released after the run. An upload session is
  consumed in a separate transaction before parsing; its chunks remain
  eligible for the normal upload GC. Owner lock contention before either
  input is loaded leaves it available for retry. Both paths delete the local
  copy."
  [cfg context params]
  (let [input (volatile! nil)]
    (try
      (let [{:keys [team result]}
            (db/tx-run! (db/own-transaction cfg)
                        (fn [tx-cfg]
                          (bfc/set-transaction-idle-timeout tx-cfg)
                          (lock-job-owner tx-cfg context)
                          (let [[path params] (if (:upload-id params)
                                                (prepare-upload (db/own-transaction cfg) context params)
                                                [(js/load-input cfg context) params])]
                            (vreset! input path)
                            (import-files tx-cfg context params path))))]
        (submit-file-created-events (db/own-transaction cfg) context team (:file-ids result))
        result)
      (finally
        (when @input
          (fs/delete @input)
          (when-not (:upload-id params)
            (js/release-input cfg context)))))))

(defmethod ig/assert-key ::job-def
  [_ params]
  (assert (db/pool? (::db/pool params)) "expected a valid database pool")
  (assert (sto/valid-storage? (::sto/storage params)) "expected valid storage to be provided")
  (assert (mtx/metrics? (::mtx/metrics params)) "expected valid metrics"))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name          :import-binfile
   ::jobs/family        :import
   ::jobs/resource-role :input
   ::jobs/schema        schema:params
   ::jobs/handler       (fn [context params]
                          (execute-import cfg context params))
   ::jobs/on-terminal   (fn [tx-cfg job]
                          (submit-import-event (cond-> tx-cfg
                                                 (::sto/storage cfg)
                                                 (assoc ::sto/storage (::sto/storage cfg)))
                                               job))
   ::jobs/decoder       (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator     (sm/validator schema:params)
   ;; The resolution is keyed by file id: without the result schema the
   ;; keys come back as keywords and the dashboard wizard can no longer
   ;; match them with the file ids it holds. The substrate compiles the
   ;; decoder from it and checks the result against it before storing it.
   ::jobs/result-schema schema:result})
