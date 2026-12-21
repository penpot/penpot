;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-authorization-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.nitrate :as nitrate]
   [app.rpc.permissions :as perms]
   [backend-tests.helpers :as th]
   [clojure.string :as str]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- authorized?
  [profile-id spec]
  (try
    (some? (perms/authorize th/*system* profile-id spec))
    (catch Throwable cause
      (if (= :not-found (:type (ex-data cause)))
        false
        (throw cause)))))

(defn- create-resources
  []
  (let [owner    (th/create-profile* 1 {:is-active true})
        editor   (th/create-profile* 2 {:is-active true})
        viewer   (th/create-profile* 3 {:is-active true})
        outsider (th/create-profile* 4 {:is-active true})
        team     (th/create-team* 1 {:profile-id (:id owner)})
        project  (th/create-project* 1 {:profile-id (:id owner)
                                        :team-id (:id team)})
        file     (th/create-file* 1 {:profile-id (:id owner)
                                     :project-id (:id project)})]
    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id editor)
                           :role :editor})
    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id viewer)
                           :role :viewer})
    {:owner    owner
     :editor   editor
     :viewer   viewer
     :outsider outsider
     :team     team
     :project  project
     :file     file
     :page-id  (get-in file [:data :pages 0])}))

(defn- create-share-link!
  [owner-id file-id page-id who-comment]
  (let [share-id (uuid/next)]
    (db/run! th/*system*
             (fn [{:keys [::db/conn]}]
               (db/insert! conn :share-link
                           {:id           share-id
                            :file-id      file-id
                            :who-comment  who-comment
                            :who-inspect  "all"
                            :pages        (db/create-array conn "uuid" [page-id])
                            :owner-id     owner-id})))
    share-id))

(defn- with-snapshot-interleaving
  [before after f]
  (let [original db/exec!
        observed (atom false)]
    (with-redefs [db/exec! (fn [conn statement & opts]
                             (if (and (string? (first statement))
                                      (str/starts-with? (first statement) "WITH resource AS (")
                                      (compare-and-set! observed false true))
                               (do
                                 (before)
                                 (let [result (apply original conn statement opts)]
                                   (after)
                                   result))
                               (apply original conn statement opts)))]
      (let [result (f)]
        (t/is @observed)
        result))))

(t/deftest authorize-enforces-read-edit-comment-and-delete
  (let [{:keys [owner editor viewer outsider team project file]} (create-resources)
        owner-id    (:id owner)
        editor-id   (:id editor)
        viewer-id   (:id viewer)
        outsider-id (:id outsider)
        team-id     (:id team)
        project-id  (:id project)
        file-id     (:id file)]
    (t/testing "returns the resolved resource, team, and permissions"
      (let [ctx (perms/authorize th/*system* owner-id
                                 {:resource [:file file-id]
                                  :access :read})]
        (t/is (= [:file file-id] (:resource ctx)))
        (t/is (= team-id (:team-id ctx)))
        (t/is (true? (:can-read (:permissions ctx))))))

    (t/testing "owner can delete a team"
      (t/is (authorized? owner-id {:resource [:team team-id]
                                   :access :delete})))

    (t/testing "viewer can read and comment but cannot edit or delete"
      (t/is (authorized? viewer-id {:resource [:file file-id] :access :read}))
      (t/is (authorized? viewer-id {:resource [:file file-id] :access :comment}))
      (t/is (not (authorized? viewer-id {:resource [:file file-id] :access :edit})))
      (t/is (not (authorized? viewer-id {:resource [:file file-id] :access :delete})))
      (t/is (authorized? viewer-id {:resource [:project project-id] :access :read}))
      (t/is (not (authorized? viewer-id {:resource [:project project-id] :access :edit})))
      (t/is (authorized? viewer-id {:resource [:team team-id] :access :read}))
      (t/is (not (authorized? viewer-id {:resource [:team team-id] :access :edit}))))

    (t/testing "editor can edit and delete files and projects but not a team"
      (t/is (authorized? editor-id {:resource [:file file-id] :access :edit}))
      (t/is (authorized? editor-id {:resource [:file file-id] :access :delete}))
      (t/is (authorized? editor-id {:resource [:project project-id] :access :edit}))
      (t/is (authorized? editor-id {:resource [:project project-id] :access :delete}))
      (t/is (not (authorized? editor-id {:resource [:team team-id] :access :delete}))))

    (t/testing "outsider is refused every operation"
      (t/is (not (authorized? outsider-id {:resource [:file file-id] :access :read})))
      (t/is (not (authorized? outsider-id {:resource [:file file-id] :access :edit})))
      (t/is (not (authorized? outsider-id {:resource [:file file-id] :access :comment})))
      (t/is (not (authorized? outsider-id {:resource [:file file-id] :access :delete})))
      (t/is (not (authorized? outsider-id {:resource [:team team-id] :access :read}))))))

(t/deftest authorize-enforces-share-link-page-scope-for-comments
  (let [{:keys [owner viewer outsider file page-id]} (create-resources)
        other-page   (uuid/next)
        share-all    (create-share-link! (:id owner) (:id file) page-id "all")
        share-team   (create-share-link! (:id owner) (:id file) page-id "team")]
    (t/testing "share link with who-comment=all allows comments on its pages"
      (t/is (authorized? (:id outsider)
                         {:resource [:file (:id file)]
                          :access :comment
                          :share-id share-all
                          :page-id page-id}))
      (t/is (not (authorized? (:id outsider)
                              {:resource [:file (:id file)]
                               :access :comment
                               :share-id share-all
                               :page-id other-page}))))

    (t/testing "share link with who-comment=team refuses comments"
      (t/is (not (authorized? (:id outsider)
                              {:resource [:file (:id file)]
                               :access :comment
                               :share-id share-team
                               :page-id page-id}))))

    (t/testing "share link read enforces its page scope and cannot edit or delete"
      (t/is (authorized? (:id outsider)
                         {:resource [:file (:id file)]
                          :access :read
                          :share-id share-all
                          :page-id page-id}))
      (t/is (not (authorized? (:id outsider)
                              {:resource [:file (:id file)]
                               :access :read
                               :share-id share-all
                               :page-id other-page})))
      (t/is (not (authorized? (:id outsider)
                              {:resource [:file (:id file)]
                               :access :edit
                               :share-id share-all
                               :page-id page-id})))
      (t/is (not (authorized? (:id outsider)
                              {:resource [:file (:id file)]
                               :access :delete
                               :share-id share-all
                               :page-id page-id}))))

    (t/testing "membership comment ignores the share page scope"
      (t/is (authorized? (:id viewer)
                         {:resource [:file (:id file)]
                          :access :comment
                          :share-id share-all
                          :page-id other-page})))))

(t/deftest authorize-keeps-share-precedence-over-organization-owner-for-comments
  (let [{:keys [owner outsider team file page-id]} (create-resources)
        share-id (create-share-link! (:id owner) (:id file) page-id "team")]
    (with-redefs [nitrate/organization-owner-of-team?
                  (fn [_cfg profile-id team-id]
                    (and (= profile-id (:id outsider)) (= team-id (:id team))))]
      (t/is (not (authorized? (:id outsider)
                              {:resource [:file (:id file)]
                               :access :comment
                               :share-id share-id
                               :page-id page-id}))))))

(t/deftest authorize-uses-organization-owner-read-only-fallback
  (let [{:keys [outsider team project file]} (create-resources)
        outsider-id (:id outsider)]
    (with-redefs [nitrate/organization-owner-of-team?
                  (fn [_cfg profile-id team-id]
                    (and (= outsider-id profile-id)
                         (= (:id team) team-id)))]
      (let [ctx (perms/authorize th/*system* outsider-id
                                 {:resource [:file (:id file)]
                                  :access :read})]
        (t/is (= (:id team) (:team-id ctx)))
        (t/is (= :membership (:type (:permissions ctx))))
        (t/is (false? (:is-owner (:permissions ctx))))
        (t/is (true? (:can-read (:permissions ctx)))))

      (t/is (authorized? outsider-id {:resource [:team (:id team)] :access :read}))
      (t/is (authorized? outsider-id {:resource [:project (:id project)] :access :read}))
      (t/is (not (authorized? outsider-id {:resource [:team (:id team)] :access :edit})))
      (t/is (not (authorized? outsider-id {:resource [:project (:id project)] :access :edit})))
      (t/is (not (authorized? outsider-id {:resource [:file (:id file)] :access :edit})))
      (t/is (not (authorized? outsider-id {:resource [:team (:id team)] :access :delete})))
      (t/is (not (authorized? outsider-id {:resource [:project (:id project)] :access :delete})))
      (t/is (not (authorized? outsider-id {:resource [:file (:id file)] :access :delete}))))))

(t/deftest authorize-uses-destination-team-when-project-moves-before-snapshot
  (let [{:keys [owner outsider project]} (create-resources)
        destination (th/create-team* 2 {:profile-id (:id outsider)})]
    (with-snapshot-interleaving
      #(db/update! th/*system* :project {:team-id (:id destination)} {:id (:id project)})
      (constantly nil)
      #(t/is (= (:id destination)
                (:team-id (perms/authorize th/*system* (:id outsider)
                                           {:resource [:project (:id project)] :access :edit})))))
    (t/is (authorized? (:id outsider) {:resource [:project (:id project)] :access :edit}))
    (t/is (not (authorized? (:id owner) {:resource [:project (:id project)] :access :edit})))))

(t/deftest authorize-accepts-project-move-after-permission-read
  (let [{:keys [owner outsider team project]} (create-resources)
        destination (th/create-team* 2 {:profile-id (:id outsider)})]
    (with-snapshot-interleaving
      (constantly nil)
      #(db/update! th/*system* :project {:team-id (:id destination)} {:id (:id project)})
      #(t/is (= (:id team)
                (:team-id (perms/authorize th/*system* (:id owner)
                                           {:resource [:project (:id project)] :access :edit})))))
    (t/is (authorized? (:id outsider) {:resource [:project (:id project)] :access :edit}))))

(t/deftest authorize-accepts-unrelated-project-update-after-permission-read
  (let [{:keys [owner team project]} (create-resources)]
    (with-snapshot-interleaving
      (constantly nil)
      #(db/update! th/*system* :project {:name "Renamed"} {:id (:id project)})
      #(t/is (= (:id team)
                (:team-id (perms/authorize th/*system* (:id owner)
                                           {:resource [:project (:id project)] :access :edit})))))))

(t/deftest authorize-accepts-permission-removal-after-permission-read
  (let [{:keys [editor team project]} (create-resources)]
    (with-snapshot-interleaving
      (constantly nil)
      #(db/delete! th/*system* :team-profile-rel {:team-id (:id team) :profile-id (:id editor)})
      #(t/is (= (:id team)
                (:team-id (perms/authorize th/*system* (:id editor)
                                           {:resource [:project (:id project)] :access :edit})))))))

(t/deftest authorize-uses-file-team-at-snapshot-during-move-away-and-back
  (let [{:keys [owner outsider team project file]} (create-resources)
        destination (th/create-team* 2 {:profile-id (:id outsider)})]
    (with-snapshot-interleaving
      #(db/update! th/*system* :project {:team-id (:id destination)} {:id (:id project)})
      #(db/update! th/*system* :project {:team-id (:id team)} {:id (:id project)})
      #(t/is (= (:id destination)
                (:team-id (perms/authorize th/*system* (:id outsider)
                                           {:resource [:file (:id file)] :access :edit})))))
    (t/is (authorized? (:id owner) {:resource [:file (:id file)] :access :edit}))))

(t/deftest authorize-uses-share-link-team-at-snapshot-before-project-move
  (let [{:keys [owner outsider team project file page-id]} (create-resources)
        destination (th/create-team* 2 {:profile-id (:id owner)})
        share-id    (create-share-link! (:id owner) (:id file) page-id "all")]
    (with-snapshot-interleaving
      (constantly nil)
      #(db/update! th/*system* :project {:team-id (:id destination)} {:id (:id project)})
      #(let [result (perms/authorize th/*system* (:id outsider)
                                     {:resource [:file (:id file)]
                                      :access :read :share-id share-id :page-id page-id})]
         (t/is (= (:id team) (:team-id result)))
         (t/is (= :share-link (get-in result [:permissions :type])))))
    (t/is (authorized? (:id outsider) {:resource [:file (:id file)]
                                       :access :read
                                       :share-id share-id
                                       :page-id page-id}))))

(t/deftest authorize-pins-organization-owner-fallback-to-snapshot-team
  (let [{:keys [owner outsider team project]} (create-resources)
        destination (th/create-team* 2 {:profile-id (:id owner)})
        looked-up (atom nil)]
    (with-redefs [nitrate/organization-owner-of-team?
                  (fn [_cfg profile-id team-id]
                    (reset! looked-up team-id)
                    (and (= profile-id (:id outsider)) (= team-id (:id team))))]
      (with-snapshot-interleaving
        (constantly nil)
        #(db/update! th/*system* :project {:team-id (:id destination)} {:id (:id project)})
        #(t/is (= (:id team)
                  (:team-id (perms/authorize th/*system* (:id outsider)
                                             {:resource [:project (:id project)] :access :read})))))
      (t/is (= (:id team) @looked-up)))))

(t/deftest authorize-does-not-extend-owner-fallback-to-deleted-project
  (let [{:keys [outsider team project]} (create-resources)]
    (db/update! th/*system* :project {:deleted-at (ct/now)} {:id (:id project)})
    (with-redefs [nitrate/organization-owner-of-team?
                  (fn [_cfg profile-id team-id]
                    (and (= profile-id (:id outsider)) (= team-id (:id team))))]
      (t/is (not (authorized? (:id outsider)
                              {:resource [:project (:id project)]
                               :access :read
                               :include-deleted? true}))))))

(t/deftest authorize-observes-uncommitted-ownership-on-provided-connection
  (let [{:keys [outsider project]} (create-resources)
        destination (th/create-team* 2 {:profile-id (:id outsider)})]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/update! cfg :project {:team-id (:id destination)} {:id (:id project)})
                  (t/is (= (:id destination)
                           (:team-id (perms/authorize cfg (:id outsider)
                                                      {:resource [:project (:id project)] :access :edit}))))))))

(t/deftest authorize-refuses-soft-deleted-resources
  (let [{:keys [owner team project file]} (create-resources)
        owner-id (:id owner)]
    (t/is (authorized? owner-id {:resource [:file (:id file)]
                                 :access :read
                                 :include-deleted? true}))

    (t/testing "a soft-deleted file is refused with or without deleted-row resolution"
      (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id file)})
      (t/is (not (authorized? owner-id {:resource [:file (:id file)] :access :read})))
      (t/is (not (authorized? owner-id {:resource [:file (:id file)]
                                        :access :read
                                        :include-deleted? true})))
      (db/update! th/*system* :file {:deleted-at nil} {:id (:id file)}))

    (t/testing "a soft-deleted project resolves only with deleted-row resolution"
      (db/update! th/*system* :project {:deleted-at (ct/now)} {:id (:id project)})
      (t/is (not (authorized? owner-id {:resource [:project (:id project)] :access :read})))
      (t/is (authorized? owner-id {:resource [:project (:id project)]
                                   :access :read
                                   :include-deleted? true}))
      (db/update! th/*system* :project {:deleted-at nil} {:id (:id project)}))

    (t/testing "a soft-deleted team is refused across its resources"
      (db/update! th/*system* :team {:deleted-at (ct/now)} {:id (:id team)})
      (t/is (not (authorized? owner-id {:resource [:team (:id team)] :access :read})))
      (t/is (not (authorized? owner-id {:resource [:team (:id team)]
                                        :access :read
                                        :include-deleted? true})))
      (t/is (not (authorized? owner-id {:resource [:project (:id project)]
                                        :access :read
                                        :include-deleted? true})))
      (t/is (not (authorized? owner-id {:resource [:file (:id file)]
                                        :access :read
                                        :include-deleted? true}))))))
