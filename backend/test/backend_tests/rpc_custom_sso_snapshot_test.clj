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
   [app.config :as cf]
   [app.db :as db]
   [app.loggers.audit :as audit]
   [app.nitrate :as nitrate]
   [app.nitrate.sso :as sso]
   [app.rpc :as rpc]
   [app.rpc.commands.comments :as comments]
   [app.rpc.commands.files-thumbnails :as thumbnails-rpc]
   [app.rpc.commands.jobs :as jobs]
   [app.rpc.commands.management :as management]
   [app.rpc.permissions :as perms]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)

(defn- isolate-team-sso-cache
  [f]
  (let [team-ids [(th/mk-uuid "team" 1) (th/mk-uuid "team" 2)]
        invalidate #(run! sso/invalidate-organization-sso-cache-by-team team-ids)]
    (invalidate)
    (try
      (f)
      (finally
        (invalidate)))))

(t/use-fixtures :each th/database-reset isolate-team-sso-cache)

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
        execute   db/exec!
        moved     (atom false)
        result    (with-redefs [db/exec!
                                (fn [cfg sql & opts]
                                  (let [rows (apply execute cfg sql opts)]
                                    (when (and (= (first sql) @#'management/sql:prepare-move-files)
                                               (compare-and-set! moved false true))
                                      (th/db-update! :file {:project-id (:id target)} {:id (:id file)}))
                                    rows))]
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

(t/deftest file-move-preparation-uses-the-project-authorization-snapshot
  (let [{:keys [profile team-a team-b project target file]} (fixture)
        execute   db/exec!
        moved     (atom false)
        result    (with-redefs [db/exec!
                                (fn [cfg sql & opts]
                                  (let [rows (apply execute cfg sql opts)]
                                    (when (and (= (first sql) @#'management/sql:prepare-move-files)
                                               (compare-and-set! moved false true))
                                      (th/db-update! :project {:team-id (:id team-b)} {:id (:id project)}))
                                    rows))]
                    (#'management/prepare-move-files
                     th/*system* {::rpc/profile-id (:id profile)
                                  :ids #{(:id file)}
                                  :project-id (:id target)}))]
    (t/is @moved)
    (t/is (= (:id team-a) (:team-id (last (:sso-refs result)))))))

(t/deftest file-move-preparation-joins-an-existing-transaction
  (let [{:keys [profile target file]} (fixture)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/exec-one! cfg ["SELECT 1 AS value"])
                  (let [result (#'management/prepare-move-files
                                cfg {::rpc/profile-id (:id profile)
                                     :project-id (:id target)
                                     :ids #{(:id file)}})]
                    (t/is (= 2 (count (:sso-refs result))))
                    (t/is (= 1 (:value (db/exec-one! cfg ["SELECT 1 AS value"])))))))))

(t/deftest project-move-preparation-binds-ownership-and-authorization
  (let [{:keys [profile team-a team-b project]} (fixture)
        authorize perms/authorize
        moved     (atom false)
        result    (with-redefs [perms/authorize
                                (fn [cfg profile-id spec]
                                  (when (and (= [:team (:id team-b)] (:resource spec))
                                             (compare-and-set! moved false true))
                                    (th/db-update! :project {:team-id (:id team-b)} {:id (:id project)})
                                    nil)
                                  (authorize cfg profile-id spec))]
                    (#'management/prepare-move-project
                     th/*system* {::rpc/profile-id (:id profile)
                                  :project-id (:id project)
                                  :team-id (:id team-b)}))]
    (t/is @moved)
    (t/is (= (:id team-a) (-> result :sso-refs first :team-id)))))

(defn- prepare-project-with-interleaved-move
  [{:keys [profile team-a team-b project]} destination edit-after]
  (let [execute       db/exec!
        authorize     perms/authorize
        interleavings (atom 0)
        authorizations (atom [])
        project-id    (:id project)
        profile-id    (:id profile)
        execute-read
        (fn [ds statement opts]
          (let [rows (execute ds statement opts)
                sql  (first statement)]
            (when (and (string? sql)
                       (re-find #"(?i)\bfrom\s+\"?project(?:\"|\b)" sql)
                       (some #{project-id} (rest statement))
                       (compare-and-set! interleavings 0 1))
              ;; The read has finished, but preparation has not received it.
              (db/tx-run! th/*system*
                          (fn [{:keys [::db/conn]}]
                            (db/update! conn :project {:team-id (:id team-b)} {:id project-id})
                            (db/update! conn :team-profile-rel
                                        {:is-owner false :is-admin false :can-edit edit-after}
                                        {:team-id (:id team-a) :profile-id profile-id}))))
            rows))]
    (let [result
          (try
            (with-redefs [db/exec! (fn
                                     ([ds statement] (execute-read ds statement nil))
                                     ([ds statement opts] (execute-read ds statement opts)))
                          perms/authorize (fn [cfg id spec]
                                            (swap! authorizations conj (:resource spec))
                                            (authorize cfg id spec))]
              (#'management/prepare-move-project
               th/*system* {::rpc/profile-id profile-id
                            :project-id project-id
                            :team-id (:id destination)}))
            (catch clojure.lang.ExceptionInfo cause cause))]
      {:result result
       :interleavings @interleavings
       :authorizations @authorizations})))

(t/deftest project-move-keeps-source-authorization-from-the-ownership-snapshot
  (let [{:keys [profile team-a team-b project] :as f} (fixture)
        destination (th/create-team* 3 {:profile-id (:id profile)})]
    (t/is (:can-edit (perms/get-team-permissions th/*system* (:id profile) (:id team-a))))
    (t/is (:can-edit (perms/get-team-permissions th/*system* (:id profile) (:id team-b))))
    (let [{:keys [result interleavings authorizations]}
          (prepare-project-with-interleaved-move f destination false)]
      (t/is (= 1 interleavings))
      (t/is (= (:id team-b) (:team-id (th/db-get :project {:id (:id project)}))))
      (t/is (= false (:can-edit (th/db-get :team-profile-rel {:team-id (:id team-a)
                                                              :profile-id (:id profile)}))))
      (t/is (= [{:type :project :id (:id project) :team-id (:id team-a)}
                {:type :team :id (:id destination) :team-id (:id destination)}]
               (:sso-refs result)))
      (t/is (some #{[:team (:id destination)]} authorizations)))))

(t/deftest project-move-rejects-source-access-gained-after-the-ownership-snapshot
  (let [{:keys [team-a team-b project] :as f} (fixture)
        profile     (th/create-profile* 2 {:is-active true})
        destination (th/create-team* 3 {:profile-id (:id profile)})]
    (th/create-team-role* {:team-id (:id team-a) :profile-id (:id profile) :role :viewer})
    (th/create-team-role* {:team-id (:id team-b) :profile-id (:id profile) :role :editor})
    (th/create-project-role* {:project-id (:id project) :profile-id (:id profile) :role :editor})
    (t/is (false? (:can-edit (perms/get-team-permissions th/*system* (:id profile) (:id team-a)))))
    (t/is (:can-edit (perms/get-team-permissions th/*system* (:id profile) (:id team-b))))
    (let [{:keys [result interleavings authorizations]}
          (prepare-project-with-interleaved-move (assoc f :profile profile) destination true)]
      (t/is (= 1 interleavings))
      (t/is (= (:id team-b) (:team-id (th/db-get :project {:id (:id project)}))))
      (t/is (true? (:can-edit (th/db-get :team-profile-rel {:team-id (:id team-a)
                                                            :profile-id (:id profile)}))))
      (t/is (= :not-found (:type (ex-data result))))
      (t/is (not-any? #{[:team (:id destination)]} authorizations)))))

(t/deftest project-move-preparation-joins-an-existing-transaction
  (let [{:keys [profile team-a team-b project]} (fixture)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/exec-one! cfg ["SELECT 1 AS value"])
                  (let [result (#'management/prepare-move-project
                                cfg {::rpc/profile-id (:id profile)
                                     :project-id (:id project)
                                     :team-id (:id team-b)})]
                    (t/is (= (:id team-a) (-> result :sso-refs first :team-id)))
                    (t/is (= 1 (:value (db/exec-one! cfg ["SELECT 1 AS value"])))))))))

(t/deftest project-move-preparation-requires-source-team-edit
  (let [{:keys [team-a project]} (fixture)
        profile (th/create-profile* 2 {:is-active true})
        team-b  (th/create-team* 3 {:profile-id (:id profile)})]
    (th/create-team-role* {:team-id (:id team-a) :profile-id (:id profile) :role :viewer})
    (th/create-project-role* {:project-id (:id project) :profile-id (:id profile) :role :editor})
    (t/is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"not found"
           (#'management/prepare-move-project
            th/*system* {::rpc/profile-id (:id profile)
                         :project-id (:id project)
                         :team-id (:id team-b)})))))

(t/deftest project-move-keeps-accepted-team-permissions-after-preparation
  (let [{:keys [profile team-a team-b project]} (fixture)
        checked (atom [])]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [nitrate/get-sso-policy
                    (fn [_ _ team-id _]
                      (swap! checked conj team-id)
                      (when (= team-id (:id team-a))
                        (th/db-update! :team-profile-rel
                                       {:is-owner false :is-admin false :can-edit false}
                                       {:team-id (:id team-a) :profile-id (:id profile)}))
                      {:organization-id (uuid/random) :active false})
                    nitrate/call (constantly nil)
                    audit/submit (constantly nil)]
        (let [methods (#'rpc/resolve-methods th/*system*)]
          (binding [th/*system* (assoc th/*system* :app.rpc/methods methods)]
            (t/is (th/success? (th/command! {::th/type :move-project
                                             ::rpc/profile-id (:id profile)
                                             :project-id (:id project)
                                             :team-id (:id team-b)})))))))
    (t/is (= [(:id team-a) (:id team-b)] @checked))
    (t/is (= (:id team-b) (:team-id (th/db-get :project {:id (:id project)}))))))

(t/deftest project-move-keeps-destination-permission-after-preparation
  (let [{:keys [profile team-a team-b project]} (fixture)
        checked (atom [])]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [nitrate/get-sso-policy
                    (fn [cfg _ team-id _]
                      (t/is (nil? (::db/conn cfg)))
                      (swap! checked conj team-id)
                      (when (= team-id (:id team-a))
                        (th/db-update! :team-profile-rel
                                       {:is-owner false :is-admin false :can-edit false}
                                       {:team-id (:id team-b) :profile-id (:id profile)}))
                      {:organization-id (uuid/random) :active false})
                    nitrate/call (constantly nil)
                    audit/submit (constantly nil)]
        (let [methods (#'rpc/resolve-methods th/*system*)]
          (binding [th/*system* (assoc th/*system* :app.rpc/methods methods)]
            (t/is (th/success? (th/command! {::th/type :move-project
                                             ::rpc/profile-id (:id profile)
                                             :project-id (:id project)
                                             :team-id (:id team-b)})))))))
    (t/is (= [(:id team-a) (:id team-b)] @checked))
    (t/is (= (:id team-b) (:team-id (th/db-get :project {:id (:id project)}))))))

(t/deftest project-move-keeps-accepted-authorization-after-source-move
  (let [{:keys [profile team-a team-b project]} (fixture)
        other   (th/create-profile* 4 {:is-active true})
        team-c  (th/create-team* 4 {:profile-id (:id other)})
        checked (atom [])]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [nitrate/get-sso-policy
                    (fn [_ _ team-id _]
                      (swap! checked conj team-id)
                      (when (= team-id (:id team-a))
                        (th/db-update! :project {:team-id (:id team-c)} {:id (:id project)}))
                      {:organization-id (uuid/random) :active false})
                    nitrate/call (constantly nil)
                    audit/submit (constantly nil)]
        (let [methods (#'rpc/resolve-methods th/*system*)]
          (binding [th/*system* (assoc th/*system* :app.rpc/methods methods)]
            (t/is (th/success? (th/command! {::th/type :move-project
                                             ::rpc/profile-id (:id profile)
                                             :project-id (:id project)
                                             :team-id (:id team-b)})))))))
    (t/is (= [(:id team-a) (:id team-b)] @checked))
    (t/is (= (:id team-b) (:team-id (th/db-get :project {:id (:id project)}))))))

(t/deftest direct-project-move-still-checks-team-permissions
  (let [{:keys [team-b project]} (fixture)
        stranger (th/create-profile* 2 {:is-active true})]
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (db/tx-run! th/*system*
                               #(management/move-project
                                 % {:profile-id (:id stranger)
                                    :project-id (:id project)
                                    :team-id (:id team-b)}))))))

(defn- move-files-after-membership-revocation
  [revoke-source]
  (let [{:keys [profile team-a team-b target file]} (fixture)
        revoked (atom false)
        team-id (if revoke-source (:id team-a) (:id team-b))]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [nitrate/get-sso-policy
                    (fn [_ _ _ _]
                      (when (compare-and-set! revoked false true)
                        (th/db-update! :team-profile-rel
                                       {:is-owner false :is-admin false :can-edit false}
                                       {:team-id team-id :profile-id (:id profile)}))
                      {:organization-id (uuid/random) :active false})
                    nitrate/call (constantly nil)
                    audit/submit (constantly nil)]
        (let [methods (#'rpc/resolve-methods th/*system*)]
          (binding [th/*system* (assoc th/*system* :app.rpc/methods methods)]
            (t/is (th/success? (th/command! {::th/type :move-files
                                             ::rpc/profile-id (:id profile)
                                             :project-id (:id target)
                                             :ids #{(:id file)}})))))))
    (t/is @revoked)
    (t/is (= (:id target) (:project-id (th/db-get :file {:id (:id file)}))))))

(t/deftest file-move-keeps-source-permission-after-preparation
  (move-files-after-membership-revocation true))

(t/deftest file-move-keeps-destination-permission-after-preparation
  (move-files-after-membership-revocation false))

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
