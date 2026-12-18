;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-font-variants-test
  (:require
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.nitrate :as nitrate]
   [app.rpc :as rpc]
   [app.rpc.permissions :as perms]
   [app.rpc.prepare :as prepare]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- precedence-case
  [selected]
  (let [owner (th/create-profile* 7101 {:is-active true})
        project-owner (th/create-profile* 7102 {:is-active true})
        file-owner (th/create-profile* 7103 {:is-active true})
        team-id (:default-team-id owner)
        project-team (:default-team-id project-owner)
        file-team (:default-team-id file-owner)
        project-id (:default-project-id project-owner)
        file (th/create-file* 7103 {:profile-id (:id file-owner)
                                    :project-id (:default-project-id file-owner)})
        policies (atom [])
        params (cond-> {::th/type :get-font-variants ::rpc/profile-id (:id owner)}
                 (contains? selected :team) (assoc :team-id team-id)
                 (contains? selected :project) (assoc :project-id project-id)
                 (contains? selected :file) (assoc :file-id (:id file)))
        expected (cond (selected :team) team-id
                       (selected :project) project-team
                       :else file-team)]
    (th/create-team-role* {:team-id project-team :profile-id (:id owner) :role :viewer})
    (th/create-team-role* {:team-id file-team :profile-id (:id owner) :role :viewer})
    (doseq [id [team-id project-team file-team]]
      (th/db-insert! :team-font-variant {:id (uuid/random) :team-id id
                                         :font-id (uuid/random) :font-family "Sample"
                                         :font-weight 400 :font-style "normal"}))
    (binding [cf/flags (conj cf/flags :admin-console)]
      (let [methods (#'rpc/resolve-methods th/*system*)]
        (binding [th/*system* (assoc th/*system* :app.rpc/methods methods)]
          (with-redefs [nitrate/get-sso-policy (fn [_ _ id _] (swap! policies conj id) nil)]
            (let [out (th/command! params)]
              (t/is (th/success? out))
              (t/is (= [expected] @policies))
              (t/is (= #{expected} (set (map :team-id (:result out))))))))))))

(t/deftest team-only (precedence-case #{:team}))
(t/deftest project-only (precedence-case #{:project}))
(t/deftest file-only (precedence-case #{:file}))
(t/deftest team-before-project (precedence-case #{:team :project}))
(t/deftest team-before-file (precedence-case #{:team :file}))
(t/deftest project-before-file (precedence-case #{:project :file}))
(t/deftest team-before-project-and-file (precedence-case #{:team :project :file}))

(defn- moved-file-fonts
  [share?]
  (let [owner (th/create-profile* 7201 {:is-active true})
        other (th/create-profile* 7202 {:is-active true})
        outsider (th/create-profile* 7203 {:is-active true})
        project-id (:default-project-id owner)
        file (th/create-file* 7201 {:profile-id (:id owner) :project-id project-id})
        link (when share?
               (:result (th/command! {::th/type :create-share-link
                                      ::rpc/profile-id (:id owner)
                                      :file-id (:id file)
                                      :pages #{(first (get-in file [:data :pages]))}
                                      :who-comment "all" :who-inspect "all"})))
        original perms/authorize]
    (with-redefs [perms/authorize
                  (fn [& args]
                    (let [result (apply original args)]
                      (th/db-update! :project {:team-id (:default-team-id other)} {:id project-id})
                      result))]
      (th/command! (cond-> {::th/type :get-font-variants
                            ::rpc/profile-id (if share? (:id outsider) (:id owner))
                            :file-id (:id file)}
                     share? (assoc :share-id (:id link)))))))

(t/deftest member-file-fonts-reject-moved-project
  (let [out (moved-file-fonts false)]
    (t/is (= :not-found (:type (ex-data (:error out)))))
    (t/is (nil? (:result out)))))

(t/deftest share-file-fonts-reject-moved-project
  (let [out (moved-file-fonts true)]
    (t/is (= :not-found (:type (ex-data (:error out)))))
    (t/is (nil? (:result out)))))

(t/deftest project-fonts-reject-project-moved-after-preparation
  (let [owner (th/create-profile* 7301 {:is-active true})
        other (th/create-profile* 7302 {:is-active true})
        project-id (:default-project-id owner)
        original perms/get-project-read-permissions
        moved (atom false)]
    (with-redefs [perms/get-project-read-permissions
                  (fn [& args]
                    (let [result (apply original args)]
                      (when (compare-and-set! moved false true)
                        (th/db-update! :project {:team-id (:default-team-id other)} {:id project-id}))
                      result))]
      (let [out (th/command! {::th/type :get-font-variants
                              ::rpc/profile-id (:id owner)
                              :project-id project-id})]
        (t/is @moved)
        (t/is (= :not-found (:type (ex-data (:error out)))))
        (t/is (nil? (:result out)))))))

(defn- accepted-font-request-after-membership-removal
  [resource admin-console?]
  (let [owner (th/create-profile* 7401 {:is-active true})
        team-id (:default-team-id owner)
        project-id (:default-project-id owner)
        original perms/authorize
        removed (atom false)
        flags (cond-> (disj cf/flags :admin-console) admin-console? (conj :admin-console))]
    (th/db-insert! :team-font-variant {:id (uuid/random) :team-id team-id
                                       :font-id (uuid/random) :font-family "Sample"
                                       :font-weight 400 :font-style "normal"})
    (binding [cf/flags flags]
      (let [methods (#'rpc/resolve-methods th/*system*)]
        (binding [th/*system* (assoc th/*system* :app.rpc/methods methods)]
          (with-redefs [perms/authorize
                        (fn [& args]
                          (let [result (apply original args)]
                            (when (compare-and-set! removed false true)
                              (th/db-delete! :team-profile-rel {:team-id team-id
                                                                :profile-id (:id owner)}))
                            result))
                        nitrate/get-sso-policy (fn [& _] nil)]
            (let [out (th/command! (merge {::th/type :get-font-variants
                                           ::rpc/profile-id (:id owner)}
                                          (case resource
                                            :team {:team-id team-id}
                                            :project {:project-id project-id})))]
              (t/is @removed)
              (t/is (th/success? out))
              (t/is (= #{team-id} (set (map :team-id (:result out))))))))))))

(t/deftest team-fonts-keep-accepted-permission-with-sso
  (accepted-font-request-after-membership-removal :team true))

(t/deftest team-fonts-keep-accepted-permission-without-sso
  (accepted-font-request-after-membership-removal :team false))

(t/deftest project-fonts-keep-accepted-permission-with-sso
  (accepted-font-request-after-membership-removal :project true))

(t/deftest project-fonts-keep-accepted-permission-without-sso
  (accepted-font-request-after-membership-removal :project false))

(defn- newly-reachable-fonts-recheck-sso
  [resource]
  (let [owner (th/create-profile* 7501 {:is-active true})
        outsider (th/create-profile* 7502 {:is-active true})
        team-id (:default-team-id owner)
        project-id (:default-project-id owner)
        original @#'prepare/merge-prepared-refs
        granted (atom false)]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (let [methods (#'rpc/resolve-methods th/*system*)]
        (binding [th/*system* (assoc th/*system* :app.rpc/methods methods)]
          (with-redefs-fn
            {#'prepare/merge-prepared-refs
             (fn [cfg & args]
               (let [result (apply original cfg args)]
                 (t/is (empty? (:sso-refs result)))
                 (t/is (= [[resource (if (= resource :team) team-id project-id)]]
                          (mapv :ref (last args))))
                 (t/is (empty? ((:recheck result) cfg)))
                 (binding [cf/flags (disj cf/flags :admin-console)]
                   (th/create-team-role* {:team-id team-id :profile-id (:id outsider) :role :viewer}))
                 (reset! granted true)
                 result))
             #'nitrate/get-sso-policy
             (fn [& _] {:organization-id (uuid/random)
                        :active true :has-issuer true :exempt false})}
            (fn []
              (let [out (th/command! (merge {::th/type :get-font-variants
                                             ::rpc/profile-id (:id outsider)}
                                            (case resource
                                              :team {:team-id team-id}
                                              :project {:project-id project-id})))]
                (t/is @granted (pr-str out))
                (t/is (= :nitrate-sso-required (:code (ex-data (:error out)))))
                (t/is (nil? (:result out)))))))))))

(t/deftest newly-reachable-team-fonts-recheck-sso
  (newly-reachable-fonts-recheck-sso :team))

(t/deftest newly-reachable-project-fonts-recheck-sso
  (newly-reachable-fonts-recheck-sso :project))

(defn- gained-font-permission-survives-sso
  [resource move-project?]
  (let [owner (th/create-profile* 7701 {:is-active true})
        outsider (th/create-profile* 7702 {:is-active true})
        team-id (:default-team-id owner)
        project-id (:default-project-id owner)
        original @#'prepare/merge-prepared-refs
        policy-calls (atom [])]
    (th/db-insert! :team-font-variant {:id (uuid/random) :team-id team-id
                                       :font-id (uuid/random) :font-family "Sample"
                                       :font-weight 400 :font-style "normal"})
    (binding [cf/flags (conj cf/flags :admin-console)]
      (let [methods (#'rpc/resolve-methods th/*system*)]
        (binding [th/*system* (assoc th/*system* :app.rpc/methods methods)]
          (with-redefs-fn
            {#'prepare/merge-prepared-refs
             (fn [cfg & args]
               (let [result (apply original cfg args)]
                 (t/is (empty? (:sso-refs result)))
                 (binding [cf/flags (disj cf/flags :admin-console)]
                   (th/create-team-role* {:team-id team-id :profile-id (:id outsider) :role :viewer}))
                 result))
             #'nitrate/get-sso-policy
             (fn [_cfg _org checked-team _profile]
               (swap! policy-calls conj checked-team)
               (t/is (some? (perms/get-team-permissions th/*system* (:id outsider) team-id)))
               (th/db-delete! :team-profile-rel {:team-id team-id :profile-id (:id outsider)})
               (t/is (nil? (perms/get-team-permissions th/*system* (:id outsider) team-id)))
               (when move-project?
                 (th/db-update! :project {:team-id (:default-team-id outsider)} {:id project-id}))
               nil)}
            (fn []
              (let [out (th/command! (merge {::th/type :get-font-variants
                                             ::rpc/profile-id (:id outsider)}
                                            (case resource
                                              :team {:team-id team-id}
                                              :project {:project-id project-id})))]
                (t/is (= [team-id] @policy-calls))
                (if move-project?
                  (do
                    (t/is (= :not-found (:type (ex-data (:error out)))))
                    (t/is (nil? (:result out))))
                  (do
                    (t/is (th/success? out))
                    (t/is (= #{team-id} (set (map :team-id (:result out)))))))))))))))

(t/deftest newly-reachable-team-fonts-keep-permission-during-sso
  (gained-font-permission-survives-sso :team false))

(t/deftest newly-reachable-project-fonts-keep-permission-during-sso
  (gained-font-permission-survives-sso :project false))

(t/deftest newly-reachable-project-fonts-reject-ownership-change-during-sso
  (gained-font-permission-survives-sso :project true))

(t/deftest project-fonts-do-not-promote-team-only-snapshot-to-project-authorization
  (let [owner (th/create-profile* 7801 {:is-active true})
        outsider (th/create-profile* 7802 {:is-active true})
        team-id (:default-team-id owner)
        project-id (:default-project-id owner)
        policies (atom [])]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (let [methods (#'rpc/resolve-methods th/*system*)]
        (binding [th/*system* (assoc th/*system* :app.rpc/methods methods)]
          (with-redefs [prepare/get-resource-read-snapshot (fn [& _] {:team-id team-id})
                        nitrate/get-sso-policy (fn [_ _ checked-team _]
                                                 (swap! policies conj checked-team)
                                                 nil)]
            (let [out (th/command! {::th/type :get-font-variants
                                    ::rpc/profile-id (:id outsider)
                                    :project-id project-id
                                    :accepted {:authorization {:team-id team-id}}})]
              (t/is (= [team-id] @policies))
              (t/is (= :not-found (:type (ex-data (:error out)))))
              (t/is (nil? (:result out))))))))))

(t/deftest concurrent-font-rechecks-keep-authorization-request-local
  (let [owner (th/create-profile* 7901 {:is-active true})
        first-profile (th/create-profile* 7902 {:is-active true})
        second-profile (th/create-profile* 7903 {:is-active true})
        team-id (:default-team-id owner)
        [mdata _] (get-in th/*system* [:app.rpc/methods :get-font-variants])
        prepare-fn (::rpc/prepare mdata)
        first-result (prepare-fn th/*system* {::rpc/profile-id (:id first-profile) :team-id team-id})
        second-result (prepare-fn th/*system* {::rpc/profile-id (:id second-profile) :team-id team-id})
        first-access (-> first-result :sso-skipped first :access)
        second-access (-> second-result :sso-skipped first :access)]
    (th/create-team-role* {:team-id team-id :profile-id (:id first-profile) :role :viewer})
    (let [first-check (future (first-access th/*system*))
          second-check (future (second-access th/*system*))]
      (t/is (= team-id (:team-id @first-check)))
      (t/is (nil? @second-check))
      (t/is (= team-id (-> first-result :context :accepted deref :team-id)))
      (t/is (nil? @(-> second-result :context :accepted))))))

(t/deftest project-font-recheck-uses-team-after-project-moves
  (let [owner (th/create-profile* 7601 {:is-active true})
        outsider (th/create-profile* 7602 {:is-active true})
        project-id (:default-project-id owner)
        new-team (:default-team-id outsider)
        organization-id (uuid/random)
        original @#'prepare/merge-prepared-refs
        policies (atom [])]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (let [methods (#'rpc/resolve-methods th/*system*)]
        (binding [th/*system* (assoc th/*system* :app.rpc/methods methods)]
          (with-redefs-fn
            {#'prepare/merge-prepared-refs
             (fn [cfg & args]
               (let [result (apply original cfg args)]
                 (t/is (empty? (:sso-refs result)))
                 (th/db-update! :project {:team-id new-team} {:id project-id})
                 result))
             #'nitrate/get-sso-policy
             (fn [_cfg _org team-id _profile]
               (swap! policies conj team-id)
               {:organization-id organization-id
                :active true :has-issuer true :exempt false})}
            (fn []
              (let [out (th/command! {::th/type :get-font-variants
                                      ::rpc/profile-id (:id outsider)
                                      :project-id project-id})
                    data (ex-data (:error out))]
                (t/is (= :nitrate-sso-required (:code data)))
                (t/is (= organization-id (:organization-id data)))
                (t/is (= new-team (:team-id data)))
                (t/is (= [new-team] @policies))))))))))
