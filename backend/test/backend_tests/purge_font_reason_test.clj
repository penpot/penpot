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
   [app.features.deletion-model :as model]
   [app.features.deletion-order :as orders]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.storage :as sto]
   [app.tasks.purge-reason :as reason]
   [app.worker.runner :as runner]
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
  (db/tx-run! th/*system*
              (fn [cfg]
                (db/update! cfg type {:deleted-at (ct/in-past "1h")} {:id id})
                (model/record cfg type id))))

(defn- submit [params]
  (jobs/submit th/*system* {::jobs/name :purge-team-font-variant
                            ::jobs/queue :purge ::jobs/params params}))

(defn- execute [id]
  (#'runner/execute-job th/*system* (th/db-get :job {:id id})))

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
    (t/is (= {:deleted false} (:result (execute (submit input)))))
    (t/is (some? (font font-variant-id)))))

(t/deftest legacy-team-waits-for-projects-and-independently-expired-fonts
  (let [{:keys [team-id font-variant-id]} (make-branch)]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-exec! ["UPDATE project SET deleted_at = ? WHERE team_id = ?" (ct/in-past "1h") team-id])
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (with-redefs [cf/flags (disj (flags) :team-purge-jobs :project-purge-jobs
                                 :file-purge-jobs :profile-purge-jobs :deletion-generations)]
      (doseq [{:keys [id]} (th/db-query :project {:team-id team-id} {::db/remove-deleted false})]
        (t/is (= {:deleted true} (th/run-legacy-purge :project id))))
      (t/is (= {:deleted false :waiting true} (th/run-legacy-purge :team team-id)))
      (th/run-task! :font-variant-purge-scheduler {})
      (let [job (first (th/db-query :job {:name "purge-team-font-variant" :status "new"}))]
        (t/is (some? job))
        (t/is (= {:deleted true} (:result (execute (:id job))))))
      (t/is (nil? (font font-variant-id)))
      (t/is (= {:deleted true} (th/run-legacy-purge :team team-id)))
      (t/is (nil? (th/db-get :team {:id team-id} {::db/remove-deleted false}))))))

(t/deftest legacy-marked-team-retains-future-font
  (let [{:keys [team-id font-variant-id] :as path} (make-branch)]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-future "1h")} {:id font-variant-id})
    (t/is (= {:deleted false} (:result (execute (submit (params path :font-variant))))))
    (t/is (some? (font font-variant-id)))))

(t/deftest marked-team-with-root-only-marker-is-protected
  (let [{:keys [team-id font-variant-id] :as path} (make-branch)]
    (mark-root :team team-id)
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (t/is (= {:deleted false} (:result (execute (submit (params path :font-variant))))))
    (t/is (some? (font font-variant-id)))))

(t/deftest marked-team-with-profile-root-is-protected
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)]
    (mark-root :profile profile-id)
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (t/is (= {:deleted false} (:result (execute (submit (params path :font-variant))))))
    (t/is (some? (font font-variant-id)))))

(t/deftest pending-team-order-remains-protected-with-flags-off
  (let [{:keys [team-id font-variant-id] :as path} (make-branch)
        deadline (ct/in-past "1h")]
    (with-redefs [cf/flags (flags)]
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/update! cfg :team {:deleted-at deadline} {:id team-id})
                    (orders/admit-delete cfg :team team-id deadline))))
    (th/db-update! :team-font-variant {:deleted-at deadline} {:id font-variant-id})
    (with-redefs [cf/flags (disj (flags) :team-purge-jobs :deletion-generations)]
      (t/is (= {:deleted false} (:result (execute (submit (params path :font-variant))))))
      (t/is (some? (font font-variant-id))))))

(defn- propagate-team-order
  [team-id]
  (let [deadline (ct/in-past "1h")
        order (db/tx-run! th/*system*
                          (fn [cfg]
                            (db/update! cfg :team {:deleted-at deadline} {:id team-id})
                            (orders/admit-delete cfg :team team-id deadline)))]
    (th/run-task! :delete-object order)))

(t/deftest propagated-team-order-retains-precedence-without-flag
  (let [{:keys [team-id font-variant-id] :as path} (make-branch)]
    (with-redefs [cf/flags (flags)]
      (propagate-team-order team-id))
    (with-redefs [cf/flags (disj (flags) :team-purge-jobs)]
      (t/is (= {:deleted false} (:result (execute (submit (params path :font-variant))))))
      (t/is (some? (font font-variant-id))))))

(t/deftest propagated-team-order-retains-precedence-when-enabled
  (let [{:keys [team-id font-variant-id] :as path} (make-branch)]
    (with-redefs [cf/flags (flags)]
      (propagate-team-order team-id)
      (t/is (= {:deleted false} (:result (execute (submit (params path :font-variant))))))
      (t/is (some? (font font-variant-id))))))

(defn- make-profile-handoff
  []
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        font-id (:id (th/db-insert! :team-font-variant
                                    {:id (uuid/next) :team-id team-id :font-id (uuid/next)
                                     :font-family "Fixture" :font-weight 400 :font-style "normal"}))
        deadline (ct/in-past "1h")
        input (db/tx-run! th/*system*
                          (fn [cfg]
                            (db/update! cfg :profile {:deleted-at deadline} {:id (:id profile)})
                            (orders/admit-delete cfg :profile (:id profile) deadline)))]
    (th/run-task! :delete-object input)
    (execute (jobs/submit th/*system* {::jobs/name :purge-profile ::jobs/queue :purge
                                       ::jobs/params {:profile-id (:id profile)
                                                      :generation (:generation input)}}))
    {:profile-id (:id profile) :team-id team-id :font-variant-id font-id}))

(t/deftest verified-profile-handoff-retains-precedence-without-flag
  (with-redefs [cf/flags (disj (flags) :profile-purge-jobs)]
    (let [{:keys [team-id font-variant-id] :as path} (make-profile-handoff)]
      (t/is (some? (th/db-get :profile-purge-target {:team-id team-id})))
      (t/is (= {:deleted false} (:result (execute (submit (params path :font-variant))))))
      (t/is (some? (font font-variant-id)))
      (th/run-task! :font-variant-purge-scheduler {})
      (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false}))))))

(t/deftest verified-profile-handoff-retains-precedence-when-enabled
  (let [{:keys [team-id font-variant-id] :as path}
        (with-redefs [cf/flags (disj (flags) :profile-purge-jobs)]
          (make-profile-handoff))]
    (t/is (some? (th/db-get :profile-purge-target {:team-id team-id})))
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

(t/deftest team-root-rechecks-marker-and-deadline
  (let [{:keys [team-id font-variant-id] :as path} (make-branch)
        input (params path :team)]
    (with-redefs [cf/flags (flags)]
      (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
      (t/is (= {:deleted false} (:result (execute (submit input)))))
      (mark-root :team team-id)
      (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id team-id})
      (t/is (= {:deleted false} (:result (execute (submit input)))))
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
