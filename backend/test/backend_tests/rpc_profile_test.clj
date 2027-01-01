;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-profile-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.email :as eml]
   [app.email.blacklist :as email.blacklist]
   [app.email.whitelist :as email.whitelist]
   [app.loggers.audit :as audit]
   [app.nitrate :as nitrate]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.profile :as profile]
   [app.rpc.commands.teams-invitations :as teams-invitations]
   [app.tokens :as tokens]
   [backend-tests.helpers :as th]
   [clojure.java.io :as io]
   [clojure.string :as cstring]
   [clojure.test :as t]
   [cuerdas.core :as str]
   [datoteka.fs :as fs]
   [mockery.core :refer [with-mocks]]))

;; TODO: profile deletion with teams
;; TODO: profile deletion with owner teams

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)


(t/deftest clean-email
  (t/is "foo@example.com" (profile/clean-email "mailto:foo@example.com"))
  (t/is "foo@example.com" (profile/clean-email "mailto:<foo@example.com>"))
  (t/is "foo@example.com" (profile/clean-email "<foo@example.com>"))
  (t/is "foo@example.com" (profile/clean-email "foo@example.com>"))
  (t/is "foo@example.com" (profile/clean-email "<foo@example.com")))

;; Test with wrong credentials
(t/deftest profile-login-failed-1
  (let [profile (th/create-profile* 1)
        data    {::th/type :login-with-password
                 :email "profile1.test@nodomain.com"
                 :password "Foobar12!"}
        out     (th/command! data)]

    #_(th/print-result! out)
    (let [error (:error out)]
      (t/is (th/ex-info? error))
      (t/is (th/ex-of-type? error :validation))
      (t/is (th/ex-of-code? error :wrong-credentials)))))

;; Test with good credentials but profile not activated.
(t/deftest profile-login-failed-2
  (let [profile (th/create-profile* 1)
        data    {::th/type :login-with-password
                 :email "profile1.test@nodomain.com"
                 :password "Test123!"}
        out     (th/command! data)]
    ;; (th/print-result! out)
    (let [error (:error out)]
      (t/is (th/ex-info? error))
      (t/is (th/ex-of-type? error :validation))
      (t/is (th/ex-of-code? error :wrong-credentials)))))

;; Test with good credentials but profile already activated
(t/deftest profile-login-success
  (let [profile (th/create-profile* 1 {:is-active true})
        data    {::th/type :login-with-password
                 :email "profile1.test@nodomain.com"
                 :password "Test123!"}
        out     (th/command! data)]
    ;; (th/print-result! out)
    (t/is (nil? (:error out)))
    (t/is (= (:id profile) (get-in out [:result :id])))))

(t/deftest profile-query-and-manipulation
  (let [profile (th/create-profile* 1)]
    (t/testing "query profile"
      (let [data {::th/type :get-profile
                  ::rpc/profile-id (:id profile)}
            out  (th/command! data)]

        ;; (th/print-result! out)
        (t/is (nil? (:error out)))

        (let [result (:result out)]
          (t/is (= "Profile 1" (:fullname result)))
          (t/is (= "profile1.test@nodomain.com" (:email result)))
          (t/is (not (contains? result :password))))))

    (t/testing "update profile"
      (with-redefs [app.config/flags #{:admin-console}]
        (with-redefs [nitrate/add-nitrate-licence-to-profile
                      (fn [_ profile]
                        (assoc profile :subscription {:plan :pro}))]
          (let [data (assoc profile
                            ::th/type :update-profile
                            ::rpc/profile-id (:id profile)
                            :fullname "Full Name"
                            :lang "en"
                            :theme "dark")
                out  (th/command! data)]

            ;; (th/print-result! out)
            (t/is (nil? (:error out)))
            (t/is (map? (:result out)))
            (t/is (= "Full Name" (get-in out [:result :fullname])))
            (t/is (= "en" (get-in out [:result :lang])))
            (t/is (= "dark" (get-in out [:result :theme])))
            (t/is (= {:plan :pro}
                     (:subscription (:result out))))))))

    (t/testing "query profile after update"
      (let [data {::th/type :get-profile
                  ::rpc/profile-id (:id profile)}
            out  (th/command! data)]

        #_(th/print-result! out)
        (t/is (nil? (:error out)))

        (let [result (:result out)]
          (t/is (= "Full Name" (:fullname result)))
          (t/is (= "en" (:lang result)))
          (t/is (= "dark" (:theme result))))))

    (t/testing "update profile preserves omitted optional fields"
      (let [data {::th/type :update-profile
                  ::rpc/profile-id (:id profile)
                  :fullname "Updated Name"}
            out  (th/command! data)]

        (t/is (nil? (:error out)))
        (t/is (= "Updated Name" (get-in out [:result :fullname])))
        (t/is (= "en" (get-in out [:result :lang])))
        (t/is (= "dark" (get-in out [:result :theme])))))

    (t/testing "update photo"
      (let [data (th/with-multipart {::th/type :update-profile-photo
                                     ::rpc/profile-id (:id profile)
                                     :file {:filename "sample.jpg"
                                            :size 123123
                                            :path (th/tempfile "backend_tests/test_files/sample.jpg")
                                            :mtype "image/jpeg"}})
            out  (th/command! data)]

        ;; (th/print-result! out)
        (t/is (nil? (:error out)))))

    (t/testing "delete photo clears photo-id"
      (let [data {::th/type :delete-profile-photo
                  ::rpc/profile-id (:id profile)}
            out  (th/command! data)]
        (t/is (nil? (:error out)))
        (t/is (nil? (:result out))))

      (let [data {::th/type :get-profile
                  ::rpc/profile-id (:id profile)}
            out  (th/command! data)]
        (t/is (nil? (:error out)))
        (t/is (nil? (:photo-id (:result out))))))))

(t/deftest profile-deletion-1
  (let [prof (th/create-profile* 1)
        file (th/create-file* 1 {:profile-id (:id prof)
                                 :project-id (:default-project-id prof)
                                 :is-shared false})]

    ;; profile is not deleted because it does not meet all
    ;; conditions to be deleted.
    (let [result (th/run-legacy-objects-gc {})]
      (t/is (= 0 (:processed result))))

    ;; Request profile to be deleted
    (let [params {::th/type :delete-profile
                  ::rpc/profile-id (:id prof)}
          out    (th/command! params)]
      (t/is (nil? (:error out))))

    ;; query files after profile soft deletion
    (let [params {::th/type :get-project-files
                  ::rpc/profile-id (:id prof)
                  :project-id (:default-project-id prof)}
          out    (th/command! params)]
      ;; (th/print-result! out)
      (t/is (nil? (:error out)))
      (t/is (= 1 (count (:result out)))))

    (th/run-pending-jobs)

    (let [row (th/db-get :team
                         {:id (:default-team-id prof)}
                         {::db/remove-deleted false})]
      (t/is (ct/inst? (:deleted-at row))))

    ;; Exercise the legacy collector on a file without an initial history base.
    (th/delete-initial-file-base (:id file))
    (let [result (th/run-legacy-objects-gc {})]
      (t/is (= 6 (:processed result))))

    (let [row (th/db-get :team
                         {:id (:default-team-id prof)}
                         {::db/remove-deleted false})]
      (t/is (nil? row)))

    ;; query profile after delete
    (let [params {::th/type :get-profile
                  ::rpc/profile-id (:id prof)}
          out    (th/command! params)]
      ;; (th/print-result! out)
      (let [result (:result out)]
        (t/is (= uuid/zero (:id result)))))))

(t/deftest profile-deletion-2
  (let [prof1 (th/create-profile* 1)
        prof2 (th/create-profile* 2)
        file1 (th/create-file* 1 {:profile-id (:id prof1)
                                  :project-id (:default-project-id prof1)
                                  :is-shared false})
        team1 (th/create-team* 1 {:profile-id (:id prof1)})

        role1 (th/create-team-role* {:team-id (:id team1)
                                     :profile-id (:id prof2)

                                     :role :editor})]
    ;; Assert all roles for team
    (let [roles (th/db-query :team-profile-rel {:team-id (:id team1)})]
      (t/is (= 2 (count roles))))

    ;; Request profile to be deleted
    (let [params {::th/type :delete-profile
                  ::rpc/profile-id (:id prof1)}
          out    (th/command! params)]
      ;; (th/print-result! out)

      (let [error (:error out)
            edata (ex-data error)]
        (t/is (th/ex-info? error))
        (t/is (= (:type edata) :validation))
        (t/is (= (:code edata) :owner-teams-with-people)))

      (let [params {::th/type :delete-team
                    ::rpc/profile-id (:id prof1)
                    :id (:id team1)}
            out    (th/command! params)]
        ;; (th/print-result! out)

        (let [team (th/db-get :team {:id (:id team1)} {::db/remove-deleted false})]
          (t/is (ct/inst? (:deleted-at team)))))

      ;; Request profile to be deleted
      (let [params {::th/type :delete-profile
                    ::rpc/profile-id (:id prof1)}
            out    (th/command! params)]
        ;; (th/print-result! out)
        (t/is (nil? (:result out)))
        (t/is (nil? (:error out)))))))

(t/deftest profile-deletion-3
  (let [prof1 (th/create-profile* 1)
        prof2 (th/create-profile* 2)
        prof3 (th/create-profile* 3)
        file1 (th/create-file* 1 {:profile-id (:id prof1)
                                  :project-id (:default-project-id prof1)
                                  :is-shared false})
        team1 (th/create-team* 1 {:profile-id (:id prof1)})

        role1 (th/create-team-role* {:team-id (:id team1)
                                     :profile-id (:id prof2)
                                     :role :editor})
        role2 (th/create-team-role* {:team-id (:id team1)
                                     :profile-id (:id prof3)
                                     :role :editor})]

    ;; Assert all roles for team
    (let [roles (th/db-query :team-profile-rel {:team-id (:id team1)})]
      (t/is (= 3 (count roles))))

    ;; Request profile to be deleted (it should fail)
    (let [params {::th/type :delete-profile
                  ::rpc/profile-id (:id prof1)}
          out    (th/command! params)]
      ;; (th/print-result! out)

      (let [error (:error out)
            edata (ex-data error)]
        (t/is (th/ex-info? error))
        (t/is (= (:type edata) :validation))
        (t/is (= (:code edata) :owner-teams-with-people))))

    ;; Leave team by role 1
    (let [params {::th/type :leave-team
                  ::rpc/profile-id (:id prof2)
                  :id (:id team1)}
          out    (th/command! params)]

      ;; (th/print-result! out)
      (t/is (nil? (:result out)))
      (t/is (nil? (:error out))))

    ;; Request profile to be deleted (it should fail)
    (let [params {::th/type :delete-profile
                  ::rpc/profile-id (:id prof1)}
          out    (th/command! params)]
      ;; (th/print-result! out)
      (let [error (:error out)
            edata (ex-data error)]
        (t/is (th/ex-info? error))
        (t/is (= (:type edata) :validation))
        (t/is (= (:code edata) :owner-teams-with-people))))

    ;; Leave team by role 0 (the default) and reassing owner to role 3
    ;; without reassinging it (should fail)
    (let [params {::th/type :leave-team
                  ::rpc/profile-id (:id prof1)
                  ;; :reassign-to (:id prof3)
                  :id (:id team1)}
          out    (th/command! params)]

      ;; (th/print-result! out)

      (let [error (:error out)
            edata (ex-data error)]
        (t/is (th/ex-info? error))
        (t/is (= (:type edata) :validation))
        (t/is (= (:code edata) :owner-cant-leave-team))))

    ;; Leave team by role 0 (the default) and reassing owner to role 3
    (let [params {::th/type :leave-team
                  ::rpc/profile-id (:id prof1)
                  :reassign-to (:id prof3)
                  :id (:id team1)}
          out    (th/command! params)]

      ;; (th/print-result! out)
      (t/is (nil? (:result out)))
      (t/is (nil? (:error out))))

    ;; Request profile to be deleted
    (let [params {::th/type :delete-profile
                  ::rpc/profile-id (:id prof1)}
          out    (th/command! params)]
      ;; (th/print-result! out)

      (t/is (nil? (:result out)))
      (t/is (nil? (:error out))))

    ;; query files after profile soft deletion
    (let [params {::th/type :get-project-files
                  ::rpc/profile-id (:id prof1)
                  :project-id (:default-project-id prof1)}
          out    (th/command! params)]
      ;; (th/print-result! out)
      (t/is (nil? (:error out)))
      (t/is (= 1 (count (:result out)))))

    (th/run-pending-jobs)

    (th/delete-initial-file-base (:id file1))
    (let [result (th/run-legacy-objects-gc {})]
      (t/is (= 6 (:processed result))))

    (let [row (th/db-get :team
                         {:id (:default-team-id prof1)}
                         {::db/remove-deleted false})]
      (t/is (nil? row)))

    ;; query profile after delete
    (let [params {::th/type :get-profile
                  ::rpc/profile-id (:id prof1)}
          out    (th/command! params)]
      ;; (th/print-result! out)
      (let [result (:result out)]
        (t/is (= uuid/zero (:id result)))))))


(t/deftest profile-deletion-4
  (let [prof1 (th/create-profile* 1)
        file1 (th/create-file* 1 {:profile-id (:id prof1)
                                  :project-id (:default-project-id prof1)
                                  :is-shared false})
        team1 (th/create-team* 1 {:profile-id (:id prof1)})
        team2 (th/create-team* 2 {:profile-id (:id prof1)})]

    ;; Request profile to be deleted
    (let [params {::th/type :delete-profile
                  ::rpc/profile-id (:id prof1)}
          out    (th/command! params)]
      ;; (th/print-result! out)
      (t/is (nil? (:result out)))
      (t/is (nil? (:error out))))

    (th/run-pending-jobs)

    (let [rows (th/db-exec! ["select id,name,deleted_at from team where deleted_at is not null"])]
      (t/is (= 3 (count rows))))

    (th/delete-initial-file-base (:id file1))
    (let [result (th/run-legacy-objects-gc {})]
      (t/is (= 10 (:processed result))))))

(t/deftest profile-deletion-invalidates-all-sessions
  (let [prof (th/create-profile* 1)

        ;; Insert 3 sessions for this profile directly into the database
        session-ids (doall
                     (for [i (range 3)]
                       (let [sid (uuid/random)]
                         (th/db-exec-one! ["INSERT INTO http_session_v2 (id, profile_id, user_agent) VALUES (?, ?, ?)"
                                           sid (:id prof) (str "user-agent-" i)])
                         sid)))]

    ;; Verify sessions exist
    (let [count-before (:count (th/db-exec-one! ["SELECT count(*) FROM http_session_v2 WHERE profile_id = ?" (:id prof)]))]
      (t/is (= 3 count-before)))

    ;; Request profile to be deleted
    (let [params {::th/type :delete-profile
                  ::rpc/profile-id (:id prof)}
          out    (th/command! params)]
      (t/is (nil? (:error out))))

    ;; Verify ALL sessions were invalidated (not just one)
    (let [count-after (:count (th/db-exec-one! ["SELECT count(*) FROM http_session_v2 WHERE profile_id = ?" (:id prof)]))]
      (t/is (= 0 count-after)))))

(t/deftest profile-deletion-via-gc-cascades
  (let [prof (th/create-profile* 1)
        file (th/create-file* 1 {:profile-id (:id prof)
                                 :project-id (:default-project-id prof)
                                 :is-shared false})
        team-id (:default-team-id prof)
        project-id (:default-project-id prof)
        file-id (:id file)

        deleted-at (ct/minus (ct/now) (ct/duration {:days 1}))]

    (th/db-update! :profile
                   {:deleted-at deleted-at}
                   {:id (:id prof)})

    (let [team-before (th/db-get :team {:id team-id} {::db/remove-deleted false})]
      (t/is (nil? (:deleted-at team-before))))

    (th/delete-initial-file-base file-id)
    (let [result (th/run-legacy-objects-gc {})]
      (t/is (pos? (:processed result))))

    (let [profile-after (th/db-get :profile {:id (:id prof)} {::db/remove-deleted false})]
      (t/is (nil? profile-after)))

    (let [team-after (th/db-get :team {:id team-id} {::db/remove-deleted false})]
      (t/is (nil? team-after)))

    (let [project-after (th/db-get :project {:id project-id} {::db/remove-deleted false})]
      (t/is (nil? project-after)))

    (let [file-after (th/db-get :file {:id file-id} {::db/remove-deleted false})]
      (t/is (nil? file-after)))))

(t/deftest email-blacklist-1
  (t/is (false? (email.blacklist/enabled? th/*system*)))
  (t/is (true? (email.blacklist/enabled? (assoc th/*system* :app.email/blacklist []))))
  (t/is (true? (email.blacklist/contains? (assoc th/*system* :app.email/blacklist #{"foo.com"}) "AA@FOO.COM"))))

(t/deftest email-whitelist-1
  (t/is (false? (email.whitelist/enabled? th/*system*)))
  (t/is (true? (email.whitelist/enabled? (assoc th/*system* :app.email/whitelist []))))
  (t/is (true? (email.whitelist/contains? (assoc th/*system* :app.email/whitelist #{"foo.com"}) "AA@FOO.COM"))))

(t/deftest prepare-register-and-register-profile-1
  (let [data  {::th/type :prepare-register-profile
               :email "user@example.com"
               :fullname "foobar"
               :password "Foobar12!"
               :utm_campaign "utma"
               :mtm_campaign "mtma"}
        out   (th/command! data)
        token (get-in out [:result :token])]
    (t/is (string? token))

    ;; try register without token
    (let [data  {::th/type :register-profile}
          out   (th/command! data)]
      ;; (th/print-result! out)
      (let [error (:error out)]
        (t/is (th/ex-info? error))
        (t/is (th/ex-of-type? error :validation))
        (t/is (th/ex-of-code? error :params-validation))))

    ;; try correct register
    (let [data  {::th/type :register-profile
                 :token token}
          out   (th/command! data)]
      (t/is (nil? (:error out))))

    (let [profile (some-> (th/db-get :profile {:email "user@example.com"})
                          (profile/decode-row))]
      (t/is (= "penpot" (:auth-backend profile)))
      (t/is (= "foobar" (:fullname profile)))
      (t/is (false? (:is-active profile)))
      (t/is (uuid? (:default-team-id profile)))
      (t/is (uuid? (:default-project-id profile)))

      (let [props (:props profile)]
        (t/is (= "utma" (:penpot/utm-campaign props)))
        (t/is (= "mtma" (:penpot/mtm-campaign props)))))))

(defn- prepare-register-token
  [email]
  (-> (th/command! {::th/type :prepare-register-profile
                    :email email
                    :fullname "foobar"
                    :password "Foobar12!"})
      (get-in [:result :token])))

(t/deftest register-profile-defaults-to-wasm-renderer
  (let [token  (prepare-register-token "user@example.com")
        result (th/command-raw! {::th/type :register-profile
                                 :token token})
        props  (:app.loggers.audit/replace-props (meta result))]
    (t/is (= :wasm (:renderer-default props)))

    (let [profile (-> (th/db-get :profile {:email "user@example.com"})
                      (profile/decode-row))]
      (t/is (= :wasm (get-in profile [:props :renderer])))
      (t/is (= (:default-team-id profile) (:default-team-id props)))
      (t/is (true? (:is-default (th/db-get :team {:id (:default-team-id profile)})))))))

(t/deftest register-profile-emits-default-team-and-project
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config (conj cf/flags :nexus)
      (let [token    (prepare-register-token "register-audit@example.com")
            result   (th/command-raw! {::th/type :register-profile :token token})
            props    (:app.loggers.audit/replace-props (meta result))
            events   (map second (:call-args-list @audit-mock))
            teams    (filter #(= "create-team" (:name %)) events)
            projects (filter #(= "create-project" (:name %)) events)
            team     (th/db-get :team {:id (:default-team-id props)})
            profile  (th/db-get :profile {:email "register-audit@example.com"})]
        (t/is (uuid? (:default-team-id props)))
        (t/is (true? (:is-default team)))
        (t/is (= 1 (count teams) (count projects)))
        (t/is (= (:id profile) (:profile-id (first teams)) (:profile-id (first projects))))
        (t/is (= (:id team) (get-in (first teams) [:props :id])
                 (get-in (first projects) [:props :team-id])))
        (t/is (= (:default-project-id profile) (get-in (first projects) [:props :id])))
        (t/is (true? (get-in (first projects) [:props :is-default])))))))

(t/deftest register-profile-retry-has-no-renderer-default
  (with-redefs [cf/flags (conj cf/flags :email-verification)]
    (th/create-profile* 1 {:is-active false})
    (let [token  (prepare-register-token "profile1.test@nodomain.com")
          result (th/command-raw! {::th/type :register-profile
                                   :token token})
          props  (:app.loggers.audit/replace-props (meta result))]
      (t/is (map? props))
      (t/is (not (contains? props :renderer-default))))))

(t/deftest create-profile-keeps-given-renderer
  (let [profile (th/create-profile* 1 {:props {:renderer :svg}})]
    (t/is (= :svg (get-in profile [:props :renderer])))))

(t/deftest prepare-register-and-register-profile-2
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [current-token (atom nil)]
      ;; PREPARE REGISTER
      (let [data  {::th/type :prepare-register-profile
                   :email "hello@example.com"
                   :fullname "foobar"
                   :password "Foobar12!"}
            out   (th/command! data)
            token (get-in out [:result :token])]
        (t/is (th/success? out))
        (reset! current-token token))

      ;; DO REGISTRATION
      (let [data  {::th/type :register-profile
                   :token @current-token}
            out   (th/command! data)]
        (t/is (nil? (:error out)))
        (t/is (= 1 (:call-count @mock))))

      (th/reset-mock! mock)

      ;; PREPARE REGISTER: second attempt
      (let [data  {::th/type :prepare-register-profile
                   :email "hello@example.com"
                   :fullname "foobar"
                   :password "Foobar12!"}
            out   (th/command! data)
            token (get-in out [:result :token])]
        (t/is (th/success? out))
        (reset! current-token token))

      ;; DO REGISTRATION: second attempt
      (let [data  {::th/type :register-profile
                   :token @current-token
                   :fullname "foobar"
                   :accept-terms-and-privacy true
                   :accept-newsletter-subscription true}
            out   (th/command! data)]
        (t/is (nil? (:error out)))
        (t/is (= 0 (:call-count @mock))))

      (with-mocks [_ {:target 'app.rpc.commands.auth/elapsed-verify-threshold?
                      :return true}]
        ;; DO REGISTRATION: third attempt
        (let [data  {::th/type :register-profile
                     :token @current-token
                     :fullname "foobar"
                     :accept-terms-and-privacy true
                     :accept-newsletter-subscription true}
              out   (th/command! data)]
          (t/is (nil? (:error out)))
          (t/is (= 1 (:call-count @mock))))))))

(t/deftest prepare-register-and-register-profile-3
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [current-token (atom nil)]
      ;; PREPARE REGISTER
      (let [data  {::th/type :prepare-register-profile
                   :email "hello@example.com"
                   :fullname "foobar"
                   :password "Foobar12!"}
            out   (th/command! data)
            token (get-in out [:result :token])]
        (t/is (th/success? out))
        (reset! current-token token))

      ;; DO REGISTRATION
      (let [data  {::th/type :register-profile
                   :token @current-token}
            out   (th/command! data)
            mdata (-> out :result meta)]
        (t/is (nil? (:error out)))
        (t/is (= 1 (:call-count @mock)))
        ;; The pending account describes itself with :activation, and
        ;; the event no longer carries an :action.
        (t/is (= "email-verification"
                 (get-in mdata [:app.loggers.audit/replace-props :activation])))
        (t/is (not (contains? (get-in mdata [:app.loggers.audit/context] {}) :action))))

      (th/reset-mock! mock)

      (th/db-update! :profile
                     {:is-blocked true}
                     {:email "hello@example.com"})

      ;; PREPARE REGISTER: second attempt
      (let [data  {::th/type :prepare-register-profile
                   :email "hello@example.com"
                   :fullname "foobar"
                   :password "Foobar12!"}
            out   (th/command! data)
            token (get-in out [:result :token])]
        (t/is (th/success? out))
        (reset! current-token token))

      (with-mocks [_ {:target 'app.rpc.commands.auth/elapsed-verify-threshold?
                      :return true}]
        ;; DO REGISTRATION: second attempt
        (let [data  {::th/type :register-profile
                     :token @current-token}
              out   (th/command! data)]
          (t/is (nil? (:error out)))
          (t/is (= 0 (:call-count @mock))))))))

(t/deftest prepare-register-and-register-profile-disable-email-verification
  ;; When disable-email-verification is set and the profile is inactive
  ;; (e.g. created before the flag was set), re-registering should be
  ;; rejected with :email-already-exists.
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (with-redefs [app.config/flags #{:registration :login-with-password}]
      (let [current-token (atom nil)]
        ;; PREPARE REGISTER: first attempt (no profile exists yet)
        (let [data  {::th/type :prepare-register-profile
                     :email "hello@example.com"
                     :fullname "foobar"
                     :password "Foobar12!"}
              out   (th/command! data)
              token (get-in out [:result :token])]
          (t/is (th/success? out))
          (reset! current-token token))

        ;; DO REGISTRATION: creates active profile (email-verification disabled)
        (let [data  {::th/type :register-profile
                     :token @current-token}
              out   (th/command! data)
              mdata (-> out :result meta)]
          (t/is (nil? (:error out)))
          ;; No verification email sent
          (t/is (= 0 (:call-count @mock)))
          ;; Session is minted
          (t/is (seq (:app.rpc/response-transform-fns mdata)))
          ;; The immediately usable account describes itself with
          ;; :activation, and the event no longer carries an :action.
          (t/is (= "immediate"
                   (get-in mdata [:app.loggers.audit/replace-props :activation])))
          (t/is (false? (get-in mdata [:app.loggers.audit/replace-props :from-invitation])))
          (t/is (not (contains? (get-in mdata [:app.loggers.audit/context] {}) :action))))

        ;; Force the profile back to inactive to simulate the case where it was
        ;; created before disable-email-verification was set
        (th/db-update! :profile
                       {:is-active false}
                       {:email "hello@example.com"})

        (th/reset-mock! mock)

        ;; PREPARE REGISTER: second attempt (inactive profile exists)
        (let [data  {::th/type :prepare-register-profile
                     :email "hello@example.com"
                     :fullname "foobar"
                     :password "Foobar12!"}
              out   (th/command! data)
              token (get-in out [:result :token])]
          (t/is (th/success? out))
          (reset! current-token token))

        ;; DO REGISTRATION: second attempt should be rejected
        (let [data  {::th/type :register-profile
                     :token @current-token}
              out   (th/command! data)
              error (:error out)]
          (t/is (th/ex-info? error))
          (t/is (th/ex-of-type? error :validation))
          (t/is (th/ex-of-code? error :email-already-exists))
          ;; No email sent, profile remains inactive
          (t/is (= 0 (:call-count @mock)))
          (let [profile (th/db-get :profile {:email "hello@example.com"})]
            (t/is (false? (:is-active profile)))))))))

(defn- create-invitation-fixture
  [email valid-until]
  (let [owner (th/create-profile* 1 {:is-active true})
        team  (th/create-team* 1 {:profile-id (:id owner)})
        invitation (th/db-insert! :team-invitation
                                  {:id (uuid/random)
                                   :team-id (:id team)
                                   :email-to email
                                   :created-by (:id owner)
                                   :role "editor"
                                   :valid-until valid-until})]
    {:owner owner
     :team team
     :invitation invitation}))

(defn- create-test-invitation-token
  ([{:keys [owner team]} email]
   (create-test-invitation-token {:owner owner
                                  :team team}
                                 email
                                 {}))
  ([{:keys [owner team]} email claims]
   (tokens/generate th/*system*
                    (merge {:iss :team-invitation
                            :exp (ct/in-future "48h")
                            :profile-id (:id owner)
                            :role :editor
                            :team-id (:id team)
                            :member-email email}
                           claims))))

(t/deftest prepare-register-with-invitation-and-disabled-registration
  (with-redefs [app.config/flags #{:login-with-password :email-verification}]
    (with-mocks [mock {:target 'app.email/send-template :return nil}]
      (let [email   "invited@example.com"
            fixture (create-invitation-fixture email (ct/in-future "48h"))
            itoken  (create-test-invitation-token fixture email)
            data    {::th/type :prepare-register-profile
                     :invitation-token itoken
                     :fullname "foobar"
                     :email email
                     :password "Foobar12!"}
            out     (th/command! data)]

        (t/is (th/success? out))
        (t/is (string? (get-in out [:result :token])))

        (let [register-out (th/command! {::th/type :register-profile
                                         :token (get-in out [:result :token])})]
          (t/is (th/success? register-out))
          (t/is (= 1 (:call-count @mock))))))))

(t/deftest prepare-register-normalizes-invitation-email
  (with-redefs [app.config/flags #{:login-with-password :email-verification}]
    (let [email   "mixed-case@example.com"
          fixture (create-invitation-fixture email (ct/in-future "48h"))
          itoken  (create-test-invitation-token
                   fixture
                   email
                   {:member-email (cstring/upper-case email)})
          out     (th/command! {::th/type :prepare-register-profile
                                :invitation-token itoken
                                :fullname "foobar"
                                :email email
                                :password "Foobar12!"})]
      (t/is (th/success? out)))))

(t/deftest prepare-register-with-canceled-invitation-is-rejected
  (with-redefs [app.config/flags #{:login-with-password :email-verification}]
    (let [email   "canceled@example.com"
          fixture (create-invitation-fixture email (ct/in-future "48h"))
          itoken  (create-test-invitation-token fixture email)
          data    {::th/type :prepare-register-profile
                   :invitation-token itoken
                   :fullname "foobar"
                   :email email
                   :password "Foobar12!"}]
      (t/is (th/success? (th/command! data)))
      (th/db-delete! :team-invitation
                     {:team-id (:id (:team fixture))
                      :email-to email})
      (let [out (th/command! data)]
        (t/is (not (th/success? out)))
        (t/is (= :validation (-> out :error ex-data :type)))
        (t/is (= :invalid-token (-> out :error ex-data :code)))
        (t/is (nil? (th/db-get :profile {:email email})))))))

(t/deftest prepare-register-with-expired-invitation-is-rejected
  (with-redefs [app.config/flags #{:login-with-password :email-verification}]
    (let [email   "expired@example.com"
          fixture (create-invitation-fixture email (ct/in-past "48h"))
          itoken  (create-test-invitation-token fixture email)
          out     (th/command! {::th/type :prepare-register-profile
                                :invitation-token itoken
                                :fullname "foobar"
                                :email email
                                :password "Foobar12!"})]
      (t/is (not (th/success? out)))
      (t/is (= :validation (-> out :error ex-data :type)))
      (t/is (= :invalid-token (-> out :error ex-data :code)))
      (t/is (nil? (th/db-get :profile {:email email}))))))

(t/deftest active-invitation-locks-row-during-transaction
  (let [email   "locked@example.com"
        fixture (create-invitation-fixture email (ct/in-future "48h"))
        claims  {:team-id (:id (:team fixture))
                 :member-email email}
        locked  (promise)
        release (promise)
        holder  (future
                  (db/tx-run! th/*system*
                              (fn [cfg]
                                (let [invitation (teams-invitations/active-invitation
                                                  cfg
                                                  claims
                                                  {::db/for-update true})]
                                  (deliver locked invitation)
                                  (deref release 10000 ::timeout)
                                  invitation))))
        invitation (deref locked 10000 nil)
        cancellation (when invitation
                       (future
                         (try
                           {:result
                            (db/tx-run! th/*system*
                                        (fn [cfg]
                                          (let [conn (::db/conn cfg)]
                                            (db/exec-one! conn ["SET LOCAL lock_timeout = '100ms'"])
                                            (db/delete! conn :team-invitation
                                                        {:team-id (:id (:team fixture))
                                                         :email-to email}))))}
                           (catch Throwable cause
                             {:error cause}))))
        cancellation-result (when cancellation
                              (deref cancellation 10000 nil))
        _ (deliver release true)
        holder-result (deref holder 10000 nil)
        _ (when cancellation
            (deref cancellation 10000 nil))]

    (t/is (some? invitation))
    (t/is (contains? cancellation-result :error))
    (t/is (some? holder-result))))

(t/deftest register-profile-revalidates-invitation-before-creating-profile
  (with-redefs [app.config/flags #{:login-with-password :email-verification}]
    (let [email   "canceled-between@example.com"
          fixture (create-invitation-fixture email (ct/in-future "48h"))
          itoken  (create-test-invitation-token fixture email)
          prep    (th/command! {::th/type :prepare-register-profile
                                :invitation-token itoken
                                :fullname "foobar"
                                :email email
                                :password "Foobar12!"})
          rtoken  (-> prep :result :token)]
      (t/is (th/success? prep))
      (th/db-delete! :team-invitation
                     {:team-id (:id (:team fixture))
                      :email-to email})
      (let [out (th/command! {::th/type :register-profile
                              :token rtoken})]
        (t/is (not (th/success? out)))
        (t/is (= :validation (-> out :error ex-data :type)))
        (t/is (= :invalid-token (-> out :error ex-data :code)))
        (t/is (nil? (th/db-get :profile {:email email})))))))

(t/deftest prepare-and-register-with-invitation-and-enabled-registration-1
  ;; With email-verification ENABLED (the default), a brand-new
  ;; profile created via the invitation flow is NOT active yet, so
  ;; `register-profile` must NOT mint a session and must NOT echo
  ;; back the invitation token. Instead it must dispatch the
  ;; verify-email mail with the invitation token EMBEDDED into the
  ;; verify-email JWE (so the team-invitation flow can resume after
  ;; the user clicks the email link).
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [itoken (tokens/generate th/*system*
                                  {:iss :team-invitation
                                   :exp (ct/in-future "48h")
                                   :role :editor
                                   :team-id uuid/zero
                                   :member-email "user@example.com"})
          prep-data {::th/type :prepare-register-profile
                     :invitation-token itoken
                     :fullname "foobar"
                     :email "user@example.com"
                     :password "Foobar12!"}

          {prep-result :result prep-error :error} (th/command! prep-data)]
      (t/is (nil? prep-error))
      (t/is (map? prep-result))
      (t/is (string? (:token prep-result)))

      (let [reg-data {::th/type :register-profile
                      :token (:token prep-result)}

            {reg-result :result reg-error :error} (th/command! reg-data)
            mdata    (meta reg-result)]
        (t/is (nil? reg-error))
        (t/is (map? reg-result))

        ;; No invitation token echoed back, no session minted.
        (t/is (nil? (:invitation-token reg-result)))
        (t/is (empty? (:app.rpc/response-transform-fns mdata)))

        ;; The verify-email mail was dispatched, and its token claims
        ;; carry the invitation-token through to the verification step.
        (t/is (= 1 (:call-count @mock)))
        (let [send-args   (-> @mock :call-args)
              email-token (->> send-args (some (fn [m] (when (map? m) (:token m)))))
              vclaims     (tokens/decode th/*system* email-token)]
          (t/is (= :verify-email (:iss vclaims)))
          (t/is (= itoken (:invitation-token vclaims))))))))

(t/deftest prepare-and-register-with-invitation-and-enabled-registration-1b
  ;; With email-verification DISABLED, the brand-new profile is
  ;; immediately active, so `register-profile` mints a session and
  ;; returns the regenerated invitation token in the body — the
  ;; frontend then redirects to :auth-verify-token to complete the
  ;; team-invitation flow.
  (with-redefs [app.config/flags #{:registration :login-with-password}]
    (let [itoken (tokens/generate th/*system*
                                  {:iss :team-invitation
                                   :exp (ct/in-future "48h")
                                   :role :editor
                                   :team-id uuid/zero
                                   :member-email "user@example.com"})
          prep-data {::th/type :prepare-register-profile
                     :invitation-token itoken
                     :fullname "foobar"
                     :email "user@example.com"
                     :password "Foobar12!"}

          {prep-result :result prep-error :error} (th/command! prep-data)]
      (t/is (nil? prep-error))
      (t/is (string? (:token prep-result)))

      (let [reg-data {::th/type :register-profile
                      :token (:token prep-result)}

            {reg-result :result reg-error :error} (th/command! reg-data)
            mdata    (meta reg-result)]
        (t/is (nil? reg-error))
        (t/is (map? reg-result))

        ;; Active branch: invitation-token is echoed back and a session
        ;; is minted via `session/create-fn`. The event describes the
        ;; outcome with :activation and :from-invitation, not with an
        ;; :action.
        (t/is (string? (:invitation-token reg-result)))
        (t/is (seq (:app.rpc/response-transform-fns mdata)))
        (t/is (= "immediate"
                 (get-in mdata [:app.loggers.audit/replace-props :activation])))
        (t/is (true? (get-in mdata [:app.loggers.audit/replace-props :from-invitation])))
        (t/is (not (contains? (get-in mdata [:app.loggers.audit/context] {}) :action)))))))

(t/deftest prepare-and-register-with-invitation-and-enabled-registration-2
  (let [itoken (tokens/generate th/*system*
                                {:iss :team-invitation
                                 :exp (ct/in-future "48h")
                                 :role :editor
                                 :team-id uuid/zero
                                 :member-email "user2@example.com"})

        data  {::th/type :prepare-register-profile
               :invitation-token itoken
               :email "user@example.com"
               :fullname "foobar"
               :password "Foobar12!"}
        out   (th/command! data)]

    (t/is (not (th/success? out)))
    (let [edata (-> out :error ex-data)]
      (t/is (= :restriction (:type edata)))
      (t/is (= :email-does-not-match-invitation (:code edata))))))

(t/deftest prepare-register-with-invitation-and-disabled-registration-and-wrong-email
  ;; The email check runs before the invitation row lookup, so a
  ;; mismatched email is reported even when the invitation row is gone.
  ;; Flags stay `#{:login-with-password}`: password registration is
  ;; allowed only via invitation.
  (with-redefs [app.config/flags #{:login-with-password}]
    (let [itoken (tokens/generate th/*system*
                                  {:iss :team-invitation
                                   :exp (ct/in-future "48h")
                                   :role :editor
                                   :team-id uuid/zero
                                   :member-email "user2@example.com"})
          data  {::th/type :prepare-register-profile
                 :invitation-token itoken
                 :email "user@example.com"
                 :fullname "foobar"
                 :password "Foobar12!"}
          out   (th/command! data)]

      (t/is (not (th/success? out)))
      (let [edata (-> out :error ex-data)]
        (t/is (= :restriction (:type edata)))
        (t/is (= :email-does-not-match-invitation (:code edata)))))))

(t/deftest prepare-register-with-invitation-and-disabled-login-with-password
  (with-redefs [app.config/flags #{:registration}]
    (let [itoken (tokens/generate th/*system*
                                  {:iss :team-invitation
                                   :exp (ct/in-future "48h")
                                   :role :editor
                                   :team-id uuid/zero
                                   :member-email "user2@example.com"})

          data  {::th/type :prepare-register-profile
                 :invitation-token itoken
                 :fullname "foobar"
                 :email "user@example.com"
                 :password "Foobar12!"}
          out   (th/command! data)]

      (t/is (not (th/success? out)))
      (let [edata (-> out :error ex-data)]
        (t/is (= :restriction (:type edata)))
        (t/is (= :registration-disabled (:code edata)))))))

(t/deftest register-profile-rejects-disabled-login-with-password
  (let [email   "login-disabled@example.com"
        fixture (create-invitation-fixture email (ct/in-future "48h"))]
    (with-redefs [app.config/flags #{:login-with-password :registration}]
      (let [itoken (create-test-invitation-token fixture email)
            prep   (th/command! {::th/type :prepare-register-profile
                                 :invitation-token itoken
                                 :fullname "foobar"
                                 :email email
                                 :password "Foobar12!"})]
        (t/is (th/success? prep))
        (with-redefs [app.config/flags #{:registration}]
          (let [out (th/command! {::th/type :register-profile
                                  :token (-> prep :result :token)})]
            (t/is (not (th/success? out)))
            (t/is (= :registration-disabled (-> out :error ex-data :code)))
            (t/is (nil? (th/db-get :profile {:email email})))))))))

(defn- create-oidc-register-token
  "Mint a `:prepared-register` token shaped like the ones the OIDC
  callback produces in `redirect-to-register` (no real provider needed)."
  [email extra]
  (tokens/generate th/*system*
                   (merge {:iss :prepared-register
                           :exp (ct/in-future "48h")
                           :backend "oidc"
                           :email email
                           :fullname "OIDC User"
                           :email-verified true
                           :props {}}
                          extra)))

(t/deftest register-profile-repeat-different-password-clears-credentials
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [email          "repeat-password@example.com"
          attacker-token (-> (th/command! {::th/type :prepare-register-profile
                                           :email email
                                           :fullname "First Registrant"
                                           :password "Attacker1!"})
                             :result :token)
          _              (th/command! {::th/type :register-profile
                                       :token attacker-token})
          _              (th/reset-mock! mock)
          owner-token    (-> (th/command! {::th/type :prepare-register-profile
                                           :email email
                                           :fullname "Owner"
                                           :password "Owner123!"})
                             :result :token)
          out            (with-mocks [_ {:target 'app.rpc.commands.auth/elapsed-verify-threshold?
                                         :return true}]
                           (th/command! {::th/type :register-profile
                                         :token owner-token}))
          profile        (profile/decode-row (th/db-get :profile {:email email}))
          email-token    (->> (:call-args @mock)
                              (some (fn [m] (when (map? m) (:token m)))))
          vout           (th/command! {::th/type :verify-token
                                       :token email-token})]
      (t/is (th/success? out))
      (t/is (= 1 (:call-count @mock)))
      (t/is (= "!" (:password profile)))
      (t/is (= "penpot" (:auth-backend profile)))
      (t/is (false? (:is-active profile)))
      (t/is (th/success? vout))

      (let [active-profile (th/db-get :profile {:email email})
            login-attacker (th/command! {::th/type :login-with-password
                                         :email email
                                         :password "Attacker1!"})
            login-owner    (th/command! {::th/type :login-with-password
                                         :email email
                                         :password "Owner123!"})
            set-password   (th/command! {::th/type :update-profile-password
                                         ::rpc/profile-id (:id profile)
                                         :password "NewOwner1!"})
            login-new      (th/command! {::th/type :login-with-password
                                         :email email
                                         :password "NewOwner1!"})]
        (t/is (true? (:is-active active-profile)))
        (t/is (th/ex-info? (:error login-attacker)))
        (t/is (th/ex-of-code? (:error login-attacker) :account-without-password))
        (t/is (th/ex-info? (:error login-owner)))
        (t/is (th/ex-of-code? (:error login-owner) :account-without-password))
        (t/is (th/success? set-password))
        (t/is (th/success? login-new))))))

(t/deftest register-profile-repeat-different-password-before-threshold-clears-credentials
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [email          "repeat-password-before-threshold@example.com"
          attacker-token (-> (th/command! {::th/type :prepare-register-profile
                                           :email email
                                           :fullname "First Registrant"
                                           :password "Attacker1!"})
                             :result :token)
          _              (th/command! {::th/type :register-profile
                                       :token attacker-token})
          first-profile  (profile/decode-row (th/db-get :profile {:email email}))
          email-token    (->> (:call-args @mock)
                              (some (fn [m] (when (map? m) (:token m)))))
          _              (th/reset-mock! mock)
          owner-token    (-> (th/command! {::th/type :prepare-register-profile
                                           :email email
                                           :fullname "Owner"
                                           :password "Owner123!"})
                             :result :token)
          out            (th/command! {::th/type :register-profile
                                       :token owner-token})
          profile        (profile/decode-row (th/db-get :profile {:email email}))
          mdata          (meta (:result out))
          vout           (th/command! {::th/type :verify-token
                                       :token email-token})]
      (t/is (th/success? out))
      (t/is (zero? (:call-count @mock)))
      (t/is (= "ignore" (get-in mdata [:app.loggers.audit/context :action])))
      (t/is (= "!" (:password profile)))
      (t/is (= "penpot" (:auth-backend profile)))
      (t/is (false? (:is-active profile)))
      (t/is (= (:modified-at first-profile) (:modified-at profile)))
      (t/is (th/success? vout))

      (let [login-attacker (th/command! {::th/type :login-with-password
                                         :email email
                                         :password "Attacker1!"})
            login-owner    (th/command! {::th/type :login-with-password
                                         :email email
                                         :password "Owner123!"})
            set-password   (th/command! {::th/type :update-profile-password
                                         ::rpc/profile-id (:id profile)
                                         :password "NewOwner1!"})
            login-new      (th/command! {::th/type :login-with-password
                                         :email email
                                         :password "NewOwner1!"})]
        (t/is (th/ex-info? (:error login-attacker)))
        (t/is (th/ex-of-code? (:error login-attacker) :account-without-password))
        (t/is (th/ex-info? (:error login-owner)))
        (t/is (th/ex-of-code? (:error login-owner) :account-without-password))
        (t/is (th/success? set-password))
        (t/is (th/success? login-new))))))

(t/deftest register-profile-repeat-same-credentials-before-threshold-is-noop
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [email        "repeat-same-before-threshold@example.com"
          first-token  (-> (th/command! {::th/type :prepare-register-profile
                                         :email email
                                         :fullname "First Registrant"
                                         :password "SamePass1!"})
                           :result :token)
          _            (th/command! {::th/type :register-profile
                                     :token first-token})
          first-profile (profile/decode-row (th/db-get :profile {:email email}))
          _            (th/reset-mock! mock)
          second-token (-> (th/command! {::th/type :prepare-register-profile
                                         :email email
                                         :fullname "Second Registrant"
                                         :password "SamePass1!"})
                           :result :token)
          out          (th/command! {::th/type :register-profile
                                     :token second-token})
          profile      (profile/decode-row (th/db-get :profile {:email email}))
          mdata        (meta (:result out))]
      (t/is (th/success? out))
      (t/is (zero? (:call-count @mock)))
      (t/is (= "ignore" (get-in mdata [:app.loggers.audit/context :action])))
      (t/is (= "SamePass1!" (:password profile)))
      (t/is (= "penpot" (:auth-backend profile)))
      (t/is (false? (:is-active profile)))
      (t/is (= (:modified-at first-profile) (:modified-at profile))))))

(t/deftest register-profile-repeat-same-password-keeps-credentials
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [email       "repeat-same-password@example.com"
          first-token (-> (th/command! {::th/type :prepare-register-profile
                                        :email email
                                        :fullname "First Registrant"
                                        :password "SamePass1!"})
                          :result :token)
          _           (th/command! {::th/type :register-profile
                                    :token first-token})
          _           (th/reset-mock! mock)
          second-token (-> (th/command! {::th/type :prepare-register-profile
                                         :email email
                                         :fullname "Second Registrant"
                                         :password "SamePass1!"})
                           :result :token)
          out         (with-mocks [_ {:target 'app.rpc.commands.auth/elapsed-verify-threshold?
                                      :return true}]
                        (th/command! {::th/type :register-profile
                                      :token second-token}))
          profile     (profile/decode-row (th/db-get :profile {:email email}))]
      (t/is (th/success? out))
      (t/is (= 1 (:call-count @mock)))
      (t/is (= "SamePass1!" (:password profile)))
      (t/is (= "penpot" (:auth-backend profile)))
      (t/is (= "First Registrant" (:fullname profile)))
      (t/is (false? (:is-active profile))))))

(t/deftest register-profile-repeat-sso-different-subject-clears-identity
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [email   "repeat-sso-different-subject@example.com"
          _       (th/create-profile* 1 {:email email
                                         :fullname "First SSO"
                                         :password "!"
                                         :is-active false
                                         :backend "oidc"
                                         :props {:oidc/sub "subject-1"
                                                 :oidc/provider-id "provider-1"
                                                 :oidc/email email
                                                 :penpot/utm-campaign "utma"}})
          token   (create-oidc-register-token email
                                              {:props {:oidc/sub "subject-2"
                                                       :oidc/provider-id "provider-1"
                                                       :oidc/email email}
                                               :email-verified false})
          out     (with-mocks [_ {:target 'app.rpc.commands.auth/elapsed-verify-threshold?
                                  :return true}]
                    (th/command! {::th/type :register-profile
                                  :token token}))
          profile (profile/decode-row (th/db-get :profile {:email email}))
          mdata   (meta (:result out))]
      (t/is (th/success? out))
      (t/is (= 1 (:call-count @mock)))
      (t/is (= "penpot" (:auth-backend profile)))
      (t/is (= "!" (:password profile)))
      (t/is (false? (:is-active profile)))
      (t/is (nil? (get-in profile [:props :oidc/sub])))
      (t/is (nil? (get-in profile [:props :oidc/provider-id])))
      (t/is (nil? (get-in profile [:props :oidc/email])))
      (t/is (= "utma" (get-in profile [:props :penpot/utm-campaign])))
      (t/is (nil? (get-in mdata [:app.loggers.audit/replace-props :oidc/sub])))
      (t/is (= "penpot" (get-in mdata [:app.loggers.audit/replace-props :auth-backend]))))))

(t/deftest register-profile-repeat-sso-different-subject-before-threshold-clears-identity
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [email       "repeat-sso-before-threshold@example.com"
          _           (th/create-profile* 1 {:email email
                                             :password "!"
                                             :is-active false
                                             :backend "oidc"
                                             :props {:oidc/sub "subject-1"
                                                     :oidc/provider-id "provider-1"
                                                     :oidc/email email
                                                     :penpot/utm-campaign "utma"}})
          modified-at (:modified-at (th/db-get :profile {:email email}))
          token       (create-oidc-register-token email
                                                  {:props {:oidc/sub "subject-2"
                                                           :oidc/provider-id "provider-1"
                                                           :oidc/email email}
                                                   :email-verified false})
          out         (th/command! {::th/type :register-profile
                                    :token token})
          profile     (profile/decode-row (th/db-get :profile {:email email}))
          mdata       (meta (:result out))]
      (t/is (th/success? out))
      (t/is (zero? (:call-count @mock)))
      (t/is (= "ignore" (get-in mdata [:app.loggers.audit/context :action])))
      (t/is (= "penpot" (:auth-backend profile)))
      (t/is (= "!" (:password profile)))
      (t/is (false? (:is-active profile)))
      (t/is (= modified-at (:modified-at profile)))
      (t/is (nil? (get-in profile [:props :oidc/sub])))
      (t/is (nil? (get-in profile [:props :oidc/provider-id])))
      (t/is (= "utma" (get-in profile [:props :penpot/utm-campaign]))))))

(t/deftest register-profile-repeat-sso-same-subject-keeps-identity
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [email   "repeat-sso-same-subject@example.com"
          _       (th/create-profile* 1 {:email email
                                         :password "SsoPass1!"
                                         :is-active false
                                         :backend "oidc"
                                         :props {:oidc/sub "subject-1"
                                                 :oidc/provider-id "provider-1"
                                                 :oidc/email email
                                                 :penpot/utm-campaign "utma"}})
          token   (create-oidc-register-token email
                                              {:props {:oidc/sub "subject-1"
                                                       :oidc/provider-id "provider-1"
                                                       :oidc/email email}
                                               :email-verified false})
          out     (with-mocks [_ {:target 'app.rpc.commands.auth/elapsed-verify-threshold?
                                  :return true}]
                    (th/command! {::th/type :register-profile
                                  :token token}))
          profile (profile/decode-row (th/db-get :profile {:email email}))]
      (t/is (th/success? out))
      (t/is (= 1 (:call-count @mock)))
      (t/is (= "oidc" (:auth-backend profile)))
      (t/is (= "SsoPass1!" (:password profile)))
      (t/is (= "subject-1" (get-in profile [:props :oidc/sub])))
      (t/is (= "provider-1" (get-in profile [:props :oidc/provider-id])))
      (t/is (false? (:is-active profile))))))

(t/deftest register-profile-repeat-sso-other-provider-id-clears-identity
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [email   "repeat-sso-other-provider@example.com"
          _       (th/create-profile* 1 {:email email
                                         :password "!"
                                         :is-active false
                                         :backend "oidc"
                                         :props {:oidc/sub "subject-1"
                                                 :oidc/provider-id "provider-1"
                                                 :oidc/email email}})
          token   (create-oidc-register-token email
                                              {:props {:oidc/sub "subject-1"
                                                       :oidc/provider-id "provider-2"
                                                       :oidc/email email}
                                               :email-verified false})
          out     (with-mocks [_ {:target 'app.rpc.commands.auth/elapsed-verify-threshold?
                                  :return true}]
                    (th/command! {::th/type :register-profile
                                  :token token}))
          profile (profile/decode-row (th/db-get :profile {:email email}))]
      (t/is (th/success? out))
      (t/is (= 1 (:call-count @mock)))
      (t/is (= "penpot" (:auth-backend profile)))
      (t/is (= "!" (:password profile)))
      (t/is (nil? (get-in profile [:props :oidc/sub])))
      (t/is (nil? (get-in profile [:props :oidc/provider-id]))))))

(t/deftest register-profile-repeat-sso-missing-provider-id-clears-identity
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [email   "repeat-sso-missing-provider@example.com"
          _       (th/create-profile* 1 {:email email
                                         :password "!"
                                         :is-active false
                                         :backend "oidc"
                                         :props {:oidc/sub "subject-1"
                                                 :oidc/email email}})
          token   (create-oidc-register-token email
                                              {:props {:oidc/sub "subject-1"
                                                       :oidc/provider-id "provider-1"
                                                       :oidc/email email}
                                               :email-verified false})
          out     (with-mocks [_ {:target 'app.rpc.commands.auth/elapsed-verify-threshold?
                                  :return true}]
                    (th/command! {::th/type :register-profile
                                  :token token}))
          profile (profile/decode-row (th/db-get :profile {:email email}))]
      (t/is (th/success? out))
      (t/is (= 1 (:call-count @mock)))
      (t/is (= "penpot" (:auth-backend profile)))
      (t/is (= "!" (:password profile)))
      (t/is (nil? (get-in profile [:props :oidc/sub]))))))

(t/deftest register-profile-repeat-sso-missing-subject-clears-identity
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [email   "repeat-sso-missing-subject@example.com"
          _       (th/create-profile* 1 {:email email
                                         :password "!"
                                         :is-active false
                                         :backend "oidc"
                                         :props {:oidc/provider-id "provider-1"
                                                 :oidc/email email}})
          token   (create-oidc-register-token email
                                              {:props {:oidc/sub "subject-1"
                                                       :oidc/provider-id "provider-1"
                                                       :oidc/email email}
                                               :email-verified false})
          out     (with-mocks [_ {:target 'app.rpc.commands.auth/elapsed-verify-threshold?
                                  :return true}]
                    (th/command! {::th/type :register-profile
                                  :token token}))
          profile (profile/decode-row (th/db-get :profile {:email email}))]
      (t/is (th/success? out))
      (t/is (= 1 (:call-count @mock)))
      (t/is (= "penpot" (:auth-backend profile)))
      (t/is (= "!" (:password profile)))
      (t/is (nil? (get-in profile [:props :oidc/provider-id]))))))

(t/deftest register-profile-repeat-github-same-id-keeps-identity
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [email   "repeat-github@example.com"
          _       (th/create-profile* 1 {:email email
                                         :password "!"
                                         :is-active false
                                         :backend "github"
                                         :props {:github/id 12345
                                                 :github/provider-id "github"
                                                 :github/sub "stored-sub"
                                                 :github/email email}})
          token   (create-oidc-register-token email
                                              {:backend "github"
                                               :props {:github/id 12345
                                                       :github/provider-id "github"
                                                       :github/sub "incoming-sub"
                                                       :github/email email}
                                               :email-verified false})
          out     (with-mocks [_ {:target 'app.rpc.commands.auth/elapsed-verify-threshold?
                                  :return true}]
                    (th/command! {::th/type :register-profile
                                  :token token}))
          profile (profile/decode-row (th/db-get :profile {:email email}))]
      (t/is (th/success? out))
      (t/is (= 1 (:call-count @mock)))
      (t/is (= "github" (:auth-backend profile)))
      (t/is (= 12345 (get-in profile [:props :github/id])))
      (t/is (= "stored-sub" (get-in profile [:props :github/sub])))
      (t/is (false? (:is-active profile))))))

(t/deftest register-profile-repeat-password-over-sso-clears-identity
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [email   "repeat-password-over-sso@example.com"
          _       (th/create-profile* 1 {:email email
                                         :password "!"
                                         :is-active false
                                         :backend "oidc"
                                         :props {:oidc/sub "subject-1"
                                                 :oidc/provider-id "provider-1"
                                                 :oidc/email email}})
          token   (-> (th/command! {::th/type :prepare-register-profile
                                    :email email
                                    :fullname "Owner"
                                    :password "Owner123!"})
                      :result :token)
          out     (with-mocks [_ {:target 'app.rpc.commands.auth/elapsed-verify-threshold?
                                  :return true}]
                    (th/command! {::th/type :register-profile
                                  :token token}))
          profile (profile/decode-row (th/db-get :profile {:email email}))]
      (t/is (th/success? out))
      (t/is (= 1 (:call-count @mock)))
      (t/is (= "penpot" (:auth-backend profile)))
      (t/is (= "!" (:password profile)))
      (t/is (nil? (get-in profile [:props :oidc/sub])))
      (t/is (nil? (get-in profile [:props :oidc/provider-id]))))))

(t/deftest register-profile-repeat-sso-over-password-clears-password
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [email   "repeat-sso-over-password@example.com"
          _       (th/create-profile* 1 {:email email
                                         :password "Original1!"
                                         :is-active false
                                         :backend "penpot"})
          token   (create-oidc-register-token email
                                              {:props {:oidc/sub "subject-1"
                                                       :oidc/provider-id "provider-1"
                                                       :oidc/email email}
                                               :email-verified false})
          out     (with-mocks [_ {:target 'app.rpc.commands.auth/elapsed-verify-threshold?
                                  :return true}]
                    (th/command! {::th/type :register-profile
                                  :token token}))
          profile (profile/decode-row (th/db-get :profile {:email email}))]
      (t/is (th/success? out))
      (t/is (= 1 (:call-count @mock)))
      (t/is (= "penpot" (:auth-backend profile)))
      (t/is (= "!" (:password profile)))
      (t/is (nil? (get-in profile [:props :oidc/sub])))
      (t/is (nil? (get-in profile [:props :oidc/provider-id]))))))

(t/deftest register-profile-repeat-active-profile-keeps-credentials
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [email   "repeat-active@example.com"
          profile (th/create-profile* 1 {:email email
                                         :is-active false
                                         :password "Original1!"
                                         :backend "penpot"
                                         :props {:oidc/sub "keep-me"
                                                 :oidc/provider-id "provider-keep"
                                                 :penpot/utm-campaign "keep-utm"}})
          token   (-> (th/command! {::th/type :prepare-register-profile
                                    :email email
                                    :fullname "Other"
                                    :password "Different1!"})
                      :result :token)
          _       (th/db-update! :profile {:is-active true} {:id (:id profile)})
          out     (with-mocks [_ {:target 'app.rpc.commands.auth/elapsed-verify-threshold?
                                  :return true}]
                    (th/command! {::th/type :register-profile
                                  :token token}))
          row     (profile/decode-row (th/db-get :profile {:email email}))
          login   (th/command! {::th/type :login-with-password
                                :email email
                                :password "Original1!"})]
      (t/is (th/success? out))
      (t/is (= 1 (:call-count @mock)))
      (t/is (= "Original1!" (:password row)))
      (t/is (= "penpot" (:auth-backend row)))
      (t/is (true? (:is-active row)))
      (t/is (= "keep-me" (get-in row [:props :oidc/sub])))
      (t/is (= "keep-utm" (get-in row [:props :penpot/utm-campaign])))
      (t/is (th/success? login)))))

(t/deftest register-profile-repeat-concurrent-activation-keeps-credentials
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [email           "repeat-concurrent-activation@example.com"
          profile         (th/create-profile* 1 {:email email
                                                 :is-active false
                                                 :password "Original1!"
                                                 :backend "penpot"
                                                 :props {:oidc/sub "keep-me"
                                                         :oidc/provider-id "provider-keep"
                                                         :penpot/utm-campaign "keep-utm"}})
          old-modified-at (ct/in-past (ct/duration "1h"))
          _               (th/db-update! :profile
                                         {:modified-at old-modified-at}
                                         {:id (:id profile)})
          token           (-> (th/command! {::th/type :prepare-register-profile
                                            :email email
                                            :fullname "Other"
                                            :password "Different1!"})
                              :result :token)
          out             (with-mocks [_ {:target 'app.rpc.commands.auth/elapsed-verify-threshold?
                                          :return true}]
                            (with-redefs [eml/has-reports?
                                          (fn [& _]
                                            (th/db-update! :profile
                                                           {:is-active true}
                                                           {:id (:id profile)})
                                            false)]
                              (th/command! {::th/type :register-profile
                                            :token token})))
          row             (profile/decode-row (th/db-get :profile {:email email}))
          mdata           (meta (:result out))]
      (t/is (th/success? out))
      (t/is (= 1 (:call-count @mock)))
      (t/is (= "Original1!" (:password row)))
      (t/is (= "penpot" (:auth-backend row)))
      (t/is (true? (:is-active row)))
      (t/is (= "keep-me" (get-in row [:props :oidc/sub])))
      (t/is (= "keep-utm" (get-in row [:props :penpot/utm-campaign])))
      (t/is (not= old-modified-at (:modified-at row)))
      (t/is (= "register-profile-retry"
               (:app.loggers.audit/name mdata)))
      (t/is (= "resend-email-verification"
               (get-in mdata [:app.loggers.audit/context :action])))
      (t/is (= "penpot"
               (get-in mdata [:app.loggers.audit/replace-props :auth-backend])))
      (t/is (= "keep-me"
               (get-in mdata [:app.loggers.audit/replace-props :oidc/sub])))
      (t/is (th/success? (th/command! {::th/type :login-with-password
                                       :email email
                                       :password "Original1!"}))))))

(t/deftest register-profile-allows-oidc-registration-with-password-login-disabled
  ;; Issue #12964: with password login and public registration disabled,
  ;; a new user arriving from OIDC must still be able to register when
  ;; `oidc-registration` is enabled.
  (with-redefs [app.config/flags #{:login-with-oidc :oidc-registration}]
    (let [email  "oidc-user@example.com"
          token  (create-oidc-register-token email nil)
          out    (th/command! {::th/type :register-profile
                               :token token})
          result (:result out)
          mdata  (meta result)]
      (t/is (th/success? out))
      ;; A session is minted: the user lands on the dashboard.
      (t/is (seq (:app.rpc/response-transform-fns mdata)))
      (let [profile (th/db-get :profile {:email email})]
        (t/is (some? profile))
        (t/is (= "oidc" (:auth-backend profile)))
        (t/is (true? (:is-active profile))))
      ;; No password fallback while password login is disabled.
      (let [login-out (th/command! {::th/type :login-with-password
                                    :email email
                                    :password "Whatever1!"})]
        (t/is (not (th/success? login-out)))
        (t/is (= :restriction (-> login-out :error ex-data :type)))
        (t/is (= :login-disabled (-> login-out :error ex-data :code)))))))

(t/deftest register-profile-rejects-oidc-without-registration-flags
  (with-redefs [app.config/flags #{:login-with-oidc}]
    (let [email "oidc-rejected@example.com"
          token (create-oidc-register-token email nil)
          out   (th/command! {::th/type :register-profile
                              :token token})]
      (t/is (not (th/success? out)))
      (t/is (= :registration-disabled (-> out :error ex-data :code)))
      (t/is (nil? (th/db-get :profile {:email email}))))))

(t/deftest register-profile-allows-oidc-with-public-registration-and-password-login-disabled
  (with-redefs [app.config/flags #{:login-with-oidc :registration}]
    (let [email  "oidc-public@example.com"
          token  (create-oidc-register-token email nil)
          out    (th/command! {::th/type :register-profile
                               :token token})]
      (t/is (th/success? out))
      (let [profile (th/db-get :profile {:email email})]
        (t/is (some? profile))
        (t/is (= "oidc" (:auth-backend profile)))))))

(t/deftest register-profile-allows-oidc-with-invitation-and-registration-disabled
  (let [email   "oidc-invited@example.com"
        fixture (create-invitation-fixture email (ct/in-future "48h"))]
    (with-redefs [app.config/flags #{:login-with-oidc :oidc-registration}]
      (let [itoken (create-test-invitation-token fixture email)
            token  (create-oidc-register-token email {:invitation-token itoken})
            out    (th/command! {::th/type :register-profile
                                 :token token})
            result (:result out)
            mdata  (meta result)]
        (t/is (th/success? out))
        ;; Invitation branch: the token is echoed back and a session is
        ;; minted so the frontend can complete the team-invitation flow.
        (t/is (string? (:invitation-token result)))
        (t/is (seq (:app.rpc/response-transform-fns mdata)))
        (let [profile (th/db-get :profile {:email email})]
          (t/is (some? profile))
          (t/is (= "oidc" (:auth-backend profile))))))))

(t/deftest register-profile-allows-oidc-with-canceled-invitation
  ;; The invitation row is only consulted when no SSO registration
  ;; flag is set: with `:oidc-registration` (as here), registration
  ;; succeeds even when the invitation was canceled, and team
  ;; membership fails later at `verify-token`.
  (let [email   "oidc-canceled@example.com"
        fixture (create-invitation-fixture email (ct/in-future "48h"))]
    (with-redefs [app.config/flags #{:login-with-oidc :oidc-registration}]
      (let [itoken (create-test-invitation-token fixture email)
            token  (create-oidc-register-token email {:invitation-token itoken})]
        (th/db-delete! :team-invitation
                       {:team-id (:id (:team fixture))
                        :email-to email})
        (let [out    (th/command! {::th/type :register-profile
                                   :token token})
              result (:result out)
              mdata  (meta result)]
          (t/is (th/success? out))
          (t/is (string? (:invitation-token result)))
          (t/is (seq (:app.rpc/response-transform-fns mdata)))
          (let [profile (th/db-get :profile {:email email})]
            (t/is (some? profile))
            (t/is (= "oidc" (:auth-backend profile))))
          ;; The team is not joined: with the invitation row gone,
          ;; accepting it fails.
          (let [vout (th/command! {::th/type :verify-token
                                   :token (:invitation-token result)})]
            (t/is (not (th/success? vout)))
            (t/is (= :validation (-> vout :error ex-data :type)))
            (t/is (= :invalid-token (-> vout :error ex-data :code)))))))))

(t/deftest register-profile-rejects-prepared-token-without-backend
  ;; The `:backend` claim is mandatory: a prepared-register token
  ;; without it is rejected loudly instead of falling into any
  ;; registration branch.
  (with-redefs [app.config/flags #{:login-with-oidc :oidc-registration}]
    (let [token (tokens/generate th/*system*
                                 {:iss :prepared-register
                                  :exp (ct/in-future "48h")
                                  :email "no-backend@example.com"
                                  :fullname "No Backend"
                                  :email-verified true
                                  :props {}})
          out   (th/command! {::th/type :register-profile
                              :token token})]
      (t/is (not (th/success? out)))
      (t/is (= :validation (-> out :error ex-data :type)))
      (t/is (= :invalid-token (-> out :error ex-data :code)))
      (t/is (nil? (th/db-get :profile {:email "no-backend@example.com"}))))))

(t/deftest register-profile-rejects-non-oidc-backend-token
  ;; The SSO registration gate only applies to backends of OIDC type;
  ;; a token carrying any other backend is rejected loudly instead of
  ;; silently taking the SSO branch.
  (with-redefs [app.config/flags #{:login-with-oidc :oidc-registration}]
    (let [token (tokens/generate th/*system*
                                 {:iss :prepared-register
                                  :exp (ct/in-future "48h")
                                  :backend "ldap"
                                  :email "unknown-backend@example.com"
                                  :fullname "Unknown Backend"
                                  :email-verified true
                                  :props {}})
          out   (th/command! {::th/type :register-profile
                              :token token})]
      (t/is (not (th/success? out)))
      (t/is (= :validation (-> out :error ex-data :type)))
      (t/is (= :invalid-token (-> out :error ex-data :code)))
      (t/is (nil? (th/db-get :profile {:email "unknown-backend@example.com"}))))))

(t/deftest register-profile-allows-oidc-with-invitation-and-no-registration-flags
  ;; Review of #12974: an invitation token is a substitute for the
  ;; SSO registration flags, as it is for the password flow. With no
  ;; `:registration` nor `:oidc-registration` flag, a user arriving
  ;; through a team invitation can still register via OIDC.
  (let [email   "oidc-invited-noflags@example.com"
        fixture (create-invitation-fixture email (ct/in-future "48h"))]
    (with-redefs [app.config/flags #{:login-with-oidc}]
      (let [itoken (create-test-invitation-token fixture email)
            token  (create-oidc-register-token email {:invitation-token itoken})
            out    (th/command! {::th/type :register-profile
                                 :token token})
            result (:result out)
            mdata  (meta result)]
        (t/is (th/success? out))
        ;; Invitation branch: the token is echoed back and a session is
        ;; minted so the frontend can complete the team-invitation flow.
        (t/is (string? (:invitation-token result)))
        (t/is (seq (:app.rpc/response-transform-fns mdata)))
        (let [profile (th/db-get :profile {:email email})]
          (t/is (some? profile))
          (t/is (= "oidc" (:auth-backend profile))))))))

(t/deftest register-profile-rejects-oidc-invitation-email-mismatch-with-no-registration-flags
  ;; Review of #12974: the invitation is a substitute for the SSO
  ;; registration flags only when it was issued for the registering
  ;; email. A forwarded invitation for another email must not unlock
  ;; registration with closed registration.
  (let [invited-email "oidc-invited-other@example.com"
        attacker-mail "oidc-attacker-noflags@example.com"
        fixture       (create-invitation-fixture invited-email (ct/in-future "48h"))]
    (with-redefs [app.config/flags #{:login-with-oidc}]
      (let [itoken (create-test-invitation-token fixture invited-email)
            token  (create-oidc-register-token attacker-mail {:invitation-token itoken})
            out    (th/command! {::th/type :register-profile
                                 :token token})]
        (t/is (not (th/success? out)))
        (t/is (= :restriction (-> out :error ex-data :type)))
        (t/is (= :email-does-not-match-invitation (-> out :error ex-data :code)))
        (t/is (nil? (th/db-get :profile {:email attacker-mail})))))))

(t/deftest register-profile-rejects-oidc-with-canceled-invitation-and-no-registration-flags
  ;; Review of #12974: with no registration flag set, the invitation
  ;; row is revalidated under a row lock before creating the profile.
  ;; A canceled invitation stops signup and no account is created.
  (let [email   "oidc-canceled-noflags@example.com"
        fixture (create-invitation-fixture email (ct/in-future "48h"))]
    (with-redefs [app.config/flags #{:login-with-oidc}]
      (let [itoken (create-test-invitation-token fixture email)
            token  (create-oidc-register-token email {:invitation-token itoken})]
        (th/db-delete! :team-invitation
                       {:team-id (:id (:team fixture))
                        :email-to email})
        (let [out (th/command! {::th/type :register-profile
                                :token token})]
          (t/is (not (th/success? out)))
          (t/is (= :validation (-> out :error ex-data :type)))
          (t/is (= :invalid-token (-> out :error ex-data :code)))
          (t/is (nil? (th/db-get :profile {:email email}))))))))

(t/deftest verify-token-redirects-invitation-based-on-member-id
  (with-redefs [app.config/flags #{:login-with-password}]
    (let [owner  (th/create-profile* 1 {:is-active true})
          team   (th/create-team* 1 {:profile-id (:id owner)})
          email  "invited@example.com"
          token  (fn [claims]
                   (tokens/generate th/*system*
                                    (merge {:iss :team-invitation
                                            :exp (ct/in-future "48h")
                                            :role :editor
                                            :profile-id (:id owner)
                                            :team-id (:id team)
                                            :member-email email}
                                           claims)))]
      (th/db-insert! :team-invitation
                     {:id (uuid/random)
                      :team-id (:id team)
                      :email-to email
                      :created-by (:id owner)
                      :role "editor"
                      :valid-until (ct/in-future "48h")})

      (let [new-user-token (token {})
            existing-user-token (token {:member-id (uuid/random)})
            new-user-out (th/command! {::th/type :verify-token
                                       :token new-user-token})
            existing-user-out (th/command! {::th/type :verify-token
                                            :token existing-user-token})]
        (t/is (th/success? new-user-out))
        (t/is (= :auth-register (get-in new-user-out [:result :redirect-to])))
        (t/is (= :pending (get-in new-user-out [:result :state])))
        (t/is (= new-user-token (get-in new-user-out [:result :invitation-token])))

        (t/is (th/success? existing-user-out))
        (t/is (= :auth-login (get-in existing-user-out [:result :redirect-to])))
        (t/is (= :pending (get-in existing-user-out [:result :state])))
        (t/is (= existing-user-token (get-in existing-user-out [:result :invitation-token])))))))

(t/deftest prepare-register-with-registration-disabled
  (with-redefs [app.config/flags #{}]
    (let [data  {::th/type :prepare-register-profile
                 :fullname "foobar"
                 :email "user@example.com"
                 :password "Foobar12!"}
          out  (th/command! data)]

      (t/is (not (th/success? out)))
      (let [edata (-> out :error ex-data)]
        (t/is (= :restriction (:type edata)))
        (t/is (= :registration-disabled (:code edata)))))))

(t/deftest prepare-register-with-existing-user
  (let [profile (th/create-profile* 1)
        data    {::th/type :prepare-register-profile
                 :fullname "foobar"
                 :email (:email profile)
                 :password "Foobar12!"}
        out     (th/command! data)]
    ;; (th/print-result! out)
    (t/is (th/success? out))
    (let [result (:result out)]
      (t/is (contains? result :token)))))

(t/deftest prepare-register-profile-with-bounced-email

  (let [pool  (:app.db/pool th/*system*)
        data  {::th/type :prepare-register-profile
               :fullname "foobar"
               :email "user@example.com"
               :password "Foobar12!"}]

    (th/create-global-complaint-for pool {:type :bounce :email "user@example.com"})

    (let [out (th/command! data)]
      (t/is (not (th/success? out)))
      (let [edata (-> out :error ex-data)]
        (t/is (= :restriction (:type edata)))
        (t/is (= :email-has-permanent-bounces (:code edata)))))))

(t/deftest register-profile-with-complained-email
  (let [pool  (:app.db/pool th/*system*)
        data  {::th/type :prepare-register-profile
               :fullname "foobar"
               :email "user@example.com"
               :password "Foobar12!"}]

    (th/create-global-complaint-for pool {:type :complaint :email "user@example.com"})

    (let [out (th/command! data)]
      (t/is (not (th/success? out)))

      (let [edata (-> out :error ex-data)]
        (t/is (= :restriction (:type edata)))
        (t/is (= :email-has-complaints (:code edata)))))))

(t/deftest register-profile-with-email-as-password
  (let [data {::th/type :prepare-register-profile
              :fullname "foobar"
              :email "user@example.com"
              :password "USER@example.com"}
        out  (th/command! data)]

    (t/is (not (th/success? out)))
    (let [edata (-> out :error ex-data)]
      (t/is (= :validation (:type edata)))
      (t/is (= :email-as-password (:code edata))))))

(t/deftest prepare-register-rejects-active-profile-email
  ;; SECURITY: `prepare-register` must reject any attempt to prepare a
  ;; registration for an email that already belongs to an *active*
  ;; profile, regardless of whether an invitation token is supplied.
  ;; Active profiles must use the standard login flow.
  (let [_victim (th/create-profile* 1 {:is-active true
                                       :email "victim@corp.tld"})]

    ;; Without invitation token.
    (let [out (th/command! {::th/type :prepare-register-profile
                            :fullname "Mallory"
                            :email "victim@corp.tld"
                            :password "Whatever1!"})]
      (t/is (not (th/success? out)))
      (let [edata (-> out :error ex-data)]
        (t/is (= :validation (:type edata)))
        (t/is (= :email-already-exists (:code edata)))))

    ;; With invitation token (the GHSA-4937-35vc-hqjj exploit shape).
    (let [itoken (tokens/generate th/*system*
                                  {:iss :team-invitation
                                   :exp (ct/in-future "48h")
                                   :role :editor
                                   :team-id uuid/zero
                                   :member-email "victim@corp.tld"})
          out    (th/command! {::th/type :prepare-register-profile
                               :invitation-token itoken
                               :fullname "Mallory"
                               :email "victim@corp.tld"
                               :password "Whatever1!"})]
      (t/is (not (th/success? out)))
      (let [edata (-> out :error ex-data)]
        (t/is (= :validation (:type edata)))
        (t/is (= :email-already-exists (:code edata)))))))

(t/deftest prepare-register-must-not-leak-existing-profile-id
  ;; Victim is a pre-existing profile that has not yet activated (e.g.
  ;; freshly registered, has not clicked the email verification link).
  ;; `prepare-register` allows the call (no active profile exists), but
  ;; the issued JWE must NOT carry the existing profile's id.
  (let [_victim (th/create-profile* 1 {:is-active false
                                       :email "victim@corp.tld"})

        ;; Attacker holds a cryptographically valid `:team-invitation` JWE
        ;; for the victim's email. (In a real exploit this is obtained
        ;; from `create-team-invitations` or `get-team-invitation-token`
        ;; on a team the attacker owns.)
        itoken (tokens/generate th/*system*
                                {:iss :team-invitation
                                 :exp (ct/in-future "48h")
                                 :role :editor
                                 :team-id uuid/zero
                                 :member-email "victim@corp.tld"})

        ;; Anonymous request — no ::rpc/profile-id.
        data   {::th/type :prepare-register-profile
                :invitation-token itoken
                :fullname "Mallory"
                :email "victim@corp.tld"
                :password "Whatever1!"}

        out    (th/command! data)]

    ;; The current behaviour either returns a token or rejects the request;
    ;; what MUST hold is that the issued prepared-register JWE does not
    ;; carry the victim's profile id.
    (t/is (th/success? out))

    (let [token  (-> out :result :token)
          claims (tokens/decode th/*system* token)]
      (t/is (= :prepared-register (:iss claims)))
      ;; This is the root-cause assertion: an anonymous prepare-register
      ;; call must NEVER embed an existing profile's id.
      (t/is (nil? (:profile-id claims))
            "prepare-register must not embed existing profile id of an anonymous caller"))))

(t/deftest register-profile-with-invitation-must-not-take-over-existing-account
  (with-mocks [_mock {:target 'app.email/send-template :return nil}]
    (let [;; Victim profile exists but is not yet active (e.g. registered
          ;; but has not clicked the verification link). This is the
          ;; remaining attack surface after fix 1b: `prepare-register`
          ;; will not reject this case, so the `register-profile` path
          ;; must enforce the security invariants on its own.
          victim   (th/create-profile* 1 {:is-active false
                                          :email "victim@corp.tld"})

          ;; Attacker mints a valid `:team-invitation` JWE for the victim's
          ;; email. No member-id is included (matches what an attacker
          ;; obtains via `create-team-invitations` against their own team
          ;; before the victim has joined).
          itoken   (tokens/generate th/*system*
                                    {:iss :team-invitation
                                     :exp (ct/in-future "48h")
                                     :role :editor
                                     :team-id uuid/zero
                                     :member-email "victim@corp.tld"})

          ;; Step 1 (anonymous): prepare-register-profile with the victim's
          ;; email + the invitation token.
          prep-out (th/command! {::th/type :prepare-register-profile
                                 :invitation-token itoken
                                 :fullname "Mallory"
                                 :email "victim@corp.tld"
                                 :password "Whatever1!"})

          rtoken   (-> prep-out :result :token)

          ;; Step 2 (anonymous): register-profile with the prepared token.
          reg-out  (th/command! {::th/type :register-profile
                                 :token rtoken})

          result   (:result reg-out)
          mdata    (meta result)]

      ;; The first call may succeed; the issue is what the second call
      ;; produces. We assert the security invariants on its result.
      (t/is (th/success? prep-out))

      ;; INVARIANT 1: register-profile must NOT install a session for the
      ;; victim. `session/create-fn` is wired via
      ;; `rph/with-transform`, which appends to
      ;; `:app.rpc/response-transform-fns`. If that vector is non-empty
      ;; for an anonymous register that targets an EXISTING profile, the
      ;; server is about to mint an `auth-token` cookie bound to the
      ;; victim — i.e. account takeover.
      (t/is (empty? (:app.rpc/response-transform-fns mdata))
            "register-profile must not create a session for an existing victim profile")

      ;; INVARIANT 2: register-profile must NOT echo back an invitation
      ;; token that authenticates as the victim. When the response
      ;; contains both `:id` matching the victim and `:invitation-token`,
      ;; the frontend treats the user as logged-in for that profile.
      (when (and (map? result)
                 (= (:id victim) (:id result)))
        (t/is (not (contains? result :invitation-token))
              "register-profile must not return an invitation-token bound to an existing victim profile"))

      ;; INVARIANT 3: the operation must fall through to the harmless
      ;; "repeated registry" path, not to any branch that mints a
      ;; session. The retry path identifies itself with its own event
      ;; name and does not report the account as a completed signup.
      (t/is (= "register-profile-retry"
               (:app.loggers.audit/name mdata))
            "register-profile must fall through to the retry path for an existing victim profile")
      (t/is (nil? (get-in mdata [:app.loggers.audit/replace-props :activation]))
            "an existing profile must not be reported as a completed signup")
      ;; The victim must remain inactive: nothing in this anonymous
      ;; flow should have flipped `is-active` to true.
      (let [reloaded (th/db-get :profile {:id (:id victim)})]
        (t/is (false? (:is-active reloaded))
              "register-profile must not activate the victim profile")))))

(t/deftest verify-email-with-invitation-token-propagates-it
  ;; A `:verify-email` JWE that carries `:invitation-token` (as
  ;; produced by `register-profile` for the not-active+invitation
  ;; case) must propagate that token through the verify-token RPC
  ;; result so the frontend can resume the team-invitation flow.
  (let [profile (th/create-profile* 1 {:is-active false})
        itoken  (tokens/generate th/*system*
                                 {:iss :team-invitation
                                  :exp (ct/in-future "48h")
                                  :role :editor
                                  :team-id uuid/zero
                                  :member-email (:email profile)})
        vtoken  (tokens/generate th/*system*
                                 {:iss :verify-email
                                  :exp (ct/in-future "72h")
                                  :profile-id (:id profile)
                                  :email (:email profile)
                                  :invitation-token itoken})

        out     (th/command! {::th/type :verify-token
                              :token vtoken})
        result  (:result out)]

    (t/is (th/success? out))
    (t/is (= :verify-email (:iss result)))
    (t/is (= itoken (:invitation-token result))
          "verify-token must echo back the invitation-token from the verify-email JWE")

    ;; And the profile must now be active.
    (let [reloaded (th/db-get :profile {:id (:id profile)})]
      (t/is (true? (:is-active reloaded))))))

(t/deftest email-change-request
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [profile (th/create-profile* 1)
          pool    (:app.db/pool th/*system*)
          data    {::th/type :request-email-change
                   ::rpc/profile-id (:id profile)
                   :email "user1@example.com"}]

      ;; without complaints
      (let [out (th/command! data)]
        ;; (th/print-result! out)
        (t/is (nil? (:result out)))
        (let [mock @mock]
          (t/is (= 1 (:call-count mock)))
          (t/is (true? (:called? mock)))))

      ;; with complaints
      (th/create-global-complaint-for pool {:type :complaint :email (:email data)})
      (let [out   (th/command! data)]
        ;; (th/print-result! out)
        (t/is (nil? (:result out)))

        (let [edata (-> out :error ex-data)]
          (t/is (= :restriction (:type edata)))
          (t/is (= :email-has-complaints (:code edata))))

        (t/is (= 1 (:call-count @mock))))

      ;; with bounces
      (th/create-global-complaint-for pool {:type :bounce :email (:email data)})
      (let [out   (th/command! data)]
        ;; (th/print-result! out)

        (let [edata (-> out :error ex-data)]
          (t/is (= :restriction (:type edata)))
          (t/is (= :email-has-permanent-bounces (:code edata))))

        (t/is (= 1 (:call-count @mock)))))))


(t/deftest email-change-request-without-smtp
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (with-redefs [app.config/flags #{}]
      (let [profile (th/create-profile* 1)
            pool    (:app.db/pool th/*system*)
            data    {::th/type :request-email-change
                     ::rpc/profile-id (:id profile)
                     :email "user1@example.com"}
            out     (th/command! data)]

        ;; (th/print-result! out)
        (t/is (false? (:called? @mock)))
        (let [res (:result out)]
          (t/is (= {:changed true} res)))))))


(defn- request-confirm-new-token
  "Requests an email change for `profile` and redeems the confirmation sent to
  its current address. Returns the confirm-new token sent to the new address."
  [mock profile new-email]
  (th/command! {::th/type :request-email-change
                ::rpc/profile-id (:id profile)
                :email new-email})
  (let [token (-> @mock :call-args second :token)]
    (th/command! {::th/type :verify-token
                  :token token}))
  (-> @mock :call-args second :token))

(t/deftest email-change-request-emits-confirm-old-token
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [profile      (th/create-profile* 1)
          new-email    "user1@example.com"
          out          (th/command! {::th/type :request-email-change
                                     ::rpc/profile-id (:id profile)
                                     :email new-email})
          request-mail (second (first (:call-args-list @mock)))
          claims       (tokens/decode th/*system* (:token request-mail))]
      (t/is (th/success? out))
      (t/is (= "change-email" (::eml/template request-mail)))
      (t/is (= (:email profile) (:to request-mail)))
      (t/is (= new-email (:pending-email request-mail)))
      (t/is (= :change-email (:iss claims)))
      (t/is (= :confirm-old (:step claims)))
      (t/is (= (:id profile) (:profile-id claims)))
      (t/is (= new-email (:email claims)))
      (t/is (= (:email profile)
               (:email (th/db-get :profile {:id (:id profile)})))))))

(t/deftest email-change-confirm-old-sends-confirm-new-email
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [profile       (th/create-profile* 1)
          new-email     "user1@example.com"
          _             (th/command! {::th/type :request-email-change
                                      ::rpc/profile-id (:id profile)
                                      :email new-email})
          request-mail  (second (first (:call-args-list @mock)))
          out           (th/command! {::th/type :verify-token
                                      :token (:token request-mail)})
          result        (:result out)
          confirm-mail  (second (last (:call-args-list @mock)))
          claims        (tokens/decode th/*system* (:token confirm-mail))
          ptoken        (tokens/decode th/*system* (:extra-data confirm-mail))]
      (t/is (th/success? out))
      (t/is (= :change-email (:iss result)))
      (t/is (= :confirm-old (:step result)))
      (t/is (= new-email (:email result)))
      (t/is (= (:id profile) (::audit/profile-id (meta result))))
      (t/is (nil? (::audit/name (meta result))))
      (t/is (= 2 (:call-count @mock)))
      (t/is (= "confirm-new-email" (::eml/template confirm-mail)))
      (t/is (= new-email (:to confirm-mail)))
      (t/is (= :change-email (:iss claims)))
      (t/is (= :confirm-new (:step claims)))
      (t/is (= (:id profile) (:profile-id claims)))
      (t/is (= new-email (:email claims)))
      (t/is (= :profile-identity (:iss ptoken)))
      (t/is (= (:id profile) (:profile-id ptoken)))
      (t/is (= (:email profile)
               (:email (th/db-get :profile {:id (:id profile)})))))))

(t/deftest email-change-confirm-new-updates-profile
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [profile   (th/create-profile* 1)
          new-email "user1@example.com"
          token     (request-confirm-new-token mock profile new-email)
          out       (th/command! {::th/type :verify-token
                                  :token token})
          result    (:result out)]
      (t/is (th/success? out))
      (t/is (= :change-email (:iss result)))
      (t/is (= :confirm-new (:step result)))
      (t/is (= new-email (:email result)))
      (t/is (= new-email (:email (th/db-get :profile {:id (:id profile)}))))
      (t/is (= "update-profile-email" (::audit/name (meta result))))
      (t/is (= {:email new-email} (::audit/props (meta result))))
      (t/is (= (:id profile) (::audit/profile-id (meta result)))))))

(t/deftest email-change-token-without-step-is-rejected
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [profile (th/create-profile* 1)
          token   (tokens/generate th/*system*
                                   {:iss :change-email
                                    :exp (ct/in-future "15m")
                                    :profile-id (:id profile)
                                    :email "user1@example.com"})
          out     (th/command! {::th/type :verify-token
                                :token token})]
      (t/is (th/ex-info? (:error out)))
      (t/is (th/ex-of-type? (:error out) :validation))
      (t/is (th/ex-of-code? (:error out) :invalid-token))
      (t/is (false? (:called? @mock)))
      (t/is (= (:email profile)
               (:email (th/db-get :profile {:id (:id profile)})))))))

(t/deftest email-change-token-with-unknown-step-is-rejected
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [profile (th/create-profile* 1)
          token   (tokens/generate th/*system*
                                   {:iss :change-email
                                    :exp (ct/in-future "15m")
                                    :profile-id (:id profile)
                                    :email "user1@example.com"
                                    :step :unknown})
          out     (th/command! {::th/type :verify-token
                                :token token})]
      (t/is (th/ex-info? (:error out)))
      (t/is (th/ex-of-type? (:error out) :validation))
      (t/is (th/ex-of-code? (:error out) :invalid-token))
      (t/is (false? (:called? @mock)))
      (t/is (= (:email profile)
               (:email (th/db-get :profile {:id (:id profile)})))))))

(t/deftest email-change-confirm-old-rejects-email-taken-before-confirmation
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [profile      (th/create-profile* 1)
          new-email    "user1@example.com"
          _request     (th/command! {::th/type :request-email-change
                                     ::rpc/profile-id (:id profile)
                                     :email new-email})
          request-mail (second (first (:call-args-list @mock)))
          _other       (th/create-profile* 2 {:email new-email})
          out          (th/command! {::th/type :verify-token
                                     :token (:token request-mail)})]
      (t/is (th/ex-info? (:error out)))
      (t/is (th/ex-of-type? (:error out) :validation))
      (t/is (th/ex-of-code? (:error out) :email-already-exists))
      (t/is (= 1 (:call-count @mock)))
      (t/is (= "change-email" (::eml/template request-mail)))
      (t/is (= (:email profile)
               (:email (th/db-get :profile {:id (:id profile)})))))))

(t/deftest email-change-confirm-new-rejects-email-taken-between-steps
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [profile   (th/create-profile* 1)
          new-email "user1@example.com"
          token     (request-confirm-new-token mock profile new-email)
          _other    (th/create-profile* 2 {:email new-email})
          out       (th/command! {::th/type :verify-token
                                  :token token})]
      (t/is (th/ex-info? (:error out)))
      (t/is (th/ex-of-type? (:error out) :validation))
      (t/is (th/ex-of-code? (:error out) :email-already-exists))
      (t/is (= (:email profile)
               (:email (th/db-get :profile {:id (:id profile)})))))))

(t/deftest email-change-request-rejects-blacklisted-domain
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (with-redefs [email.blacklist/enabled?  (constantly true)
                  email.blacklist/contains? (constantly true)]
      (let [profile (th/create-profile* 1)
            out     (th/command! {::th/type :request-email-change
                                  ::rpc/profile-id (:id profile)
                                  :email "user1@blocked.com"})]
        (t/is (th/ex-info? (:error out)))
        (t/is (th/ex-of-type? (:error out) :restriction))
        (t/is (th/ex-of-code? (:error out) :email-domain-is-not-allowed))
        (t/is (false? (:called? @mock)))
        (t/is (= (:email profile)
                 (:email (th/db-get :profile {:id (:id profile)}))))))))

(t/deftest email-change-request-rejects-domain-not-in-whitelist
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (with-redefs [email.whitelist/enabled?  (constantly true)
                  email.whitelist/contains? (constantly false)]
      (let [profile (th/create-profile* 1)
            out     (th/command! {::th/type :request-email-change
                                  ::rpc/profile-id (:id profile)
                                  :email "user1@notallowed.com"})]
        (t/is (th/ex-info? (:error out)))
        (t/is (th/ex-of-type? (:error out) :restriction))
        (t/is (th/ex-of-code? (:error out) :email-domain-is-not-allowed))
        (t/is (false? (:called? @mock)))
        (t/is (= (:email profile)
                 (:email (th/db-get :profile {:id (:id profile)}))))))))

(t/deftest email-change-request-allows-whitelisted-domain
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (with-redefs [email.whitelist/enabled?  (constantly true)
                  email.whitelist/contains? (constantly true)]
      (let [profile (th/create-profile* 1)
            out     (th/command! {::th/type :request-email-change
                                  ::rpc/profile-id (:id profile)
                                  :email "user1@allowed.com"})]
        (t/is (th/success? out))
        (t/is (nil? (:result out)))
        (t/is (= 1 (:call-count @mock)))))))

(t/deftest email-change-request-without-smtp-rejects-domain-not-allowed
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (with-redefs [app.config/flags          #{}
                  email.blacklist/enabled?  (constantly true)
                  email.blacklist/contains? (constantly true)]
      (let [profile (th/create-profile* 1)
            out     (th/command! {::th/type :request-email-change
                                  ::rpc/profile-id (:id profile)
                                  :email "user1@blocked.com"})]
        (t/is (th/ex-info? (:error out)))
        (t/is (th/ex-of-type? (:error out) :restriction))
        (t/is (th/ex-of-code? (:error out) :email-domain-is-not-allowed))
        (t/is (false? (:called? @mock)))
        (t/is (= (:email profile)
                 (:email (th/db-get :profile {:id (:id profile)}))))))))

(t/deftest email-change-confirm-old-rejects-disallowed-domain
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [profile   (th/create-profile* 1)
          new-email "user1@blocked.com"
          _request  (th/command! {::th/type :request-email-change
                                  ::rpc/profile-id (:id profile)
                                  :email new-email})
          token     (-> @mock :call-args second :token)]
      (with-redefs [email.blacklist/enabled?  (constantly true)
                    email.blacklist/contains? (constantly true)]
        (let [out (th/command! {::th/type :verify-token
                                :token token})]
          (t/is (th/ex-info? (:error out)))
          (t/is (th/ex-of-type? (:error out) :restriction))
          (t/is (th/ex-of-code? (:error out) :email-domain-is-not-allowed))
          (t/is (= 1 (:call-count @mock)))
          (t/is (= (:email profile)
                   (:email (th/db-get :profile {:id (:id profile)})))))))))

(t/deftest email-change-confirm-new-rejects-disallowed-domain
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [profile   (th/create-profile* 1)
          new-email "user1@notallowed.com"
          token     (request-confirm-new-token mock profile new-email)]
      (with-redefs [email.whitelist/enabled?  (constantly true)
                    email.whitelist/contains? (constantly false)]
        (let [out (th/command! {::th/type :verify-token
                                :token token})]
          (t/is (th/ex-info? (:error out)))
          (t/is (th/ex-of-type? (:error out) :restriction))
          (t/is (th/ex-of-code? (:error out) :email-domain-is-not-allowed))
          (t/is (= (:email profile)
                   (:email (th/db-get :profile {:id (:id profile)})))))))))

(t/deftest email-change-confirm-new-allows-whitelisted-domain
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (with-redefs [email.whitelist/enabled?  (constantly true)
                  email.whitelist/contains? (constantly true)]
      (let [profile   (th/create-profile* 1)
            new-email "user1@allowed.com"
            token     (request-confirm-new-token mock profile new-email)
            out       (th/command! {::th/type :verify-token
                                    :token token})]
        (t/is (th/success? out))
        (t/is (= new-email
                 (:email (th/db-get :profile {:id (:id profile)}))))))))


(t/deftest request-profile-recovery
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [profile1 (th/create-profile* 1 {:is-active false})
          profile2 (th/create-profile* 2 {:is-active true})
          pool  (:app.db/pool th/*system*)
          data  {::th/type :request-profile-recovery}]

      ;; with invalid email
      (let [data (assoc data :email "foo@bar.com")
            out  (th/command! data)]
        (t/is (nil? (:result out)))
        (t/is (= 0 (:call-count @mock))))

      ;; with valid email inactive user
      (let [data  (assoc data :email (:email profile1))
            out   (th/command! data)]
        (t/is (= 0 (:call-count @mock)))
        (t/is (nil? (:result out)))
        (t/is (nil? (:error out))))

      (with-mocks [_ {:target 'app.rpc.commands.auth/elapsed-verify-threshold?
                      :return true}]
        ;; with valid email inactive user
        (let [data  (assoc data :email (:email profile1))
              out   (th/command! data)]
          (t/is (= 1 (:call-count @mock)))
          (t/is (nil? (:result out)))
          (t/is (nil? (:error out)))))

      (th/reset-mock! mock)

      ;; with valid email and active user
      (with-mocks [_ {:target 'app.rpc.commands.auth/elapsed-verify-threshold?
                      :return true}]
        (let [data  (assoc data :email (:email profile2))
              out   (th/command! data)]
          ;; (th/print-result! out)
          (t/is (nil? (:result out)))
          (t/is (= 1 (:call-count @mock))))

        ;; with valid email and active user with global complaints
        (th/create-global-complaint-for pool {:type :complaint :email (:email profile2)})
        (let [data  (assoc data :email (:email profile2))
              out   (th/command! data)]
          ;; (th/print-result! out)
          (t/is (nil? (:result out)))
          (t/is (= 1 (:call-count @mock))))

        ;; with valid email and active user with global bounce
        (th/create-global-complaint-for pool {:type :bounce :email (:email profile2)})
        (let [data  (assoc data :email (:email profile2))
              out   (th/command! data)]
          (t/is (nil? (:result out)))
          (t/is (nil? (:error out)))
          ;; (th/print-result! out)
          (t/is (= 1 (:call-count @mock))))))))


(t/deftest update-profile-password
  (with-mocks [_ {:target 'app.email/send-template :return nil}]
    (let [profile (th/create-profile* 1)
          data  {::th/type :update-profile-password
                 ::rpc/profile-id (:id profile)
                 :old-password "Test123!"
                 :password "Foobar12!"}
          out   (th/command! data)]
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out))))))


(t/deftest update-profile-password-bad-old-password
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [profile (th/create-profile* 1)
          data  {::th/type :update-profile-password
                 ::rpc/profile-id (:id profile)
                 :old-password "badpassword"
                 :password "Foobar12!"}
          {:keys [result error] :as out} (th/command! data)]
      (t/is (th/ex-info? error))
      (t/is (th/ex-of-type? error :validation))
      (t/is (th/ex-of-code? error :old-password-not-match))
      (t/is (= 0 (:call-count @mock))))))


(t/deftest update-profile-password-email-as-password
  (let [profile (th/create-profile* 1)
        data  {::th/type :update-profile-password
               ::rpc/profile-id (:id profile)
               :old-password "Test123!"
               :password "profile1.test@nodomain.com"}
        {:keys [result error] :as out} (th/command! data)]
    (t/is (th/ex-info? error))
    (t/is (th/ex-of-type? error :validation))
    (t/is (th/ex-of-code? error :email-as-password))))


(t/deftest update-profile-props-rejects-subscription
  ;; N1-16: Mass Assignment — :subscription must not be writable via RPC
  ;; The closed schema rejects :subscription at validation time
  (let [profile (th/create-profile* 1)
        data    {::th/type :update-profile-props
                 ::rpc/profile-id (:id profile)
                 :props {:subscription {:type "unlimited" :status "active"}}}
        out     (th/command! data)]

    ;; The call must fail with validation error
    (t/is (th/ex-info? (:error out)))
    (t/is (th/ex-of-type? (:error out) :validation))
    (t/is (th/ex-of-code? (:error out) :params-validation))

    ;; And :subscription must NOT be persisted
    (let [saved (th/db-get :profile {:id (:id profile)})
          props (profile/decode-row saved)]
      (t/is (nil? (get-in props [:props :subscription]))
            ":subscription must not be writable via update-profile-props"))))


(t/deftest update-profile-props-accepts-valid-keys
  ;; Verify that valid props keys still work after closing the schema
  (let [profile (th/create-profile* 1)
        data    {::th/type :update-profile-props
                 ::rpc/profile-id (:id profile)
                 :props {:onboarding-viewed true
                         :newsletter-updates false
                         :renderer :wasm}}
        out     (th/command! data)]

    ;; The call should succeed
    (t/is (nil? (:error out)))

    ;; And all valid keys should be persisted
    (let [saved (th/db-get :profile {:id (:id profile)})
          props (profile/decode-row saved)]
      (t/is (true? (get-in props [:props :onboarding-viewed])))
      (t/is (false? (get-in props [:props :newsletter-updates])))
      (t/is (= :wasm (get-in props [:props :renderer]))))))


(t/deftest update-profile-props-accepts-onboarding-questions
  ;; The onboarding questions flow sends these props on the final "START" step
  (let [profile (th/create-profile* 1)
        data    {::th/type :update-profile-props
                 ::rpc/profile-id (:id profile)
                 :props {:onboarding-questions-answered true
                         :onboarding-questions
                         {:expected-use "work"
                          :role "ux"
                          :start-with "prototyping"}}}
        out     (th/command! data)]

    ;; The call should succeed
    (t/is (nil? (:error out)))

    ;; And all keys should be persisted
    (let [saved (th/db-get :profile {:id (:id profile)})
          props (profile/decode-row saved)]
      (t/is (true? (get-in props [:props :onboarding-questions-answered])))
      (t/is (= {:expected-use "work"
                :role "ux"
                :start-with "prototyping"}
               (get-in props [:props :onboarding-questions]))))))


(t/deftest update-profile-props-rejects-invalid-onboarding-questions
  ;; The schema is closed and :onboarding-questions only accepts string values
  (let [profile (th/create-profile* 1)
        data    {::th/type :update-profile-props
                 ::rpc/profile-id (:id profile)
                 :props {:onboarding-questions {:expected-use 42}}}
        out     (th/command! data)]

    ;; The call must fail with validation error
    (t/is (th/ex-info? (:error out)))
    (t/is (th/ex-of-type? (:error out) :validation))
    (t/is (th/ex-of-code? (:error out) :params-validation))))


(t/deftest update-profile-props-accepts-nudge
  ;; Nudge settings are persisted per-profile via update-profile-props
  (let [profile (th/create-profile* 1)
        data    {::th/type :update-profile-props
                 ::rpc/profile-id (:id profile)
                 :props {:nudge {:big 20 :small 0.5}}}
        out     (th/command! data)]

    ;; The call should succeed
    (t/is (nil? (:error out)))

    ;; And the nudge values should be persisted
    (let [saved (th/db-get :profile {:id (:id profile)})
          props (profile/decode-row saved)]
      (t/is (= {:big 20 :small 0.5} (get-in props [:props :nudge]))))))

(t/deftest update-profile-props-rejects-invalid-nudge
  ;; The nudge map only accepts :big/:small numbers
  (let [profile (th/create-profile* 1)
        data    {::th/type :update-profile-props
                 ::rpc/profile-id (:id profile)
                 :props {:nudge {:big "ten"}}}
        out     (th/command! data)]

    ;; The call must fail with validation error
    (t/is (th/ex-info? (:error out)))
    (t/is (th/ex-of-type? (:error out) :validation))
    (t/is (th/ex-of-code? (:error out) :params-validation))))


(t/deftest update-profile-props-rejects-oversized-props
  ;; The merged props must not exceed :profile-props-max-size
  (let [profile (th/create-profile* 1)]
    (with-redefs [cf/get (th/config-get-mock {:profile-props-max-size 100})]
      (let [data {::th/type :update-profile-props
                  ::rpc/profile-id (:id profile)
                  :props {:onboarding-questions {:big-blob (apply str (repeat 200 "x"))}}}
            out  (th/command! data)]
        (t/is (th/ex-info? (:error out)))
        (t/is (th/ex-of-type? (:error out) :validation))
        (t/is (th/ex-of-code? (:error out) :props-too-large))))))


(t/deftest update-profile-props-enforces-hard-limit-on-oversized-profile
  ;; An already-oversized profile can only write back under the limit:
  ;; shrinking below it passes, staying above it fails
  (let [profile (th/create-profile* 1)
        big     {:onboarding-questions {:big-blob (apply str (repeat 200 "x"))}}]
    ;; Seed an already-oversized profile directly in DB (bypasses RPC validation)
    (th/db-update! :profile {:props (db/tjson big)} {:id (:id profile)})
    (with-redefs [cf/get (th/config-get-mock {:profile-props-max-size 100})]
      ;; Shrinking below the limit passes
      (let [data {::th/type :update-profile-props
                  ::rpc/profile-id (:id profile)
                  :props {:onboarding-questions {:big-blob "small"}}}
            out  (th/command! data)]
        (t/is (nil? (:error out))))
      ;; Staying above the limit fails
      (let [data {::th/type :update-profile-props
                  ::rpc/profile-id (:id profile)
                  :props {:onboarding-questions {:big-blob (apply str (repeat 300 "x"))}}}
            out  (th/command! data)]
        (t/is (th/ex-info? (:error out)))
        (t/is (th/ex-of-type? (:error out) :validation))
        (t/is (th/ex-of-code? (:error out) :props-too-large))))))


(t/deftest check-props-size-measures-bytes-not-chars
  ;; The limit is in UTF-8 bytes: multibyte content that fits in chars
  ;; but exceeds the byte limit must be rejected
  (with-redefs [cf/get (th/config-get-mock {:profile-props-max-size 200})]
    ;; 70 ASCII chars (~87 bytes serialized) passes and returns props unchanged
    (let [props {:blob (apply str (repeat 70 "x"))}]
      (t/is (= props (profile/check-props-size props))))
    ;; 70 CJK chars (~227 bytes serialized, still 70 chars) raises
    (try
      (profile/check-props-size {:blob (apply str (repeat 70 "日"))})
      (t/is false "should have thrown")
      (catch clojure.lang.ExceptionInfo e
        (t/is (= :validation (:type (ex-data e))))
        (t/is (= :props-too-large (:code (ex-data e))))))))

(t/deftest update-profile-props-rejects-steady-size-on-oversized-profile
  ;; Same size (not smaller) on an oversized profile still exceeds
  ;; the limit, so it fails
  (let [profile (th/create-profile* 1)
        big     {:onboarding-questions {:big-blob (apply str (repeat 200 "x"))}}]
    (th/db-update! :profile {:props (db/tjson big)} {:id (:id profile)})
    (with-redefs [cf/get (th/config-get-mock {:profile-props-max-size 100})]
      (let [data {::th/type :update-profile-props
                  ::rpc/profile-id (:id profile)
                  :props {:onboarding-questions {:big-blob (apply str (repeat 200 "y"))}}}
            out  (th/command! data)]
        (t/is (th/ex-info? (:error out)))
        (t/is (th/ex-of-type? (:error out) :validation))
        (t/is (th/ex-of-code? (:error out) :props-too-large))))))


(t/deftest update-profile-notifications-rejects-growth-on-oversized-profile
  ;; The notifications write path goes through the same size check:
  ;; growing an oversized profile fails
  (let [profile (th/create-profile* 1)
        big     {:onboarding-questions {:big-blob (apply str (repeat 200 "x"))}}]
    (th/db-update! :profile {:props (db/tjson big)} {:id (:id profile)})
    (with-redefs [cf/get (th/config-get-mock {:profile-props-max-size 100})]
      (let [data {::th/type :update-profile-notifications
                  ::rpc/profile-id (:id profile)
                  :dashboard-comments :all
                  :email-comments :all
                  :email-invites :all}
            out  (th/command! data)]
        (t/is (th/ex-info? (:error out)))
        (t/is (th/ex-of-type? (:error out) :validation))
        (t/is (th/ex-of-code? (:error out) :props-too-large))))))

(t/deftest update-profile-notifications-rejects-steady-on-oversized-profile
  ;; Same-size notifications write on an oversized profile still exceeds
  ;; the limit, so it fails
  (let [profile (th/create-profile* 1)
        notifications {:dashboard-comments :all
                       :email-comments :all
                       :email-invites :all}
        big     {:onboarding-questions {:big-blob (apply str (repeat 200 "x"))}
                 :notifications notifications}]
    (th/db-update! :profile {:props (db/tjson big)} {:id (:id profile)})
    (with-redefs [cf/get (th/config-get-mock {:profile-props-max-size 100})]
      (let [data (merge {::th/type :update-profile-notifications
                         ::rpc/profile-id (:id profile)}
                        notifications)
            out  (th/command! data)]
        (t/is (th/ex-info? (:error out)))
        (t/is (th/ex-of-type? (:error out) :validation))
        (t/is (th/ex-of-code? (:error out) :props-too-large))))))


(t/deftest prepare-register-profile-password-too-short
  (let [data {::th/type :prepare-register-profile
              :email "user@example.com"
              :fullname "foobar"
              :password "123"}
        out  (th/command! data)]
    (t/is (th/ex-info? (:error out)))
    (t/is (th/ex-of-type? (:error out) :validation))
    (t/is (th/ex-of-code? (:error out) :weak-password))))


(t/deftest prepare-register-profile-weak-password
  (let [data {::th/type :prepare-register-profile
              :email "user@example.com"
              :fullname "foobar"
              :password "password123"}
        out  (th/command! data)]
    (t/is (th/ex-info? (:error out)))
    (t/is (th/ex-of-type? (:error out) :validation))
    (t/is (th/ex-of-code? (:error out) :weak-password))))


(t/deftest update-profile-password-too-short
  (let [profile (th/create-profile* 1)
        data    {::th/type :update-profile-password
                 ::rpc/profile-id (:id profile)
                 :old-password "Test123!"
                 :password "123"}
        out     (th/command! data)]
    (t/is (th/ex-info? (:error out)))
    (t/is (th/ex-of-type? (:error out) :validation))
    (t/is (th/ex-of-code? (:error out) :weak-password))))


(t/deftest update-profile-password-weak-password
  (let [profile (th/create-profile* 1)
        data    {::th/type :update-profile-password
                 ::rpc/profile-id (:id profile)
                 :old-password "Test123!"
                 :password "qwerty"}
        out     (th/command! data)]
    (t/is (th/ex-info? (:error out)))
    (t/is (th/ex-of-type? (:error out) :validation))
    (t/is (th/ex-of-code? (:error out) :weak-password))))

(t/deftest update-profile-password-sends-notification
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [profile (th/create-profile* 1)
          data    {::th/type :update-profile-password
                   ::rpc/profile-id (:id profile)
                   :old-password "Test123!"
                   :password "Foobar12!"}
          out     (th/command! data)]
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out)))
      (t/is (= 1 (:call-count @mock)))
      (let [[_cfg {:keys [::eml/template :to :name]}] (first (:call-args-list @mock))]
        (t/is (= "password-changed" template))
        (t/is (= (:email profile) to))
        (t/is (= (:fullname profile) name))))))


(t/deftest update-profile-password-sends-notification-for-first-password
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [profile (th/create-profile* 1 {:password "!"})
          data    {::th/type :update-profile-password
                   ::rpc/profile-id (:id profile)
                   :password "Foobar12!"}
          out     (th/command! data)]
      (t/is (nil? (:error out)))
      (t/is (nil? (:result out)))
      (t/is (= 1 (:call-count @mock)))
      (let [[_cfg {:keys [::eml/template :to :name]}] (first (:call-args-list @mock))]
        (t/is (= "password-changed" template))
        (t/is (= (:email profile) to))
        (t/is (= (:fullname profile) name))))))


(t/deftest recover-profile-sends-notification
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [profile (th/create-profile* 1)
          token   (tokens/generate th/*system*
                                   {:iss :password-recovery
                                    :exp (ct/in-future "15m")
                                    :profile-id (:id profile)})
          data    {::th/type :recover-profile
                   :token token
                   :password "Foobar12!"}
          out     (th/command! data)]
      (t/is (nil? (:error out)))
      (t/is (= 1 (:call-count @mock)))
      (let [[_cfg {:keys [::eml/template :to :name]}] (first (:call-args-list @mock))]
        (t/is (= "password-changed" template))
        (t/is (= (:email profile) to))
        (t/is (= (:fullname profile) name))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; VERIFY-TOKEN AUDIT ATTRIBUTION
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest verify-token-auth-audit-event-attributes-the-authenticated-profile
  ;; `verify-token` is anonymous, so the audit event cannot infer the profile
  ;; from the caller: the handler must declare it in the result metadata.
  (let [profile (th/create-profile* 1 {:is-active true})
        token   (tokens/generate th/*system*
                                 {:iss :auth
                                  :exp (ct/in-future "1h")
                                  :profile-id (:id profile)})
        out     (th/command! {::th/type :verify-token
                              :token token})]
    (t/is (th/success? out))
    (t/is (= (:id profile)
             (get-in (meta (:result out)) [:app.loggers.audit/profile-id])))))

(t/deftest verify-token-invitation-audit-event-attributes-the-accepting-profile
  ;; Both the invitation claims and the response carry the inviter's
  ;; profile-id, so the event must not end up on the inviter: the member who
  ;; clicked the link is the one who accepted the invitation.
  (with-redefs [app.config/flags #{:login-with-password}]
    (let [owner  (th/create-profile* 1 {:is-active true})
          team   (th/create-team* 1 {:profile-id (:id owner)})
          member (th/create-profile* 2 {:is-active true
                                        :email "invited@example.com"})
          email  (:email member)
          token  (tokens/generate th/*system*
                                  {:iss :team-invitation
                                   :exp (ct/in-future "48h")
                                   :role :editor
                                   :profile-id (:id owner)
                                   :team-id (:id team)
                                   :member-email email
                                   :member-id (:id member)})]
      (th/db-insert! :team-invitation
                     {:id (uuid/random)
                      :team-id (:id team)
                      :email-to email
                      :created-by (:id owner)
                      :role "editor"
                      :valid-until (ct/in-future "48h")})

      (let [out     (th/command! {::th/type :verify-token
                                  :token token
                                  ::rpc/profile-id (:id member)
                                  ::rpc/auth-type :session})
            event-pid (get-in (meta (:result out)) [:app.loggers.audit/profile-id])]
        (t/is (th/success? out))
        (t/is (= (:id member) event-pid))
        (t/is (not= (:id owner) event-pid))))))

(t/deftest delete-profile-audit-event-carries-profile-data
  ;; The event used to carry empty props because every param is namespaced and
  ;; clean-props drops them; the projection needs the deleted identity.
  (let [profile (th/create-profile* 1 {:is-active true})
        out     (th/command-raw! {::th/type :delete-profile
                                  ::rpc/profile-id (:id profile)})
        props   (:app.loggers.audit/props (meta out))]
    (t/is (= (:id profile) (:id props)))
    (t/is (= "profile1.test@nodomain.com" (:email props)))
    (t/is (= "Profile 1" (:fullname props)))
    (t/is (ct/inst? (:created-at props)))
    (t/is (ct/inst? (:modified-at props)))
    (t/is (ct/inst? (:deleted-at props)))))

(t/deftest delete-profile-is-idempotent
  ;; Deleting an already-deleted profile (client retry after a lost response)
  ;; succeeds: the row is still there, only marked.
  (let [profile (th/create-profile* 1 {:is-active true})
        params  {::th/type :delete-profile
                 ::rpc/profile-id (:id profile)}
        first-out (th/command-raw! params)]
    (t/is (th/success? first-out))
    (let [second-out (th/command-raw! params)]
      (t/is (th/success? second-out))
      (t/is (= (:id profile)
               (get-in (meta second-out) [:app.loggers.audit/props :id]))))))

(t/deftest update-profile-photo-rejects-forged-file
  ;; A transit body like {"~:file": {"~:path": ["~#path", "/etc/passwd"]}}
  ;; decodes to this exact map. Without a multipart request it must fail at
  ;; params validation, before any file is read.
  (let [prof (th/create-profile* 1)
        out  (th/command! {::th/type :update-profile-photo
                           ::rpc/profile-id (:id prof)
                           :file {:filename "evil.jpg"
                                  :size 123
                                  :path (fs/path "/etc/passwd")
                                  :mtype "image/jpeg"}})]
    (t/is (th/ex-of-code? (:error out) :params-validation))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Trusted origin on the sensitive email links
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private canonical-public-uri "http://localhost:3449/penpot")

(def ^:private trusted-link-cases
  [{:headers {"x-penpot-origin" "https://alt.example.com"}
    :expected "https://alt.example.com/penpot"}
   {:headers {"origin" "https://alt.example.com"}
    :expected "https://alt.example.com/penpot"}
   {:headers {"x-penpot-origin" "https://evil.example.com"}
    :expected canonical-public-uri}
   {:headers {"x-penpot-origin" "null"}
    :expected canonical-public-uri}
   {:headers {}
    :expected canonical-public-uri}])

(defn- with-trusted-link-config
  [f]
  (binding [cf/config (assoc cf/config
                             :public-uri canonical-public-uri
                             :trusted-origins #{"https://alt.example.com"})]
    (f)))

(defn- sent-public-uri
  [mock]
  (some-> mock deref :call-args-list first second :public-uri str))

(t/deftest recovery-link-base-follows-trusted-origins
  (doseq [[i {:keys [headers expected]}] (map-indexed vector trusted-link-cases)]
    (with-trusted-link-config
      #(with-mocks [mock {:target 'app.email/send-template :return nil}
                    _    {:target 'app.rpc.commands.auth/elapsed-verify-threshold?
                          :return true}]
         (let [profile (th/create-profile* (inc i) {:is-active true})
               out     (th/command-through-middleware
                        {::th/type :request-profile-recovery
                         :email    (:email profile)}
                        {:headers headers})]
           (t/is (th/success? out) headers)
           (t/is (= expected (sent-public-uri mock)) headers))))))

(t/deftest email-change-link-base-follows-trusted-origins
  (doseq [[i {:keys [headers expected]}] (map-indexed vector trusted-link-cases)]
    (with-trusted-link-config
      #(with-mocks [mock {:target 'app.email/send-template :return nil}]
         (let [profile (th/create-profile* (inc i))
               out     (th/command-through-middleware
                        {::th/type       :request-email-change
                         ::rpc/profile-id (:id profile)
                         :email          (str "changed-" i "@example.com")}
                        {:headers headers})]
           (t/is (th/success? out) headers)
           (t/is (= expected (sent-public-uri mock)) headers))))))

(t/deftest verification-link-base-follows-trusted-origins
  (doseq [[i {:keys [headers expected]}] (map-indexed vector trusted-link-cases)]
    (with-trusted-link-config
      #(with-mocks [mock {:target 'app.email/send-template :return nil}]
         (let [email   (str "verify-" (uuid/next) "@example.com")
               itoken  (tokens/generate th/*system*
                                        {:iss :team-invitation
                                         :exp (ct/in-future "48h")
                                         :role :editor
                                         :team-id uuid/zero
                                         :member-email email})
               prep    (th/command-through-middleware
                        {::th/type :prepare-register-profile
                         :invitation-token itoken
                         :fullname "foobar"
                         :email email
                         :password "Foobar12!"}
                        {:headers headers})
               reg     (th/command-through-middleware
                        {::th/type :register-profile
                         :token (:token (:result prep))}
                        {:headers headers})]
           (t/is (th/success? prep) headers)
           (t/is (th/success? reg) headers)
           (t/is (= expected (sent-public-uri mock)) headers))))))
