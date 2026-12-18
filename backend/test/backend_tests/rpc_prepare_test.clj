;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-prepare-test
  (:require
   [app.common.schema :as sm]
   [app.common.transit :as tr]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.http :as-alias http]
   [app.loggers.audit :as audit]
   [app.nitrate :as nitrate]
   [app.nitrate.sso :as sso]
   [app.rpc :as-alias rpc]
   [app.rpc.permissions :as perms]
   [app.rpc.prepare :as prepare]
   [app.util.services :as-alias sv]
   [backend-tests.helpers :as th]
   [clojure.string :as str]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- wrap-prepare
  [handler mdata]
  (#'prepare/wrap-prepare nil handler mdata))

(defn- wrap-sso-pipeline
  [handler mdata]
  (let [gate (#'sso/wrap-nitrate-sso nil handler mdata)]
    (wrap-prepare gate mdata)))

(defn- with-request
  [params profile-id]
  (with-meta (assoc params ::rpc/profile-id profile-id)
    {::http/request {}}))

(defn- create-fixture
  []
  (let [owner         (th/create-profile* 1 {:is-active true})
        stranger      (th/create-profile* 2 {:is-active true})
        team          (th/create-team* 1 {:profile-id (:id owner)})
        project       (th/create-project* 1 {:profile-id (:id owner)
                                             :team-id (:id team)})
        file          (th/create-file* 1 {:profile-id (:id owner)
                                          :project-id (:id project)})
        stranger-file (th/create-file* 2 {:profile-id (:id stranger)
                                          :project-id (:default-project-id stranger)})]
    {:owner       owner
     :stranger    stranger
     :team        team
     :project     project
     :file        file
     :stranger-file stranger-file}))

(t/deftest large-custom-reference-batches-preserve-first-seen-order
  (let [team-a    (uuid/random)
        team-b    (uuid/random)
        org       (uuid/random)
        refs      (mapv (fn [n]
                          {:type :file :id (uuid/random)
                           :team-id (if (even? n) team-a team-b)})
                        (range 3000))
        project   {:type :project :id (uuid/random) :team-id team-b}
        org-ref   {:type :organization :id org}
        captured  (atom nil)
        mdata     {::sm/params [:map]
                   ::rpc/prepare (fn [_cfg params]
                                   {:params params
                                    :sso-refs (vec (concat [org-ref project] refs refs [project]))})}
        wrapped   (binding [cf/flags (conj cf/flags :admin-console)]
                    (wrap-prepare (fn [_cfg params] (reset! captured params)) mdata))]
    (wrapped th/*system* (with-request {} (uuid/random)))
    (let [prepared (::rpc/sso-refs (meta @captured))
          checks   (#'sso/get-prepared-checks "batch" prepared)]
      (t/is (= (into [(assoc org-ref :team-id team-b) project] refs) prepared))
      (t/is (= [org team-b team-a]
               (mapv #(or (:organization-id %) (force (:team-id %))) checks)))
      (t/is (= (into [[:project (:id project)]]
                     (map (juxt :type :id))
                     (filter #(= team-b (:team-id %)) refs))
               (force (:resources (second checks)))))
      (t/is (= (mapv (juxt :type :id) (filter #(= team-a (:team-id %)) refs))
               (force (:resources (nth checks 2))))))))

(t/deftest custom-skipped-project-is-rechecked-with-its-own-team
  (let [team-id    (uuid/random)
        project-id (uuid/random)
        reachable  (atom false)
        captured   (atom nil)
        mdata      {::sm/params [:map]
                    ::rpc/prepare (fn [_cfg params]
                                    {:params params
                                     :sso-refs []
                                     :sso-skipped [{:ref [:project project-id]
                                                    :access (fn [_cfg] (when @reachable {:team-id team-id}))}]})}
        wrapped    (binding [cf/flags (conj cf/flags :admin-console)]
                     (wrap-prepare (fn [_cfg params] (reset! captured params)) mdata))]
    (wrapped th/*system* (with-request {} (uuid/random)))
    (let [recheck (::rpc/recheck (meta @captured))]
      (t/is (= [] (recheck th/*system*)))
      (reset! reachable true)
      (t/is (= [{:type :project :id project-id :team-id team-id}]
               (recheck th/*system*))))))

(t/deftest skipped-reference-is-rechecked-before-deduplicating-by-team
  (let [old-team (uuid/random)
        new-team (uuid/random)
        project-id (uuid/random)
        captured (atom nil)
        mdata {::sm/params [:map]
               ::rpc/prepare (fn [_cfg params]
                               {:params params
                                :sso-refs [{:type :team :id old-team :team-id old-team}]
                                :sso-skipped [{:ref [:project project-id]
                                               :team-id old-team
                                               :access (fn [_cfg] {:team-id new-team})}]})}
        wrapped (binding [cf/flags (conj cf/flags :admin-console)]
                  (wrap-prepare (fn [_cfg params] (reset! captured params)) mdata))]
    (wrapped th/*system* (with-request {} (uuid/random)))
    (t/is (= [{:type :project :id project-id :team-id new-team}]
             ((::rpc/recheck (meta @captured)) th/*system*)))))

(t/deftest direct-reference-retains-authorization-snapshot-when-project-moves
  (let [owner (th/create-profile* 81 {:is-active true})
        other (th/create-profile* 82 {:is-active true})
        project-id (:default-project-id owner)
        old-team (:default-team-id owner)
        new-team (:default-team-id other)
        original perms/get-project-read-permissions
        moved (atom false)
        captured (atom nil)
        wrapped (binding [cf/flags (conj cf/flags :admin-console)]
                  (wrap-prepare (fn [_cfg params] (reset! captured params))
                                {::sm/params [:map [:project-id ::sm/uuid]]}))]
    (with-redefs [perms/get-project-read-permissions
                  (fn [cfg profile-id id]
                    (when (compare-and-set! moved false true)
                      (th/db-update! :project {:team-id new-team} {:id project-id}))
                    (original cfg profile-id id))]
      (wrapped th/*system* (with-request {:project-id project-id} (:id owner)))
      (t/is @moved)
      (t/is (= [{:type :project :id project-id :team-id old-team}]
               (::rpc/sso-refs (meta @captured)))))))

(t/deftest direct-skipped-project-rechecks-its-new-team
  (let [owner (th/create-profile* 83 {:is-active true})
        other (th/create-profile* 84 {:is-active true})
        project-id (:default-project-id other)
        new-team (:default-team-id owner)
        captured (atom nil)
        wrapped (binding [cf/flags (conj cf/flags :admin-console)]
                  (wrap-prepare (fn [_cfg params] (reset! captured params))
                                {::sm/params [:map [:project-id ::sm/uuid]]}))]
    (wrapped th/*system* (with-request {:project-id project-id} (:id owner)))
    (t/is (= [] (::rpc/sso-refs (meta @captured))))
    (th/db-update! :project {:team-id new-team} {:id project-id})
    (t/is (= [{:type :project :id project-id :team-id new-team}]
             ((::rpc/recheck (meta @captured)) th/*system*)))))

(t/deftest direct-project-move-during-authorization-does-not-expose-old-team
  (let [owner (th/create-profile* 85 {:is-active true})
        other (th/create-profile* 86 {:is-active true})
        project-id (:default-project-id other)
        new-team (:default-team-id owner)
        original perms/get-project-read-permissions
        moved (atom false)
        captured (atom nil)
        wrapped (binding [cf/flags (conj cf/flags :admin-console)]
                  (wrap-prepare (fn [_cfg params] (reset! captured params))
                                {::sm/params [:map [:project-id ::sm/uuid]]}))]
    (with-redefs [perms/get-project-read-permissions
                  (fn [cfg profile-id id]
                    (when (compare-and-set! moved false true)
                      (th/db-update! :project {:team-id new-team} {:id project-id}))
                    (original cfg profile-id id))]
      (wrapped th/*system* (with-request {:project-id project-id} (:id owner)))
      (t/is @moved)
      (t/is (= [{:type :project :id project-id :team-id new-team}]
               (::rpc/sso-refs (meta @captured)))))))

(t/deftest default-preparation-builds-direct-and-organization-references
  (let [{:keys [owner stranger team project file stranger-file]} (create-fixture)
        organization-id (uuid/random)
        captured        (atom nil)
        handler         (fn [_cfg params]
                          (reset! captured params)
                          ::ok)
        mdata           {::sv/name   "get-team"
                         ::sm/params [:map
                                      [:organization-id ::sm/uuid]
                                      [:team-id {:optional true} ::sm/uuid]
                                      [:project-id {:optional true} ::sm/uuid]
                                      [:file-id {:optional true} ::sm/uuid]]}
        wrapped         (binding [cf/flags (conj cf/flags :admin-console)]
                          (wrap-prepare handler mdata))]
    (with-redefs [nitrate/strict-organization-access?
                  (fn [_cfg profile-id organization-id']
                    (and (= (:id owner) profile-id)
                         (= organization-id organization-id')))]
      (t/is (= ::ok (wrapped th/*system*
                             (with-request {:organization-id organization-id
                                            :team-id         (:id team)
                                            :project-id      (:id project)
                                            :file-id         (:id file)}
                               (:id owner)))))
      (let [params  @captured
            meta    (meta params)]
        (t/is (= (:id team) (:team-id params)))
        (t/is (nil? (prepare/get-context params)))
        (t/is (true? (::rpc/prepared meta)))
        (t/is (nil? (::rpc/context meta)))
        (t/is (integer? (::nitrate/deadline meta)))
        (t/is (fn? (::rpc/recheck meta)))
        (t/is (= [{:type :organization :id organization-id :team-id (:id team)}
                  {:type :team :id (:id team) :team-id (:id team)}
                  {:type :project :id (:id project) :team-id (:id team)}
                  {:type :file :id (:id file) :team-id (:id team)}]
                 (::rpc/sso-refs meta))))

      (t/testing "unreachable and missing ids are skipped without failing the request"
        (reset! captured nil)
        (t/is (= ::ok (wrapped th/*system*
                               (with-request {:team-id (:id team)
                                              :file-id (:id stranger-file)}
                                 (:id owner)))))
        (t/is (= [{:type :team :id (:id team) :team-id (:id team)}]
                 (::rpc/sso-refs (meta @captured))))
        (reset! captured nil)
        (t/is (= ::ok (wrapped th/*system*
                               (with-request {:file-id (uuid/random)}
                                 (:id owner)))))
        (t/is (= [] (::rpc/sso-refs (meta @captured))))))

    (t/testing "a missing id parameter resolves nothing"
      (reset! captured nil)
      (t/is (= ::ok (wrapped th/*system*
                             (with-request {:team-id (uuid/random)}
                               (:id owner)))))
      (t/is (= [] (::rpc/sso-refs (meta @captured)))))))

(t/deftest default-preparation-fails-closed-on-unknown-params-schema
  (let [called  (atom false)
        handler (fn [_cfg _params]
                  (reset! called true)
                  ::ok)
        mdata   {::sv/name   "unknown-schema"
                 ::sm/params [:multi {:dispatch :kind}
                              [:team [:map [:team-id ::sm/uuid]]]]}
        wrapped (binding [cf/flags (conj cf/flags :admin-console)]
                  (wrap-prepare handler mdata))]
    (let [cause (try
                  (wrapped th/*system* (with-request {:team-id (uuid/random)}
                                         (uuid/random)))
                  nil
                  (catch Throwable cause cause))]
      (t/is (= :internal (:type (ex-data cause))))
      (t/is (= :unknown-params-schema (:code (ex-data cause))))
      (t/is (false? @called)))))

(t/deftest custom-preparation-completes-params-and-merges-references
  (let [{:keys [owner team project]} (create-fixture)
        team-b   (th/create-team* 2 {:profile-id (:id owner)})
        project-b (th/create-project* 2 {:profile-id (:id owner)
                                         :team-id (:id team-b)})
        file-b   (th/create-file* 3 {:profile-id (:id owner)
                                     :project-id (:id project-b)})
        team-c   (th/create-team* 3 {:profile-id (:id owner)})
        project-c (th/create-project* 3 {:profile-id (:id owner)
                                         :team-id (:id team-c)})
        file-c   (th/create-file* 4 {:profile-id (:id owner)
                                     :project-id (:id project-c)})
        captured (atom nil)
        handler  (fn [_cfg params]
                   (reset! captured params)
                   {:ok true})
        mdata    {::sv/name   "custom-method"
                  ::sm/params [:map
                               [:team-id {:optional true} ::sm/uuid]
                               [:file-id ::sm/uuid]]
                  ::rpc/prepare (fn [_cfg params]
                                  {:params   (assoc params :team-id (:id team))
                                   :context  {:selected :custom
                                              :secret   "prepared-secret"}
                                   :sso-refs [{:type :team :id (:id team) :team-id (:id team)}
                                              {:type :team :id (:id team-c) :team-id (:id team-c)}
                                              {:type :file :id (:id file-c) :team-id (:id team-c)}]})}
        wrapped  (binding [cf/flags (conj cf/flags :admin-console)]
                   (wrap-prepare handler mdata))]
    (t/is (= {:ok true}
             (wrapped th/*system*
                      (with-request {:file-id (:id file-b)} (:id owner)))))
    (let [params @captured
          meta   (meta params)]
      (t/is (= (:id team) (:team-id params)))
      (t/is (= {:selected :custom :secret "prepared-secret"}
               (prepare/get-context params)))
      (t/is (= [{:type :file :id (:id file-b) :team-id (:id team-b)}
                {:type :team :id (:id team) :team-id (:id team)}
                {:type :team :id (:id team-c) :team-id (:id team-c)}
                {:type :file :id (:id file-c) :team-id (:id team-c)}]
               (::rpc/sso-refs meta)))
      (t/is (not (contains? params ::rpc/context)))
      (t/is (not (contains? params ::rpc/sso-refs)))
      (t/is (not (contains? params ::nitrate/deadline)))
      (t/is (not (str/includes? (tr/encode-str params) "prepared-secret")))
      (let [event (audit/prepare-rpc-event th/*system* mdata params {:ok true})]
        (t/is (not (contains? (:props event) :context)))
        (t/is (not (contains? (:props event) ::nitrate/deadline)))
        (t/is (not (str/includes? (str (:props event)) "prepared-secret")))))))

(t/deftest prepared-gate-consumes-prepare-references-without-resolving
  (let [team-id (uuid/random)
        profile-id (uuid/random)
        calls   (atom [])
        handler (fn [_cfg _params] ::handler-called)
        mdata   {::sv/name   "prepared-team"
                 ::sm/params [:map [:team-id ::sm/uuid]]}
        gate    (binding [cf/flags (conj cf/flags :admin-console)]
                  (#'sso/wrap-nitrate-sso nil handler mdata))
        params  (with-meta {::rpc/profile-id profile-id}
                  {::http/request {}
                   ::rpc/prepared true
                   ::rpc/sso-refs [{:type :team :id team-id :team-id team-id}]
                   ::rpc/context  nil})]
    (with-redefs [nitrate/call (fn [_cfg method call-params]
                                 (swap! calls conj [method call-params])
                                 (when (= method :get-organization-sso-by-team)
                                   {:active true
                                    :issuer "https://idp.example.com"
                                    :organization-id (uuid/random)
                                    :exempt false}))]
      (let [cause (try
                    (gate th/*system* params)
                    nil
                    (catch Throwable cause cause))
            data  (ex-data cause)]
        (t/is (= :nitrate-sso-required (:code data)))
        (t/is (seq @calls))
        (t/is (some (fn [[method call-params]]
                      (and (= method :get-organization-sso-by-team)
                           (= team-id (:team-id call-params))))
                    @calls))))))

(t/deftest prepared-gate-allows-empty-references-and-fails-without-preparation
  (let [profile-id (uuid/random)
        handler    (fn [_cfg _params] ::handler-called)
        mdata      {::sv/name   "prepared-team"
                    ::sm/params [:map [:team-id ::sm/uuid]]}
        gate       (binding [cf/flags (conj cf/flags :admin-console)]
                     (#'sso/wrap-nitrate-sso nil handler mdata))]
    (t/testing "an explicitly empty prepared result runs no policy check"
      (let [calls  (atom [])
            params (with-meta {::rpc/profile-id profile-id}
                     {::http/request {}
                      ::rpc/prepared true
                      ::rpc/sso-refs []
                      ::rpc/context  nil})]
        (with-redefs [nitrate/call (fn [_cfg method call-params]
                                     (swap! calls conj [method call-params])
                                     nil)]
          (t/is (= ::handler-called (gate th/*system* params)))
          (t/is (empty? @calls)))))

    (t/testing "missing preparation fails closed even with forged map keys"
      (let [calls  (atom [])
            params (with-meta {::rpc/profile-id profile-id
                               ::rpc/prepared     true
                               ::rpc/sso-refs     [{:type :team
                                                    :id (uuid/random)
                                                    :team-id (uuid/random)}]}
                     {::http/request {}})]
        (with-redefs [nitrate/call (fn [_cfg method call-params]
                                     (swap! calls conj [method call-params])
                                     nil)]
          (let [cause (try (gate th/*system* params)
                           nil
                           (catch Throwable cause cause))]
            (t/is (= :internal (:type (ex-data cause))))
            (t/is (= :missing-prepared-request (:code (ex-data cause))))
            (t/is (empty? @calls))))))

    (t/testing "invalid prepared references fail closed"
      (let [params (with-meta {::rpc/profile-id profile-id}
                     {::http/request {}
                      ::rpc/prepared true
                      ::rpc/sso-refs [{:type :team}]})]
        (let [cause (try (gate th/*system* params)
                         nil
                         (catch Throwable cause cause))]
          (t/is (= :internal (:type (ex-data cause))))
          (t/is (= :invalid-prepared-refs (:code (ex-data cause)))))))))

(t/deftest invalid-prepare-results-fail-closed
  (let [profile-id (uuid/random)
        handler    (fn [_cfg _params] ::handler-called)
        mdata      {::sv/name   "bad-prepare"
                    ::sm/params [:map [:team-id ::sm/uuid]]
                    ::rpc/prepare (fn [_cfg _params] nil)}
        wrapped    (binding [cf/flags (conj cf/flags :admin-console)]
                     (wrap-prepare handler mdata))]
    (let [cause (try (wrapped th/*system* (with-request {} profile-id))
                     nil
                     (catch Throwable cause cause))]
      (t/is (= :internal (:type (ex-data cause))))
      (t/is (= :invalid-prepare-result (:code (ex-data cause)))))))

(t/deftest preparation-and-gate-share-the-nitrate-budget
  (let [team-id        (uuid/random)
        profile-id     (uuid/random)
        prepare-time   (atom nil)
        policy-time    (atom nil)
        handler-cfg    (atom nil)
        context        (atom nil)
        mdata          {::sv/name   "custom-budget"
                        ::sm/params [:map [:team-id ::sm/uuid]]
                        ::rpc/prepare (fn [cfg params]
                                        (reset! prepare-time (::nitrate/deadline cfg))
                                        {:params   (assoc params :team-id team-id)
                                         :context  {:prepared :budget}
                                         :sso-refs [{:type :team
                                                     :id team-id
                                                     :team-id team-id}]})}
        handler        (fn [cfg params]
                         (reset! handler-cfg (::nitrate/deadline cfg))
                         (reset! context (prepare/get-context params))
                         ::handler-called)
        wrapped        (binding [cf/flags (conj cf/flags :admin-console)]
                         (wrap-sso-pipeline handler mdata))]
    (with-redefs [nitrate/get-sso-policy (fn [cfg _organization-id _team-id _profile-id]
                                           (reset! policy-time (::nitrate/deadline cfg))
                                           {:active false})]
      (t/is (= ::handler-called
               (wrapped th/*system* (with-request {} profile-id))))
      (t/is (integer? @prepare-time))
      (t/is (= @prepare-time @policy-time))
      (t/is (nil? @handler-cfg))
      (t/is (= {:prepared :budget} @context)))))

(t/deftest custom-preparation-runs-with-admin-console-off
  (let [team-id    (uuid/random)
        profile-id (uuid/random)
        called     (atom false)
        captured   (atom nil)
        handler    (fn [_cfg params]
                     (reset! captured params)
                     ::ok)
        mdata      {::sv/name   "custom-off"
                    ::sm/params [:map [:team-id ::sm/uuid]]
                    ::rpc/prepare (fn [_cfg params]
                                    (reset! called true)
                                    {:params   (assoc params :team-id team-id)
                                     :context  {:prepared :off}
                                     :sso-refs [{:type :team :id team-id :team-id team-id}]})}
        wrapped    (binding [cf/flags (disj cf/flags :admin-console)]
                     (wrap-prepare handler mdata))]
    (t/is (= ::ok (wrapped th/*system* (with-request {} profile-id))))
    (t/is (true? @called))
    (let [params @captured]
      (t/is (= team-id (:team-id params)))
      (t/is (= {:prepared :off} (prepare/get-context params)))
      (t/is (true? (::rpc/prepared (meta params))))
      (t/is (= [{:type :team :id team-id :team-id team-id}]
               (::rpc/sso-refs (meta params)))))))

(t/deftest default-preparation-skips-disabled-auth-and-sso-opt-outs
  (let [profile-id (uuid/random)
        handler    (fn [_cfg _params] ::handler-called)]
    (t/testing "admin-console off skips default preparation"
      (let [captured (atom nil)
            wrapped  (binding [cf/flags (disj cf/flags :admin-console)]
                       (wrap-prepare (fn [_cfg params]
                                       (reset! captured params)
                                       ::handler-called)
                                     {::sv/name   "default-off"
                                      ::sm/params [:map [:team-id ::sm/uuid]]}))]
        (t/is (= ::handler-called
                 (wrapped th/*system* (with-request {:team-id (uuid/random)} profile-id))))
        (t/is (nil? (::rpc/prepared (meta @captured))))))

    (t/testing "auth opt-out skips default preparation"
      (let [captured (atom nil)
            wrapped  (binding [cf/flags (conj cf/flags :admin-console)]
                       (wrap-prepare (fn [_cfg params]
                                       (reset! captured params)
                                       ::handler-called)
                                     {::sv/name   "no-auth"
                                      ::rpc/auth  false
                                      ::sm/params [:map [:team-id ::sm/uuid]]}))]
        (t/is (= ::handler-called
                 (wrapped th/*system* (with-request {:team-id (uuid/random)} profile-id))))
        (t/is (nil? (::rpc/prepared (meta @captured))))))

    (t/testing "SSO opt-out skips default preparation"
      (let [captured (atom nil)
            wrapped  (binding [cf/flags (conj cf/flags :admin-console)]
                       (wrap-prepare (fn [_cfg params]
                                       (reset! captured params)
                                       ::handler-called)
                                     {::sv/name     "no-sso"
                                      ::nitrate/sso false
                                      ::sm/params   [:map [:team-id ::sm/uuid]]}))]
        (t/is (= ::handler-called
                 (wrapped th/*system* (with-request {:team-id (uuid/random)} profile-id))))
        (t/is (nil? (::rpc/prepared (meta @captured))))))

    (t/testing "a basic handler is still callable"
      (t/is (= ::handler-called (handler th/*system* {}))))))

(def ^:private forbidden-sso-hooks
  "Metadata keys removed when the SSO gate moved to prepared references."
  [:app.nitrate/sso-refs :app.nitrate/sso-params])

(t/deftest registered-methods-prepare-without-legacy-hooks
  (binding [cf/flags (conj cf/flags :admin-console)]
    (doseq [registry [:app.rpc/methods :app.rpc/management-methods]
            :let [methods (get th/*system* registry)]]
      (t/is (map? methods) (str registry))
      (doseq [[type [mdata _]] methods]
        (doseq [hook-key forbidden-sso-hooks]
          (t/is (not (contains? mdata hook-key))
                (str registry " " type " declares " hook-key)))
        (when (and (::rpc/auth mdata true)
                   (::nitrate/sso mdata true))
          ;; A method without custom preparation uses the default
          ;; preparation, so its schema must be readable and the wrapper
          ;; must build.
          (when-let [schema (::sm/params mdata)]
            (t/is (set? (prepare/get-schema-keys schema))
                  (str registry " " type)))
          (t/is (fn? (wrap-sso-pipeline (fn [_cfg _params] ::handler-called) mdata))
                (str registry " " type)))))))
