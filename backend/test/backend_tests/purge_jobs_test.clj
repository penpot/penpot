;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.purge-jobs-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.file-changes :as fchanges]
   [app.features.library-purge :as libraries]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.main :as main]
   [app.storage :as sto]
   [app.tasks.purge-preview :as preview]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- create-file
  [profile i]
  (:id (th/create-file* i {:profile-id (:id profile)
                           :project-id (:default-project-id profile)
                           :is-shared true})))

(defn- create-candidate
  [profile i deadline]
  (let [file-id (create-file profile i)]
    (th/db-update! :file {:deleted-at deadline} {:id file-id})
    {:file-id file-id}))

(defn- reconcile
  []
  (preview/reconcile-preview th/*system* nil))

(defn- execute
  [job-id]
  (th/execute-job th/*system* (th/db-get :job {:id job-id})))

(defn- purge-flags
  []
  (conj cf/flags :file-purge-jobs :deletion-generations :preserve-deleted-libraries))

(defn- find-file
  [id]
  (th/db-get :file {:id id} {::db/remove-deleted false}))

(defn- schedule-file-purge
  [file-id]
  (th/run-task! :purge-file-scheduler)
  (:id (th/db-get :job {:name "purge-file" :label (str "file:" file-id) :status "new"})))

(defn- attach-media
  [file-id]
  (let [storage (::sto/storage th/*system*)
        id      (:id (sto/put-object! storage {::sto/content (sto/content "purge fixture")
                                               :content-type "text/plain"
                                               :bucket "file-media-object"}))]
    (th/create-file-media-object* {:file-id file-id :media-id id})
    id))

(t/deftest a-preview-job-has-a-closed-schema
  (let [job-def (jobs/get-job-def (jobs/get-defs th/*system*) :preview-file-purge)
        params  {:file-id (uuid/next) :generation (uuid/next)}
        current (dissoc params :generation)]
    (t/is (= params (jobs/validate-params job-def (jobs/decode-params job-def (db/json params)))))
    (t/is (= current (jobs/validate-params job-def (jobs/decode-params job-def (db/json current)))))
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (jobs/validate-params job-def (assoc params :delete true))))
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (jobs/validate-params job-def (dissoc params :file-id))))))

(t/deftest a-due-file-is-previewed-once-without-changing-the-file
  (let [profile  (th/create-profile* 1)
        deadline (ct/truncate (ct/in-past "1h") :micros)
        file-id  (create-file profile 1)
        future   (create-file profile 2)
        _        (th/db-update! :file {:deleted-at deadline} {:id file-id})
        _        (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id future})
        job-ids  (:job-ids (reconcile))
        job-id   (first job-ids)]
    (t/is (= 1 (count job-ids)))
    (t/is (= "cron" (:queue (jobs/get-job th/*system* job-id))))
    (t/is (empty? (:job-ids (reconcile))))
    (let [{:keys [status result]} (execute job-id)]
      (t/is (= "completed" status))
      (t/is (= {:eligible true} result)))
    (t/is (empty? (:job-ids (reconcile))))
    (t/is (= deadline (:deleted-at (find-file file-id))))))

(t/deftest an-old-generation-preview-checks-the-current-file-state
  (let [profile   (th/create-profile* 1)
        file-id   (create-file profile 1)
        _         (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
        job-id    (jobs/submit th/*system* {::jobs/name :preview-file-purge
                                            ::jobs/queue :cron
                                            ::jobs/label (str "file:" file-id)
                                            ::jobs/params {:file-id file-id :generation (uuid/next)}})]
    (t/is (= {:eligible true} (:result (execute job-id))))
    (t/is (some? (find-file file-id)))
    (t/is (empty? (:job-ids (reconcile))))))

(t/deftest a-preview-rechecks-the-current-deadline
  (let [profile (th/create-profile* 1)
        file-id (create-file profile 1)
        _       (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
        job-id  (first (:job-ids (reconcile)))]
    (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id file-id})
    (t/is (= {:eligible false} (:result (execute job-id))))
    (t/is (some? (find-file file-id)))))

(t/deftest an-aborted-preview-can-be-replaced-once-after-a-delay
  (let [profile (th/create-profile* 1)
        now     (ct/truncate (ct/now) :micros)
        old     (ct/minus now (ct/duration "6m"))
        _       (create-candidate profile 1 old)
        job-id  (first (:job-ids (reconcile)))]
    (th/db-update! :job {:status "aborted" :modified-at now} {:id job-id})
    (binding [ct/*clock* (ct/fixed-clock now)]
      (t/is (empty? (:job-ids (reconcile)))))
    (th/db-update! :job {:modified-at old} {:id job-id})
    (let [[replacement :as admitted] (:job-ids (reconcile))]
      (t/is (= 1 (count admitted)))
      (t/is (not= job-id replacement))
      (t/is (= replacement (:id (th/claim-job th/*system* replacement))))
      (t/is (= "aborted" (:status (jobs/get-job th/*system* job-id))))
      (th/db-update! :job {:status "aborted" :modified-at old} {:id replacement})
      (t/is (empty? (:job-ids (reconcile)))))))

(t/deftest a-preview-interrupted-after-checking-the-file-can-be-run-again
  (let [profile  (th/create-profile* 1)
        deadline (ct/truncate (ct/in-past "1h") :micros)
        due      (create-candidate profile 1 deadline)
        job-id   (first (:job-ids (reconcile)))]
    ;; The runner did the check but never recorded completion.
    (th/claim-job th/*system* job-id)
    (t/is (= {:eligible true}
             (th/run-claimed-handler th/*system* job-id (:params (jobs/get-job th/*system* job-id)))))
    (th/db-update! :job {:status "aborted" :modified-at (ct/in-past "6m")} {:id job-id})
    (let [replacement (first (:job-ids (reconcile)))]
      (t/is (not= job-id replacement))
      (t/is (= {:eligible true} (:result (execute replacement)))))
    (t/is (= deadline (:deleted-at (th/db-get :file {:id (:file-id due)} {::db/remove-deleted false}))))))

(t/deftest preview-admission-does-not-depend-on-the-purge-backlog
  (let [profile (th/create-profile* 1)
        _       (create-candidate profile 1 (ct/in-past "1h"))]
    (dotimes [_ 32]
      (th/db-update! :job {:queue "maintenance" :status "retry"} {:id (th/create-job* :preview-file-purge {})}))
    (t/is (= 1 (count (:job-ids (reconcile)))))
    (t/is (empty? (:job-ids (reconcile))))))

(t/deftest legacy-valkey-preview-rows-do-not-prevent-discovery
  (let [profile (th/create-profile* 1)
        file-id (:file-id (create-candidate profile 1 (ct/in-past "1h")))
        label   (str "file:" file-id)]
    (dotimes [_ 32]
      (th/db-insert! :job {:id (uuid/next)
                           :tenant (cf/get :tenant)
                           :queue "purge"
                           :name "preview-file-purge"
                           :status "scheduled"
                           :label label}))
    (let [[job-id :as admitted] (:job-ids (reconcile))]
      (t/is (= 1 (count admitted)))
      (t/is (= {:eligible true} (:result (execute job-id))))
      (t/is (= 32 (count (th/db-query :job {:queue "purge" :status "scheduled"})))))))

(t/deftest a-page-with-retained-attempts-does-not-hide-later-candidates
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        earlier    (ct/in-past "2h")
        deadline   (ct/in-past "1h")]
    (th/db-exec! ["INSERT INTO file (id, project_id, name, deleted_at)
                    SELECT gen_random_uuid(), ?, 'Previously previewed file', ? FROM generate_series(1, 64)"
                  project-id earlier])
    (doseq [[{:keys [id]} queue] (map vector
                                      (th/db-query :file {:project-id project-id :name "Previously previewed file"}
                                                   {::db/remove-deleted false})
                                      (cycle ["postgres/purge" "postgres/cron"]))]
      (let [job-id (th/create-job* :preview-file-purge {})]
        (th/db-update! :job {:queue queue :status "completed" :label (str "file:" id)} {:id job-id})))
    (create-candidate profile 1 deadline)
    (let [{cursor :next job-ids :job-ids} (reconcile)]
      (t/is (empty? job-ids))
      (t/is (some? cursor))
      (let [second-page (preview/reconcile-preview th/*system* cursor)]
        (t/is (= 1 (count (:job-ids second-page))))
        (t/is (nil? (:next second-page)))))))

(t/deftest a-file-purge-runs-without-the-cutover-flags
  (let [profile           (th/create-profile* 1)
        {:keys [file-id]} (create-candidate profile 1 (ct/in-past "1h"))
        flags             (disj (purge-flags) :file-purge-jobs :preserve-deleted-libraries)]
    (with-redefs [cf/flags flags]
      (let [job-id (schedule-file-purge file-id)
            result (execute job-id)]
        (t/is (= "completed" (:status result)))
        (t/is (= {:deleted true} (:result result)))
        (t/is (nil? (find-file file-id)))))))

(t/deftest discovery-is-scheduled-without-cutover-flags
  (let [flags (purge-flags)]
    (with-redefs [cf/flags (disj flags :file-purge-jobs)]
      (t/is (some #(= :purge-file-scheduler (:job %)) (main/worker-cron-entries)))
      (t/is (= {:admitted 0} (th/run-task! :purge-file-scheduler {}))))
    (with-redefs [cf/flags flags]
      (t/is (some #(= :purge-file-scheduler (:job %)) (main/worker-cron-entries))))))

(t/deftest purge-file-deletes-only-its-file-and-writes-audit-once
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (create-candidate profile 1 (ct/in-past "1h"))
        other   (create-candidate profile 2 (ct/in-past "1h"))
        media   (attach-media file-id)
        later   (ct/in-future "24h")
        events  (atom [])]
    (th/insert-history {:file-id file-id :revn 1 :kind fchanges/revision-kind :deleted-at later})
    (th/db-insert! :file-data {:file-id file-id :id (uuid/next) :type "fragment" :deleted-at later})
    (th/db-insert! :file-thumbnail {:file-id file-id :revn 1 :media-id media :deleted-at later})
    (th/db-insert! :file-tagged-object-thumbnail {:file-id file-id :object-id "frame" :media-id media})
    (th/db-update! :file-media-object {:deleted-at (ct/in-past "1h")} {:file-id file-id})
    (th/db-insert! :file-library-sync {:file-id file-id :library-file-id (:file-id other)})
    (th/db-insert! :file-library-sync {:file-id (:file-id other) :library-file-id file-id})
    (th/with-audit-config (conj (purge-flags) :nexus)
      [audit/submit (fn [_ event] (swap! events conj event))]
      (let [job-id (schedule-file-purge file-id)]
        (t/is (= {:admitted 0} (th/run-task! :purge-file-scheduler)))
        (t/is (= {:deleted false} (th/run-legacy-purge :file file-id)))
        (t/is (= {:processed 0} (th/run-task! :file-assets-gc)))
        (t/is (some? (find-file file-id)))
        (t/is (some? (th/db-get :file-media-object {:file-id file-id} {::db/remove-deleted false})))
        (t/is (= {:deleted true} (:result (execute job-id))))
        (t/is (nil? (th/claim-job th/*system* job-id)))
        (t/is (= "completed" (:status (jobs/get-job th/*system* job-id))))
        (t/is (nil? (find-file file-id)))
        (t/is (some? (find-file (:file-id other))))
        (doseq [table [:file-change :file-data :file-thumbnail :file-tagged-object-thumbnail :file-media-object :file-library-sync]]
          (t/is (empty? (th/db-query table {:file-id file-id} {::db/remove-deleted false}))))
        (t/is (nil? (th/db-get :file-library-sync {:library-file-id file-id})))
        (t/is (some? (:touched-at (th/db-get :storage-object {:id media}))))
        (t/is (= [{:name "hard-delete-objects"
                   :type "command"
                   :props {:objects {:file-ids [file-id]}
                           :reason {:version 1 :root {:type :file :id file-id}}}
                   :context {:triggered-by "purge-file"}}]
                 @events))))))

(t/deftest a-failed-purge-audit-rolls-back-the-file-and-its-touches
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (create-candidate profile 1 (ct/in-past "1h"))
        media   (attach-media file-id)]
    (th/with-audit-config (conj (purge-flags) :nexus)
      [audit/submit (fn [_ _] (throw (ex-info "audit unavailable" {})))]
      (let [job-id (schedule-file-purge file-id)]
        (t/is (= "retry" (:status (execute job-id))))
        (t/is (some? (find-file file-id)))
        (t/is (some? (th/db-get :file-media-object {:file-id file-id})))
        (t/is (nil? (:touched-at (th/db-get :storage-object {:id media}))))))))

(t/deftest a-job-aborted-before-the-delete-commits-can-be-replaced
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (create-candidate profile 1 (ct/in-past "1h"))
        media   (attach-media file-id)
        job-id  (atom nil)]
    (th/with-audit-config (conj (purge-flags) :nexus)
      [audit/submit (fn [_ _]
                      (th/db-update! :job {:status "aborted" :modified-at (ct/in-past "6m")}
                                     {:id @job-id}))]
      (reset! job-id (schedule-file-purge file-id))
      (t/is (= "interrupted" (:status (execute @job-id)))))
    (t/is (some? (find-file file-id)))
    (t/is (nil? (:touched-at (th/db-get :storage-object {:id media}))))
    (with-redefs [cf/flags (purge-flags)]
      (let [replacement (schedule-file-purge file-id)]
        (t/is (not= @job-id replacement))
        (t/is (= {:deleted true} (:result (execute replacement))))
        (t/is (nil? (find-file file-id)))))))

(t/deftest a-file-purge-removes-incoming-links-without-mutating-consumers
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (create-candidate profile 1 (ct/in-past "1h"))
        target  (create-file profile 2)
        before  (dissoc (find-file target) :features)]
    (with-redefs [cf/flags (purge-flags)]
      (let [job-id (schedule-file-purge file-id)
            link   {:file-id target :library-file-id file-id}]
        (th/db-insert! :file-library-rel link)
        (th/db-insert! :file-library-sync link)
        (t/is (= {:deleted true} (:result (execute job-id))))
        (t/is (nil? (th/db-get :file-library-rel link)))
        (t/is (nil? (th/db-get :file-library-sync link)))
        (t/is (= before (dissoc (find-file target) :features)))))))

(t/deftest a-file-purge-removes-a-legacy-cycle-and-keeps-an-alternative-link
  (let [profile     (th/create-profile* 1)
        {:keys [file-id]} (create-candidate profile 1 (ct/in-past "1h"))
        other       (create-file profile 2)
        alternative (create-file profile 3)
        incoming    {:file-id other :library-file-id file-id}
        outgoing    {:file-id file-id :library-file-id other}
        surviving   {:file-id other :library-file-id alternative}]
    (th/db-insert! :file-library-rel incoming)
    (th/db-insert! :file-library-rel outgoing)
    (th/db-insert! :file-library-rel surviving)
    (th/db-insert! :file-library-sync incoming)
    (th/db-insert! :file-library-sync outgoing)
    (th/db-insert! :file-library-sync surviving)
    (with-redefs [cf/flags (purge-flags)]
      (t/is (= {:deleted true} (:result (execute (schedule-file-purge file-id)))))
      (t/is (nil? (th/db-get :file-library-rel incoming)))
      (t/is (nil? (th/db-get :file-library-rel outgoing)))
      (t/is (nil? (th/db-get :file-library-sync incoming)))
      (t/is (nil? (th/db-get :file-library-sync outgoing)))
      (t/is (some? (th/db-get :file-library-rel surviving)))
      (t/is (some? (th/db-get :file-library-sync surviving))))))

(t/deftest a-file-purge-retries-when-the-file-is-locked
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (create-candidate profile 1 (ct/in-past "1h"))]
    (with-redefs [cf/flags (purge-flags)]
      (let [job-id (schedule-file-purge file-id)]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (db/exec-one! cfg ["SELECT id FROM file WHERE id = ? FOR UPDATE" file-id])
                      (let [{:keys [status retry-num error]} (execute job-id)]
                        (t/is (= "retry" status))
                        (t/is (= 1 retry-num))
                        (t/is (= :failed (:code error))))))
        (t/is (some? (find-file file-id)))
        (th/db-update! :job {:scheduled-at (ct/in-past "1s")} {:id job-id})
        (t/is (= {:deleted true} (:result (execute job-id))))))))

(t/deftest a-purge-job-rechecks-a-restored-file-after-admission
  (let [profile  (th/create-profile* 1)
        deadline (ct/in-past "1h")
        {:keys [file-id]} (create-candidate profile 1 deadline)]
    (with-redefs [cf/flags (purge-flags)]
      (let [job-id (schedule-file-purge file-id)]
        (th/db-update! :file {:deleted-at nil} {:id file-id})
        (t/is (= {:deleted false} (:result (execute job-id))))
        (t/is (some? (find-file file-id)))))))

(t/deftest a-purge-job-rechecks-a-future-deadline-after-admission
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (create-candidate profile 1 (ct/in-past "1h"))]
    (with-redefs [cf/flags (purge-flags)]
      (let [job-id (schedule-file-purge file-id)]
        (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id file-id})
        (t/is (= {:deleted false} (:result (execute job-id))))
        (t/is (some? (find-file file-id)))))))

(t/deftest a-purge-job-applies-to-a-current-due-deletion-after-readmission
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (create-candidate profile 1 (ct/in-past "1h"))]
    (with-redefs [cf/flags (purge-flags)]
      (let [job-id (schedule-file-purge file-id)]
        (th/db-update! :file {:deleted-at nil} {:id file-id})
        (th/db-update! :file {:deleted-at (ct/in-past "30m")} {:id file-id})
        (t/is (= {:deleted true} (:result (execute job-id))))
        (t/is (nil? (find-file file-id)))))))

(t/deftest a-file-purge-cannot-bypass-a-personal-default-reference
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (create-candidate profile 1 (ct/in-past "1h"))]
    (with-redefs [cf/flags (purge-flags)]
      (let [job-id (schedule-file-purge file-id)]
        (th/db-update! :project {:deleted-at (ct/in-future "1h")} {:id (:default-project-id profile)})
        (let [{:keys [status error]} (execute job-id)]
          (t/is (= "retry" status))
          (t/is (= :file-purge-blocked (:code error))))
        (t/is (some? (find-file file-id)))
        (th/db-update! :project {:deleted-at nil} {:id (:default-project-id profile)})
        (th/db-update! :job {:scheduled-at (ct/in-past "1s")} {:id job-id})
        (t/is (= {:deleted true} (:result (execute job-id))))))))

(t/deftest a-project-root-purges-its-linked-file
  (let [profile (th/create-profile* 1)
        project (:id (th/create-project* 2 {:profile-id (:id profile) :team-id (:default-team-id profile)}))
        file-id (create-file (assoc profile :default-project-id project) 1)
        target  (create-file profile 2)
        date    (ct/in-past "1h")]
    (th/link-file-to-library* {:file-id target :library-id file-id})
    (with-redefs [cf/flags (purge-flags)]
      (th/db-update! :project {:deleted-at date} {:id project})
      (t/is (true? (:is-shared (find-file file-id))))
      (t/is (some? (th/db-get :file-library-rel {:file-id target :library-file-id file-id})))
      (t/is (= {:admitted 0} (th/run-task! :purge-file-scheduler {})))
      (t/is (= {:deleted false} (th/run-legacy-purge :file file-id)))
      (t/is (some? (find-file file-id)))
      (t/is (= {:admitted 1} (th/run-task! :purge-project-scheduler {})))
      (let [parent (first (th/db-query :job {:name "purge-project" :status "new"}))]
        (t/is (= "retry" (:status (execute (:id parent)))))
        (let [child (first (th/db-query :job {:name "purge-file" :status "new"}))]
          (t/is (= {:deleted true} (:result (execute (:id child)))))))
      (t/is (nil? (find-file file-id)))
      (t/is (nil? (th/db-get :file-library-sync {:file-id target :library-file-id file-id}))))))

(t/deftest file-purge-does-not-remove-a-library-edge-during-a-graph-check
  (let [profile (th/create-profile* 1)
        file-id (create-file profile 1)
        target  (create-file profile 2)
        link    {:file-id target :library-file-id file-id}]
    (th/link-file-to-library* {:file-id target :library-id file-id})
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
    (with-redefs [cf/flags (purge-flags)]
      (let [job-id (schedule-file-purge file-id)]
        (db/tx-run! th/*system*
                    (fn [{:keys [::db/conn]}]
                      (libraries/lock-team-graph conn (:default-team-id profile))
                      (let [{:keys [status retry-num error]} (execute job-id)]
                        (t/is (= "retry" status))
                        (t/is (= 1 retry-num))
                        (t/is (= "Library dependency graph is busy" (:hint error)))
                        (t/is (some? (find-file file-id)))
                        (t/is (some? (th/db-get :file-library-rel link))))))
        (th/db-update! :job {:scheduled-at (ct/in-past "1s")} {:id job-id})
        (t/is (= {:deleted true} (:result (execute job-id))))
        (t/is (nil? (find-file file-id)))
        (t/is (nil? (th/db-get :file-library-rel link)))))))
