;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.root-only-legacy-safety-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-model :as deletion-model]
   [app.features.deletion-order :as orders]
   [app.jobs :as jobs]
   [app.rpc.commands.files :as files]
   [app.tasks.objects-gc :as ogc]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- get-row [table id]
  (th/db-get table {:id id} {::db/remove-deleted false}))

(defn- purge-profile [id]
  (#'ogc/delete-profiles-chunk (assoc th/*system* ::ogc/threshold (ct/now)) [id]))

(defn- mark-team [id]
  (db/tx-run! th/*system*
              (fn [cfg]
                (db/update! cfg :team {:deleted-at (ct/in-past "1h")} {:id id})
                (deletion-model/record cfg :team id))))

(defn- submit-restore [profile file-id]
  (#'files/submit-restore-order th/*system* (:id profile) (:default-team-id profile) #{file-id}))

(defn- run-restore [id]
  (th/db-update! :job {:status "running"} {:id id})
  (let [job (get-row :job id)]
    (jobs/invoke (assoc th/*system*
                        ::jobs/name :restore-deleted-team-files
                        ::jobs/params (:params job)
                        ::jobs/context (jobs/make-context job)))))

(defn- mark-generated-file [id]
  (with-redefs [cf/flags (conj cf/flags :deletion-generations)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [at (ct/in-future "48h")]
                    (db/update! cfg :file {:deleted-at at} {:id id})
                    (orders/admit-delete cfg :file id at))))))

(defn- mark-object [object id at root-only]
  (db/tx-run! th/*system*
              (fn [cfg]
                (db/update! cfg object {:deleted-at at} {:id id})
                (when root-only
                  (deletion-model/record cfg object id)))))

(defn- get-marker-id [object id]
  (:marker-id (th/db-get :root-only-deletion-marker {:object-type (name object) :object-id id})))

(defn- check-stale-root-only-restore [object initially-root-only]
  (let [profile    (th/create-profile* 1)
        project-id (:id (th/create-project* 1 {:profile-id (:id profile)
                                               :team-id (:default-team-id profile)}))
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))
        target-id  (if (= object :file) file-id project-id)]
    (mark-object object target-id (ct/in-future "48h") initially-root-only)
    (let [at        (:deleted-at (get-row object target-id))
          marker-id (get-marker-id object target-id)
          stale-job (submit-restore profile file-id)
          fresh-job (submit-restore profile file-id)]
      (with-redefs [cf/flags #{}]
        (t/is (= #{file-id} (run-restore fresh-job))))
      (t/is (nil? (:deleted-at (get-row object target-id))))
      (t/is (nil? (get-marker-id object target-id)))
      (mark-object object target-id at true)
      (let [new-marker (get-marker-id object target-id)
            error      (with-redefs [cf/flags #{}]
                         (try (run-restore stale-job)
                              (catch Throwable cause cause)))]
        (t/is (some? new-marker))
        (t/is (not= marker-id new-marker))
        (t/is (th/ex-of-code? error :restore-scope-changed))
        (t/is (= at (:deleted-at (get-row object target-id))))
        (t/is (= new-marker (get-marker-id object target-id)))))))

(defn- check-current-root-only-restore [object]
  (let [profile    (th/create-profile* 1)
        project-id (:id (th/create-project* 1 {:profile-id (:id profile)
                                               :team-id (:default-team-id profile)}))
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))
        target-id  (if (= object :file) file-id project-id)]
    (mark-object object target-id (ct/in-future "48h") true)
    (let [marker-id (get-marker-id object target-id)
          job-id    (submit-restore profile file-id)]
      (t/is (some? marker-id))
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/exec-one! cfg [(str "SELECT id FROM " (name object) " WHERE id = ? FOR UPDATE") target-id])
                    (deletion-model/record cfg object target-id)))
      (t/is (= marker-id (get-marker-id object target-id)))
      (with-redefs [cf/flags #{}]
        (t/is (= #{file-id} (run-restore job-id))))
      (t/is (nil? (:deleted-at (get-row object target-id))))
      (t/is (nil? (get-marker-id object target-id))))))

(t/deftest queued-legacy-file-restore-cannot-undo-root-only-redeletion
  (check-stale-root-only-restore :file false))

(t/deftest queued-root-only-file-restore-cannot-undo-root-only-redeletion
  (check-stale-root-only-restore :file true))

(t/deftest queued-legacy-project-restore-cannot-undo-root-only-redeletion
  (check-stale-root-only-restore :project false))

(t/deftest queued-root-only-project-restore-cannot-undo-root-only-redeletion
  (check-stale-root-only-restore :project true))

(t/deftest queued-current-root-only-file-restore-succeeds
  (check-current-root-only-restore :file))

(t/deftest queued-current-root-only-project-restore-succeeds
  (check-current-root-only-restore :project))

(t/deftest queued-current-legacy-file-restore-succeeds
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (mark-object :file file-id (ct/in-future "48h") false)
    (let [job-id (submit-restore profile file-id)]
      (with-redefs [cf/flags #{}]
        (t/is (= #{file-id} (run-restore job-id))))
      (t/is (nil? (:deleted-at (get-row :file file-id)))))))

(t/deftest restore-payload-requires-marker-identities
  (let [job-def (jobs/get-job-def (jobs/get-defs th/*system*) :restore-deleted-team-files)
        entry   {:id (uuid/next) :project-id (uuid/next)
                 :file-marker-id nil :project-marker-id nil}
        params  {:profile-id (uuid/next) :team-id (uuid/next) :selection [entry]}
        valid?  (::jobs/validator job-def)]
    (t/is (valid? params))
    (t/is (false? (valid? (assoc params :selection [(dissoc entry :file-marker-id)]))))
    (t/is (false? (valid? (assoc params :selection [(assoc entry :project-marker-id "invalid")]))))))

(t/deftest submitted-restore-persists-nil-and-present-marker-identities
  (let [profile    (th/create-profile* 1)
        project-id (:id (th/create-project* 1 {:profile-id (:id profile)
                                               :team-id (:default-team-id profile)}))
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))
        job-def    (jobs/get-job-def (jobs/get-defs th/*system*) :restore-deleted-team-files)
        get-entry  (fn [job-id]
                     (->> (:params (get-row :job job-id))
                          (jobs/decode-params job-def)
                          (jobs/validate-params job-def)
                          :selection
                          first))]
    (mark-object :file file-id (ct/in-future "48h") false)
    (let [entry (get-entry (submit-restore profile file-id))]
      (t/is (contains? entry :file-marker-id))
      (t/is (contains? entry :project-marker-id))
      (t/is (nil? (:file-marker-id entry)))
      (t/is (nil? (:project-marker-id entry))))
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/exec-one! cfg ["SELECT id FROM file WHERE id = ? FOR UPDATE" file-id])
                  (deletion-model/record cfg :file file-id)))
    (let [entry (get-entry (submit-restore profile file-id))]
      (t/is (= (get-marker-id :file file-id) (:file-marker-id entry)))
      (t/is (contains? entry :project-marker-id))
      (t/is (nil? (:project-marker-id entry))))))

(t/deftest legacy-profile-cannot-orphan-a-shared-root-only-team
  (let [owner   (th/create-profile* 1)
        member  (th/create-profile* 2)
        team-id (:id (th/create-team* 1 {:profile-id (:id owner)}))]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id member) :can-edit true})
    (mark-team team-id)
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id (:id owner)})
    (with-redefs [cf/flags #{}]
      (t/is (zero? (purge-profile (:id owner)))))
    (t/is (some? (get-row :profile (:id owner))))
    (t/is (true? (:is-owner (th/db-get :team-profile-rel {:team-id team-id :profile-id (:id owner)}))))
    (t/is (some? (th/db-get :team-profile-rel {:team-id team-id :profile-id (:id member)})))
    (t/is (deletion-model/registered? th/*system* :team team-id))
    (t/is (empty? (th/db-query :profile-purge-target {:profile-id (:id owner)})))))

(t/deftest legacy-profile-leaves-sole-root-only-team-out-of-handoff
  (let [owner   (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id owner)}))
        project (:id (th/create-project* 1 {:profile-id (:id owner) :team-id team-id}))]
    (mark-team team-id)
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id (:id owner)})
    (with-redefs [cf/flags #{}]
      (t/is (= 1 (purge-profile (:id owner)))))
    (t/is (nil? (get-row :profile (:id owner))))
    (t/is (some? (get-row :team team-id)))
    (t/is (deletion-model/registered? th/*system* :team team-id))
    (t/is (nil? (orders/get-deletion-order th/*system* :team team-id)))
    (t/is (nil? (th/db-get :profile-purge-target {:profile-id (:id owner) :team-id team-id})))
    (t/is (nil? (:deleted-at (get-row :project project))))))

(t/deftest queued-restore-executes-with-generations-disabled
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (mark-generated-file file-id)
    (let [job-id (submit-restore profile file-id)]
      (with-redefs [cf/flags #{}]
        (t/is (= #{file-id} (run-restore job-id))))
      (t/is (nil? (:deleted-at (get-row :file file-id))))
      (t/is (= "completed" (:status (jobs/get-job th/*system* job-id)))))))

(t/deftest queued-restore-rejects-a-new-generation-with-generations-disabled
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (mark-generated-file file-id)
    (let [job-id  (submit-restore profile file-id)
          current (mark-generated-file file-id)
          error   (with-redefs [cf/flags #{}]
                    (try (run-restore job-id)
                         (catch Throwable cause cause)))]
      (t/is (th/ex-of-code? error :restore-scope-changed))
      (t/is (some? (:deleted-at (get-row :file file-id))))
      (t/is (= (:generation current) (:generation (orders/get-deletion-order th/*system* :file file-id)))))))

(t/deftest queued-propagation-executes-and-skips-superseded-orders-with-generations-disabled
  (let [profile    (th/create-profile* 1)
        project-id (:id (th/create-project* 1 {:profile-id (:id profile)
                                               :team-id (:default-team-id profile)}))
        opts       {:profile-id (:id profile) :project-id project-id}
        selected   (:id (th/create-file* 1 opts))
        pending    (:id (th/create-file* 2 opts))
        stale      (:id (th/create-file* 3 opts))]
    (th/db-update! :project {:deleted-at (ct/in-future "48h")} {:id project-id})
    (let [job-id (submit-restore profile selected)]
      (with-redefs [cf/flags #{}]
        (t/is (= #{selected} (run-restore job-id))))
      (let [job     (first (th/db-query :job {:name "propagate-restore-file-deletions" :status "new"}))
            old     (orders/get-deletion-order th/*system* :file pending)
            current (mark-generated-file stale)]
        (t/is (some? job))
        (t/is (= job-id (:generation old)))
        (t/is (nil? (:propagated-at old)))
        (with-redefs [cf/flags #{}]
          (th/run-task! :propagate-restore-file-deletions (:params job)))
        (t/is (some? (:propagated-at (orders/get-deletion-order th/*system* :file pending))))
        (t/is (= (:generation current) (:generation (orders/get-deletion-order th/*system* :file stale))))
        (t/is (nil? (:propagated-at (orders/get-deletion-order th/*system* :file stale))))
        (t/is (some? (:deleted-at (get-row :file pending))))
        (t/is (some? (:deleted-at (get-row :file stale))))))))
