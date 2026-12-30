;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.

(ns frontend-tests.data.team-test
  (:require
   [app.common.uuid :as uuid]
   [app.main.data.modal :as modal]
   [app.main.data.notifications :as ntf]
   [app.main.data.team :as dtm]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.main.ui.dashboard.change-owner :as change-owner]
   [app.main.ui.dashboard.team :as dtui]
   [app.util.clipboard :as clipboard]
   [app.util.i18n :refer [tr]]
   [app.util.session-state :as ss]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(defn- fetch-invitations-events
  "Runs the watch of `fetch-invitations` with `rp/cmd!` answering with
  `response` and resolves to the team id and the events it emits."
  [response]
  (let [team-id (uuid/next)
        state   {:current-team-id team-id}
        emitted (atom [])]
    (-> (mock/with-mocks*
          {rp/cmd! (mock/stub (fn [_cmd _params] response))}
          (await (async/observe (ptk/watch (dtm/fetch-invitations) state nil)
                                :on-next #(swap! emitted conj %))))
        (.then (fn [_] {:team-id team-id :events @emitted})))))

(t/deftest ^:async check-and-create-team-redirects-to-sso-and-remembers-the-action
  (let [team-id         "00000000-0000-4000-8000-000000000001"
        organization-id "00000000-0000-4000-8000-000000000002"
        profile-id      "00000000-0000-4000-8000-000000000003"
        route-token     "?screen=dashboard-recent&team-id=current-team"
        callback-query  "screen=dashboard-recent&team-id=current-team&pending-action-id=pending-id"
        team            {:id team-id
                         :organization {:id organization-id
                                        :name "Product"
                                        :owner-id profile-id}}
        requests        (atom [])
        saved-actions   (atom [])
        emitted         (atom [])]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command params]
                   (swap! requests conj [command params])
                   (case command
                     :get-teams (rx/of [team])
                     :check-nitrate-sso
                     (rx/of {:authorized false
                             :redirect-uri "https://sso.example.test/login"}))))
        rt/get-current-token (mock/stub (constantly route-token))
        uuid/next (mock/stub (constantly "pending-id"))
        ss/save-pending-action! (mock/stub (fn [& args]
                                             (swap! saved-actions conj args)))
        rt/nav-raw (fn [& args] {:nav-raw args})
        modal/show (mock/stub (fn [& args] {:modal-show args}))}
       (await (async/observe
               (ptk/watch (dtm/check-and-create-team team-id)
                          {:profile {:id profile-id}}
                          nil)
               :on-next #(swap! emitted conj %)))))

    (t/is (= [[:get-teams nil]
              [:check-nitrate-sso {:team-id team-id :query-string callback-query}]]
             @requests))
    (t/is (= [["pending-id" {:type :create-team-in-organization
                             :team-id team-id}]]
             @saved-actions))
    (t/is (= {:nav-raw [:uri "https://sso.example.test/login"]}
             (last @emitted)))
    (t/is (not-any? #(contains? % :modal-show) @emitted))))

(t/deftest ^:async check-and-create-team-shows-form-after-sso-is-authorized
  (let [team-id         "00000000-0000-4000-8000-000000000001"
        organization-id "00000000-0000-4000-8000-000000000002"
        profile-id      "00000000-0000-4000-8000-000000000003"
        route-token     "?screen=dashboard-recent&team-id=current-team"
        callback-query  "screen=dashboard-recent&team-id=current-team&pending-action-id=pending-id"
        team            {:id team-id
                         :organization {:id organization-id
                                        :name "Product"
                                        :owner-id profile-id}}
        requests        (atom [])
        emitted         (atom [])]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command params]
                   (swap! requests conj [command params])
                   (case command
                     :get-teams (rx/of [team])
                     :check-nitrate-sso (rx/of {:authorized true}))))
        rt/get-current-token (mock/stub (constantly route-token))
        uuid/next (mock/stub (constantly "pending-id"))
        modal/show (mock/stub (fn [& args] {:modal-show args}))}
       (await (async/observe
               (ptk/watch (dtm/check-and-create-team team-id)
                          {:profile {:id profile-id}}
                          nil)
               :on-next #(swap! emitted conj %)))))

    (t/is (= [:check-nitrate-sso {:team-id team-id :query-string callback-query}]
             (last @requests)))
    (t/is (= {:modal-show [:team-form {:organization-id organization-id
                                       :organization-name "Product"}]}
             (last @emitted)))
    (t/is (= 2 (count @emitted)))))

(t/deftest ^:async fetch-invitations-clears-the-list-on-permission-error
  ;; The pending invitations are an admin only list: a member that cannot
  ;; invite gets an insufficient permissions error. That must not become an
  ;; error toast, and the cached list must be dropped so the stale emails do
  ;; not stay around.
  (let [{:keys [team-id events]}
        (await (fetch-invitations-events
                (rx/throw (ex-info "insufficient permissions"
                                   {:type :validation
                                    :code :insufficient-permissions}))))
        event  (first events)
        state  (ptk/update event {:teams {team-id {:id team-id
                                                   :invitations [{:email "stale@example.com"
                                                                  :role :editor}]}}})]
    (t/is (= 1 (count events)))
    (t/is (= ::dtm/invitations-fetched (ptk/type event)))
    (t/is (= [] (get-in state [:teams team-id :invitations])))))

(t/deftest ^:async fetch-invitations-propagates-other-errors
  ;; Only the permission failure is swallowed: any other error is a real
  ;; problem and must reach the error reporting.
  (let [outcome (await (mock/with-mocks*
                         {rp/cmd! (mock/stub (fn [_cmd _params]
                                               (rx/throw (ex-info "boom" {:type :server}))))}
                         (try
                           (await (async/observe (ptk/watch (dtm/fetch-invitations)
                                                            {:current-team-id (uuid/next)}
                                                            nil)))
                           :resolved
                           (catch js/Error _ :rejected))))]
    (t/is (= :rejected outcome))))

(t/deftest ^:async fetch-invitations-emits-the-update-event
  (let [{:keys [events]} (await (fetch-invitations-events
                                 (rx/of [{:email "invited@example.com" :role :editor}])))]
    (t/is (= 1 (count events)))
    (t/is (= ::dtm/invitations-fetched (ptk/type (first events))))))

(t/deftest invitations-section-shows-the-list-only-to-the-team-admins
  ;; The list is admin only, and the backend normalizes `:is-admin` to
  ;; include the team owner. The organization invite policy does not gate it.
  (t/is (= :list (dtui/invitations-section-content {:is-owner false :is-admin true})))
  (t/is (= :list (dtui/invitations-section-content {:is-owner true :is-admin true})))
  (t/is (= :no-permission (dtui/invitations-section-content {:is-owner false :is-admin false}))))

(t/deftest only-members-who-can-edit-manage-webhooks
  (t/are [permissions can-manage]
         (= can-manage (dtm/can-manage-webhooks? permissions))
    {:is-admin true :can-edit true}                   true
    {:is-owner false :is-admin false :can-edit true}  true
    {:is-owner false :is-admin false :can-edit false} false
    {:is-owner true :is-admin false :can-edit false}  false
    {:is-owner false :is-admin true :can-edit false}  false
    {}                                                false
    nil                                               false))

(t/deftest webhooks-section-shows-the-list-only-to-members-who-can-edit
  (t/is (= :list (dtui/webhooks-section-content {:can-edit true})))
  (t/is (= :no-permission (dtui/webhooks-section-content {:can-edit false})))
  (t/is (= :no-permission (dtui/webhooks-section-content nil))))

(t/deftest owner-invitation-link-is-copyable-only-by-the-team-owner
  ;; An admin cannot create nor promote an owner invitation, so the backend
  ;; does not mint its token for them: the action is not offered either.
  (t/is (true? (dtui/invitation-link-copyable? true true :owner)))
  (t/is (false? (dtui/invitation-link-copyable? true false :owner)))
  (t/is (true? (dtui/invitation-link-copyable? true false :editor)))
  (t/is (true? (dtui/invitation-link-copyable? true false :viewer))))

(t/deftest invitation-link-is-not-copyable-without-the-invite-policy
  ;; The link invites as much as sending the invitation does, so a profile
  ;; that the organization invite policy leaves out cannot copy it, not even
  ;; the team owner.
  (t/is (false? (dtui/invitation-link-copyable? false true :owner)))
  (t/is (false? (dtui/invitation-link-copyable? false true :editor)))
  (t/is (false? (dtui/invitation-link-copyable? false false :editor)))
  (t/is (false? (dtui/invitation-link-copyable? false false :viewer))))

(defn- copy-invitation-link-outcome
  "Runs the watch of `copy-invitation-link` with the token RPC answering
  `response` and the clipboard write returning `write`. Resolves to the
  events it emits, the clipboard writes and the callback calls.
  `on-success` runs after the call is counted."
  [response write & {:keys [on-success] :or {on-success (constantly nil)}}]
  (let [emitted   (atom [])
        writes    (atom [])
        successes (atom 0)
        errors    (atom [])
        params    (with-meta {:email "invited@example.com" :team-id (uuid/next)}
                    {:on-success (fn [& _] (swap! successes inc) (on-success))
                     :on-error   (fn [cause] (swap! errors conj cause) (rx/empty))})]
    (-> (mock/with-mocks*
          {rp/cmd! (mock/stub (fn [_cmd _params] response))
           rt/resolve-uri (mock/stub (constantly "https://penpot.test/verify"))
           clipboard/to-clipboard (mock/stub (fn [uri]
                                               (swap! writes conj uri)
                                               (write)))}
          (await (async/observe (ptk/watch (dtm/copy-invitation-link params) {} nil)
                                :on-next #(swap! emitted conj %))))
        (.then (fn [_] {:events @emitted
                        :writes @writes
                        :successes @successes
                        :errors @errors})))))

(t/deftest ^:async a-rejected-invitation-link-copy-shows-an-error-and-no-success
  (let [{:keys [events writes successes errors]}
        (await (copy-invitation-link-outcome
                (rx/of {:token "token"})
                #(js/Promise.reject (js/Error. "Clipboard API is unavailable. (stub)"))))]
    (t/is (= ["https://penpot.test/verify"] writes))
    (t/is (= 0 successes) "the modal stays open")
    (t/is (empty? errors))
    (t/is (= 1 (count events)))
    (t/is (= ::ntf/show (ptk/type (first events))))
    (t/is (= :error (get-in (ptk/update (first events) {}) [:notification :level])))))

(t/deftest ^:async a-copied-invitation-link-calls-on-success-once
  (let [{:keys [events successes errors]}
        (await (copy-invitation-link-outcome
                (rx/of {:token "token"})
                #(js/Promise.resolve nil)))]
    (t/is (= 1 successes))
    (t/is (empty? errors))
    (t/is (empty? events))))

(t/deftest ^:async an-on-success-error-reaches-on-error-and-not-the-clipboard-toast
  (let [failure (ex-info "on-success failed" {})
        {:keys [events successes errors]}
        (await (copy-invitation-link-outcome
                (rx/of {:token "token"})
                #(js/Promise.resolve nil)
                :on-success #(throw failure)))]
    (t/is (= 1 successes))
    (t/is (= [failure] errors))
    (t/is (empty? events))))

(t/deftest ^:async a-failed-invitation-token-request-reaches-on-error
  (let [failure (ex-info "boom" {:type :server})
        {:keys [events writes successes errors]}
        (await (copy-invitation-link-outcome
                (rx/throw failure)
                #(js/Promise.resolve nil)))]
    (t/is (= [failure] errors))
    (t/is (empty? writes))
    (t/is (= 0 successes))
    (t/is (empty? events))))

(defn- update-member-role-events
  "Runs the watch of `update-member-role` with the role change answering
  `response` and resolves to the types of the events it emits."
  [response]
  (let [emitted (atom [])]
    (-> (mock/with-mocks*
          {rp/cmd! (mock/stub (fn [_cmd _params] response))}
          (await (async/observe (ptk/watch (dtm/update-member-role {:member-id (uuid/next)
                                                                    :role :editor})
                                           {:current-team-id (uuid/next)}
                                           nil)
                                :on-next #(swap! emitted conj (ptk/type %)))))
        (.then (fn [_] @emitted)))))

(t/deftest ^:async a-rejected-role-change-of-an-organization-viewer-refreshes-the-lists
  ;; The list on screen was out of date: the person became a Viewer of the
  ;; organization. The user is told why and the lists are read again.
  (t/is (= [::ntf/show ::dtm/fetch-members ::dtm/fetch-invitations]
           (await (update-member-role-events
                   (rx/throw (ex-info "viewer"
                                      {:type :validation
                                       :code :member-is-organization-viewer})))))))

(t/deftest ^:async other-role-change-errors-propagate
  ;; Only the Viewer rejection is handled here: any other error must reach
  ;; the error reporting.
  (let [outcome (await (mock/with-mocks*
                         {rp/cmd! (mock/stub (fn [_cmd _params]
                                               (rx/throw (ex-info "boom" {:type :server}))))}
                         (try
                           (await (async/observe (ptk/watch (dtm/update-member-role {:member-id (uuid/next)
                                                                                     :role :editor})
                                                            {:current-team-id (uuid/next)}
                                                            nil)))
                           :resolved
                           (catch js/Error _ :rejected))))]
    (t/is (= :rejected outcome))))

(t/deftest organization-viewers-cannot-take-over-the-team
  (let [profile {:id (uuid/next) :email "ana@example.com"}
        editor  {:id (uuid/next) :email "dana@example.com"}
        viewer  {:id (uuid/next) :email "bea@example.com" :is-organization-viewer true}]
    (t/is (= [editor]
             (change-owner/get-new-owner-candidates [profile editor viewer] profile nil)))
    (t/is (= [] (change-owner/get-new-owner-candidates [profile viewer] profile nil)))))

(t/deftest the-organization-owner-takes-over-a-team-of-viewers
  (let [owner-id (uuid/next)
        profile  {:id (uuid/next) :email "ana@example.com"}
        editor   {:id (uuid/next) :email "dana@example.com"}
        viewer   {:id (uuid/next) :email "bea@example.com" :is-organization-viewer true}]
    (t/is (= [owner-id]
             (map :id (change-owner/get-new-owner-candidates [profile viewer] profile owner-id))))
    (t/is (= [editor]
             (change-owner/get-new-owner-candidates [profile editor viewer] profile owner-id)))
    (t/is (= []
             (change-owner/get-new-owner-candidates [profile viewer] (assoc profile :id owner-id) owner-id))
          "the organization owner who leaves cannot take the team over")
    (t/is (= [] (change-owner/get-new-owner-candidates [profile] profile owner-id))
          "nobody takes over a team without other members")))

(t/deftest an-admin-is-offered-first-to-take-over-the-team
  (let [editor {:id (uuid/next) :email "dana@example.com"}
        admin  {:id (uuid/next) :email "carla@example.com" :is-admin true}]
    (t/is (= admin (change-owner/get-default-new-owner [editor admin])))
    (t/is (= editor (change-owner/get-default-new-owner [editor])))
    (t/is (nil? (change-owner/get-default-new-owner [])))))

;; --- Viewers in an organization

(defn- ^:async observe-check-and-create-team
  "Runs `check-and-create-team` targeting `team` and resolves to the
  requests sent and the events emitted."
  [team profile-id]
  (let [requests (atom [])
        emitted  (atom [])]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command params]
                   (swap! requests conj [command params])
                   (case command
                     :get-teams (rx/of [team])
                     :check-nitrate-sso (rx/of {:authorized true}))))
        modal/show (mock/stub (fn [& args] {:modal-show args}))}
       (await (async/observe
               (ptk/watch (dtm/check-and-create-team (:id team))
                          {:profile {:id profile-id}}
                          nil)
               :on-next #(swap! emitted conj %)))))
    {:requests @requests :events @emitted}))

(t/deftest ^:async check-and-create-team-tells-a-viewer-the-target-organization
  (let [team-id    "00000000-0000-4000-8000-000000000001"
        profile-id "00000000-0000-4000-8000-000000000003"
        team       {:id team-id
                    :organization {:id "00000000-0000-4000-8000-000000000002"
                                   :name "Moringa"
                                   :owner-id "00000000-0000-4000-8000-000000000004"
                                   :org-role "viewer"
                                   :restrictions-met {:create-teams false}}}
        {:keys [requests events]} (await (observe-check-and-create-team team profile-id))
        [modal-props]             (-> events last :modal-show)]
    (t/is (= [[:get-teams nil]] requests))
    (t/is (= :alert (:type modal-props)))
    (t/is (= (tr "labels.create-team") (:title modal-props)))
    (t/is (= (tr "dashboard.create-team.organization-viewer" "Moringa")
             (:message modal-props)))))

(t/deftest ^:async check-and-create-team-names-the-target-organization-when-not-allowed
  (let [team-id    "00000000-0000-4000-8000-000000000001"
        profile-id "00000000-0000-4000-8000-000000000003"
        team       {:id team-id
                    :organization {:id "00000000-0000-4000-8000-000000000002"
                                   :name "Moringa"
                                   :owner-id "00000000-0000-4000-8000-000000000004"
                                   :org-role "editor"
                                   :permissions {:create-teams "onlyMe"}}}
        {:keys [events]} (await (observe-check-and-create-team team profile-id))]
    (t/is (= {:modal-show [:no-permission-modal {:type :create-team
                                                 :organization-name "Moringa"}]}
             (last events)))))

(t/deftest a-read-only-owner-deletes-without-editing
  (t/are [permissions can-delete]
         (= can-delete (dtm/can-delete-content? permissions))
    {:is-owner true  :is-admin true  :can-edit true}  true
    {:is-owner false :is-admin true  :can-edit true}  true
    {:is-owner false :is-admin false :can-edit true}  true
    {:is-owner false :is-admin false :can-edit false} false
    {:is-owner true  :is-admin false :can-edit false} true))

(t/deftest viewer-organization-is-found-only-in-a-read-only-personal-projects
  (let [organization {:id "org-1" :name "Moringa"}
        read-only    {:is-owner true :is-admin false :can-edit false}
        owner        {:is-owner true :is-admin true :can-edit true}]
    (t/is (= organization (dtm/get-viewer-organization {:is-default true
                                                        :organization organization
                                                        :permissions read-only})))
    (t/is (nil? (dtm/get-viewer-organization {:is-default true
                                              :organization organization
                                              :permissions owner})))
    (t/is (nil? (dtm/get-viewer-organization {:is-default false
                                              :organization organization
                                              :permissions read-only})))
    (t/is (nil? (dtm/get-viewer-organization {:is-default true
                                              :permissions read-only})))))

(defn- ^:async fetch-members-outcome
  "Runs the watch of `fetch-members` with `rp/cmd!` failing with an error of
  `type`: `:resolved` or `:rejected`."
  [type]
  (await (mock/with-mocks*
           {rp/cmd! (mock/stub (fn [_cmd _params]
                                 (rx/throw (ex-info "http error" {:type type}))))}
           (try
             (await (async/observe (ptk/watch (dtm/fetch-members)
                                              {:current-team-id (uuid/next)}
                                              nil)))
             :resolved
             (catch js/Error _ :rejected)))))

;; Scenario: the members are fetched again while the backend restarts.
;; Proves: the workspace keeps the members it had instead of showing an error
;; page; other errors still reach the error reporting.
(t/deftest ^:async fetch-members-skips-an-unreachable-backend
  (t/is (= :resolved (await (fetch-members-outcome :bad-gateway))))
  (t/is (= :resolved (await (fetch-members-outcome :offline))))
  (t/is (= :rejected (await (fetch-members-outcome :server)))))
