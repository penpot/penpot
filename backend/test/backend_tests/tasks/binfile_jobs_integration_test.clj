;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.tasks.binfile-jobs-integration-test
  "The command creates the job, the runner claims it from its PostgreSQL
  queue, and the ledger records what the runner produced or consumed."
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.jobs :as bfj]
   [app.binfile.v3 :as v3]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.jobs.storage :as js]
   [app.loggers.audit :as audit]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.media :as media]
   [app.storage :as sto]
   [app.storage.tmp :as tmp]
   [app.tasks.import-binfile :as import-binfile]
   [app.worker :as wrk]
   [app.worker.runner :as wrkr]
   [backend-tests.helpers :as th]
   [clojure.java.io :as jio]
   [clojure.test :as t]
   [datoteka.fs :as fs]
   [datoteka.io :as io]
   [integrant.core :as ig]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each (th/serial th/database-reset th/clean-storage))

(def ^:private fixture
  "A real penpot export, the same fixture the binfile tests read."
  "backend_tests/test_files/svg-attrs-camel-case.penpot")

(defn- get-storage
  []
  (assoc (:app.storage/storage th/*system*) ::sto/backend :fs))

(defn- import-fixture!
  "A file in the default project of the profile, imported from the
  fixture through the core."
  [profile]
  (-> th/*system*
      (assoc ::bfc/project-id (:default-project-id profile))
      (assoc ::bfc/profile-id (:id profile))
      (assoc ::bfc/team-id (:default-team-id profile))
      (assoc ::bfc/input (-> fixture io/resource jio/file))
      (v3/import-files!)))

(defn- upload-chunked!
  "Upload the fixture as a single chunk and return the session id."
  [profile]
  (let [source     (-> fixture io/resource jio/file)
        session-id (-> (th/command! {::th/type       :create-upload-session
                                     ::rpc/profile-id (:id profile)
                                     :total-chunks  1})
                       :result :session-id)
        out        (th/multipart-command! {::th/type        :upload-chunk
                                           ::rpc/profile-id (:id profile)
                                           :session-id    session-id
                                           :index         0
                                           :content       {:filename "package.penpot"
                                                           :path     (th/tempfile fixture)
                                                           :mtype    "application/zip"
                                                           :size     (.length source)}})]
    (t/is (nil? (:error out)))
    session-id))

(defn- with-runner
  [queue f]
  (let [cfg    (assoc th/*system* ::wrk/tenant (cf/get :tenant) ::wrk/queues {queue 1})
        system (ig/init {::wrk/runners cfg})]
    (try
      (f)
      (finally
        (ig/halt! system)))))

(defn- run-jobs
  "Start the binfile runner and wait for the requested jobs' terminal commits."
  [job-id & more]
  (th/run-binfile-jobs (cons job-id more)))

(defn- claim-binfile
  [job-id]
  (let [job (th/claim-job th/*system* job-id)]
    (assert (= job-id (:id job)) "expected to claim the binfile job")
    job))

(defn- run-claimed
  "Run a manually claimed job to test deterministic races at SQL boundaries."
  [job-id]
  (#'wrkr/run-job th/*system* (claim-binfile job-id) {:heartbeat-sink (constantly true)}))

(defn- job-row
  [job-id]
  (-> (th/db-get :job {:id job-id})
      (update :result #(cond-> % (db/pgobject? %) db/decode-json-pgobject))
      (update :error jobs/decode-job-error)))

(defn- project-files
  [project-id]
  (th/db-exec! ["SELECT id FROM file WHERE project_id = ? AND deleted_at IS NULL"
                project-id]))

(defn- download
  "The artifact as a local file, as a client would fetch it."
  [resource-id]
  (let [object (sto/get-object (get-storage) resource-id)
        path   (tmp/tempfile* :suffix ".penpot")]
    (with-open [out (io/output-stream path)]
      (io/copy (sto/get-object-data (get-storage) object) out))
    path))

(defn- create-export-binfile-job
  [profile file-ids]
  (th/command! {::th/type       :create-export-binfile-job
                ::rpc/profile-id (:id profile)
                :params         {:file-ids    file-ids
                                 :export-type :detach-libraries}}))

(defn- create-import-binfile-job
  [profile project-id]
  (th/command! {::th/type       :create-import-binfile-job
                ::rpc/profile-id (:id profile)
                :params         {:project-id project-id
                                 :name       "imported"}
                :upload-id      (upload-chunked! profile)}))

(t/deftest export-job-keeps-the-request-public-uri-in-the-runner
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        out     (binding [cf/config (assoc cf/config
                                           :public-uri "https://canonical.example.com/penpot"
                                           :trusted-origins #{"https://alt.example.com"})]
                  (th/command-through-middleware
                   {::th/type       :create-export-binfile-job
                    ::rpc/profile-id (:id profile)
                    :params         {:file-ids #{file-id}
                                     :export-type :detach-libraries}}
                   {:headers {"x-penpot-origin" "https://alt.example.com"}}))
        job-id  (get-in out [:result :id])]
    (t/is (th/success? out))
    (binding [cf/config (assoc cf/config :public-uri "https://worker.example.com/another-path")]
      (run-jobs job-id))
    (let [row (job-row job-id)]
      (t/is (= "completed" (:status row)))
      (t/is (some? (:resource-id row)))
      (t/is (= (str "https://alt.example.com/penpot/assets/by-id/" (:resource-id row))
               (get-in row [:result :resource-uri]))))))

(defn- submit-upload-import
  [profile upload-id]
  (jobs/submit th/*system*
               {::jobs/name :import-binfile
                ::jobs/queue :binfile-processing
                ::jobs/profile-id (:id profile)
                ::jobs/max-retries 0
                ::jobs/params {:project-id (:default-project-id profile)
                               :team-id (:default-team-id profile)
                               :upload-id upload-id
                               :name "imported"}}))

(defn- await-value
  [value]
  (let [result (deref value 15000 ::timeout)]
    (when (= ::timeout result)
      (throw (ex-info "Timed out waiting for concurrent operation" {})))
    result))

(defn- await-blocked
  [pid]
  (let [deadline (+ (System/nanoTime) 10000000000)]
    (loop []
      (cond
        (:blocked (db/exec-one! th/*system*
                                ["SELECT cardinality(pg_blocking_pids(?)) > 0 AS blocked" pid]))
        true
        (< (System/nanoTime) deadline) (recur)
        :else (throw (ex-info "Database operation did not block" {:pid pid}))))))

(defn- check-export-revoked-before-lease-check
  [revoke status kinds]
  (let [profile      (th/create-profile* 1)
        file-id      (first (:file-ids (import-fixture! profile)))
        out          (create-export-binfile-job profile #{file-id})
        job-id       (get-in out [:result :id])
        job          (claim-binfile job-id)
        waiting      (promise)
        allow        (promise)
        entered      (promise)
        check-active jobs/check-active
        path         [::jobs/defs :export-binfile ::jobs/handler]
        handler      (get-in th/*system* path)
        cfg          (assoc-in th/*system* path
                               (fn [context params]
                                 (deliver entered true)
                                 (handler context params)))]
    (with-redefs [jobs/check-active (fn [cfg id]
                                      (when (= id job-id)
                                        (deliver waiting true)
                                        (await-value allow))
                                      (check-active cfg id))]
      (let [worker (future
                     (try
                       (#'wrkr/run-job cfg job)
                       (catch InterruptedException cause cause)))]
        (try
          (await-value waiting)
          (revoke profile job-id)
          (deliver allow true)
          (t/is (instance? InterruptedException (await-value worker)))
          (t/is (not (realized? entered)) "the runner did not enter the export handler")
          (t/is (= status (:status (job-row job-id))))
          (t/is (= kinds (mapv :kind (th/db-exec! ["SELECT kind FROM job_event WHERE job_id = ? ORDER BY id"
                                                   job-id]))))
          (finally
            (deliver allow true)
            (await-value worker)))))))

(t/deftest cancelled-export-does-not-enter-the-handler
  (check-export-revoked-before-lease-check
   (fn [profile job-id]
     (let [out (th/command! {::th/type :cancel-job
                             ::rpc/profile-id (:id profile)
                             :id job-id})]
       (t/is (th/success? out))))
   "cancelled" ["start" "end"]))

(t/deftest expired-export-does-not-enter-the-handler
  (check-export-revoked-before-lease-check
   (fn [_ job-id]
     (th/db-exec! ["UPDATE job SET lease_until = clock_timestamp() - interval '1 second'
                   WHERE id = ?" job-id]))
   "running" ["start"]))

(t/deftest export-job-fails-when-the-storage-probe-fails
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        storage (get-storage)
        source  (jio/file (io/resource "backend_tests/test_files/sample.jpg"))
        content (sto/wrap-with-hash (sto/content source) (sto/calculate-hash source))
        object  (sto/put-object! storage {::sto/content content
                                          :content-type "image/jpeg"
                                          :bucket "file-object-thumbnail"})
        row     (th/create-file-media-object* {:file-id file-id :is-local true
                                               :media-id (:id object)})
        out     (create-export-binfile-job profile #{file-id})
        job-id  (get-in out [:result :id])
        before  (count (th/db-exec! ["SELECT id FROM storage_object"]))]
    (t/is (th/success? out))
    (with-redefs [bfc/get-export-file-media (fn [& _] [row])
                  sto/get-object-by-hash (fn [& _] object)
                  sto/readable-object? (fn [& _] (throw (java.io.IOException. "probe failed")))]
      (run-jobs job-id))
    (let [row (job-row job-id)]
      (t/is (= "failed" (:status row)))
      (t/is (nil? (:resource-id row)))
      (t/is (nil? (:result row)))
      (t/is (= before (count (th/db-exec! ["SELECT id FROM storage_object"])))))
    (t/is (empty? (seq (.list (jio/file tmp/default-tmp-dir)))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; TESTS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest the-export-job-runs-to-completion-in-its-own-queue
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        out     (create-export-binfile-job profile #{file-id})
        job-id  (:id (:result out))]

    (t/is (th/success? out))

    (t/testing "the job waits to be claimed from its queue"
      (t/is (= "new" (:status (jobs/get-job th/*system* job-id)))))

    (t/testing "a runner of another queue does not take it"
      (let [checked (promise)
            claim   jobs/claim]
        (with-redefs [jobs/claim (fn [cfg scope]
                                   (let [job (claim cfg scope)]
                                     (deliver checked job)
                                     job))]
          (with-runner :application
            #(t/is (nil? (await-value checked))))))
      (t/is (= "new" (:status (jobs/get-job th/*system* job-id)))))

    (t/testing "the runner of its queue does"
      (th/with-observed-job-progress job-id #(run-jobs job-id))
      (t/is (= "completed" (:status (jobs/get-job th/*system* job-id)))))

    (let [row (job-row job-id)
          job (:result row)]
      (t/testing "the runner associated the artifact of the completion envelope"
        (t/is (some? (:resource-id row))))

      (t/testing "the result of the job is the descriptor the handler built"
        (t/is (= "export.penpot" (:filename job)))
        (t/is (= "application/zip" (:mtype job)))
        (t/is (pos? (:size job)))
        (t/is (some? (:resource-uri job))))

      (t/testing "and the artifact is the package of those files"
        (t/is (= [file-id]
                 (mapv :id (:files (v3/get-manifest th/*system*
                                                    (download (:resource-id row))))))))

      (t/testing "the artifact belongs to the profile of the job"
        (let [object (sto/get-object (get-storage) (:resource-id row))]
          (t/is (= sto/job-resource-bucket (:bucket (meta object))))
          (t/is (= (:id profile) (:profile-id (meta object))))))

      (t/testing "the runner reached the terminal state through the row"
        (t/is (= "completed" (:status row)))
        (t/is (some? (:completed-at row))))

      (t/testing "the controller stores progress before the terminal event"
        (let [kinds (mapv :kind (th/db-exec! ["SELECT kind FROM job_event WHERE job_id = ? ORDER BY id" job-id]))]
          (t/is (= "start" (first kinds)))
          (t/is (some #{"progress"} kinds))
          (t/is (= "end" (last kinds))))))))

(t/deftest the-import-job-runs-to-completion-in-its-own-queue
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        out        (create-import-binfile-job profile project-id)
        job-id     (:id (:result out))
        job-def    (jobs/get-job-def (::jobs/defs th/*system*) :import-binfile)
        params     (jobs/decode-params job-def (:params (jobs/get-job th/*system* job-id)))
        upload-id  (:upload-id params)]

    (t/is (th/success? out))

    (run-jobs job-id)

    (let [row (job-row job-id)
          job (:result row)]
      (t/testing "the job ends completed"
        (t/is (= "completed" (:status row))))

      (t/testing "the files of the package are in the destination"
        ;; the result is JSON: its ids come back as text, the rows as uuids
        (t/is (= (set (map str (:file-ids job)))
                 (set (map (comp str :id) (project-files project-id))))))

      (t/testing "the result carries the files and their resolution"
        (t/is (pos? (count (:file-ids job))))
        (t/is (= "imported" (:name job))))

      (t/testing "the upload session is consumed"
        (t/is (some? (:deleted-at (th/db-get :upload-session
                                             {:id upload-id}
                                             {::db/remove-deleted false})))))

      (t/testing "the worker detected the version without a job resource"
        (t/is (= 3 (:version job)))
        (t/is (nil? (:resource-id row)))))))

(t/deftest the-import-job-preserves-a-limit-error-through-get-job
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)]
    (doseq [[key code] [[:binfile-import-max-text-entry-size :binfile-text-entry-too-large]
                        [:binfile-import-max-text-total-size :binfile-text-total-too-large]
                        [:binfile-import-max-binary-entry-size :binfile-binary-entry-too-large]
                        [:binfile-import-max-zip-entries :too-many-zip-entries]]]
      (t/testing (str key)
        (let [out    (create-import-binfile-job profile project-id)
              job-id (:id (:result out))]
          (t/is (th/success? out))
          (t/is (= "new" (:status (jobs/get-job th/*system* job-id))))

          ;; Preparation reads the manifest with its own defaults.
          (binding [cf/config (assoc cf/config key 1)]
            (run-jobs job-id))

          (let [out (th/command! {::th/type        :get-job
                                  ::rpc/profile-id (:id profile)
                                  :id              job-id})
                job (:result out)]
            (t/is (th/success? out))
            (t/is (= "failed" (:status job)))
            (t/is (= :validation (get-in job [:error :type])))
            (t/is (= code (get-in job [:error :code])))
            (t/is (= 1 (get-in job [:error :max])))
            (t/is (not (contains? (:error job) :path)))
            (t/is (empty? (project-files project-id)))))))))

(t/deftest upload-manifest-limit-error-is-safe-through-get-job
  (let [profile  (th/create-profile* 1)
        out      (create-import-binfile-job profile (:default-project-id profile))
        job-id   (:id (:result out))
        manifest v3/get-manifest]
    (t/is (th/success? out))
    (with-redefs [v3/get-manifest (fn [cfg path]
                                    (manifest (assoc cfg ::bfc/import-max-text-entry-size 1) path))]
      (run-jobs job-id))
    (let [out   (th/command! {::th/type :get-job
                              ::rpc/profile-id (:id profile)
                              :id job-id})
          error (get-in out [:result :error])]
      (t/is (th/success? out))
      (t/is (= "failed" (get-in out [:result :status])))
      (t/is (= :validation (:type error)))
      (t/is (= :binfile-text-entry-too-large (:code error)))
      (t/is (= 1 (:max error)))
      (t/is (= "binfile import limit exceeded" (:hint error)))
      (t/is (not (contains? error :path)))
      (t/is (empty? (project-files (:default-project-id profile)))))))

(t/deftest import-job-consumes-an-owned-upload
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        upload-id  (upload-chunked! profile)
        job-id     (submit-upload-import profile upload-id)]
    (run-jobs job-id)
    (let [row (job-row job-id)]
      (t/is (= "completed" (:status row)))
      (t/is (= 3 (get-in row [:result :version])))
      (t/is (seq (project-files project-id)))
      (t/is (some? (:deleted-at (th/db-get :upload-session {:id upload-id}
                                           {::db/remove-deleted false})))))))

(t/deftest upload-gc-keeps-an-old-package-during-and-after-import-admission
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        upload-id  (upload-chunked! profile)
        submit     jobs/submit]
    (th/db-update! :upload-session {:created-at (ct/in-past "61m")} {:id upload-id})
    (let [out (with-redefs [jobs/submit
                            (fn [cfg opts]
                              (let [job-id (submit cfg opts)]
                                (when (= :import-binfile (::jobs/name opts))
                                  ;; Admission still holds the upload lock. GC uses its own transaction.
                                  (t/is (= {:processed 0} (th/run-task! :upload-sessions-gc))))
                                job-id))]
                (th/command! {::th/type :create-import-binfile-job
                              ::rpc/profile-id (:id profile)
                              :params {:project-id project-id :name "imported"}
                              :upload-id upload-id}))
          job-id (get-in out [:result :id])]
      (t/is (th/success? out))
      (t/is (= {:processed 0} (th/run-task! :upload-sessions-gc)))
      (run-jobs job-id)
      (t/is (= "completed" (:status (job-row job-id))))
      (t/is (= 1 (count (project-files project-id))))
      (t/is (some? (:deleted-at (th/db-get :upload-session {:id upload-id}
                                           {::db/remove-deleted false})))))))

(t/deftest upload-preparation-and-import-do-not-hold-the-owner-lock
  (let [profile    (th/create-profile* 1)
        profile-id (:id profile)
        upload     (upload-chunked! profile)
        job-id     (submit-upload-import profile upload)
        manifest   v3/get-manifest
        import     v3/import-files!
        lock-owner (fn []
                     (:id (th/db-exec-one! ["SELECT id FROM profile WHERE id = ? FOR UPDATE NOWAIT"
                                            profile-id])))]
    (with-redefs [v3/get-manifest
                  (fn [cfg path]
                    (t/is (some? (:deleted-at (th/db-get :upload-session {:id upload}
                                                         {::db/remove-deleted false}))))
                    (t/is (= profile-id (lock-owner)))
                    (manifest cfg path))
                  v3/import-files! (fn [cfg]
                                     (t/is (= profile-id (lock-owner)))
                                     (import cfg))]
      (run-claimed job-id))
    (t/is (= "completed" (:status (job-row job-id))))
    (t/is (seq (project-files (:default-project-id profile))))))

(defn- resource-import-options
  [profile]
  (let [resource (js/put-resource th/*system* (:id profile)
                                  {:content (sto/content (th/tempfile fixture))
                                   :filename "package.penpot"
                                   :mtype "application/zip"})]
    {::jobs/name        :import-binfile
     ::jobs/queue       :binfile-processing
     ::jobs/profile-id  (:id profile)
     ::jobs/resource-id (:resource-id resource)
     ::jobs/max-retries 0
     ::jobs/params      {:project-id (:default-project-id profile)
                         :team-id (:default-team-id profile)
                         :version 3
                         :name "legacy"}}))

(defn- assert-resource-intact
  [resource-id]
  (let [storage (get-storage)
        object  (sto/get-object storage resource-id)]
    (t/is (some? object))
    (with-open [expected (jio/input-stream (jio/resource fixture))
                actual   (sto/get-object-data storage object)]
      (t/is (java.util.Arrays/equals (.readAllBytes expected) (.readAllBytes actual))))))

(t/deftest a-resource-cannot-replace-the-required-upload-id
  (let [profile (th/create-profile* 1)
        options (resource-import-options profile)
        error   (try
                  (jobs/submit th/*system* options)
                  nil
                  (catch clojure.lang.ExceptionInfo cause cause))]
    (t/is (= {:type :assertion :code :data-validation}
             (select-keys (ex-data error) [:type :code])))
    (t/is (empty? (th/db-query :job {:name "import-binfile"})))
    (assert-resource-intact (::jobs/resource-id options))))

(t/deftest a-missing-upload-does-not-fall-back-to-an-attached-resource
  (let [profile     (th/create-profile* 1)
        options     (resource-import-options profile)
        resource-id (::jobs/resource-id options)
        job-id      (jobs/submit th/*system* (assoc-in options [::jobs/params :upload-id] (uuid/next)))]
    (run-jobs job-id)
    (let [row (job-row job-id)]
      (t/is (= "failed" (:status row)))
      (t/is (= :object-not-found (get-in row [:error :code])))
      (t/is (= resource-id (:resource-id row))))
    (t/is (empty? (project-files (:default-project-id profile))))
    (assert-resource-intact resource-id)))

(t/deftest import-job-rejects-another-profiles-upload
  (let [owner   (th/create-profile* 1)
        other   (th/create-profile* 2)
        upload  (upload-chunked! owner)
        job-id  (submit-upload-import other upload)]
    (run-jobs job-id)
    (t/is (= "failed" (:status (job-row job-id))))
    (t/is (empty? (project-files (:default-project-id other))))
    (t/is (= :object-not-found (get-in (job-row job-id) [:error :code])))
    (let [session (th/db-get :upload-session {:id upload} {::db/remove-deleted false})]
      (t/is (= (:id owner) (:profile-id session)))
      (t/is (nil? (:deleted-at session))))))

(t/deftest aged-upload-remains-usable-before-gc-removes-it
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)]
    (th/db-exec! ["UPDATE upload_session SET created_at = now() - interval '2 hours' WHERE id = ?" upload])
    (let [job-id (submit-upload-import profile upload)]
      (run-jobs job-id)
      (t/is (= "completed" (:status (job-row job-id)))))))

(t/deftest gc-reaped-upload-rejects-a-new-import
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)]
    (th/db-exec! ["UPDATE upload_session SET created_at = now() - interval '2 hours' WHERE id = ?" upload])
    (t/is (= {:processed 1} (th/run-task! :upload-sessions-gc)))
    (let [out (th/command! {::th/type :create-import-binfile-job
                            ::rpc/profile-id (:id profile)
                            :params {:project-id (:default-project-id profile) :name "imported"}
                            :upload-id upload})]
      (t/is (= :not-found (th/ex-type (:error out))))
      (t/is (empty? (th/db-query :job {:name "import-binfile"})))
      (t/is (empty? (project-files (:default-project-id profile)))))))

(t/deftest gc-skips-an-upload-being-assembled
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        entered (promise)
        release (promise)
        read-bytes sto/get-object-bytes]
    (th/db-exec! ["UPDATE upload_session SET created_at = now() - interval '2 hours' WHERE id = ?" upload])
    (with-redefs [sto/get-object-bytes (fn [storage object & args]
                                         (deliver entered true)
                                         (await-value release)
                                         (apply read-bytes storage object args))]
      (let [assembly (future (db/tx-run! th/*system* media/assemble-chunks (:id profile) upload))]
        (try
          (await-value entered)
          (th/run-task! :upload-sessions-gc {})
          (t/is (some? (th/db-get :upload-session {:id upload})))
          (t/is (= 1 (:count (th/db-exec-one! ["SELECT count(*) AS count FROM upload_session_chunk WHERE session_id = ?" upload]))))
          (finally
            (deliver release true)
            (let [result (await-value assembly)]
              (fs/delete (:path result)))))))
    (t/is (some? (:deleted-at (th/db-get :upload-session {:id upload}
                                         {::db/remove-deleted false}))))))

(t/deftest assembly-waits-for-gc-and-rejects-a-reaped-upload
  (let [profile   (th/create-profile* 1)
        upload    (upload-chunked! profile)
        entered   (promise)
        release   (promise)
        pid       (promise)
        touch     sto/touch-released
        validate  media/validate-upload-session]
    (th/db-exec! ["UPDATE upload_session SET created_at = now() - interval '2 hours' WHERE id = ?" upload])
    (with-redefs [sto/touch-released (fn [& args]
                                       (deliver entered true)
                                       (await-value release)
                                       (apply touch args))
                  media/validate-upload-session (fn [cfg & args]
                                                  (deliver pid (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"])))
                                                  (apply validate cfg args))]
      (let [gc (future (th/run-task! :upload-sessions-gc {}))]
        (try
          (await-value entered)
          (let [assembly (future (try
                                   (db/tx-run! th/*system* media/assemble-chunks (:id profile) upload)
                                   (catch Throwable cause cause)))]
            (try
              (t/is (true? (await-blocked (await-value pid))))
              (deliver release true)
              (await-value gc)
              (let [result (await-value assembly)]
                (t/is (instance? Throwable result))
                (t/is (= :not-found (:type (ex-data result)))))
              (finally
                (deliver release true)
                (await-value assembly))))
          (finally
            (deliver release true)
            (await-value gc)))))
    (t/is (nil? (th/db-get :upload-session {:id upload})))))

(t/deftest import-job-fails-when-an-upload-has-already-been-consumed
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        first-id  (submit-upload-import profile upload)
        second-id (submit-upload-import profile upload)]
    (run-jobs first-id second-id)
    (t/is (= #{"completed" "failed"}
             #{(:status (job-row first-id)) (:status (job-row second-id))}))
    (t/is (= 1 (count (project-files (:default-project-id profile)))))))

(t/deftest two-created-import-jobs-share-one-upload-but-only-one-imports
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        upload  (upload-chunked! profile)
        submit  (fn [project-id]
                  (th/command! {::th/type :create-import-binfile-job
                                ::rpc/profile-id (:id profile)
                                :params {:project-id project-id :name "imported"}
                                :upload-id upload}))
        first-out  (submit (:default-project-id profile))
        second-out (submit (:id project))]
    (t/is (th/success? first-out))
    (t/is (th/success? second-out))
    (run-jobs (get-in first-out [:result :id]) (get-in second-out [:result :id]))
    (t/is (= #{"completed" "failed"}
             #{(:status (job-row (:id (:result first-out))))
               (:status (job-row (:id (:result second-out))))}))
    (t/is (= 1 (+ (count (project-files (:default-project-id profile)))
                  (count (project-files (:id project))))))))

(t/deftest upload-import-terminal-event-contains-discovered-metadata
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        job-id  (submit-upload-import profile upload)
        events  (atom [])]
    (with-redefs [audit/submit (fn [_ event] (swap! events conj event))]
      (run-jobs job-id))
    (let [outcomes (filter #(= "import-binfile" (:name %)) @events)
          event    (first outcomes)]
      (t/is (= 1 (count outcomes)))
      (t/is (= (:id profile) (:profile-id event)))
      (t/is (= job-id (get-in event [:props :job-id])))
      (t/is (= (:default-team-id profile) (get-in event [:props :team-id])))
      (t/is (= 3 (get-in event [:props :version])))
      (t/is (= "completed" (get-in event [:props :status])))
      (t/is (pos? (get-in event [:props :file-count]))))))

(t/deftest upload-import-audit-bounds-metadata-and-accepts-legacy-refer
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        job-id  (submit-upload-import profile upload)
        events  (atom [])]
    (with-redefs [v3/get-manifest (fn [_ _] {:generated-by (apply str (repeat 251 "x"))
                                             :refer "legacy-tool"})
                  audit/submit (fn [_ event] (swap! events conj event))]
      (run-jobs job-id))
    (let [outcomes (filter #(= "import-binfile" (:name %)) @events)
          props    (:props (first outcomes))]
      (t/is (= "completed" (:status (job-row job-id))))
      (t/is (= 1 (count outcomes)))
      (t/is (= "legacy-tool" (:referer props)))
      (t/is (nil? (:generated-by props))))))

(t/deftest terminal-job-rejects-late-preparation-metadata
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        job-id  (submit-upload-import profile upload)
        context (jobs/make-context (claim-binfile job-id))
        cfg     (th/get-attempt-cfg th/*system* job-id)]
    (jobs/cancel th/*system* job-id)
    (t/is (thrown? Exception
                   (#'import-binfile/persist-preparation cfg context
                                                         {:version 3 :generated-by "late"})))
    (let [params (:params (jobs/get-job th/*system* job-id))]
      (t/is (nil? (:version params)))
      (t/is (nil? (:generated-by params))))))

(t/deftest preparation-cleans-the-assembled-file-when-session-update-fails
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        job-id  (submit-upload-import profile upload)
        context (jobs/make-context (claim-binfile job-id))
        cfg     (th/get-attempt-cfg th/*system* job-id)
        created (atom nil)
        tempfile tmp/tempfile
        update db/update!]
    (with-redefs [tmp/tempfile (fn [& args]
                                 (let [path (apply tempfile args)]
                                   (reset! created path)
                                   path))
                  db/update! (fn [conn table & args]
                               (if (= table :upload-session)
                                 (throw (ex-info "session update failed" {}))
                                 (apply update conn table args)))]
      (t/is (thrown-with-msg? Exception #"session update failed"
                              (#'import-binfile/prepare-upload cfg context {:upload-id upload})))
      (t/is (some? @created))
      (t/is (not (fs/exists? @created))))))

(t/deftest preparation-cleans-the-assembled-file-when-commit-fails
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        job-id  (submit-upload-import profile upload)
        context (jobs/make-context (claim-binfile job-id))
        cfg     (th/get-attempt-cfg th/*system* job-id)
        created (atom nil)
        tempfile tmp/tempfile
        update db/update!]
    (with-redefs [tmp/tempfile (fn [& args]
                                 (let [path (apply tempfile args)]
                                   (reset! created path)
                                   path))
                  db/update! (fn [conn table & args]
                               (let [result (apply update conn table args)]
                                 (when (= table :upload-session)
                                   (db/exec! conn ["SET CONSTRAINTS ALL DEFERRED"])
                                   (db/exec! conn ["INSERT INTO upload_session_chunk (session_id, chunk_index, object_id) VALUES (?, ?, ?)"
                                                   upload 999 (uuid/next)]))
                                 result))]
      (t/is (thrown? Exception (#'import-binfile/prepare-upload cfg context {:upload-id upload})))
      (t/is (some? @created))
      (t/is (not (fs/exists? @created)))
      (t/is (nil? (:deleted-at (th/db-get :upload-session {:id upload})))))))

(defn- check-terminal-metadata-race
  [transition expected-status]
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        job-id  (submit-upload-import profile upload)
        context (jobs/make-context (claim-binfile job-id))
        cfg     (th/get-attempt-cfg th/*system* job-id)
        entered (promise)
        release (promise)
        pid     (promise)
        events  (atom [])
        protect jobs/protect-attempt]
    (#'import-binfile/persist-preparation cfg context {:version 3 :referer "committed"})
    ;; Capture the writer's connection without replacing the attempt lock.
    (with-redefs [jobs/protect-attempt (fn [tx-cfg id]
                                         (deliver pid (:pid (db/exec-one! tx-cfg ["SELECT pg_backend_pid() AS pid"])))
                                         (protect tx-cfg id))
                  audit/submit (fn [_ event]
                                 (swap! events conj event)
                                 (deliver entered true)
                                 (await-value release))]
      (let [terminal (future (transition cfg job-id))]
        (try
          (await-value entered)
          (let [writer (future (try
                                 (#'import-binfile/persist-preparation cfg context {:generated-by "late"})
                                 (catch Throwable cause cause)))]
            (try
              (t/is (true? (await-blocked (await-value pid))))
              (deliver release true)
              (t/is (pos? (await-value terminal)))
              (t/is (instance? InterruptedException (await-value writer)))
              (finally
                (deliver release true)
                (await-value writer))))
          (finally
            (deliver release true)
            (await-value terminal)))))
    (let [outcomes (filter #(= "import-binfile" (:name %)) @events)
          props    (:props (first outcomes))
          params   (:params (jobs/get-job th/*system* job-id))]
      (t/is (= 1 (count outcomes)))
      (t/is (= (:id profile) (:profile-id (first outcomes))))
      (t/is (= job-id (:job-id props)))
      (t/is (= (:default-team-id profile) (:team-id props)))
      (t/is (= expected-status (:status props)))
      (t/is (= 3 (:version props)))
      (t/is (= "committed" (:referer props)))
      (t/is (nil? (:generated-by props)))
      (t/is (nil? (:generated-by params))))))

(t/deftest cancelled-transition-wins-against-late-metadata
  (check-terminal-metadata-race jobs/cancel "cancelled"))

(t/deftest failed-transition-wins-against-late-metadata
  (check-terminal-metadata-race
   (fn [cfg id]
     (jobs/fail cfg id {:type :validation :code :invalid-binfile :hint "invalid package"}))
   "failed"))

(t/deftest completed-transition-wins-against-late-metadata
  (check-terminal-metadata-race
   (fn [cfg id]
     (jobs/complete cfg :job-id id :result {:name "imported" :version 3 :file-ids []}))
   "completed"))

(defn- stage-two-chunks
  [profile]
  (let [data   (java.nio.file.Files/readAllBytes (.toPath (jio/file (io/resource fixture))))
        split  (quot (alength data) 2)
        upload (th/stage-chunked-upload (:id profile) (java.util.Arrays/copyOf data (int split)))
        chunk  (sto/put-object! (sto/resolve th/*system*)
                                {::sto/content (sto/content (java.util.Arrays/copyOfRange data (int split) (alength data)))
                                 :content-type "application/zip"
                                 :bucket sto/upload-session-bucket})]
    (th/db-update! :upload-session {:total-chunks 2} {:id upload})
    (th/db-insert! :upload-session-chunk {:session-id upload :chunk-index 1 :object-id (:id chunk)})
    upload))

(defn- check-cancellation-during-assembly
  [stage-upload]
  (let [profile   (th/create-profile* 1)
        upload    (stage-upload profile)
        job-id    (submit-upload-import profile upload)
        reading   (promise)
        release   (promise)
        reads     (atom 0)
        copied    (promise)
        consumed  (atom false)
        created   (atom nil)
        tempfile  tmp/tempfile
        consume   media/consume-upload-session
        get-bytes sto/get-object-bytes
        active    #(:active-connections (db/pool-stats (::db/pool th/*system*)))
        before    (active)
        events    (atom [])]
    (with-redefs [tmp/tempfile (fn [& args] (reset! created (apply tempfile args)))
                  media/consume-upload-session (fn [& args]
                                                 (reset! consumed true)
                                                 (apply consume args))
                  sto/get-object-bytes (fn [storage object]
                                         (swap! reads inc)
                                         (deliver reading true)
                                         (await-value release)
                                         (let [data (get-bytes storage object nil)]
                                           (deliver copied true)
                                           data))
                  audit/submit (fn [_ event] (swap! events conj event))]
      (let [runner (future (try (run-claimed job-id)
                                (catch InterruptedException _ :interrupted)))]
        (try
          (await-value reading)
          (t/is (= before (active)))
          (let [cancel (future (th/command! {::th/type :cancel-job ::rpc/profile-id (:id profile)
                                             :id job-id}))]
            (t/is (th/success? (await-value cancel)))
            (t/is (= "cancelled" (:status (job-row job-id))))
            (t/is (nil? (th/db-get :upload-session {:id upload} {::db/remove-deleted false}))))
          (finally
            (deliver release true)
            (t/is (= :interrupted (await-value runner)))))))
    (t/is (= 1 @reads))
    (t/is (realized? copied))
    (t/is (false? @consumed))
    (t/is (some? @created))
    (t/is (not (fs/exists? @created)))
    (t/is (empty? (th/db-exec! ["SELECT object_id FROM upload_session_chunk WHERE session_id = ?" upload])))
    (let [outcomes (filter #(= "import-binfile" (:name %)) @events)
          props    (:props (first outcomes))]
      (t/is (= "cancelled" (:status (job-row job-id))))
      (t/is (empty? (project-files (:default-project-id profile))))
      (t/is (= ["start" "end"] (mapv :kind (th/db-exec! ["SELECT kind FROM job_event WHERE job_id = ? ORDER BY id"
                                                         job-id]))))
      (t/is (= 1 (count outcomes)))
      (t/is (= job-id (:job-id props)))
      (t/is (nil? (:version props)))
      (t/is (nil? (:file-ids props))))))

(t/deftest cancellation-during-assembly-does-not-import
  (check-cancellation-during-assembly stage-two-chunks))

(t/deftest cancellation-during-the-last-read-interrupts-before-consumption
  (check-cancellation-during-assembly upload-chunked!))

(defn- prepare-after-upload-change
  [change]
  (let [profile  (th/create-profile* 1)
        upload   (upload-chunked! profile)
        job-id   (submit-upload-import profile upload)
        context  (jobs/make-context (claim-binfile job-id))
        cfg      (th/get-attempt-cfg th/*system* job-id)
        assemble media/assemble-upload-chunks
        created  (atom nil)]
    (with-redefs [media/assemble-upload-chunks
                  (fn [cfg chunks on-chunk]
                    (let [result (assemble cfg chunks on-chunk)]
                      (reset! created (:path result))
                      (change upload)
                      result))]
      (let [out (th/try-on! (#'import-binfile/prepare-upload cfg context {:upload-id upload}))]
        (t/is (some? @created))
        (t/is (not (fs/exists? @created)))
        (t/is (= "running" (:status (job-row job-id))))
        (:error out)))))

(t/deftest missing-session-with-live-attempt-preserves-the-validation-error
  (let [validate media/validate-upload-session
        original (atom nil)]
    (with-redefs [media/validate-upload-session
                  (fn [& args]
                    (try
                      (apply validate args)
                      (catch Exception cause
                        (reset! original cause)
                        (throw cause))))]
      (let [error (prepare-after-upload-change
                   (fn [upload]
                     (th/db-delete! :upload-session-chunk {:session-id upload})
                     (th/db-delete! :upload-session {:id upload})))]
        (t/is (th/ex-of-code? error :object-not-found))
        (t/is (identical? @original error))))))

(t/deftest different-chunks-after-assembly-reject-consumption
  (let [error (prepare-after-upload-change
               (fn [upload]
                 (let [chunk (sto/put-object! (sto/resolve th/*system*)
                                              {::sto/content (sto/content (.getBytes "replacement"))
                                               :content-type "application/zip"
                                               :bucket sto/upload-session-bucket})]
                   (th/db-update! :upload-session-chunk {:object-id (:id chunk)} {:session-id upload}))))]
    (t/is (th/ex-of-code? error :upload-session-changed))))

(t/deftest cancellation-during-manifest-read-freezes-already-persisted-metadata
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        job-id  (submit-upload-import profile upload)
        events  (atom [])]
    (with-redefs [v3/get-manifest (fn [_ _]
                                    (jobs/cancel th/*system* job-id)
                                    {:generated-by "late tool"})
                  audit/submit (fn [_ event] (swap! events conj event))]
      (t/is (thrown? InterruptedException (run-claimed job-id))))
    (let [outcomes (filter #(= "import-binfile" (:name %)) @events)
          props    (:props (first outcomes))
          params   (:params (jobs/get-job th/*system* job-id))]
      (t/is (= 1 (count outcomes)))
      (t/is (= "cancelled" (:status props)))
      (t/is (= 3 (:version props)))
      (t/is (nil? (:generated-by props)))
      (t/is (nil? (:generated-by params)))
      (t/is (empty? (project-files (:default-project-id profile)))))))

(t/deftest failure-after-preparation-keeps-the-discovered-version-in-audit
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        job-id  (submit-upload-import profile upload)
        events  (atom [])]
    (with-redefs-fn {#'import-binfile/import-files (fn [& _] (throw (ex-info "import failed" {})))
                     #'audit/submit (fn [_ event] (swap! events conj event))}
      (fn []
        (run-jobs job-id)))
    (let [outcomes (filter #(= "import-binfile" (:name %)) @events)
          props    (:props (first outcomes))]
      (t/is (= "failed" (:status (job-row job-id))))
      (t/is (= 1 (count outcomes)))
      (t/is (= job-id (:job-id props)))
      (t/is (= 3 (:version props)))
      (t/is (nil? (:file-ids props)))
      (t/is (empty? (project-files (:default-project-id profile)))))))

(t/deftest permission-revocation-during-preparation-prevents-import
  (let [owner    (th/create-profile* 1)
        actor    (th/create-profile* 2)
        project  (th/create-project* 1 {:profile-id (:id owner) :team-id (:default-team-id owner)})
        _        (th/db-insert! :team-profile-rel {:team-id (:default-team-id owner)
                                                   :profile-id (:id actor)
                                                   :is-owner false :is-admin false :can-edit true})
        upload   (upload-chunked! actor)
        out      (th/command! {::th/type :create-import-binfile-job
                               ::rpc/profile-id (:id actor)
                               :params {:project-id (:id project) :name "imported"}
                               :upload-id upload})
        job-id   (:id (:result out))
        manifest v3/get-manifest]
    (t/is (th/success? out))
    (with-redefs [v3/get-manifest (fn [cfg path]
                                    (let [result (manifest cfg path)]
                                      (th/db-exec! ["DELETE FROM team_profile_rel WHERE team_id = ? AND profile_id = ?"
                                                    (:default-team-id owner) (:id actor)])
                                      result))]
      (run-jobs job-id))
    (t/is (= "failed" (:status (job-row job-id))))
    (t/is (empty? (project-files (:id project))))))

(t/deftest project-move-during-preparation-prevents-import
  (let [profile     (th/create-profile* 1)
        destination (th/create-team* 1 {:profile-id (:id profile)})
        upload      (upload-chunked! profile)
        job-id      (submit-upload-import profile upload)
        project-id  (:default-project-id profile)
        manifest    v3/get-manifest]
    (with-redefs [v3/get-manifest (fn [cfg path]
                                    (let [result (manifest cfg path)]
                                      (th/db-update! :project {:team-id (:id destination)} {:id project-id})
                                      result))]
      (run-jobs job-id))
    (t/is (= "failed" (:status (job-row job-id))))
    (t/is (= :import-team-changed (get-in (job-row job-id) [:error :code])))
    (t/is (empty? (project-files project-id)))))

(t/deftest cancellation-after-upload-import-commit-keeps-the-files
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        job-id  (submit-upload-import profile upload)
        events  (atom [])
        submit  audit/submit-file-created-event]
    (with-redefs [cf/audit-persist? true
                  audit/submit (fn [_ event] (swap! events conj event))
                  audit/submit-file-created-event (fn [& args]
                                                    (jobs/cancel th/*system* job-id)
                                                    (apply submit args))]
      (run-claimed job-id))
    (t/is (= "cancelled" (:status (job-row job-id))))
    (t/is (= 1 (count (project-files (:default-project-id profile)))))
    (t/is (= 1 (count (filter #(= "import-binfile" (:name %)) @events))))
    (t/is (= 1 (count (filter #(= "create-file" (:name %)) @events))))))

(t/deftest corrupt-upload-fails-in-the-worker-without-a-local-path-in-the-error
  (let [profile (th/create-profile* 1)
        path    (tmp/tempfile* :suffix ".penpot")
        bytes   (byte-array [80 75 3 4 0 0])
        _       (with-open [out (io/output-stream path)] (.write out bytes))
        upload  (-> (th/command! {::th/type :create-upload-session
                                  ::rpc/profile-id (:id profile) :total-chunks 1})
                    :result :session-id)
        chunk   (th/multipart-command! {::th/type :upload-chunk
                                        ::rpc/profile-id (:id profile)
                                        :session-id upload :index 0
                                        :content {:filename "bad.penpot" :path path
                                                  :mtype "application/zip" :size (alength bytes)}})
        job-id  (submit-upload-import profile upload)
        events  (atom [])]
    (t/is (nil? (:error chunk)))
    (with-redefs [audit/submit (fn [_ event] (swap! events conj event))]
      (run-jobs job-id))
    (let [row      (job-row job-id)
          outcomes (filter #(= "import-binfile" (:name %)) @events)]
      (t/is (= "failed" (:status row)))
      (t/is (= :invalid-binfile (get-in row [:error :code])))
      (t/is (= "invalid binfile package" (get-in row [:error :hint])))
      (t/is (= 1 (count outcomes)))
      (t/is (= 3 (get-in (first outcomes) [:props :version])))
      (t/is (empty? (project-files (:default-project-id profile)))))))

(t/deftest the-adapter-reports-progress-through-heartbeat
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (th/create-job* :export-binfile {:profile-id (:id profile)})
        calls   (atom [])]

    (with-redefs [jobs/heartbeat (fn [_cfg & {:as options}]
                                   (swap! calls conj options)
                                   1)]
      (let [cfg (bfc/export-cfg (th/get-attempt-cfg th/*system* job-id)
                                {:file-ids    #{file-id}
                                 :export-type :detach-libraries
                                 :profile-id  (:id profile)
                                 :output      (tmp/tempfile* :suffix ".penpot")})
            context (jobs/make-context (jobs/get-job th/*system* job-id))]
        (bfj/check-active cfg context)
        (bfj/run cfg context v3/export-files!)))

    (let [reports (map :progress @calls)]

      (t/testing "the adapter reports progress through heartbeat"
        (t/is (pos? (count reports))))

      (t/testing "with the payload of the job contract, and nothing else"
        (t/is (every? keyword? (map :stage reports)))
        (t/is (every? #(<= (count (keys %)) 2) reports)))

      (t/testing "about the job of the context, not one the caller named"
        (t/is (every? #(= job-id (:job-id %)) @calls))))))
