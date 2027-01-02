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
   [app.features.file-lifecycle :as lifecycle]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.main :as main]
   [app.storage :as sto]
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

(defn- execute
  [job-id]
  (th/execute-job th/*system* (th/db-get :job {:id job-id})))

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

(t/deftest file-purge-discovery-skips-only-active-targets
  (let [profile (th/create-profile* 1)
        due     (ct/in-past "1h")
        file-a  (:file-id (create-candidate profile 1 due))
        job-id  (schedule-file-purge file-a)
        file-b  (:file-id (create-candidate profile 2 due))]
    (t/is (= {:admitted 1} (th/run-task! :purge-file-scheduler)))
    (let [jobs (th/db-query :job {:name "purge-file" :status "new"})]
      (t/is (= 2 (count jobs)))
      (t/is (= #{(str "file:" file-a) (str "file:" file-b)} (into #{} (map :label) jobs)))
      (t/is (some #(= job-id (:id %)) jobs)))))

(t/deftest a-due-file-is-scheduled-and-purged
  (let [profile           (th/create-profile* 1)
        {:keys [file-id]} (create-candidate profile 1 (ct/in-past "1h"))
        job-id            (schedule-file-purge file-id)
        result            (execute job-id)]
    (t/is (= "completed" (:status result)))
    (t/is (= {:deleted true} (:result result)))
    (t/is (nil? (find-file file-id)))))

(t/deftest file-purge-discovery-is-scheduled
  (t/is (some #(= :purge-file-scheduler (:job %)) (main/worker-cron-entries)))
  (t/is (= {:admitted 0} (th/run-task! :purge-file-scheduler {}))))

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
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit (fn [_ event] (swap! events conj event))]
      (let [job-id (schedule-file-purge file-id)]
        (t/is (= {:admitted 0} (th/run-task! :purge-file-scheduler)))
        (t/is (= {:processed 1} (th/run-task! :purge-file-assets)))
        (t/is (some? (find-file file-id)))
        (t/is (nil? (th/db-get :file-media-object {:file-id file-id} {::db/remove-deleted false})))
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
                           :deletion-source {:type :file :id file-id}}
                   :context {:triggered-by "purge-file"}}]
                 @events))))))

(t/deftest a-failed-purge-audit-rolls-back-the-file-and-its-touches
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (create-candidate profile 1 (ct/in-past "1h"))
        media   (attach-media file-id)]
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit (fn [_ _] (throw (ex-info "audit unavailable" {})))]
      (let [job-id (schedule-file-purge file-id)]
        (t/is (= "retry" (:status (execute job-id))))
        (th/db-exec! ["UPDATE job SET scheduled_at = clock_timestamp() WHERE id = ?" job-id])
        (t/is (= "failed" (:status (execute job-id))))
        (t/is (some? (find-file file-id)))
        (t/is (some? (th/db-get :file-media-object {:file-id file-id})))
        (t/is (nil? (:touched-at (th/db-get :storage-object {:id media}))))))
    (let [replacement (schedule-file-purge file-id)]
      (t/is (= {:deleted true} (:result (execute replacement))))
      (t/is (nil? (find-file file-id))))))

(t/deftest an-abort-does-not-undo-an-authorized-delete
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (create-candidate profile 1 (ct/in-past "1h"))
        media   (attach-media file-id)
        job-id  (atom nil)]
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit (fn [_ _]
                      (th/db-update! :job {:status "aborted"} {:id @job-id}))]
      (reset! job-id (schedule-file-purge file-id))
      (t/is (= "aborted" (:status (execute @job-id)))))
    (t/is (empty? (th/db-query :job-event {:job-id @job-id :kind "end"})))
    (t/is (nil? (find-file file-id)))
    (t/is (some? (:touched-at (th/db-get :storage-object {:id media}))))
    (t/is (nil? (schedule-file-purge file-id)))))

(def ^:private real-audit-submit audit/submit)

(t/deftest recovering-after-delete-does-not-audit-twice
  (let [profile           (th/create-profile* 1)
        {:keys [file-id]} (create-candidate profile 1 (ct/in-past "1h"))
        id                (schedule-file-purge file-id)
        attempt           (th/claim-job th/*system* id)]
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit real-audit-submit]
      (t/is (= {:deleted true}
               (th/run-claimed-handler th/*system* id (db/decode-json-pgobject (:params attempt)))))
      (t/is (nil? (find-file file-id)))
      (t/is (= "running" (:status (th/db-get :job {:id id}))))
      (th/db-exec! ["UPDATE job SET lease_until = clock_timestamp() WHERE id = ?" id])
      (jobs/reconcile-expired th/*system* (cf/get :tenant))
      (th/db-exec! ["UPDATE job SET scheduled_at = clock_timestamp() WHERE id = ?" id])
      (t/is (= {:deleted false} (:result (execute id))))
      (t/is (= 1 (count (th/db-query :audit-log {:name "hard-delete-objects"}))))
      (t/is (= 1 (count (th/db-query :job-event {:job-id id :kind "end"})))))))

(t/deftest a-file-purge-removes-incoming-links-without-mutating-consumers
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (create-candidate profile 1 (ct/in-past "1h"))
        target  (create-file profile 2)
        before  (dissoc (find-file target) :features)]
    (let [job-id (schedule-file-purge file-id)
          link   {:file-id target :library-file-id file-id}]
      (th/db-insert! :file-library-rel link)
      (th/db-insert! :file-library-sync link)
      (t/is (= {:deleted true} (:result (execute job-id))))
      (t/is (nil? (th/db-get :file-library-rel link)))
      (t/is (nil? (th/db-get :file-library-sync link)))
      (t/is (= before (dissoc (find-file target) :features))))))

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
    (t/is (= {:deleted true} (:result (execute (schedule-file-purge file-id)))))
    (t/is (nil? (th/db-get :file-library-rel incoming)))
    (t/is (nil? (th/db-get :file-library-rel outgoing)))
    (t/is (nil? (th/db-get :file-library-sync incoming)))
    (t/is (nil? (th/db-get :file-library-sync outgoing)))
    (t/is (some? (th/db-get :file-library-rel surviving)))
    (t/is (some? (th/db-get :file-library-sync surviving)))))

(t/deftest a-file-purge-retries-when-the-file-is-locked
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (create-candidate profile 1 (ct/in-past "1h"))]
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
      (t/is (= {:deleted true} (:result (execute job-id)))))))

(t/deftest a-purge-job-rechecks-a-restored-file-after-admission
  (let [profile  (th/create-profile* 1)
        deadline (ct/in-past "1h")
        {:keys [file-id]} (create-candidate profile 1 deadline)]
    (let [job-id (schedule-file-purge file-id)]
      (th/db-update! :file {:deleted-at nil} {:id file-id})
      (t/is (= {:deleted false} (:result (execute job-id))))
      (t/is (some? (find-file file-id))))))

(t/deftest a-purge-job-rechecks-a-future-deadline-after-admission
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (create-candidate profile 1 (ct/in-past "1h"))]
    (let [job-id (schedule-file-purge file-id)]
      (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id file-id})
      (t/is (= {:deleted false} (:result (execute job-id))))
      (t/is (some? (find-file file-id))))))

(t/deftest a-purge-job-applies-to-a-current-due-deletion-after-readmission
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (create-candidate profile 1 (ct/in-past "1h"))]
    (let [job-id (schedule-file-purge file-id)]
      (th/db-update! :file {:deleted-at nil} {:id file-id})
      (th/db-update! :file {:deleted-at (ct/in-past "30m")} {:id file-id})
      (t/is (= {:deleted true} (:result (execute job-id))))
      (t/is (nil? (find-file file-id))))))

(t/deftest a-due-file-remains-eligible-when-its-default-project-enters-trash-after-admission
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        file-id    (:file-id (create-candidate profile 1 (ct/in-past "1h")))
        job-id     (schedule-file-purge file-id)]
    (th/db-update! :project {:deleted-at (ct/in-future "1h")} {:id project-id})
    (let [{:keys [status result]} (execute job-id)]
      (t/is (= "completed" status))
      (t/is (= {:deleted true} result)))
    (t/is (nil? (find-file file-id)))
    (t/is (some? (:deleted-at (th/db-get :project {:id project-id} {::db/remove-deleted false}))))
    (t/is (= project-id (:default-project-id (th/db-get :profile {:id (:id profile)}))))))

(t/deftest a-project-root-purges-its-linked-file
  (let [profile (th/create-profile* 1)
        project (:id (th/create-project* 2 {:profile-id (:id profile) :team-id (:default-team-id profile)}))
        file-id (create-file (assoc profile :default-project-id project) 1)
        target  (create-file profile 2)
        date    (ct/in-past "1h")]
    (th/link-file-to-library* {:file-id target :library-id file-id})
    (th/db-update! :project {:deleted-at date} {:id project})
    (t/is (true? (:is-shared (find-file file-id))))
    (t/is (some? (th/db-get :file-library-rel {:file-id target :library-file-id file-id})))
    (t/is (= {:admitted 0} (th/run-task! :purge-file-scheduler {})))
    (t/is (some? (find-file file-id)))
    (t/is (= {:admitted 1} (th/run-task! :purge-project-scheduler {})))
    (let [parent (first (th/db-query :job {:name "purge-project" :status "new"}))]
      (t/is (= "retry" (:status (execute (:id parent)))))
      (let [child (first (th/db-query :job {:name "purge-file" :status "new"}))]
        (t/is (= {:deleted true} (:result (execute (:id child)))))))
    (t/is (nil? (find-file file-id)))
    (t/is (nil? (th/db-get :file-library-sync {:file-id target :library-file-id file-id})))))

(t/deftest file-purge-does-not-remove-a-library-edge-during-a-graph-check
  (let [profile (th/create-profile* 1)
        file-id (create-file profile 1)
        target  (create-file profile 2)
        link    {:file-id target :library-file-id file-id}]
    (th/link-file-to-library* {:file-id target :library-id file-id})
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
    (let [job-id (schedule-file-purge file-id)]
      (db/tx-run! th/*system*
                  (fn [{:keys [::db/conn]}]
                    (lifecycle/lock-team-library-links conn (:default-team-id profile))
                    (let [{:keys [status retry-num error]} (execute job-id)]
                      (t/is (= "retry" status))
                      (t/is (= 1 retry-num))
                      (t/is (= "Library dependency graph is busy" (:hint error)))
                      (t/is (some? (find-file file-id)))
                      (t/is (some? (th/db-get :file-library-rel link))))))
      (th/db-update! :job {:scheduled-at (ct/in-past "1s")} {:id job-id})
      (t/is (= {:deleted true} (:result (execute job-id))))
      (t/is (nil? (find-file file-id)))
      (t/is (nil? (th/db-get :file-library-rel link))))))
