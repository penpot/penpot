;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.font-gc-discovery-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.storage :as storage]
   [app.tasks.purge-queue :as queue]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- create-font
  ([team-id deadline]
   (create-font team-id deadline (uuid/next)))
  ([team-id deadline id]
   (:id (th/db-insert! :team-font-variant
                       {:id id :team-id team-id :font-id (uuid/next)
                        :font-family "Fixture" :font-weight 400 :font-style "normal"
                        :deleted-at deadline}))))

(defn- get-font
  [id]
  (th/db-get :team-font-variant {:id id} {::db/remove-deleted false}))

(defn- get-jobs
  []
  (th/db-query :job {:name "purge-team-font-variant"}))

(defn- get-params
  [job]
  (jobs/decode-params (jobs/get-job-def (jobs/get-defs th/*system*) :purge-team-font-variant)
                      (:params job)))

(defn- mark-profile
  [id]
  (db/tx-run! th/*system*
              (fn [cfg]
                (db/update! cfg :profile {:deleted-at (ct/in-past "1h")} {:id id}))))

(defn- execute-job
  [job]
  (th/execute-job th/*system* job))

(defn- scan
  []
  (th/run-task! :purge-team-font-variant-scheduler))

(defn- make-marked-owner-team
  [shared]
  (let [owner   (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id owner)}))
        font-id (create-font team-id (ct/in-past "1h"))]
    (when shared
      (let [other (th/create-profile* 2)]
        (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id other) :is-owner false})))
    (mark-profile (:id owner))
    {:owner-id (:id owner) :team-id team-id :font-id font-id}))

(t/deftest shared-team-font-expires-with-a-marked-owner
  (let [{:keys [team-id font-id]} (make-marked-owner-team true)]
    (with-redefs [cf/flags #{}]
      (scan)
      (let [job (first (get-jobs))]
        (t/is (some? job))
        (when job
          (t/is (= font-id (:font-variant-id (get-params job))))
          (t/is (= {:deleted true} (:result (execute-job job))))))
      (t/is (nil? (get-font font-id)))
      (t/is (some? (th/db-get :team {:id team-id}))))))

(t/deftest deleted-sole-owner-defers-font-discovery
  (let [{:keys [font-id]} (make-marked-owner-team false)]
    (with-redefs [cf/flags #{}]
      (scan)
      (t/is (empty? (get-jobs)))
      (t/is (some? (get-font font-id))))))

(t/deftest expired-font-in-shared-team-with-future-deadline-expires
  (let [{:keys [team-id font-id]} (make-marked-owner-team true)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/update! cfg :team {:deleted-at (ct/in-future "1h")} {:id team-id})))
    (with-redefs [cf/flags #{}]
      (scan)
      (let [job (first (get-jobs))]
        (t/is (some? job))
        (when job
          (t/is (= font-id (:font-variant-id (get-params job))))
          (t/is (= {:deleted true} (:result (execute-job job))))))
      (t/is (nil? (get-font font-id)))
      (t/is (some? (:deleted-at (th/db-get :team {:id team-id} {::db/remove-deleted false})))))))

(t/deftest shared-team-becoming-sole-owned-before-execution-is-rechecked
  (let [{:keys [owner-id team-id font-id]} (make-marked-owner-team true)]
    (with-redefs [cf/flags #{}]
      (scan)
      (let [job (first (get-jobs))]
        (t/is (some? job))
        (when job
          (th/db-exec! ["DELETE FROM team_profile_rel WHERE team_id = ? AND profile_id <> ?" team-id owner-id])
          (t/is (= {:deleted false} (:result (execute-job job)))))
        (t/is (some? (get-font font-id)))))))

(t/deftest restored-profile-is-rechecked-at-execution
  (let [{:keys [owner-id team-id font-id]} (make-marked-owner-team true)]
    (with-redefs [cf/flags #{}]
      (scan)
      (let [job (first (get-jobs))]
        (t/is (some? job))
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (db/update! cfg :profile {:deleted-at nil} {:id owner-id})
                      (db/exec! cfg ["DELETE FROM team_profile_rel WHERE team_id = ? AND profile_id <> ?" team-id owner-id])))
        (when job
          (t/is (= {:deleted true} (:result (execute-job job)))))
        (t/is (nil? (get-font font-id)))))))

(t/deftest shared-owner-lock-conflict-retries-the-enqueued-job
  (let [{:keys [owner-id font-id]} (make-marked-owner-team true)]
    (with-redefs [cf/flags #{}]
      (scan)
      (let [job (first (get-jobs))]
        (t/is (some? job))
        (when job
          (db/tx-run! th/*system*
                      (fn [cfg]
                        (db/exec-one! cfg ["SELECT id FROM profile WHERE id = ? FOR UPDATE" owner-id])
                        (t/is (= "retry" (:status (execute-job job))))))
          (t/is (some? (get-font font-id))))))))

(t/deftest one-pass-admits-more-than-the-previous-daily-budget
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        ids     (set (repeatedly 130 #(create-font team-id (ct/in-past "1h"))))]
    (with-redefs [cf/flags #{}]
      (t/is (= {:admitted 130} (scan)))
      (t/is (= ids (into #{} (map (comp :font-variant-id get-params)) (get-jobs))))
      (t/is (= {:admitted 0} (scan)))
      (t/is (every? get-font ids)))))

(t/deftest expired-font-is-enqueued-not-deleted-with-flags-off
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        due     (create-font team-id (ct/in-past "1h"))
        live    (create-font team-id nil)
        future  (create-font team-id (ct/in-future "1h"))]
    (with-redefs [cf/flags (disj cf/flags :root-only-deletion :team-purge-jobs
                                 :project-purge-jobs :file-purge-jobs :deletion-generations)]
      (t/is (= {:admitted 1} (scan)))
      (t/is (every? get-font [due live future]))
      (t/is (= [{:team-id team-id :font-variant-id due
                 :reason {:version 1 :root {:type :font-variant :id due}}}]
               (mapv get-params (get-jobs))))
      (scan)
      (t/is (= 1 (count (get-jobs)))))))

(t/deftest failed-admission-is-retried-on-next-run
  (let [profile (th/create-profile* 1)
        id      (create-font (:default-team-id profile) (ct/in-past "1h"))]
    (with-redefs [queue/submit-hierarchy (fn [& _] (throw (ex-info "admission failed" {})))]
      (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"admission failed" (scan))))
    (t/is (some? (get-font id)))
    (t/is (empty? (get-jobs)))
    (scan)
    (t/is (= id (:font-variant-id (get-params (first (get-jobs))))))))

(t/deftest terminal-job-does-not-prevent-a-retry
  (let [profile (th/create-profile* 1)
        id      (create-font (:default-team-id profile) (ct/in-past "1h"))]
    (scan)
    (th/db-update! :job {:status "failed"} {:id (:id (first (get-jobs)))})
    (scan)
    (t/is (= 2 (count (get-jobs))))
    (t/is (some? (get-font id)))))

(t/deftest locked-font-is-admitted-but-the-worker-must-retry
  (let [profile (th/create-profile* 1)
        id      (create-font (:default-team-id profile) (ct/in-past "1h"))]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/exec-one! conn ["SELECT id FROM team_font_variant WHERE id = ? FOR UPDATE" id])
                  (t/is (= {:admitted 1} (scan)))
                  (t/is (= "retry" (:status (execute-job (first (get-jobs))))))))
    (let [job (first (get-jobs))]
      (t/is (= id (:font-variant-id (get-params job))))
      (th/db-update! :job {:scheduled-at (ct/in-past "1s")} {:id (:id job)})
      (t/is (= {:deleted true} (:result (execute-job job)))))))

(t/deftest legacy-active-font-job-blocks-individual-discovery
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        id      (create-font team-id (ct/in-past "1h"))
        legacy  {:team-id team-id :font-variant-id id :generation (uuid/next)}]
    (queue/submit-hierarchy th/*system* :team-font-variant id legacy)
    (scan)
    (t/is (= [legacy] (mapv get-params (get-jobs))))
    (t/is (some? (get-font id)))))

(t/deftest individual-job-blocks-legacy-font-submission
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        id      (create-font team-id (ct/in-past "1h"))]
    (scan)
    (t/is (nil? (queue/submit-hierarchy th/*system* :team-font-variant id
                                        {:team-id team-id :font-variant-id id
                                         :generation (uuid/next)})))
    (t/is (= 1 (count (get-jobs))))))

(t/deftest legacy-marked-team-without-order-does-not-lose-font-work
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 2 {:profile-id (:id profile)}))
        id      (create-font team-id (ct/in-past "1h"))]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (with-redefs [cf/flags (disj cf/flags :team-purge-jobs :deletion-generations)]
      (scan))
    (t/is (some? (get-font id)))
    (t/is (= id (:font-variant-id (get-params (first (get-jobs))))))))

(t/deftest font-discovery-enqueues-without-deleting-or-releasing-storage
  (let [profile (th/create-profile* 1)
        id      (create-font (:default-team-id profile) (ct/in-past "1h"))
        blob    (storage/put-object! (::storage/storage th/*system*)
                                     {::storage/content (storage/content "font")
                                      :content-type "application/octet-stream"
                                      :bucket "team-font-variant"})
        _       (th/db-update! :team-font-variant {:ttf-file-id (:id blob)} {:id id})
        result  (scan)]
    (t/is (= {:admitted 1} result))
    (t/is (some? (get-font id)))
    (t/is (nil? (:touched-at (th/db-get :storage-object {:id (:id blob)}))))
    (t/is (= id (:font-variant-id (get-params (first (get-jobs))))))))
