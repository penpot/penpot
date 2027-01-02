;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-project-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.http :as http]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.projects :as projects]
   [app.rpc.quotes :as quotes]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(t/deftest all-projects-hides-the-root-only-profile-team
  (let [profile (th/create-profile* 1)
        project-id (:default-project-id profile)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id (:id profile)})
    (let [out (th/command! {::th/type :get-all-projects ::rpc/profile-id (:id profile)})]
      (t/is (nil? (:error out)))
      (t/is (not-any? #(= project-id (:id %)) (:result out))))))

(t/deftest all-projects-hides-shared-team-at-sole-owner-expiry
  (let [owner   (th/create-profile* 1)
        member  (th/create-profile* 2)
        team    (th/create-team* 1 {:profile-id (:id owner)})
        project (th/create-project* 1 {:profile-id (:id owner) :team-id (:id team)})]
    (th/create-team-role* {:team-id (:id team) :profile-id (:id member) :role :editor})
    (let [query {::th/type :get-all-projects ::rpc/profile-id (:id member)}]
      (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id (:id owner)})
      (t/is (some #(= (:id project) (:id %)) (:result (th/command! query))))
      (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id (:id owner)})
      (let [out (th/command! query)]
        (t/is (nil? (:error out)))
        (t/is (not-any? #(= (:id project) (:id %)) (:result out)))))))

(t/deftest projects-simple-crud
  (let [profile    (th/create-profile* 1)
        team       (th/create-team* 1 {:profile-id (:id profile)})
        data       {::th/type :create-project
                    ::rpc/profile-id (:id profile)
                    :team-id (:id team)
                    :name "test project"}
        out        (th/command! data)
        _          (t/is (nil? (:error out)))
        project-id (:id (:result out))]

    ;; create project
    ;; (th/print-result! out)
    (t/is (uuid? project-id))
    (let [result (:result out)]
      (t/is (= (:name data) (:name result))))

    ;; query the list of projects of a team
    (let [data {::th/type :get-projects
                ::rpc/profile-id (:id profile)
                :team-id (:id team)}
          out  (th/command! data)]
      ;; (th/print-result! out)

      (t/is (nil? (:error out)))
      (let [result (:result out)]
        (t/is (= 2 (count result)))
        (t/is project-id (get-in result [0 :id]))
        (t/is (= "test project" (get-in result [0 :name])))))

    ;; query all projects of a user
    (let [data {::th/type :get-all-projects
                ::rpc/profile-id (:id profile)}
          out  (th/command! data)]
      ;; (th/print-result! out)

      (t/is (nil? (:error out)))
      (let [result (:result out)]
        (t/is (= 3 (count result)))
        (t/is (not= project-id (get-in result [0 :id])))
        (t/is (= "Drafts" (get-in result [0 :name])))
        (t/is (= "Default" (get-in result [0 :team-name])))
        (t/is (= true (get-in result [0 :is-default-team])))
        (t/is project-id (get-in result [2 :id]))
        (t/is (= "test project" (get-in result [2 :name])))
        (t/is (= "team1" (get-in result [2 :team-name])))
        (t/is (= false (get-in result [2 :is-default-team])))))

    ;; rename project
    (let [data {::th/type :rename-project
                ::rpc/profile-id (:id profile)
                :id project-id
                :name "renamed project"}
          out  (th/command! data)]
      ;; (th/print-result! out)
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out))))

    ;; retrieve project
    (let [data {::th/type :get-project
                ::rpc/profile-id (:id profile)
                :id project-id}
          out  (th/command! data)]
      ;; (th/print-result! out)
      (t/is (nil? (:error out)))
      (let [result (:result out)]
        (t/is (= "renamed project" (:name result)))))

    ;; delete project
    (let [data {::th/type :delete-project
                ::rpc/profile-id (:id profile)
                :id project-id}
          out  (th/command! data)]

      ;; (th/print-result! out)
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out)))
      (t/is (some? (:deleted-at (th/db-get :project {:id project-id} {::db/remove-deleted false}))))
      (t/is (empty? (th/db-query :job {:name "delete-object"}))))

    ;; query a list of projects after delete
    (let [data {::th/type :get-projects
                ::rpc/profile-id (:id profile)
                :team-id (:id team)}
          out (th/command! data)]
      ;; (th/print-result! out)
      (t/is (nil? (:error out)))
      (let [result (:result out)]
        (t/is (= 1 (count (remove :deleted-at result))))
        (t/is (= 2 (count result)))))))

(t/deftest create-project-rejects-a-team-deleted-after-permission-check
  (let [profile  (th/create-profile* 1)
        team-id  (:default-team-id profile)
        request  {::th/type :create-project
                  ::rpc/profile-id (:id profile)
                  :team-id team-id
                  :name "late project"}
        check    quotes/check!
        out      (with-redefs [quotes/check! (fn [& args]
                                               (apply check args)
                                               (db/tx-run! th/*system*
                                                           (fn [cfg]
                                                             (db/exec-one! cfg ["SET LOCAL lock_timeout = '3s'"])
                                                             (db/update! cfg :team {:deleted-at (ct/now)} {:id team-id}))))]
                   (th/command! request))]
    (t/is (th/ex-of-type? (:error out) :not-found))
    (t/is (empty? (th/db-query :project {:team-id team-id :name (:name request)})))))

(t/deftest permissions-checks-create-project
  (let [profile1 (th/create-profile* 1)
        profile2 (th/create-profile* 2)

        data     {::th/type :create-project
                  ::rpc/profile-id (:id profile2)
                  :team-id (:default-team-id profile1)
                  :name "test project"}
        out      (th/command! data)
        error    (:error out)]

    ;; (th/print-result! out)
    (t/is (th/ex-info? error))
    (t/is (th/ex-of-type? error :not-found))))

(t/deftest permissions-checks-rename-project
  (let [profile1 (th/create-profile* 1)
        profile2 (th/create-profile* 2)
        project  (th/create-project* 1 {:team-id (:default-team-id profile1)
                                        :profile-id (:id profile1)})
        data     {::th/type :rename-project
                  ::rpc/profile-id (:id profile2)
                  :id (:id project)
                  :name "foobar"}
        out      (th/command! data)
        error    (:error out)]

    ;; (th/print-result! out)
    (t/is (th/ex-info? error))
    (t/is (th/ex-of-type? error :not-found))))

(t/deftest permissions-checks-delete-project
  (let [profile1 (th/create-profile* 1)
        profile2 (th/create-profile* 2)
        project  (th/create-project* 1 {:team-id (:default-team-id profile1)
                                        :profile-id (:id profile1)})
        data     {::th/type :delete-project
                  ::rpc/profile-id (:id profile2)
                  :id (:id project)}
        out      (th/command! data)
        error    (:error out)]

    ;; (th/print-result! out)
    (t/is (th/ex-info? error))
    (t/is (th/ex-of-type? error :not-found))))

(t/deftest permissions-checks-pin-project
  (let [profile1 (th/create-profile* 1)
        profile2 (th/create-profile* 2)
        project  (th/create-project* 1 {:team-id (:default-team-id profile1)
                                        :profile-id (:id profile1)})
        data     {::th/type :update-project-pin
                  ::rpc/profile-id (:id profile2)
                  :id (:id project)
                  :team-id (:default-team-id profile1)
                  :is-pinned true}

        out      (th/command! data)
        error    (:error out)]

    ;; (th/print-result! out)
    (t/is (th/ex-info? error))
    (t/is (th/ex-of-type? error :not-found))))


(t/deftest test-deletion
  (let [profile1 (th/create-profile* 1)
        project  (th/create-project* 1 {:team-id (:default-team-id profile1)
                                        :profile-id (:id profile1)})]

    ;; project is not deleted because it does not meet all
    ;; conditions to be deleted.
    (t/is (= {:admitted 0} (th/run-task! :purge-project-scheduler)))

    ;; query the list of projects
    (let [data {::th/type :get-projects
                ::rpc/profile-id (:id profile1)
                :team-id (:default-team-id profile1)}
          out  (th/command! data)]

      ;; (th/print-result! out)
      (t/is (nil? (:error out)))
      (let [result (:result out)]
        (t/is (= 2 (count result)))))

    ;; Request project to be deleted
    (let [params {::th/type :delete-project
                  ::rpc/profile-id (:id profile1)
                  :id (:id project)}
          out    (th/command! params)]
      (t/is (nil? (:error out))))

    ;; query the list of projects after soft deletion
    (let [data {::th/type :get-projects
                ::rpc/profile-id (:id profile1)
                :team-id (:default-team-id profile1)}
          out  (th/command! data)]
      ;; (th/print-result! out)
      (t/is (nil? (:error out)))
      (let [result (:result out)]
        (t/is (= 2 (count result)))
        (t/is (= 1 (count (remove :deleted-at result))))))

    ;; The project is still within its restore window.
    (t/is (= {:admitted 0} (th/run-task! :purge-project-scheduler)))

    ;; query the list of files of a after soft deletion
    (let [data {::th/type :get-project-files
                ::rpc/profile-id (:id profile1)
                :project-id (:id project)}
          out  (th/command! data)]
      ;; (th/print-result! out)
      (t/is (th/ex-of-type? (:error out) :not-found)))

    ;; run permanent deletion
    (th/db-update! :project {:deleted-at (ct/in-past "1h")} {:id (:id project)})
    (t/is (= {:admitted 1} (th/run-task! :purge-project-scheduler {})))
    (let [row (first (th/db-query :job {:name "purge-project" :status "new"}))]
      (t/is (= {:deleted true} (:result (th/execute-job th/*system* row)))))
    (t/is (nil? (th/db-get :project {:id (:id project)} {::db/remove-deleted false})))

    ;; query the list of files of a after hard deletion
    (let [data {::th/type :get-project-files
                ::rpc/profile-id (:id profile1)
                :project-id (:id project)}
          out  (th/command! data)]
      ;; (th/print-result! out)
      (let [error (:error out)
            error-data (ex-data error)]
        (t/is (th/ex-info? error))
        (t/is (= (:type error-data) :not-found))))))

(defn- assert-marked-project-path-denied
  [marked-table]
  (let [profile     (th/create-profile* 1 {:is-active true})
        team-id     (:default-team-id profile)
        project-id  (:default-project-id profile)
        file        (th/create-file* 1 {:profile-id (:id profile) :project-id project-id})
        files-query {::th/type :get-project-files ::rpc/profile-id (:id profile) :project-id project-id}
        fonts-query {::th/type :get-font-variants ::rpc/profile-id (:id profile) :project-id project-id}]
    (t/is (some #(= (:id file) (:id %)) (:result (th/command! files-query))))
    (t/is (nil? (:error (th/command! fonts-query))))
    (th/db-update! marked-table {:deleted-at (ct/now)}
                   {:id (if (= marked-table :team) team-id project-id)})
    (t/is (th/ex-of-type? (:error (th/command! files-query)) :not-found))
    (t/is (th/ex-of-type? (:error (th/command! fonts-query)) :not-found))))

(t/deftest project-reads-reject-marked-project
  (assert-marked-project-path-denied :project))

(t/deftest project-reads-reject-marked-team
  (assert-marked-project-path-denied :team))

(defn- assert-profile-root-project-permissions
  [shared?]
  (let [owner      (th/create-profile* 1 {:is-active true})
        member     (th/create-profile* 2 {:is-active true})
        team-id    (:default-team-id owner)
        project-id (:default-project-id owner)]
    (when shared?
      (th/create-team-role* {:team-id team-id :profile-id (:id member) :role :editor}))
    (t/is (projects/has-read-permissions? th/*pool* (:id owner) project-id))
    (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id (:id owner)})
    (t/is (= shared? (boolean (projects/has-read-permissions? th/*pool* (:id (if shared? member owner)) project-id))))
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id (:id owner)})
    (t/is (not (projects/has-read-permissions? th/*pool* (:id member) project-id)))))

(t/deftest project-reads-reject-sole-owner-profile-root
  (assert-profile-root-project-permissions false))

(t/deftest project-reads-end-at-sole-owner-expiry
  (assert-profile-root-project-permissions true))

(t/deftest project-writes-reject-sole-owner-profile-root
  (let [owner      (th/create-profile* 1 {:is-active true})
        project    (th/create-project* 1 {:profile-id (:id owner)
                                          :team-id (:default-team-id owner)})
        rename     {::th/type :rename-project ::rpc/profile-id (:id owner)
                    :id (:id project) :name "Before deletion"}
        delete     {::th/type :delete-project ::rpc/profile-id (:id owner)
                    :id (:id project)}]
    (t/is (th/success? (th/command! rename)))
    (th/db-update! :profile {:deleted-at (ct/now)} {:id (:id owner)})
    (t/is (th/ex-of-type? (:error (th/command! (assoc rename :name "After deletion"))) :not-found))
    (t/is (th/ex-of-type? (:error (th/command! delete)) :not-found))
    (let [stored (th/db-get :project {:id (:id project)})]
      (t/is (= "Before deletion" (:name stored)))
      (t/is (nil? (:deleted-at stored))))))

(t/deftest project-writes-end-at-sole-owner-expiry
  (let [owner   (th/create-profile* 1 {:is-active true})
        member  (th/create-profile* 2 {:is-active true})
        team-id (:default-team-id owner)
        project (th/create-project* 1 {:profile-id (:id owner) :team-id team-id})]
    (th/create-team-role* {:team-id team-id :profile-id (:id member) :role :admin})
    (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id (:id owner)})
    (t/is (projects/has-edit-permissions? th/*pool* (:id member) (:id project)))
    (t/is (projects/has-delete-permissions? th/*pool* (:id member) (:id project)))
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id (:id owner)})
    (t/is (not (projects/has-edit-permissions? th/*pool* (:id member) (:id project))))
    (t/is (not (projects/has-delete-permissions? th/*pool* (:id member) (:id project))))))

(t/deftest get-project-nonexistent
  (let [prof (th/create-profile* 1 {:is-active true})
        out  (th/command! {::th/type :get-project
                           ::rpc/profile-id (:id prof)
                           :id (uuid/random)})
        err  (:error out)]
    (t/is (th/ex-info? err))
    (t/is (th/ex-of-type? err :not-found))))

(t/deftest get-project-no-permission
  (let [owner (th/create-profile* 1 {:is-active true})
        other (th/create-profile* 2 {:is-active true})
        proj  (th/create-project* 1 {:profile-id (:id owner)
                                     :team-id (:default-team-id owner)})
        out   (th/command! {::th/type :get-project
                            ::rpc/profile-id (:id other)
                            :id (:id proj)})
        err   (:error out)]
    (t/is (th/ex-info? err))
    (t/is (th/ex-of-type? err :not-found))))

(t/deftest create-project-rejects-client-id
  (let [profile (th/create-profile* 1 {:is-active true})
        team    (th/create-team* 1 {:profile-id (:id profile)})
        sent-id (uuid/next)
        out     (th/command! {::th/type :create-project
                              ::rpc/profile-id (:id profile)
                              :team-id (:id team)
                              :name "project with client id"
                              :id sent-id})]
    (t/is (th/ex-info? (:error out)))
    (t/is (th/ex-of-type? (:error out) :validation))
    (t/is (th/ex-of-code? (:error out) :params-validation))))

(t/deftest create-project-audit-event-carries-its-id
  ;; The command returns the new project but did not emit its id, so a consumer
  ;; could not key a local projection.
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 1 {:profile-id (:id profile)})
        out     (th/command! {::th/type :create-project
                              ::rpc/profile-id (:id profile)
                              :team-id (:id team)
                              :name "test project"})]
    (t/is (th/success? out))
    (t/is (= (get-in out [:result :id])
             (get-in (meta (:result out)) [:app.loggers.audit/props :id])))))
