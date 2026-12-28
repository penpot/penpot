;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.file-data-diagnostic-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [backend-tests.helpers :as th]
   [backend-tests.runbook :as runbook]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- create-file
  []
  (let [profile (th/create-profile* 1 {:is-active true})]
    (th/create-file* 1 {:profile-id (:id profile)
                        :project-id (:default-project-id profile)})))

(defn- get-inventory
  [file-id]
  (let [sql (runbook/get-sql "### Historical `file_data` diagnostic"
                             {"<file-id>" (str file-id)})]
    (db/tx-run! (assoc th/*system* ::db/read-only true)
                (fn [cfg]
                  (db/exec! cfg [sql])))))

(defn- get-row
  [rows id]
  (first (filter #(= id (:id %)) rows)))

(t/deftest inventories-payload-classes-and-metadata
  (let [file      (create-file)
        file-id   (:id file)
        snapshot  (uuid/next)
        revision  (uuid/next)
        fragment  (uuid/next)
        unknown   (uuid/next)
        absent    (uuid/next)
        deadline  (ct/inst "2030-01-01T00:00:00Z")
        project   (th/db-get :project {:id (:project-id file)})
        team-id   (:team-id project)]
    (th/db-update! :file {:deleted-at deadline} {:id file-id})
    (th/db-update! :project {:deleted-at deadline} {:id (:id project)})
    (th/db-update! :team {:deleted-at deadline} {:id team-id})
    (th/db-insert! :file-data {:file-id file-id :id snapshot :type "snapshot" :deleted-at deadline})
    (th/db-insert! :file-change {:file-id file-id :id snapshot :kind 1 :revn 1
                                 :label "Version" :deleted-at deadline})
    (th/db-insert! :file-data {:file-id file-id :id revision :type "revision"})
    (th/db-insert! :file-change {:file-id file-id :id revision :kind 2 :revn 2})
    (th/db-update! :file-change {:label "Named revision"} {:file-id file-id :id revision})
    (th/db-insert! :file-data {:file-id file-id :id fragment :type "fragment"})
    (th/db-insert! :file-data {:file-id file-id :id unknown :type "future"})
    (th/db-insert! :file-data {:file-id file-id :id absent :type "snapshot"})
    (let [rows (get-inventory file-id)
          main (get-row rows file-id)
          snap (get-row rows snapshot)
          rev  (get-row rows revision)]
      (t/is (= "main" (:data-class main)))
      (t/is (= "snapshot" (:data-class snap) (:change-class snap)))
      (t/is (= "revision" (:data-class rev) (:change-class rev)))
      (t/is (= "fragment" (:data-class (get-row rows fragment))))
      (t/is (= "absent" (:change-class (get-row rows fragment))))
      (t/is (= "unknown" (:data-class (get-row rows unknown))))
      (t/is (= "absent" (:change-class (get-row rows absent))))
      (t/is (false? (:change-row-present (get-row rows absent))))
      (t/is (true? (:data-row-present snap)))
      (t/is (true? (:change-row-present snap)))
      (t/is (some? (:data-created-at snap)))
      (t/is (some? (:change-created-at snap)))
      (t/is (= deadline (:data-deleted-at snap) (:change-deleted-at snap)
               (:file-deleted-at snap) (:project-deleted-at snap) (:team-deleted-at snap)))
      (t/is (= (:id project) (:project-id snap)))
      (t/is (= team-id (:team-id snap))))))

(th/deftest-before-payload-fk inventories-inline-snapshots-and-legacy-revisions-without-payload-rows
  (let [file     (create-file)
        file-id  (:id file)
        snapshot (uuid/next)
        revision (uuid/next)
        unlabeled (uuid/next)]
    (th/db-insert! :file-change {:file-id file-id :id snapshot :kind 1 :revn 1
                                 :label "Inline" :data (byte-array [1 2])})
    (th/db-insert! :file-change {:file-id file-id :id revision :kind 2 :revn 2})
    (th/db-insert! :file-change {:file-id file-id :id unlabeled :kind 1 :revn 3})
    (let [rows (get-inventory file-id)
          snap (get-row rows snapshot)
          rev  (get-row rows revision)]
      (t/is (= "absent" (:data-class snap) (:data-class rev)))
      (t/is (= "snapshot" (:change-class snap)))
      (t/is (true? (:change-has-inline-data snap)))
      (t/is (= "revision" (:change-class rev)))
      (t/is (false? (:change-has-inline-data rev)))
      (t/is (= "snapshot" (:change-class (get-row rows unlabeled)))))))

(t/deftest matches-only-within-the-requested-file
  (let [profile  (th/create-profile* 1 {:is-active true})
        params   {:profile-id (:id profile) :project-id (:default-project-id profile)}
        first-id (:id (th/create-file* 1 params))
        other-id (:id (th/create-file* 2 params))
        id       (uuid/next)]
    (th/db-insert! :file-data {:file-id first-id :id id :type "snapshot"})
    (th/insert-history {:file-id other-id :id id :kind 1 :revn 1 :label "Other"})
    (let [row (get-row (get-inventory first-id) id)]
      (t/is (= "snapshot" (:data-class row)))
      (t/is (= "absent" (:change-class row)))
      (t/is (= first-id (:file-id row))))))
