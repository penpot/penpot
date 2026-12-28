;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.binfile-jobs-test
  "Binfile adapter checkpoints and the two durable job definitions."
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.jobs :as bfj]
   [app.binfile.v1 :as v1]
   [app.binfile.v3 :as v3]
   [app.common.data :as d]
   [app.common.features :as cfeat]
   [app.common.files.changes-builder :as pcb]
   [app.common.time :as ct]
   [app.common.types.tokens-lib :as ctob]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.http.debug :as debug]
   [app.http.session :as session]
   [app.jobs :as jobs]
   [app.jobs.storage :as js]
   [app.main :as main]
   [app.nitrate :as nitrate]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.binfile :as binfile]
   [app.rpc.commands.teams :as teams]
   [app.storage :as sto]
   [app.storage.tmp :as tmp]
   [app.tasks.export-binfile :as export-binfile]
   [app.util.events :as events]
   [app.worker.runner :as runner]
   [backend-tests.binfile-test :as binfile-test]
   [backend-tests.helpers :as th]
   [clojure.java.io :as jio]
   [clojure.string :as str]
   [clojure.test :as t]
   [datoteka.fs :as fs]
   [datoteka.io :as io]
   [integrant.core :as ig]
   [yetti.response :as yres])
  (:import
   java.util.zip.ZipEntry
   java.util.zip.ZipFile
   java.util.zip.ZipOutputStream))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private fixture
  "A real penpot export, the same fixture the binfile tests read."
  "backend_tests/test_files/svg-attrs-camel-case.penpot")

(defn- fixture-path
  []
  (-> fixture io/resource jio/file))

(defn- fixture-with-entries
  ([entries] (fixture-with-entries entries (constantly false)))
  ([entries skip?]
   (let [output (tmp/tempfile :suffix ".zip")]
     (with-open [input (ZipFile. (fixture-path))
                 out   (ZipOutputStream. (io/output-stream output))]
       (doseq [entry (enumeration-seq (.entries input))
               :when (not (skip? (.getName entry)))]
         (.putNextEntry out (ZipEntry. (.getName entry)))
         (with-open [stream (.getInputStream input entry)]
           (jio/copy stream out))
         (.closeEntry out))
       (doseq [[path content] entries]
         (.putNextEntry out (ZipEntry. path))
         (.write out ^bytes content)
         (.closeEntry out)))
     output)))

(defn- import-fixture!
  "A file in the default project of the profile, imported from the
  fixture through the core."
  [profile]
  (-> th/*system*
      (assoc ::bfc/project-id (:default-project-id profile))
      (assoc ::bfc/profile-id (:id profile))
      (assoc ::bfc/team-id (:default-team-id profile))
      (assoc ::bfc/input (fixture-path))
      (v3/import-files!)))

(defn- job-cfg
  "Give direct adapter calls the token of the running attempt."
  [job-id]
  (th/get-attempt-cfg th/*system* job-id))

(defn- job-context
  [job-id]
  (jobs/make-context (jobs/get-job th/*system* job-id)))

(defn- update-tokens
  [profile file changes]
  (let [out (th/command! {::th/type :update-file-v2
                          ::rpc/profile-id (:id profile)
                          :id (:id file)
                          :session-id (uuid/random)
                          :revn 0
                          :vern 0
                          :features cfeat/supported-features
                          :commits [(th/editor-commit changes)]})]
    (t/is (nil? (:error out)))))

(defn- prepare-unlinked-tokens
  [profile source-owner]
  (let [file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        source  (th/create-file* 2 {:profile-id (:id source-owner)
                                    :project-id (:default-project-id source-owner)
                                    :is-shared true})
        set-id  (uuid/next)
        tokens  (-> (ctob/make-tokens-lib)
                    (ctob/add-set (ctob/make-token-set :id set-id :name "private"))
                    (ctob/add-token set-id (ctob/make-token :id (uuid/next)
                                                            :name "secret"
                                                            :type :opacity
                                                            :value 0.7)))]
    (update-tokens source-owner source
                   (-> (pcb/empty-changes nil)
                       (pcb/with-library-data (:data source))
                       (pcb/set-tokens-lib tokens)
                       :redo-changes))
    (update-tokens profile file
                   (-> (pcb/empty-changes nil)
                       (pcb/with-library-data (:data file))
                       (pcb/set-tokens-source (:id source))
                       :redo-changes))
    {:file file :source source}))

(defn- submit-export
  [profile-id file-ids export-type]
  (jobs/submit th/*system* {::jobs/name :export-binfile
                            ::jobs/queue :binfile
                            ::jobs/profile-id profile-id
                            ::jobs/params {:file-ids file-ids :export-type export-type}}))

(defn- invoke-export
  [job-id]
  (let [job (th/claim-job th/*system* job-id)]
    (assert (= job-id (:id job)) "expected to claim the export job")
    (th/run-claimed-handler th/*system* job-id (:params job))))

(defn- run-settled-job
  "Run a binfile job with the real dispatcher and observe its committed ledger."
  [job-id]
  (th/run-binfile-jobs [job-id])
  (jobs/get-job th/*system* job-id))

(defn- assert-package-has-tokens
  [file input]
  (with-open [zip (ZipFile. (.toFile ^java.nio.file.Path input))]
    (let [entry (.getEntry zip (str "files/" (:id file) "/tokens.json"))]
      (t/is (some? entry))
      (when entry
        (t/is (re-find #"secret" (slurp (.getInputStream zip entry))))))))

(defn- assert-export-has-tokens
  [profile file result]
  (assert-package-has-tokens
   file
   (js/load-input th/*system* {:profile-id (:id profile)
                               :resource-id (:resource-id result)})))

(defn- make-migration-pending
  [file]
  (let [migration {:file-id (:id file) :name "0031-migrate-stroke-width-token-attr"}]
    (assert (th/db-get :file-migration migration) "expected the migration to have run at creation")
    (th/db-delete! :file-migration migration)
    migration))

(defn- run-export!
  "Run the export adapter with a local checkpoint sink."
  [cfg context file-ids export-type output & {:keys [variant checkpoint]
                                              :or {checkpoint (constantly true)}}]
  (let [cfg (bfc/export-cfg cfg {:file-ids    file-ids
                                 :export-type export-type
                                 :profile-id  (:profile-id context)
                                 :variant     variant
                                 :output      output})]
    (bfj/check-active cfg context)
    (th/with-job-checkpoints (:id context) (::jobs/attempt-token cfg) checkpoint
      #(bfj/run cfg context v3/export-files!))))

(defn- run-import!
  "Run the import adapter with a local checkpoint sink. The handler tests
  cover the project touch."
  [cfg context {:keys [profile-id project-id team name input version checkpoint]
                :or {checkpoint (constantly true)}}]
  (bfj/check-active cfg context)
  (let [cfg (bfc/import-cfg cfg {:profile-id profile-id
                                 :project-id project-id
                                 :team       team
                                 :name       name
                                 :input      input})]
    (th/with-job-checkpoints (:id context) (::jobs/attempt-token cfg) checkpoint
      #(bfj/run cfg context
                (fn [cfg]
                  (case (int version)
                    1 (v1/import-files! cfg)
                    3 (v3/import-files! cfg)
                    (throw (ex-info "unsupported binfile version"
                                    {:type    :validation
                                     :code    :unsupported-version
                                     :version version}))))))))

(defn- progress-events
  "The progress events of a job, oldest first, with decoded payloads."
  [job-id]
  (->> (th/db-exec! ["SELECT payload FROM job_event
                       WHERE job_id = ? AND kind = 'progress'
                       ORDER BY created_at ASC, id ASC"
                     job-id])
       (mapv #(jobs/decode-progress (:payload %)))))

(defn- export-link-later-package
  "A package of one file that uses a shared library, exported so the
  library is resolved while importing. The library of the package is gone
  afterwards and two replacements share its name, so the import cannot
  link it by itself and leaves the file pending resolution."
  [profile]
  (let [library (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared  true
                                    :name       "Icons Library"})
        file    (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared  false})
        output  (tmp/tempfile :suffix ".zip")]

    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file)
                 :library-file-id (:id library)})

    (v3/export-files! (-> th/*system*
                          (assoc ::bfc/file-ids #{(:id file)})
                          (assoc ::bfc/export-type :link-later)
                          (assoc ::bfc/output (io/output-stream output))))

    (db/update! th/*system* :file
                {:deleted-at (ct/now)}
                {:id (:id library)})

    (th/create-file* 3 {:profile-id (:id profile)
                        :project-id (:default-project-id profile)
                        :is-shared  true
                        :name       "Icons Library"})
    (th/create-file* 4 {:profile-id (:id profile)
                        :project-id (:default-project-id profile)
                        :is-shared  true
                        :name       "Icons Library"})

    {:library-id (:id library)
     :output     output}))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; ADAPTER
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest export-through-the-adapter-produces-the-artifact
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (th/create-job* :export-binfile {:profile-id (:id profile)})
        output  (tmp/tempfile* :suffix ".penpot")
        reports (atom [])]

    (run-export! (job-cfg job-id) (job-context job-id)
                 #{file-id} :detach-libraries output :checkpoint #(swap! reports conj %))

    (t/testing "the artifact is a penpot file with its manifest"
      (t/is (fs/exists? output))
      (t/is (= [file-id] (mapv :id (:files (v3/get-manifest th/*system* output))))))

    (t/testing "the progress of the core became milestones of the job"
      (let [events @reports]
        (t/is (pos? (count events)))
        (t/is (every? keyword? (map :stage events)))
        (t/testing "the first one is the file in course, with its position"
          (let [event (first events)]
            (t/is (= :files (:stage event)))
            (t/is (= {:current 1 :total 1} (get-in event [:counters :files])))))
        (t/testing "and nothing else: the event is the stage and the counters"
          (t/is (every? #(<= (count (keys %)) 2) events)))))))

(t/deftest the-variant-of-the-params-chooses-the-layout
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (th/create-job* :export-binfile {:profile-id (:id profile)})
        context (job-context job-id)]

    (t/testing "a compact export embeds the shapes and marks version 2"
      (let [output (tmp/tempfile* :suffix ".penpot")]
        (run-export! (job-cfg job-id) context #{file-id} :detach-libraries output
                     :variant :compact)
        (t/is (= 2 (:version (v3/get-manifest th/*system* output))))))

    (t/testing "and an explicit verbose export marks version 1"
      (let [output (tmp/tempfile* :suffix ".penpot")]
        (run-export! (job-cfg job-id) context #{file-id} :detach-libraries output
                     :variant :verbose)
        (t/is (= 1 (:version (v3/get-manifest th/*system* output))))))))

(t/deftest import-through-the-adapter-imports-the-package
  (let [profile  (th/create-profile* 1)
        team     (teams/get-team th/*system*
                                 :profile-id (:id profile)
                                 :project-id (:default-project-id profile))
        staged   (js/put-resource th/*system* (:id profile)
                                  {:content  (sto/content (fixture-path))
                                   :filename "package.penpot"
                                   :mtype    "application/zip"})
        job-id   (th/create-job* :import-binfile {:profile-id (:id profile)
                                                  :resource-id (:resource-id staged)})
        reports  (atom [])
        context  (job-context job-id)
        result   (run-import! (job-cfg job-id) context
                              {:profile-id (:id profile)
                               :project-id (:default-project-id profile)
                               :team       team
                               :name       "imported"
                               :input      (js/load-input th/*system* context)
                               :version    3
                               :checkpoint #(swap! reports conj %)})]

    (t/testing "the package is imported in the destination project"
      (t/is (= 1 (count (:file-ids result)))))

    (t/testing "the job reported its progress"
      (t/is (seq @reports)))))

(t/deftest the-adapter-composes-a-milestone-per-tap
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (th/create-job* :export-binfile {:profile-id (:id profile)})
        reports (atom [])]

    ;; Capture every checkpoint before the controller coalesces durable events.
    (run-export! (job-cfg job-id) (job-context job-id)
                 #{file-id} :detach-libraries (tmp/tempfile* :suffix ".penpot")
                 :checkpoint #(swap! reports conj %))

    (t/testing "the file opens the run with its position"
      (let [event (first @reports)]
        (t/is (= :files (:stage event)))
        (t/is (= {:current 1 :total 1} (get-in event [:counters :files])))))

    (t/testing "the stages inside the file carry it as context, with their own counter"
      (let [event (first (filter #(= :pages (:stage %)) @reports))]
        (t/is (= {:current 1 :total 1} (get-in event [:counters :files])))
        (t/is (pos? (get-in event [:counters :pages :current])))
        (t/is (pos? (get-in event [:counters :pages :total])))))

    (t/testing "a stage outside a file carries no file context"
      (let [events (filter #(= :storage-objects (:stage %)) @reports)]
        (t/is (pos? (count events)))
        (t/is (every? #(nil? (get-in % [:counters :files])) events))))

    (t/testing "and every milestone is a stage and its counters, and nothing else"
      (t/is (every? #(<= (count (keys %)) 2) @reports)))))

(t/deftest a-tap-carries-the-outer-counters-in-course
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (th/create-job* :export-binfile {:profile-id (:id profile)})
        taps    (atom [])]

    ;; the taps themselves, before the adapter turns them into events
    (with-redefs [events/tap (fn [_type data] (swap! taps conj data))]
      (run-export! (job-cfg job-id) (job-context job-id)
                   #{file-id} :detach-libraries
                   (tmp/tempfile* :suffix ".penpot")))

    (t/testing "the tap that opens the file carries the outer counters"
      (let [tap (first (filter #(= :file (:section %)) @taps))]
        (t/is (= {:files {:current 1 :total 1}} (:outer-counters tap)))))

    (t/testing "every tap inside the file carries them as context"
      (let [inner (filter #(some? (:file-id %)) @taps)]
        (t/is (pos? (count inner)))
        (t/is (every? #(= {:files {:current 1 :total 1}} (:outer-counters %)) inner))))

    (t/testing "a tap outside a file carries no outer counters"
      (let [outside (filter #(= :storage-object (:section %)) @taps)]
        (t/is (pos? (count outside)))
        (t/is (every? #(nil? (:outer-counters %)) outside))))))

(t/deftest a-milestone-merges-outer-counters-with-its-own
  (let [milestone @#'bfj/milestone]
    (t/testing "outer scopes survive next to the counter of the stage"
      (t/is (= {:stage :pages
                :counters {:teams {:current 1 :total 1}
                           :projects {:current 2 :total 2}
                           :files {:current 1 :total 4}
                           :pages {:current 2 :total 5}}}
               (milestone {:section :page
                           :current 2 :total 5
                           :outer-counters {:teams {:current 1 :total 1}
                                            :projects {:current 2 :total 2}
                                            :files {:current 1 :total 4}}}))))
    (t/testing "a file tap needs no own counter, the outer one is enough"
      (t/is (= {:stage :files
                :counters {:files {:current 1 :total 2}}}
               (milestone {:section :file
                           :outer-counters {:files {:current 1 :total 2}}}))))))

(t/deftest entering-a-file-keeps-the-counters-of-the-outer-scopes
  (let [cfg  {::v3/outer-counters {:teams {:current 1 :total 1}}}
        cfg' (@#'v3/with-outer-counter cfg :files {:current 2 :total 4})]
    (t/is (= {:teams {:current 1 :total 1}
              :files {:current 2 :total 4}}
             (::v3/outer-counters cfg')))))

(t/deftest the-import-adapter-composes-the-same-milestones
  (let [profile (th/create-profile* 1)
        team    (teams/get-team th/*system*
                                :profile-id (:id profile)
                                :project-id (:default-project-id profile))
        staged  (js/put-resource th/*system* (:id profile)
                                 {:content  (sto/content (fixture-path))
                                  :filename "package.penpot"
                                  :mtype    "application/zip"})
        job-id  (th/create-job* :import-binfile {:profile-id (:id profile)
                                                 :resource-id (:resource-id staged)})
        context (job-context job-id)
        reports (atom [])]

    (with-redefs [jobs/heartbeat (fn [_cfg & {:as options}]
                                   (swap! reports conj (:progress options))
                                   1)]
      (run-import! (job-cfg job-id) context
                   {:profile-id (:id profile)
                    :project-id (:default-project-id profile)
                    :team       team
                    :name       "imported"
                    :input      (js/load-input th/*system* context)
                    :version    3}))

    (t/testing "the run opens with the manifest, which has no units to count"
      (let [event (first @reports)]
        (t/is (= :manifest (:stage event)))
        (t/is (nil? (:counters event)))))

    (t/testing "the file carries its position"
      (let [event (first (filter #(= :files (:stage %)) @reports))]
        (t/is (= {:current 1 :total 1} (get-in event [:counters :files])))))

    (t/testing "a stage inside the file carries it as context, with its own counter"
      (let [event (first (filter #(= :pages (:stage %)) @reports))]
        (t/is (= {:current 1 :total 1} (get-in event [:counters :files])))
        (t/is (pos? (get-in event [:counters :pages :current])))
        (t/is (pos? (get-in event [:counters :pages :total])))))

    (t/testing "and every milestone is a stage and its counters, and nothing else"
      (t/is (every? #(<= (count (keys %)) 2) @reports)))))

(t/deftest a-job-that-is-no-longer-active-stops-the-work
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (th/create-job* :export-binfile {:profile-id (:id profile)})
        cfg     (job-cfg job-id)
        context (job-context job-id)]

    (t/testing "a running job is active, and answers with the cfg to thread it"
      (t/is (identical? cfg (bfj/check-active cfg context))))

    (t/testing "a cancelled job is not"
      (th/db-update! :job {:status "cancelled"} {:id job-id})
      (let [cause (try (bfj/check-active cfg context) nil
                       (catch Throwable raised raised))]
        (t/is (= :interrupt (th/ex-type cause)))
        (t/is (= "cancelled" (:status (ex-data cause))))))

    (t/testing "so the export stops at its next progress point"
      (let [output (tmp/tempfile* :suffix ".penpot")
            cause  (try
                     (run-export! cfg context
                                  #{file-id} :detach-libraries output)
                     nil
                     (catch Throwable raised raised))]
        (t/is (= :interrupt (th/ex-type cause)))
        (t/is (zero? (count (progress-events job-id))))))

    (t/testing "a job that already completed is not active either"
      (th/db-update! :job {:status "completed"} {:id job-id})
      (let [cause (try (bfj/check-active cfg context) nil
                       (catch Throwable raised raised))]
        (t/is (= :interrupt (th/ex-type cause)))))

    (t/testing "and neither is a job row that is gone"
      (th/db-force-delete :job {:id job-id})
      (let [cause (try (bfj/check-active cfg context) nil
                       (catch Throwable raised raised))]
        (t/is (= :interrupt (th/ex-type cause)))
        (t/is (= "gone" (:status (ex-data cause))))))))

(t/deftest an-interrupted-beat-stops-the-core-at-its-tap
  (let [steps   (atom [])
        context {:id (uuid/next)}
        cause   (ex-info "the job is no longer active"
                         {:type :interrupt :code :job-interrupted})]
    (with-redefs [jobs/heartbeat (fn [& _] (throw cause))]
      (let [raised (try (bfj/run th/*system* context
                                 (fn [_cfg]
                                   (swap! steps conj :before)
                                   ;; the sink calls the beat
                                   ;; inline, so its interrupt
                                   ;; aborts the run here
                                   (events/tap :progress {:section :file})
                                   (swap! steps conj :after)))
                        nil
                        (catch Throwable stopped stopped))]
        (t/is (= :interrupt (:type (ex-data raised))))
        (t/is (= :job-interrupted (:code (ex-data raised))))
        (t/is (= [:before] @steps)
              "the core stopped at its next tap, the step after never ran")))))

(t/deftest cancelling-during-the-v3-prescan-stops-before-storage-writes
  (let [profile (th/create-profile* 1)
        team    (teams/get-team th/*system*
                                :profile-id (:id profile)
                                :project-id (:default-project-id profile))
        job-id  (th/create-job* :import-binfile {:profile-id (:id profile)})
        context (job-context job-id)
        reports (atom [])
        before  (count (th/db-exec! ["SELECT id FROM storage_object"]))
        cause   (ex-info "interrupted" {:type :interrupt :code :job-interrupted})
        raised  (with-redefs [jobs/heartbeat
                              (fn [_cfg & {:as options}]
                                (swap! reports conj (:progress options))
                                (when (= 2 (count @reports))
                                  (throw cause))
                                1)]
                  (try
                    (run-import! (job-cfg job-id) context
                                 {:profile-id (:id profile)
                                  :project-id (:default-project-id profile)
                                  :team team
                                  :name "interrupted"
                                  :input (fixture-path)
                                  :version 3})
                    nil
                    (catch Throwable error error)))]
    (t/is (= :job-interrupted (:code (ex-data raised))))
    (t/is (= [{:stage :manifest} {:stage :manifest}] @reports))
    (t/is (= before (count (th/db-exec! ["SELECT id FROM storage_object"]))))
    (t/is (empty? (th/db-query :file {:project-id (:default-project-id profile)})))
    (t/is (empty? (th/db-exec! ["SELECT id FROM file_media_object"])))
    (t/is (empty? (th/db-exec! ["SELECT file_id FROM file_tagged_object_thumbnail"])))))

(t/deftest v3-storage-progress-counts-only-referenced-entries
  (let [profile (th/create-profile* 1)
        team    (teams/get-team th/*system*
                                :profile-id (:id profile)
                                :project-id (:default-project-id profile))
        job-id  (th/create-job* :import-binfile {:profile-id (:id profile)})
        reports (atom [])]
    (with-redefs [jobs/heartbeat (fn [_cfg & {:as options}]
                                   (swap! reports conj (:progress options))
                                   1)]
      (run-import! (job-cfg job-id) (job-context job-id)
                   {:profile-id (:id profile)
                    :project-id (:default-project-id profile)
                    :team team
                    :name "imported"
                    :input (fixture-with-entries
                            {(str "objects/" (uuid/next) ".json")
                             (.getBytes "{}" "UTF-8")})
                    :version 3}))
    (let [counters (->> @reports
                        (filter #(= :storage-objects (:stage %)))
                        (mapv #(get-in % [:counters :storage-objects])))
          total    (count counters)]
      (t/is (pos? total))
      (t/is (< total 10))
      (t/is (= (mapv (fn [n] {:current n :total total}) (range 1 (inc total)))
               counters)))))

(t/deftest v3-ignores-invalid-metadata-of-a-foreign-file
  (let [profile (th/create-profile* 1)
        file-id (uuid/next)
        entry   (str "files/" file-id "/media/" (uuid/next) ".json")
        input   (fixture-with-entries {entry (.getBytes "{}" "UTF-8")})
        result  (v3/import-files! (-> th/*system*
                                      (assoc ::bfc/project-id (:default-project-id profile))
                                      (assoc ::bfc/profile-id (:id profile))
                                      (assoc ::bfc/team-id (:default-team-id profile))
                                      (assoc ::bfc/input input)))]
    (t/is (= 1 (count (:file-ids result))))))

(t/deftest v3-does-not-persist-objects-referenced-only-by-a-foreign-file
  (let [profile   (th/create-profile* 1)
        file-id   (uuid/next)
        page-id   (uuid/next)
        frame-id  (uuid/next)
        object-id (uuid/next)
        content   (.getBytes (str "unique-image-content-" (uuid/next)) "UTF-8")
        hash      (sto/calculate-hash (sto/content content))
        thumb     (format "{\"fileId\":\"%s\",\"pageId\":\"%s\",\"frameId\":\"%s\",\"tag\":\"frame\",\"mediaId\":\"%s\"}"
                          file-id page-id frame-id object-id)
        metadata  (format "{\"id\":\"%s\",\"size\":%d,\"contentType\":\"image/png\",\"bucket\":\"file-object-thumbnail\",\"hash\":\"%s\"}"
                          object-id (alength content) hash)
        input     (fixture-with-entries
                   {(str "files/" file-id "/thumbnails/frame/" page-id "/" frame-id ".json")
                    (.getBytes thumb "UTF-8")
                    (str "objects/" object-id ".json") (.getBytes metadata "UTF-8")
                    (str "objects/" object-id ".png") content})
        result    (v3/import-files! (-> th/*system*
                                        (assoc ::bfc/project-id (:default-project-id profile))
                                        (assoc ::bfc/profile-id (:id profile))
                                        (assoc ::bfc/team-id (:default-team-id profile))
                                        (assoc ::bfc/input input)))]
    (t/is (= 1 (count (:file-ids result))))
    (t/is (empty? (th/db-exec! ["SELECT id FROM storage_object WHERE metadata->>'hash' = ? OR metadata->>'~:hash' = ?"
                                hash hash])))))

(t/deftest v3-prescan-charges-the-text-budget-only-once
  (let [profile   (th/create-profile* 1)
        file-id   (:id (first (:files (v3/get-manifest th/*system* (fixture-path)))))
        media-id  (uuid/next)
        object-id (uuid/next)
        foreign   (str "files/" (uuid/next) "/media/" (uuid/next) ".json")
        content   (.getBytes (str "budget-media-" (uuid/next)) "UTF-8")
        hash      (sto/calculate-hash (sto/content content))
        media     (format "{\"id\":\"%s\",\"name\":\"budget-media\",\"width\":100,\"height\":100,\"mtype\":\"image/png\",\"isLocal\":true,\"mediaId\":\"%s\"}"
                          media-id object-id)
        metadata  (format "{\"id\":\"%s\",\"size\":%d,\"contentType\":\"image/png\",\"bucket\":\"file-media-object\",\"hash\":\"%s\"}"
                          object-id (alength content) hash)
        input     (fixture-with-entries
                   {(str "files/" file-id "/media/" media-id ".json") (.getBytes media "UTF-8")
                    (str "objects/" object-id ".json") (.getBytes metadata "UTF-8")
                    (str "objects/" object-id ".png") content
                    foreign (.getBytes "{}" "UTF-8")})
        budget    (with-open [zip (ZipFile. (jio/file input))]
                    (->> (enumeration-seq (.entries zip))
                         (filter #(let [name (.getName ^ZipEntry %)]
                                    (and (.endsWith ^String name ".json")
                                         (not= name foreign))))
                         (map #(.getSize ^ZipEntry %))
                         (reduce +)))
        cfg       (-> th/*system*
                      (assoc ::bfc/project-id (:default-project-id profile))
                      (assoc ::bfc/profile-id (:id profile))
                      (assoc ::bfc/team-id (:default-team-id profile))
                      (assoc ::bfc/input input))
        result    (v3/import-files! (assoc cfg ::bfc/import-max-text-total-size budget))
        new-id    (first (:file-ids result))
        error     (try
                    (v3/import-files! (assoc cfg ::bfc/import-max-text-total-size (dec budget)))
                    nil
                    (catch clojure.lang.ExceptionInfo e (ex-data e)))]
    (t/is (= 1 (count (:file-ids result))))
    (t/is (= ["budget-media"] (mapv :name (th/db-query :file-media-object {:file-id new-id}))))
    (t/is (seq (th/db-query :file-tagged-object-thumbnail {:file-id new-id})))
    (t/is (= :binfile-text-total-too-large (:code error)))))

(t/deftest v3-with-no-references-emits-no-storage-counter
  (let [profile (th/create-profile* 1)
        team    (teams/get-team th/*system*
                                :profile-id (:id profile)
                                :project-id (:default-project-id profile))
        job-id  (th/create-job* :import-binfile {:profile-id (:id profile)})
        reports (atom [])
        input   (fixture-with-entries {} #(.contains ^String % "/thumbnails/"))]
    (with-redefs [jobs/heartbeat (fn [_cfg & {:as options}]
                                   (swap! reports conj (:progress options))
                                   1)]
      (run-import! (job-cfg job-id) (job-context job-id)
                   {:profile-id (:id profile)
                    :project-id (:default-project-id profile)
                    :team team
                    :name "imported"
                    :input input
                    :version 3}))
    (t/is (not-any? #(= :storage-objects (:stage %)) @reports))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; JOB-DEFS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest the-binfile-jobs-follow-the-substrate-contract
  (let [defs (::jobs/defs th/*system*)]

    (t/testing "the export job produces the resource of a user job"
      (let [def (jobs/get-job-def defs :export-binfile)]
        (t/is (= :export (::jobs/family def)))
        (t/is (= :output (::jobs/resource-role def)))
        (t/is (fn? (::jobs/handler def)))))

    (t/testing "the import job consumes the resource of the job"
      (let [def (jobs/get-job-def defs :import-binfile)]
        (t/is (= :import (::jobs/family def)))
        (t/is (= :input (::jobs/resource-role def)))
        (t/is (fn? (::jobs/handler def)))))

    (t/testing "the params are a closed contract"
      (let [def     (jobs/get-job-def defs :export-binfile)
            file-id (uuid/next)]
        (t/is (true? ((::jobs/validator def)
                      {:file-ids #{file-id} :export-type :detach-libraries})))
        (t/testing "the variant is optional and only takes a known layout"
          (t/is (true? ((::jobs/validator def)
                        {:file-ids #{file-id} :export-type :detach-libraries
                         :variant :verbose})))
          (t/is (true? ((::jobs/validator def)
                        {:file-ids #{file-id} :export-type :detach-libraries
                         :variant :compact})))
          (t/is (false? ((::jobs/validator def)
                         {:file-ids #{file-id} :export-type :detach-libraries
                          :variant :normal})))
          (t/is (false? ((::jobs/validator def)
                         {:file-ids #{file-id} :export-type :detach-libraries
                          :variant :other}))))
        (t/testing "a job id never travels in params"
          (t/is (false? ((::jobs/validator def)
                         {:file-ids #{file-id} :export-type :detach-libraries
                          :job-id (uuid/next)}))))))))

(t/deftest the-export-handler-runs-through-the-registry
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (submit-export (:id profile) #{file-id} :detach-libraries)
        result  (th/with-observed-job-progress job-id #(run-settled-job job-id))]

    (t/testing "the handler published its resource and result"
      (t/is (= "completed" (:status result)))
      (t/is (uuid? (:resource-id result)))
      (t/is (some? (get-in result [:result :resource-uri]))))

    (t/testing "the handler reported progress without knowing the job id"
      (t/is (pos? (count (progress-events job-id)))))))

(t/deftest export-with-a-pending-root-migration-publishes-without-persisting-it
  (let [profile   (th/create-profile* 1)
        file      (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)})
        migration (make-migration-pending file)
        job-id    (submit-export (:id profile) #{(:id file)} :detach-libraries)
        job       (th/with-observed-job-progress job-id #(run-settled-job job-id))]
    (t/is (= "completed" (:status job)))
    (t/is (some? (:resource-id job)))
    (t/is (seq (progress-events job-id)))
    (t/is (nil? (th/db-get :file-migration migration)))))

(t/deftest export-handler-rechecks-membership-in-export-snapshot
  (let [owner      (th/create-profile* 1)
        reader     (th/create-profile* 2)
        file       (th/create-file* 1 {:profile-id (:id owner)
                                       :project-id (:default-project-id owner)})
        membership {:team-id (:default-team-id owner) :profile-id (:id reader)}
        job-id     (submit-export (:id reader) #{(:id file)} :include-libraries)
        export     v3/export-files!
        put        js/put-resource
        published  (atom false)]
    (th/db-insert! :team-profile-rel (assoc membership :can-edit false))
    (let [error (with-redefs [v3/export-files! (fn [cfg]
                                                 (th/db-delete! :team-profile-rel membership)
                                                 (export cfg))
                              js/put-resource (fn [& args]
                                                (reset! published true)
                                                (apply put args))]
                  (try
                    (invoke-export job-id)
                    nil
                    (catch clojure.lang.ExceptionInfo cause cause)))]
      (t/is (= :not-found (:type (ex-data error))))
      (t/is (= :object-not-found (:code (ex-data error))))
      (t/is (false? @published)))))

(t/deftest export-handler-rechecks-deletion-in-export-snapshot
  (let [owner     (th/create-profile* 1)
        file      (th/create-file* 1 {:profile-id (:id owner)
                                      :project-id (:default-project-id owner)})
        job-id    (submit-export (:id owner) #{(:id file)} :include-libraries)
        export    v3/export-files!
        put       js/put-resource
        published (atom false)]
    (let [error (with-redefs [v3/export-files! (fn [cfg]
                                                 (th/db-update! :file {:deleted-at (ct/now)}
                                                                {:id (:id file)})
                                                 (export cfg))
                              js/put-resource (fn [& args]
                                                (reset! published true)
                                                (apply put args))]
                  (try
                    (invoke-export job-id)
                    nil
                    (catch clojure.lang.ExceptionInfo cause cause)))]
      (t/is (= :not-found (:type (ex-data error))))
      (t/is (= :object-not-found (:code (ex-data error))))
      (t/is (false? @published)))))

(t/deftest export-handler-rejects-all-roots-when-one-loses-access
  (let [owner      (th/create-profile* 1)
        reader     (th/create-profile* 2)
        accessible (th/create-file* 1 {:profile-id (:id reader)
                                       :project-id (:default-project-id reader)})
        revoked    (th/create-file* 2 {:profile-id (:id owner)
                                       :project-id (:default-project-id owner)})
        membership {:team-id (:default-team-id owner) :profile-id (:id reader)}
        job-id     (submit-export (:id reader) #{(:id accessible) (:id revoked)} :include-libraries)
        export     v3/export-files!
        put        js/put-resource
        published  (atom false)]
    (th/db-insert! :team-profile-rel (assoc membership :can-edit false))
    (let [error (with-redefs [v3/export-files! (fn [cfg]
                                                 (th/db-delete! :team-profile-rel membership)
                                                 (export cfg))
                              js/put-resource (fn [& args]
                                                (reset! published true)
                                                (apply put args))]
                  (try
                    (invoke-export job-id)
                    nil
                    (catch clojure.lang.ExceptionInfo cause cause)))]
      (t/is (= :not-found (:type (ex-data error))))
      (t/is (= :object-not-found (:code (ex-data error))))
      (t/is (false? @published)))))

(t/deftest export-handler-allows-a-current-reader
  (let [owner      (th/create-profile* 1)
        reader     (th/create-profile* 2)
        file       (th/create-file* 1 {:profile-id (:id owner)
                                       :project-id (:default-project-id owner)})
        membership {:team-id (:default-team-id owner) :profile-id (:id reader)}
        job-id     (submit-export (:id reader) #{(:id file)} :include-libraries)]
    (th/db-insert! :team-profile-rel (assoc membership :can-edit false))
    (t/is (uuid? (:resource-id (invoke-export job-id))))))

(t/deftest export-handler-allows-organization-owner-to-read-a-live-root
  (let [owner  (th/create-profile* 1)
        reader (th/create-profile* 2)
        file   (th/create-file* 1 {:profile-id (:id owner)
                                   :project-id (:default-project-id owner)})
        job-id (submit-export (:id reader) #{(:id file)} :include-libraries)
        result (with-redefs [nitrate/organization-owner-of-team?
                             (fn [_ profile-id team-id]
                               (and (= profile-id (:id reader))
                                    (= team-id (:default-team-id owner))))]
                 (invoke-export job-id))]
    (t/is (uuid? (:resource-id result)))))

(t/deftest export-with-an-explicit-nil-profile-is-denied
  (let [owner  (th/create-profile* 1)
        file   (th/create-file* 1 {:profile-id (:id owner)
                                   :project-id (:default-project-id owner)})
        cfg    (bfc/export-cfg th/*system* {:file-ids #{(:id file)}
                                            :export-type :detach-libraries
                                            :profile-id nil
                                            :output (tmp/tempfile* :suffix ".penpot")})
        error  (try
                 (v3/export-files! cfg)
                 nil
                 (catch clojure.lang.ExceptionInfo cause cause))]
    (t/is (= :not-found (:type (ex-data error))))
    (t/is (= :object-not-found (:code (ex-data error))))))

(t/deftest legacy-export-rechecks-the-root-before-publishing
  (let [owner     (th/create-profile* 1)
        file      (th/create-file* 1 {:profile-id (:id owner)
                                      :project-id (:default-project-id owner)})
        export    v3/export-files!
        published (atom false)
        error     (with-redefs [v3/export-files! (fn [cfg]
                                                   (th/db-update! :file {:deleted-at (ct/now)}
                                                                  {:id (:id file)})
                                                   (export cfg))
                                sto/put-object! (fn [& _] (reset! published true))]
                    (try
                      (#'binfile/export-binfile th/*system*
                                                {::rpc/profile-id (:id owner)
                                                 :file-id (:id file)
                                                 :type :detach-libraries})
                      nil
                      (catch clojure.lang.ExceptionInfo cause cause)))]
    (t/is (= :not-found (:type (ex-data error))))
    (t/is (= :object-not-found (:code (ex-data error))))
    (t/is (false? @published))))

(t/deftest export-handler-absorbs-an-authorized-unlinked-tokens-source
  (let [profile              (th/create-profile* 1)
        {:keys [file source]} (prepare-unlinked-tokens profile profile)
        migration            (make-migration-pending source)
        job-id               (submit-export (:id profile) #{(:id file)} :include-libraries)
        result               (invoke-export job-id)]
    (t/is (uuid? (:resource-id result)))
    (assert-export-has-tokens profile file result)
    (t/is (nil? (th/db-get :file-migration migration)))))

(t/deftest export-embeds-a-linked-library-without-persisting-its-migration
  (let [profile              (th/create-profile* 1)
        {:keys [file source]} (prepare-unlinked-tokens profile profile)
        migration            (make-migration-pending source)
        job-id               (submit-export (:id profile) #{(:id file)} :merge-libraries)]
    (th/db-insert! :file-library-rel {:file-id (:id file) :library-file-id (:id source)})
    (let [result (invoke-export job-id)]
      (t/is (uuid? (:resource-id result)))
      (assert-export-has-tokens profile file result))
    (t/is (nil? (th/db-get :file-migration migration)))))

(t/deftest merge-libraries-absorbs-an-authorized-unlinked-tokens-source
  (let [profile        (th/create-profile* 1)
        {:keys [file]} (prepare-unlinked-tokens profile profile)
        job-id         (submit-export (:id profile) #{(:id file)} :merge-libraries)
        result         (invoke-export job-id)]
    (t/is (uuid? (:resource-id result)))
    (assert-export-has-tokens profile file result)))

(t/deftest merge-libraries-rejects-an-inaccessible-unlinked-tokens-source
  (let [profile        (th/create-profile* 1)
        other          (th/create-profile* 2)
        {:keys [file]} (prepare-unlinked-tokens profile other)
        job-id         (submit-export (:id profile) #{(:id file)} :merge-libraries)
        error          (try
                         (invoke-export job-id)
                         nil
                         (catch clojure.lang.ExceptionInfo cause cause))]
    (t/is (= :not-found (:type (ex-data error))))))

(t/deftest debug-export-route-uses-nitrate-organization-owner-access
  (let [profile        (th/create-profile* 1)
        other          (th/create-profile* 2)
        {:keys [file]} (prepare-unlinked-tokens profile other)
        calls          (atom [])
        client         {:get-team-organization
                        (fn [params]
                          (swap! calls conj params)
                          {:organization {:owner-id (:id profile)}})}
        system         (assoc th/*system* ::nitrate/client client)
        route-config   (get main/system-config ::debug/routes)
        cfg            (into {} (map (fn [[k ref]] [k (get system (:key ref))])) route-config)
        routes         (ig/init-key ::debug/routes cfg)
        route          (some #(when (and (vector? %) (= "/file-export" (first %))) %)
                             (tree-seq coll? seq routes))
        handler        (:handler (second route))
        output         (tmp/tempfile :suffix ".penpot")]
    (t/is (= (ig/ref ::nitrate/client) (::nitrate/client route-config)))
    (with-redefs [cf/flags (conj cf/flags :admin-console)
                  cf/config (assoc cf/config :admin-console-uri "http://nitrate.test")]
      (let [response (handler {::session/profile-id (:id profile)
                               :params {:file-ids [(str (:id file))]
                                        :includelibs "on"}})]
        (t/is (= 200 (::yres/status response)))
        (with-open [input (::yres/body response)]
          (jio/copy input (jio/file (str output))))
        (assert-package-has-tokens file output)))
    (t/is (= [{:team-id (:default-team-id other)}] @calls))))

(t/deftest export-handler-rejects-a-revoked-unlinked-tokens-source
  (let [profile             (th/create-profile* 1)
        other               (th/create-profile* 2)
        {:keys [file]}      (prepare-unlinked-tokens profile other)
        job-id              (submit-export (:id profile) #{(:id file)} :include-libraries)
        membership          {:team-id (:default-team-id other) :profile-id (:id profile)}]
    (th/db-insert! :team-profile-rel (assoc membership :can-edit true))
    (th/db-delete! :team-profile-rel membership)
    (let [published (atom false)
          error     (with-redefs [js/put-resource (fn [& _] (reset! published true))]
                      (try
                        (invoke-export job-id)
                        nil
                        (catch clojure.lang.ExceptionInfo cause cause)))]
      (t/is (= :not-found (:type (ex-data error))))
      (t/is (false? @published)))))

(t/deftest export-handler-allows-organization-owner-to-read-live-tokens-source
  (let [profile        (th/create-profile* 1)
        other          (th/create-profile* 2)
        {:keys [file]} (prepare-unlinked-tokens profile other)
        job-id         (submit-export (:id profile) #{(:id file)} :include-libraries)
        result         (with-redefs [nitrate/organization-owner-of-team?
                                     (fn [_ profile-id team-id]
                                       (and (= profile-id (:id profile))
                                            (= team-id (:default-team-id other))))]
                         (invoke-export job-id))]
    (t/is (uuid? (:resource-id result)))
    (assert-export-has-tokens profile file result)))

(t/deftest export-handler-denies-organization-owner-a-deleted-tokens-source
  (let [profile             (th/create-profile* 1)
        other               (th/create-profile* 2)
        {:keys [file source]} (prepare-unlinked-tokens profile other)
        job-id              (submit-export (:id profile) #{(:id file)} :include-libraries)]
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id source)})
    (let [published (atom false)
          error     (with-redefs [nitrate/organization-owner-of-team? (fn [& _] true)
                                  js/put-resource (fn [& _] (reset! published true))]
                      (try
                        (invoke-export job-id)
                        nil
                        (catch clojure.lang.ExceptionInfo cause cause)))]
      (t/is (= :not-found (:type (ex-data error))))
      (t/is (false? @published)))))

(t/deftest legacy-export-helper-propagates-profile-to-unlinked-tokens-source
  (let [profile        (th/create-profile* 1)
        {:keys [file]} (prepare-unlinked-tokens profile profile)
        uri            (#'binfile/export-binfile th/*system*
                                                 {::rpc/profile-id (:id profile)
                                                  :file-id (:id file)
                                                  :type :include-libraries})
        resource-id    (java.util.UUID/fromString (last (str/split (str uri) #"/")))
        storage        (sto/resolve th/*system*)
        object         (sto/get-object storage resource-id)
        input          (tmp/tempfile-from (sto/get-object-data storage object))]
    (t/is (some? object))
    (assert-package-has-tokens file input)))

(t/deftest legacy-export-helper-rejects-inaccessible-unlinked-tokens-source
  (let [profile        (th/create-profile* 1)
        other          (th/create-profile* 2)
        {:keys [file]} (prepare-unlinked-tokens profile other)
        error          (try
                         (#'binfile/export-binfile th/*system*
                                                   {::rpc/profile-id (:id profile)
                                                    :file-id (:id file)
                                                    :type :include-libraries})
                         nil
                         (catch clojure.lang.ExceptionInfo cause cause))]
    (t/is (= :not-found (:type (ex-data error))))))

(t/deftest the-import-handler-runs-through-the-registry
  (let [profile  (th/create-profile* 1)
        staged   (js/put-resource th/*system* (:id profile)
                                  {:content  (sto/content (fixture-path))
                                   :filename "package.penpot"
                                   :mtype    "application/zip"})
        job-id   (jobs/submit th/*system* {::jobs/name :import-binfile
                                           ::jobs/queue :binfile
                                           ::jobs/profile-id (:id profile)
                                           ::jobs/resource-id (:resource-id staged)
                                           ::jobs/params {:project-id (:default-project-id profile)
                                                          :name       "imported"
                                                          :version    3}})
        result   (th/with-observed-job-progress job-id #(run-settled-job job-id))]

    (t/testing "the package of the job was imported"
      (t/is (= "completed" (:status result)))
      (t/is (seq (get-in result [:result :file-ids]))))
    (t/testing "the handler reported progress without knowing the job id"
      (t/is (pos? (count (progress-events job-id)))))))

(defn- get-storage-object-ids
  []
  (into #{} (map :id) (th/db-exec! ["SELECT id FROM storage_object"])))

(defn- capture-export-error
  [job-id file-ids reports & {:keys [variant]}]
  (let [cfg (job-cfg job-id)]
    (th/with-job-checkpoints job-id (::jobs/attempt-token cfg) #(swap! reports conj %)
      #(try
         (export-binfile/execute-export cfg (job-context job-id)
                                        {:file-ids file-ids :export-type :detach-libraries :variant variant})
         nil
         (catch clojure.lang.ExceptionInfo cause cause)))))

(t/deftest export-job-fails-without-publishing-an-artifact-when-the-second-file-has-a-mismatched-shape-id
  (let [profile (th/create-profile* 1)
        params  {:profile-id (:id profile) :project-id (:default-project-id profile)}
        valid   (th/create-file* 1 params)
        invalid (th/create-file* 2 params)
        page-id (first (get-in invalid [:data :pages]))
        job-id  (th/create-job* :export-binfile {:profile-id (:id profile)})
        before  (get-storage-object-ids)
        visited (atom [])
        reports (atom [])
        get-file @#'v3/get-file
        error   (with-redefs-fn
                  {#'v3/get-file (fn [cfg file-id]
                                   (let [file (get-file cfg file-id)]
                                     (swap! visited conj file-id)
                                     (cond-> file
                                       (= file-id (:id invalid))
                                       (assoc-in [:data :pages-index page-id :objects uuid/zero :id]
                                                 (uuid/custom 2 3)))))}
                  #(capture-export-error job-id (d/ordered-set (:id valid) (:id invalid)) reports))]
    (t/is (= [(:id valid) (:id invalid)] @visited))
    (t/is (= {:current 1 :total 2}
             (get-in (first @reports) [:counters :files])))
    (t/is (= {:type :validation :code :binfile-invalid-shape-identity
              :reason :shape-id-mismatch :file-id (:id invalid) :page-id page-id}
             (select-keys (ex-data error) [:type :code :reason :file-id :page-id])))
    (when error
      (t/is (= 1 (jobs/fail (job-cfg job-id) job-id (@#'runner/error-report error)))))
    (let [job (jobs/get-job th/*system* job-id)]
      (t/is (= "failed" (:status job)))
      (t/is (nil? (:result job)))
      (t/is (nil? (:resource-id job))))
    (t/is (= before (get-storage-object-ids)))))

(t/deftest legacy-export-sends-a-validation-error-instead-of-an-artifact-for-a-nil-shape-key
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        page-id  (first (get-in file [:data :pages]))
        before   (get-storage-object-ids)
        get-file @#'v3/get-file
        events   (with-redefs-fn
                   {#'v3/get-file (fn [cfg file-id]
                                    (-> (get-file cfg file-id)
                                        (update-in [:data :pages-index page-id :objects]
                                                   (fn [objects]
                                                     (assoc (into {} objects) nil (get objects uuid/zero))))))}
                   #(let [out (th/command! {::th/type :export-binfile
                                            ::rpc/profile-id (:id profile)
                                            :file-id (:id file)})]
                      (t/is (nil? (:error out)))
                      (when-let [result (:result out)]
                        (th/consume-sse result))))
        [event body] (last events)]
    (t/is (= :error event))
    (t/is (not-any? #(= :end (first %)) events))
    (t/is (= {:type :validation :code :binfile-invalid-shape-identity
              :reason :invalid-entry-id :file-id (:id file) :page-id page-id}
             (select-keys body [:type :code :reason :file-id :page-id])))
    (t/is (= before (get-storage-object-ids)))))

(def ^:private export-geometry-error
  {:type :validation
   :code :binfile-invalid-page-geometry
   :hint "Cannot export a page shape with invalid geometry."})

(t/deftest export-job-fails-without-an-artifact-after-encountering-invalid-page-geometry
  (let [profile (th/create-profile* 1)
        valid   (th/create-file* 1 {:profile-id (:id profile) :project-id (:default-project-id profile)})
        invalid (binfile-test/prepare-v3-text-with-nil-selrect-corners profile)
        job-id  (th/create-job* :export-binfile {:profile-id (:id profile)})
        before  (get-storage-object-ids)
        reports (atom [])
        error   (capture-export-error job-id (d/ordered-set (:id valid) (:id invalid)) reports :variant :verbose)]
    (t/is (= {:current 1 :total 2}
             (get-in (first @reports) [:counters :files])))
    (t/is (= export-geometry-error (ex-data error)))
    (when error
      (t/is (= 1 (jobs/fail (job-cfg job-id) job-id (@#'runner/error-report error)))))
    (let [job    (jobs/get-job th/*system* job-id)
          out    (th/command! {::th/type :get-job ::rpc/profile-id (:id profile) :id job-id})
          result (:result out)]
      (t/is (= "failed" (:status job) (:status result)))
      (t/is (nil? (:result job)))
      (t/is (nil? (:resource-id job)))
      (t/is (nil? (:error out)))
      (t/is (= export-geometry-error (:error result))))
    (t/is (= before (get-storage-object-ids)))))

(t/deftest legacy-export-sends-a-validation-error-instead-of-an-artifact-for-invalid-page-geometry
  (let [profile (th/create-profile* 1)
        file    (binfile-test/prepare-v3-text-with-nil-selrect-corners profile)
        before  (get-storage-object-ids)
        out     (th/command! {::th/type :export-binfile
                              ::rpc/profile-id (:id profile)
                              :file-id (:id file)
                              :variant :verbose})
        events  (some-> (:result out) th/consume-sse)
        [event body] (last events)]
    (t/is (nil? (:error out)))
    (t/is (= :error event))
    (t/is (not-any? #(= :end (first %)) events))
    (t/is (= export-geometry-error body))
    (t/is (= before (get-storage-object-ids)))))

(defn- assert-safe-corruption-hint
  [hint]
  (t/is (re-find #"(?i)corrupt" (or hint "")))
  (t/is (not (re-find #"(?i)[0-9a-f]{8}-[0-9a-f]{4}-|files/|\.json" (or hint "")))))

(defn- assert-import-job-corruption
  [profile path code reason]
  (let [project-id (:default-project-id profile)
        staged (js/put-resource th/*system* (:id profile)
                                {:content (sto/content path) :filename "package.penpot"
                                 :mtype "application/zip"})
        job-id (th/create-job* :import-binfile {:profile-id (:id profile)
                                                :resource-id (:resource-id staged)})
        params {:project-id project-id :name "Imported" :version 3}
        before (into #{} (map :id) (th/db-query :file {:project-id project-id}))
        _ (db/update! th/*system* :job {:params (db/json params)} {:id job-id})
        error (try
                (th/run-claimed-handler th/*system* job-id params)
                nil
                (catch clojure.lang.ExceptionInfo cause cause))]
    (t/is (= {:type :validation :code code :reason reason}
             (select-keys (ex-data error) [:type :code :reason])))
    (t/is (= before (into #{} (map :id) (th/db-query :file {:project-id project-id}))))
    (when error
      (t/is (= 1 (jobs/fail (job-cfg job-id) job-id (@#'runner/error-report error)))))
    (let [out (th/command! {::th/type :get-job ::rpc/profile-id (:id profile) :id job-id})
          public-error (get-in out [:result :error])]
      (t/is (= "failed" (get-in out [:result :status])))
      (t/is (= #{:type :code :hint} (set (keys public-error))))
      (t/is (= {:type :validation :code code} (select-keys public-error [:type :code])))
      (assert-safe-corruption-hint (:hint public-error)))))

(t/deftest import-job-rolls-back-first-file-when-second-page-id-mismatches
  (let [profile (th/create-profile* 1)
        bundle  (binfile-test/prepare-v3-invalid-page-second-file-bundle profile)]
    (t/is (= 2 (count (:files (v3/get-manifest th/*system* (:path bundle))))))
    (t/is (= (:file-id bundle) (:id (second (:files (v3/get-manifest th/*system* (:path bundle)))))))
    (assert-import-job-corruption profile (:path bundle) :binfile-invalid-page-identity :page-id-mismatch)))

(t/deftest import-job-exposes-safe-error-for-a-non-frame-root
  (let [profile (th/create-profile* 1)
        bundle  (binfile-test/prepare-v3-invalid-root-bundle profile)]
    (assert-import-job-corruption profile (:path bundle) :binfile-invalid-shape-identity :invalid-root-type)))

(t/deftest import-job-exposes-a-safe-error-after-the-handler-rejects-a-shape-without-an-id
  (let [profile (th/create-profile* 1)
        project-id (:default-project-id profile)
        {:keys [path file-id page-id]} (binfile-test/prepare-v3-missing-shape-id-bundle profile)
        staged  (js/put-resource th/*system* (:id profile)
                                 {:content  (sto/content path)
                                  :filename "package.penpot"
                                  :mtype    "application/zip"})
        job-id  (th/create-job* :import-binfile {:profile-id (:id profile)
                                                 :resource-id (:resource-id staged)})
        params  {:project-id project-id :name "Imported" :version 3}
        before  (into #{} (map :id) (th/db-query :file {:project-id project-id}))
        _       (db/update! th/*system* :job {:params (db/json params)} {:id job-id})
        error   (try
                  (th/run-claimed-handler th/*system* job-id params)
                  nil
                  (catch clojure.lang.ExceptionInfo cause cause))]
    (t/is (= {:type :validation :code :binfile-invalid-shape-identity
              :reason :missing-shape-id :file-id file-id :page-id page-id}
             (select-keys (ex-data error) [:type :code :reason :file-id :page-id])))
    (t/is (= "running" (:status (jobs/get-job th/*system* job-id))))
    (t/is (nil? (:resource-id (jobs/get-job th/*system* job-id))))
    (t/is (= before (into #{} (map :id) (th/db-query :file {:project-id project-id}))))

    (when error
      (t/is (= 1 (jobs/fail (job-cfg job-id) job-id (@#'runner/error-report error)))))

    (let [out    (th/command! {::th/type :get-job ::rpc/profile-id (:id profile) :id job-id})
          result (:result out)
          error  (:error result)]
      (t/is (nil? (:error out)))
      (t/is (= "failed" (:status result)))
      (t/is (not (contains? result :result)))
      (t/is (= #{:type :code :hint} (set (keys error))))
      (t/is (= {:type :validation :code :binfile-invalid-shape-identity}
               (select-keys error [:type :code])))
      (assert-safe-corruption-hint (:hint error)))))

(t/deftest the-import-result-keeps-the-type-of-its-ids
  "The resolution of an import is a map keyed by the new file id, and it
  crosses a plain JSON column: the result schema the job-def declares is
  what keeps the keys and the values as uuids, which is what the dashboard
  wizard matches against the ids it holds. Without the decoder the substrate
  compiles from that schema, the key comes back as a keyword and the entry as
  text, and this test fails."
  (let [profile (th/create-profile* 1)
        {:keys [library-id output]} (export-link-later-package profile)

        staged  (js/put-resource th/*system* (:id profile)
                                 {:content  (sto/content output)
                                  :filename "package.penpot"
                                  :mtype    "application/zip"})
        job-id  (th/create-job* :import-binfile {:profile-id (:id profile)
                                                 :resource-id (:resource-id staged)})
        result  (th/run-claimed-handler th/*system* job-id
                                        {:project-id (:default-project-id profile)
                                         :name       "imported"
                                         :version    3})]

    (t/testing "the result of the job is stored as the substrate does"
      (t/is (= 1 (jobs/complete (job-cfg job-id) :job-id job-id :result result))))

    (let [stored             (:result (jobs/get-job th/*system* job-id))
          [file-id file-res] (first (:resolution stored))]

      (t/testing "the resolution comes back keyed by the new file id"
        (t/is (= 1 (count (:resolution stored))))
        (t/is (uuid? file-id))
        (t/is (= file-id (:id file-res))))

      (t/testing "the ids of the entries keep their type"
        (t/is (= [file-id] (:file-ids stored)))
        (t/is (= [] (:done file-res)))
        (t/is (= 1 (count (:pending file-res))))

        (let [pending (first (:pending file-res))]
          (t/is (= library-id (:id pending)))
          (t/is (= 2 (count (:candidates pending))))
          (t/is (every? (comp uuid? :id) (:candidates pending)))
          (t/is (every? (comp uuid? :project-id) (:candidates pending))))))))

(t/deftest a-package-without-external-libraries-reads-with-an-empty-resolution
  (let [profile (th/create-profile* 1)
        staged  (js/put-resource th/*system* (:id profile)
                                 {:content  (sto/content (fixture-path))
                                  :filename "package.penpot"
                                  :mtype    "application/zip"})
        job-id  (th/create-job* :import-binfile {:profile-id (:id profile)
                                                 :resource-id (:resource-id staged)})
        result  (th/run-claimed-handler th/*system* job-id
                                        {:project-id (:default-project-id profile)
                                         :name       "imported"
                                         :version    3})]

    (t/is (= 1 (jobs/complete (job-cfg job-id) :job-id job-id :result result)))

    (let [stored (:result (jobs/get-job th/*system* job-id))]

      (t/testing "a package without external libraries resolves nothing"
        (t/is (= {} (:resolution stored))))

      (t/testing "and the file ids come back typed"
        (t/is (= 1 (count (:file-ids stored))))
        (t/is (every? uuid? (:file-ids stored)))))))

(t/deftest a-version-1-result-reads-without-a-resolution
  "A version 1 import answers with the file ids and no resolution: the read
  path decodes it with the schema of the job-def, which declares the
  resolution as optional. Without that schema the file ids come back as text."
  (let [profile (th/create-profile* 1)
        file-id (uuid/next)
        job-id  (th/create-job* :import-binfile {:profile-id (:id profile)})]

    (t/is (= 1 (jobs/complete (job-cfg job-id) :job-id job-id
                              :result {:file-ids [file-id]
                                       :name     "imported-v1"
                                       :version  1})))

    (let [stored (:result (jobs/get-job th/*system* job-id))]

      (t/testing "there is no resolution to decode"
        (t/is (nil? (:resolution stored))))

      (t/testing "and the file ids come back typed"
        (t/is (= [file-id] (:file-ids stored)))
        (t/is (= 1 (:version stored)))))))

(t/deftest a-result-of-a-retired-job-def-reads-as-plain-json
  "A registry that no longer knows the kind of the row answers with the JSON
  the column holds, keywordized keys and uuid as text, instead of raising."
  (let [profile (th/create-profile* 1)
        file-id (uuid/next)
        job-id  (th/create-job* :import-binfile {:profile-id (:id profile)})
        key     (keyword (str file-id))]

    (t/is (= 1 (jobs/complete (job-cfg job-id) :job-id job-id
                              :result {:file-ids   [file-id]
                                       :resolution {file-id {:id      file-id
                                                             :name    "card.penpot"
                                                             :done    []
                                                             :pending []}}
                                       :name       "imported"
                                       :version    3})))

    (let [stored (:result (jobs/get-job (assoc th/*system* ::jobs/defs {}) job-id))]

      (t/testing "the resolution comes back as it is on disk"
        (t/is (= [key] (keys (:resolution stored))))
        (t/is (= (str file-id) (get-in stored [:resolution key :id]))))

      (t/testing "and so do the file ids"
        (t/is (= [(str file-id)] (:file-ids stored)))))))
