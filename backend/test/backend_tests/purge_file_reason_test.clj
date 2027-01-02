;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.purge-file-reason-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.file-changes :as fchanges]
   [app.features.file-lifecycle :as lifecycle]
   [app.features.purge :as purge]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.storage :as sto]
   [backend-tests.helpers :as th]
   [clojure.test :as t])
  (:import
   java.sql.SQLException))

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

(defn- file-params
  [id]
  {:file-id id :deletion-source {:type :file :id id}})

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
           :deletion-source {:type root :id (case root
                                              :project project-id
                                              :team team-id
                                              :profile profile-id)}}
    (#{:team :profile} root) (assoc :team-id team-id)))

(defn- mark-root
  [object id]
  (th/db-update! object {:deleted-at (ct/in-past "1h")} {:id id}))

(defn- mark-file
  [id]
  (mark-root :file id))

(defn- submit
  ([params] (submit :purge-file params))
  ([job params]
   (jobs/submit th/*system* {::jobs/name job ::jobs/queue :maintenance
                             ::jobs/params params})))

(defn- execute
  [id]
  (th/execute-job th/*system* (th/db-get :job {:id id})))

(defn- find-file
  [id]
  (th/db-get :file {:id id} {::db/remove-deleted false}))

(defn- old-params
  [file-id]
  {:file-id file-id :reason {:version 1 :root {:type :file :id file-id}}})

(t/deftest submission-rejects-mixed-file-purge-params
  (let [{:keys [file-id]} (make-file)]
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (submit (merge (old-params file-id) (file-params file-id)))))
    (t/is (empty? (th/db-query :job {:name "purge-file"})))))

(t/deftest submission-rejects-old-file-purge-params
  (let [{:keys [file-id]} (make-file)]
    (mark-file file-id)
    (t/is (thrown? clojure.lang.ExceptionInfo (submit (old-params file-id))))
    (t/is (empty? (th/db-query :job {:name "purge-file"})))))

(t/deftest runner-rejects-a-persisted-job-with-old-params
  (let [{:keys [file-id]} (make-file)
        job               (submit (file-params file-id))]
    (mark-file file-id)
    (th/db-update! :job {:params (db/json (old-params file-id))} {:id job})
    (let [{:keys [status result error]} (execute job)]
      (t/is (= "failed" status))
      (t/is (nil? result))
      (t/is (= :data-validation (:code error))))
    (t/is (some? (:deleted-at (find-file file-id))))))

(t/deftest direct-root-deletes-and-completes-once
  (let [{:keys [file-id]} (make-file)
        storage           (::sto/storage th/*system*)
        media             (:id (sto/put-object! storage {::sto/content (sto/content "file purge")
                                                         :content-type "text/plain"
                                                         :bucket "file-media-object"}))]
    (th/create-file-media-object* {:file-id file-id :media-id media})
    (mark-file file-id)
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit real-audit-submit]
      (let [job (submit (file-params file-id))
            duplicate (submit (file-params file-id))]
        (t/is (= {:deleted true} (:result (execute job))))
        (t/is (= "completed" (:status (jobs/get-job th/*system* job))))
        (t/is (= {:deleted false} (:result (execute duplicate))))
        (t/is (nil? (find-file file-id)))
        (t/is (some? (:touched-at (th/db-get :storage-object {:id media}))))
        (let [rows (th/db-exec! ["SELECT props FROM audit_log WHERE name = 'hard-delete-objects'"])]
          (t/is (= 1 (count rows)))
          (t/is (= (:deletion-source (file-params file-id))
                   (:deletion-source (db/decode-transit-pgobject (:props (first rows)))))))))))

(t/deftest future-marks-are-not-authorized
  (let [{:keys [file-id]} (make-file)]
    (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id file-id})
    (t/is (= {:deleted false} (:result (execute (submit (file-params file-id))))))
    (t/is (some? (find-file file-id)))))

(t/deftest restored-and-redeleted-roots-use-current-deadline
  (let [{:keys [file-id]} (make-file)]
    (mark-file file-id)
    (let [old-job (submit (file-params file-id))]
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/update! cfg :file {:deleted-at nil} {:id file-id})))
      (t/is (= {:deleted false} (:result (execute old-job))))
      (mark-file file-id)
      (t/is (= {:deleted true} (:result (execute (submit (file-params file-id)))))))))

(t/deftest moved-file-is-not-authorized-by-its-former-project
  (let [{:keys [file-id project-id] :as path} (make-branch)
        other (th/create-profile* 2)
        input (ancestor-params path :project)]
    (mark-root :project project-id)
    (th/db-update! :file {:project-id (:default-project-id other)} {:id file-id})
    (t/is (= {:deleted false} (:result (execute (submit input)))))
    (t/is (some? (find-file file-id)))))

(t/deftest project-reason-deletes-live-file-and-audits-root
  (let [{:keys [file-id project-id] :as path} (make-branch)
        input (ancestor-params path :project)]
    (mark-root :project project-id)
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit real-audit-submit]
      (let [job (submit input)
            duplicate (submit input)]
        (t/is (= {:deleted true} (:result (execute job))))
        (t/is (= {:deleted false} (:result (execute duplicate)))))
      (t/is (nil? (find-file file-id)))
      (t/is (some? (:deleted-at (th/db-get :project {:id project-id} {::db/remove-deleted false}))))
      (let [rows (th/db-exec! ["SELECT props FROM audit_log WHERE name = 'hard-delete-objects'"])]
        (t/is (= 1 (count rows)))
        (t/is (= (:deletion-source input) (:deletion-source (db/decode-transit-pgobject (:props (first rows))))))))))

(t/deftest team-reason-deletes-independently-marked-file
  (let [{:keys [file-id team-id] :as path} (make-branch)
        input (ancestor-params path :team)]
    (mark-root :team team-id)
    (th/db-update! :file {:deleted-at (ct/in-future "24h")} {:id file-id})
    (t/is (= {:deleted true} (:result (execute (submit input)))))
    (t/is (nil? (find-file file-id)))
    (t/is (some? (:deleted-at (th/db-get :team {:id team-id} {::db/remove-deleted false}))))))

(t/deftest expired-file-root-uses-its-own-deadline
  (let [{:keys [file-id project-id]} (make-branch)]
    (th/db-update! :project {:deleted-at (ct/in-future "24h")} {:id project-id})
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id file-id})
    (t/is (= {:deleted true} (:result (execute (submit (file-params file-id))))))
    (t/is (nil? (find-file file-id)))))

(t/deftest file-root-expires-under-an-expired-shared-team-with-a-marked-owner
  (let [{:keys [profile-id team-id file-id]} (make-branch)
        other                              (:id (th/create-profile* 2))]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id other})
    (mark-root :profile profile-id)
    (mark-root :team team-id)
    (mark-file file-id)
    (t/is (= {:deleted true} (:result (execute (submit (file-params file-id))))))
    (t/is (nil? (find-file file-id)))))

(t/deftest project-root-purges-a-file-under-an-expired-shared-team-with-a-marked-owner
  (let [{:keys [profile-id team-id project-id file-id] :as path} (make-branch)
        other                                                  (:id (th/create-profile* 2))]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id other})
    (mark-root :profile profile-id)
    (mark-root :team team-id)
    (mark-root :project project-id)
    (t/is (= {:deleted true} (:result (execute (submit (ancestor-params path :project))))))
    (t/is (nil? (find-file file-id)))))

(t/deftest team-reason-defers-a-file-when-a-sibling-project-is-a-default
  (let [{:keys [profile-id team-id file-id] :as path} (make-branch)
        sibling                                       (:id (th/create-project* 2 {:profile-id profile-id :team-id team-id}))
        other                                         (:id (th/create-profile* 2))
        storage                                       (::sto/storage th/*system*)
        blob                                          (:id (sto/put-object! storage {::sto/content (sto/content "blocked file")
                                                                                     :content-type "text/plain"
                                                                                     :bucket "file-media-object"}))]
    (th/create-file-media-object* {:file-id file-id :media-id blob})
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id other})
    (mark-root :profile profile-id)
    (mark-root :team team-id)
    (let [job (submit (ancestor-params path :team))]
      (th/db-update! :profile {:default-project-id sibling} {:id other})
      (let [{:keys [status error]} (execute job)]
        (t/is (= "retry" status))
        (t/is (= :file-purge-blocked (:code error)))))
    (t/is (= sibling (:default-project-id (th/db-get :profile {:id other}))))
    (t/is (= blob (:media-id (th/db-get :file-media-object {:file-id file-id}))))
    (t/is (some? (find-file file-id)))))

(t/deftest expired-project-cannot-purge-file-in-another-profiles-default-project
  (let [{:keys [file-id project-id] :as path} (make-branch)
        other (:id (th/create-profile* 2))]
    (th/db-update! :project {:deleted-at (ct/in-past "1h")} {:id project-id})
    (th/db-update! :profile {:default-project-id project-id} {:id other})
    (t/is (= "retry" (:status (execute (submit (ancestor-params path :project))))))
    (t/is (some? (find-file file-id)))))

(t/deftest project-reason-rechecks-root-deadline
  (let [{:keys [file-id project-id] :as path} (make-branch)
        input (ancestor-params path :project)]
    (mark-root :project project-id)
    (th/db-update! :project {:deleted-at nil} {:id project-id})
    (t/is (= {:deleted false} (:result (execute (submit input)))))
    (th/db-update! :project {:deleted-at (ct/in-future "1h")} {:id project-id})
    (t/is (= {:deleted false} (:result (execute (submit input)))))
    (t/is (some? (find-file file-id)))))

(t/deftest team-reason-rechecks-root-deadline
  (let [{:keys [file-id team-id] :as path} (make-branch)
        input (ancestor-params path :team)]
    (mark-root :team team-id)
    (th/db-update! :team {:deleted-at nil} {:id team-id})
    (t/is (= {:deleted false} (:result (execute (submit input)))))
    (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id team-id})
    (t/is (= {:deleted false} (:result (execute (submit input)))))
    (t/is (some? (find-file file-id)))))

(t/deftest moved-project-is-not-authorized-by-its-former-team
  (let [{:keys [file-id project-id team-id] :as path} (make-branch)
        other (th/create-profile* 2)
        input (ancestor-params path :team)]
    (mark-root :team team-id)
    (th/db-update! :project {:team-id (:default-team-id other)} {:id project-id})
    (t/is (= {:deleted false} (:result (execute (submit input)))))
    (t/is (some? (find-file file-id)))))

(t/deftest profile-reason-deletes-file-and-keeps-defaults
  (let [{:keys [file-id profile-id team-id project-id] :as path} (make-file)
        input (ancestor-params path :profile)]
    (mark-root :profile profile-id)
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit real-audit-submit]
      (let [job (submit input)]
        (t/is (= {:deleted true} (:result (execute job))))
        (t/is (= "completed" (:status (jobs/get-job th/*system* job)))))
      (t/is (nil? (find-file file-id)))
      (t/is (some? (:deleted-at (th/db-get :profile {:id profile-id} {::db/remove-deleted false}))))
      (let [profile (th/db-get :profile {:id profile-id} {::db/remove-deleted false})
            rows    (th/db-exec! ["SELECT props FROM audit_log WHERE name = 'hard-delete-objects'"])]
        (t/is (= team-id (:default-team-id profile)))
        (t/is (= project-id (:default-project-id profile)))
        (t/is (= 1 (count rows)))
        (t/is (= (:deletion-source input) (:deletion-source (db/decode-transit-pgobject (:props (first rows))))))))))

(t/deftest profile-reason-blocks-shared-default-project
  (let [{:keys [file-id profile-id project-id] :as path} (make-file)
        other (th/create-profile* 2)]
    (mark-root :profile profile-id)
    (th/db-insert! :project-profile-rel {:project-id project-id :profile-id (:id other)})
    (let [{:keys [status error]} (execute (submit (ancestor-params path :profile)))]
      (t/is (= "retry" status))
      (t/is (= :file-purge-blocked (:code error)))
      (t/is (some? (find-file file-id))))))

(t/deftest profile-reason-blocks-unowned-default-project
  (let [{:keys [file-id profile-id project-id] :as path} (make-file)]
    (mark-root :profile profile-id)
    (th/db-update! :project-profile-rel {:is-owner false}
                   {:project-id project-id :profile-id profile-id})
    (let [{:keys [status error]} (execute (submit (ancestor-params path :profile)))]
      (t/is (= "retry" status))
      (t/is (= :file-purge-blocked (:code error)))
      (t/is (some? (find-file file-id))))))

(t/deftest profile-reason-blocks-missing-default-project-owner
  (let [{:keys [file-id profile-id project-id] :as path} (make-file)]
    (mark-root :profile profile-id)
    (th/db-delete! :project-profile-rel {:project-id project-id :profile-id profile-id})
    (let [{:keys [status error]} (execute (submit (ancestor-params path :profile)))]
      (t/is (= "retry" status))
      (t/is (= :file-purge-blocked (:code error)))
      (t/is (some? (find-file file-id))))))

(t/deftest profile-reason-blocks-default-project-with-mismatched-default-team
  (let [{:keys [file-id profile-id] :as path} (make-file)
        other (th/create-profile* 2)]
    (mark-root :profile profile-id)
    (th/db-update! :profile {:default-team-id (:default-team-id other)} {:id profile-id})
    (let [{:keys [status error]} (execute (submit (ancestor-params path :profile)))]
      (t/is (= "retry" status))
      (t/is (= :file-purge-blocked (:code error)))
      (t/is (some? (find-file file-id))))))

(t/deftest profile-reason-retries-on-locked-default-project-membership
  (let [{:keys [file-id profile-id project-id] :as path} (make-file)]
    (mark-root :profile profile-id)
    (let [job (submit (ancestor-params path :profile))]
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/update! cfg :project-profile-rel {:is-owner false}
                                {:project-id project-id :profile-id profile-id})
                    (let [{:keys [status error]} (execute job)]
                      (t/is (= "retry" status))
                      (t/is (= "Resource hierarchy is busy" (:hint error))))))
      (t/is (some? (find-file file-id))))))

(t/deftest profile-reason-locks-default-project-against-new-members
  (let [{:keys [file-id profile-id project-id] :as path} (make-file)
        other   (th/create-profile* 2)
        outcome (atom nil)]
    (mark-root :profile profile-id)
    (th/with-audit-config (conj cf/flags :nexus)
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
    (th/db-update! :file {:deleted-at (ct/in-future "24h")} {:id file-id})
    (t/is (= {:deleted true} (:result (execute (submit (ancestor-params path :profile))))))
    (t/is (nil? (find-file file-id)))
    (t/is (some? (:deleted-at (th/db-get :profile {:id profile-id} {::db/remove-deleted false}))))))

(t/deftest profile-reason-rechecks-root-and-membership
  (let [{:keys [file-id profile-id team-id] :as path} (make-branch)
        other (th/create-profile* 2)
        input (ancestor-params path :profile)]
    (mark-root :profile profile-id)
    (th/db-update! :profile {:deleted-at nil} {:id profile-id})
    (t/is (= {:deleted false} (:result (execute (submit input)))))
    (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id profile-id})
    (t/is (= {:deleted false} (:result (execute (submit input)))))
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id profile-id})
    (th/db-insert! :team-profile-rel {:is-owner true :team-id team-id :profile-id (:id other)})
    (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id team-id})
    (t/is (= {:deleted false} (:result (execute (submit input)))))
    (mark-root :team team-id)
    (th/db-update! :team-profile-rel {:is-owner false} {:team-id team-id :profile-id profile-id})
    (t/is (= {:deleted false} (:result (execute (submit input)))))
    (t/is (some? (find-file file-id)))))

(t/deftest profile-reason-rejects-moved-file
  (let [{:keys [file-id profile-id] :as path} (make-branch)
        other (th/create-profile* 2)
        input (ancestor-params path :profile)]
    (mark-root :profile profile-id)
    (th/db-update! :file {:project-id (:default-project-id other)} {:id file-id})
    (t/is (= {:deleted false} (:result (execute (submit input)))))
    (t/is (some? (find-file file-id)))))

(t/deftest profile-reason-rejects-missing-root
  (let [{:keys [file-id] :as path} (make-branch)
        input (assoc-in (ancestor-params path :profile) [:deletion-source :id] (uuid/next))]
    (t/is (= {:deleted false} (:result (execute (submit input)))))
    (t/is (some? (find-file file-id)))))

(t/deftest profile-reason-locked-profile-restore-is-retryable
  (let [{:keys [file-id profile-id] :as path} (make-branch)]
    (mark-root :profile profile-id)
    (let [job (submit (ancestor-params path :profile))]
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/update! cfg :profile {:deleted-at nil} {:id profile-id})
                    (let [{:keys [status error]} (execute job)]
                      (t/is (= "retry" status))
                      (t/is (= "Resource hierarchy is busy" (:hint error))))))
      (t/is (some? (find-file file-id)))
      (t/is (= {:deleted false} (:result (execute (submit (ancestor-params path :profile)))))))))

(t/deftest profile-reason-locked-membership-is-retryable
  (let [{:keys [file-id profile-id team-id] :as path} (make-branch)]
    (mark-root :profile profile-id)
    (let [job (submit (ancestor-params path :profile))]
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/update! cfg :team-profile-rel {:is-owner false}
                                {:team-id team-id :profile-id profile-id})
                    (let [{:keys [status error]} (execute job)]
                      (t/is (= "retry" status))
                      (t/is (= "Resource hierarchy is busy" (:hint error))))))
      (t/is (some? (find-file file-id)))
      (t/is (= {:deleted false} (:result (execute (submit (ancestor-params path :profile)))))))))

(t/deftest profile-reason-allows-own-marked-default-ancestors
  (let [{:keys [file-id profile-id team-id project-id] :as path} (make-file)]
    (mark-root :profile profile-id)
    (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id team-id})
    (th/db-update! :project {:deleted-at (ct/in-future "1h")} {:id project-id})
    (t/is (= {:deleted true} (:result (execute (submit (ancestor-params path :profile))))))
    (t/is (nil? (find-file file-id)))))

(t/deftest profile-reason-blocks-another-profiles-default
  (let [{:keys [file-id profile-id team-id project-id] :as path} (make-file)
        other (th/create-profile* 2)
        input (ancestor-params path :profile)]
    (mark-root :profile profile-id)
    (th/db-update! :profile {:default-project-id project-id} {:id (:id other)})
    (let [{:keys [status error]} (execute (submit input))]
      (t/is (= "retry" status))
      (t/is (= :file-purge-blocked (:code error)))
      (t/is (some? (find-file file-id)))
      (t/is (= project-id (:default-project-id (th/db-get :profile {:id (:id other)})))))
    (th/db-update! :profile {:default-project-id (:default-project-id other)
                             :default-team-id team-id} {:id (:id other)})
    (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id team-id})
    (th/db-update! :project {:deleted-at (ct/in-future "1h")} {:id project-id})
    (let [{:keys [status error]} (execute (submit input))]
      (t/is (= "retry" status))
      (t/is (= :file-purge-blocked (:code error)))
      (t/is (some? (find-file file-id)))
      (t/is (= team-id (:default-team-id (th/db-get :profile {:id (:id other)})))))))

(t/deftest profile-reason-purges-live-file-in-a-non-default-team
  (let [{:keys [file-id profile-id] :as path} (make-branch)]
    (mark-root :profile profile-id)
    (let [{:keys [status result]} (execute (submit (ancestor-params path :profile)))]
      (t/is (= "completed" status))
      (t/is (= {:deleted true} result))
      (t/is (nil? (find-file file-id))))))

(t/deftest profile-reason-blocks-another-default-project-in-the-team
  (let [{:keys [file-id profile-id team-id] :as path} (make-branch)
        sibling (th/create-project* 2 {:profile-id profile-id :team-id team-id})
        other   (th/create-profile* 2)]
    (mark-root :profile profile-id)
    (th/db-update! :profile {:default-project-id (:id sibling)} {:id (:id other)})
    (let [{:keys [status error]} (execute (submit (ancestor-params path :profile)))]
      (t/is (= "retry" status))
      (t/is (= :file-purge-blocked (:code error)))
      (t/is (some? (find-file file-id))))))

(t/deftest profile-reason-holds-path-locks-against-new-defaults
  (let [{:keys [profile-id team-id project-id] :as path} (make-branch)
        sibling (th/create-project* 2 {:profile-id profile-id :team-id team-id})
        other (th/create-profile* 2)
        outcomes (atom [])]
    (mark-root :profile profile-id)
    (th/with-audit-config (conj cf/flags :nexus)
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
        profile-params                                  {:profile-id profile-id :deletion-source {:type :profile :id profile-id}}]
    (mark-root :profile profile-id)
    (mark-root :team team-id)
    (mark-root :project project-id)
    (let [profile-job (submit :purge-profile profile-params)
          _           (t/is (= "retry" (:status (execute profile-job))))
          team-job    (:id (th/db-get :job {:name "purge-team" :status "new"}))
          _           (t/is (= "retry" (:status (execute team-job))))
          project-job (:id (th/db-get :job {:name "purge-project" :status "new"}))
          _           (t/is (= "retry" (:status (execute project-job))))
          file-job    (:id (th/db-get :job {:name "purge-file" :status "new"}))]
      (t/is (= {:deleted true} (:result (execute file-job))))
      (t/is (nil? (find-file file-id)))
      (doseq [job-id [project-job team-job profile-job]]
        (th/db-update! :job {:scheduled-at (ct/in-past "1s")} {:id job-id})
        (t/is (= {:deleted true} (:result (execute job-id)))))
      (t/is (nil? (th/db-get :profile {:id profile-id} {::db/remove-deleted false}))))))

(t/deftest profile-reason-audit-failure-rolls-back-delete
  (let [{:keys [file-id profile-id] :as path} (make-branch)
        storage (::sto/storage th/*system*)
        media   (:id (sto/put-object! storage {::sto/content (sto/content "profile audit")
                                               :content-type "text/plain"
                                               :bucket "file-media-object"}))]
    (th/create-file-media-object* {:file-id file-id :media-id media})
    (mark-root :profile profile-id)
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit (fn [cfg event]
                      (real-audit-submit cfg event)
                      (throw (ex-info "audit unavailable" {})))]
      (let [job (submit (ancestor-params path :profile))]
        (t/is (= "retry" (:status (execute job))))
        (t/is (= 1 (:retry-num (jobs/get-job th/*system* job))))
        (t/is (some? (find-file file-id)))
        (t/is (some? (th/db-get :file-media-object {:file-id file-id})))
        (t/is (some? (:deleted-at (th/db-get :profile {:id profile-id} {::db/remove-deleted false}))))
        (t/is (nil? (:touched-at (th/db-get :storage-object {:id media}))))
        (t/is (empty? (th/db-exec! ["SELECT id FROM audit_log WHERE name = 'hard-delete-objects'"])))))))

(t/deftest profile-reason-lease-abort-preserves-delete
  (let [{:keys [file-id profile-id] :as path} (make-branch)
        job (atom nil)]
    (mark-root :profile profile-id)
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit (fn [cfg event]
                      (real-audit-submit cfg event)
                      (th/db-update! :job {:status "aborted"} {:id @job}))]
      (reset! job (submit (ancestor-params path :profile)))
      (t/is (= "aborted" (:status (execute @job))))
      (t/is (empty? (th/db-query :job-event {:job-id @job :kind "end"}))))
    (t/is (nil? (find-file file-id)))
    (t/is (some? (:deleted-at (th/db-get :profile {:id profile-id} {::db/remove-deleted false}))))
    (t/is (= 1 (count (th/db-query :audit-log {:name "hard-delete-objects"}))))))

(t/deftest missing-root-path-does-not-authorize-file
  (let [{:keys [file-id] :as path} (make-branch)
        input (assoc-in (ancestor-params path :project) [:deletion-source :id] (uuid/next))
        input (assoc input :project-id (get-in input [:deletion-source :id]))]
    (t/is (= {:deleted false} (:result (execute (submit input)))))
    (t/is (some? (find-file file-id)))))

(t/deftest ancestor-root-defaults-block-purge
  (let [{:keys [file-id project-id team-id] :as path} (make-file)]
    (mark-root :project project-id)
    (mark-root :team team-id)
    (let [project-result (execute (submit (ancestor-params path :project)))
          team-result    (execute (submit (ancestor-params path :team)))]
      (t/is (= "retry" (:status project-result)))
      (t/is (= :file-purge-blocked (get-in project-result [:error :code])))
      (t/is (= "retry" (:status team-result)))
      (t/is (= :file-purge-blocked (get-in team-result [:error :code])))
      (t/is (some? (find-file file-id))))))

(t/deftest team-root-locked-during-restore-is-retryable
  (let [{:keys [file-id team-id] :as path} (make-branch)]
    (mark-root :team team-id)
    (let [job (submit (ancestor-params path :team))]
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/update! cfg :team {:deleted-at nil} {:id team-id})
                    (let [{:keys [status error]} (execute job)]
                      (t/is (= "retry" status))
                      (t/is (= "Resource hierarchy is busy" (:hint error))))))
      (t/is (some? (find-file file-id)))
      (t/is (= {:deleted false} (:result (execute (submit (ancestor-params path :team)))))))))

(t/deftest team-reason-cannot-pass-locked-graph
  (let [{:keys [file-id team-id] :as path} (make-branch)]
    (mark-root :team team-id)
    (let [job (submit (ancestor-params path :team))]
      (db/tx-run! th/*system*
                  (fn [{:keys [::db/conn]}]
                    (lifecycle/lock-team-library-links conn team-id)
                    (let [{:keys [status error]} (execute job)]
                      (t/is (= "retry" status))
                      (t/is (= "Library dependency graph is busy" (:hint error))))))
      (t/is (some? (find-file file-id))))))

(t/deftest project-root-locked-during-file-move-is-retryable
  (let [{:keys [file-id project-id] :as path} (make-branch)
        other (th/create-profile* 2)]
    (mark-root :project project-id)
    (let [job (submit (ancestor-params path :project))]
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/update! cfg :file {:project-id (:default-project-id other)} {:id file-id})
                    (let [{:keys [status error]} (execute job)]
                      (t/is (= "retry" status))
                      (t/is (= "Resource hierarchy is busy" (:hint error))))))
      (t/is (= {:deleted false} (:result (execute (submit (ancestor-params path :project))))))
      (t/is (some? (find-file file-id))))))

(t/deftest project-reason-audit-failure-rolls-back-child-delete
  (let [{:keys [file-id project-id] :as path} (make-branch)
        storage (::sto/storage th/*system*)
        media   (:id (sto/put-object! storage {::sto/content (sto/content "ancestor audit")
                                               :content-type "text/plain"
                                               :bucket "file-media-object"}))]
    (th/create-file-media-object* {:file-id file-id :media-id media})
    (mark-root :project project-id)
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit (fn [cfg event]
                      (real-audit-submit cfg event)
                      (throw (ex-info "audit unavailable" {})))]
      (let [job (submit (ancestor-params path :project))]
        (t/is (= "retry" (:status (execute job))))
        (t/is (= 1 (:retry-num (jobs/get-job th/*system* job))))
        (t/is (some? (find-file file-id)))
        (t/is (some? (th/db-get :file-media-object {:file-id file-id})))
        (t/is (some? (:deleted-at (th/db-get :project {:id project-id} {::db/remove-deleted false}))))
        (t/is (nil? (:touched-at (th/db-get :storage-object {:id media}))))
        (t/is (empty? (th/db-exec! ["SELECT id FROM audit_log WHERE name = 'hard-delete-objects'"])))))))

(t/deftest team-reason-lease-abort-preserves-child-delete
  (let [{:keys [file-id team-id] :as path} (make-branch)
        job (atom nil)]
    (mark-root :team team-id)
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit (fn [cfg event]
                      (real-audit-submit cfg event)
                      (th/db-update! :job {:status "aborted"} {:id @job}))]
      (reset! job (submit (ancestor-params path :team)))
      (t/is (= "aborted" (:status (execute @job))))
      (t/is (empty? (th/db-query :job-event {:job-id @job :kind "end"}))))
    (t/is (nil? (find-file file-id)))
    (t/is (some? (:deleted-at (th/db-get :team {:id team-id} {::db/remove-deleted false}))))
    (t/is (= 1 (count (th/db-query :audit-log {:name "hard-delete-objects"}))))))

(t/deftest invalid-root-and-missing-file-are-not-authorized
  (let [{:keys [file-id]} (make-file)
        job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-file)]
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (jobs/validate-params job-def (assoc-in (file-params file-id) [:deletion-source :id] (uuid/next)))))
    (t/is (= {:deleted false} (:result (execute (submit (file-params (uuid/next)))))))))

(t/deftest queued-reason-applies-to-a-new-current-mark
  (let [{:keys [file-id]} (make-file)]
    (mark-file file-id)
    (let [job (submit (file-params file-id))]
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/update! cfg :file {:deleted-at nil} {:id file-id})))
      (mark-file file-id)
      (t/is (= {:deleted true} (:result (execute job)))))))

(t/deftest locked-file-retries
  (let [{:keys [file-id]} (make-file)]
    (mark-file file-id)
    (let [job (submit (file-params file-id))]
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/exec-one! cfg ["SELECT id FROM file WHERE id = ? FOR UPDATE" file-id])
                    (let [{:keys [status error]} (execute job)]
                      (t/is (= "retry" status))
                      (t/is (= "Resource hierarchy is busy" (:hint error))))))
      (t/is (some? (find-file file-id))))))

(t/deftest locked-team-graph-retries
  (let [{:keys [file-id team-id]} (make-file)]
    (mark-file file-id)
    (let [job (submit (file-params file-id))]
      (db/tx-run! th/*system*
                  (fn [{:keys [::db/conn]}]
                    (lifecycle/lock-team-library-links conn team-id)
                    (let [{:keys [status error]} (execute job)]
                      (t/is (= "retry" status))
                      (t/is (= "Library dependency graph is busy" (:hint error))))))
      (t/is (some? (find-file file-id))))))

(t/deftest copied-deadline-authorizes-only-the-independent-file
  (let [{:keys [profile-id project-id file-id] :as path} (make-file)
        sibling  (th/create-file* 2 {:profile-id profile-id :project-id project-id})
        deadline (ct/in-past "1h")]
    (th/db-update! :project {:deleted-at deadline} {:id project-id})
    (th/db-update! :file {:deleted-at deadline} {:id file-id})
    (let [job-id (purge/submit-job th/*system* :file file-id (ancestor-params path :project))]
      (t/is (= :file-purge-blocked (get-in (execute job-id) [:error :code])))
      (t/is (= {:admitted 0} (th/run-task! :purge-file-scheduler)))
      (th/db-exec! ["UPDATE job SET scheduled_at = clock_timestamp() WHERE id = ?" job-id])
      (t/is (= "failed" (:status (execute job-id)))))
    (t/is (some? (find-file file-id)))
    (t/is (= {:admitted 1} (th/run-task! :purge-file-scheduler)))
    (let [job (th/db-get :job {:name "purge-file" :status "new"})]
      (t/is (= {:deleted true} (:result (execute (:id job))))))
    (t/is (nil? (find-file file-id)))
    (t/is (some? (find-file (:id sibling))))
    (t/is (some? (th/db-get :project {:id project-id} {::db/remove-deleted false})))))

(t/deftest marked-default-project-allows-independent-file-purge
  (let [{:keys [file-id project-id]} (make-file)]
    (mark-file file-id)
    (th/db-update! :project {:deleted-at (ct/in-future "1h")} {:id project-id})
    (t/is (= {:deleted true} (:result (execute (submit (file-params file-id))))))
    (t/is (nil? (find-file file-id)))))

(t/deftest project-reason-ignores-default-references-to-a-future-marked-team
  (let [{:keys [file-id project-id team-id] :as path} (make-branch)
        other                                       (th/create-profile* 2)]
    (mark-root :project project-id)
    (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id team-id})
    (th/db-update! :profile {:default-team-id team-id} {:id (:id other)})
    (t/is (= {:deleted true} (:result (execute (submit (ancestor-params path :project))))))
    (t/is (nil? (find-file file-id)))))

(t/deftest audit-failure-rolls-back-file-descendants-mark-and-storage
  (let [{:keys [file-id]} (make-file)
        storage (::sto/storage th/*system*)
        media   (:id (sto/put-object! storage {::sto/content (sto/content "audit failure")
                                               :content-type "text/plain"
                                               :bucket "file-media-object"}))
        key     {:file-id file-id :kind fchanges/revision-kind :revn 1}]
    (th/create-file-media-object* {:file-id file-id :media-id media})
    (th/insert-history (assoc key :deleted-at (ct/in-future "24h")))
    (mark-file file-id)
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit (fn [cfg event]
                      (real-audit-submit cfg event)
                      (throw (ex-info "audit unavailable" {})))]
      (let [job (submit (file-params file-id))
            result (execute job)]
        (t/is (= "retry" (:status result)))
        (t/is (= 1 (:retry-num (jobs/get-job th/*system* job))))
        (t/is (some? (find-file file-id)))
        (t/is (some? (th/db-get :file-media-object {:file-id file-id} {::db/remove-deleted false})))
        (t/is (some? (th/db-get :file-change key {::db/remove-deleted false})))
        (t/is (some? (:deleted-at (find-file file-id))))
        (t/is (nil? (:touched-at (th/db-get :storage-object {:id media}))))
        (t/is (empty? (th/db-exec! ["SELECT id FROM audit_log WHERE name = 'hard-delete-objects'"])))))))

(t/deftest aborted-lease-keeps-file-deletion-and-storage-touch
  (let [{:keys [file-id]} (make-file)
        storage (::sto/storage th/*system*)
        media (:id (sto/put-object! storage {::sto/content (sto/content "lease purge")
                                             :content-type "text/plain"
                                             :bucket "file-media-object"}))
        job (atom nil)]
    (th/create-file-media-object* {:file-id file-id :media-id media})
    (mark-file file-id)
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit (fn [cfg event]
                      (real-audit-submit cfg event)
                      (th/db-update! :job {:status "aborted"} {:id @job}))]
      (reset! job (submit (file-params file-id)))
      (t/is (= "aborted" (:status (execute @job))))
      (t/is (empty? (th/db-query :job-event {:job-id @job :kind "end"}))))
    (t/is (nil? (find-file file-id)))
    (t/is (= 1 (count (th/db-query :audit-log {:name "hard-delete-objects"}))))
    (t/is (some? (:touched-at (th/db-get :storage-object {:id media}))))))
