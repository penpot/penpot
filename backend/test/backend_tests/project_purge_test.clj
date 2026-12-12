;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.project-purge-test
  (:require
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-order :as orders]
   [app.loggers.audit :as audit]
   [app.main :as main]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- purge-flags
  []
  (conj cf/flags :file-purge-jobs :project-purge-jobs :deletion-generations :preserve-deleted-libraries))

(defn- create-project
  [profile]
  (:id (th/create-project* 2 {:profile-id (:id profile) :team-id (:default-team-id profile)})))

(defn- create-file
  [profile project-id n]
  (:id (th/create-file* n {:profile-id (:id profile) :project-id project-id :is-shared true})))

(defn- new-order
  [object id deadline]
  (db/tx-run! th/*system*
              (fn [cfg]
                (db/update! cfg object {:deleted-at deadline} {:id id})
                (orders/admit-delete cfg object id deadline))))

(defn- get-row
  [table id]
  (th/db-get table {:id id} {::db/remove-deleted false}))

(defn- get-new-jobs
  [job-name]
  (th/db-query :job {:name (name job-name) :status "new"}))

(defn- get-file-purge
  [id]
  (some #(when (.startsWith ^String (:label %) (str "file:" id ":")) %) (get-new-jobs :purge-file)))

(defn- execute
  [job]
  (#'runner/execute-job th/*system* job))

(defn- scan-projects
  []
  (th/run-task! :project-purge-scheduler {}))

(defn- run-project
  []
  (let [[job :as pending] (get-new-jobs :purge-project)]
    (t/is (= 1 (count pending)))
    (execute job)))

(t/deftest a-project-purge-is-not-opt-in
  (let [profile (th/create-profile* 1)
        project (create-project profile)]
    (with-redefs [cf/flags (disj (purge-flags) :project-purge-jobs)]
      (th/run-task! :delete-object (new-order :project project (ct/in-past "1h")))
      (t/is (= {:admitted 1} (scan-projects)))
      (t/is (= 1 (count (get-new-jobs :purge-project))))
      (t/is (some #(= :project-purge-scheduler (:job %)) (main/worker-cron-entries)))
      (t/is (= {:deleted false} (th/run-legacy-purge :project project)))
      (t/is (some? (get-row :project project))))))

(t/deftest a-due-project-owns-files-without-a-mark-or-with-later-orders
  (let [profile    (th/create-profile* 1)
        project    (create-project profile)
        first-id   (create-file profile project 1)
        later-id   (create-file profile project 2)
        outside-id (create-file profile (:default-project-id profile) 3)
        events     (atom [])
        now        (ct/now)]
    (th/with-audit-config (conj (purge-flags) :nexus)
      [audit/submit (fn [_ event] (swap! events conj event))]
      (let [later (new-order :file later-id (ct/in-future "1h"))]
        (th/run-task! :delete-object later)
        (th/run-task! :delete-object (new-order :project project (ct/in-past "1h")))
        ;; Model a mark missed by the soft cascade.
        (th/db-update! :file {:deleted-at nil} {:id first-id})
        (t/is (= (:generation later) (:generation (orders/get-deletion-order th/*system* :file later-id)))))
      (t/is (= {:deleted false} (th/run-legacy-purge :file first-id)))
      (t/is (= {:deleted false} (th/run-legacy-purge :file later-id)))
      (t/is (some? (get-row :file first-id)))
      (t/is (some? (get-row :file later-id)))
      (t/is (= {:admitted 1} (scan-projects)))
      (t/is (= "completed" (:status (run-project))))
      (t/is (some? (get-row :project project)))
      (binding [ct/*clock* (ct/fixed-clock (ct/plus now (ct/duration "2m")))]
        (t/is (= {:admitted 0} (scan-projects))))
      (let [[first-job second-job :as pending] (get-new-jobs :purge-file)]
        (t/is (= 2 (count pending)))
        (t/is (= {:deleted true} (:result (execute first-job))))
        (t/is (= 1 (count (keep #(get-row :file %) [first-id later-id]))))
        (t/is (some? (get-row :project project)))
        (t/is (= {:deleted true} (:result (execute second-job)))))
      (t/is (not-any? #(get-in % [:props :objects :project-ids])
                      (filter #(= "hard-delete-objects" (:name %)) @events)))
      (binding [ct/*clock* (ct/fixed-clock (ct/plus now (ct/duration "4m")))]
        (t/is (= {:admitted 1} (scan-projects)))
        (t/is (= "completed" (:status (run-project))))
        (t/is (= {:admitted 0} (scan-projects))))
      (t/is (nil? (get-row :project project)))
      (t/is (nil? (orders/get-deletion-order th/*system* :project project)))
      (t/is (some? (get-row :file outside-id)))
      (t/is (= [[project]] (keep #(get-in % [:props :objects :project-ids])
                                 (filter #(= "hard-delete-objects" (:name %)) @events)))))))

(t/deftest project-purge-removes-linked-bridge-without-copying
  (let [profile  (th/create-profile* 1)
        project  (create-project profile)
        library  (create-file profile project 1)
        bridge   (create-file profile project 2)
        consumer (create-file profile (:default-project-id profile) 3)
        internal {:file-id bridge :library-file-id library}
        external {:file-id consumer :library-file-id bridge}]
    (th/link-file-to-library* {:file-id bridge :library-id library})
    (th/link-file-to-library* {:file-id consumer :library-id bridge})
    (with-redefs [cf/flags (purge-flags)]
      (th/run-task! :delete-object (new-order :project project (ct/in-past "1h")))
      (t/is (true? (:is-shared (get-row :file library))))
      (t/is (some? (th/db-get :file-library-rel internal)))
      (t/is (some? (th/db-get :file-library-rel external)))
      (t/is (= {:admitted 1} (scan-projects)))
      (run-project)
      (t/is (= {:deleted true} (:result (execute (get-file-purge bridge)))))
      (t/is (= {:deleted true} (:result (execute (get-file-purge library)))))
      (t/is (nil? (get-row :file library)))
      (t/is (nil? (get-row :file bridge)))
      (t/is (nil? (th/db-get :file-library-rel external)))
      (t/is (some? (get-row :file consumer))))))

(t/deftest a-project-purge-recovers-an-aborted-locked-child-without-stalling-another-project
  (let [profile (th/create-profile* 1)
        project (create-project profile)
        other   (:id (th/create-project* 3 {:profile-id (:id profile) :team-id (:default-team-id profile)}))
        child   (create-file profile project 1)
        old     (ct/in-past "1h")]
    (with-redefs [cf/flags (purge-flags)]
      (t/is (some #(= :project-purge-scheduler (:job %)) (main/worker-cron-entries)))
      (th/run-task! :delete-object (new-order :project project old))
      (th/run-task! :delete-object (new-order :project other old))
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/exec-one! cfg ["SELECT id FROM file WHERE id = ? FOR UPDATE" child])
                    (t/is (= {:admitted 2} (scan-projects)))
                    (run! execute (get-new-jobs :purge-project))
                    (t/is (nil? (get-row :project other)))
                    (t/is (some? (get-row :project project)))
                    (let [job (get-file-purge child)]
                      (t/is (= "retry" (:status (execute job))))
                      (th/db-update! :job {:status "aborted" :modified-at old} {:id (:id job)}))))
      (binding [ct/*clock* (ct/fixed-clock (ct/in-future "2m"))]
        (t/is (= {:admitted 1} (scan-projects)))
        (run-project)
        (t/is (= {:deleted true} (:result (execute (get-file-purge child)))))
        (t/is (some? (get-row :project project))))
      (binding [ct/*clock* (ct/fixed-clock (ct/in-future "4m"))]
        (t/is (= {:admitted 1} (scan-projects)))
        (t/is (= {:deleted true} (:result (run-project)))))
      (t/is (nil? (get-row :project project))))))

(t/deftest a-project-child-job-rejects-a-new-generation
  (let [profile (th/create-profile* 1)
        project (create-project profile)
        child   (create-file profile project 1)
        old     (ct/in-past "1h")]
    (with-redefs [cf/flags (purge-flags)]
      (th/run-task! :delete-object (new-order :project project old))
      (scan-projects)
      (run-project)
      (let [job (get-file-purge child)]
        (th/run-task! :delete-object (new-order :project project old))
        (t/is (= {:deleted false} (:result (execute job))))
        (t/is (some? (get-row :file child)))))))

(t/deftest a-project-child-job-cannot-delete-a-file-outside-the-project
  (let [profile (th/create-profile* 1)
        project (create-project profile)
        child   (create-file profile project 1)
        target  (:default-project-id profile)]
    (with-redefs [cf/flags (purge-flags)]
      (th/run-task! :delete-object (new-order :project project (ct/in-past "1h")))
      (scan-projects)
      (run-project)
      (let [job (get-file-purge child)]
        (th/db-update! :file {:project-id target} {:id child})
        (t/is (= {:deleted false} (:result (execute job))))
        (t/is (= target (:project-id (get-row :file child))))))))

(t/deftest project-purge-unlinks-a-recoverable-consumer-without-copying
  (let [profile  (th/create-profile* 1)
        project  (create-project profile)
        library  (create-file profile project 1)
        consumer (create-file profile (:default-project-id profile) 2)
        link     {:file-id consumer :library-file-id library}]
    (th/link-file-to-library* {:file-id consumer :library-id library})
    (with-redefs [cf/flags (purge-flags)]
      (th/run-task! :delete-object (new-order :file consumer (ct/in-future "1h")))
      (th/run-task! :delete-object (new-order :project project (ct/in-past "1h")))
      (t/is (some? (th/db-get :file-library-sync link)))
      (scan-projects)
      (run-project)
      (let [before (dissoc (get-row :file consumer) :features)]
        (t/is (= {:deleted true} (:result (execute (get-file-purge library)))))
        (t/is (= before (dissoc (get-row :file consumer) :features))))
      (t/is (nil? (th/db-get :file-library-rel link)))
      (t/is (nil? (th/db-get :file-library-sync link)))
      (t/is (some? (:deleted-at (get-row :file consumer)))))))

(t/deftest a-project-purge-uses-available-queue-capacity
  (let [profile (th/create-profile* 1)
        project (create-project profile)
        child   (create-file profile project 1)]
    (with-redefs [cf/flags (purge-flags)]
      (th/run-task! :delete-object (new-order :project project (ct/in-past "1h")))
      (dotimes [_ 23]
        (th/db-update! :job {:queue "purge"} {:id (th/create-job* :preview-file-purge {})}))
      (t/is (= {:admitted 1} (scan-projects)))
      (t/is (= {:deleted false :waiting true} (:result (run-project))))
      (t/is (some? (get-file-purge child)))
      (t/is (some? (get-row :file child))))))
