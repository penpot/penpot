;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.project-purge-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.main :as main]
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

(defn- mark
  [object id deadline]
  (th/db-update! object {:deleted-at deadline} {:id id}))

(defn- get-row
  [table id]
  (th/db-get table {:id id} {::db/remove-deleted false}))

(defn- get-new-jobs
  [job-name]
  (th/db-query :job {:name (name job-name) :status "new"}))

(defn- get-file-purge
  [id]
  (some #(when (= (:label %) (str "file:" id)) %) (get-new-jobs :purge-file)))

(defn- execute
  [job & {:keys [make-due]}]
  (when make-due
    ;; Discovery uses the fixed application clock, unlike the claim.
    (th/db-exec! ["UPDATE job SET scheduled_at = clock_timestamp() WHERE id = ?" (:id job)]))
  (th/execute-job th/*system* job))

(defn- scan-projects
  []
  (th/run-task! :purge-project-scheduler {}))

(defn- run-project
  [& {:keys [make-due]}]
  (let [[job :as pending] (get-new-jobs :purge-project)]
    (t/is (= 1 (count pending)))
    (execute job :make-due make-due)))

(t/deftest a-project-purge-is-not-opt-in
  (let [profile (th/create-profile* 1)
        project (create-project profile)]
    (with-redefs [cf/flags (disj (purge-flags) :project-purge-jobs)]
      (mark :project project (ct/in-past "1h"))
      (t/is (= {:admitted 1} (scan-projects)))
      (t/is (= 1 (count (get-new-jobs :purge-project))))
      (t/is (some #(= :purge-project-scheduler (:job %)) (main/worker-cron-entries)))
      (t/is (= {:deleted false} (th/run-legacy-purge :project project)))
      (t/is (some? (get-row :project project))))))

(t/deftest a-due-project-owns-files-without-a-mark-or-with-later-deadlines
  (let [profile    (th/create-profile* 1)
        project    (create-project profile)
        first-id   (create-file profile project 1)
        later-id   (create-file profile project 2)
        outside-id (create-file profile (:default-project-id profile) 3)
        events     (atom [])]
    (th/with-audit-config (conj (purge-flags) :nexus)
      [audit/submit (fn [_ event] (swap! events conj event))]
      (mark :file later-id (ct/in-future "1h"))
      (mark :project project (ct/in-past "1h"))
      (t/is (= {:deleted false} (th/run-legacy-purge :file first-id)))
      (t/is (= {:deleted false} (th/run-legacy-purge :file later-id)))
      (t/is (some? (get-row :file first-id)))
      (t/is (some? (get-row :file later-id)))
      (t/is (= {:admitted 1} (scan-projects)))
      (let [parent (run-project)]
        (t/is (= "retry" (:status parent)))
        (t/is (nil? (:result parent)))
        (t/is (some? (get-row :project project)))
        (t/is (= {:admitted 0} (scan-projects)))
        (let [[first-job second-job :as pending] (get-new-jobs :purge-file)]
          (t/is (= 2 (count pending)))
          (t/is (= {:deleted true} (:result (execute first-job))))
          (t/is (= 1 (count (keep #(get-row :file %) [first-id later-id]))))
          (t/is (some? (get-row :project project)))
          (t/is (= {:deleted true} (:result (execute second-job)))))
        (t/is (not-any? #(get-in % [:props :objects :project-ids])
                        (filter #(= "hard-delete-objects" (:name %)) @events)))
        (t/is (= {:deleted true} (:result (execute parent :make-due true))))
        (t/is (= {:admitted 0} (scan-projects))))
      (t/is (nil? (get-row :project project)))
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
      (mark :project project (ct/in-past "1h"))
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

(t/deftest a-project-purge-readmits-a-failed-child-without-stalling-another-project
  (let [profile (th/create-profile* 1)
        project (create-project profile)
        other   (:id (th/create-project* 3 {:profile-id (:id profile) :team-id (:default-team-id profile)}))
        child   (create-file profile project 1)
        old     (ct/in-past "1h")]
    (with-redefs [cf/flags (purge-flags)]
      (mark :project project old)
      (mark :project other old)
      (t/is (= {:admitted 2} (scan-projects)))
      (let [parent      (th/db-get :job {:name "purge-project" :label (str "project:" project)})
            fail-locked (fn [job]
                          (dotimes [n (:max-retries job)]
                            (let [attempt (execute job :make-due true)]
                              (t/is (= "retry" (:status attempt)))
                              (t/is (= (inc n) (:retry-num attempt)))))
                          (let [failed (execute job :make-due true)]
                            (t/is (= "failed" (:status failed)))
                            (t/is (= (:max-retries job) (:retry-num failed)))))]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (db/exec-one! cfg ["SELECT id FROM file WHERE id = ? FOR UPDATE" child])
                      (t/is (= "retry" (:status (execute parent))))
                      (t/is (some? (get-row :project project)))
                      (let [job (get-file-purge child)]
                        (fail-locked job)
                        (t/is (= "retry" (:status (execute parent :make-due true))))
                        (let [replacement (get-file-purge child)]
                          (t/is (not= (:id job) (:id replacement)))
                          (fail-locked replacement)))))
        (t/is (= 2 (count (th/db-query :job {:name "purge-file" :label (str "file:" child)
                                             :status "failed"}))))
        (t/is (= {:deleted true} (:result (run-project))))
        (t/is (nil? (get-row :project other)))
        (let [waiting (execute parent :make-due true)]
          (t/is (= "retry" (:status waiting)))
          (t/is (zero? (:retry-num waiting))))
        (t/is (= {:deleted true} (:result (execute (get-file-purge child)))))
        (t/is (= {:deleted true} (:result (execute parent :make-due true))))
        (t/is (nil? (get-row :project project)))))))

(t/deftest a-project-child-job-rejects-a-restored-project
  (let [profile (th/create-profile* 1)
        project (create-project profile)
        child   (create-file profile project 1)
        old     (ct/in-past "1h")]
    (with-redefs [cf/flags (purge-flags)]
      (mark :project project old)
      (scan-projects)
      (run-project)
      (let [job (get-file-purge child)]
        (mark :project project nil)
        (t/is (= {:deleted false} (:result (execute job))))
        (t/is (some? (get-row :file child)))))))

(t/deftest a-project-child-job-cannot-delete-a-file-outside-the-project
  (let [profile (th/create-profile* 1)
        project (create-project profile)
        child   (create-file profile project 1)
        target  (:default-project-id profile)]
    (with-redefs [cf/flags (purge-flags)]
      (mark :project project (ct/in-past "1h"))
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
      (mark :file consumer (ct/in-future "1h"))
      (mark :project project (ct/in-past "1h"))
      (t/is (some? (th/db-get :file-library-sync link)))
      (scan-projects)
      (run-project)
      (let [before (dissoc (get-row :file consumer) :features)]
        (t/is (= {:deleted true} (:result (execute (get-file-purge library)))))
        (t/is (= before (dissoc (get-row :file consumer) :features))))
      (t/is (nil? (th/db-get :file-library-rel link)))
      (t/is (nil? (th/db-get :file-library-sync link)))
      (t/is (some? (:deleted-at (get-row :file consumer)))))))

(t/deftest a-project-purge-schedules-all-files-despite-an-existing-backlog
  (let [profile (th/create-profile* 1)
        project (create-project profile)
        ids     (mapv #(create-file profile project %) (range 1 41))]
    (with-redefs [cf/flags (purge-flags)]
      (mark :project project (ct/in-past "1h"))
      (dotimes [_ 40]
        (jobs/submit th/*system* {::jobs/name :preview-file-purge ::jobs/queue :purge
                                  ::jobs/params {:file-id (uuid/next)}}))
      (t/is (= {:admitted 1} (scan-projects)))
      (t/is (= "retry" (:status (run-project))))
      (t/is (= (into #{} (map #(str "file:" %)) ids)
               (into #{} (map :label) (get-new-jobs :purge-file)))))))
