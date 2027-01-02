;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.objects-gc-shared-profile-test
  (:require
   [app.common.time :as ct]
   [app.db :as db]
   [app.features.file-changes :as fchanges]
   [app.jobs :as jobs]
   [app.storage :as sto]
   [backend-tests.helpers :as th]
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
                                         ::jobs/queue :maintenance
                                         ::jobs/params params})]
    (th/execute-job th/*system* (th/db-get :job {:id job-id}))))

(defn- independent-params
  [object id]
  {(case object :file :file-id :project :project-id) id
   :deletion-source {:type object :id id}})

(defn- profile-params
  [{:keys [owner team project]} object id]
  (cond-> {:team-id (:id team)
           :project-id (if (= object :project) id (:id project))
           :deletion-source {:type :profile :id (:id owner)}}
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
    (t/is (= {:processed 1} (th/run-task! :purge-file-assets)))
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
    (t/is (= {:processed 1} (th/run-task! :purge-file-assets)))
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

(t/deftest snapshots-still-expire-after-the-last-other-participant-leaves
  (let [{:keys [team other] :as ctx} (create-context true)
        file-id (:id (create-file ctx 1))
        earlier (:id (th/insert-history {:file-id file-id :revn 1 :kind fchanges/snapshot-kind
                                         :deleted-at (ct/in-past "1h")}))
        later   (:id (th/insert-history {:file-id file-id :revn 2 :kind fchanges/snapshot-kind
                                         :deleted-at (ct/in-future "1h")}))]
    (mark-owner ctx)
    (th/run-task! :purge-file-snapshots)
    (t/is (nil? (th/db-get :file-change {:file-id file-id :id earlier} {::db/remove-deleted false})))
    (t/is (some? (th/db-get :file-change {:file-id file-id :id later} {::db/remove-deleted false})))
    (db/delete! th/*system* :team-profile-rel
                {:team-id (:id team) :profile-id (:id other)})
    (th/db-update! :file-change {:deleted-at (ct/in-past "1h")} {:file-id file-id :id later})
    (th/run-task! :purge-file-snapshots)
    (t/is (nil? (th/db-get :file-change {:file-id file-id :id later} {::db/remove-deleted false})))))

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
