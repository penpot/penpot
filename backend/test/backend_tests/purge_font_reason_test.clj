;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.purge-font-reason-test
  (:require
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.storage :as sto]
   [app.tasks.purge-reason :as reason]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- flags []
  (conj cf/flags :file-purge-jobs :project-purge-jobs :team-purge-jobs
        :profile-purge-jobs :deletion-generations :preserve-deleted-libraries))

(defn- make-branch []
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 1 {:profile-id (:id profile)})
        font    (th/db-insert! :team-font-variant
                               {:id (uuid/next) :team-id (:id team) :font-id (uuid/next)
                                :font-family "Fixture" :font-weight 400 :font-style "normal"})]
    {:profile-id (:id profile) :team-id (:id team) :font-variant-id (:id font)}))

(defn- params [path root]
  (assoc (select-keys path [:team-id :font-variant-id])
         :reason {:version 1 :root {:type root :id (get path (case root
                                                               :font-variant :font-variant-id
                                                               :team :team-id
                                                               :profile :profile-id))}}))

(defn- mark-root [type id]
  (th/db-update! type {:deleted-at (ct/in-past "1h")} {:id id}))

(defn- submit [params]
  (jobs/submit th/*system* {::jobs/name :purge-team-font-variant
                            ::jobs/replay-safe true
                            ::jobs/queue :cron ::jobs/params params}))

(defn- execute [id]
  (th/execute-job th/*system* (th/db-get :job {:id id})))

(defn- font [id]
  (th/db-get :team-font-variant {:id id} {::db/remove-deleted false}))

(t/deftest payloads-are-closed-and-scoped
  (let [path (make-branch)
        valid? (sm/validator reason/schema:font-variant-params)
        individual (params path :font-variant)]
    (t/is (valid? (assoc (select-keys path [:team-id :font-variant-id]) :generation (uuid/next))))
    (t/is (valid? (params path :team)))
    (t/is (valid? (params path :profile)))
    (t/is (valid? individual))
    (t/is (not (valid? (assoc individual :generation (uuid/next)))))
    (t/is (not (valid? (assoc-in individual [:reason :root :id] (uuid/next)))))
    (t/is (not ((sm/validator reason/schema:team-params)
                {:team-id (:team-id path) :reason (:reason individual)})))))

(t/deftest individual-expiry-is-independent-and-idempotent
  (let [{:keys [font-variant-id] :as path} (make-branch)
        input (params path :font-variant)
        events (atom [])]
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (th/with-audit-config (conj (disj (flags) :team-purge-jobs) :nexus)
      [audit/submit (fn [_ event] (swap! events conj event))]
      (let [a (submit input) b (submit input)]
        (t/is (= {:deleted true} (:result (execute a))))
        (t/is (= {:deleted false} (:result (execute b))))
        (t/is (nil? (font font-variant-id)))
        (t/is (= 1 (count @events)))
        (t/is (= (:reason input) (get-in (first @events) [:props :reason])))))))

(t/deftest individual-rechecks-deadline-and-team
  (let [{:keys [font-variant-id team-id] :as path} (make-branch)
        input (params path :font-variant)]
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (let [job (submit input)]
      (th/db-update! :team-font-variant {:deleted-at nil} {:id font-variant-id})
      (t/is (= {:deleted false} (:result (execute job)))))
    (th/db-update! :team-font-variant {:deleted-at (ct/in-future "1h")} {:id font-variant-id})
    (t/is (= {:deleted false} (:result (execute (submit input)))))
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (mark-root :team team-id)
    (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id team-id})
    (t/is (= {:deleted true} (:result (execute (submit input)))))
    (t/is (nil? (font font-variant-id)))))

(t/deftest legacy-team-job-is-rediscovered-as-reason-and-waits-for-children
  (let [{:keys [team-id font-variant-id]} (make-branch)]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (with-redefs [cf/flags (disj (flags) :team-purge-jobs :project-purge-jobs
                                 :file-purge-jobs :profile-purge-jobs :deletion-generations)]
      (let [old-job (jobs/submit th/*system* {::jobs/name :purge-team ::jobs/queue :cron
                                              ::jobs/params {:team-id team-id :legacy true}})]
        (t/is (= {:deleted false} (:result (execute old-job))))
        (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false}))))
      (t/is (= {:admitted 1} (th/run-task! :purge-team-scheduler {})))
      (let [job (first (th/db-query :job {:name "purge-team" :status "new"}))]
        (t/is (= {:team-id (str team-id)
                  :reason {:version 1 :root {:type "team" :id (str team-id)}}}
                 (:params (jobs/get-job th/*system* (:id job)))))
        (t/is (= "retry" (:status (execute (:id job))))))
      (t/is (some? (font font-variant-id)))
      (let [job (first (th/db-query :job {:name "purge-team-font-variant" :status "new"}))]
        (t/is (some? job))
        (t/is (= {:team-id (str team-id) :font-variant-id (str font-variant-id)
                  :reason {:version 1 :root {:type "team" :id (str team-id)}}}
                 (:params (jobs/get-job th/*system* (:id job)))))
        (t/is (= {:deleted true} (:result (execute (:id job))))))
      (t/is (nil? (font font-variant-id)))
      (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false}))))))

(t/deftest legacy-marked-team-retains-future-font
  (let [{:keys [team-id font-variant-id] :as path} (make-branch)]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-future "1h")} {:id font-variant-id})
    (t/is (= {:deleted false} (:result (execute (submit (params path :font-variant))))))
    (t/is (some? (font font-variant-id)))))

(t/deftest marked-team-allows-independent-font-expiry
  (let [{:keys [team-id font-variant-id] :as path} (make-branch)]
    (mark-root :team team-id)
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (t/is (= {:deleted true} (:result (execute (submit (params path :font-variant))))))
    (t/is (nil? (font font-variant-id)))))

(t/deftest marked-team-allows-independent-font-expiry-with-flags-off
  (let [{:keys [team-id font-variant-id] :as path} (make-branch)]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (with-redefs [cf/flags (disj (flags) :team-purge-jobs)]
      (t/is (= {:deleted true} (:result (execute (submit (params path :font-variant))))))
      (t/is (nil? (font font-variant-id))))))

(t/deftest scheduler-admits-expired-font-of-marked-team
  (let [{:keys [team-id font-variant-id]} (make-branch)]
    (mark-root :team team-id)
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (th/run-task! :purge-team-font-variant-scheduler {})
    (let [job (first (th/db-query :job {:name "purge-team-font-variant" :status "new"}))]
      (t/is (some? job))
      (when job
        (t/is (= {:deleted true} (:result (execute (:id job))))))
      (t/is (nil? (font font-variant-id))))))

(t/deftest deleted-profile-protects-sole-owned-team
  (let [{:keys [profile-id font-variant-id] :as path} (make-branch)]
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id profile-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (t/is (= {:deleted false} (:result (execute (submit (params path :font-variant))))))
    (t/is (some? (font font-variant-id)))))

(t/deftest deleted-profile-does-not-protect-shared-live-team
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)
        other (th/create-profile* 2)]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id other) :is-owner true})
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id profile-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (t/is (= {:deleted true} (:result (execute (submit (params path :font-variant))))))
    (t/is (nil? (font font-variant-id)))))

(t/deftest marked-team-with-profile-root-is-protected
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)]
    (mark-root :profile profile-id)
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (t/is (= {:deleted false} (:result (execute (submit (params path :font-variant))))))
    (t/is (some? (font font-variant-id)))))

(t/deftest generation-font-job-is-a-no-op-with-flags-off
  (let [{:keys [team-id font-variant-id] :as path} (make-branch)
        deadline (ct/in-past "1h")]
    (th/db-update! :team {:deleted-at deadline} {:id team-id})
    (th/db-update! :team-font-variant {:deleted-at deadline} {:id font-variant-id})
    (with-redefs [cf/flags (disj (flags) :team-purge-jobs :deletion-generations)]
      (t/is (= {:deleted false}
               (:result (execute (submit {:team-id team-id :font-variant-id font-variant-id
                                          :generation (uuid/next)})))))
      (t/is (some? (font font-variant-id)))
      (t/is (= {:deleted true} (:result (execute (submit (params path :team))))))
      (t/is (nil? (font font-variant-id))))))

(t/deftest due-team-reason-purges-live-font-without-flag
  (let [{:keys [team-id font-variant-id] :as path} (make-branch)]
    (mark-root :team team-id)
    (with-redefs [cf/flags (disj (flags) :team-purge-jobs)]
      (t/is (= {:deleted true} (:result (execute (submit (params path :team))))))
      (t/is (nil? (font font-variant-id))))))

(t/deftest due-team-reason-purges-live-font-when-enabled
  (let [{:keys [team-id font-variant-id] :as path} (make-branch)]
    (with-redefs [cf/flags (flags)]
      (mark-root :team team-id)
      (t/is (= {:deleted true} (:result (execute (submit (params path :team))))))
      (t/is (nil? (font font-variant-id))))))

(t/deftest team-reason-defers-a-font-under-a-marked-owner-even-in-a-shared-team
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)
        other                                               (th/create-profile* 2)]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id other)})
    (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id profile-id})
    (mark-root :team team-id)
    (let [{:keys [status error]} (execute (submit (params path :team)))]
      (t/is (= "retry" status))
      (t/is (= :team-font-purge-blocked (:code error)))
      (t/is (some? (font font-variant-id))))))

(defn- make-profile-root
  []
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        font-id (:id (th/db-insert! :team-font-variant
                                    {:id (uuid/next) :team-id team-id :font-id (uuid/next)
                                     :font-family "Fixture" :font-weight 400 :font-style "normal"}))
        deadline (ct/in-past "1h")]
    (th/db-update! :profile {:deleted-at deadline} {:id (:id profile)})
    (th/db-update! :team-font-variant {:deleted-at deadline} {:id font-id})
    {:profile-id (:id profile) :team-id team-id :font-variant-id font-id}))

(t/deftest due-profile-root-protects-independent-font-without-flag
  (with-redefs [cf/flags (disj (flags) :profile-purge-jobs)]
    (let [{:keys [team-id font-variant-id] :as path} (make-profile-root)]
      (t/is (= {:deleted false} (:result (execute (submit (params path :font-variant))))))
      (t/is (some? (font font-variant-id)))
      (th/run-task! :purge-team-font-variant-scheduler {})
      (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false}))))))

(t/deftest due-profile-root-protects-independent-font-when-enabled
  (let [{:keys [font-variant-id] :as path}
        (with-redefs [cf/flags (disj (flags) :profile-purge-jobs)]
          (make-profile-root))]
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted false} (:result (execute (submit (params path :font-variant))))))
      (t/is (some? (font font-variant-id))))))

(t/deftest shared-live-team-is-not-claimed-by-deleted-profile
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)
        other (th/create-profile* 2)]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id other) :is-owner true})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (mark-root :profile profile-id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:deleted true} (:result (execute (submit (params path :font-variant))))))
      (t/is (nil? (font font-variant-id)))
      (t/is (some? (th/db-get :team {:id team-id}))))))

(t/deftest marked-team-with-default-reference-remains-protected
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :profile {:default-team-id team-id} {:id profile-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (t/is (= {:deleted false} (:result (execute (submit (params path :font-variant))))))
    (t/is (some? (font font-variant-id)))))

(t/deftest future-legacy-team-deadline-does-not-extend-font-deadline
  (let [{:keys [team-id font-variant-id] :as path} (make-branch)]
    (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id team-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (t/is (= {:deleted true} (:result (execute (submit (params path :font-variant))))))
    (t/is (nil? (font font-variant-id)))))

(t/deftest future-default-team-does-not-extend-font-deadline
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)]
    (th/db-update! :profile {:default-team-id team-id} {:id profile-id})
    (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id team-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (t/is (= {:deleted true} (:result (execute (submit (params path :font-variant))))))
    (t/is (nil? (font font-variant-id)))
    (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false})))))

(t/deftest future-team-with-marked-sole-owner-protects-independent-font
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)]
    (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id profile-id})
    (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id team-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (t/is (= {:deleted false} (:result (execute (submit (params path :font-variant))))))
    (t/is (some? (font font-variant-id)))))

(t/deftest due-team-authorizes-future-font
  (let [{:keys [team-id font-variant-id] :as path} (make-branch)]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-future "1h")} {:id font-variant-id})
    (t/is (= {:deleted true} (:result (execute (submit (params path :team))))))
    (t/is (nil? (font font-variant-id)))))

(t/deftest legacy-marked-team-serializes-with-owner-profile
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (let [job (submit (params path :font-variant))]
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/exec-one! cfg ["SELECT id FROM profile WHERE id = ? FOR UPDATE" profile-id])
                    (t/is (= "retry" (:status (execute job))))))
      (t/is (some? (font font-variant-id))))))

(t/deftest team-root-rechecks-deadline
  (let [{:keys [team-id font-variant-id] :as path} (make-branch)
        input (params path :team)]
    (with-redefs [cf/flags (flags)]
      (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id team-id})
      (t/is (= {:deleted false} (:result (execute (submit input)))))
      (t/is (some? (font font-variant-id)))
      (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
      (t/is (= {:deleted true} (:result (execute (submit input)))))
      (t/is (nil? (font font-variant-id))))))

(t/deftest profile-root-needs-current-sole-owner
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)
        other (th/create-profile* 2)
        input (params path :profile)]
    (mark-root :profile profile-id)
    (with-redefs [cf/flags (flags)]
      (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id other) :is-owner true})
      (t/is (= {:deleted false} (:result (execute (submit input)))))
      (db/delete! th/*system* :team-profile-rel {:team-id team-id :profile-id (:id other)})
      (t/is (= {:deleted true} (:result (execute (submit input)))))
      (t/is (nil? (font font-variant-id))))))

(t/deftest individual-defers-a-profile-root-but-not-a-shared-team
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)
        other (th/create-profile* 2)
        input (params path :font-variant)]
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (mark-root :profile profile-id)
    (t/is (= {:deleted false} (:result (execute (submit input)))))
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id other) :is-owner false})
    (t/is (= {:deleted true} (:result (execute (submit input)))))))

(t/deftest locked-font-retries
  (let [{:keys [font-variant-id] :as path} (make-branch)]
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (let [job (submit (params path :font-variant))]
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/exec-one! cfg ["SELECT id FROM team_font_variant WHERE id = ? FOR UPDATE" font-variant-id])
                    (t/is (= "retry" (:status (execute job))))))
      (t/is (some? (font font-variant-id))))))

(t/deftest individual-serializes-with-owner-profile-mark
  (let [{:keys [profile-id font-variant-id] :as path} (make-branch)]
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (let [job (submit (params path :font-variant))]
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/exec-one! cfg ["SELECT id FROM profile WHERE id = ? FOR UPDATE" profile-id])
                    (t/is (= "retry" (:status (execute job))))))
      (t/is (some? (font font-variant-id))))))

(t/deftest shared-blob-survives-individual-purge
  (let [{:keys [team-id font-variant-id] :as path} (make-branch)
        blob (:id (sto/put-object! (::sto/storage th/*system*)
                                   {::sto/content (sto/content "shared font")
                                    :content-type "application/octet-stream"
                                    :bucket "team-font-variant"}))
        other (:id (th/db-insert! :team-font-variant
                                  {:id (uuid/next) :team-id team-id :font-id (uuid/next)
                                   :font-family "Shared" :font-weight 400 :font-style "normal"
                                   :ttf-file-id blob}))]
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h") :ttf-file-id blob} {:id font-variant-id})
    (t/is (= {:deleted true} (:result (execute (submit (params path :font-variant))))))
    (t/is (some? (:touched-at (th/db-get :storage-object {:id blob}))))
    (binding [ct/*clock* (ct/fixed-clock (ct/in-future "3h"))]
      (th/run-task! :storage-gc-touched {}))
    (t/is (some? (font other)))
    (t/is (nil? (:deleted-at (th/db-get :storage-object {:id blob}))))))
