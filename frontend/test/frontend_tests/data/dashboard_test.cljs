;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.dashboard-test
  (:require
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.common :as dcm]
   [app.main.data.dashboard :as dd]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as dps]
   [app.main.data.team :as dtm]
   [app.main.data.websocket :as dws]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.util.clipboard :as clipboard]
   [app.util.i18n :as i18n]
   [app.util.sse :as sse]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))
(defn- tr-args-for-team-org-toast
  "Runs handle-change-team-organization and returns recorded i18n/tr calls."
  [notification organization]
  (let [team-id     (uuid/next)
        current-query-string (str "screen=dashboard-recent&team-id=" team-id)
        state       {:current-team-id team-id
                     :teams {team-id {:id team-id :name "Team-Apple"}}}
        event       (dcm/handle-change-team-organization
                     {:team {:id team-id :organization organization}
                      :notification notification})
        tr-calls    (atom [])]
    (-> (mock/with-mocks*
          {cf/flags (conj cf/flags :admin-console)
           ;; plain variadic fn: mock/stub does not cover IFn variadic dispatch
           i18n/tr (fn [key & args]
                     (swap! tr-calls conj [key (vec args)])
                     (str key ":" (pr-str args)))
           rp/cmd! (mock/stub
                    (fn [cmd params]
                      (if (= [:check-nitrate-sso
                              {:team-id team-id   :query-string current-query-string}]
                             [cmd params])
                        (rx/of {:authorized true})
                        (rx/throw (ex-info "unexpected RPC" {:cmd cmd :params params})))))
           rt/get-current-query-string (mock/stub (constantly current-query-string))}
          (await (async/observe (ptk/watch event state nil)
                                :on-next (fn [ev]
                                           (t/is (contains? #{::ntf/show ::dtm/fetch-teams}
                                                            (ptk/type ev)))))))
        (.then (fn [_] @tr-calls))))) (t/deftest ^:async team-org-change-toast-names-team-when-joining-org
                                        (let [tr-calls (await (tr-args-for-team-org-toast
                                                               "dashboard.team-belong-organization"
                                                               {:id (uuid/next) :name "OrgB"}))]
                                          (t/is (= [["dashboard.team-belong-organization" ["Team-Apple" "OrgB"]]]
                                                   tr-calls))))

(t/deftest ^:async team-org-change-toast-names-team-when-leaving-org
  (let [tr-calls (await (tr-args-for-team-org-toast
                         "dashboard.team-no-longer-belong-organization"
                         {:name "OrgA"}))]
    (t/is (= [["dashboard.team-no-longer-belong-organization" ["Team-Apple" "OrgA"]]]
             tr-calls))))

(t/deftest ^:async team-org-change-keeps-restrictions-met-of-the-same-organization
  (let [team-id         (uuid/next)
        organization-id (uuid/next)
        state           {:teams {team-id {:id team-id
                                          :organization {:id organization-id
                                                         :name "Acme"
                                                         :restrictions-met {:send-invitations false}}}}}
        event           (dcm/handle-change-team-organization
                         {:team {:id team-id
                                 :organization {:id organization-id
                                                :name "Acme 2"
                                                :permissions {:send-invitations "owners"}}}
                          :notification nil})]
    (await (mock/with-mocks*
             {cf/flags (conj cf/flags :admin-console)}
             (let [organization (get-in (ptk/update event state) [:teams team-id :organization])]
               (t/is (= "Acme 2" (:name organization)))
               (t/is (= {:send-invitations false} (:restrictions-met organization))))))))

(t/deftest ^:async team-org-change-refetches-teams-for-the-current-profile
  (let [team-id (uuid/next)
        state   {:teams {team-id {:id team-id}}}
        event   (dcm/handle-change-team-organization
                 {:team {:id team-id :organization {:id (uuid/next) :name "Acme"}}
                  :notification nil})
        types   (atom [])]
    (await (mock/with-mocks*
             {cf/flags (conj cf/flags :admin-console)}
             (await (async/observe (ptk/watch event state nil)
                                   :on-next #(swap! types conj (ptk/type %))))))
    (t/is (= [::dtm/fetch-teams] @types))))

(t/deftest ^:async duplicated-project-has-a-file-count-and-is-unpinned
  (let [id       (uuid/next)
        copy-id  (uuid/next)
        team-id  (uuid/next)
        copied   {:id copy-id :team-id team-id :name "Copy"}
        state    {:projects {id {:id id :name "Source" :count 9 :is-pinned true}}}
        result   (atom state)]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [cmd _]
                             (->> (rx/of (case cmd
                                           :duplicate-project copied
                                           :get-project-files [{:id (uuid/next)} {:id (uuid/next)}]))
                                  (rx/observe-on :async))))}
       (await (async/observe (ptk/watch (dd/duplicate-project {:id id :name "Source"}) state (rx/empty))
                             :on-next #(swap! result (partial ptk/update %))))))
    (t/is (= (assoc copied :count 2 :is-pinned false) (get-in @result [:projects copy-id])))))

(t/deftest moving-current-team-into-sso-organization-redirects
  (t/async done
    (let [team-id      (uuid/next)
          organization {:id (uuid/next) :name "OrgA"}
          current-query-string (str "screen=dashboard-recent&team-id=" team-id)
          redirect-url "https://idp.example.com/authorize"
          state        {:current-team-id team-id}
          event        (dcm/handle-change-team-organization
                        {:team {:id team-id :organization organization}
                         :notification nil})]
      (mock/with-mocks
        {cf/flags (conj cf/flags :admin-console)
         rp/cmd! (mock/stub
                  (fn [cmd params]
                    (if (= [:check-nitrate-sso
                            {:team-id team-id   :query-string current-query-string}]
                           [cmd params])
                      (rx/of {:authorized false :redirect-uri redirect-url})
                      (rx/throw (ex-info "unexpected RPC" {:cmd cmd :params params})))))
         rt/get-current-query-string (mock/stub (constantly current-query-string))}
        (fn [done']
          (->> (ptk/watch event state nil)
               (rx/reduce conj [])
               (rx/subs!
                (fn [events]
                  (t/is (= [::rt/nav-raw] (mapv ptk/type events))))
                (fn [error]
                  (t/is false (str "unexpected error: " error))
                  (done'))
                (fn []
                  (done')))))
        done))))
(t/deftest organization-sso-activation-redirects-current-team
  (t/async done
    (let [team-id      (uuid/next)
          organization-id       (uuid/next)
          current-query-string (str "screen=workspace&team-id=" team-id)
          redirect-url "https://idp.example.com/authorize"
          state        {:current-team-id team-id
                        :teams {team-id {:id team-id
                                         :organization {:id organization-id}}}}
          event        (dcm/handle-organization-change-sso
                        {:organization-id organization-id})]
      (mock/with-mocks
        {cf/flags (conj cf/flags :admin-console)
         rp/cmd! (mock/stub
                  (fn [cmd params]
                    (if (= [:check-nitrate-sso
                            {:team-id team-id   :query-string current-query-string}]
                           [cmd params])
                      (rx/of {:authorized false :redirect-uri redirect-url})
                      (rx/throw (ex-info "unexpected RPC" {:cmd cmd :params params})))))
         rt/get-current-query-string (mock/stub (constantly current-query-string))}
        (fn [done']
          (->> (ptk/watch event state nil)
               (rx/reduce conj [])
               (rx/subs!
                (fn [events]
                  (t/is (= [::rt/nav-raw] (mapv ptk/type events))))
                (fn [error]
                  (t/is false (str "unexpected error: " error))
                  (done'))
                (fn []
                  (done')))))
        done))))

(defn- sent-messages
  "Runs the watch of `event` against `stream` with `dws/send` stubbed
  and resolves to the messages it sends over the websocket."
  [event state stream]
  (let [sent (atom [])]
    (-> (mock/with-mocks*
          {dws/send (mock/stub (fn [msg] (swap! sent conj msg) msg))}
          (await (async/observe (ptk/watch event state stream))))
        (.then (fn [_] @sent)))))

(t/deftest ^:async dashboard-initialize-subscribes-to-team
  (let [team-id (uuid/next)
        state   {:profile-id (uuid/next)
                 :teams {team-id {:id team-id :organization {:id (uuid/next)}}}}
        sent    (await (sent-messages (dd/initialize team-id) state (rx/empty)))]
    (t/is (= [{:type :subscribe-team :team-id team-id}] sent))))

(t/deftest ^:async dashboard-initialize-resubscribes-on-reconnect
  (let [team-id (uuid/next)
        state   {:profile-id (uuid/next)
                 :teams {team-id {:id team-id}}}
        stream  (rx/of (ptk/data-event ::dws/opened {})
                       (ptk/data-event ::dws/opened {}))
        sent    (await (sent-messages (dd/initialize team-id) state stream))]
    (t/is (= 3 (count sent)))
    (t/is (every? #(= {:type :subscribe-team :team-id team-id} %) sent))))

(t/deftest ^:async dashboard-initialize-accepts-team-organization-messages
  (let [team-id   (uuid/next)
        org-id    (uuid/next)
        state     {:profile-id (uuid/next)
                   :teams {team-id {:id team-id :organization {:id org-id}}}}
        message   (fn [topic]
                    (ptk/data-event ::dws/message
                                    {:type :organization-change-sso
                                     :topic topic
                                     :organization-id org-id}))
        stream    (rx/of (message org-id) (message (uuid/next)))
        processed (atom [])]
    (await (mock/with-mocks*
             {dws/send (mock/stub identity)}
             (await (async/observe (ptk/watch (dd/initialize team-id) state stream)
                                   :on-next #(swap! processed conj (ptk/type %))))))
    (t/is (= 1 (count (filter #{::dcm/handle-organization-change-sso} @processed))))))

(defn- organization-member-role-change-events
  "Delivers an `:organization-member-role-change` message to the dashboard
  of a team of the organization and resolves to the events its handler
  emits, for a profile that is team admin or not."
  [admin?]
  (let [team-id (uuid/next)
        org-id  (uuid/next)
        state   {:profile-id (uuid/next)
                 :current-team-id team-id
                 :teams {team-id {:id team-id
                                  :organization {:id org-id}
                                  :permissions {:is-admin admin?}}}}
        stream  (rx/of (ptk/data-event ::dws/message
                                       {:type :organization-member-role-change
                                        :topic org-id
                                        :organization-id org-id
                                        :profile-id (uuid/next)
                                        :role :editor}))
        handled (atom [])
        emitted (atom [])]
    (-> (mock/with-mocks*
          {dws/send (mock/stub identity)}
          (await (async/observe (ptk/watch (dd/initialize team-id) state stream)
                                :on-next #(swap! handled conj %))))
        (.then (fn [_]
                 (let [handler (first (filter #(= ::dd/handle-organization-member-role-change
                                                  (ptk/type %))
                                              @handled))]
                   (async/observe (ptk/watch handler state nil)
                                  :on-next #(swap! emitted conj (ptk/type %))))))
        (.then (fn [_] @emitted)))))

(t/deftest ^:async organization-member-role-change-reads-members-and-invitations-again
  (t/is (= [::dtm/fetch-members ::dtm/fetch-invitations]
           (await (organization-member-role-change-events true)))))

(t/deftest ^:async organization-member-role-change-reads-only-members-for-non-admins
  ;; The pending invitations are an admin only list
  (t/is (= [::dtm/fetch-members]
           (await (organization-member-role-change-events false)))))

;; Scenario: the user duplicates a file whose workspace still has a change
;; waiting to be saved. Proves: the copy is requested once the save is done,
;; and only then is the user told, with a warning that the copy misses what
;; could not be saved, never replaced by the success toast.
(t/deftest ^:async duplicating-a-file-waits-for-its-pending-changes
  (let [file-id   (uuid/next)
        commit-id (uuid/next)
        calls     (atom [])
        answer    (rx/subject)
        store     (ptk/store {:state {:files {}
                                      :persistence {:queue (conj #queue [] commit-id)
                                                    :index {commit-id {:id commit-id :file-id file-id}}}}})]
    (await
     (mock/with-mocks*
       {dps/force-persist-files-and-wait (mock/stub (fn [file-ids _]
                                                      (swap! calls conj [:wait file-ids])
                                                      (rx/empty)))
        rp/cmd!                          (mock/stub (fn [cmd _]
                                                      (swap! calls conj [cmd])
                                                      (->> answer (rx/take 1) (rx/observe-on :async))))
        i18n/tr                          (fn ([key] (str "translated:" key)) ([key & _] (str "translated:" key)))}
       (ptk/emit! store (dd/duplicate-files [{:id file-id :name "File"}]))
       (await (async/wait-for #(= 2 (count @calls)) "the copy is requested"))
       (t/is (= [[:wait #{file-id}] [:duplicate-file]] @calls))
       (t/is (nil? (:notification @store)) "nothing is told before the copy exists")
       (rx/push! answer {:id (uuid/next)})
       (await (async/wait-for-store store #(some? (:notification @store)) "the user is told"))
       (await (async/settle))
       (t/is (= "translated:dashboard.duplicate-unsaved-changes"
                (get-in @store [:notification :content])))
       (t/is (= :warning (get-in @store [:notification :level])))))))

;; Scenario: the user duplicates a file with everything saved. Proves: the
;; success toast shows once the copy exists, not when it is requested.
(t/deftest ^:async duplicating-a-saved-file-tells-once-the-copy-exists
  (let [file-id (uuid/next)
        answer  (rx/subject)
        sent    (atom 0)
        store   (ptk/store {:state {:files {}}})]
    (await
     (mock/with-mocks*
       {dps/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/empty)))
        rp/cmd!                          (mock/stub (fn [_ _]
                                                      (swap! sent inc)
                                                      (->> answer (rx/take 1) (rx/observe-on :async))))
        i18n/tr                          (fn ([key] (str "translated:" key)) ([key & _] (str "translated:" key)))}
       (ptk/emit! store (dd/duplicate-files [{:id file-id :name "File"}]))
       (await (async/wait-for #(= 1 @sent) "the copy is requested"))
       (t/is (nil? (:notification @store)))
       (rx/push! answer {:id (uuid/next)})
       (await (async/wait-for-store store #(some? (:notification @store)) "the user is told"))
       (t/is (= "translated:dashboard.success-duplicate-file"
                (get-in @store [:notification :content])))
       (t/is (= :success (get-in @store [:notification :level])))))))

;; Scenario: the server fails to copy the file. Proves: no success toast
;; claims a copy that does not exist.
(t/deftest ^:async a-failed-copy-tells-no-success
  (let [errors (atom [])
        store  (ptk/store {:state {:files {}}
                           :on-error #(swap! errors conj %)})]
    (await
     (mock/with-mocks*
       {dps/force-persist-files-and-wait (mock/stub (fn [_ _] (rx/empty)))
        rp/cmd!                          (mock/stub (fn [_ _]
                                                      (->> (rx/throw (ex-info "copy failed" {:type :internal}))
                                                           (rx/observe-on :async))))
        i18n/tr                          (fn ([key] (str "translated:" key)) ([key & _] (str "translated:" key)))}
       (ptk/emit! store (dd/duplicate-files [{:id (uuid/next) :name "File"}]))
       (await (async/wait-for #(seq @errors) "the copy fails"))
       (await (async/settle))
       (t/is (nil? (:notification @store)))))))

(defn- run-copy-link
  "Runs copy-link for the workspace of a new file with `to-clipboard`
  mocked, and returns the copied text and the resulting notification."
  [to-clipboard]
  (let [team-id (uuid/next)
        file-id (uuid/next)
        copied  (atom nil)
        result  (atom {:router #{:workspace}})
        event   (dd/copy-link :workspace {:team-id team-id :file-id file-id})]
    (-> (mock/with-mocks*
          {clipboard/to-clipboard (mock/stub (fn [text]
                                               (reset! copied text)
                                               (to-clipboard text)))}
          (await (async/observe (ptk/watch event @result nil)
                                :on-next #(swap! result (partial ptk/update %)))))
        (.then (fn [_]
                 {:team-id      team-id
                  :file-id      file-id
                  :copied       @copied
                  :notification (:notification @result)})))))

(t/deftest ^:async copy-link-copies-the-route-url-and-confirms
  (let [{:keys [team-id file-id copied notification]}
        (await (run-copy-link (fn [_] (js/Promise.resolve nil))))]
    (t/is (str/includes? copied "screen=workspace"))
    (t/is (str/includes? copied (str "team-id=" team-id)))
    (t/is (str/includes? copied (str "file-id=" file-id)))
    (t/is (= :success (:level notification)))
    (t/is (= (i18n/tr "dashboard.success-copy-link") (:content notification)))))

(t/deftest ^:async copy-link-reports-an-unavailable-clipboard
  (let [{:keys [notification]}
        (await (run-copy-link
                (fn [_]
                  (js/Promise.reject
                   (js/Error. "Clipboard API is unavailable. Serve over HTTPS.")))))]
    (t/is (= :error (:level notification)))
    (t/is (= (i18n/tr "errors.clipboard-api-unavailable") (:content notification)))
    (t/is (= ntf/default-timeout (:timeout notification)))))

(t/deftest ^:async copy-link-reports-an-unknown-error
  (let [{:keys [notification]}
        (await (run-copy-link
                (fn [_] (js/Promise.reject (js/Error. "unexpected")))))]
    (t/is (= :error (:level notification)))
    (t/is (= (i18n/tr "errors.generic") (:content notification)))
    (t/is (= ntf/default-timeout (:timeout notification)))))

;; Scenario: the dashboard has just cleared the selection and the user toggles
;; a file. Proves: the root selection is stored as a set, not a list.
(t/deftest ^:async toggle-file-select-stores-a-set
  (let [file-id    (uuid/next)
        project-id (uuid/next)
        store      (ptk/store {:state {}})]
    (ptk/emit! store (dd/toggle-file-select {:id file-id :project-id project-id}))
    (await (async/settle))
    (t/is (= #{file-id} (:selected-files @store)))
    (t/is (= project-id (:selected-project @store)))
    (ptk/emit! store (dd/toggle-file-select {:id file-id :project-id project-id}))
    (await (async/settle))
    (t/is (= #{} (:selected-files @store)))))

;; Scenario: the store still holds a selection as a list from older state.
;; Proves: toggling normalizes it to a set before adding another id.
(t/deftest ^:async toggle-file-select-normalizes-an-old-list-selection
  (let [selected-id (uuid/next)
        file-id     (uuid/next)
        project-id  (uuid/next)
        store       (ptk/store {:state {:selected-files (list selected-id)
                                        :selected-project project-id}})]
    (ptk/emit! store (dd/toggle-file-select {:id file-id :project-id project-id}))
    (await (async/settle))
    (t/is (= #{selected-id file-id} (:selected-files @store)))))

;; Scenario: the user drops with an empty selection but a known origin.
;; Proves: no RPC is sent and the projects keep their counts.
(t/deftest ^:async move-selected-files-does-nothing-without-a-selection
  (let [origin-id (uuid/next)
        target-id (uuid/next)
        calls     (atom [])
        store     (ptk/store {:state {:files {}
                                      :selected-files #{}
                                      :selected-project origin-id
                                      :projects {origin-id {:id origin-id :count 0}
                                                 target-id {:id target-id :count 0}}}})]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [cmd params]
                             (swap! calls conj [cmd params])
                             (rx/of nil)))}
       (ptk/emit! store (dd/move-selected-files {:project-id target-id}))
       (await (async/settle))
       (t/is (empty? @calls))
       (t/is (= {:id origin-id :count 0} (get-in @store [:projects origin-id])))
       (t/is (= {:id target-id :count 0} (get-in @store [:projects target-id])))))))

;; Scenario: the user drops the selection on its own project.
;; Proves: no RPC is sent and the optimistic project update does not run.
(t/deftest ^:async move-selected-files-does-nothing-on-the-origin-project
  (let [project-id (uuid/next)
        file-id    (uuid/next)
        calls      (atom [])
        store      (ptk/store {:state {:files {file-id {:id file-id :project-id project-id}}
                                       :selected-files #{file-id}
                                       :selected-project project-id
                                       :projects {project-id {:id project-id :count 1}}}})]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [cmd params]
                             (swap! calls conj [cmd params])
                             (rx/of nil)))}
       (ptk/emit! store (dd/move-selected-files {:project-id project-id}))
       (await (async/settle))
       (t/is (empty? @calls))
       (t/is (= 1 (get-in @store [:projects project-id :count])))
       (t/is (nil? (get-in @store [:projects project-id :modified-at])))))))

;; Scenario: the selection has ids but the origin project is missing.
;; Proves: the move does nothing instead of guessing the origin.
(t/deftest ^:async move-selected-files-does-nothing-without-an-origin
  (let [file-id   (uuid/next)
        target-id (uuid/next)
        calls     (atom [])
        store     (ptk/store {:state {:files {file-id {:id file-id :project-id (uuid/next)}}
                                      :selected-files #{file-id}
                                      :projects {target-id {:id target-id :count 0}}}})]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [cmd params]
                             (swap! calls conj [cmd params])
                             (rx/of nil)))}
       (ptk/emit! store (dd/move-selected-files {:project-id target-id}))
       (await (async/settle))
       (t/is (empty? @calls))))))

;; Scenario: the user selects one file and drops it on another project.
;; Proves: the move reads the current selection at event time, sends one move
;; and calls on-success only when the response arrives.
(t/deftest ^:async move-selected-files-moves-the-current-selection
  (let [origin-id (uuid/next)
        target-id (uuid/next)
        file-id   (uuid/next)
        calls     (atom [])
        success   (atom nil)
        answer    (rx/subject)
        store     (ptk/store {:state {:files {file-id {:id file-id :project-id origin-id}}
                                      :projects {origin-id {:id origin-id :count 1}
                                                 target-id {:id target-id :count 0}}}})]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [cmd params]
                             (swap! calls conj [cmd params])
                             (->> answer (rx/take 1) (rx/observe-on :async))))}
       (ptk/emit! store (dd/clear-selected-files))
       (ptk/emit! store (dd/toggle-file-select {:id file-id :project-id origin-id}))
       (await (async/settle))
       (ptk/emit! store (dd/move-selected-files
                         (with-meta {:project-id target-id}
                           {:on-success #(reset! success %)})))
       (await (async/wait-for #(= 1 (count @calls)) "the move is requested"))
       (t/is (= [:move-files {:ids #{file-id} :project-id target-id}]
                (first @calls)))
       (t/is (= 0 (get-in @store [:projects origin-id :count])))
       (t/is (= 1 (get-in @store [:projects target-id :count])))
       (t/is (nil? @success))
       (rx/push! answer {:moved 1})
       (await (async/wait-for #(some? @success) "the callback waits for the response"))
       (t/is (= {:moved 1} @success))))))

;; Scenario: the user selects two files and drops them together.
;; Proves: every selected id travels in the same request.
(t/deftest ^:async move-selected-files-moves-every-selected-file
  (let [origin-id (uuid/next)
        target-id (uuid/next)
        file-a    (uuid/next)
        file-b    (uuid/next)
        calls     (atom [])
        store     (ptk/store {:state {:files {file-a {:id file-a :project-id origin-id}
                                              file-b {:id file-b :project-id origin-id}}
                                      :projects {origin-id {:id origin-id :count 2}
                                                 target-id {:id target-id :count 0}}}})]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [cmd params]
                             (swap! calls conj [cmd params])
                             (rx/of {})))}
       (ptk/emit! store (dd/clear-selected-files))
       (ptk/emit! store (dd/toggle-file-select {:id file-a :project-id origin-id}))
       (ptk/emit! store (dd/toggle-file-select {:id file-b :project-id origin-id}))
       (await (async/settle))
       (ptk/emit! store (dd/move-selected-files {:project-id target-id}))
       (await (async/wait-for #(= 1 (count @calls)) "the move is requested"))
       (t/is (= [:move-files {:ids #{file-a file-b} :project-id target-id}]
                (first @calls)))
       (t/is (= 0 (get-in @store [:projects origin-id :count])))
       (t/is (= 2 (get-in @store [:projects target-id :count])))))))

(defn- ^:async run-open-selected
  [selected]
  (let [calls (atom [])]
    (await
     (mock/with-mocks*
       {dcm/go-to-workspace (fn [& args]
                              (swap! calls conj (apply hash-map args))
                              (ptk/data-event ::opened))}
       (await (async/observe (ptk/watch (dd/open-selected-file)
                                        {:selected-files selected}
                                        nil)))))
    @calls))

;; Scenario: one file is selected and the user presses Enter.
;; Proves: the set selection is read without positional destructuring.
(t/deftest ^:async open-selected-file-opens-the-only-selected-file
  (let [file-id (uuid/next)]
    (t/is (= [{:file-id file-id}]
             (await (run-open-selected #{file-id}))))
    (t/is (= [{:file-id file-id}]
             (await (run-open-selected (list file-id)))))))

;; Scenario: nothing is selected or more than one file is selected.
;; Proves: Enter is a no-op and does not throw on the set.
(t/deftest ^:async open-selected-file-ignores-empty-and-multiple-selections
  (let [file-a (uuid/next)
        file-b (uuid/next)]
    (t/is (empty? (await (run-open-selected #{}))))
    (t/is (empty? (await (run-open-selected #{file-a file-b}))))))

;; Scenario: the selected id is a shared library that is not in :files.
;; Proves: the known origin updates its counter without changing the RPC.
(t/deftest ^:async move-selected-files-updates-a-shared-library-origin
  (let [origin-id (uuid/next)
        target-id (uuid/next)
        file-id   (uuid/next)
        calls     (atom [])
        store     (ptk/store {:state {:files {}
                                      :shared-files {file-id {:id file-id
                                                              :project-id origin-id}}
                                      :selected-files #{file-id}
                                      :selected-project origin-id
                                      :projects {origin-id {:id origin-id :count 1}
                                                 target-id {:id target-id :count 0}}}})]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [cmd params]
                             (swap! calls conj [cmd params])
                             (rx/of {})))}
       (ptk/emit! store (dd/move-selected-files {:project-id target-id}))
       (await (async/wait-for #(= 1 (count @calls)) "the move is requested"))
       (t/is (= [:move-files {:ids #{file-id} :project-id target-id}]
                (first @calls)))
       (t/is (= 0 (get-in @store [:projects origin-id :count])))
       (t/is (= 1 (get-in @store [:projects target-id :count])))))))

(t/deftest ^:async search-files-sends-the-team-id-from-its-parameters
  (let [team-id  (uuid/next)
        other-id (uuid/next)
        calls    (atom [[:unrelated {}]])]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [cmd params]
                             (swap! calls conj [cmd params])
                             (rx/of [])))}
       (let [event (dd/search {:team-id team-id :search-term "logo"})]
         (await (async/observe (ptk/watch event
                                          {:current-team-id other-id
                                           :teams {other-id {:id other-id}}}
                                          (rx/empty)))))))
    (t/is (= [[:search-files {:team-id team-id :search-term "logo"}]]
             (filterv #(= :search-files (first %)) @calls)))))

(t/deftest search-files-requires-a-team-id
  (t/is (thrown? js/Error (dd/search {:search-term "logo"})))
  (t/is (thrown? js/Error (dd/search {:team-id nil :search-term "logo"}))))

(defn- sse-end
  [ids]
  (rx/of #js {:type "end" :data ids}))

(defn- sse-error
  [data]
  (rx/defer #(rx/throw (ex-info "stream exception" data))))

(defn- refresh-settled?
  [events]
  (and (some #{::dd/deleted-files-fetched} @events)
       (some #{::dd/projects-fetched} @events)))

(defn- ^:async with-restore
  [state event responses scenario]
  (let [store    (ptk/store {:state state
                             :on-error #(t/is false (str %))})
        events   (atom [])
        requests (atom [])
        toasts   (atom [])
        sub      (->> (ptk/input-stream store)
                      (rx/subs! (fn [event]
                                  (let [type (ptk/type event)]
                                    (swap! events conj type)
                                    (when (= ::ntf/show type)
                                      (swap! toasts conj
                                             (select-keys (:notification @store)
                                                          [:content :level :tag])))))))]
    (try
      (await
       (mock/with-mocks*
         {st/state store
          i18n/tr  (fn ([key] (pr-str [key]))
                     ([key & args] (pr-str (into [key] args))))
          rp/cmd!  (mock/stub
                    (fn [cmd params]
                      (->> (rx/defer
                            (fn []
                              ;; Like the transport, send a request only on subscription.
                              (swap! requests conj [cmd params])
                              (let [respond (get responses cmd)]
                                (cond
                                  (nil? respond) (rx/throw (ex-info "unexpected RPC" {:cmd cmd :params params}))
                                  (fn? respond)  (respond params)
                                  :else          respond))))
                           (rx/observe-on :async))))}
         (ptk/emit! store event)
         (await (scenario {:store store :requests requests :events events :toasts toasts}))))
      (finally
        (rx/dispose! sub)
        (rx/dispose! store)))))

(defn- ^:async get-restore-toasts
  [event deleted-files restored-ids & [{:keys [projects] :or {projects []}}]]
  (await
   (with-restore
     {:deleted-files deleted-files}
     event
     {::sse/restore-deleted-team-files (sse-end restored-ids)
      :get-projects (rx/of projects)
      :get-team-deleted-files (rx/of [])}
     (^:async fn [{:keys [events toasts]}]
       (await (async/wait-for #(refresh-settled? events)
                              "both restore refreshes settle"))
       (await (async/settle))
       @toasts))))

(t/deftest ^:async restoring-no-files-shows-the-existing-error
  (let [file-id (uuid/next)
        restore (dd/restore-files-immediately {:team-id (uuid/next) :ids #{file-id}})
        toasts  (await (get-restore-toasts restore {file-id {:name "Expired"}} #{}))]
    (t/is (= [{:level :error
               :content (pr-str ["dashboard.errors.error-on-restore-file" "Expired"])}]
             toasts))))

(t/deftest ^:async a-partial-file-restore-names-the-only-restored-file
  (let [kept-id (uuid/next)
        lost-id (uuid/next)
        restore (dd/restore-files-immediately {:team-id (uuid/next) :ids #{kept-id lost-id}})
        files   {kept-id {:name "Restored"} lost-id {:name "Expired"}}
        toasts  (await (get-restore-toasts restore files #{kept-id}))]
    (t/is (= [{:level :success
               :content (pr-str ["dashboard.restore-success-notification" "Restored"])}]
             toasts))))

(t/deftest ^:async a-partial-file-restore-counts-only-the-restored-files
  (let [first-id  (uuid/next)
        second-id (uuid/next)
        lost-id   (uuid/next)
        restore   (dd/restore-files-immediately {:team-id (uuid/next) :ids #{first-id second-id lost-id}})
        files     {first-id {:name "First"} second-id {:name "Second"} lost-id {:name "Expired"}}
        toasts    (await (get-restore-toasts restore files #{first-id second-id}))]
    (t/is (= [{:level :success
               :content (pr-str ["dashboard.restore-files-success-notification" 2])}]
             toasts))))

(t/deftest ^:async restoring-a-project-with-expired-files-confirms-the-project-status
  (let [team-id    (uuid/next)
        project-id (uuid/next)
        other-id   (uuid/next)
        file-id    (uuid/next)
        mark       (js/Date.)
        project    {:id project-id :team-id team-id :name "Project" :deleted-at mark}
        other      {:id other-id :team-id team-id :name "Other"}
        active     {:id project-id :team-id team-id :name "Project"}
        files      {file-id {:id file-id :name "File" :project-id project-id :deleted-at mark}}
        projects$  (rx/subject)]
    (await
     (with-restore
       {:deleted-files files
        :projects {project-id project other-id other}}
       (dd/restore-project-immediately (assoc project :count 1))
       {::sse/restore-deleted-team-files (sse-end #{})
        :get-team-deleted-files (rx/of (vals files))
        :get-projects projects$}
       (^:async fn [{:keys [store requests toasts]}]
         (await (async/wait-for-store
                 store
                 #(and (not (contains? @store :progress))
                       (= 1 (count (filter (comp #{:get-team-deleted-files} first) @requests)))
                       (= 1 (count (filter (comp #{:get-projects} first) @requests))))
                 "progress clears and both refreshes start"))
         (await (async/settle))
         (t/is (empty? @toasts) "no toast before the project status is confirmed")
         (t/is (= mark (get-in @store [:deleted-files file-id :deleted-at])))
         (rx/push! projects$ [other active])
         (await (async/wait-for-store store #(= active (get-in @store [:projects project-id]))
                                      "the project is installed as active"))
         (await (async/settle))
         (t/is (= [{:level :success
                    :content (pr-str ["dashboard.restore-success-notification" "Project"])}]
                  @toasts))
         (t/is (= 1 (count (filter (comp #{:get-projects} first) @requests))))
         (t/is (= mark (get-in @store [:deleted-files file-id :deleted-at]))
               "the project confirmation leaves the file in the trash"))))))

(t/deftest ^:async a-project-still-marked-after-restore-shows-the-project-error
  (let [team-id    (uuid/next)
        project-id (uuid/next)
        mark       (js/Date.)
        active     {:id project-id :team-id team-id :name "Project"}
        marked     (assoc active :deleted-at mark)
        projects$  (rx/subject)]
    (await
     (with-restore
       {:deleted-files {} :projects {project-id active}}
       (dd/restore-project-immediately active)
       {::sse/restore-deleted-team-files (sse-end #{})
        :get-team-deleted-files (rx/of {})
        :get-projects projects$}
       (^:async fn [{:keys [store requests toasts]}]
         (await (async/wait-for #(= 1 (count (filter (comp #{:get-projects} first) @requests)))
                                "the projects request starts"))
         (rx/push! projects$ [marked])
         (await (async/wait-for-store store #(= marked (get-in @store [:projects project-id]))
                                      "the marked project is installed"))
         (await (async/settle))
         (t/is (= [{:level :error
                    :content (pr-str ["dashboard.errors.error-on-restoring-project" "Project"])}]
                  @toasts)))))))

(t/deftest ^:async a-project-missing-from-the-confirmation-read-warns
  (let [team-id    (uuid/next)
        project-id (uuid/next)
        other-id   (uuid/next)
        active     {:id project-id :team-id team-id :name "Project"}
        other      {:id other-id :team-id team-id :name "Other"}]
    (await
     (with-restore
       {:deleted-files {} :projects {project-id active}}
       (dd/restore-project-immediately active)
       {::sse/restore-deleted-team-files (sse-end #{})
        :get-team-deleted-files (rx/of {})
        :get-projects (rx/of [other])}
       (^:async fn [{:keys [store toasts events]}]
         (await (async/wait-for #(refresh-settled? events)
                                "both refreshes settle"))
         (await (async/settle))
         (t/is (= [{:level :warning
                    :content (pr-str ["dashboard.restore-project-status-unconfirmed"])}]
                  @toasts))
         (t/is (= active (get-in @store [:projects project-id]))
               "an active project in the store does not confirm the restore"))))))

(t/deftest ^:async a-failed-project-status-read-warns
  (let [team-id    (uuid/next)
        project-id (uuid/next)
        active     {:id project-id :team-id team-id :name "Project"}]
    (await
     (with-restore
       {:deleted-files {} :projects {project-id active}}
       (dd/restore-project-immediately active)
       {::sse/restore-deleted-team-files (sse-end #{})
        :get-team-deleted-files (rx/of {})
        :get-projects (rx/defer #(rx/throw (ex-info "confirmation failed" {:type :server-error})))}
       (^:async fn [{:keys [store toasts]}]
         (await (async/wait-for #(seq @toasts) "the unconfirmed status warns"))
         (await (async/settle))
         (t/is (= [{:level :warning
                    :content (pr-str ["dashboard.restore-project-status-unconfirmed"])}]
                  @toasts))
         (t/is (= active (get-in @store [:projects project-id]))))))))

(t/deftest ^:async a-file-restore-reports-success-when-the-refreshes-fail
  (let [team-id (uuid/next)
        file-id (uuid/next)
        files   {file-id {:name "Restored"}}
        failed  (atom #{})]
    (await
     (with-restore
       {:deleted-files files}
       (dd/restore-files-immediately {:team-id team-id :ids #{file-id}})
       {::sse/restore-deleted-team-files (sse-end #{file-id})
        :get-team-deleted-files (rx/defer #(do (swap! failed conj :trash)
                                               (rx/throw (ex-info "trash failed" {:type :server-error}))))
        :get-projects (rx/defer #(do (swap! failed conj :projects)
                                     (rx/throw (ex-info "projects failed" {:type :server-error}))))}
       (^:async fn [{:keys [store requests toasts]}]
         (await (async/wait-for #(= #{:trash :projects} @failed)
                                "both refresh reads fail"))
         (await (async/wait-for-store store #(not (contains? @store :progress))
                                      "restore progress clears"))
         (await (async/settle))
         (t/is (= [{:level :success
                    :content (pr-str ["dashboard.restore-success-notification" "Restored"])}]
                  @toasts))
         (t/is (= 1 (count (filter (comp #{:get-team-deleted-files} first) @requests))))
         (t/is (= 1 (count (filter (comp #{:get-projects} first) @requests)))))))))

(t/deftest ^:async restoring-a-project-with-at-least-one-restored-file-shows-success
  (let [project-id (uuid/next)
        kept-id    (uuid/next)
        project    {:id project-id :team-id (uuid/next) :name "Project"}
        files      {kept-id {:project-id project-id :name "Restored"}
                    (uuid/next) {:project-id project-id :name "Expired"}}
        toasts     (await (get-restore-toasts (dd/restore-project-immediately project) files #{kept-id}))]
    (t/is (= [{:level :success
               :content (pr-str ["dashboard.restore-success-notification" "Project"])}]
             toasts))))

(t/deftest ^:async a-project-restore-with-restored-files-succeeds-when-refreshes-fail
  (let [team-id    (uuid/next)
        project-id (uuid/next)
        kept-id    (uuid/next)
        project    {:id project-id :team-id team-id :name "Project"}
        files      {kept-id {:id kept-id :project-id project-id :name "Restored"}}
        failed     (atom #{})]
    (await
     (with-restore
       {:deleted-files files :projects {project-id project}}
       (dd/restore-project-immediately project)
       {::sse/restore-deleted-team-files (sse-end #{kept-id})
        :get-team-deleted-files (rx/defer #(do (swap! failed conj :trash)
                                               (rx/throw (ex-info "trash failed" {:type :server-error}))))
        :get-projects (rx/defer #(do (swap! failed conj :projects)
                                     (rx/throw (ex-info "projects failed" {:type :server-error}))))}
       (^:async fn [{:keys [store requests toasts]}]
         (await (async/wait-for #(= #{:trash :projects} @failed)
                                "both project refreshes fail"))
         (await (async/wait-for-store store #(not (contains? @store :progress))
                                      "restore progress clears"))
         (await (async/settle))
         (t/is (= [{:level :success
                    :content (pr-str ["dashboard.restore-success-notification" "Project"])}]
                  @toasts))
         (t/is (= 1 (count (filter (comp #{:get-team-deleted-files} first) @requests))))
         (t/is (= 1 (count (filter (comp #{:get-projects} first) @requests)))))))))

(t/deftest ^:async a-restore-reports-database-unavailable
  (let [team-id (uuid/next)
        file-id (uuid/next)]
    (await
     (with-restore
       {:deleted-files {file-id {:name "Restored"}}}
       (dd/restore-files-immediately {:team-id team-id :ids #{file-id}})
       {::sse/restore-deleted-team-files (sse-error {:type :server-error :code :database-unavailable})}
       (^:async fn [{:keys [store requests toasts]}]
         (await (async/wait-for-store store #(some? (:progress @store))
                                      "restore progress starts"))
         (await (async/wait-for-store store #(not (contains? @store :progress))
                                      "the stream error clears progress"))
         (await (async/settle))
         (t/is (= [[::sse/restore-deleted-team-files {:team-id team-id :ids #{file-id}}]]
                  @requests))
         (t/is (= [{:level :error
                    :content (pr-str ["dashboard.errors.error-on-restore-file" "Restored"])}]
                  @toasts)))))))

(t/deftest ^:async a-project-restore-reports-object-not-found
  (let [team-id    (uuid/next)
        project-id (uuid/next)
        file-id    (uuid/next)
        project    {:id project-id :team-id team-id :name "Project"}]
    (await
     (with-restore
       {:deleted-files {file-id {:id file-id :name "File" :project-id project-id}}
        :projects {project-id project}}
       (dd/restore-project-immediately project)
       {::sse/restore-deleted-team-files (sse-error {:type :not-found :code :object-not-found})}
       (^:async fn [{:keys [store requests toasts]}]
         (await (async/wait-for-store store #(some? (:progress @store))
                                      "restore progress starts"))
         (await (async/wait-for-store store #(not (contains? @store :progress))
                                      "the stream error clears progress"))
         (await (async/settle))
         (t/is (= [[::sse/restore-deleted-team-files {:team-id team-id :ids #{file-id}}]]
                  @requests))
         (t/is (= [{:level :error
                    :content (pr-str ["dashboard.errors.error-on-restoring-project" "Project"])}]
                  @toasts)))))))

(t/deftest ^:async a-restore-deadline-expired-keeps-the-file-error
  (let [team-id (uuid/next)
        file-id (uuid/next)]
    (await
     (with-restore
       {:deleted-files {file-id {:name "Restored"}}}
       (dd/restore-files-immediately {:team-id team-id :ids #{file-id}})
       {::sse/restore-deleted-team-files (sse-error {:type :restriction
                                                     :code :restore-deadline-expired})}
       (^:async fn [{:keys [store requests toasts]}]
         (await (async/wait-for-store store #(some? (:progress @store))
                                      "restore progress starts"))
         (await (async/wait-for-store store #(not (contains? @store :progress))
                                      "the stream error clears progress"))
         (await (async/settle))
         (t/is (= 1 (count @requests)))
         (t/is (= [{:level :error
                    :content (pr-str ["dashboard.errors.error-on-restore-file" "Restored"])}]
                  @toasts)))))))

(t/deftest ^:async a-transport-error-keeps-the-project-error
  (let [team-id    (uuid/next)
        project-id (uuid/next)
        project    {:id project-id :team-id team-id :name "Project"}]
    (await
     (with-restore
       {:deleted-files {} :projects {project-id project}}
       (dd/restore-project-immediately project)
       {::sse/restore-deleted-team-files (sse-error {:type :network})}
       (^:async fn [{:keys [store requests toasts]}]
         (await (async/wait-for-store store #(some? (:progress @store))
                                      "restore progress starts"))
         (await (async/wait-for-store store #(not (contains? @store :progress))
                                      "the stream error clears progress"))
         (await (async/settle))
         (t/is (= 1 (count @requests)))
         (t/is (= [{:level :error
                    :content (pr-str ["dashboard.errors.error-on-restoring-project" "Project"])}]
                  @toasts)))))))

;; ----- Template links

(t/deftest template-name-of-a-url
  (t/is (= "Bulma%20Kit.penpot"
           (dd/get-template-name (str cf/templates-uri "Bulma%20Kit.penpot")))))

(t/deftest template-name-of-a-url-with-spaces-around-it
  (t/is (= "Bulma%20Kit.penpot"
           (dd/get-template-name (str " " cf/templates-uri "Bulma%20Kit.penpot ")))))

(t/deftest template-name-of-a-file-name
  (t/is (= "Iconoir.penpot" (dd/get-template-name "Iconoir.penpot"))))

(t/deftest no-template-name-for-another-kind-of-file
  (t/is (nil? (dd/get-template-name (str cf/templates-uri "Iconoir.svg")))))
