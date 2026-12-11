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
   [app.features.deletion-model :as model]
   [app.jobs :as jobs]
   [app.storage :as storage]
   [app.tasks.purge-queue :as queue]
   [app.worker.runner :as runner]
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
                (db/update! cfg :profile {:deleted-at (ct/in-past "1h")} {:id id})
                (model/record cfg :profile id))))

(defn- execute-job
  [job]
  (#'runner/execute-job th/*system* job))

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
      (th/run-task! :font-variant-purge-scheduler {})
      (let [job (first (get-jobs))]
        (t/is (some? job))
        (when job
          (t/is (= font-id (:font-variant-id (get-params job))))
          (t/is (= {:deleted true} (:result (execute-job job))))))
      (t/is (nil? (get-font font-id)))
      (t/is (some? (th/db-get :team {:id team-id}))))))

(t/deftest sole-owner-profile-marker-defers-font-discovery
  (let [{:keys [font-id]} (make-marked-owner-team false)]
    (with-redefs [cf/flags #{}]
      (th/run-task! :font-variant-purge-scheduler {})
      (t/is (empty? (get-jobs)))
      (t/is (some? (get-font font-id))))))

(t/deftest shared-marked-team-remains-protected
  (let [{:keys [team-id font-id]} (make-marked-owner-team true)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/update! cfg :team {:deleted-at (ct/in-future "1h")} {:id team-id})
                  (model/record cfg :team team-id)))
    (with-redefs [cf/flags #{}]
      (th/run-task! :font-variant-purge-scheduler {})
      (t/is (empty? (get-jobs)))
      (t/is (some? (get-font font-id))))))

(t/deftest shared-team-becoming-sole-owned-before-execution-is-rechecked
  (let [{:keys [owner-id team-id font-id]} (make-marked-owner-team true)]
    (with-redefs [cf/flags #{}]
      (th/run-task! :font-variant-purge-scheduler {})
      (let [job (first (get-jobs))]
        (t/is (some? job))
        (when job
          (th/db-exec! ["DELETE FROM team_profile_rel WHERE team_id = ? AND profile_id <> ?" team-id owner-id])
          (t/is (= {:deleted false} (:result (execute-job job)))))
        (t/is (some? (get-font font-id)))))))

(t/deftest restored-profile-marker-is-rechecked-at-execution
  (let [{:keys [owner-id team-id font-id]} (make-marked-owner-team true)]
    (with-redefs [cf/flags #{}]
      (th/run-task! :font-variant-purge-scheduler {})
      (let [job (first (get-jobs))]
        (t/is (some? job))
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (db/update! cfg :profile {:deleted-at nil} {:id owner-id})
                      (model/forget cfg :profile owner-id)
                      (db/exec! cfg ["DELETE FROM team_profile_rel WHERE team_id = ? AND profile_id <> ?" team-id owner-id])))
        (when job
          (t/is (= {:deleted true} (:result (execute-job job)))))
        (t/is (nil? (get-font font-id)))))))

(t/deftest shared-owner-lock-conflict-retries-the-enqueued-job
  (let [{:keys [owner-id font-id]} (make-marked-owner-team true)]
    (with-redefs [cf/flags #{}]
      (th/run-task! :font-variant-purge-scheduler {})
      (let [job (first (get-jobs))]
        (t/is (some? job))
        (when job
          (db/tx-run! th/*system*
                      (fn [cfg]
                        (db/exec-one! cfg ["SELECT id FROM profile WHERE id = ? FOR UPDATE" owner-id])
                        (t/is (= "retry" (:status (execute-job job))))))
          (t/is (some? (get-font font-id))))))))

(defn- scan
  []
  (th/run-task! :font-variant-purge-scheduler {:chunk-size 2}))

(defn- ordered-id
  [n]
  (java.util.UUID/fromString (format "00000000-0000-0000-0000-%012x" n)))

(defn- get-cursor
  []
  (th/db-get :purge-discovery-cursor {:object-type (str "objects-gc-font-variant:" (cf/get :tenant))}))

(t/deftest failed-earlier-jobs-do-not-starve-later-fonts-after-restart
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        ids     (mapv #(create-font team-id (ct/in-past "1h") (ordered-id %))
                      (range 1 35))
        later   (peek ids)]
    (with-redefs [cf/flags #{}]
      (scan)
      (t/is (= 32 (count (get-jobs))))
      (t/is (not-any? #(= later (:font-variant-id (get-params %))) (get-jobs)))
      (t/is (= (ordered-id 32) (:after-id (get-cursor))))
      ;; A full queue must not move the persisted cursor past unvisited rows.
      (scan)
      (t/is (= 32 (count (get-jobs))))
      (t/is (= (ordered-id 32) (:after-id (get-cursor))))
      ;; Simulate failed jobs and a fresh invocation with no in-memory cursor.
      (doseq [job (get-jobs)]
        (th/db-update! :job {:status "failed"} {:id (:id job)}))
      (scan)
      (t/is (some #(= later (:font-variant-id (get-params %))) (get-jobs)))
      (t/is (every? get-font ids)))))

(t/deftest locked-backlog-is-bounded-and-wraps-for-retry
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        ids     (mapv #(create-font team-id (ct/in-past "1h") (ordered-id %))
                      (range 1 131))]
    (with-redefs [cf/flags #{}]
      (db/tx-run! th/*system*
                  (fn [{:keys [::db/conn]}]
                    (db/exec! conn ["SELECT id FROM team_font_variant WHERE team_id = ? FOR UPDATE" team-id])
                    (scan)
                    (t/is (empty? (get-jobs)))
                    (t/is (= (ordered-id 128) (:after-id (get-cursor))))
                    (scan)
                    (t/is (empty? (get-jobs)))
                    (t/is (nil? (:after-id (get-cursor))))))
      (scan)
      (t/is (= 32 (count (get-jobs))))
      (t/is (some #(= (first ids) (:font-variant-id (get-params %))) (get-jobs))))))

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

(t/deftest queue-capacity-leaves-font-for-next-run
  (let [profile (th/create-profile* 1)
        id      (create-font (:default-team-id profile) (ct/in-past "1h"))]
    (with-redefs [queue/get-free-slots (constantly 0)]
      (scan))
    (t/is (some? (get-font id)))
    (t/is (empty? (get-jobs)))
    (scan)
    (t/is (= id (:font-variant-id (get-params (first (get-jobs))))))))

(t/deftest shared-purge-capacity-is-enforced
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        id      (create-font team-id (ct/in-past "1h"))]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn] :as cfg}]
                  (queue/get-free-slots conn (cf/get :tenant))
                  (dotimes [_ 32]
                    (let [other (uuid/next)]
                      (queue/submit-hierarchy cfg :team-font-variant other
                                              {:team-id team-id :font-variant-id other
                                               :generation (uuid/next)})))))
    (scan)
    (t/is (= 32 (count (get-jobs))))
    (t/is (some? (get-font id)))
    (th/db-update! :job {:status "failed"} {:id (:id (first (get-jobs)))})
    (scan)
    (t/is (= 33 (count (get-jobs))))
    (t/is (some #(= id (:font-variant-id (get-params %))) (get-jobs)))))

(t/deftest failed-admission-is-retried-on-next-run
  (let [profile (th/create-profile* 1)
        id      (create-font (:default-team-id profile) (ct/in-past "1h"))]
    (with-redefs [queue/submit-hierarchy (fn [& _] (throw (ex-info "admission failed" {})))]
      (scan))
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

(t/deftest locked-font-is-retried-on-the-next-scan
  (let [profile (th/create-profile* 1)
        id      (create-font (:default-team-id profile) (ct/in-past "1h"))]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/exec-one! conn ["SELECT id FROM team_font_variant WHERE id = ? FOR UPDATE" id])
                  (scan)
                  (t/is (empty? (get-jobs)))))
    (scan)
    (t/is (= id (:font-variant-id (get-params (first (get-jobs))))))))

(t/deftest legacy-active-font-job-blocks-individual-discovery
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        id      (create-font team-id (ct/in-past "1h"))
        legacy  {:team-id team-id :font-variant-id id :generation (uuid/next)}]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn] :as cfg}]
                  (queue/get-free-slots conn (cf/get :tenant))
                  (queue/submit-hierarchy cfg :team-font-variant id legacy)))
    (scan)
    (t/is (= [legacy] (mapv get-params (get-jobs))))
    (t/is (some? (get-font id)))))

(t/deftest individual-job-blocks-legacy-font-submission
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        id      (create-font team-id (ct/in-past "1h"))]
    (scan)
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn] :as cfg}]
                  (queue/get-free-slots conn (cf/get :tenant))
                  (t/is (nil? (queue/submit-hierarchy cfg :team-font-variant id
                                                      {:team-id team-id :font-variant-id id
                                                       :generation (uuid/next)})))))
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
        result  (th/run-task! :font-variant-purge-scheduler {})]
    (t/is (= {:admitted 1} result))
    (t/is (some? (get-font id)))
    (t/is (nil? (:touched-at (th/db-get :storage-object {:id (:id blob)}))))
    (t/is (= id (:font-variant-id (get-params (first (get-jobs))))))))
