;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.team-purge-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.main :as main]
   [app.storage :as sto]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- purge-flags
  []
  (conj cf/flags :file-purge-jobs :project-purge-jobs :team-purge-jobs :deletion-generations :preserve-deleted-libraries))

(defn- get-row
  [table id]
  (th/db-get table {:id id} {::db/remove-deleted false}))

(defn- get-pending
  [job-name]
  (th/db-query :job {:name (name job-name) :status "new"}))

(defn- execute
  [job & {:keys [make-due]}]
  (when make-due
    ;; Discovery uses the fixed application clock, unlike the claim.
    (th/db-exec! ["UPDATE job SET scheduled_at = clock_timestamp() WHERE id = ?" (:id job)]))
  (th/execute-job th/*system* job))

(defn- run-next
  [job-name & {:keys [make-due]}]
  (let [[job :as pending] (get-pending job-name)]
    (t/is (= 1 (count pending)))
    (execute job :make-due make-due)))

(defn- mark
  [object id deadline]
  (th/db-update! object {:deleted-at deadline} {:id id}))

(defn- create-font
  [team-id props]
  (:id (th/db-insert! :team-font-variant
                      (merge {:id (uuid/next)
                              :team-id team-id
                              :font-id (uuid/next)
                              :font-family "Fixture"
                              :font-weight 400
                              :font-style "normal"}
                             props))))

(defn- put-blob
  [bucket content]
  (:id (sto/put-object! (::sto/storage th/*system*) {::sto/content (sto/content content)
                                                     :content-type "application/octet-stream"
                                                     :bucket bucket})))

(defn- scan-teams
  []
  (th/run-task! :purge-team-scheduler {}))

(t/deftest a-team-purge-is-not-opt-in
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))]
    (with-redefs [cf/flags (disj (purge-flags) :team-purge-jobs)]
      (mark :team team-id (ct/in-past "1h"))
      (t/is (some #(= :purge-team-scheduler (:job %)) (main/worker-cron-entries)))
      (t/is (= {:admitted 1} (scan-teams)))
      (t/is (= {:deleted false} (th/run-legacy-purge :team team-id)))
      (t/is (some? (get-row :team team-id))))))

(t/deftest team-purge-deletes-projects-and-fonts-in-separate-jobs
  (let [profile    (th/create-profile* 1)
        team       (th/create-team* 1 {:profile-id (:id profile)})
        team-id    (:id team)
        project-id (:default-project-id team)
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))
        blob       (put-blob "team-font-variant" "shared font")
        photo      (put-blob "profile" "team photo")
        font-id    (create-font team-id {:ttf-file-id blob})
        shared     (create-font (:default-team-id profile) {:ttf-file-id blob})
        expired    (create-font (:default-team-id profile) {:deleted-at (ct/in-past "1h")})
        events     (atom [])]
    (th/db-update! :team {:photo-id photo} {:id team-id})
    (th/with-audit-config (conj (purge-flags) :nexus)
      [audit/submit (fn [_ event] (swap! events conj event))]
      (mark :project project-id (ct/in-future "1h"))
      (mark :team team-id (ct/in-past "1h"))
      (th/db-update! :team-font-variant {:deleted-at nil} {:id font-id})
      (th/db-update! :file {:deleted-at nil} {:id file-id})
      (t/is (= {:admitted 1} (th/run-task! :purge-team-font-variant-scheduler)))
      (t/is (some? (get-row :team-font-variant expired)))
      (t/is (= {:deleted true} (:result (run-next :purge-team-font-variant))))
      (t/is (nil? (get-row :team-font-variant expired)))
      (t/is (some? (get-row :team-font-variant font-id)))
      (t/is (some? (get-row :project project-id)))
      (t/is (some #(= :purge-team-scheduler (:job %)) (main/worker-cron-entries)))
      (t/is (= {:admitted 1} (scan-teams)))
      (let [team-job (run-next :purge-team)]
        (t/is (= "retry" (:status team-job)))
        (t/is (= {:deleted true} (:result (run-next :purge-team-font-variant))))
        (t/is (some? (:touched-at (get-row :storage-object blob))))
        (t/is (nil? (:touched-at (get-row :storage-object photo))))
        (let [project-job (run-next :purge-project)]
          (t/is (= "retry" (:status project-job)))
          (t/is (= {:deleted true} (:result (run-next :purge-file))))
          (t/is (some? (get-row :project project-id)))
          (t/is (some? (get-row :team team-id)))
          (t/is (= {:admitted 0} (scan-teams)))
          (t/is (= {:deleted true} (:result (execute project-job :make-due true)))))
        (t/is (not-any? #(get-in % [:props :objects :team-ids]) (filter #(= "hard-delete-objects" (:name %)) @events)))
        (t/is (= {:deleted true} (:result (execute team-job :make-due true)))))
      (t/is (nil? (get-row :team team-id)))
      (t/is (some? (:touched-at (get-row :storage-object photo))))
      (t/is (= [[team-id]] (keep #(get-in % [:props :objects :team-ids]) (filter #(= "hard-delete-objects" (:name %)) @events))))
      (binding [ct/*clock* (ct/fixed-clock (ct/in-future "3h"))]
        (th/run-task! :storage-gc-touched {}))
      (t/is (some? (get-row :team-font-variant shared)))
      (t/is (nil? (:deleted-at (get-row :storage-object blob)))))))

(t/deftest root-only-team-purges-unmarked-font-and-keeps-shared-blob
  (let [profile (th/create-profile* 1)
        team (th/create-team* 1 {:profile-id (:id profile)})
        team-id (:id team)
        project-id (:default-project-id team)
        blob (put-blob "team-font-variant" "root-only shared font")
        font (create-font team-id {:ttf-file-id blob})
        shared (create-font (:default-team-id profile) {:ttf-file-id blob})
        input {:team-id team-id :reason {:version 1 :root {:type :team :id team-id}}}]
    (th/db-force-delete :project {:id project-id})
    (mark :team team-id (ct/in-past "1h"))
    (with-redefs [cf/flags (purge-flags)]
      (jobs/submit th/*system* {::jobs/name :purge-team ::jobs/queue :purge
                                ::jobs/replay-safe true ::jobs/params input})
      (let [parent (run-next :purge-team)]
        (t/is (= "retry" (:status parent)))
        (t/is (nil? (:deleted-at (get-row :team-font-variant font))))
        (t/is (= {:deleted true} (:result (run-next :purge-team-font-variant))))
        (t/is (nil? (get-row :team-font-variant font)))
        (t/is (= {:deleted true} (:result (execute parent :make-due true)))))
      (jobs/submit th/*system* {::jobs/name :purge-team ::jobs/queue :purge ::jobs/params input})
      (t/is (= {:deleted false} (:result (run-next :purge-team))))
      (binding [ct/*clock* (ct/fixed-clock (ct/in-future "3h"))]
        (th/run-task! :storage-gc-touched {}))
      (t/is (some? (get-row :team-font-variant shared)))
      (t/is (nil? (:deleted-at (get-row :storage-object blob)))))))

(t/deftest font-discovery-allows-expiry-before-a-future-team-deadline
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))
        old     (ct/in-past "1h")
        font    (create-font team-id {:deleted-at old})]
    (with-redefs [cf/flags (purge-flags)]
      (mark :team team-id (ct/in-future "1h"))
      (t/is (= {:admitted 1} (th/run-task! :purge-team-font-variant-scheduler)))
      (t/is (= {:deleted true} (:result (run-next :purge-team-font-variant))))
      (t/is (nil? (get-row :team-font-variant font)))
      (t/is (= {:admitted 0} (scan-teams))))))

(t/deftest a-team-purge-does-not-start-with-a-referenced-personal-default
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 1 {:profile-id (:id profile)})
        team-id (:id team)
        font    (create-font team-id {})
        old     (ct/in-past "1h")]
    (with-redefs [cf/flags (purge-flags)]
      (mark :team team-id old)
      (th/db-update! :profile {:default-project-id (:default-project-id team)} {:id (:id profile)})
      (t/is (= {:admitted 1} (scan-teams)))
      (let [{:keys [status error]} (run-next :purge-team)]
        (t/is (= "retry" status))
        (t/is (= :team-purge-blocked (:code error))))
      (t/is (empty? (get-pending :purge-project)))
      (t/is (empty? (get-pending :purge-team-font-variant)))
      (t/is (some? (get-row :team-font-variant font))))))

(t/deftest a-team-font-job-cannot-delete-after-team-restore
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))
        blob    (put-blob "team-font-variant" "font to retain")
        font    (create-font team-id {:ttf-file-id blob})
        old     (ct/in-past "1h")]
    (with-redefs [cf/flags (purge-flags)]
      (mark :team team-id old)
      (scan-teams)
      (run-next :purge-team)
      (mark :team team-id nil)
      (t/is (= {:deleted false} (:result (run-next :purge-team-font-variant))))
      (t/is (some? (get-row :team-font-variant font)))
      (t/is (nil? (:touched-at (get-row :storage-object blob)))))))

(t/deftest an-account-rooted-team-is-purged-before-the-profile
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        font    (create-font team-id {})
        old     (ct/in-past "1h")]
    (with-redefs [cf/flags (purge-flags)]
      (mark :profile (:id profile) old)
      (t/is (= {:admitted 0} (scan-teams)))
      (t/is (= {:deleted false} (th/run-legacy-purge :profile (:id profile))))
      (t/is (= {:deleted false} (th/run-legacy-purge :team team-id)))
      (t/is (some? (get-row :profile (:id profile))))
      (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler {})))
      (let [profile-job (run-next :purge-profile)]
        (t/is (= "retry" (:status profile-job)))
        (t/is (some? (get-row :team team-id)))
        (t/is (some? (get-row :team-font-variant font)))
        (let [team-job (run-next :purge-team)]
          (t/is (= "retry" (:status team-job)))
          (t/is (= {:deleted true} (:result (run-next :purge-team-font-variant))))
          (t/is (nil? (get-row :team-font-variant font)))
          (t/is (= {:deleted true} (:result (run-next :purge-project))))
          (t/is (= {:deleted true} (:result (execute team-job :make-due true)))))
        (t/is (nil? (get-row :team team-id)))
        (t/is (= {:deleted true} (:result (execute profile-job :make-due true)))))
      (t/is (nil? (get-row :profile (:id profile)))))))

(t/deftest a-locked-font-never-counts-as-missing-and-does-not-block-another-team
  (let [profile (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))
        other   (:id (th/create-team* 2 {:profile-id (:id profile)}))
        font    (create-font team-id {})
        old     (ct/in-past "1h")]
    (with-redefs [cf/flags (purge-flags)]
      (mark :team team-id old)
      (mark :team other old)
      (t/is (= {:admitted 2} (scan-teams)))
      (let [parents (get-pending :purge-team)
            target  (some #(when (= (:label %) (str "team:" team-id)) %) parents)]
        (run! execute parents)
        (run! execute (get-pending :purge-project))
        (let [font-job (first (get-pending :purge-team-font-variant))]
          (db/tx-run! th/*system*
                      (fn [cfg]
                        (db/exec-one! cfg ["SELECT id FROM team_font_variant WHERE id = ? FOR UPDATE" font])
                        (t/is (= "retry" (:status (execute font-job))))
                        (run! #(execute % :make-due true) parents)
                        (t/is (nil? (get-row :team other)))
                        (t/is (some? (get-row :team team-id)))
                        (t/is (some? (get-row :team-font-variant font)))))
          (t/is (= {:deleted true} (:result (execute font-job :make-due true)))))
        (t/is (= {:deleted true} (:result (execute target :make-due true)))))
      (t/is (nil? (get-row :team team-id))))))
