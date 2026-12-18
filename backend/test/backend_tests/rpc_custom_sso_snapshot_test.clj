;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-custom-sso-snapshot-test
  (:require
   [app.common.geom.point :as gpt]
   [app.common.thumbnails :as thumbnails]
   [app.common.uuid :as uuid]
   [app.rpc :as rpc]
   [app.rpc.commands.comments :as comments]
   [app.rpc.commands.files-thumbnails :as thumbnails-rpc]
   [app.rpc.commands.jobs :as jobs]
   [app.rpc.commands.management :as management]
   [app.rpc.permissions :as perms]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- fixture
  []
  (let [profile (th/create-profile* 1 {:is-active true})
        team-a  (th/create-team* 1 {:profile-id (:id profile)})
        team-b  (th/create-team* 2 {:profile-id (:id profile)})
        project (th/create-project* 1 {:profile-id (:id profile) :team-id (:id team-a)})
        target  (th/create-project* 2 {:profile-id (:id profile) :team-id (:id team-b)})
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})]
    {:profile profile :team-a team-a :team-b team-b :project project :target target :file file}))

(defn- move-after-file-authorization
  [{:keys [file target]} f]
  (let [authorize perms/authorize
        moved     (atom false)]
    (with-redefs [perms/authorize
                  (fn [cfg profile-id spec]
                    (let [result (authorize cfg profile-id spec)]
                      (when (and (= [:file (:id file)] (:resource spec))
                                 (compare-and-set! moved false true))
                        (th/db-update! :file {:project-id (:id target)} {:id (:id file)}))
                      result))]
      (let [result (f)]
        (t/is @moved)
        result))))

(t/deftest export-keeps-the-team-of-the-file-authorization
  (let [{:keys [profile team-a file] :as f} (fixture)
        result (move-after-file-authorization
                f #(#'jobs/prepare-create-export-binfile-job
                    th/*system* {::rpc/profile-id (:id profile)
                                 :params {:file-ids [(:id file)]}}))]
    (t/is (= [{:type :file :id (:id file) :team-id (:id team-a)}]
             (:sso-refs result)))))

(t/deftest thumbnail-batch-keeps-the-team-of-the-file-authorization
  (let [{:keys [profile team-a file] :as f} (fixture)
        object-id (thumbnails/fmt-object-id (:id file) (uuid/random) (uuid/random) "frame")
        result (move-after-file-authorization
                f #(#'thumbnails-rpc/prepare-delete-file-object-thumbnails
                    th/*system* {::rpc/profile-id (:id profile) :object-ids [object-id]}))]
    (t/is (= [{:type :file :id (:id file) :team-id (:id team-a)}]
             (:sso-refs result)))))

(t/deftest comment-batch-keeps-the-team-of-the-file-authorization
  (let [{:keys [profile team-a file] :as f} (fixture)
        thread (th/command! {::th/type :create-comment-thread
                             ::rpc/profile-id (:id profile)
                             :file-id (:id file)
                             :page-id (first (get-in file [:data :pages]))
                             :position (gpt/point 0)
                             :content "comment"
                             :frame-id uuid/zero})
        result (move-after-file-authorization
                f #(#'comments/prepare-mark-all-threads
                    th/*system* {::rpc/profile-id (:id profile)
                                 :threads [(get-in thread [:result :id])]}))]
    (t/is (th/success? thread))
    (t/is (= [{:type :file :id (:id file) :team-id (:id team-a)}]
             (:sso-refs result)))))

(t/deftest file-move-preparation-binds-the-file-and-project-to-one-snapshot
  (let [{:keys [profile team-a project target file]} (fixture)
        authorize perms/authorize
        moved     (atom false)
        result    (with-redefs [perms/authorize
                                (fn [cfg profile-id spec]
                                  (when (and (= [:project (:id target)] (:resource spec))
                                             (compare-and-set! moved false true))
                                    (th/db-update! :file {:project-id (:id target)} {:id (:id file)}))
                                  (authorize cfg profile-id spec))]
                    (#'management/prepare-move-files
                     th/*system* {::rpc/profile-id (:id profile)
                                  :ids #{(:id file)}
                                  :project-id (:id target)}))]
    (t/is @moved)
    (t/is (= (:id team-a) (:team-id (last (:sso-refs result)))))
    (t/is (= (:id project) (:project-id file)))))

(t/deftest export-keeps-the-authorized-team-after-a-project-move
  (let [{:keys [profile team-a team-b project file]} (fixture)
        authorize perms/authorize
        result    (with-redefs [perms/authorize
                                (fn [cfg profile-id spec]
                                  (let [result (authorize cfg profile-id spec)]
                                    (th/db-update! :project {:team-id (:id team-b)} {:id (:id project)})
                                    result))]
                    (#'jobs/prepare-create-export-binfile-job
                     th/*system* {::rpc/profile-id (:id profile)
                                  :params {:file-ids [(:id file)]}}))]
    (t/is (= (:id team-a) (-> result :sso-refs first :team-id)))))

(t/deftest export-rejects-an-inaccessible-file
  (let [{:keys [file]} (fixture)
        stranger (th/create-profile* 2 {:is-active true})]
    (t/is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"not found"
           (#'jobs/prepare-create-export-binfile-job
            th/*system* {::rpc/profile-id (:id stranger)
                         :params {:file-ids [(:id file)]}})))))

(t/deftest job-reference-check-returns-the-team-at-each-access-check
  (let [{:keys [profile team-a team-b target file]} (fixture)
        candidate (first (#'jobs/get-job-params-refs
                          (:id profile)
                          {:name "export-binfile"
                           :params {:file-ids [(:id file)]}}))
        access (:access candidate)]
    (t/is (= (:id team-a) (:team-id (access th/*system*))))
    (th/db-update! :file {:project-id (:id target)} {:id (:id file)})
    (t/is (= (:id team-b) (:team-id (access th/*system*))))))

(t/deftest skipped-job-reference-recheck-uses-the-newly-accessible-team
  (let [{:keys [file]} (fixture)
        profile   (th/create-profile* 2 {:is-active true})
        team      (th/create-team* 3 {:profile-id (:id profile)})
        project   (th/create-project* 3 {:profile-id (:id profile) :team-id (:id team)})
        candidate (first (#'jobs/get-job-params-refs
                          (:id profile)
                          {:name "export-binfile"
                           :params {:file-ids [(:id file)]}}))
        access    (:access candidate)]
    (t/is (nil? (access th/*system*)))
    (th/db-update! :file {:project-id (:id project)} {:id (:id file)})
    (t/is (= (:id team) (:team-id (access th/*system*))))))

(t/deftest project-move-preparation-uses-the-project-authorization-snapshot
  (let [{:keys [profile team-a team-b project target file]} (fixture)
        authorize perms/authorize
        moved     (atom false)
        result    (with-redefs [perms/authorize
                                (fn [cfg profile-id spec]
                                  (when (and (= [:project (:id target)] (:resource spec))
                                             (compare-and-set! moved false true))
                                    (th/db-update! :project {:team-id (:id team-b)} {:id (:id project)}))
                                  (authorize cfg profile-id spec))]
                    (#'management/prepare-move-files
                     th/*system* {::rpc/profile-id (:id profile)
                                  :ids #{(:id file)}
                                  :project-id (:id target)}))]
    (t/is @moved)
    (t/is (= (:id team-a) (:team-id (last (:sso-refs result)))))))

(t/deftest file-move-rejects-an-inaccessible-source-project
  (let [{:keys [file]} (fixture)
        profile (th/create-profile* 2 {:is-active true})
        team    (th/create-team* 3 {:profile-id (:id profile)})
        project (th/create-project* 3 {:profile-id (:id profile) :team-id (:id team)})]
    (t/is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"not found"
           (#'management/prepare-move-files
            th/*system* {::rpc/profile-id (:id profile)
                         :ids #{(:id file)}
                         :project-id (:id project)})))))
