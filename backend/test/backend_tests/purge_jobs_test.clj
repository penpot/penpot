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
   [app.features.deletion-order :as orders]
   [app.features.file-changes :as fchanges]
   [app.features.library-purge :as libraries]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.main :as main]
   [app.storage :as sto]
   [app.tasks.file-purge-scheduler :as scheduler]
   [app.tasks.purge-preview :as preview]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.test :as t])
  (:import
   (java.sql SQLTransientException)))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- mark-file
  [cfg id generation deadline]
  (db/update! cfg :file {:deleted-at deadline} {:id id})
  (orders/record-order cfg :file id {:root-type :file :root-id id :generation generation})
  (orders/record-propagation cfg :file id generation))

(defn- create-file
  [profile i]
  (:id (th/create-file* i {:profile-id (:id profile)
                           :project-id (:default-project-id profile)
                           :is-shared true})))

(defn- create-candidate
  [profile i deadline]
  (let [file-id    (create-file profile i)
        generation (uuid/next)]
    (db/tx-run! th/*system* mark-file file-id generation deadline)
    {:file-id file-id :generation generation}))

(defn- reconcile
  []
  (preview/reconcile-preview th/*system* nil))

(defn- execute
  [job-id]
  (#'runner/execute-job th/*system* (th/db-get :job {:id job-id})))

(defn- purge-flags
  []
  (conj cf/flags :file-purge-jobs :deletion-generations :preserve-deleted-libraries))

(defn- find-file
  [id]
  (th/db-get :file {:id id} {::db/remove-deleted false}))

(defn- reconcile-purge
  [params]
  (scheduler/reconcile-file th/*system* params))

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
        params  {:file-id (uuid/next) :generation (uuid/next)}]
    (t/is (= params (jobs/validate-params job-def (jobs/decode-params job-def (db/json params)))))
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (jobs/validate-params job-def (assoc params :delete true))))
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (jobs/validate-params job-def (dissoc params :generation))))))

(t/deftest a-due-file-is-previewed-once-without-changing-the-file
  (let [profile  (th/create-profile* 1)
        deadline (ct/truncate (ct/in-past "1h") :micros)
        due      (create-candidate profile 1 deadline)
        _        (create-candidate profile 2 (ct/in-future "1h"))
        job-ids  (:job-ids (reconcile))
        job-id   (first job-ids)]
    (t/is (= 1 (count job-ids)))
    (t/is (= "purge" (:queue (jobs/get-job th/*system* job-id))))
    (t/is (empty? (:job-ids (reconcile))))
    (let [{:keys [status result]} (execute job-id)]
      (t/is (= "completed" status))
      (t/is (= {:eligible true} result))
      (jobs/complete th/*system* {:job-id job-id :result result}))
    (t/is (empty? (:job-ids (reconcile))))
    (t/is (= deadline (:deleted-at (th/db-get :file {:id (:file-id due)} {::db/remove-deleted false}))))
    (t/is (= (:generation due) (:generation (orders/get-deletion-order th/*system* :file (:file-id due)))))))

(t/deftest a-stale-preview-does-not-authorize-the-new-generation
  (let [profile   (th/create-profile* 1)
        deadline  (ct/in-past "1h")
        {:keys [file-id]} (create-candidate profile 1 deadline)
        stale-id  (first (:job-ids (reconcile)))
        new-gen   (uuid/next)]
    (db/tx-run! th/*system* mark-file file-id new-gen deadline)
    (t/is (empty? (:job-ids (reconcile))))
    (let [{:keys [result]} (execute stale-id)]
      (t/is (= {:eligible false} result))
      (jobs/complete th/*system* {:job-id stale-id :result result}))
    (let [current-id (first (:job-ids (reconcile)))]
      (t/is (not= stale-id current-id))
      (t/is (= {:eligible true} (:result (execute current-id)))))))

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
      (t/is (nil? (execute job-id)))
      (th/db-update! :job {:status "aborted" :modified-at old} {:id replacement})
      (t/is (empty? (:job-ids (reconcile)))))))

(t/deftest a-preview-interrupted-after-checking-the-file-can-be-run-again
  (let [profile  (th/create-profile* 1)
        deadline (ct/truncate (ct/in-past "1h") :micros)
        due      (create-candidate profile 1 deadline)
        job-id   (first (:job-ids (reconcile)))]
    ;; The runner did the check but never recorded completion.
    (t/is (= {:eligible true} (:result (execute job-id))))
    (th/db-update! :job {:status "aborted" :modified-at (ct/in-past "6m")} {:id job-id})
    (let [replacement (first (:job-ids (reconcile)))]
      (t/is (not= job-id replacement))
      (t/is (= {:eligible true} (:result (execute replacement)))))
    (t/is (= deadline (:deleted-at (th/db-get :file {:id (:file-id due)} {::db/remove-deleted false}))))))

(t/deftest another-reconciler-cannot-admit-before-the-first-commits
  (let [profile (th/create-profile* 1)
        _       (create-candidate profile 1 (ct/in-past "1h"))]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (t/is (= 1 (count (:job-ids (preview/reconcile-preview cfg nil)))))
                  (t/is (= :busy (:status (reconcile))))))
    (t/is (empty? (:job-ids (reconcile))))))

(t/deftest the-queue-capacity-is-shared-but-not-with-other-tenants
  (let [profile (th/create-profile* 1)
        _       (create-candidate profile 1 (ct/in-past "1h"))]
    (dotimes [_ 32]
      (th/db-update! :job {:queue "purge" :status "retry"} {:id (th/create-job* :preview-file-purge {})}))
    (t/is (= :full (:status (reconcile))))
    (let [{:keys [id]} (first (th/db-query :job {:queue "purge"}))]
      (th/db-update! :job {:tenant (str (cf/get :tenant) "-other")} {:id id}))
    (t/is (= 1 (count (:job-ids (reconcile)))))
    (t/is (= :full (:status (reconcile))))))

(t/deftest a-page-with-no-verified-orders-does-not-hide-later-candidates
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        earlier    (ct/in-past "2h")
        deadline   (ct/in-past "1h")]
    (th/db-exec! ["INSERT INTO file (id, project_id, name, deleted_at)
                   SELECT gen_random_uuid(), ?, 'Unverified file', ? FROM generate_series(1, 64)"
                  project-id earlier])
    (create-candidate profile 1 deadline)
    (let [{cursor :next job-ids :job-ids} (reconcile)]
      (t/is (empty? job-ids))
      (t/is (some? cursor))
      (let [second-page (preview/reconcile-preview th/*system* cursor)]
        (t/is (= 1 (count (:job-ids second-page))))
        (t/is (nil? (:next second-page)))))))

(t/deftest a-file-purge-runs-without-the-cutover-flags
  (let [profile   (th/create-profile* 1)
        params    (create-candidate profile 1 (ct/in-past "1h"))
        flags     (disj (purge-flags) :preserve-deleted-libraries)]
    (with-redefs [cf/flags flags]
      (let [job-id (:job-id (reconcile-purge params))
            result (execute job-id)]
        (t/is (= "completed" (:status result)))
        (t/is (= {:deleted true} (:result result)))
        (t/is (nil? (find-file (:file-id params))))))))

(t/deftest discovery-is-scheduled-without-cutover-flags
  (let [flags (purge-flags)]
    (with-redefs [cf/flags (disj flags :file-purge-jobs)]
      (t/is (some #(= :file-purge-scheduler (:job %)) (main/worker-cron-entries)))
      (t/is (= {:admitted 0} (th/run-task! :file-purge-scheduler {}))))
    (with-redefs [cf/flags flags]
      (t/is (some #(= :file-purge-scheduler (:job %)) (main/worker-cron-entries))))))

(t/deftest purge-file-deletes-only-its-file-and-writes-audit-once
  (let [profile (th/create-profile* 1)
        {:keys [file-id] :as params} (create-candidate profile 1 (ct/in-past "1h"))
        other   (create-candidate profile 2 (ct/in-past "1h"))
        media   (attach-media file-id)
        later   (ct/in-future "24h")
        events  (atom [])]
    (th/db-insert! :file-change {:file-id file-id :kind fchanges/revision-kind :deleted-at later})
    (th/db-insert! :file-data {:file-id file-id :id (uuid/next) :type "fragment" :deleted-at later})
    (th/db-insert! :file-thumbnail {:file-id file-id :revn 1 :media-id media :deleted-at later})
    (th/db-insert! :file-tagged-object-thumbnail {:file-id file-id :object-id "frame" :media-id media})
    (th/db-update! :file-media-object {:deleted-at (ct/in-past "1h")} {:file-id file-id})
    (th/db-insert! :file-library-sync {:file-id file-id :library-file-id (:file-id other)})
    (th/db-insert! :file-library-sync {:file-id (:file-id other) :library-file-id file-id})
    (th/with-audit-config (conj (purge-flags) :nexus)
      [audit/submit (fn [_ event] (swap! events conj event))]
      (let [job-id (:job-id (reconcile-purge params))]
        (t/is (= :not-admitted (:status (reconcile-purge params))))
        (t/is (= {:deleted false} (th/run-legacy-purge :file file-id)))
        (t/is (= {:processed 0} (th/run-task! :file-assets-gc)))
        (t/is (some? (find-file file-id)))
        (t/is (some? (th/db-get :file-media-object {:file-id file-id} {::db/remove-deleted false})))
        (t/is (= {:deleted true} (:result (execute job-id))))
        (t/is (nil? (execute job-id)))
        (t/is (= "completed" (:status (jobs/get-job th/*system* job-id))))
        (t/is (nil? (find-file file-id)))
        (t/is (some? (find-file (:file-id other))))
        (t/is (nil? (orders/get-deletion-order th/*system* :file file-id)))
        (doseq [table [:file-change :file-data :file-thumbnail :file-tagged-object-thumbnail :file-media-object :file-library-sync]]
          (t/is (empty? (th/db-query table {:file-id file-id} {::db/remove-deleted false}))))
        (t/is (nil? (th/db-get :file-library-sync {:library-file-id file-id})))
        (t/is (some? (:touched-at (th/db-get :storage-object {:id media}))))
        (t/is (= [{:name "hard-delete-objects"
                   :type "command"
                   :props {:objects {:file-ids [file-id]}}
                   :context {:triggered-by "purge-file"}}]
                 @events))))))

(t/deftest a-failed-purge-audit-rolls-back-the-file-and-its-touches
  (let [profile (th/create-profile* 1)
        {:keys [file-id] :as params} (create-candidate profile 1 (ct/in-past "1h"))
        media   (attach-media file-id)]
    (th/with-audit-config (conj (purge-flags) :nexus)
      [audit/submit (fn [_ _] (throw (ex-info "audit unavailable" {})))]
      (let [job-id (:job-id (reconcile-purge params))]
        (t/is (= "retry" (:status (execute job-id))))
        (t/is (some? (find-file file-id)))
        (t/is (some? (th/db-get :file-media-object {:file-id file-id})))
        (t/is (nil? (:touched-at (th/db-get :storage-object {:id media}))))
        (t/is (= (:generation params) (:generation (orders/get-deletion-order th/*system* :file file-id))))))))

(t/deftest a-job-aborted-before-the-delete-commits-can-be-replaced
  (let [profile (th/create-profile* 1)
        {:keys [file-id] :as params} (create-candidate profile 1 (ct/in-past "1h"))
        media   (attach-media file-id)
        job-id  (atom nil)]
    (th/with-audit-config (conj (purge-flags) :nexus)
      [audit/submit (fn [_ _]
                      (th/db-update! :job {:status "aborted" :modified-at (ct/in-past "6m")}
                                     {:id @job-id}))]
      (reset! job-id (:job-id (reconcile-purge params)))
      (t/is (= "interrupted" (:status (execute @job-id)))))
    (t/is (some? (find-file file-id)))
    (t/is (nil? (:touched-at (th/db-get :storage-object {:id media}))))
    (with-redefs [cf/flags (purge-flags)]
      (let [replacement (:job-id (reconcile-purge params))]
        (t/is (not= @job-id replacement))
        (t/is (= {:deleted true} (:result (execute replacement))))
        (t/is (nil? (find-file file-id)))))))

(t/deftest a-file-purge-removes-incoming-links-without-mutating-consumers
  (let [profile (th/create-profile* 1)
        {:keys [file-id] :as params} (create-candidate profile 1 (ct/in-past "1h"))
        target  (create-file profile 2)
        before  (dissoc (find-file target) :features)]
    (with-redefs [cf/flags (purge-flags)]
      (let [job-id (:job-id (reconcile-purge params))
            link   {:file-id target :library-file-id file-id}]
        (th/db-insert! :file-library-rel link)
        (th/db-insert! :file-library-sync link)
        (t/is (= {:deleted true} (:result (execute job-id))))
        (t/is (nil? (th/db-get :file-library-rel link)))
        (t/is (nil? (th/db-get :file-library-sync link)))
        (t/is (= before (dissoc (find-file target) :features)))))))

(t/deftest a-file-purge-removes-a-legacy-cycle-and-keeps-an-alternative-link
  (let [profile     (th/create-profile* 1)
        {:keys [file-id] :as params} (create-candidate profile 1 (ct/in-past "1h"))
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
      (t/is (= {:deleted true} (:result (execute (:job-id (reconcile-purge params))))))
      (t/is (nil? (th/db-get :file-library-rel incoming)))
      (t/is (nil? (th/db-get :file-library-rel outgoing)))
      (t/is (nil? (th/db-get :file-library-sync incoming)))
      (t/is (nil? (th/db-get :file-library-sync outgoing)))
      (t/is (some? (th/db-get :file-library-rel surviving)))
      (t/is (some? (th/db-get :file-library-sync surviving))))))

(t/deftest a-file-purge-retries-when-the-file-is-locked
  (let [profile (th/create-profile* 1)
        {:keys [file-id] :as params} (create-candidate profile 1 (ct/in-past "1h"))]
    (with-redefs [cf/flags (purge-flags)]
      (let [job-id (:job-id (reconcile-purge params))]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (db/exec-one! cfg ["SELECT id FROM file WHERE id = ? FOR UPDATE" file-id])
                      (let [{:keys [status error]} (execute job-id)]
                        (t/is (= "retry" status))
                        (t/is (instance? SQLTransientException error)))))
        (t/is (some? (find-file file-id)))
        (th/db-update! :job {:status "retry"} {:id job-id})
        (t/is (= {:deleted true} (:result (execute job-id))))))))

(t/deftest a-purge-job-cannot-replay-an-order-superseded-after-admission
  (let [profile  (th/create-profile* 1)
        deadline (ct/in-past "1h")
        {:keys [file-id] :as params} (create-candidate profile 1 deadline)
        next-gen (uuid/next)]
    (with-redefs [cf/flags (purge-flags)]
      (let [job-id (:job-id (reconcile-purge params))]
        (db/tx-run! th/*system* mark-file file-id next-gen deadline)
        (t/is (= {:deleted false} (:result (execute job-id))))
        (t/is (some? (find-file file-id)))
        (t/is (= :admitted (:status (reconcile-purge (assoc params :generation next-gen)))))))))

(t/deftest a-file-purge-cannot-bypass-a-personal-default-reference
  (let [profile (th/create-profile* 1)
        {:keys [file-id] :as params} (create-candidate profile 1 (ct/in-past "1h"))]
    (with-redefs [cf/flags (purge-flags)]
      (let [job-id (:job-id (reconcile-purge params))]
        (th/db-update! :project {:deleted-at (ct/in-future "1h")} {:id (:default-project-id profile)})
        (let [{:keys [status error]} (execute job-id)]
          (t/is (= "retry" status))
          (t/is (th/ex-of-code? error :file-purge-blocked)))
        (t/is (some? (find-file file-id)))
        (th/db-update! :project {:deleted-at nil} {:id (:default-project-id profile)})
        (th/db-update! :job {:status "retry"} {:id job-id})
        (t/is (= {:deleted true} (:result (execute job-id))))))))

(t/deftest an-ancestral-file-order-belongs-to-the-project-purge
  (let [profile (th/create-profile* 1)
        project (:id (th/create-project* 2 {:profile-id (:id profile) :team-id (:default-team-id profile)}))
        file-id (create-file (assoc profile :default-project-id project) 1)
        target  (create-file profile 2)
        date    (ct/in-past "1h")]
    (th/link-file-to-library* {:file-id target :library-id file-id})
    (with-redefs [cf/flags (purge-flags)]
      (let [order (db/tx-run! th/*system*
                              (fn [cfg]
                                (db/update! cfg :project {:deleted-at date} {:id project})
                                (orders/admit-delete cfg :project project date)))]
        (th/run-task! :delete-object order)
        (t/is (true? (:is-shared (find-file file-id))))
        (t/is (some? (th/db-get :file-library-rel {:file-id target :library-file-id file-id})))
        (t/is (= {:admitted 0} (th/run-task! :file-purge-scheduler {})))
        (t/is (= {:deleted false} (th/run-legacy-purge :file file-id)))
        (t/is (some? (find-file file-id)))
        (t/is (= {:admitted 1} (th/run-task! :project-purge-scheduler {})))
        (let [parent (first (th/db-query :job {:name "purge-project" :status "new"}))]
          (t/is (:waiting (:result (execute (:id parent)))))
          (let [child (first (th/db-query :job {:name "purge-file" :status "new"}))]
            (t/is (= {:deleted true} (:result (execute (:id child)))))))
        (t/is (nil? (find-file file-id)))
        (t/is (nil? (th/db-get :file-library-sync {:file-id target :library-file-id file-id})))))))

(t/deftest legacy-file-purge-does-not-remove-a-library-edge-during-a-graph-check
  (let [profile (th/create-profile* 1)
        file-id (create-file profile 1)
        target  (create-file profile 2)
        link    {:file-id target :library-file-id file-id}]
    (th/link-file-to-library* {:file-id target :library-id file-id})
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
    (with-redefs [cf/flags (purge-flags)]
      (db/tx-run! th/*system*
                  (fn [{:keys [::db/conn]}]
                    (libraries/lock-team-graph conn (:default-team-id profile))
                    (t/is (nil? (th/run-legacy-purge :file file-id)))
                    (t/is (some? (find-file file-id)))
                    (t/is (some? (th/db-get :file-library-rel link)))))
      (t/is (= {:deleted true} (th/run-legacy-purge :file file-id)))
      (t/is (nil? (find-file file-id)))
      (t/is (nil? (th/db-get :file-library-rel link))))))
