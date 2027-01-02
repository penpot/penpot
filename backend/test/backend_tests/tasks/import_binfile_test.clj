;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.tasks.import-binfile-test
  "The `:import-binfile` job: what it imports, who may ask for it and what
  it leaves behind when it fails."
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.jobs :as bfj]
   [app.binfile.v1 :as v1]
   [app.binfile.v3 :as v3]
   [app.common.exceptions :as ex]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.rpc.commands.media :as media]
   [app.storage :as sto]
   [app.storage.tmp :as tmp]
   [app.tasks.import-binfile :as import-binfile]
   [backend-tests.helpers :as th]
   [clojure.java.io :as jio]
   [clojure.test :as t]
   [datoteka.io :as io]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each (th/serial th/database-reset th/clean-storage))

(def ^:private fixture
  "A real penpot export, the same fixture the binfile tests read."
  "backend_tests/test_files/svg-attrs-camel-case.penpot")

(defn- fixture-path
  []
  (-> fixture io/resource jio/file))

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

(defn- export-to-v1!
  "A version 1 package of a file, the format the old exporter writes."
  [file-id]
  (let [output (tmp/tempfile* :suffix ".penpot")]
    (v1/export-files! (-> th/*system*
                          (assoc ::bfc/file-ids #{file-id})
                          (assoc ::bfc/include-libraries false)
                          (assoc ::bfc/embed-assets false))
                      output)
    output))

(defn- stage-fixture
  [profile]
  (th/stage-chunked-upload (:id profile) (fixture-path)))

(defn- run-import
  "Run the import handler of a job, as the runner does."
  [attempt]
  (th/with-job-checkpoints (:id attempt) (:attempt-token attempt) (constantly true)
    #(import-binfile/execute th/*system* (jobs/make-context attempt) (:params attempt))))

(defn- project-files
  [project-id]
  (th/db-exec! ["SELECT id FROM file WHERE project_id = ? AND deleted_at IS NULL"
                project-id]))

(defn- assert-consumed
  [upload-id]
  (t/is (some? (:deleted-at (th/db-get :upload-session {:id upload-id} {::db/remove-deleted false}))))
  (t/is (some? (th/db-get :upload-session-chunk {:session-id upload-id}))))

(defn- temp-files
  []
  (seq (.list (jio/file tmp/default-tmp-dir))))

(def ^:private real-audit-submit audit/submit)

(defn- get-audit-events
  [event-name]
  (->> (th/db-exec! ["SELECT * FROM audit_log WHERE name = ? AND source = 'backend'"
                     event-name])
       (mapv #(update % :props db/decode-transit-pgobject))))

(defn- create-import-job
  [profile params]
  (jobs/submit th/*system* {::jobs/name       :import-binfile
                            ::jobs/queue      :binfile-processing
                            ::jobs/profile-id (:id profile)
                            ::jobs/params     params}))

(defn- start-import
  ([profile upload-id]
   (start-import profile {:project-id (:default-project-id profile)
                          :name "imported" :version 3}
                 upload-id))
  ([profile params upload-id]
   (let [params  (assoc params :upload-id upload-id)
         job-id  (create-import-job profile params)
         attempt (jobs/claim th/*system* {:tenant (cf/get :tenant) :queue :binfile-processing})]
     (t/is (= job-id (:id attempt)))
     (assoc attempt :params params))))

(defn- attempt-cfg
  [attempt]
  (assoc th/*system* ::jobs/attempt-token (:attempt-token attempt)))

(defn- project-modified-at
  [project-id]
  (:modified-at (th/db-get :project {:id project-id})))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; TESTS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest the-import-handler-imports-the-package-of-its-job
  (let [profile  (th/create-profile* 1)
        staged   (stage-fixture profile)
        attempt  (start-import profile staged)
        result   (run-import attempt)]

    (t/testing "the handler answers with the files it created"
      (t/is (= 1 (count (:file-ids result))))
      (t/is (= "imported" (:name result)))
      (t/is (= 3 (:version result)))
      (t/testing "and the file is in the destination project"
        (t/is (= (set (:file-ids result))
                 (set (map :id (project-files (:default-project-id profile))))))))

    (assert-consumed staged)

    (t/testing "and its temporary copy is gone"
      (t/is (empty? (temp-files))))))

(t/deftest an-in-process-import-does-not-need-a-job-row
  (let [profile (th/create-profile* 1)
        upload  (stage-fixture profile)
        project (:default-project-id profile)
        result  (import-binfile/execute th/*system* {:profile-id (:id profile)}
                                        {:upload-id  upload
                                         :project-id project
                                         :name       "imported"})]
    (t/is (= 1 (count (:file-ids result))))
    (t/is (some? (:deleted-at (th/db-get :upload-session {:id upload} {::db/remove-deleted false}))))
    (t/is (empty? (th/db-exec! ["SELECT id FROM job"])))))

(t/deftest expired-attempt-after-assembly-cannot-consume-the-upload
  (let [profile  (th/create-profile* 1)
        upload   (stage-fixture profile)
        params   {:project-id (:default-project-id profile) :name "imported"}
        attempt  (start-import profile params upload)
        assemble media/assemble-upload-chunks]
    (with-redefs [media/assemble-upload-chunks
                  (fn [& args]
                    (let [content (apply assemble args)]
                      (th/db-exec! ["UPDATE job SET lease_until = now() - interval '1 second'
                                       WHERE id = ?" (:id attempt)])
                      content))]
      (t/is (instance? InterruptedException (ex/try! (run-import attempt)))))
    (let [session (th/db-get :upload-session {:id upload} {::db/remove-deleted false})]
      (t/is (some? session))
      (t/is (nil? (:deleted-at session))))
    (t/is (empty? (project-files (:project-id params))))
    (t/is (empty? (temp-files)))))

(t/deftest two-imports-that-finish-copying-can-only-consume-once
  (let [profile  (th/create-profile* 1)
        upload   (stage-fixture profile)
        first    (start-import profile upload)
        second   (start-import profile upload)
        copied   (java.util.concurrent.CyclicBarrier. 2)
        assemble media/assemble-upload-chunks]
    (with-redefs [media/assemble-upload-chunks
                  (fn [& args]
                    (let [content (apply assemble args)]
                      (.await copied 10 java.util.concurrent.TimeUnit/SECONDS)
                      content))]
      (let [a       (future (ex/try! (run-import first)))
            b       (future (ex/try! (run-import second)))
            results [(deref a 15000 ::timeout) (deref b 15000 ::timeout)]]
        (t/is (= 1 (count (mapcat :file-ids results))))
        (t/is (= [:object-not-found] (keep #(-> % ex-data :code) results)))))
    (assert-consumed upload)
    (t/is (= 1 (count (project-files (:default-project-id profile)))))
    (t/is (empty? (temp-files)))))

(t/deftest replaced-chunk-of-the-same-size-prevents-consumption
  (let [profile  (th/create-profile* 1)
        upload   (stage-fixture profile)
        other    (stage-fixture profile)
        chunk    (th/db-get :upload-session-chunk {:session-id other})
        attempt  (start-import profile upload)
        assemble media/assemble-upload-chunks]
    (with-redefs [media/assemble-upload-chunks
                  (fn [& args]
                    (let [content (apply assemble args)]
                      (th/db-update! :upload-session-chunk {:object-id (:object-id chunk)} {:session-id upload})
                      content))]
      (t/is (= :upload-session-changed (th/ex-code (ex/try! (run-import attempt))))))
    (t/is (some? (th/db-get :upload-session {:id upload})))
    (t/is (empty? (project-files (:default-project-id profile))))
    (t/is (empty? (temp-files)))))

(t/deftest storage-failure-does-not-consume-or-parse-the-upload
  (let [profile (th/create-profile* 1)
        upload  (stage-fixture profile)
        attempt (start-import profile upload)
        failure (java.io.IOException. "chunk unavailable")]
    (with-redefs [sto/get-object-bytes (fn [& _] (throw failure))]
      (t/is (identical? failure (ex/try! (run-import attempt)))))
    (t/is (some? (th/db-get :upload-session {:id upload})))
    (t/is (empty? (temp-files)))))

(t/deftest cancellation-during-a-failed-read-preserves-another-imports-upload
  (let [profile (th/create-profile* 1)
        upload  (stage-fixture profile)
        attempt (start-import profile upload)
        other   (start-import profile upload)]
    (with-redefs [sto/get-object-bytes (fn [& _]
                                         (let [cancel (future (jobs/cancel th/*system* (:id attempt)))]
                                           (t/is (= 1 (deref cancel 5000 ::timeout))))
                                         (throw (java.io.IOException. "chunk unavailable")))]
      (t/is (instance? InterruptedException (ex/try! (run-import attempt)))))
    (t/is (empty? (temp-files)))
    (t/is (= 1 (count (:file-ids (run-import other)))))
    (assert-consumed upload)))

(t/deftest failure-to-open-the-import-transaction-discards-the-local-copy
  (let [profile (th/create-profile* 1)
        upload  (stage-fixture profile)
        prepare @#'import-binfile/prepare-upload
        ready   (atom false)
        tx-run  db/tx-run!]
    (with-redefs-fn
      {#'import-binfile/prepare-upload (fn [& args]
                                         (let [result (apply prepare args)]
                                           (reset! ready true)
                                           result))
       #'db/tx-run! (fn [& args]
                      (if @ready
                        (throw (java.sql.SQLException. "no connection"))
                        (apply tx-run args)))}
      #(t/is (thrown-with-msg? java.sql.SQLException #"no connection"
                               (import-binfile/execute th/*system* {:profile-id (:id profile)}
                                                       {:upload-id upload :project-id (:default-project-id profile)}))))
    (assert-consumed upload)
    (t/is (empty? (temp-files)))))

(t/deftest preparation-metadata-belongs-to-the-current-attempt
  (let [profile (th/create-profile* 1)
        attempt (start-import profile (stage-fixture profile))
        cfg     (attempt-cfg attempt)
        context (jobs/make-context attempt)]
    (#'import-binfile/persist-preparation cfg context {:referer "current"})
    (let [stale-cfg (assoc cfg ::jobs/attempt-token (uuid/next))
          cause     (ex/try! (#'import-binfile/persist-preparation stale-cfg context {:referer "stale"}))]
      (t/is (instance? InterruptedException cause)))
    (t/is (= "current" (-> (jobs/get-job cfg (:id attempt)) :params :referer)))))

(t/deftest the-import-marks-the-destination-project-as-modified
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        staged     (stage-fixture profile)
        attempt    (start-import profile staged)
        before     (project-modified-at project-id)]

    (run-import attempt)

    (t/testing "the project the import wrote into is not left looking untouched"
      (t/is (pos? (- (inst-ms (project-modified-at project-id))
                     (inst-ms before)))))))

(t/deftest the-import-handler-imports-a-version-1-package
  (binding [cf/flags (conj cf/flags :binfile-v1)]
    (let [profile  (th/create-profile* 1)
          file-id  (first (:file-ids (import-fixture! profile)))
          staged   (th/stage-chunked-upload (:id profile) (export-to-v1! file-id))
          params   {:project-id (:default-project-id profile)
                    :name       "imported-v1"
                    :version    1}
          attempt  (start-import profile params staged)
          result   (run-import attempt)]

      (t/is (= 1 (count (:file-ids result))))
      (t/is (= 1 (:version result))))))

(t/deftest the-import-handler-rejects-a-version-1-package-by-default
  (let [profile  (th/create-profile* 1)
        file-id  (first (:file-ids (import-fixture! profile)))
        staged   (th/stage-chunked-upload (:id profile) (export-to-v1! file-id))
        params   {:project-id (:default-project-id profile)
                  :name       "imported-v1"
                  :version    1}
        attempt  (start-import profile params staged)
        before   (project-files (:project-id params))
        cause    (ex/try! (run-import attempt))]

    (t/is (th/ex-of-code? cause :binfile-v1-disabled))
    (t/is (= before (project-files (:project-id params))))))

(t/deftest the-import-handler-rejects-a-version-1-header-by-default
  (let [profile  (th/create-profile* 1)
        file-id  (first (:file-ids (import-fixture! profile)))
        staged   (th/stage-chunked-upload (:id profile) (export-to-v1! file-id))
        params   {:project-id (:default-project-id profile)
                  :name       "imported-v1"}
        attempt  (start-import profile params staged)
        before   (project-files (:project-id params))
        cause    (ex/try! (run-import attempt))]

    (t/is (th/ex-of-code? cause :binfile-v1-disabled))
    (t/is (= before (project-files (:project-id params))))))

(t/deftest the-import-handler-revalidates-the-edit-permission
  (let [owner   (th/create-profile* 1)
        other   (th/create-profile* 2)
        staged  (th/stage-chunked-upload (:id other) (fixture-path))
        ;; the package belongs to `other`, but the destination project
        ;; belongs to `owner`: an import there is not allowed
        attempt (start-import other {:project-id (:default-project-id owner) :name "imported" :version 3} staged)
        before  (project-files (:default-project-id owner))]

    (t/testing "a job that cannot edit the destination does not import it"
      (t/is (thrown? Throwable
                     (run-import attempt))))

    (t/testing "nothing was written in the destination"
      (t/is (= before (project-files (:default-project-id owner)))))

    (assert-consumed staged)))

(t/deftest a-job-that-was-already-cancelled-never-imports
  (let [profile (th/create-profile* 1)
        staged  (stage-fixture profile)
        attempt (start-import profile staged)
        before  (project-files (:default-project-id profile))]

    (let [{:keys [object-id]} (th/db-get :upload-session-chunk {:session-id staged})]
      (th/db-update! :storage-object {:touched-at nil} {:id object-id})
      (t/is (= 1 (jobs/cancel th/*system* (:id attempt))))
      (t/is (nil? (th/db-get :upload-session {:id staged} {::db/remove-deleted false})))
      (t/is (nil? (th/db-get :upload-session-chunk {:session-id staged})))
      (t/is (some? (:touched-at (th/db-get :storage-object {:id object-id})))))

    (t/testing "a cancelled job does not import anything"
      (t/is (thrown? Throwable
                     (run-import attempt)))
      (t/is (= before (project-files (:default-project-id profile)))))))

(t/deftest an-import-refuses-a-project-that-changed-teams
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        staged     (stage-fixture profile)
        params     {:project-id project-id :team-id (uuid/next)
                    :name "imported" :version 3}
        attempt    (start-import profile params staged)
        before     (project-files project-id)]
    (t/is (= :import-team-changed (th/ex-code (ex/try! (run-import attempt)))))
    (t/is (= before (project-files project-id)))))

(t/deftest an-import-cancelled-while-it-runs-leaves-nothing-behind
  (let [profile (th/create-profile* 1)
        staged  (stage-fixture profile)
        attempt (start-import profile staged)
        before  (project-files (:default-project-id profile))]

    (with-redefs [jobs/heartbeat (fn [_ & {:keys [progress]}]
                                   (when progress
                                     (jobs/cancel th/*system* (:id attempt)))
                                   1)]
      (t/is (instance? InterruptedException (ex/try! (run-import attempt)))))
    (t/is (= "cancelled" (:status (jobs/get-job th/*system* (:id attempt)))))

    (t/testing "the import is rolled back: the destination keeps no files"
      (t/is (= before (project-files (:default-project-id profile)))))

    (assert-consumed staged)))

(t/deftest a-package-that-is-not-a-penpot-file-fails-without-writing
  (let [profile (th/create-profile* 1)
        broken  (th/stage-chunked-upload (:id profile) (.getBytes "not a penpot package" "UTF-8"))
        attempt (start-import profile broken)
        before  (project-files (:default-project-id profile))]

    (t/is (thrown? Throwable
                   (run-import attempt)))

    (t/testing "nothing was imported"
      (t/is (= before (project-files (:default-project-id profile)))))

    (assert-consumed broken)))

(t/deftest a-result-that-does-not-conform-leaves-nothing-behind
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        staged     (stage-fixture profile)
        attempt    (start-import profile staged)
        before     (project-files project-id)]

    ;; the core does its work inside the transaction and answers with a result
    ;; the schema of the task does not accept: the check runs before the
    ;; transaction commits, so the work is rolled back with it
    (with-redefs [v3/import-files!
                  (fn [cfg]
                    (th/create-file* cfg 7 {:profile-id (:id profile)
                                            :project-id project-id
                                            :is-shared  false
                                            :name       "half imported"})
                    {:file-ids   [(uuid/next)]
                     :resolution "not-a-map"})]

      (t/testing "the handler refuses the result"
        (t/is (thrown-with-msg? Exception #"invalid result of an import job"
                                (run-import attempt))))

      (t/testing "and the import is rolled back: the destination keeps no files"
        (t/is (= before (project-files project-id)))))))

(t/deftest import-audit-excludes-unlisted-job-params
  (let [profile (th/create-profile* 1)
        event   (atom nil)
        job     {:id (uuid/next)
                 :profile-id (:id profile)
                 :status "cancelled"
                 :params {:project-id (:default-project-id profile)
                          :name "imported"
                          :version 3
                          :future-param "not for audit"}}]
    (with-redefs [audit/submit (fn [_ submitted] (reset! event submitted))]
      (#'import-binfile/submit-import-event th/*system* job))
    (t/is (= {:project-id (:default-project-id profile)
              :name "imported"
              :version 3
              :job-id (:id job)
              :status "cancelled"
              :team-id (:default-team-id profile)}
             (:props @event)))))

(t/deftest a-completed-import-submits-its-audit-events
  (with-redefs [audit/submit real-audit-submit
                cf/audit-persist? true
                cf/telemetry-enabled? false
                cf/webhooks-enabled? false]
    (let [profile (th/create-profile* 1)
          params  {:project-id (:default-project-id profile)
                   :name "imported" :version 3
                   :referer "penpot" :generated-by "penpot/2.20.0"}
          staged  (stage-fixture profile)
          attempt (start-import profile params staged)
          job-id  (:id attempt)
          cfg     (attempt-cfg attempt)
          result  (run-import attempt)
          file-id (first (:file-ids result))]
      (t/is (empty? (get-audit-events "import-binfile")))
      (t/is (= 1 (jobs/complete cfg :job-id job-id :result result)))
      (t/is (zero? (jobs/complete cfg :job-id job-id :result result)))
      (let [[event :as events] (get-audit-events "import-binfile")
            [created :as created-events] (get-audit-events "create-file")]
        (t/is (= 1 (count events)))
        (t/is (= "command" (:type event)))
        (t/is (= (:id profile) (:profile-id event)))
        (t/is (= {:status "completed" :job-id job-id
                  :project-id (:default-project-id profile)
                  :team-id (:default-team-id profile)
                  :name "imported" :version 3 :referer "penpot"
                  :generated-by "penpot/2.19.0-RC1-2-g77c4072b43"
                  :file-ids [file-id] :file-count 1}
                 (:props event)))
        (t/is (= 1 (count created-events)))
        (t/is (= file-id (-> created :props :id)))
        (t/is (= (:id profile) (:profile-id created)))
        (t/is (= (:default-team-id profile) (-> created :props :team-id)))))))

(t/deftest a-failed-import-submits-its-terminal-outcome
  (with-redefs [audit/submit real-audit-submit
                cf/audit-persist? true
                cf/telemetry-enabled? false
                cf/webhooks-enabled? false]
    (let [profile (th/create-profile* 1)
          params  {:project-id (:default-project-id profile) :name "imported" :version 3}
          staged  (stage-fixture profile)
          attempt (start-import profile params staged)
          job-id  (:id attempt)
          cfg     (attempt-cfg attempt)]
      (with-redefs [v3/import-files! (fn [_] (throw (ex-info "boom" {:type :internal})))]
        (t/is (thrown? Throwable (run-import attempt))))
      (t/is (= 1 (jobs/fail cfg job-id {:type :internal :code :unexpected-error :hint "import failed"})))
      (t/is (zero? (jobs/fail cfg job-id {:type :internal :code :unexpected-error :hint "import failed"})))
      (let [[event :as events] (get-audit-events "import-binfile")]
        (t/is (= 1 (count events)))
        (t/is (= (:id profile) (:profile-id event)))
        (t/is (= "failed" (-> event :props :status)))
        (t/is (= job-id (-> event :props :job-id)))
        (t/is (not (contains? (:props event) :file-ids)))
        (t/is (not (contains? (:props event) :file-count))))
      (t/is (empty? (get-audit-events "create-file"))))))

(t/deftest a-queued-cancellation-submits-one-outcome-without-loading-input
  (with-redefs [audit/submit real-audit-submit
                cf/audit-persist? true
                cf/telemetry-enabled? false
                cf/webhooks-enabled? false]
    (let [profile (th/create-profile* 1)
          params  {:project-id (:default-project-id profile) :name "imported" :version 3}
          job-id  (create-import-job profile (assoc params :upload-id (stage-fixture profile)))]
      (t/is (= 1 (jobs/cancel th/*system* job-id)))
      (t/is (zero? (jobs/cancel th/*system* job-id)))
      (t/is (zero? (jobs/complete th/*system* :job-id job-id :result nil)))
      (let [[event :as events] (get-audit-events "import-binfile")]
        (t/is (= 1 (count events)))
        (t/is (= (:id profile) (:profile-id event)))
        (t/is (= "cancelled" (-> event :props :status)))
        (t/is (= job-id (-> event :props :job-id)))
        (t/is (not (contains? (:props event) :file-ids)))
        (t/is (not (contains? (:props event) :file-count))))
      (t/is (empty? (get-audit-events "create-file"))))))

(t/deftest cancellation-after-the-last-progress-check-rolls-back-the-import
  (with-redefs [audit/submit real-audit-submit
                cf/audit-persist? true
                cf/telemetry-enabled? false
                cf/webhooks-enabled? false]
    (let [profile (th/create-profile* 1)
          params  {:project-id (:default-project-id profile) :name "imported" :version 3}
          staged  (stage-fixture profile)
          attempt (start-import profile params staged)
          job-id  (:id attempt)
          run     bfj/run
          result  (with-redefs [bfj/run (fn [cfg context f]
                                          (let [result (run cfg context f)]
                                            (jobs/cancel th/*system* job-id)
                                            result))]
                    (ex/try! (run-import attempt)))]
      (t/is (instance? InterruptedException result))
      (t/is (= "cancelled" (:status (jobs/get-job th/*system* job-id))))
      (t/is (empty? (project-files (:default-project-id profile))))
      (t/is (= ["cancelled"] (mapv #(get-in % [:props :status])
                                   (get-audit-events "import-binfile"))))
      (t/is (empty? (get-audit-events "create-file"))))))

(t/deftest file-created-events-require-full-audit-persistence
  (with-redefs [audit/submit real-audit-submit
                cf/audit-persist? false
                cf/telemetry-enabled? false
                cf/webhooks-enabled? false]
    (let [profile (th/create-profile* 1)
          params  {:project-id (:default-project-id profile) :name "imported" :version 3}
          staged  (stage-fixture profile)
          attempt (start-import profile params staged)
          result  (run-import attempt)]
      (t/is (= 1 (count (:file-ids result))))
      (t/is (empty? (get-audit-events "create-file"))))))

(t/deftest a-terminal-audit-failure-does-not-undo-the-committed-import
  (with-redefs [audit/submit real-audit-submit
                cf/audit-persist? true
                cf/telemetry-enabled? false
                cf/webhooks-enabled? false]
    (let [profile (th/create-profile* 1)
          params  {:project-id (:default-project-id profile) :name "imported" :version 3}
          staged  (stage-fixture profile)
          attempt (start-import profile params staged)
          job-id  (:id attempt)
          result  (run-import attempt)]
      (with-redefs [audit/submit (fn [cfg event]
                                   (real-audit-submit cfg event)
                                   (throw (ex-info "audit failure" {})))]
        (t/is (thrown-with-msg? Exception #"audit failure"
                                (jobs/complete (attempt-cfg attempt) :job-id job-id :result result))))
      (t/is (= "running" (:status (jobs/get-job th/*system* job-id))))
      (t/is (empty? (get-audit-events "import-binfile")))
      (t/is (= (set (:file-ids result))
               (set (map :id (project-files (:default-project-id profile))))))
      (t/is (= 1 (count (get-audit-events "create-file")))))))

(t/deftest a-file-created-audit-failure-leaves-the-imported-file-committed
  (with-redefs [audit/submit real-audit-submit
                cf/audit-persist? true
                cf/telemetry-enabled? false
                cf/webhooks-enabled? false]
    (let [profile (th/create-profile* 1)
          params  {:project-id (:default-project-id profile) :name "imported" :version 3}
          staged  (stage-fixture profile)
          attempt (start-import profile params staged)]
      (with-redefs [audit/submit (fn [cfg event]
                                   (real-audit-submit cfg event)
                                   (throw (ex-info "audit failure" {})))]
        (t/is (thrown-with-msg? Exception #"audit failure" (run-import attempt))))
      (t/is (= 1 (count (project-files (:default-project-id profile)))))
      (t/is (empty? (get-audit-events "create-file")))
      (t/is (empty? (get-audit-events "import-binfile"))))))

(t/deftest an-aborted-import-does-not-report-a-cancellation
  (with-redefs [audit/submit real-audit-submit
                cf/audit-persist? true
                cf/telemetry-enabled? false
                cf/webhooks-enabled? false]
    (let [profile (th/create-profile* 1)
          params  {:project-id (:default-project-id profile) :name "imported" :version 3}
          staged  (stage-fixture profile)
          attempt (start-import profile params staged)
          job-id  (:id attempt)]
      (th/db-update! :job {:status "aborted"} {:id job-id})
      (t/is (instance? InterruptedException (ex/try! (run-import attempt))))
      (t/is (zero? (jobs/cancel th/*system* job-id)))
      (t/is (empty? (get-audit-events "import-binfile")))
      (t/is (empty? (get-audit-events "create-file"))))))
