;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.srepl-main-test
  (:require
   [app.common.time :as ct]
   [app.db :as db]
   [app.srepl.cli :as cli]
   [app.srepl.main :as srepl]
   [app.system :as sys]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [mockery.core :refer [with-mocks]]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(t/deftest direct-job-execution-is-not-public
  (t/is (not (contains? (ns-publics 'app.srepl.main) 'run-job))))

(t/deftest submit-job-allows-an-explicit-queue-without-changing-the-default
  (with-redefs [sys/system th/*system*]
    (let [maintenance (srepl/submit-job :jobs-gc {} {:queue :maintenance})
          default     (srepl/submit-job :jobs-gc)]
      (t/is (= "maintenance" (:queue (th/db-get :job {:id maintenance}))))
      (t/is (= "application" (:queue (th/db-get :job {:id default})))))))

(t/deftest submit-job-rejects-legacy-and-unknown-queues
  (with-redefs [sys/system th/*system*]
    (t/is (thrown? clojure.lang.ExceptionInfo (srepl/submit-job :jobs-gc {} {:queue :cron})))
    (t/is (thrown? clojure.lang.ExceptionInfo (srepl/submit-job :jobs-gc {} {:queue "unknown"})))
    (t/is (empty? (th/db-query :job {:name "jobs-gc"})))))

(t/deftest storage-schedule-id-is-not-an-executable-job
  (with-redefs [sys/system th/*system*]
    (let [error (try
                  (srepl/submit-job :storage-pending-gc {} {:queue :maintenance})
                  nil
                  (catch clojure.lang.ExceptionInfo cause cause))]
      (t/is (= :no-job-definition (th/ex-code error)))
      (t/is (empty? (th/db-query :job {:queue "maintenance"}))))))

(t/deftest standalone-snapshot-helpers-are-not-public
  (let [publics (ns-publics 'app.srepl.main)]
    (t/is (not (contains? publics 'take-file-snapshot)))
    (t/is (not (contains? publics 'restore-file-snapshot)))
    (t/is (not (contains? publics 'list-file-snapshots)))))

(t/deftest object-restore-helpers-are-not-public
  (let [publics (ns-publics 'app.srepl.main)]
    (t/is (not (contains? publics 'restore-file!)))
    (t/is (not (contains? publics 'restore-project!)))
    (t/is (not (contains? publics 'restore-team!)))
    (t/is (not (contains? publics 'restore-profile!)))))

(t/deftest parse-emails
  (t/is (= ["some@example.com"]
           (srepl/parse-emails "some@example.com")))

  (t/is (= ["some@example.com" "other@example.com"]
           (srepl/parse-emails "some@example.com,other@example.com")))

  (t/is (= ["some@example.com" "other@example.com"]
           (srepl/parse-emails " some@example.com , other@example.com ,")))

  (t/is (= ["some@example.com" "other@example.com"]
           (srepl/parse-emails ["some@example.com" "other@example.com"])))

  (t/is (= [] (srepl/parse-emails ",")))

  (t/is (thrown? clojure.lang.ExceptionInfo
                 (srepl/parse-emails 42))))

(t/deftest delete-profile-emits-identifiable-audit-event
  ;; SREPL has no actor, so the event profile stays zero; the subject id in
  ;; props is what makes the row attributable.
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})]
      (with-redefs [sys/system th/*system*]
        (srepl/delete-profile! (str (:id profile))))
      (t/is (:due (th/db-exec-one! ["SELECT deleted_at <= clock_timestamp() AS due FROM profile WHERE id = ?"
                                    (:id profile)])))
      (let [events (->> (:call-args-list @audit-mock)
                        (map second))]
        (t/is (= 1 (count events)))
        (let [event (first events)]
          (t/is (= "delete-profile" (:name event)))
          (t/is (= "action" (:type event)))
          ;; No actor on SREPL calls; insert defaults the missing profile
          ;; to the zero one.
          (t/is (nil? (:profile-id event)))
          (t/is (= (:id profile) (get-in event [:props :id]))))))))

(t/deftest delete-file-carries-its-team
  ;; The SREPL event must carry its team, so a consumer can key on it
  ;; without joining production tables.
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})
          team-id (:default-team-id profile)
          proj    (th/create-project* 1 {:profile-id (:id profile) :team-id team-id})
          file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id proj)})]
      (with-redefs [sys/system th/*system*]
        (srepl/delete-file! (str (:id file))))
      (let [event (-> @audit-mock :call-args-list first second)]
        (t/is (= "delete-file" (:name event)))
        (t/is (= team-id (get-in event [:props :team-id])))))))

(t/deftest delete-team-emits-identifiable-audit-event
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})
          team    (th/create-team* 95 {:profile-id (:id profile)})]
      (with-redefs [sys/system th/*system*]
        (srepl/delete-team! (str (:id team))))
      (let [events (->> (:call-args-list @audit-mock)
                        (map second))]
        (t/is (= 1 (count events)))
        (let [event (first events)]
          (t/is (= "delete-team" (:name event)))
          (t/is (= "action" (:type event)))
          (t/is (= (:id team) (get-in event [:props :id])))
          (t/is (= "explicit call to delete-team!"
                   (get-in event [:context :cause]))))))))

(t/deftest update-profile-email-changes-email
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}]
    (with-redefs [sys/system th/*system*]
      (let [profile (th/create-profile* 1 {:is-active true})
            result  (srepl/update-profile-email!
                     :email (:email profile)
                     :new-email "corrected@example.com")]
        (t/is (= :updated result))
        (t/is (= "corrected@example.com"
                 (:email (th/db-get :profile {:id (:id profile)}))))
        (let [event (->> (:call-args-list @audit-mock)
                         (map second)
                         first)]
          (t/is (= "update-profile-email" (:name event)))
          (t/is (= "action" (:type event)))
          (t/is (= (:id profile) (get-in event [:props :id])))
          (t/is (= (:email profile) (get-in event [:props :email])))
          (t/is (= "corrected@example.com"
                   (get-in event [:props :new-email]))))))))

(t/deftest update-profile-email-rejects-collision
  (with-redefs [sys/system th/*system*]
    (let [profile1 (th/create-profile* 1 {:is-active true})
          profile2 (th/create-profile* 2 {:is-active true})
          error    (try
                     (srepl/update-profile-email!
                      :email (:email profile1)
                      :new-email (:email profile2))
                     (catch Throwable e e))]
      (t/is (th/ex-of-code? error :email-already-exists))
      (t/is (= (:email profile1)
               (:email (th/db-get :profile {:id (:id profile1)})))))))

(t/deftest update-profile-email-unchanged-when-same
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}]
    (with-redefs [sys/system th/*system*]
      (let [profile (th/create-profile* 1 {:is-active true})
            result  (srepl/update-profile-email!
                     :email (:email profile)
                     :new-email (:email profile))]
        (t/is (= :unchanged result))
        (t/is (empty? (:call-args-list @audit-mock)))))))

(t/deftest update-profile-email-not-found
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}]
    (with-redefs [sys/system th/*system*]
      (let [error (try
                    (srepl/update-profile-email!
                     :email "missing@example.com"
                     :new-email "corrected@example.com")
                    (catch Throwable e e))]
        (t/is (th/ex-of-code? error :profile-not-found))
        (t/is (= :not-found (:type (ex-data error))))
        (t/is (empty? (:call-args-list @audit-mock)))))))

(t/deftest clear-email-complaint-reports-deletes-and-unmutes
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}]
    (with-redefs [sys/system th/*system*]
      (let [profile (th/create-profile* 1 {:is-active true :is-muted true
                                           :email "bounced@example.com"})
            _       (th/create-complaint-for th/*system*
                                             {:id (:id profile) :type :bounce})
            _       (th/create-complaint-for th/*system*
                                             {:id (:id profile) :type :complaint})
            _       (th/create-global-complaint-for th/*system*
                                                    {:email (:email profile)
                                                     :type :bounce})
            _       (th/create-global-complaint-for th/*system*
                                                    {:email (:email profile)
                                                     :type :complaint})
            result  (srepl/clear-email-complaint-reports! (:email profile))]
        (t/is (= :cleared result))
        (t/is (empty? (th/db-query :global-complaint-report
                                   {:email (:email profile)})))
        (t/is (empty? (th/db-query :profile-complaint-report
                                   {:profile-id (:id profile)})))
        (t/is (false? (:is-muted (th/db-get :profile {:id (:id profile)}))))
        (let [event (->> (:call-args-list @audit-mock)
                         (map second)
                         first)]
          (t/is (= "clear-email-complaint-reports" (:name event)))
          (t/is (= "action" (:type event)))
          (t/is (= (:id profile) (get-in event [:props :id])))
          (t/is (= (:email profile) (get-in event [:props :email]))))))))

(t/deftest clear-email-complaint-reports-without-profile
  (with-mocks [audit-mock {:target 'app.loggers.audit/insert :return nil}]
    (with-redefs [sys/system th/*system*]
      (let [email "orphan-bounce@example.com"
            _     (th/create-global-complaint-for th/*system*
                                                  {:email email :type :bounce})
            result (srepl/clear-email-complaint-reports! email)]
        (t/is (= :cleared result))
        (t/is (empty? (th/db-query :global-complaint-report {:email email})))
        (let [event (->> (:call-args-list @audit-mock)
                         (map second)
                         first)]
          (t/is (= "clear-email-complaint-reports" (:name event)))
          (t/is (= email (get-in event [:props :email])))
          (t/is (nil? (get-in event [:props :id]))))))))

(defn- get-deleted-at
  [table id]
  (:deleted-at (th/db-get table {:id id} {::db/remove-deleted false})))

(t/deftest profile-redelete-accepts-an-earlier-deadline
  (let [profile  (th/create-profile* 1)
        id       (:id profile)
        deadline (ct/truncate (ct/in-future "1h") :micros)]
    (th/db-update! :profile {:deleted-at (ct/in-future "2h")} {:id id})
    (#'srepl/delete-now th/*system* :profile id deadline)
    (t/is (= deadline (get-deleted-at :profile id)))))

(t/deftest profile-redelete-keeps-an-earlier-existing-deadline
  (let [profile  (th/create-profile* 1)
        id       (:id profile)
        deadline (ct/truncate (ct/in-future "1h") :micros)]
    (th/db-update! :profile {:deleted-at deadline} {:id id})
    (#'srepl/delete-now th/*system* :profile id (ct/in-future "2h"))
    (t/is (= deadline (get-deleted-at :profile id)))))

(t/deftest root-only-mark-rolls-back-with-transaction
  (let [profile (th/create-profile* 1)
        id      (:id profile)]
    (t/is (thrown? Exception
                   (db/tx-run! th/*system*
                               (fn [cfg]
                                 (#'srepl/delete-now cfg :profile id (ct/in-future "1h"))
                                 (throw (ex-info "rollback" {}))))))
    (t/is (nil? (get-deleted-at :profile id)))))

(t/deftest profile-redelete-keeps-deadline-and-does-not-submit-a-cascade
  (let [profile  (th/create-profile* 1)
        id       (:id profile)
        first-at (ct/truncate (ct/in-future "1h") :micros)]
    (#'srepl/delete-now th/*system* :profile id first-at)
    (#'srepl/delete-now th/*system* :profile id (ct/in-future "2h"))
    (t/is (= first-at (get-deleted-at :profile id)))
    (t/is (empty? (th/db-query :job {:name "delete-object"})))))

(t/deftest profile-deletion-marks-only-the-profile
  (let [profile (th/create-profile* 1)
        id      (:id profile)]
    (#'srepl/delete-now th/*system* :profile id (ct/in-future "1h"))
    (t/is (nil? (get-deleted-at :team (:default-team-id profile))))
    (t/is (some? (get-deleted-at :profile id)))))

(t/deftest bulk-email-deletion-records-root
  (let [profile (th/create-profile* 1)]
    (with-redefs [sys/system th/*system*]
      (t/is (= [(:id profile)] (:deleted (srepl/delete-profiles-by-email! (:email profile)))))
      (t/is (some? (get-deleted-at :profile (:id profile))))
      (t/is (nil? (get-deleted-at :team (:default-team-id profile)))))))

(t/deftest bulk-file-deletion-records-root
  (let [profile (th/create-profile* 1)
        file    (java.io.File/createTempFile "srepl-profiles-" ".txt")]
    (try
      (spit file (str (:email profile) "\n"))
      (t/is (= {:deleted 1 :total 1}
               (srepl/delete-profiles-in-bulk! th/*system* (.getPath file))))
      (t/is (some? (get-deleted-at :profile (:id profile))))
      (t/is (nil? (get-deleted-at :team (:default-team-id profile))))
      (finally
        (.delete file)))))

(t/deftest cli-soft-delete-records-only-a-new-root
  (let [profile (th/create-profile* 1)]
    (with-redefs-fn {#'cli/get-current-system (constantly th/*system*)}
      (fn []
        (t/is (true? (cli/exec {:cmd "delete-profile" :params {:email (:email profile) :soft true}})))
        (t/is (some? (get-deleted-at :profile (:id profile))))
        (t/is (nil? (get-deleted-at :team (:default-team-id profile))))
        (t/is (false? (cli/exec {:cmd "delete-profile" :params {:email (:email profile) :soft true}})))))))

(t/deftest cli-hard-delete-removes-profile
  (let [profile (th/create-profile* 1)
        id      (:id profile)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/exec-one! cfg ["SET LOCAL rules.deletion_protection TO off"])
                  (db/update! cfg :profile {:deleted-at (ct/in-future "1h")} {:id id})
                  (with-redefs-fn {#'cli/get-current-system (constantly cfg)}
                    (fn []
                      (t/is (true? (cli/exec {:cmd "delete-profile" :params {:email (:email profile)}})))))
                  (t/is (nil? (db/get* cfg :profile {:id id} {::db/remove-deleted false})))))))

(t/deftest cli-hard-delete-removes-every-profile-with-the-same-email
  (db/tx-run! th/*system*
              (fn [cfg]
                (let [{:keys [id email]} (th/create-profile* cfg 1 {:is-active true})]
                  (db/update! cfg :profile {:deleted-at (ct/in-future "1h")} {:id id})
                  (let [active-id (:id (th/create-profile* cfg 2 {:email email :is-active true}))
                        other-id  (:id (th/create-profile* cfg 3 {}))
                        command   {:cmd "delete-profile" :params {:email email :soft false}}]
                    (db/exec-one! cfg ["SET LOCAL rules.deletion_protection TO off"])
                    (with-redefs-fn {#'cli/get-current-system (constantly cfg)}
                      (fn []
                        (t/is (true? (cli/exec command)))
                        (t/is (nil? (db/get* cfg :profile {:id id} {::db/remove-deleted false})))
                        (t/is (nil? (db/get* cfg :profile {:id active-id} {::db/remove-deleted false})))
                        (t/is (some? (db/get* cfg :profile {:id other-id})))
                        (t/is (false? (cli/exec command))))))))))
