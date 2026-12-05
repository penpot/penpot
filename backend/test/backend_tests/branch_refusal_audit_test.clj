;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns backend-tests.branch-refusal-audit-test
  "A branch operation that a size gate or the concurrency limiter refuses
  leaves an audit event, as an operation that ran does: the outcome
  `refused`, the code, the limit, and what the gate counted."
  (:require
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.loggers.audit :as audit]
   [app.rpc :as rpc]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [promesa.exec.bulkhead :as pbh]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- audit-flags
  "The test flags with branching on and an audit consumer, so audit
  events are written."
  []
  (conj cf/flags :branching :nexus))

(defn- with-events
  "Run `f` and return `[result events]`: what `f` returned and the audit
  events submitted meanwhile."
  [f]
  (let [events (atom [])]
    (with-redefs [audit/submit (fn [_cfg event] (swap! events conj event))]
      (let [result (f)]
        [result @events]))))

(defn- setup
  [n]
  (let [profile (th/create-profile* n {:is-active true})
        file    (th/create-file* n {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    {:profile profile :file file}))

(defn- create-branch*
  [{:keys [profile file]} name]
  (th/command! {::th/type :create-file-branch
                ::rpc/profile-id (:id profile)
                :file-id (:id file)
                :name name}))

(t/deftest a-size-refusal-leaves-an-audit-event
  (th/with-audit-config (audit-flags)
    [cf/get (th/config-get-mock {:branching-max-shapes 0})]
    (let [ctx            (setup 1)
          [out events]   (with-events #(create-branch* ctx "too-big"))
          [event :as all] (filter #(= "create-file-branch" (:name %)) events)]

      (t/testing "the user sees the refusal unchanged"
        (t/is (= :branching-shape-limit-exceeded (-> out :error ex-data :code))))

      (t/testing "the refusal is recorded with what the gate saw"
        (t/is (= 1 (count all)))
        (t/is (= {:branch-operation "create-branch"
                  :branch-outcome "refused"
                  :branch-refusal-code "branching-shape-limit-exceeded"
                  :branch-limit 0
                  :branch-actual 1
                  :branch-object-count 1}
                 (select-keys (:props event)
                              [:branch-operation :branch-outcome :branch-refusal-code
                               :branch-limit :branch-actual :branch-object-count])))
        (t/is (int? (-> event :props :branch-duration-ms)))
        (t/is (= (-> ctx :profile :id) (:profile-id event)))))))

(defn- with-limited-create
  "Call `create-file-branch` through the whole RPC chain with a
  concurrency limiter in it, which the test system leaves out, and the
  limiter refusing every call as a full queue does."
  [{:keys [profile file]} name]
  (th/with-climit [climit {:create-file-branch/global {:permits 2 :queue 0 :timeout 1000}
                           :create-file-branch/by-profile {:permits 1 :queue 0 :timeout 1000}}]
    (let [handler #'app.rpc.commands.files-branch/sm$create-file-branch
          cfg     (assoc th/*system*
                         ::rpc/climit climit
                         ::rpc/module "main"
                         ::rpc/type "command")
          method  (#'app.rpc/wrap cfg @handler (meta handler))
          params  (#'th/prepare-rpc-params {::th/type :create-file-branch
                                            ::rpc/profile-id (:id profile)
                                            :file-id (:id file)
                                            :name name})]
      (with-redefs [pbh/invoke! (fn [_limiter _handler]
                                  (throw (ex-info "bulkhead full"
                                                  {:type :bulkhead-error
                                                   :code :capacity-limit-reached})))]
        (th/try-on! (method cfg params))))))

(t/deftest a-concurrency-refusal-leaves-an-audit-event
  (th/with-audit-config (audit-flags)
    (let [ctx             (setup 1)
          [out events]    (with-events #(with-limited-create ctx "crowded"))
          [event :as all] (filter #(= "create-file-branch" (:name %)) events)]

      (t/testing "the user sees the refusal unchanged"
        (t/is (= :concurrency-limit (-> out :error ex-data :type)))
        (t/is (= :capacity-limit-reached (-> out :error ex-data :code))))

      (t/testing "the refusal is recorded with the limit that fired"
        (t/is (= 1 (count all)))
        (t/is (= {:branch-operation "create-branch"
                  :branch-outcome "refused"
                  :branch-refusal-code "capacity-limit-reached"
                  :branch-limit-id "create-file-branch/by-profile"}
                 (select-keys (:props event)
                              [:branch-operation :branch-outcome :branch-refusal-code
                               :branch-limit-id])))
        (t/is (= 1 (-> event :props :branch-limit)))))))

(defn- with-limited-end
  "Call `end-file-branch` through the whole RPC chain, with the
  concurrency limiter of integrations refusing every call as a full
  queue does."
  [{:keys [profile]} branch-id]
  (th/with-climit [climit {:file-branch-integration/global {:permits 2 :queue 0 :timeout 1000}}]
    (let [handler #'app.rpc.commands.files-branch/sm$end-file-branch
          cfg     (assoc th/*system*
                         ::rpc/climit climit
                         ::rpc/module "main"
                         ::rpc/type "command")
          method  (#'app.rpc/wrap cfg @handler (meta handler))
          params  (#'th/prepare-rpc-params {::th/type :end-file-branch
                                            ::rpc/profile-id (:id profile)
                                            :branch-id branch-id})]
      (with-redefs [pbh/invoke! (fn [_limiter _handler]
                                  (throw (ex-info "bulkhead full"
                                                  {:type :bulkhead-error
                                                   :code :capacity-limit-reached})))]
        (th/try-on! (method cfg params))))))

(t/deftest a-concurrency-refusal-of-an-end-leaves-an-audit-event
  (th/with-audit-config (audit-flags)
    (let [ctx             (setup 1)
          branch-id       (-> (create-branch* ctx "crowded-end") :result :id)
          [out events]    (with-events #(with-limited-end ctx branch-id))
          [event :as all] (filter #(= "end-file-branch" (:name %)) events)]

      (t/testing "the user sees the refusal unchanged"
        (t/is (= :concurrency-limit (-> out :error ex-data :type))))

      (t/testing "the refusal is recorded with the limit that fired"
        (t/is (= 1 (count all)))
        (t/is (= {:branch-operation "end"
                  :branch-outcome "refused"
                  :branch-refusal-code "capacity-limit-reached"
                  :branch-limit-id "file-branch-integration/global"}
                 (select-keys (:props event)
                              [:branch-operation :branch-outcome :branch-refusal-code
                               :branch-limit-id])))
        (t/is (= "open" (:status (th/db-get :file-branch {:id branch-id}))))))))

(t/deftest an-error-that-is-no-refusal-leaves-no-refusal-event
  (th/with-audit-config (audit-flags)
    (let [{:keys [profile]} (setup 1)
          [out events]      (with-events #(create-branch* {:profile profile
                                                           :file {:id (uuid/random)}}
                                                          "nowhere"))]
      (t/is (some? (:error out)))
      (t/is (not-any? #(= "refused" (-> % :props :branch-outcome)) events)))))
