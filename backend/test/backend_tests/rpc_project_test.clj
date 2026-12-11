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
   [app.rpc.quotes :as quotes]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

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
      (t/is (nil? (:result out))))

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
    (let [result (th/run-legacy-objects-gc {})]
      (t/is (= 0 (:processed result))))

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

    ;; run permanent deletion (should be noop)
    (let [result (th/run-legacy-objects-gc {})]
      (t/is (= 0 (:processed result))))

    ;; query the list of files of a after soft deletion
    (let [data {::th/type :get-project-files
                ::rpc/profile-id (:id profile1)
                :project-id (:id project)}
          out  (th/command! data)]
      ;; (th/print-result! out)
      (t/is (nil? (:error out)))
      (let [result (:result out)]
        (t/is (= 0 (count result)))))

    ;; run permanent deletion
    (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:days 8}))]
      (let [result (th/run-legacy-objects-gc {})]
        (t/is (= 1 (:processed result)))))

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
