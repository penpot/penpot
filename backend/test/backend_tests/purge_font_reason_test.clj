;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.purge-font-reason-test
  (:require
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.purge :as purge]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.storage :as sto]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- make-branch []
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 1 {:profile-id (:id profile)})
        font    (th/db-insert! :team-font-variant
                               {:id (uuid/next) :team-id (:id team) :font-id (uuid/next)
                                :font-family "Fixture" :font-weight 400 :font-style "normal"})]
    {:profile-id (:id profile) :team-id (:id team) :font-variant-id (:id font)}))

(defn- params [path root]
  (assoc (select-keys path [:team-id :font-variant-id])
         :deletion-source {:type root :id (get path (case root
                                                      :font-variant :font-variant-id
                                                      :team :team-id
                                                      :profile :profile-id))}))

(defn- mark-root [type id]
  (th/db-update! type {:deleted-at (ct/in-past "1h")} {:id id}))

(defn- submit [params]
  (jobs/submit th/*system* {::jobs/name :purge-team-font
                            ::jobs/queue :maintenance ::jobs/params params}))

(defn- execute [id]
  (th/execute-job th/*system* (th/db-get :job {:id id})))

(defn- font [id]
  (th/db-get :team-font-variant {:id id} {::db/remove-deleted false}))

(t/deftest payloads-are-closed-and-scoped
  (let [path (make-branch)
        valid? (sm/validator purge/schema:font-variant-params)
        individual (params path :font-variant)]
    (t/is (valid? (params path :team)))
    (t/is (valid? (params path :profile)))
    (t/is (valid? individual))
    (t/is (not (valid? (assoc individual :generation (uuid/next)))))
    (t/is (not (valid? (assoc-in individual [:deletion-source :id] (uuid/next)))))
    (t/is (not ((sm/validator purge/schema:team-params)
                {:team-id (:team-id path) :deletion-source (:deletion-source individual)})))))

(t/deftest individual-expiry-is-independent-and-idempotent
  (let [{:keys [font-variant-id] :as path} (make-branch)
        input (params path :font-variant)
        events (atom [])]
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (th/with-audit-config (conj cf/flags :nexus)
      [audit/submit (fn [_ event] (swap! events conj event))]
      (let [a (submit input) b (submit input)]
        (t/is (= {:deleted true} (:result (execute a))))
        (t/is (= {:deleted false} (:result (execute b))))
        (t/is (nil? (font font-variant-id)))
        (t/is (= 1 (count @events)))
        (t/is (= (:deletion-source input) (get-in (first @events) [:props :deletion-source])))))))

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

(t/deftest due-team-mark-is-discovered-and-purge-waits-for-fonts
  (let [{:keys [team-id font-variant-id]} (make-branch)]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (t/is (= {:admitted 1} (th/run-task! :purge-team-scheduler {})))
    (let [job (first (th/db-query :job {:name "purge-team" :status "new"}))]
      (t/is (= {:team-id (str team-id)
                :deletion-source {:type "team" :id (str team-id)}}
               (:params (jobs/get-job th/*system* (:id job)))))
      (t/is (= "retry" (:status (execute (:id job))))))
    (t/is (some? (font font-variant-id)))
    (let [job (first (th/db-query :job {:name "purge-team-font" :status "new"}))]
      (t/is (some? job))
      (t/is (= {:team-id (str team-id) :font-variant-id (str font-variant-id)
                :deletion-source {:type "team" :id (str team-id)}}
               (:params (jobs/get-job th/*system* (:id job)))))
      (t/is (= {:deleted true} (:result (execute (:id job))))))
    (t/is (nil? (font font-variant-id)))
    (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false})))))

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

(t/deftest scheduler-admits-expired-font-of-marked-team
  (let [{:keys [team-id font-variant-id]} (make-branch)]
    (mark-root :team team-id)
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (th/run-task! :purge-team-font-scheduler {})
    (let [job (first (th/db-query :job {:name "purge-team-font" :status "new"}))]
      (t/is (some? job))
      (when job
        (t/is (= {:deleted true} (:result (execute (:id job))))))
      (t/is (nil? (font font-variant-id))))))

(t/deftest individual-font-expires-in-hidden-team
  (let [{:keys [profile-id font-variant-id] :as path} (make-branch)]
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id profile-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (t/is (= {:deleted true} (:result (execute (submit (params path :font-variant))))))
    (t/is (nil? (font font-variant-id)))))

(t/deftest deleted-profile-does-not-protect-shared-live-team
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)
        other (th/create-profile* 2)]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id other) :is-owner true})
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id profile-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (t/is (= {:deleted true} (:result (execute (submit (params path :font-variant))))))
    (t/is (nil? (font font-variant-id)))))

(t/deftest individual-font-expires-under-marked-team-and-profile
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)]
    (mark-root :profile profile-id)
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (t/is (= {:deleted true} (:result (execute (submit (params path :font-variant))))))
    (t/is (nil? (font font-variant-id)))))

(t/deftest due-team-reason-purges-live-font
  (let [{:keys [team-id font-variant-id] :as path} (make-branch)]
    (mark-root :team team-id)
    (t/is (= {:deleted true} (:result (execute (submit (params path :team))))))
    (t/is (nil? (font font-variant-id)))))

(t/deftest team-reason-purges-a-font-in-an-expired-shared-team-with-a-marked-owner
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)
        other                                               (:id (th/create-profile* 2))]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id other})
    (mark-root :profile other)
    (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id profile-id})
    (mark-root :team team-id)
    (t/is (= {:deleted true} (:result (execute (submit (params path :team))))))
    (t/is (nil? (font font-variant-id)))))

(t/deftest individual-font-root-expires-under-an-expired-shared-team-with-a-marked-owner
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)
        other                                               (:id (th/create-profile* 2))]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id other})
    (mark-root :profile profile-id)
    (mark-root :team team-id)
    (mark-root :team-font-variant font-variant-id)
    (t/is (= {:deleted true} (:result (execute (submit (params path :font-variant))))))
    (t/is (nil? (font font-variant-id)))))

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

(t/deftest due-profile-root-allows-independent-font-expiry
  (let [{:keys [team-id font-variant-id]} (make-profile-root)]
    (t/is (= {:admitted 1} (th/run-task! :purge-team-font-scheduler {})))
    (let [job (th/db-get :job {:name "purge-team-font" :status "new"})]
      (t/is (= {:deleted true} (:result (execute (:id job))))))
    (t/is (nil? (font font-variant-id)))
    (t/is (some? (th/db-get :team {:id team-id} {::db/remove-deleted false})))))

(t/deftest shared-live-team-is-not-claimed-by-deleted-profile
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)
        other (th/create-profile* 2)]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id other) :is-owner true})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (mark-root :profile profile-id)
    (t/is (= {:deleted true} (:result (execute (submit (params path :font-variant))))))
    (t/is (nil? (font font-variant-id)))
    (t/is (some? (th/db-get :team {:id team-id})))))

(t/deftest marked-default-team-allows-individual-font-expiry
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :profile {:default-team-id team-id} {:id profile-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (t/is (= {:deleted true} (:result (execute (submit (params path :font-variant))))))
    (t/is (nil? (font font-variant-id)))))

(t/deftest team-reason-still-defers-a-font-when-the-team-is-a-default
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)
        other                                               (:id (th/create-profile* 2))
        blob                                                (:id (sto/put-object! (::sto/storage th/*system*)
                                                                                  {::sto/content (sto/content "blocked font")
                                                                                   :content-type "application/octet-stream"
                                                                                   :bucket "team-font-variant"}))]
    (th/db-update! :team-font-variant {:ttf-file-id blob} {:id font-variant-id})
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id other})
    (mark-root :team team-id)
    (mark-root :profile profile-id)
    (let [job (submit (params path :team))]
      (th/db-update! :profile {:default-team-id team-id} {:id other})
      (let [{:keys [status error]} (execute job)]
        (t/is (= "retry" status))
        (t/is (= :team-font-purge-blocked (:code error)))))
    (t/is (= team-id (:default-team-id (th/db-get :profile {:id other}))))
    (t/is (= blob (:ttf-file-id (font font-variant-id))))
    (t/is (nil? (:touched-at (th/db-get :storage-object {:id blob}))))))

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

(t/deftest future-team-with-marked-sole-owner-allows-independent-font-expiry
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)]
    (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id profile-id})
    (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id team-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (t/is (= {:deleted true} (:result (execute (submit (params path :font-variant))))))
    (t/is (nil? (font font-variant-id)))))

(t/deftest due-team-authorizes-future-font
  (let [{:keys [team-id font-variant-id] :as path} (make-branch)]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-future "1h")} {:id font-variant-id})
    (t/is (= {:deleted true} (:result (execute (submit (params path :team))))))
    (t/is (nil? (font font-variant-id)))))

(t/deftest independent-font-in-marked-team-ignores-owner-lock
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (let [job (submit (params path :font-variant))]
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/exec-one! cfg ["SELECT id FROM profile WHERE id = ? FOR UPDATE" profile-id])
                    (t/is (= {:deleted true} (:result (execute job))))))
      (t/is (nil? (font font-variant-id))))))

(t/deftest team-root-rechecks-deadline
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)
        other                                               (:id (th/create-profile* 2))
        input                                               (params path :team)]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id other})
    (mark-root :profile profile-id)
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (let [queued-before-restore   (submit input)
          queued-before-redelete  (submit input)]
      (th/db-update! :team {:deleted-at nil} {:id team-id})
      (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id team-id})
      (t/is (= {:deleted false} (:result (execute queued-before-restore))))
      (t/is (some? (font font-variant-id)))
      (th/db-update! :team {:deleted-at (ct/in-past "30m")} {:id team-id})
      (t/is (= {:deleted true} (:result (execute queued-before-redelete))))
      (t/is (nil? (font font-variant-id))))))

(t/deftest profile-root-does-not-authorize-a-team-with-another-owner
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)
        other (th/create-profile* 2)
        input (params path :profile)]
    (mark-root :profile profile-id)
    (mark-root :team team-id)
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id other) :is-owner true})
    (t/is (= {:deleted false} (:result (execute (submit input)))))
    (db/delete! th/*system* :team-profile-rel {:team-id team-id :profile-id (:id other)})
    (t/is (= {:deleted true} (:result (execute (submit input)))))
    (t/is (nil? (font font-variant-id)))))

(t/deftest individual-expires-in-shared-team-with-due-sole-owner
  (let [{:keys [profile-id team-id font-variant-id] :as path} (make-branch)
        other (th/create-profile* 2)
        input (params path :font-variant)]
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (mark-root :profile profile-id)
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

(t/deftest individual-expiry-ignores-owner-lock
  (let [{:keys [profile-id font-variant-id] :as path} (make-branch)]
    (th/db-update! :team-font-variant {:deleted-at (ct/in-past "1h")} {:id font-variant-id})
    (let [job (submit (params path :font-variant))]
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/exec-one! cfg ["SELECT id FROM profile WHERE id = ? FOR UPDATE" profile-id])
                    (t/is (= {:deleted true} (:result (execute job))))))
      (t/is (nil? (font font-variant-id))))))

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
