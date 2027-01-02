;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc.commands.jobs-test
  "The creation of a user-facing job: what it answers, what it freezes and
  what it refuses before anything is stored."
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.v3 :as v3]
   [app.common.exceptions :as ex]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.loggers.webhooks :as webhooks]
   [app.rpc :as rpc]
   [app.rpc.climit :as-alias climit]
   [app.rpc.commands.management :as management]
   [app.rpc.commands.media :as media-cmd]
   [app.rpc.commands.projects :as projects]
   [app.rpc.quotes :as-alias quotes]
   [app.storage :as sto]
   [app.storage.tmp :as tmp]
   [app.tasks.import-binfile :as import]
   [app.worker :as-alias wrk]
   [backend-tests.helpers :as th]
   [backend-tests.runbook :as runbook]
   [clojure.java.io :as jio]
   [clojure.test :as t]
   [cuerdas.core :as str]
   [datoteka.fs :as fs]
   [datoteka.io :as io]
   [mockery.core :refer [with-mocks]])
  (:import
   java.util.zip.ZipEntry
   java.util.zip.ZipFile
   java.util.zip.ZipOutputStream))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each (th/serial th/database-reset th/clean-storage))

(def ^:private fixture
  "A real penpot export, the same fixture the binfile tests read."
  "backend_tests/test_files/svg-attrs-camel-case.penpot")

(def ^:private real-audit-submit audit/submit)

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

(defn- create-export-binfile-job
  [profile-id file-ids & {:as extra}]
  (th/command! (merge {::th/type       :create-export-binfile-job
                       ::rpc/profile-id profile-id
                       :params         {:file-ids    file-ids
                                        :export-type :detach-libraries}}
                      extra)))

(defn- count-jobs
  []
  (count (th/db-exec! ["SELECT id FROM job"])))

(defn- count-storage-objects
  []
  (count (th/db-exec! ["SELECT id FROM storage_object"])))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; TESTS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest create-export-binfile-job-answers-with-a-pending-job
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        before  (count-storage-objects)
        out     (create-export-binfile-job (:id profile) #{file-id})]

    (t/is (th/success? out))

    (let [result (:result out)
          job    (jobs/get-job th/*system* (:id result))]

      (t/testing "the answer is enough to follow the job"
        (t/is (uuid? (:id result)))
        (t/is (= "pending" (:status result)))
        (t/is (= "export-binfile" (:name result)))
        (t/is (ct/inst? (:created-at result)))
        (t/is (nil? (:expires-at result))))

      (t/testing "and the row freezes what the job will do"
        (let [job-def (jobs/get-job-def (::jobs/defs th/*system*) :export-binfile)
              params  (jobs/decode-params job-def (:params job))]
          (t/is (= "new" (:status job)))
          (t/is (= "binfile-processing" (:queue job)))
          (t/is (nil? (:expires-at job)))
          (t/is (= 0 (:max-retries job)))
          (t/is (= (:id profile) (:profile-id job)))
          (t/is (= #{file-id} (:file-ids params)))
          (t/is (= :detach-libraries (:export-type params)))))

      (t/testing "creating a job does not run it"
        ;; no runner is running here, so a call that waited for one would
        ;; hang instead of answering: seeing the job pending and no
        ;; artifact produced is what proves the call does not wait
        (t/is (= before (count-storage-objects)))))))

(t/deftest create-export-binfile-job-freezes-the-effective-public-uri
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        data    {::th/type       :create-export-binfile-job
                 ::rpc/profile-id (:id profile)
                 :params         {:file-ids    #{file-id}
                                  :export-type :detach-libraries}}
        out     (binding [cf/config (assoc cf/config
                                           :public-uri "https://canonical.example.com/penpot"
                                           :trusted-origins #{"https://alt.example.com"})]
                  (th/command-through-middleware
                   data {:headers {"x-penpot-origin" "https://alt.example.com"}}))]
    (t/is (th/success? out))
    (let [job      (jobs/get-job th/*system* (:id (:result out)))
          job-def  (jobs/get-job-def (::jobs/defs th/*system*) :export-binfile)
          params   (jobs/decode-params job-def (:params job))]
      (t/is (= "https://alt.example.com/penpot" (:public-uri params))))))

(t/deftest create-export-binfile-job-rejects-client-public-uri
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        out     (th/command! {::th/type       :create-export-binfile-job
                              ::rpc/profile-id (:id profile)
                              :params         {:file-ids    #{file-id}
                                               :export-type :detach-libraries
                                               :public-uri  "https://client.example.com"}})]
    (t/is (not (th/success? out)))
    (t/is (= :params-validation (th/ex-code (:error out))))
    (t/is (zero? (count-jobs)))))

(t/deftest create-export-binfile-job-requires-the-export-type
  ;; the type is part of the contract of the job: a caller that does not
  ;; say how to handle the libraries gets an error, not a package it did
  ;; not ask for
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        out     (th/command! {::th/type       :create-export-binfile-job
                              ::rpc/profile-id (:id profile)
                              :params         {:file-ids #{file-id}}})]

    (t/is (not (th/success? out)))
    (t/is (= :params-validation (th/ex-code (:error out))))
    (t/testing "and nothing was created"
      (t/is (zero? (count-jobs))))))

(t/deftest create-export-binfile-job-takes-an-optional-variant
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))]

    (t/testing "a known variant is frozen in the params of the job"
      (let [out (create-export-binfile-job (:id profile) #{file-id}
                                           :params {:file-ids    #{file-id}
                                                    :export-type :detach-libraries
                                                    :variant     :compact})
            job (jobs/get-job th/*system* (:id (:result out)))
            def (jobs/get-job-def (::jobs/defs th/*system*) :export-binfile)]
        (t/is (th/success? out))
        (t/is (= :compact (:variant (jobs/decode-params def (:params job)))))))

    (t/testing "an unknown variant is refused before any job exists"
      (let [before (count-jobs)
            out    (th/command! {::th/type        :create-export-binfile-job
                                 ::rpc/profile-id (:id profile)
                                 :params          {:file-ids    #{file-id}
                                                   :export-type :detach-libraries
                                                   :variant     :other}})]
        (t/is (not (th/success? out)))
        (t/is (= :params-validation (th/ex-code (:error out))))
        (t/is (= before (count-jobs)))))))

(t/deftest create-export-binfile-job-requires-at-least-one-file
  (let [profile (th/create-profile* 1)
        out     (create-export-binfile-job (:id profile) #{})]

    (t/is (not (th/success? out)))
    (t/is (= :validation (th/ex-type (:error out))))
    (t/is (= :no-files-to-export (th/ex-code (:error out))))
    (t/testing "and nothing was created"
      (t/is (zero? (count-jobs))))))

(t/deftest create-export-binfile-job-checks-the-read-permission
  (let [owner   (th/create-profile* 1)
        other   (th/create-profile* 2)
        file-id (first (:file-ids (import-fixture! owner)))
        out     (create-export-binfile-job (:id other) #{file-id})]

    (t/testing "a file the caller cannot read is not exported"
      (t/is (not (th/success? out)))
      (t/is (= :not-found (th/ex-type (:error out)))))

    (t/testing "and no job was created for it"
      (t/is (zero? (count-jobs))))))

(t/deftest create-export-binfile-job-enforces-the-quote
  (with-mocks [mock {:target 'app.config/get
                     :return (th/config-get-mock
                              {:quotes-export-jobs-per-profile 1})}]

    (let [profile (th/create-profile* 1)
          file-id (first (:file-ids (import-fixture! profile)))]

      (t/testing "the first job fits in the quote"
        (t/is (th/success? (create-export-binfile-job (:id profile) #{file-id})))
        (t/is (= 1 (count-jobs))))

      (t/testing "the one that would go over it is refused"
        (let [out (create-export-binfile-job (:id profile) #{file-id})]
          (t/is (not (th/success? out)))
          (t/is (= :restriction (th/ex-type (:error out))))
          (t/is (= :max-quote-reached (th/ex-code (:error out))))
          (t/is (= "export-jobs-per-profile" (:target (ex-data (:error out)))))))

      (t/testing "so the quote is what stopped the second job"
        (t/is (= 1 (count-jobs)))))))

(t/deftest legacy-export-does-not-count-toward-the-job-quote
  (binding [cf/config (assoc cf/config :quotes-export-jobs-per-profile 1)]
    (let [profile (th/create-profile* 1)
          file-id (first (:file-ids (import-fixture! profile)))
          legacy  (th/create-job* :export-binfile {:profile-id (:id profile)})]
      (th/db-update! :job {:delivery-mode nil :queue "binfile"} {:id legacy})
      (t/is (th/success? (create-export-binfile-job (:id profile) #{file-id})))
      (t/is (= 2 (count-jobs))))))

(t/deftest create-export-binfile-job-adds-the-job-id-to-the-audit-props
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        out     (create-export-binfile-job (:id profile) #{file-id})
        props   (::audit/props (meta (:result out)))]

    (t/testing "the audit of the call points at the job and its team"
      (t/is (= (:id (:result out)) (:job-id props)))
      (t/is (= 1 (:files props)))
      (t/is (= "detach-libraries" (:export-type props)))
      (t/is (= (:default-team-id profile) (:team-id props)))
      (t/is (= #{:job-id :files :export-type :team-id} (set (keys props))))
      (t/is (not (contains? (:result out) :team-id))))))

(t/deftest create-export-binfile-job-records-the-team-when-files-share-one
  (let [profile (th/create-profile* 1)
        file-a  (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        file-b  (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        out     (create-export-binfile-job (:id profile)
                                           #{(:id file-a) (:id file-b)})
        props   (::audit/props (meta (:result out)))]
    (t/is (th/success? out))
    (t/is (= (:default-team-id profile) (:team-id props)))
    (t/is (= 2 (:files props)))
    (t/is (not (contains? (:result out) :team-id)))))

(t/deftest create-export-binfile-job-omits-the-team-when-files-span-teams
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 1 {:profile-id (:id profile)})
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:id team)})
        file-a  (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        file-b  (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:id project)})
        out     (create-export-binfile-job (:id profile)
                                           #{(:id file-a) (:id file-b)})
        props   (::audit/props (meta (:result out)))]
    (t/is (th/success? out))
    (t/is (nil? (:team-id props)))
    (t/is (= #{:job-id :files :export-type} (set (keys props))))
    (t/is (not (contains? (:result out) :team-id)))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; IMPORT
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- tempfile-with
  "A temporary file holding `content`, as the http layer would leave one
  for a plain upload."
  [content]
  (let [path (fs/create-tempfile :dir tmp/default-tmp-dir
                                 :prefix "test-upload-")]
    (with-open [out (io/output-stream path)]
      (io/write* out (.getBytes ^String content "UTF-8")))
    path))

(defn- upload-chunk
  "One chunk of the fixture, as the upload command takes it. `content`
  replaces the fixture with something that is no package at all."
  [& {:keys [content]}]
  (if (some? content)
    {:filename "package.penpot"
     :path     (tempfile-with content)
     :mtype    "application/zip"
     :size     (count content)}
    (let [source (-> fixture io/resource jio/file)]
      {:filename "package.penpot"
       :path     (th/tempfile fixture)
       :mtype    "application/zip"
       :size     (.length source)})))
(defn- upload-chunked!
  "Upload one chunk and return the session id. By default the chunk is the
  fixture; `:path` uploads another file and `:content` uploads a string
  that is no package at all."
  [profile & {:keys [content path]}]
  (let [session-id (-> (th/command! {::th/type       :create-upload-session
                                     ::rpc/profile-id (:id profile)
                                     :total-chunks  1})
                       :result :session-id)
        out        (th/multipart-command! {::th/type        :upload-chunk
                                           ::rpc/profile-id (:id profile)
                                           :session-id    session-id
                                           :index         0
                                           :content       (if (some? path)
                                                            (let [size (.length (jio/file path))]
                                                              {:filename "package.penpot"
                                                               :path     path
                                                               :mtype    "application/zip"
                                                               :size     size})
                                                            (upload-chunk :content content))})]
    (t/is (nil? (:error out)))
    session-id))

(defn- create-import-binfile-job
  [profile-id project-id & {:keys [upload-id] :as extra}]
  (th/command! (merge {::th/type       :create-import-binfile-job
                       ::rpc/profile-id profile-id
                       :params         {:project-id project-id
                                        :name       "imported"}
                       :upload-id      upload-id}
                      extra)))

(defn- session-row
  [session-id]
  (th/db-get :upload-session {:id session-id} {::db/remove-deleted false}))

(defn- package-with-refer
  "The fixture with the key of its manifest renamed to the old spelling,
  `refer`, and keeping the value it already had."
  []
  (let [source (-> fixture io/resource jio/file)
        target (fs/create-tempfile :dir tmp/default-tmp-dir
                                   :prefix "test-refer-")]
    (with-open [zip (ZipFile. source)
                out (ZipOutputStream. (io/output-stream target))]
      (doseq [entry (enumeration-seq (.entries zip))]
        (.putNextEntry out (ZipEntry. (.getName entry)))
        (when-not (.isDirectory entry)
          (let [content (slurp (.getInputStream zip entry))
                content (if (= "manifest.json" (.getName entry))
                          (str/replace content #"\"referer\"(?=\s*:)" "\"refer\"")
                          content)]
            (.write out (.getBytes content "UTF-8"))))
        (.closeEntry out)))
    target))

(defn- manifest-of
  "The manifest of a package, as the reader of the import sees it."
  [path]
  (v3/get-manifest th/*system* path))

(defn- live-storage-objects
  []
  (count (th/db-exec! ["SELECT id FROM storage_object WHERE deleted_at IS NULL"])))

(defn- session-row
  [session-id]
  (th/db-get :upload-session {:id session-id} {::db/remove-deleted false}))

(defn- package-with-refer
  "The fixture with the key of its manifest renamed to the old spelling,
  `refer`, and keeping the value it already had."
  []
  (let [source (-> fixture io/resource jio/file)
        target (fs/create-tempfile :dir tmp/default-tmp-dir
                                   :prefix "test-refer-")]
    (with-open [zip (ZipFile. source)
                out (ZipOutputStream. (io/output-stream target))]
      (doseq [entry (enumeration-seq (.entries zip))]
        (.putNextEntry out (ZipEntry. (.getName entry)))
        (when-not (.isDirectory entry)
          (let [content (slurp (.getInputStream zip entry))
                content (if (= "manifest.json" (.getName entry))
                          (str/replace content #"\"referer\"(?=\s*:)" "\"refer\"")
                          content)]
            (.write out (.getBytes content "UTF-8"))))
        (.closeEntry out)))
    target))

(defn- manifest-of
  "The manifest of a package, as the reader of the import sees it."
  [path]
  (v3/get-manifest th/*system* path))

(defn- assembled-tempfiles
  "The temporary files the chunk assembly leaves behind. The copies this
  test uploads are its own business."
  []
  (->> (.list (jio/file tmp/default-tmp-dir))
       (filter #(str/starts-with? % "penpot.chunked-upload."))
       (seq)))

(t/deftest create-import-binfile-job-audits-the-old-spelling-of-the-manifest-tool
  (let [profile    (th/create-profile* 1)
        package    (package-with-refer)
        expected   (:referer (manifest-of (-> fixture io/resource jio/file)))
        session-id (upload-chunked! profile :path package)
        out        (create-import-binfile-job (:id profile) (:default-project-id profile)
                                              :upload-id session-id)
        props      (::audit/props (meta (:result out)))]

    (t/testing "the package names its tool with the old spelling only"
      (t/is (some? expected))
      (t/is (nil? (:referer (manifest-of package))))
      (t/is (= expected (:refer (manifest-of package)))))

    (t/testing "creation leaves the manifest metadata for the worker"
      (t/is (th/success? out))
      (t/is (nil? (:referer props))))))

(t/deftest create-import-binfile-job-limits-its-own-concurrency
  ;; the command assembles and stores the package inside the request, so
  ;; it declares the same kind of limit the legacy import command has
  (let [[mdata _] (get (::rpc/methods th/*system*) :create-import-binfile-job)]
    (t/is (= [[:create-import-binfile-job/by-profile ::rpc/profile-id]
              [:create-import-binfile-job/global]]
             (::climit/id mdata)))))

(t/deftest create-export-binfile-job-accepts-the-params-of-a-json-client
  ;; a JSON body carries text and lists, not uuids or sets: the command
  ;; has to read them with the decoder of the job-def, like the runner
  ;; does when it reads a job from its row
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        out     (th/command! {::th/type       :create-export-binfile-job
                              ::rpc/profile-id (:id profile)
                              :params         {:file-ids    [(str file-id)]
                                               :export-type "detach-libraries"}})]

    (t/is (th/success? out))

    (let [job-def (jobs/get-job-def (::jobs/defs th/*system*) :export-binfile)
          params  (jobs/decode-params job-def
                                      (:params (jobs/get-job th/*system*
                                                             (:id (:result out)))))]
      (t/is (= #{file-id} (:file-ids params)))
      (t/is (= :detach-libraries (:export-type params))))))

(t/deftest create-import-binfile-job-accepts-the-params-of-a-json-client
  (let [profile    (th/create-profile* 1)
        session-id (upload-chunked! profile)
        out        (th/command! {::th/type       :create-import-binfile-job
                                 ::rpc/profile-id (:id profile)
                                 :params         {:project-id (str (:default-project-id profile))
                                                  :name       "imported"}
                                 :upload-id      (str session-id)})]

    (t/is (th/success? out))))

(t/deftest create-import-defers-reading-the-upload
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        before  (count-storage-objects)]
    (with-redefs [sto/get-object-bytes (fn [& _] (throw (ex-info "unexpected read" {})))
                  v3/get-manifest (fn [& _] (throw (ex-info "unexpected manifest" {})))]
      (let [out (create-import-binfile-job (:id profile) (:default-project-id profile)
                                           :upload-id upload)]
        (t/is (th/success? out))
        (t/is (= before (count-storage-objects)))
        (t/is (nil? (:deleted-at (session-row upload))))))))

(t/deftest import-job-survives-a-post-commit-audit-failure
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)]
    (with-redefs [cf/audit-persist? true
                  audit/prepare-rpc-event (fn [& _] {})
                  audit/submit (fn [& _] (throw (ex-info "audit unavailable" {})))]
      (let [handler (#'rpc/wrap-audit th/*system*
                                      (fn [_ _]
                                        (:result (create-import-binfile-job
                                                  (:id profile) (:default-project-id profile)
                                                  :upload-id upload)))
                                      {})]
        (t/is (thrown? Exception (handler th/*system* {})))
        (t/is (= 1 (count-jobs)))
        (t/is (nil? (:deleted-at (session-row upload))))))))

(t/deftest create-import-binfile-job-never-takes-a-path-from-the-caller
  (let [profile (th/create-profile* 1)
        out     (create-import-binfile-job (:id profile) (:default-project-id profile)
                                           :file {:filename "package.penpot"
                                                  :path     (jio/file "/etc/passwd")
                                                  :mtype    "application/zip"
                                                  :size     0})]

    (t/testing "a plain upload is not a way to name a package"
      (t/is (not (th/success? out)))
      (t/is (= :params-validation (th/ex-code (:error out)))))

    (t/testing "and no job is created"
      (t/is (zero? (count-jobs))))))

(t/deftest create-import-binfile-job-answers-with-a-pending-job
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        out     (create-import-binfile-job (:id profile) (:default-project-id profile)
                                           :upload-id upload)]

    (t/is (th/success? out))

    (let [result (:result out)
          job    (jobs/get-job th/*system* (:id result))]

      (t/testing "the answer is enough to follow the job"
        (t/is (uuid? (:id result)))
        (t/is (= "pending" (:status result)))
        (t/is (= "import-binfile" (:name result)))
        (t/is (nil? (:expires-at result))))

      (t/testing "the row has no staged resource"
        (t/is (nil? (:resource-id job)))
        (t/is (= "binfile-processing" (:queue job))))

      (t/testing "and freezes the destination and upload"
        (let [job-def (jobs/get-job-def (::jobs/defs th/*system*) :import-binfile)
              params  (jobs/decode-params job-def (:params job))]
          (t/is (= (:default-project-id profile) (:project-id params)))
          (t/is (= (:default-team-id profile) (:team-id params)))
          (t/is (= "imported" (:name params)))
          (t/is (= upload (:upload-id params)))
          (t/is (nil? (:version params)))
          (t/is (nil? (:generated-by params)))))

      (t/testing "the audit points at the job and the manifest, not the package"
        (let [props (::audit/props (meta (:result out)))]
          (t/is (= (:id result) (:job-id props)))
          (t/is (= (:default-team-id profile) (:team-id props)))
          (t/is (= #{:job-id :team-id} (set (keys props))))
          (t/is (not (contains? result :team-id))))))))

(t/deftest create-import-binfile-job-rejects-a-client-supplied-team
  (let [profile    (th/create-profile* 1)
        session-id (upload-chunked! profile)
        before     (live-storage-objects)
        out        (create-import-binfile-job
                    (:id profile) (:default-project-id profile)
                    :upload-id session-id
                    :params {:project-id (:default-project-id profile)
                             :name "imported"
                             :team-id (uuid/next)})]
    (t/is (not (th/success? out)))
    (t/is (= :params-validation (th/ex-code (:error out))))
    (t/is (zero? (count-jobs)))
    (t/is (= before (live-storage-objects)))
    (t/is (nil? (:deleted-at (session-row session-id))))))

(t/deftest create-import-binfile-job-routes-its-audit-to-the-frozen-team
  (with-redefs [audit/submit real-audit-submit
                cf/audit-persist? true
                cf/webhooks-enabled? true]
    (let [profile     (th/create-profile* 1)
          original-id (:default-team-id profile)
          destination (th/create-team* 1 {:profile-id (:id profile)})
          original    (th/create-webhook* {:team-id original-id})
          _           (th/create-webhook* {:team-id (:id destination)})
          upload-id   (upload-chunked! profile)
          names       {(uuid/next) "Renamed file"}
          given       {:project-id (:default-project-id profile) :name names}
          out         (create-import-binfile-job (:id profile) (:default-project-id profile)
                                                 :upload-id upload-id :params given)
          job-id      (:id (:result out))]
      (t/is (th/success? out))
      (th/db-update! :project {:team-id (:id destination)}
                     {:id (:default-project-id profile)})
      ;; The test system does not install the RPC audit wrapper. Prepare the
      ;; event after the move, as that wrapper does after the command returns.
      (let [[mdata _] (get (::rpc/methods th/*system*) :create-import-binfile-job)
            request   (reify
                        yetti.request/IRequest
                        (get-header [_ _] nil)
                        (remote-addr [_] "127.0.0.1"))
            params    (with-meta {::rpc/profile-id (:id profile)
                                  ::rpc/request-id (uuid/next)
                                  ::rpc/request-at (ct/now)
                                  :upload-id upload-id
                                  :params given}
                        {:app.http/request request})
            event     (audit/prepare-rpc-event (assoc th/*system* ::rpc/module "main"
                                                      ::rpc/type "command")
                                               mdata params (:result out))]
        (audit/submit th/*system* event))
      (let [rows  (th/db-exec! ["SELECT * FROM job WHERE name = 'process-webhook-event'"])
            blobs (map #(db/decode-json-pgobject (:params %)) rows)
            blob  (first (filter #(= "create-import-binfile-job"
                                     (:name (transit/decode-str (:event-blob %))))
                                 blobs))]
        (t/is (some? blob))
        (when blob
          (webhooks/process-event-impl th/*system* blob)
          (let [deliveries (th/db-exec! ["SELECT * FROM job WHERE name = 'run-webhook'"])
                params     (map #(db/decode-json-pgobject (:params %)) deliveries)
                delivery   (first params)
                payload    (some-> delivery :event transit/decode-str)
                props      (:props payload)]
            (t/is (= 1 (count deliveries)))
            (t/is (= (str (:id original)) (get-in delivery [:config :id])))
            (t/is (= original-id (:team-id props)))
            (t/is (= job-id (:job-id props)))
            (t/is (= (cond-> {:upload-id upload-id
                              :params given
                              :team-id original-id
                              :job-id job-id}
                       (some? (:generated-by (::audit/props (meta (:result out)))))
                       (assoc :generated-by (:generated-by (::audit/props (meta (:result out)))))
                       (some? (:referer (::audit/props (meta (:result out)))))
                       (assoc :referer (:referer (::audit/props (meta (:result out))))))
                     props))))))))

(defn- await-concurrent
  [p]
  (let [value (deref p 15000 ::timeout)]
    (when (= ::timeout value)
      (throw (ex-info "Timed out waiting for concurrent operation" {})))
    value))

(defn- await-db-blocked
  [pid]
  (let [deadline (+ (System/nanoTime) 10000000000)]
    (loop []
      (cond
        (:blocked (db/exec-one! th/*system*
                                ["SELECT cardinality(pg_blocking_pids(?)) > 0 AS blocked" pid]))
        true
        (< (System/nanoTime) deadline) (recur)
        :else (throw (ex-info "Database operation did not block" {:pid pid}))))))

(defn- image-assembly-request
  [profile upload]
  (let [file (th/create-file* 1 {:profile-id (:id profile) :project-id (:default-project-id profile)})]
    {::th/type :assemble-file-media-object
     ::rpc/profile-id (:id profile)
     :session-id upload :file-id (:id file)
     :name "image" :is-local true :mtype "image/jpeg"}))

(t/deftest image-waiting-for-import-admission-sees-the-committed-reservation
  (let [profile  (th/create-profile* 1)
        upload   (upload-chunked! profile)
        request  (image-assembly-request profile upload)
        held     (promise)
        release  (promise)
        pid      (promise)
        reads    (atom 0)
        submit   jobs/submit
        validate media-cmd/validate-upload-session]
    (with-redefs [jobs/submit (fn [cfg params]
                                (let [id (submit cfg params)]
                                  (deliver held id)
                                  (await-concurrent release)
                                  id))
                  media-cmd/validate-upload-session
                  (fn [cfg & args]
                    (when (realized? held)
                      (deliver pid (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"]))))
                    (apply validate cfg args))
                  sto/get-object-bytes (fn [& _] (swap! reads inc))]
      (let [admit (future (create-import-binfile-job (:id profile) (:default-project-id profile) :upload-id upload))
            image (future (await-concurrent held) (th/command! request))]
        (try
          (t/is (true? (await-db-blocked (await-concurrent pid))))
          (finally
            (deliver release true)
            (t/is (= (await-concurrent held) (get-in (await-concurrent admit) [:result :id])))
            (t/is (= :object-not-found (th/ex-code (:error (await-concurrent image)))))))))
    (t/is (zero? @reads))
    (t/is (some? (th/db-get :upload-session {:id upload})))
    (t/is (empty? (th/db-query :file-media-object {:file-id (:file-id request)})))))

(t/deftest import-cannot-reserve-a-session-while-the-image-is-downloading
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile :path (th/tempfile "backend_tests/test_files/sample2.jpg"))
        request (image-assembly-request profile upload)]
    (th/check-upload-admission
     request [upload]
     (fn []
       (let [out (create-import-binfile-job (:id profile) (:default-project-id profile) :upload-id upload)]
         (t/is (= :object-not-found (th/ex-code (:error out))))
         (t/is (zero? (count-jobs))))))))

(t/deftest waiting-for-upload-does-not-lock-the-destination-project
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        locked  (promise)
        release (promise)
        pid     (promise)
        validate media-cmd/validate-upload-session]
    (with-redefs [media-cmd/validate-upload-session
                  (fn [cfg & args]
                    (deliver pid (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"])))
                    (apply validate cfg args))]
      (let [holder (future
                     (db/tx-run! th/*system*
                                 (fn [cfg]
                                   (db/exec-one! cfg ["SELECT id FROM upload_session WHERE id = ? FOR UPDATE" upload])
                                   (deliver locked true)
                                   (await-concurrent release))))]
        (try
          (await-concurrent locked)
          (let [creating (future (create-import-binfile-job (:id profile) (:default-project-id profile)
                                                            :upload-id upload))]
            (try
              (t/is (true? (await-db-blocked (await-concurrent pid))))
              (t/is (some? (db/tx-run! th/*system*
                                       (fn [cfg]
                                         (db/exec-one! cfg ["SELECT id FROM project WHERE id = ? FOR UPDATE NOWAIT"
                                                            (:default-project-id profile)])))))
              (finally
                (deliver release true)
                (await-concurrent creating))))
          (finally
            (deliver release true)
            (await-concurrent holder)))))))

(t/deftest create-import-after-move-rechecks-permission-and-releases-resource
  (let [owner       (th/create-profile* 1)
        actor       (th/create-profile* 2)
        project     (th/create-project* 1 {:profile-id (:id owner)
                                           :team-id (:default-team-id owner)})
        destination (th/create-team* 1 {:profile-id (:id owner)})
        _           (th/db-insert! :team-profile-rel {:team-id (:default-team-id owner)
                                                      :profile-id (:id actor)
                                                      :is-owner false
                                                      :is-admin false
                                                      :can-edit true})
        upload-id   (upload-chunked! actor)
        before      (live-storage-objects)
        staged      (promise)
        proceed     (promise)
        moved       (promise)
        release     (promise)
        create-pid  (promise)
        check       projects/check-edition-permissions!
        checks      (atom 0)
        lock        projects/get-project-for-update]
    (with-redefs [projects/check-edition-permissions! (fn [& args]
                                                        (let [result (apply check args)]
                                                          (when (= 1 (swap! checks inc))
                                                            (deliver staged true)
                                                            (await-concurrent proceed))
                                                          result))
                  projects/get-project-for-update
                  (fn [cfg id]
                    (when (realized? moved)
                      (deliver create-pid (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"]))))
                    (lock cfg id))]
      (let [creating (future (create-import-binfile-job (:id actor) (:id project) :upload-id upload-id))]
        (try
          (await-concurrent staged)
          (let [moving (future
                         (db/tx-run! th/*system*
                                     (fn [cfg]
                                       (management/move-project cfg {:profile-id (:id owner)
                                                                     :project-id (:id project)
                                                                     :team-id (:id destination)})
                                       (deliver moved true)
                                       (await-concurrent release))))]
            (try
              (await-concurrent moved)
              (deliver proceed true)
              (t/is (true? (await-db-blocked (await-concurrent create-pid))))
              (deliver release true)
              (await-concurrent moving)
              (let [out (await-concurrent creating)]
                (t/is (not (th/success? out)))
                (t/is (= :not-found (th/ex-type (:error out))))
                (t/is (zero? (count-jobs)))
                (t/is (= before (live-storage-objects)))
                (t/is (nil? (:deleted-at (session-row upload-id)))))
              (finally
                (deliver proceed true)
                (deliver release true)
                (await-concurrent moving))))
          (finally
            (deliver proceed true)
            (deliver release true)
            (await-concurrent creating)))))))

(t/deftest move-waits-for-import-job-submission
  (let [profile     (th/create-profile* 1)
        project     (th/create-project* 1 {:profile-id (:id profile)
                                           :team-id (:default-team-id profile)})
        destination (th/create-team* 1 {:profile-id (:id profile)})
        upload-id   (upload-chunked! profile)
        entered     (promise)
        release     (promise)
        move-pid    (promise)
        submit      jobs/submit]
    (with-redefs [jobs/submit (fn [cfg params]
                                (when (= :import-binfile (::jobs/name params))
                                  (deliver entered true)
                                  (await-concurrent release))
                                (submit cfg params))]
      (let [creating (future (create-import-binfile-job (:id profile) (:id project) :upload-id upload-id))]
        (try
          (await-concurrent entered)
          (let [moving (future
                         (db/tx-run! th/*system*
                                     (fn [cfg]
                                       (deliver move-pid (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"])))
                                       (management/move-project cfg {:profile-id (:id profile)
                                                                     :project-id (:id project)
                                                                     :team-id (:id destination)}))))]
            (try
              (t/is (true? (await-db-blocked (await-concurrent move-pid))))
              (deliver release true)
              (let [out     (await-concurrent creating)
                    job     (jobs/get-job th/*system* (:id (:result out)))
                    job-def (jobs/get-job-def (::jobs/defs th/*system*) :import-binfile)
                    params  (jobs/decode-params job-def (:params job))]
                (t/is (th/success? out))
                (t/is (= (:default-team-id profile) (:team-id params)))
                (t/is (= (:default-team-id profile)
                         (:team-id (::audit/props (meta (:result out))))))
                (t/is (nil? (:resource-id job))))
              (await-concurrent moving)
              (t/is (= (:id destination) (:team-id (th/db-get :project {:id (:id project)}))))
              (finally
                (deliver release true)
                (await-concurrent moving))))
          (finally
            (deliver release true)
            (await-concurrent creating)))))))

(t/deftest create-import-binfile-job-keeps-the-upload-for-the-worker
  (let [profile    (th/create-profile* 1)
        session-id (upload-chunked! profile)
        out        (create-import-binfile-job (:id profile) (:default-project-id profile)
                                              :upload-id session-id)]

    (t/is (th/success? out))

    (t/testing "no package is staged"
      (let [job (jobs/get-job th/*system* (:id (:result out)))]
        (t/is (nil? (:resource-id job)))))

    (t/testing "the upload session remains available"
      (t/is (nil? (:deleted-at (session-row session-id)))))

    (t/testing "and the temporary file of the assembly is gone"
      (t/is (empty? (assembled-tempfiles))))))

(t/deftest create-import-binfile-job-rejects-an-incomplete-upload
  (let [profile    (th/create-profile* 1)
        session-id (-> (th/command! {::th/type       :create-upload-session
                                     ::rpc/profile-id (:id profile)
                                     :total-chunks  2})
                       :result :session-id)
        out        (create-import-binfile-job (:id profile) (:default-project-id profile)
                                              :upload-id session-id)]

    (t/is (not (th/success? out)))
    (t/is (= :missing-chunks (th/ex-code (:error out))))
    (t/is (zero? (count-jobs)))))

(t/deftest create-import-rejects-an-in-flight-chunk
  (let [profile (th/create-profile* 1)
        upload  (-> (th/command! {::th/type :create-upload-session
                                  ::rpc/profile-id (:id profile)
                                  :total-chunks 1})
                    :result :session-id)]
    (th/db-insert! :upload-session-chunk {:session-id upload :chunk-index 0 :object-id nil})
    (let [out (create-import-binfile-job (:id profile) (:default-project-id profile)
                                         :upload-id upload)]
      (t/is (= :missing-chunks (th/ex-code (:error out))))
      (t/is (zero? (count-jobs))))))

(t/deftest active-import-releases-upload-quota
  (with-mocks [mock {:target 'app.config/get
                     :return (th/config-get-mock {:quotes-upload-sessions-per-profile 1})}]
    (let [profile (th/create-profile* 1)
          upload  (upload-chunked! profile)
          request {::th/type :create-upload-session
                   ::rpc/profile-id (:id profile)
                   :total-chunks 1}
          blocked (th/command! request)
          out     (create-import-binfile-job (:id profile) (:default-project-id profile)
                                             :upload-id upload)
          job-id  (:id (:result out))
          stored  (first (th/db-exec! ["SELECT params->>'upload-id' AS upload_id FROM job WHERE id = ?" job-id]))
          next    (th/command! request)]
      (t/is (= :max-quote-reached (th/ex-code (:error blocked))))
      (t/is (th/success? out))
      (t/is (= (str upload) (:upload-id stored)))
      (t/is (th/success? next)))))

(t/deftest legacy-import-does-not-exclude-its-upload-from-the-upload-quote
  (binding [cf/config (assoc cf/config :quotes-upload-sessions-per-profile 1)]
    (let [profile (th/create-profile* 1)
          upload  (upload-chunked! profile)
          legacy  (th/create-job* :import-binfile {:profile-id (:id profile)})]
      (th/db-update! :job {:delivery-mode nil
                           :queue "binfile"
                           :params (db/json {:upload-id upload})} {:id legacy})
      (let [out (th/command! {::th/type       :create-upload-session
                              ::rpc/profile-id (:id profile)
                              :total-chunks   1})]
        (t/is (= :max-quote-reached (th/ex-code (:error out))))))))

(t/deftest cancelled-queued-import-releases-upload-quota-at-commit
  (with-mocks [mock {:target 'app.config/get
                     :return (th/config-get-mock {:quotes-upload-sessions-per-profile 1})}]
    (let [profile (th/create-profile* 1)
          upload  (upload-chunked! profile)
          chunks  (th/db-query :upload-session-chunk {:session-id upload})
          out     (create-import-binfile-job (:id profile) (:default-project-id profile)
                                             :upload-id upload)
          job-id  (:id (:result out))]
      (t/is (th/success? out))
      (t/is (seq chunks))
      (t/is (= 1 (jobs/cancel th/*system* job-id)))
      (t/is (nil? (session-row upload)))
      (t/is (empty? (th/db-query :upload-session-chunk {:session-id upload})))
      (doseq [{:keys [object-id]} chunks]
        (t/is (some? (:touched-at (th/db-get :storage-object {:id object-id})))))
      (let [out (th/command! {::th/type :create-upload-session
                              ::rpc/profile-id (:id profile)
                              :total-chunks 1})]
        (t/is (th/success? out))))))

(t/deftest only-the-last-terminal-import-retires-its-upload
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        submit  #(-> (create-import-binfile-job (:id profile) (:default-project-id profile)
                                                :upload-id upload)
                     :result :id)
        first   (submit)
        last    (submit)]
    (t/is (= 1 (jobs/cancel th/*system* first)))
    (t/is (some? (session-row upload)))
    (th/db-exec! ["UPDATE job SET expires_at = now() - interval '1 minute' WHERE id = ?" first])
    (th/run-task! :jobs-gc {})
    (t/is (nil? (th/db-get :job {:id first})))
    (t/is (= 1 (jobs/cancel th/*system* last)))
    (t/is (nil? (session-row upload)))))

(t/deftest failed-import-retires-its-upload
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        out     (create-import-binfile-job (:id profile) (:default-project-id profile)
                                           :upload-id upload)
        job-id  (:id (:result out))
        claim   (jobs/claim th/*system* {:tenant (cf/get :tenant) :queue :binfile-processing})]
    (t/is (= job-id (:id claim)))
    (binding [jobs/*job-id* job-id
              jobs/*attempt-token* (:attempt-token claim)]
      (t/is (= 1 (jobs/fail th/*system* job-id {:type :internal :code :test-error :hint "test error"}))))
    (t/is (nil? (session-row upload)))))

(t/deftest aborted-import-retires-its-upload
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        out     (create-import-binfile-job (:id profile) (:default-project-id profile)
                                           :upload-id upload)
        job-id  (:id (:result out))
        claim   (jobs/claim th/*system* {:tenant (cf/get :tenant) :queue :binfile-processing})]
    (t/is (= job-id (:id claim)))
    (th/db-exec! ["UPDATE job SET lease_until = now() - interval '1 second' WHERE id = ?" job-id])
    (jobs/reconcile-expired th/*system* (cf/get :tenant))
    (t/is (= "aborted" (:status (jobs/get-job th/*system* job-id))))
    (t/is (nil? (session-row upload)))))

(t/deftest pending-import-keeps-its-upload-during-reconciliation
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        out     (create-import-binfile-job (:id profile) (:default-project-id profile)
                                           :upload-id upload)
        job-id  (:id (:result out))
        session (session-row upload)
        chunks  (th/db-query :upload-session-chunk {:session-id upload})]
    (jobs/reconcile-expired th/*system* (cf/get :tenant))
    (t/is (= "new" (:status (jobs/get-job th/*system* job-id))))
    (t/is (some? session))
    (t/is (= session (session-row upload)))
    (t/is (= 1 (count chunks)))
    (t/is (= chunks (th/db-query :upload-session-chunk {:session-id upload})))))

(defn- submit-import-on-upload
  [profile upload]
  (-> (create-import-binfile-job (:id profile) (:default-project-id profile) :upload-id upload)
      :result :id))

(t/deftest cancelling-shared-imports-concurrently-retires-the-session
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        first   (submit-import-on-upload profile upload)
        second  (submit-import-on-upload profile upload)
        ready   (promise)
        cancel  (fn [id]
                  (future (await-concurrent ready) (jobs/cancel th/*system* id)))
        a       (cancel first)
        b       (cancel second)]
    (deliver ready true)
    (t/is (= [1 1] [(await-concurrent a) (await-concurrent b)]))
    (t/is (nil? (session-row upload)))
    (t/is (empty? (th/db-query :upload-session-chunk {:session-id upload})))))

(t/deftest rolled-back-cancellation-keeps-the-upload-and-its-chunks
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        chunks  (th/db-query :upload-session-chunk {:session-id upload})
        job-id  (submit-import-on-upload profile upload)]
    (with-redefs-fn {#'jobs/run-on-terminal (fn [& _] (throw (ex-info "test rollback" {})))}
      #(t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"test rollback"
                               (jobs/cancel th/*system* job-id))))
    (t/is (= "new" (:status (jobs/get-job th/*system* job-id))))
    (t/is (some? (session-row upload)))
    (t/is (= chunks (th/db-query :upload-session-chunk {:session-id upload})))
    (t/is (empty? (th/db-query :job-event {:job-id job-id})))))

(t/deftest requeue-does-not-retire-the-upload
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        job-id  (submit-import-on-upload profile upload)]
    ;; Imports do not normally opt in. Exercise the retry transition with a
    ;; fixture that has an upload, rather than changing the producer policy.
    (th/db-update! :job {:replay-safe true} {:id job-id})
    (let [claim (jobs/claim th/*system* {:tenant (cf/get :tenant) :queue :binfile-processing})
          cfg   (assoc th/*system* ::jobs/attempt-token (:attempt-token claim))]
      (t/is (= job-id (:id claim)))
      (t/is (= 1 (jobs/retry-job cfg job-id 1 (ct/in-future "1m")
                                 {:type :internal :code :test-error :hint "test error"} :backoff))))
    (t/is (= "retry" (:status (jobs/get-job th/*system* job-id))))
    (t/is (some? (session-row upload)))))

(defn- report-terminal-pid
  [pid f]
  (let [original @#'jobs/get-locked-terminal-job]
    (with-redefs-fn {#'jobs/get-locked-terminal-job
                     (fn [cfg & args]
                       (deliver pid (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"])))
                       (apply original cfg args))}
      f)))

(t/deftest import-admission-wins-before-cancellation-cleans-an-upload
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        first   (submit-import-on-upload profile upload)
        held    (promise)
        release (promise)
        pid     (promise)
        submit  jobs/submit]
    (with-redefs [jobs/submit (fn [cfg params]
                                (let [id (submit cfg params)]
                                  (deliver held true)
                                  (await-concurrent release)
                                  id))]
      (report-terminal-pid
       pid
       (fn []
         (let [admit  (future (submit-import-on-upload profile upload))
               cancel (future (await-concurrent held) (jobs/cancel th/*system* first))]
           (try
             (t/is (true? (await-db-blocked (await-concurrent pid))))
             (finally
               (deliver release true)
               (await-concurrent cancel)
               (await-concurrent admit)))
           (t/is (= 1 (await-concurrent cancel)))
           (t/is (= "cancelled" (:status (jobs/get-job th/*system* first))))
           (t/is (= "new" (:status (jobs/get-job th/*system* (await-concurrent admit)))))
           (t/is (some? (session-row upload)))))))))

(t/deftest cancellation-cleans-the-upload-before-a-waiting-admission
  (let [profile  (th/create-profile* 1)
        upload   (upload-chunked! profile)
        job-id   (submit-import-on-upload profile upload)
        terminal (promise)
        release  (promise)
        pid      (promise)
        validate media-cmd/validate-upload-session
        hook     @#'jobs/run-on-terminal]
    (with-redefs-fn
      {#'jobs/run-on-terminal (fn [& args]
                                (deliver terminal true)
                                (await-concurrent release)
                                (apply hook args))
       #'media-cmd/validate-upload-session
       (fn [cfg & args]
         (deliver pid (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"])))
         (apply validate cfg args))}
      (fn []
        (let [cancel (future (jobs/cancel th/*system* job-id))
              admit  (future
                       (await-concurrent terminal)
                       (create-import-binfile-job (:id profile) (:default-project-id profile)
                                                  :upload-id upload))]
          (try
            (t/is (true? (await-db-blocked (await-concurrent pid))))
            (finally
              (deliver release true)
              (await-concurrent cancel)
              (await-concurrent admit)))
          (t/is (= :not-found (th/ex-type (:error (await-concurrent admit)))))
          (t/is (= "cancelled" (:status (jobs/get-job th/*system* job-id))))
          (t/is (= 1 (count-jobs)))
          (t/is (nil? (session-row upload))))))))

(defn- run-import-preparation
  [claim]
  (th/with-job-checkpoints (:id claim) (:attempt-token claim) (constantly true)
    (fn []
      (let [job-def (jobs/get-job-def (::jobs/defs th/*system*) :import-binfile)
            params  (jobs/decode-params job-def (:params claim))]
        (try
          (let [[path] (@#'import/prepare-upload th/*system* (jobs/make-context claim) params)]
            (fs/delete path)
            :prepared)
          (catch InterruptedException _
            :interrupted)
          (catch clojure.lang.ExceptionInfo cause
            (th/ex-code cause)))))))

(t/deftest import-preparation-can-consume-an-upload-before-cancellation
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        job-id  (submit-import-on-upload profile upload)
        claim   (jobs/claim th/*system* {:tenant (cf/get :tenant) :queue :binfile-processing})
        locked  (promise)
        release (promise)
        pid     (promise)
        consume media-cmd/consume-upload-session]
    (with-redefs [media-cmd/consume-upload-session
                  (fn [& args]
                    (deliver locked true)
                    (await-concurrent release)
                    (apply consume args))]
      (report-terminal-pid
       pid
       (fn []
         (let [prepare (future (run-import-preparation claim))
               cancel  (future (await-concurrent locked) (jobs/cancel th/*system* job-id))]
           (try
             (t/is (true? (await-db-blocked (await-concurrent pid))))
             (finally
               (deliver release true)
               (await-concurrent cancel)
               (await-concurrent prepare)))
           (t/is (contains? #{:prepared :interrupted} (await-concurrent prepare)))
           (t/is (= 1 (await-concurrent cancel)))
           (t/is (= "cancelled" (:status (jobs/get-job th/*system* job-id))))
           (t/is (some? (:deleted-at (session-row upload))))
           (t/is (seq (th/db-query :upload-session-chunk {:session-id upload})))))))))

(t/deftest cancelled-import-cannot-consume-an-upload-after-revocation
  (let [profile  (th/create-profile* 1)
        upload   (upload-chunked! profile)
        job-id   (submit-import-on-upload profile upload)
        claim    (jobs/claim th/*system* {:tenant (cf/get :tenant) :queue :binfile-processing})
        waiting  (promise)
        terminal (promise)
        release  (promise)
        pid      (promise)
        validate media-cmd/validate-upload-session
        hook     @#'jobs/run-on-terminal]
    (with-redefs-fn
      {#'jobs/run-on-terminal (fn [& args]
                                (deliver terminal true)
                                (await-concurrent release)
                                (apply hook args))
       #'media-cmd/validate-upload-session
       (fn [cfg & args]
         (deliver waiting true)
         (await-concurrent terminal)
         (deliver pid (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"])))
         (apply validate cfg args))}
      (fn []
        (let [prepare (future (run-import-preparation claim))
              cancel  (future (await-concurrent waiting) (jobs/cancel th/*system* job-id))]
          (try
            (t/is (true? (await-db-blocked (await-concurrent pid))))
            (finally
              (deliver terminal true)
              (deliver release true)
              (await-concurrent cancel)
              (await-concurrent prepare)))
          (t/is (= :object-not-found (await-concurrent prepare)))
          (t/is (= "cancelled" (:status (jobs/get-job th/*system* job-id))))
          (t/is (nil? (session-row upload)))
          (t/is (empty? (th/db-query :upload-session-chunk {:session-id upload}))))))))

(defn- insert-legacy-import
  [profile-id upload reason]
  (let [id (uuid/next)]
    (th/db-insert! :job {:id         id
                         :tenant     (cf/get :tenant)
                         :queue      "binfile"
                         :name       "import-binfile"
                         :status     "aborted"
                         :profile-id profile-id
                         :params     (db/json (cond-> {} upload (assoc :upload-id upload)))
                         :error      (db/json {:type :internal :code reason :hint "legacy delivery failed"})})
    id))

(defn- get-runbook-candidates
  ([]
   (get-runbook-candidates nil))
  ([profile-id]
   (let [sql (runbook/get-sql "#### Find abandoned uploads" {"<profile-id>" (str profile-id)})]
     (db/tx-run! (assoc th/*system* ::db/read-only true)
                 (fn [cfg]
                   (db/exec! cfg [sql]))))))

(defn- run-upload-cleanup
  [ids & {:as opts}]
  (let [statements (runbook/get-statements "#### Remove abandoned uploads"
                                           {"<approved-job-id>" (str/join "," ids)})]
    (runbook/run-transaction th/*system* statements opts)))

(t/deftest runbook-releases-quota-for-a-verified-abandoned-upload
  (binding [cf/config (assoc cf/config :quotes-upload-sessions-per-profile 1)]
    (let [profile (th/create-profile* 1)
          upload  (upload-chunked! profile)
          chunks  (th/db-query :upload-session-chunk {:session-id upload})
          job-id  (insert-legacy-import (:id profile) upload :lost)
          request {::th/type :create-upload-session ::rpc/profile-id (:id profile) :total-chunks 1}]
      (t/is (= :max-quote-reached (th/ex-code (:error (th/command! request)))))
      (t/is (= [job-id] (mapv :job-id (get-runbook-candidates))))
      (doseq [{:keys [object-id]} chunks]
        (th/db-update! :storage-object {:touched-at nil} {:id object-id}))
      (t/is (= [{:session-id upload :profile-id (:id profile)}] (run-upload-cleanup [job-id])))
      (t/is (empty? (run-upload-cleanup [job-id])))
      (t/is (nil? (session-row upload)))
      (doseq [{:keys [object-id]} chunks]
        (t/is (some? (:touched-at (th/db-get :storage-object {:id object-id})))))
      (t/is (th/success? (th/command! request)))
      (t/is (empty? (get-runbook-candidates)))
      (t/is (= "aborted" (:status (jobs/get-job th/*system* job-id))))
      (t/is (empty? (th/db-query :job-event {:job-id job-id}))))))

(t/deftest runbook-only-removes-uploads-of-selected-jobs
  (let [profile  (th/create-profile* 1)
        selected (upload-chunked! profile)
        unlisted (upload-chunked! profile)
        job-id   (insert-legacy-import (:id profile) selected :lost)]
    (insert-legacy-import (:id profile) unlisted :orphan)
    (t/is (empty? (run-upload-cleanup (repeat 65 job-id))))
    (t/is (= [selected] (mapv :session-id (run-upload-cleanup [job-id]))))
    (t/is (nil? (session-row selected)))
    (t/is (some? (session-row unlisted)))
    (t/is (seq (th/db-query :upload-session-chunk {:session-id unlisted})))))

(t/deftest runbook-rolls-back-session-chunks-and-storage-touches-together
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        job-id  (insert-legacy-import (:id profile) upload :lost)
        chunks  (th/db-query :upload-session-chunk {:session-id upload})]
    (doseq [{:keys [object-id]} chunks]
      (th/db-update! :storage-object {:touched-at nil} {:id object-id}))
    (t/is (= [upload] (mapv :session-id (run-upload-cleanup [job-id] :rollback true))))
    (t/is (some? (session-row upload)))
    (t/is (= (set chunks) (set (th/db-query :upload-session-chunk {:session-id upload}))))
    (doseq [{:keys [object-id]} chunks]
      (t/is (nil? (:touched-at (th/db-get :storage-object {:id object-id})))))))

(t/deftest runbook-diagnostic-filters-before-limiting-the-page
  (let [other  (:id (th/create-profile* 1))
        owner  (th/create-profile* 2)
        upload (uuid/next)
        target (insert-legacy-import (:id owner) (upload-chunked! owner) :lost)]
    (th/db-insert! :upload-session {:id upload :profile-id other :total-chunks 1})
    (th/db-exec! ["INSERT INTO job (id, tenant, queue, name, status, profile_id, params, error)
                   SELECT lpad(to_hex(n), 32, '0')::uuid, ?, 'binfile', 'import-binfile',
                          'aborted', ?, ?, ?
                     FROM generate_series(1, 64) AS n"
                  (cf/get :tenant) other (db/json {:upload-id upload}) (db/json {:code :lost})])
    (let [first-page (get-runbook-candidates)]
      (t/is (= 64 (count first-page)))
      (t/is (every? #(= other (:profile-id %)) first-page)))
    (t/is (= [target] (mapv :job-id (get-runbook-candidates (:id owner)))))))

(t/deftest runbook-keeps-uploads-without-evidence-or-with-an-active-import
  (let [profile    (th/create-profile* 1)
        other      (th/create-profile* 2)
        upload     (upload-chunked! profile)
        consumed   (upload-chunked! profile)
        missing    (upload-chunked! profile)
        no-proof   (upload-chunked! profile)
        legacy     (insert-legacy-import (:id profile) upload :orphan)
        old-shape  (insert-legacy-import (:id profile) nil :lost)
        bad        (insert-legacy-import (:id profile) "not-a-uuid" :lost)
        used       (insert-legacy-import (:id profile) consumed :lost)
        foreign    (insert-legacy-import (:id other) missing :lost)
        wrong-code (insert-legacy-import (:id profile) no-proof :unknown)
        postgres   (insert-legacy-import (:id profile) no-proof :lost)]
    (th/db-update! :upload-session {:deleted-at (ct/now)} {:id consumed})
    (th/db-update! :job {:delivery-mode "postgres"} {:id postgres})
    (t/is (= [legacy] (mapv :job-id (get-runbook-candidates))))
    (let [job (submit-import-on-upload profile upload)]
      ;; An import that confirms after the diagnostic invalidates the evidence
      ;; that the session is unused, including if it belongs to another tenant.
      (th/db-update! :job {:tenant (str (cf/get :tenant) "-other")} {:id job})
      (t/is (empty? (run-upload-cleanup [legacy old-shape bad used foreign wrong-code postgres (uuid/next)])))
      (t/is (empty? (get-runbook-candidates)))
      (t/is (= "new" (:status (jobs/get-job th/*system* job))))
      (t/is (some? (session-row upload)))
      (t/is (some? (:deleted-at (session-row consumed))))
      (t/is (some? (session-row no-proof)))
      (t/is (some? (session-row missing))))))

(t/deftest runbook-skips-an-upload-locked-by-a-new-admission
  (let [profile (th/create-profile* 1)
        upload  (upload-chunked! profile)
        legacy  (insert-legacy-import (:id profile) upload :orphan)
        held    (promise)
        release (promise)
        submit  jobs/submit]
    (t/is (= [legacy] (mapv :job-id (get-runbook-candidates))))
    (with-redefs [jobs/submit (fn [cfg params]
                                (let [id (submit cfg params)]
                                  (deliver held true)
                                  (await-concurrent release)
                                  id))]
      (let [admit (future (submit-import-on-upload profile upload))]
        (try
          (await-concurrent held)
          (run-upload-cleanup [legacy])
          (t/is (some? (session-row upload)))
          (finally
            (deliver release true)
            (await-concurrent admit)))
        (t/is (= "new" (:status (jobs/get-job th/*system* (await-concurrent admit)))))
        (t/is (empty? (get-runbook-candidates)))))))

(t/deftest import-job-family-quota-counts-queued-jobs
  (with-mocks [mock {:target 'app.config/get
                     :return (th/config-get-mock {:quotes-import-jobs-per-profile 1})}]
    (let [profile (th/create-profile* 1)
          upload  (upload-chunked! profile)
          first   (create-import-binfile-job (:id profile) (:default-project-id profile)
                                             :upload-id upload)
          second  (create-import-binfile-job (:id profile) (:default-project-id profile)
                                             :upload-id upload)]
      (t/is (th/success? first))
      (t/is (= :max-quote-reached (th/ex-code (:error second))))
      (t/is (= 1 (count-jobs)))
      (t/is (nil? (:deleted-at (session-row upload)))))))

(t/deftest create-import-binfile-job-refuses-an-upload-of-another-profile
  (let [owner      (th/create-profile* 1)
        other      (th/create-profile* 2)
        session-id (upload-chunked! owner)
        out        (create-import-binfile-job (:id other) (:default-project-id other)
                                              :upload-id session-id)]

    (t/testing "the upload belongs to the profile that made it"
      (t/is (not (th/success? out)))
      (t/is (= :not-found (th/ex-type (:error out)))))

    (t/testing "and it is not consumed by the attempt"
      (t/is (nil? (:deleted-at (session-row session-id)))))

    (t/testing "nor is any job created"
      (t/is (zero? (count-jobs))))))

(t/deftest create-import-binfile-job-checks-the-edition-permission
  (let [owner      (th/create-profile* 1)
        other      (th/create-profile* 2)
        session-id (upload-chunked! other)
        out        (create-import-binfile-job (:id other) (:default-project-id owner)
                                              :upload-id session-id)]

    (t/testing "a job that cannot edit the destination is refused"
      (t/is (not (th/success? out))))

    (t/testing "before the upload is assembled"
      (t/is (nil? (:deleted-at (session-row session-id)))))

    (t/testing "and no job is created"
      (t/is (zero? (count-jobs))))))

(t/deftest create-import-binfile-job-refuses-a-version-that-does-not-exist
  (let [profile    (th/create-profile* 1)
        session-id (upload-chunked! profile)
        ;; the chunks of the upload are alive: the GC reclaims them later
        before     (live-storage-objects)
        out        (create-import-binfile-job (:id profile) (:default-project-id profile)
                                              :params {:project-id (:default-project-id profile)
                                                       :name       "imported"
                                                       :version    2}
                                              :upload-id session-id)]

    (t/is (not (th/success? out)))
    (t/is (= :params-validation (th/ex-code (:error out))))
    (t/is (zero? (count-jobs)))

    (t/testing "no package was staged for it"
      (t/is (= before (live-storage-objects))))

    (t/testing "and the upload is not consumed by the rejection"
      (t/is (nil? (:deleted-at (session-row session-id)))))

    (t/testing "so nothing had to be assembled either"
      (t/is (empty? (assembled-tempfiles))))))

(t/deftest create-import-binfile-job-rejects-malformed-params-before-assembling
  ;; the shape of the caller params is checked before the chunks are
  ;; assembled: a name over the limit never copies the package to disk
  (let [profile    (th/create-profile* 1)
        session-id (upload-chunked! profile)
        before     (live-storage-objects)
        out        (with-redefs [media-cmd/assemble-upload-chunks
                                 (fn [& _]
                                   (throw (ex-info "assembled" {})))]
                     (create-import-binfile-job (:id profile) (:default-project-id profile)
                                                :params {:project-id (:default-project-id profile)
                                                         :name       (apply str (repeat 251 "x"))}
                                                :upload-id session-id))]

    (t/is (not (th/success? out)))
    (t/is (= :params-validation (th/ex-code (:error out))))
    (t/is (zero? (count-jobs)))

    (t/testing "no package was staged for it"
      (t/is (= before (live-storage-objects))))

    (t/testing "so nothing had to be assembled either"
      (t/is (empty? (assembled-tempfiles))))))

(t/deftest create-import-binfile-job-defers-corrupt-package-validation
  (let [profile    (th/create-profile* 1)
        ;; a header that says "version 3" (the zip magic) over bytes that
        ;; are not a zip at all: what fails is reading the manifest, once
        ;; the chunks have already been assembled
        session-id (upload-chunked! profile
                                    :content (str "PK\u0003\u0004" "not a zip"))
        before     (live-storage-objects)
        out        (create-import-binfile-job (:id profile) (:default-project-id profile)
                                              :upload-id session-id)]

    (t/is (th/success? out))
    (t/is (= 1 (count-jobs)))

    (t/testing "no package was staged"
      (t/is (= before (live-storage-objects))))

    (t/testing "and the file assembled from the chunks is gone"
      (t/is (empty? (assembled-tempfiles))))))

(t/deftest create-import-binfile-job-releases-the-package-when-the-submit-fails
  (let [profile    (th/create-profile* 1)
        session-id (upload-chunked! profile)
        ;; the chunks of the upload are alive: the GC reclaims them later
        before     (live-storage-objects)
        out        (with-redefs [jobs/submit (fn [& _]
                                               (ex/raise :type :internal
                                                         :code :boom
                                                         :hint "cannot create the job"))]
                     (create-import-binfile-job (:id profile) (:default-project-id profile)
                                                :upload-id session-id))]

    (t/testing "the failure reaches the caller"
      (t/is (not (th/success? out))))

    (t/testing "the staged package does not stay alive"
      (t/is (= before (live-storage-objects))))

    (t/testing "and no job row was left behind"
      (t/is (zero? (count-jobs))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; READ
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- get-job!
  [profile-id job-id]
  (th/command! {::th/type       :get-job
                ::rpc/profile-id profile-id
                :id             job-id}))

(defn- claim-job
  "Claim the pending binfile job and return the cfg for its attempt."
  [job-id]
  (let [claim (jobs/claim th/*system* {:tenant (cf/get :tenant) :queue :binfile-processing})]
    (t/is (= job-id (:id claim)))
    (assoc th/*system* ::jobs/attempt-token (:attempt-token claim))))

(t/deftest get-job-answers-with-the-state-of-the-job
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (:id (:result (create-export-binfile-job (:id profile) #{file-id})))
        out     (get-job! (:id profile) job-id)]

    (t/is (th/success? out))
    (let [result (:result out)]
      (t/is (= job-id (:id result)))
      (t/is (= "pending" (:status result)))
      (t/is (= "export-binfile" (:name result)))
      (t/is (ct/inst? (:created-at result)))
      (t/is (nil? (:expires-at result)))

      (t/testing "a job that has not finished has nothing to report yet"
        (t/is (not (contains? result :result)))
        (t/is (not (contains? result :error)))))))

(t/deftest get-job-hides-a-historical-retry-error
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (:id (:result (create-export-binfile-job (:id profile) #{file-id})))
        error   {:type ::wrk/retry :code :job-owner-busy :hint "job owner is busy"}]
    (claim-job job-id)
    (th/db-update! :job {:status "retry" :error (db/json error) :scheduled-at (ct/in-future "1h")
                         :lease-until nil :attempt-token nil} {:id job-id})
    (th/db-insert! :job-event {:job-id job-id :kind "retry"
                               :payload (db/json {:attempt 1 :reason "noop"})})
    (let [result (:result (get-job! (:id profile) job-id))
          stored (jobs/get-job th/*system* job-id)]
      (t/is (= "pending" (:status result)))
      (t/is (not (contains? result :error)))
      (t/is (= :job-owner-busy (:code (jobs/decode-job-error (:error stored))))))
    (th/db-exec! ["UPDATE job SET scheduled_at = clock_timestamp() WHERE id = ?" job-id])
    (claim-job job-id)
    (let [result (:result (get-job! (:id profile) job-id))
          stored (jobs/get-job th/*system* job-id)]
      (t/is (= "running" (:status result)))
      (t/is (not (contains? result :error)))
      (t/is (= :job-owner-busy (:code (jobs/decode-job-error (:error stored))))))))

(t/deftest get-job-answers-with-the-result-of-a-finished-job
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        ttl     (ct/duration "1h")
        job-id  (:id (:result (create-export-binfile-job (:id profile) #{file-id})))
        cfg     (claim-job job-id)]

    (binding [cf/config (assoc cf/config :jobs-user-ttl ttl)]
      (t/is (pos? (jobs/complete cfg :job-id job-id
                                 :result {:value 42 :file-ids [file-id]}))))

    (let [result (:result (get-job! (:id profile) job-id))
          job    (jobs/get-job th/*system* job-id)]
      (t/is (= "completed" (:status result)))
      (t/is (= (ct/plus (:completed-at job) ttl) (:expires-at result)))
      (t/testing "the result comes back as the map the handler produced"
        ;; the row holds plain json, so a uuid comes back as the text it is
        (t/is (= {:value 42 :file-ids [(str file-id)]} (:result result))))
      (t/is (not (contains? result :error))))))

(t/deftest get-job-answers-with-the-error-of-a-failed-job
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (:id (:result (create-export-binfile-job (:id profile) #{file-id})))
        cfg     (claim-job job-id)]

    (t/is (pos? (jobs/fail cfg job-id {:type :internal
                                       :code :boom
                                       :hint "boom"})))

    (let [result (:result (get-job! (:id profile) job-id))]
      (t/is (= "failed" (:status result)))
      (t/testing "the error is the public summary, with its keywords back"
        (t/is (= {:type :internal :code :boom :hint "boom"} (:error result))))
      (t/testing "and it carries no result"
        (t/is (not (contains? result :result)))))))

(t/deftest get-job-answers-with-the-error-of-an-aborted-job
  (let [profile (th/create-profile* 1)
        job-id  (submit-import-on-upload profile (upload-chunked! profile))]
    (claim-job job-id)
    (th/db-exec! ["UPDATE job SET lease_until = now() - interval '1 second' WHERE id = ?" job-id])
    (jobs/reconcile-expired th/*system* (cf/get :tenant))
    (let [result (:result (get-job! (:id profile) job-id))]
      (t/is (= "aborted" (:status (jobs/get-job th/*system* job-id))))
      (t/is (= "failed" (:status result)))
      (t/is (= :attempt-result-unknown (get-in result [:error :code]))))))

(t/deftest get-job-hides-a-job-of-another-profile
  (let [owner   (th/create-profile* 1)
        other   (th/create-profile* 2)
        file-id (first (:file-ids (import-fixture! owner)))
        job-id  (:id (:result (create-export-binfile-job (:id owner) #{file-id})))]

    (t/testing "the owner reads it"
      (t/is (th/success? (get-job! (:id owner) job-id))))

    (t/testing "another profile gets the answer of a job that does not exist"
      (let [out (get-job! (:id other) job-id)]
        (t/is (not (th/success? out)))
        (t/is (= :not-found (th/ex-type (:error out))))))

    (t/testing "and so does an unknown id"
      (let [out (get-job! (:id owner) (uuid/next))]
        (t/is (not (th/success? out)))
        (t/is (= :not-found (th/ex-type (:error out))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; CANCEL
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- cancel-job
  [profile-id job-id]
  (th/command! {::th/type       :cancel-job
                ::rpc/profile-id profile-id
                :id             job-id}))

(t/deftest cancel-job-cancels-a-running-job
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (:id (:result (create-export-binfile-job (:id profile) #{file-id})))]

    (claim-job job-id)

    (let [out (cancel-job (:id profile) job-id)]
      (t/is (th/success? out))
      (t/testing "the answer names the cancelled job"
        (t/is (= job-id (:id (:result out))))
        (t/is (= "cancelled" (:status (:result out)))))
      (t/testing "and the row is cancelled"
        (t/is (= "cancelled" (:status (jobs/get-job th/*system* job-id)))))
      (let [job (:result (get-job! (:id profile) job-id))]
        (t/is (= "failed" (:status job)))
        (t/is (not (contains? job :error)))))))

(t/deftest cancel-job-hides-a-job-of-another-profile
  (let [owner   (th/create-profile* 1)
        other   (th/create-profile* 2)
        file-id (first (:file-ids (import-fixture! owner)))
        job-id  (:id (:result (create-export-binfile-job (:id owner) #{file-id})))]

    (t/testing "another profile gets the answer of a job that does not exist"
      (let [out (cancel-job (:id other) job-id)]
        (t/is (not (th/success? out)))
        (t/is (= :not-found (th/ex-type (:error out))))))

    (t/testing "and the job keeps running untouched"
      (claim-job job-id)
      (t/is (= "running" (:status (jobs/get-job th/*system* job-id)))))))

(t/deftest cancel-job-answers-a-finished-job-without-error
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (:id (:result (create-export-binfile-job (:id profile) #{file-id})))
        cfg     (claim-job job-id)]

    (t/is (pos? (jobs/complete cfg :job-id job-id
                               :result {:value 42})))

    (t/testing "cancelling what is already over answers its state"
      (let [out (cancel-job (:id profile) job-id)]
        (t/is (th/success? out))
        (t/is (= "completed" (:status (:result out))))))))

(t/deftest cancel-job-rejects-a-malformed-id
  (let [profile (th/create-profile* 1)
        out     (cancel-job (:id profile) "nope")]
    (t/is (not (th/success? out)))
    (t/is (= :validation (th/ex-type (:error out))))))
