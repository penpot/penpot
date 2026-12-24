;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.dashboard-test
  (:require
   [app.common.transit :as transit]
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

(t/deftest ^:async unpublishing-keeps-the-dashboard-library-until-confirmed
  (let [file-id (uuid/next)
        file    {:id file-id :is-shared true}
        initial {:files {file-id file} :recent-files {file-id file} :shared-files {file-id file}}
        store   (ptk/store {:state initial})
        answer  (rx/subject)
        sent    (atom nil)]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [command params]
                             (reset! sent [command params])
                             (->> answer (rx/take 1) (rx/observe-on :async))))}
       (ptk/emit! store (dd/set-file-shared {:id file-id :is-shared false}))
       (await (async/wait-for #(some? @sent) "the unpublish request"))
       (t/is (= [:set-file-shared {:id file-id :is-shared false}] @sent))
       (t/is (= initial @store))

       (rx/push! answer nil)
       (await (async/wait-for #(false? (get-in @store [:files file-id :is-shared]))
                              "the confirmed unpublish"))
       (t/is (false? (get-in @store [:recent-files file-id :is-shared])))
       (t/is (not (contains? (:shared-files @store) file-id)))))))

(t/deftest ^:async blocked-project-deletion-keeps-the-project
  (let [project {:id (uuid/next) :team-id (uuid/next)}
        initial {:projects {(:id project) project}}
        errors  (atom [])
        store   (ptk/store {:state initial :on-error #(swap! errors conj %)})
        cause   (ex-info "Cutover operation is paused" {:type :restriction :code :cutover-operation-paused})]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [_ _] (->> (rx/throw cause) (rx/observe-on :async))))}
       (ptk/emit! store (dd/delete-project project))
       (await (async/wait-for #(seq @errors) "the rejected project deletion"))
       (t/is (= [cause] @errors))
       (t/is (= initial @store))))))

(t/deftest ^:async deleting-a-file-updates-the-dashboard-only-after-confirmation
  (let [project-id (uuid/next)
        file-id    (uuid/next)
        file       {:id file-id :project-id project-id}
        initial    {:files {file-id file} :projects {project-id {:count 1}}
                    :selected-files (list file-id) :selected-project project-id}
        store      (ptk/store {:state initial})
        answer     (rx/subject)
        sent       (atom nil)]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [command params]
                             (reset! sent [command params])
                             (->> answer (rx/take 1) (rx/observe-on :async))))
        i18n/tr (fn ([key] key) ([key & _] key))}
       (ptk/emit! store (dd/delete-dashboard-files [file]))
       (await (async/wait-for #(some? @sent) "the file deletion request"))
       (t/is (= [:delete-file {:id file-id}] @sent))
       (t/is (= initial @store))

       (rx/push! answer nil)
       (await (async/wait-for #(:notification @store) "the deletion confirmation"))
       (t/is (empty? (:files @store)))
       (t/is (= 0 (get-in @store [:projects project-id :count])))
       (t/is (nil? (:selected-files @store)))
       (t/is (= :success (get-in @store [:notification :level])))))))

(t/deftest ^:async the-cutover-flag-blocks-dashboard-deletion-before-any-request
  (let [project-id (uuid/next)
        regular    {:id (uuid/next) :project-id project-id}
        library    {:id (uuid/next) :project-id project-id :is-shared true}
        initial    {:files {(:id regular) regular (:id library) library}
                    :shared-files {(:id library) library}
                    :projects {project-id {:count 2}}
                    :selected-files #{(:id regular) (:id library)}}
        store      (ptk/store {:state initial})
        requests   (atom [])]
    (await
     (mock/with-mocks*
       {cf/flags #{:pause-file-history}
        rp/cmd! (mock/stub (fn [command params]
                             (swap! requests conj [command params])
                             (rx/empty)))
        i18n/tr (fn ([key] key) ([key & _] key))}
       (ptk/emit! store (dd/delete-dashboard-files [regular library]))
       (await (async/wait-for #(:notification @store) "the blocked deletion warning"))
       (t/is (= initial (dissoc @store :notification)))
       (t/is (empty? @requests))
       (t/is (= :warning (get-in @store [:notification :level])))
       (t/is (= "errors.cutover-operation-paused" (get-in @store [:notification :content])))))))

(t/deftest ^:async paused-permanent-deletion-keeps-the-file-in-trash
  (let [team-id (uuid/next)
        file-id (uuid/next)
        file    {:id file-id :name "Shared library"}
        store   (ptk/store {:state {:deleted-files {file-id file}}})]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command _]
                   (t/is (= ::sse/permanently-delete-team-files command))
                   (let [data   (transit/encode-str {:type :restriction :code :cutover-operation-paused})
                         source (js/ReadableStream.
                                 #js {:start (fn [^js controller]
                                               (.enqueue controller #js {:event "error" :data data})
                                               (.close controller))})]
                     (sse/read-stream source transit/decode-str))))
        i18n/tr (fn ([key] key) ([key & _] key))}
       (ptk/emit! store (dd/delete-files-immediately {:team-id team-id :ids #{file-id}}))
       (await (async/wait-for #(:notification @store) "the SSE deletion warning"))
       (t/is (= {file-id file} (:deleted-files @store)))
       (t/is (nil? (:progress @store)))
       (t/is (= :warning (get-in @store [:notification :level])))
       (t/is (= "errors.cutover-operation-paused" (get-in @store [:notification :content])))))))

(t/deftest ^:async paused-trash-restore-keeps-the-file-in-trash
  (let [team-id (uuid/next)
        file-id (uuid/next)
        file    {:id file-id :name "Design"}
        store   (ptk/store {:state {:deleted-files {file-id file}}})]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command params]
                   (t/is (= [::sse/restore-deleted-team-files {:team-id team-id :ids #{file-id}}]
                            [command params]))
                   (let [data   (transit/encode-str {:type :restriction :code :cutover-operation-paused})
                         source (js/ReadableStream.
                                 #js {:start (fn [^js controller]
                                               (.enqueue controller #js {:event "error" :data data})
                                               (.close controller))})]
                     (sse/read-stream source transit/decode-str))))
        i18n/tr (fn ([key] key) ([key & _] key))}
       (ptk/emit! store (dd/restore-files-immediately {:team-id team-id :ids #{file-id}}))
       (await (async/wait-for #(:notification @store) "the paused restore warning"))
       (t/is (= {file-id file} (:deleted-files @store)))
       (t/is (nil? (:progress @store)))
       (t/is (= :warning (get-in @store [:notification :level])))
       (t/is (= "errors.cutover-operation-paused" (get-in @store [:notification :content])))))))
