;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.objects-gc-shared-profile-test
  (:require
   [app.common.time :as ct]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.storage :as sto]
   [app.tasks.legacy-purge :as legacy-purge]
   [backend-tests.helpers :as th]
   [clojure.string :as str]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- create-context
  [shared]
  (let [owner   (th/create-profile* 1)
        other   (when shared (th/create-profile* 2))
        team    (th/create-team* 1 {:profile-id (:id owner)})
        project (th/create-project* 1 {:profile-id (:id owner) :team-id (:id team)})]
    (when other
      (th/db-insert! :team-profile-rel {:team-id (:id team) :profile-id (:id other) :is-owner false}))
    {:owner owner :other other :team team :project project}))

(defn- mark-owner
  [{:keys [owner]}]
  (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id (:id owner)}))

(defn- create-file
  [{:keys [owner project]} i]
  (th/create-file* i {:profile-id (:id owner) :project-id (:id project)}))

(defn- get-row
  [table id]
  (th/db-get table {:id id} {::db/remove-deleted false}))

(defn- run-purge
  [object params]
  (let [job-id (jobs/submit th/*system* {::jobs/name (case object :file :purge-file :project :purge-project)
                                         ::jobs/queue :purge
                                         ::jobs/replay-safe true
                                         ::jobs/params params})]
    (th/execute-job th/*system* (th/db-get :job {:id job-id}))))

(defn- independent-params
  [object id]
  {(case object :file :file-id :project :project-id) id
   :reason {:version 1 :root {:type object :id id}}})

(defn- profile-params
  [{:keys [owner team project]} object id]
  (cond-> {:team-id (:id team)
           :project-id (if (= object :project) id (:id project))
           :reason {:version 1 :root {:type :profile :id (:id owner)}}}
    (= object :file) (assoc :file-id id)))

(defn- create-expired-media
  [file]
  (let [object (sto/put-object! (::sto/storage th/*system*)
                                {::sto/content (sto/content "media")
                                 :content-type "text/plain"
                                 :bucket "file-media-object"})
        media  (th/create-file-media-object* {:file-id (:id file) :media-id (:id object)})]
    (th/db-update! :file-media-object {:deleted-at (ct/in-past "1h")} {:id (:id media)})
    media))

(t/deftest shared-team-independently-marked-file-and-project-expire
  (let [{:keys [owner team] :as ctx} (create-context true)
        file    (create-file ctx 1)
        project (th/create-project* 2 {:profile-id (:id owner) :team-id (:id team)})]
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id (:id file)})
    (th/db-update! :project {:deleted-at (ct/in-past "1h")} {:id (:id project)})
    (mark-owner ctx)
    (t/is (= {:deleted true} (:result (run-purge :file (independent-params :file (:id file))))))
    (t/is (= {:deleted true} (:result (run-purge :project (independent-params :project (:id project))))))
    (t/is (nil? (get-row :file (:id file))))
    (t/is (nil? (get-row :project (:id project))))
    (t/is (some? (:deleted-at (get-row :profile (:id owner)))))))

(t/deftest shared-team-live-file-expired-media-expires
  (let [ctx   (create-context true)
        file  (create-file ctx 1)
        media (create-expired-media file)]
    (mark-owner ctx)
    (t/is (= {:processed 1} (th/run-task! :file-assets-gc)))
    (t/is (some? (get-row :file (:id file))))
    (t/is (nil? (get-row :file-media-object (:id media))))))

(t/deftest expired-media-on-live-path-expires-under-deleted-sole-owner
  (let [{:keys [owner team] :as ctx} (create-context false)
        file    (create-file ctx 1)
        live    (create-file ctx 2)
        media   (create-expired-media live)
        project (th/create-project* 2 {:profile-id (:id owner) :team-id (:id team)})]
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id (:id file)})
    (th/db-update! :project {:deleted-at (ct/in-past "1h")} {:id (:id project)})
    (mark-owner ctx)
    (t/is (= {:processed 1} (th/run-task! :file-assets-gc)))
    (t/is (some? (get-row :file (:id file))))
    (t/is (some? (get-row :project (:id project))))
    (t/is (nil? (get-row :file-media-object (:id media))))
    (t/is (= {:deleted true} (:result (run-purge :file (profile-params ctx :file (:id file))))))
    (t/is (= {:deleted true} (:result (run-purge :project (profile-params ctx :project (:id project))))))
    (t/is (nil? (get-row :file (:id file))))
    (t/is (nil? (get-row :project (:id project))))
    (t/is (some? (get-row :file (:id live))))
    (t/is (nil? (get-row :file-media-object (:id media))))))

(t/deftest shared-team-preserves-future-file-deadline
  (let [ctx  (create-context true)
        file (create-file ctx 1)]
    (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id (:id file)})
    (mark-owner ctx)
    (t/is (= {:deleted false} (:result (run-purge :file (independent-params :file (:id file))))))
    (t/is (some? (:deleted-at (get-row :file (:id file)))))))

(t/deftest shared-team-preserves-default-project-guard
  (let [{:keys [project other] :as ctx} (create-context true)]
    (th/db-update! :profile {:default-project-id (:id project)} {:id (:id other)})
    (th/db-update! :project {:deleted-at (ct/in-past "1h")} {:id (:id project)})
    (mark-owner ctx)
    (t/is (= "retry" (:status (run-purge :project (independent-params :project (:id project))))))
    (t/is (some? (get-row :project (:id project))))))

(t/deftest shared-team-becomes-protected-when-the-last-participant-leaves
  (let [{:keys [team other] :as ctx} (create-context true)
        file (create-file ctx 1)
        id   (:id file)]
    (mark-owner ctx)
    (t/is (empty? (db/tx-run! th/*system*
                              #(legacy-purge/get-root-only-protected-ids % :file [id] true))))
    (db/delete! th/*system* :team-profile-rel
                {:team-id (:id team) :profile-id (:id other)})
    (t/is (= #{id} (db/tx-run! th/*system*
                               #(legacy-purge/get-root-only-protected-ids % :file [id] true))))))

(t/deftest locked-participant-defers-file-until-membership-is-stable
  (let [{:keys [team other] :as ctx} (create-context true)
        file (create-file ctx 1)]
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id (:id file)})
    (mark-owner ctx)
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/exec-one! conn ["SELECT profile_id FROM team_profile_rel
                                       WHERE team_id = ? AND profile_id = ? FOR UPDATE"
                                      (:id team) (:id other)])
                  (t/is (= "retry" (:status (run-purge :file (profile-params ctx :file (:id file))))))
                  (t/is (some? (get-row :file (:id file))))))
    (t/is (= {:deleted false} (:result (run-purge :file (profile-params ctx :file (:id file))))))
    (db/delete! th/*system* :team-profile-rel {:team-id (:id team) :profile-id (:id other)})
    (t/is (= {:deleted true} (:result (run-purge :file (profile-params ctx :file (:id file))))))
    (t/is (nil? (get-row :file (:id file))))))

(t/deftest locked-project-defers-file-until-path-is-stable
  (let [{:keys [project] :as ctx} (create-context true)
        file (create-file ctx 1)]
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id (:id file)})
    (mark-owner ctx)
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/exec-one! conn ["SELECT id FROM project WHERE id = ? FOR UPDATE" (:id project)])
                  (t/is (= "retry" (:status (run-purge :file (independent-params :file (:id file))))))
                  (t/is (some? (get-row :file (:id file))))))
    (t/is (= {:deleted true} (:result (run-purge :file (independent-params :file (:id file))))))
    (t/is (nil? (get-row :file (:id file))))))

(t/deftest removing-last-participant-defers-then-authorizes-profile-purge
  (let [{:keys [team other] :as ctx} (create-context true)
        file (create-file ctx 1)]
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id (:id file)})
    (mark-owner ctx)
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/delete! conn :team-profile-rel {:team-id (:id team) :profile-id (:id other)})
                  (t/is (= "retry" (:status (run-purge :file (profile-params ctx :file (:id file))))))
                  (t/is (some? (get-row :file (:id file))))))
    (t/is (= {:deleted true} (:result (run-purge :file (profile-params ctx :file (:id file))))))
    (t/is (nil? (get-row :file (:id file))))))

(t/deftest participant-cannot-enter-and-leave-during-visibility-check
  (let [{:keys [team] :as ctx} (create-context false)
        other      (th/create-profile* 2)
        file       (create-file ctx 1)
        locked     (promise)
        checked    (promise)
        proceed    (promise)
        finish     (promise)
        observed   (atom false)
        task       (atom nil)
        exec       db/exec!]
    (mark-owner ctx)
    (try
      (with-redefs [db/exec! (fn [& args]
                               (let [result (apply exec args)
                                     sql    (first (second args))]
                                 (when (string? sql)
                                   (cond
                                     (and (str/includes? sql "FOR SHARE OF member NOWAIT")
                                          (compare-and-set! observed false true))
                                     (do (deliver locked true)
                                         (when (= ::timeout (deref proceed 10000 ::timeout))
                                           (throw (ex-info "membership checkpoint timed out" {}))))

                                     (and @observed (str/includes? sql "SELECT f.id AS id FROM file")
                                          (str/includes? sql "owner.deleted_at IS NOT NULL"))
                                     (do (deliver checked true)
                                         (when (= ::timeout (deref finish 10000 ::timeout))
                                           (throw (ex-info "visibility checkpoint timed out" {}))))))
                                 result))]
        (reset! task (future (db/tx-run! th/*system*
                                         #(legacy-purge/get-root-only-protected-ids
                                           % :file [(:id file)] true))))
        (t/is (= true (deref locked 10000 ::timeout)))
        (let [insertion (try
                          (db/tx-run! th/*system*
                                      (fn [{:keys [::db/conn]}]
                                        (db/exec-one! conn ["SET LOCAL lock_timeout = '250ms'"])
                                        (db/insert! conn :team-profile-rel
                                                    {:team-id (:id team) :profile-id (:id other)
                                                     :is-owner false})))
                          :inserted
                          (catch java.sql.SQLException cause
                            (if (= "55P03" (.getSQLState cause))
                              :blocked
                              (throw cause))))]
          (deliver proceed true)
          (t/is (= true (deref checked 10000 ::timeout)))
          (when (= insertion :inserted)
            (db/delete! th/*system* :team-profile-rel
                        {:team-id (:id team) :profile-id (:id other)}))
          (deliver finish true)
          (t/is (= :blocked insertion))))
      (finally
        (deliver proceed true)
        (deliver finish true)
        (when-let [purge @task]
          (let [result (deref purge 10000 ::timeout)]
            (when (= ::timeout result) (future-cancel purge))
            (t/is (= #{(:id file)} result))))))
    (t/is (some? (get-row :file (:id file))))))

(t/deftest moved-file-requires-its-current-profile-purge-path
  (let [{:keys [owner] :as ctx} (create-context true)
        team    (th/create-team* 2 {:profile-id (:id owner)})
        project (th/create-project* 2 {:profile-id (:id owner) :team-id (:id team)})
        file    (create-file ctx 1)]
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id (:id file)})
    (mark-owner ctx)
    (th/db-update! :file {:project-id (:id project)} {:id (:id file)})
    (t/is (= {:deleted false} (:result (run-purge :file (profile-params ctx :file (:id file))))))
    (t/is (some? (get-row :file (:id file))))
    (t/is (= {:deleted true}
             (:result (run-purge :file (profile-params (assoc ctx :team team :project project) :file (:id file))))))
    (t/is (nil? (get-row :file (:id file))))))
