;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.purge-file-reason-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-model :as model]
   [app.features.file-changes :as fchanges]
   [app.features.library-purge :as libraries]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.storage :as sto]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.test :as t])
  (:import
   java.sql.SQLException
   java.sql.SQLTransientException))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private real-audit-submit audit/submit)

(defn- make-file
  []
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    {:profile-id (:id profile) :file-id (:id file) :project-id (:default-project-id profile)
     :team-id (:default-team-id profile)}))

(defn- reason-params
  [id]
  {:file-id id :reason {:version 1 :root {:type :file :id id}}})

(defn- make-branch
  []
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 1 {:profile-id (:id profile)})
        project (th/create-project* 1 {:profile-id (:id profile) :team-id (:id team)})
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})]
    {:profile-id (:id profile) :team-id (:id team)
     :project-id (:id project) :file-id (:id file)}))

(defn- ancestor-params
  [{:keys [file-id project-id team-id profile-id]} root]
  (cond-> {:file-id file-id :project-id project-id
           :reason {:version 1 :root {:type root :id (case root
                                                       :project project-id
                                                       :team team-id
                                                       :profile profile-id)}}}
    (#{:team :profile} root) (assoc :team-id team-id)))

(defn- mark-root
  [object id]
  (db/tx-run! th/*system*
              (fn [cfg]
                (db/update! cfg object {:deleted-at (ct/in-past "1h")} {:id id})
                (model/record cfg object id))))

(defn- mark-file
  [id]
  (db/tx-run! th/*system*
              (fn [cfg]
                (db/update! cfg :file {:deleted-at (ct/in-past "1h")} {:id id})
                (model/record cfg :file id))))

(defn- submit
  ([params] (submit :purge-file params))
  ([job params]
   (jobs/submit th/*system* {::jobs/name job ::jobs/queue :purge ::jobs/params params})))

(defn- execute
  [id]
  (#'runner/execute-job th/*system* (th/db-get :job {:id id})))

(defn- find-file
  [id]
  (th/db-get :file {:id id} {::db/remove-deleted false}))

(defn- flags
  []
  (-> cf/flags
      (conj :file-purge-jobs :project-purge-jobs :team-purge-jobs
            :profile-purge-jobs :deletion-generations :preserve-deleted-libraries)
      (disj :root-only-deletion)))

(t/deftest direct-root-deletes-and-completes-once
  (let [{:keys [file-id]} (make-file)
        storage           (::sto/storage th/*system*)
        media             (:id (sto/put-object! storage {::sto/content (sto/content "reason purge")
                                                         :content-type "text/plain"
                                                         :bucket "file-media-object"}))]
    (th/create-file-media-object* {:file-id file-id :media-id media})
    (mark-file file-id)
    (th/with-audit-config (conj (flags) :nexus)
      [audit/submit real-audit-submit]
      (let [job (submit (reason-params file-id))
            duplicate (submit (reason-params file-id))]
        (t/is (= {:deleted true} (:result (execute job))))
        (t/is (= "completed" (:status (jobs/get-job th/*system* job))))
        (t/is (= {:deleted false} (:result (execute duplicate))))
        (t/is (nil? (find-file file-id)))
        (t/is (not (model/registered? th/*system* :file file-id)))
        (t/is (some? (:touched-at (th/db-get :storage-object {:id media}))))
        (let [rows (th/db-exec! ["SELECT props FROM audit_log WHERE name = 'hard-delete-objects'"])]
          (t/is (= 1 (count rows)))
          (t/is (= (:reason (reason-params file-id))
                   (:reason (db/decode-transit-pgobject (:props (first rows)))))))))))

(t/deftest unregistered-and-future-marks-are-not-authorized
  (let [{:keys [file-id]} (make-file)]
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false} (:result (execute (submit (reason-params file-id))))))
      (model/record th/*system* :file file-id)
      (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id file-id})
      (t/is (= {:deleted false} (:result (execute (submit (reason-params file-id))))))
      (t/is (some? (find-file file-id))))))

(t/deftest restored-and-redeleted-roots-use-current-marker
  (let [{:keys [file-id]} (make-file)]
    (mark-file file-id)
    (with-redefs [cf/flags (flags)]
      (let [old-job (submit (reason-params file-id))]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (db/update! cfg :file {:deleted-at nil} {:id file-id})
                      (model/forget cfg :file file-id)))
        (t/is (= {:deleted false} (:result (execute old-job))))
        (mark-file file-id)
        (t/is (= {:deleted true} (:result (execute (submit (reason-params file-id))))))))))

(t/deftest moved-file-is-not-authorized-by-its-former-project
  (let [{:keys [file-id project-id] :as path} (make-branch)
        other (th/create-profile* 2)
        input (ancestor-params path :project)]
    (mark-root :project project-id)
    (with-redefs [cf/flags (flags)]
      (th/db-update! :file {:project-id (:default-project-id other)} {:id file-id})
      (t/is (= {:deleted false} (:result (execute (submit input)))))
      (t/is (some? (find-file file-id))))))

(t/deftest project-reason-deletes-live-file-and-audits-root
  (let [{:keys [file-id project-id] :as path} (make-branch)
        input (ancestor-params path :project)]
    (mark-root :project project-id)
    (th/with-audit-config (conj (flags) :nexus)
      [audit/submit real-audit-submit]
      (let [job (submit input)
            duplicate (submit input)]
        (t/is (= {:deleted true} (:result (execute job))))
        (t/is (= {:deleted false} (:result (execute duplicate)))))
      (t/is (nil? (find-file file-id)))
      (t/is (model/registered? th/*system* :project project-id))
      (let [rows (th/db-exec! ["SELECT props FROM audit_log WHERE name = 'hard-delete-objects'"])]
        (t/is (= 1 (count rows)))
        (t/is (= (:reason input) (:reason (db/decode-transit-pgobject (:props (first rows))))))))))

(t/deftest team-reason-deletes-independently-marked-file
  (let [{:keys [file-id team-id] :as path} (make-branch)
        input (ancestor-params path :team)]
    (mark-root :team team-id)
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/update! cfg :file {:deleted-at (ct/in-future "24h")} {:id file-id})
                  (model/record cfg :file file-id)))
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted true} (:result (execute (submit input)))))
      (t/is (nil? (find-file file-id)))
      (t/is (not (model/registered? th/*system* :file file-id)))
      (t/is (model/registered? th/*system* :team team-id)))))

(t/deftest project-reason-rechecks-root-and-marker
  (let [{:keys [file-id project-id] :as path} (make-branch)
        input (ancestor-params path :project)]
    (mark-root :project project-id)
    (with-redefs [cf/flags (flags)]
      (model/forget th/*system* :project project-id)
      (t/is (= {:deleted false} (:result (execute (submit input)))))
      (model/record th/*system* :project project-id)
      (th/db-update! :project {:deleted-at nil} {:id project-id})
      (t/is (= {:deleted false} (:result (execute (submit input)))))
      (th/db-update! :project {:deleted-at (ct/in-future "1h")} {:id project-id})
      (t/is (= {:deleted false} (:result (execute (submit input)))))
      (t/is (some? (find-file file-id))))))

(t/deftest team-reason-rechecks-root-and-marker
  (let [{:keys [file-id team-id] :as path} (make-branch)
        input (ancestor-params path :team)]
    (mark-root :team team-id)
    (with-redefs [cf/flags (flags)]
      (model/forget th/*system* :team team-id)
      (t/is (= {:deleted false} (:result (execute (submit input)))))
      (model/record th/*system* :team team-id)
      (th/db-update! :team {:deleted-at nil} {:id team-id})
      (t/is (= {:deleted false} (:result (execute (submit input)))))
      (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id team-id})
      (t/is (= {:deleted false} (:result (execute (submit input)))))
      (t/is (some? (find-file file-id))))))

(t/deftest moved-project-is-not-authorized-by-its-former-team
  (let [{:keys [file-id project-id team-id] :as path} (make-branch)
        other (th/create-profile* 2)
        input (ancestor-params path :team)]
    (mark-root :team team-id)
    (th/db-update! :project {:team-id (:default-team-id other)} {:id project-id})
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false} (:result (execute (submit input)))))
      (t/is (some? (find-file file-id))))))

(t/deftest profile-reason-deletes-file-and-keeps-defaults
  (let [{:keys [file-id profile-id team-id project-id] :as path} (make-file)
        input (ancestor-params path :profile)]
    (mark-root :profile profile-id)
    (th/with-audit-config (conj (flags) :nexus)
      [audit/submit real-audit-submit]
      (let [job (submit input)]
        (t/is (= {:deleted true} (:result (execute job))))
        (t/is (= "completed" (:status (jobs/get-job th/*system* job)))))
      (t/is (nil? (find-file file-id)))
      (t/is (model/registered? th/*system* :profile profile-id))
      (let [profile (th/db-get :profile {:id profile-id} {::db/remove-deleted false})
            rows    (th/db-exec! ["SELECT props FROM audit_log WHERE name = 'hard-delete-objects'"])]
        (t/is (= team-id (:default-team-id profile)))
        (t/is (= project-id (:default-project-id profile)))
        (t/is (= 1 (count rows)))
        (t/is (= (:reason input) (:reason (db/decode-transit-pgobject (:props (first rows))))))))))

(t/deftest profile-reason-blocks-shared-default-project
  (let [{:keys [file-id profile-id project-id] :as path} (make-file)
        other (th/create-profile* 2)]
    (mark-root :profile profile-id)
    (th/db-insert! :project-profile-rel {:project-id project-id :profile-id (:id other)})
    (with-redefs [cf/flags (flags)]
      (let [{:keys [status error]} (execute (submit (ancestor-params path :profile)))]
        (t/is (= "retry" status))
        (t/is (th/ex-of-code? error :file-purge-blocked))
        (t/is (some? (find-file file-id)))))))

(t/deftest profile-reason-blocks-unowned-default-project
  (let [{:keys [file-id profile-id project-id] :as path} (make-file)]
    (mark-root :profile profile-id)
    (th/db-update! :project-profile-rel {:is-owner false}
                   {:project-id project-id :profile-id profile-id})
    (with-redefs [cf/flags (flags)]
      (let [{:keys [status error]} (execute (submit (ancestor-params path :profile)))]
        (t/is (= "retry" status))
        (t/is (th/ex-of-code? error :file-purge-blocked))
        (t/is (some? (find-file file-id)))))))

(t/deftest profile-reason-blocks-missing-default-project-owner
  (let [{:keys [file-id profile-id project-id] :as path} (make-file)]
    (mark-root :profile profile-id)
    (th/db-delete! :project-profile-rel {:project-id project-id :profile-id profile-id})
    (with-redefs [cf/flags (flags)]
      (let [{:keys [status error]} (execute (submit (ancestor-params path :profile)))]
        (t/is (= "retry" status))
        (t/is (th/ex-of-code? error :file-purge-blocked))
        (t/is (some? (find-file file-id)))))))

(t/deftest profile-reason-blocks-default-project-with-mismatched-default-team
  (let [{:keys [file-id profile-id] :as path} (make-file)
        other (th/create-profile* 2)]
    (mark-root :profile profile-id)
    (th/db-update! :profile {:default-team-id (:default-team-id other)} {:id profile-id})
    (with-redefs [cf/flags (flags)]
      (let [{:keys [status error]} (execute (submit (ancestor-params path :profile)))]
        (t/is (= "retry" status))
        (t/is (th/ex-of-code? error :file-purge-blocked))
        (t/is (some? (find-file file-id)))))))

(t/deftest profile-reason-retries-on-locked-default-project-membership
  (let [{:keys [file-id profile-id project-id] :as path} (make-file)]
    (mark-root :profile profile-id)
    (with-redefs [cf/flags (flags)]
      (let [job (submit (ancestor-params path :profile))]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (db/update! cfg :project-profile-rel {:is-owner false}
                                  {:project-id project-id :profile-id profile-id})
                      (let [{:keys [status error]} (execute job)]
                        (t/is (= "retry" status))
                        (t/is (instance? SQLTransientException error)))))
        (t/is (some? (find-file file-id)))))))

(t/deftest profile-reason-locks-default-project-against-new-members
  (let [{:keys [file-id profile-id project-id] :as path} (make-file)
        other   (th/create-profile* 2)
        outcome (atom nil)]
    (mark-root :profile profile-id)
    (th/with-audit-config (conj (flags) :nexus)
      [audit/submit (fn [_ _]
                      (reset! outcome
                              (try
                                (db/tx-run! th/*system*
                                            (fn [cfg]
                                              (db/exec-one! cfg ["SET LOCAL lock_timeout = '50ms'"])
                                              (db/insert! cfg :project-profile-rel
                                                          {:project-id project-id :profile-id (:id other)})))
                                nil
                                (catch SQLException e (.getSQLState e)))))]
      (t/is (= {:deleted true} (:result (execute (submit (ancestor-params path :profile))))))
      (t/is (= "55P03" @outcome))
      (t/is (nil? (find-file file-id))))))

(t/deftest profile-reason-deletes-independent-file-mark
  (let [{:keys [file-id profile-id] :as path} (make-branch)]
    (mark-root :profile profile-id)
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/update! cfg :file {:deleted-at (ct/in-future "24h")} {:id file-id})
                  (model/record cfg :file file-id)))
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted true} (:result (execute (submit (ancestor-params path :profile))))))
      (t/is (nil? (find-file file-id)))
      (t/is (not (model/registered? th/*system* :file file-id)))
      (t/is (model/registered? th/*system* :profile profile-id)))))

(t/deftest profile-reason-rechecks-root-and-membership
  (let [{:keys [file-id profile-id team-id] :as path} (make-branch)
        other (th/create-profile* 2)
        input (ancestor-params path :profile)]
    (mark-root :profile profile-id)
    (with-redefs [cf/flags (flags)]
      (model/forget th/*system* :profile profile-id)
      (t/is (= {:deleted false} (:result (execute (submit input)))))
      (model/record th/*system* :profile profile-id)
      (th/db-update! :profile {:deleted-at nil} {:id profile-id})
      (t/is (= {:deleted false} (:result (execute (submit input)))))
      (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id profile-id})
      (t/is (= {:deleted false} (:result (execute (submit input)))))
      (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id profile-id})
      (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id other)})
      (t/is (= {:deleted false} (:result (execute (submit input)))))
      (th/db-delete! :team-profile-rel {:team-id team-id :profile-id (:id other)})
      (th/db-update! :team-profile-rel {:is-owner false} {:team-id team-id :profile-id profile-id})
      (t/is (= {:deleted false} (:result (execute (submit input)))))
      (t/is (some? (find-file file-id))))))

(t/deftest profile-reason-rejects-moved-file
  (let [{:keys [file-id profile-id] :as path} (make-branch)
        other (th/create-profile* 2)
        input (ancestor-params path :profile)]
    (mark-root :profile profile-id)
    (th/db-update! :file {:project-id (:default-project-id other)} {:id file-id})
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false} (:result (execute (submit input)))))
      (t/is (some? (find-file file-id))))))

(t/deftest profile-reason-rejects-missing-root
  (let [{:keys [file-id] :as path} (make-branch)
        input (assoc-in (ancestor-params path :profile) [:reason :root :id] (uuid/next))]
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false} (:result (execute (submit input)))))
      (t/is (some? (find-file file-id))))))

(t/deftest profile-reason-locked-profile-restore-is-retryable
  (let [{:keys [file-id profile-id] :as path} (make-branch)]
    (mark-root :profile profile-id)
    (with-redefs [cf/flags (flags)]
      (let [job (submit (ancestor-params path :profile))]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (db/update! cfg :profile {:deleted-at nil} {:id profile-id})
                      (model/forget cfg :profile profile-id)
                      (let [{:keys [status error]} (execute job)]
                        (t/is (= "retry" status))
                        (t/is (instance? SQLTransientException error)))))
        (t/is (some? (find-file file-id)))
        (t/is (= {:deleted false} (:result (execute (submit (ancestor-params path :profile))))))))))

(t/deftest profile-reason-locked-membership-is-retryable
  (let [{:keys [file-id profile-id team-id] :as path} (make-branch)]
    (mark-root :profile profile-id)
    (with-redefs [cf/flags (flags)]
      (let [job (submit (ancestor-params path :profile))]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (db/update! cfg :team-profile-rel {:is-owner false}
                                  {:team-id team-id :profile-id profile-id})
                      (let [{:keys [status error]} (execute job)]
                        (t/is (= "retry" status))
                        (t/is (instance? SQLTransientException error)))))
        (t/is (some? (find-file file-id)))
        (t/is (= {:deleted false} (:result (execute (submit (ancestor-params path :profile))))))))))

(t/deftest profile-reason-allows-own-marked-default-ancestors
  (let [{:keys [file-id profile-id team-id project-id] :as path} (make-file)]
    (mark-root :profile profile-id)
    (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id team-id})
    (th/db-update! :project {:deleted-at (ct/in-future "1h")} {:id project-id})
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted true} (:result (execute (submit (ancestor-params path :profile))))))
      (t/is (nil? (find-file file-id))))))

(t/deftest profile-reason-blocks-another-profiles-default
  (let [{:keys [file-id profile-id team-id project-id] :as path} (make-file)
        other (th/create-profile* 2)
        input (ancestor-params path :profile)]
    (mark-root :profile profile-id)
    (th/db-update! :profile {:default-project-id project-id} {:id (:id other)})
    (with-redefs [cf/flags (flags)]
      (let [{:keys [status error]} (execute (submit input))]
        (t/is (= "retry" status))
        (t/is (th/ex-of-code? error :file-purge-blocked))
        (t/is (some? (find-file file-id)))
        (t/is (= project-id (:default-project-id (th/db-get :profile {:id (:id other)})))))
      (th/db-update! :profile {:default-project-id (:default-project-id other)
                               :default-team-id team-id} {:id (:id other)})
      (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id team-id})
      (th/db-update! :project {:deleted-at (ct/in-future "1h")} {:id project-id})
      (let [{:keys [status error]} (execute (submit input))]
        (t/is (= "retry" status))
        (t/is (th/ex-of-code? error :file-purge-blocked))
        (t/is (some? (find-file file-id)))
        (t/is (= team-id (:default-team-id (th/db-get :profile {:id (:id other)}))))))))

(t/deftest profile-reason-does-not-require-profile-flag-at-execution
  (let [{:keys [file-id profile-id] :as path} (make-branch)]
    (mark-root :profile profile-id)
    (let [job (with-redefs [cf/flags (flags)]
                (submit (ancestor-params path :profile)))]
      (with-redefs [cf/flags (disj (flags) :profile-purge-jobs)]
        (let [{:keys [status result]} (execute job)]
          (t/is (= "completed" status))
          (t/is (= {:deleted true} result))
          (t/is (nil? (find-file file-id))))))))

(t/deftest profile-reason-blocks-another-default-project-in-the-team
  (let [{:keys [file-id profile-id team-id] :as path} (make-branch)
        sibling (th/create-project* 2 {:profile-id profile-id :team-id team-id})
        other   (th/create-profile* 2)]
    (mark-root :profile profile-id)
    (th/db-update! :profile {:default-project-id (:id sibling)} {:id (:id other)})
    (with-redefs [cf/flags (flags)]
      (let [{:keys [status error]} (execute (submit (ancestor-params path :profile)))]
        (t/is (= "retry" status))
        (t/is (th/ex-of-code? error :file-purge-blocked))
        (t/is (some? (find-file file-id)))))))

(t/deftest profile-reason-holds-path-locks-against-new-defaults
  (let [{:keys [profile-id team-id project-id] :as path} (make-branch)
        sibling (th/create-project* 2 {:profile-id profile-id :team-id team-id})
        other (th/create-profile* 2)
        outcomes (atom [])]
    (mark-root :profile profile-id)
    (th/with-audit-config (conj (flags) :nexus)
      [audit/submit (fn [_ _]
                      (doseq [update [{:default-team-id team-id}
                                      {:default-project-id project-id}
                                      {:default-project-id (:id sibling)}]]
                        (swap! outcomes conj
                               (try
                                 (db/tx-run! th/*system*
                                             (fn [cfg]
                                               (db/exec-one! cfg ["SET LOCAL lock_timeout = '50ms'"])
                                               (db/update! cfg :profile update {:id (:id other)})))
                                 nil
                                 (catch SQLException e (.getSQLState e))))))]
      (t/is (= {:deleted true} (:result (execute (submit (ancestor-params path :profile))))))
      (t/is (= ["55P03" "55P03" "55P03"] @outcomes)))))

(t/deftest profile-default-branch-purges-through-real-child-jobs
  (let [{:keys [file-id profile-id team-id project-id]} (make-file)
        reason {:version 1 :root {:type :profile :id profile-id}}
        profile-params {:profile-id profile-id :reason reason}
        team-params {:team-id team-id :reason reason}
        project-params {:team-id team-id :project-id project-id :reason reason}
        enabled (conj (flags) :project-purge-jobs :team-purge-jobs :profile-purge-jobs)]
    (mark-root :profile profile-id)
    (mark-root :team team-id)
    (mark-root :project project-id)
    (with-redefs [cf/flags enabled]
      (t/is (= {:deleted false :waiting true} (:result (execute (submit :purge-profile profile-params)))))
      (let [team-job (:id (first (th/db-query :job {:name "purge-team" :status "new"})))]
        (t/is (some? team-job))
        (t/is (= {:deleted false :waiting true} (:result (execute team-job)))))
      (let [project-job (:id (first (th/db-query :job {:name "purge-project" :status "new"})))]
        (t/is (some? project-job))
        (t/is (= {:deleted false :waiting true} (:result (execute project-job)))))
      (let [file-job (:id (first (th/db-query :job {:name "purge-file" :status "new"})))]
        (t/is (some? file-job))
        (t/is (= {:deleted true} (:result (execute file-job)))))
      (t/is (nil? (find-file file-id)))
      (t/is (= {:deleted true} (:result (execute (submit :purge-project project-params)))))
      (t/is (= {:deleted true} (:result (execute (submit :purge-team team-params)))))
      (t/is (= {:deleted true} (:result (execute (submit :purge-profile profile-params)))))
      (t/is (nil? (th/db-get :profile {:id profile-id} {::db/remove-deleted false}))))))

(t/deftest profile-reason-audit-failure-rolls-back-delete
  (let [{:keys [file-id profile-id] :as path} (make-branch)
        storage (::sto/storage th/*system*)
        media   (:id (sto/put-object! storage {::sto/content (sto/content "profile audit")
                                               :content-type "text/plain"
                                               :bucket "file-media-object"}))]
    (th/create-file-media-object* {:file-id file-id :media-id media})
    (mark-root :profile profile-id)
    (th/with-audit-config (conj (flags) :nexus)
      [audit/submit (fn [cfg event]
                      (real-audit-submit cfg event)
                      (throw (ex-info "audit unavailable" {})))]
      (let [job (submit (ancestor-params path :profile))]
        (t/is (= "retry" (:status (execute job))))
        (t/is (= "running" (:status (jobs/get-job th/*system* job))))
        (t/is (some? (find-file file-id)))
        (t/is (some? (th/db-get :file-media-object {:file-id file-id})))
        (t/is (model/registered? th/*system* :profile profile-id))
        (t/is (nil? (:touched-at (th/db-get :storage-object {:id media}))))
        (t/is (empty? (th/db-exec! ["SELECT id FROM audit_log WHERE name = 'hard-delete-objects'"])))))))

(t/deftest profile-reason-lease-abort-rolls-back-delete
  (let [{:keys [file-id profile-id] :as path} (make-branch)
        job (atom nil)]
    (mark-root :profile profile-id)
    (th/with-audit-config (conj (flags) :nexus)
      [audit/submit (fn [cfg event]
                      (real-audit-submit cfg event)
                      (th/db-update! :job {:status "aborted"} {:id @job}))]
      (reset! job (submit (ancestor-params path :profile)))
      (t/is (= "interrupted" (:status (execute @job)))))
    (t/is (some? (find-file file-id)))
    (t/is (model/registered? th/*system* :profile profile-id))
    (t/is (empty? (th/db-exec! ["SELECT id FROM audit_log WHERE name = 'hard-delete-objects'"])))))

(t/deftest missing-root-path-does-not-authorize-file
  (let [{:keys [file-id] :as path} (make-branch)
        input (assoc-in (ancestor-params path :project) [:reason :root :id] (uuid/next))
        input (assoc input :project-id (get-in input [:reason :root :id]))]
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false} (:result (execute (submit input)))))
      (t/is (some? (find-file file-id))))))

(t/deftest ancestor-root-defaults-block-purge
  (let [{:keys [file-id project-id team-id] :as path} (make-file)]
    (mark-root :project project-id)
    (mark-root :team team-id)
    (with-redefs [cf/flags (flags)]
      (let [project-result (execute (submit (ancestor-params path :project)))
            team-result    (execute (submit (ancestor-params path :team)))]
        (t/is (= "retry" (:status project-result)))
        (t/is (th/ex-of-code? (:error project-result) :file-purge-blocked))
        (t/is (= "retry" (:status team-result)))
        (t/is (th/ex-of-code? (:error team-result) :file-purge-blocked))
        (t/is (some? (find-file file-id)))))))

(t/deftest team-root-locked-during-restore-is-retryable
  (let [{:keys [file-id team-id] :as path} (make-branch)]
    (mark-root :team team-id)
    (with-redefs [cf/flags (flags)]
      (let [job (submit (ancestor-params path :team))]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (db/update! cfg :team {:deleted-at nil} {:id team-id})
                      (model/forget cfg :team team-id)
                      (let [{:keys [status error]} (execute job)]
                        (t/is (= "retry" status))
                        (t/is (instance? SQLTransientException error)))))
        (t/is (some? (find-file file-id)))
        (t/is (= {:deleted false} (:result (execute (submit (ancestor-params path :team))))))))))

(t/deftest team-reason-cannot-pass-locked-graph
  (let [{:keys [file-id team-id] :as path} (make-branch)]
    (mark-root :team team-id)
    (with-redefs [cf/flags (flags)]
      (let [job (submit (ancestor-params path :team))]
        (db/tx-run! th/*system*
                    (fn [{:keys [::db/conn]}]
                      (libraries/lock-team-graph conn team-id)
                      (let [{:keys [status error]} (execute job)]
                        (t/is (= "retry" status))
                        (t/is (instance? SQLTransientException error)))))
        (t/is (some? (find-file file-id)))))))

(t/deftest project-root-locked-during-file-move-is-retryable
  (let [{:keys [file-id project-id] :as path} (make-branch)
        other (th/create-profile* 2)]
    (mark-root :project project-id)
    (with-redefs [cf/flags (flags)]
      (let [job (submit (ancestor-params path :project))]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (db/update! cfg :file {:project-id (:default-project-id other)} {:id file-id})
                      (let [{:keys [status error]} (execute job)]
                        (t/is (= "retry" status))
                        (t/is (instance? SQLTransientException error)))))
        (t/is (= {:deleted false} (:result (execute (submit (ancestor-params path :project))))))
        (t/is (some? (find-file file-id)))))))

(t/deftest project-reason-audit-failure-rolls-back-child-delete
  (let [{:keys [file-id project-id] :as path} (make-branch)
        storage (::sto/storage th/*system*)
        media   (:id (sto/put-object! storage {::sto/content (sto/content "ancestor audit")
                                               :content-type "text/plain"
                                               :bucket "file-media-object"}))]
    (th/create-file-media-object* {:file-id file-id :media-id media})
    (mark-root :project project-id)
    (th/with-audit-config (conj (flags) :nexus)
      [audit/submit (fn [cfg event]
                      (real-audit-submit cfg event)
                      (throw (ex-info "audit unavailable" {})))]
      (let [job (submit (ancestor-params path :project))]
        (t/is (= "retry" (:status (execute job))))
        (t/is (= "running" (:status (jobs/get-job th/*system* job))))
        (t/is (some? (find-file file-id)))
        (t/is (some? (th/db-get :file-media-object {:file-id file-id})))
        (t/is (model/registered? th/*system* :project project-id))
        (t/is (nil? (:touched-at (th/db-get :storage-object {:id media}))))
        (t/is (empty? (th/db-exec! ["SELECT id FROM audit_log WHERE name = 'hard-delete-objects'"])))))))

(t/deftest team-reason-lease-abort-rolls-back-child-delete
  (let [{:keys [file-id team-id] :as path} (make-branch)
        job (atom nil)]
    (mark-root :team team-id)
    (th/with-audit-config (conj (flags) :nexus)
      [audit/submit (fn [cfg event]
                      (real-audit-submit cfg event)
                      (th/db-update! :job {:status "aborted"} {:id @job}))]
      (reset! job (submit (ancestor-params path :team)))
      (t/is (= "interrupted" (:status (execute @job)))))
    (t/is (some? (find-file file-id)))
    (t/is (model/registered? th/*system* :team team-id))
    (t/is (empty? (th/db-exec! ["SELECT id FROM audit_log WHERE name = 'hard-delete-objects'"])))))

(t/deftest invalid-root-and-missing-file-are-not-authorized
  (let [{:keys [file-id]} (make-file)
        job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-file)]
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (jobs/validate-params job-def (assoc-in (reason-params file-id) [:reason :root :id] (uuid/next)))))
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false} (:result (execute (submit (reason-params (uuid/next))))))))))

(t/deftest queued-reason-applies-to-a-new-current-mark
  (let [{:keys [file-id]} (make-file)]
    (mark-file file-id)
    (with-redefs [cf/flags (flags)]
      (let [job (submit (reason-params file-id))]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (db/update! cfg :file {:deleted-at nil} {:id file-id})
                      (model/forget cfg :file file-id)))
        (mark-file file-id)
        (t/is (= {:deleted true} (:result (execute job))))))))

(t/deftest locked-file-retries
  (let [{:keys [file-id]} (make-file)]
    (mark-file file-id)
    (with-redefs [cf/flags (flags)]
      (let [job (submit (reason-params file-id))]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (db/exec-one! cfg ["SELECT id FROM file WHERE id = ? FOR UPDATE" file-id])
                      (let [{:keys [status error]} (execute job)]
                        (t/is (= "retry" status))
                        (t/is (instance? SQLTransientException error)))))
        (t/is (some? (find-file file-id)))))))

(t/deftest locked-team-graph-retries
  (let [{:keys [file-id team-id]} (make-file)]
    (mark-file file-id)
    (with-redefs [cf/flags (flags)]
      (let [job (submit (reason-params file-id))]
        (db/tx-run! th/*system*
                    (fn [{:keys [::db/conn]}]
                      (libraries/lock-team-graph conn team-id)
                      (let [{:keys [status error]} (execute job)]
                        (t/is (= "retry" status))
                        (t/is (instance? SQLTransientException error)))))
        (t/is (some? (find-file file-id)))))))

(t/deftest marked-default-project-blocks-file-purge
  (let [{:keys [file-id project-id]} (make-file)]
    (mark-file file-id)
    (th/db-update! :project {:deleted-at (ct/in-future "1h")} {:id project-id})
    (with-redefs [cf/flags (flags)]
      (let [{:keys [status error]} (execute (submit (reason-params file-id)))]
        (t/is (= "retry" status))
        (t/is (th/ex-of-code? error :file-purge-blocked))
        (t/is (some? (find-file file-id)))))))

(t/deftest audit-failure-rolls-back-file-descendants-marker-and-storage
  (let [{:keys [file-id]} (make-file)
        storage (::sto/storage th/*system*)
        media   (:id (sto/put-object! storage {::sto/content (sto/content "audit failure")
                                               :content-type "text/plain"
                                               :bucket "file-media-object"}))]
    (th/create-file-media-object* {:file-id file-id :media-id media})
    (th/db-insert! :file-change {:file-id file-id
                                 :kind fchanges/revision-kind
                                 :deleted-at (ct/in-future "24h")})
    (mark-file file-id)
    (th/with-audit-config (conj (flags) :nexus)
      [audit/submit (fn [cfg event]
                      (real-audit-submit cfg event)
                      (throw (ex-info "audit unavailable" {})))]
      (let [job (submit (reason-params file-id))
            result (execute job)]
        (t/is (= "retry" (:status result)))
        ;; execute-job reports retry; the worker loop records that transition.
        (t/is (= "running" (:status (jobs/get-job th/*system* job))))
        (t/is (some? (find-file file-id)))
        (t/is (some? (th/db-get :file-media-object {:file-id file-id} {::db/remove-deleted false})))
        (t/is (some? (th/db-get :file-change {:file-id file-id} {::db/remove-deleted false})))
        (t/is (model/registered? th/*system* :file file-id))
        (t/is (nil? (:touched-at (th/db-get :storage-object {:id media}))))
        (t/is (empty? (th/db-exec! ["SELECT id FROM audit_log WHERE name = 'hard-delete-objects'"])))))))

(t/deftest aborted-lease-rolls-back-file-and-storage
  (let [{:keys [file-id]} (make-file)
        storage (::sto/storage th/*system*)
        media (:id (sto/put-object! storage {::sto/content (sto/content "lease purge")
                                             :content-type "text/plain"
                                             :bucket "file-media-object"}))
        job (atom nil)]
    (th/create-file-media-object* {:file-id file-id :media-id media})
    (mark-file file-id)
    (th/with-audit-config (conj (flags) :nexus)
      [audit/submit (fn [cfg event]
                      (real-audit-submit cfg event)
                      (th/db-update! :job {:status "aborted"} {:id @job}))]
      (reset! job (submit (reason-params file-id)))
      (t/is (= "interrupted" (:status (execute @job)))))
    (t/is (some? (find-file file-id)))
    (t/is (model/registered? th/*system* :file file-id))
    (t/is (empty? (th/db-exec! ["SELECT id FROM audit_log WHERE name = 'hard-delete-objects'"])))
    (t/is (nil? (:touched-at (th/db-get :storage-object {:id media}))))))
