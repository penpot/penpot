;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.loggers-audit-test
  "Tests for the anonymisation filter applied to the telemetry shadow rows."
  (:require
   [app.common.uuid :as uuid]
   [app.http :as-alias http]
   [app.http.session :as-alias session]
   [app.loggers.audit :as audit]
   [app.rpc :as-alias rpc]
   [app.util.services :as-alias sv]
   [clojure.test :as t]))

(def ^:private profile-id (uuid/next))

(t/deftest exporter-session-attribution
  (let [job-id  (uuid/next)
        request {::session/service {:type :exporter
                                    :job-id job-id
                                    :profile-id profile-id}
                 :headers {"x-client" "app"
                           "x-external-session-id" "untrusted-session"
                           "x-event-origin" "secret"
                           "user-agent" "secret"
                           "x-frontend-version" "secret"}}
        file-id (uuid/next)
        params  (with-meta {:file-id file-id
                            :share-id (uuid/next)
                            :extra {:token "secret" :share-id (uuid/next)}}
                  {::http/request request})
        event   (audit/prepare-rpc-event {::rpc/module "main"}
                                         {::sv/name "get-page"}
                                         params
                                         (with-meta {} {::audit/profile-id (uuid/next)
                                                        ::audit/context {:external-session-id "forged"
                                                                         :job-id (uuid/next)}}))]
    (t/is (= profile-id (:profile-id event)))
    (t/is (= "exporter" (get-in event [:context :initiator])))
    (t/is (= job-id (get-in event [:context :job-id])))
    (t/is (not (contains? (:context event) :external-session-id)))
    (t/is (not (contains? (:context event) :client-event-origin)))
    (t/is (not (contains? (:context event) :client-user-agent)))
    (t/is (not (contains? (:context event) :client-version)))
    (t/is (not (contains? (:props event) :share-id)))
    (t/is (= {:file-id file-id} (:props event)))
    (let [shadow (audit/filter-telemetry-context (assoc event :source "backend"))]
      (t/is (= "exporter" (get-in shadow [:context :initiator])))
      (t/is (not (contains? (:context shadow) :job-id))))))

(t/deftest client-headers-do-not-assert-exporter-identity
  (let [request {:headers {"x-client" "exporter"}}
        params  (with-meta {::rpc/profile-id profile-id} {::http/request request})
        event   (audit/prepare-rpc-event {::rpc/module "main"}
                                         {::sv/name "get-page"}
                                         params
                                         {})]
    (t/is (= profile-id (:profile-id event)))
    (t/is (= "app" (get-in event [:context :initiator])))
    (t/is (not (contains? (:context event) :job-id)))))

(t/deftest exporter-font-audit-ignores-unvalidated-page-params
  (let [file-id (uuid/next)
        request {::session/service {:type :exporter
                                    :job-id (uuid/next)
                                    :profile-id profile-id}}
        params  (with-meta {:file-id file-id
                            :page-id {:token "secret"}
                            :object-id {:share-id (uuid/next)}}
                  {::http/request request})
        event   (audit/prepare-rpc-event {::rpc/module "main"}
                                         {::sv/name "get-font-variants"}
                                         params
                                         {})]
    (t/is (= {:file-id file-id} (:props event)))))

(defn- shadow-props
  [event]
  (:props (audit/filter-telemetry-props event)))

(t/deftest identify-keeps-the-session-origin-fields
  (let [props (shadow-props {:source "frontend"
                             :type "identify"
                             :name "signin"
                             :props {:id profile-id
                                     :auth-backend "penpot"
                                     :source "register"
                                     :activation "immediate"}})]
    (t/is (= "register" (:source props)))
    (t/is (= "immediate" (:activation props)))
    (t/is (= "penpot" (:auth-backend props)))
    (t/is (= profile-id (:id props)))))

(t/deftest identify-drops-personal-data-and-derives-the-domain
  (let [props (shadow-props {:source "frontend"
                             :type "identify"
                             :name "signin"
                             :props {:id profile-id
                                     :email "someone@example.com"
                                     :fullname "Some One"}})]
    (t/is (not (contains? props :email)))
    (t/is (not (contains? props :fullname)))
    (t/is (= "example.com" (:email-domain props)))))

(t/deftest backend-auth-event-keeps-activation-and-drops-action
  (let [props (shadow-props {:source "backend"
                             :type "action"
                             :name "register-profile"
                             :props {:id profile-id
                                     :activation "email-verification"
                                     :action "register"}})]
    (t/is (= "email-verification" (:activation props)))
    (t/is (not (contains? props :action)))))

(t/deftest absent-origin-fields-are-not-emitted-as-nil
  (let [props (shadow-props {:source "frontend"
                             :type "identify"
                             :name "signin"
                             :props {:id profile-id}})]
    (t/is (not (contains? props :source)))
    (t/is (not (contains? props :activation)))
    (t/is (not (contains? props :auth-backend)))
    (t/is (not (contains? props :email-domain)))))

(t/deftest strings-outside-the-allowlist-are-dropped
  (let [props (shadow-props {:source "frontend"
                             :type "identify"
                             :name "signin"
                             :props {:id profile-id
                                     :fullname "Some One"
                                     :anything "else"}})]
    (t/is (not (contains? props :fullname)))
    (t/is (not (contains? props :anything)))))

(t/deftest events-outside-the-auth-branch-keep-the-default-filter
  (let [props (shadow-props {:source "backend"
                             :type "action"
                             :name "create-file"
                             :props {:id profile-id
                                     :team-id profile-id
                                     :activation "immediate"}})]
    (t/is (= profile-id (:id props)))
    (t/is (= profile-id (:team-id props)))
    (t/is (not (contains? props :activation)))))
