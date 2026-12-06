;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.common
  "A general purpose events."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.types.organization :as cto]
   [app.common.types.team :as ctt]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.helpers :as dsh]
   [app.main.data.modal :as modal]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as-alias dps]
   [app.main.data.team :as dtm]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.util.dom :as-alias dom]
   [app.util.i18n :refer [tr]]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]
   [potok.v2.core :as ptk]))

(declare go-to-dashboard-recent)

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SHARE LINK
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn share-link-created
  [link]
  (ptk/reify ::share-link-created
    ptk/UpdateEvent
    (update [_ state]
      (update state :share-links (fnil conj []) link))))

(defn create-share-link
  [params]
  (ptk/reify ::create-share-link
    ptk/WatchEvent
    (watch [_ _ _]
      (->> (rp/cmd! :create-share-link params)
           (rx/map share-link-created)))))

(defn share-link-updated
  [link]
  (ptk/reify ::share-link-updated
    ptk/UpdateEvent
    (update [_ state]
      (update state :share-links
              (fn [links]
                (mapv #(if (= (:id %) (:id link)) link %) links))))))

(defn- share-link-update-error
  [cause]
  (if (= :not-share-link-owner (:code (ex-data cause)))
    (tr "common.share-link.update-not-owner")
    (tr "errors.generic")))

(defn update-share-link
  [params]
  (ptk/reify ::update-share-link
    ptk/WatchEvent
    (watch [_ _ _]
      (->> (rp/cmd! :update-share-link params)
           (rx/map share-link-updated)
           (rx/catch (fn [cause]
                       (rx/of (ntf/error (share-link-update-error cause)))))))))

(defn get-link-page-names
  "Names of the file pages a share link grants, in the file page order.
   Ids that no longer exist in the file are ignored: a link can outlive
   the pages it was created for."
  [file pages]
  (->> (dm/get-in file [:data :pages])
       (filter #(contains? pages %))
       (keep #(dm/get-in file [:data :pages-index % :name]))
       (str/join ", ")))

(defn share-link-deleted
  [id]
  (ptk/reify ::share-link-deleted
    ptk/UpdateEvent
    (update [_ state]
      (update state :share-links
              (fn [links]
                (filterv #(not= id (:id %)) links))))))

(defn- share-link-delete-error
  [cause]
  (if (= :not-share-link-owner (:code (ex-data cause)))
    (tr "common.share-link.destroy-not-owner")
    (tr "errors.generic")))

(defn delete-share-link
  "Destroys a share link and drops its row from the list.

   The row is only dropped once the server accepts the delete: a refusal
   (the caller is neither the creator nor an admin) must not make a link
   disappear from a window whose purpose is to show what still exists."
  [{:keys [id]}]
  (ptk/reify ::delete-share-link
    ptk/WatchEvent
    (watch [_ _ _]
      (->> (rp/cmd! :delete-share-link {:id id})
           (rx/map (fn [_] (share-link-deleted id)))
           (rx/catch (fn [cause]
                       (rx/of (ntf/error (share-link-delete-error cause)))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; NOTIFICATIONS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn force-reload!
  []
  (.reload js/location))

(defn hide-notifications!
  []
  (st/emit! (ntf/hide)))

(defn handle-notification
  [{:keys [message code] :as params}]
  (ptk/reify ::show-notification
    ptk/WatchEvent
    (watch [_ _ _]
      (case code
        :upgrade-version
        (rx/of (ntf/dialog
                :content (tr "notifications.by-code.upgrade-version")
                :accept {:label (tr "labels.refresh")
                         :callback force-reload!}
                :tag :notification))

        :maintenance
        (rx/of (ntf/dialog
                :content (tr "notifications.by-code.maintenance")
                :accept {:label (tr "labels.accept")
                         :callback hide-notifications!}
                :tag :notification))

        (rx/of (ntf/dialog
                :content message
                :accept {:label (tr "labels.close")
                         :callback hide-notifications!}
                :tag :notification))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SHARED LIBRARY
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn show-shared-dialog
  [file-id add-shared]
  (ptk/reify ::show-shared-dialog
    ptk/WatchEvent
    (watch [_ _ _]
      (->> (rp/cmd! :get-file-summary {:id file-id})
           (rx/map (fn [summary]
                     (let [count (+ (-> summary :components :count)
                                    (-> summary :graphics :count)
                                    (-> summary :colors :count)
                                    (-> summary :typographies :count))]
                       (modal/show
                        {:type :confirm
                         :title (tr "modals.add-shared-confirm.message" (:name summary))
                         :message (if (zero? count) (tr "modals.add-shared-confirm-empty.hint") (tr "modals.add-shared-confirm.hint"))
                         :cancel-label (if (zero? count) (tr "labels.cancel") :omit)
                         :accept-label (tr "modals.add-shared-confirm.accept")
                         :accept-style :primary
                         :on-accept add-shared}))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Exportations
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private schema:export-files
  [:sequential {:title "Files"}
   [:map {:title "FileParam"}
    [:id ::sm/uuid]
    [:name :string]
    [:project-id ::sm/uuid]
    [:is-shared ::sm/boolean]]])

(def check-export-files!
  (sm/check-fn schema:export-files))

(def valid-export-formats
  #{:binfile-v1 :binfile-v3 :legacy-zip})

(defn export-files
  [files format]
  (dm/assert!
   "expected valid files param"
   (check-export-files! files))

  (dm/assert!
   "expected valid format"
   (contains? valid-export-formats format))

  (ptk/reify ::export-files
    ptk/WatchEvent
    (watch [_ state _]
      (let [features (get state :features)
            team-id  (get state :current-team-id)]
        (->> (rx/from files)
             (rx/mapcat
              (fn [file]
                (->> (rp/cmd! :has-file-libraries {:file-id (:id file)})
                     (rx/map #(assoc file :has-libraries %)))))
             (rx/reduce conj [])
             (rx/map (fn [files]
                       (modal/show
                        {:type :export
                         :features features
                         :team-id team-id
                         :files files
                         :format format}))))))))

;;;;;;;;;;;;;;;;;;;;;;
;; Team Request
;;;;;;;;;;;;;;;;;;;;;;

(defn create-team-access-request
  [params]
  (ptk/reify ::create-team-access-request
    ptk/WatchEvent
    (watch [_ _ _]
      (let [{:keys [on-success on-error]
             :or {on-success identity
                  on-error rx/throw}} (meta params)]
        (->> (rp/cmd! :create-team-access-request params)
             (rx/tap on-success)
             (rx/catch on-error))))))

(defn- get-change-role-msg
  [role]
  (case role
    :viewer (tr "dashboard.permissions-change.viewer")
    :editor (tr "dashboard.permissions-change.editor")
    :admin  (tr "dashboard.permissions-change.admin")
    :owner  (tr "dashboard.permissions-change.owner")))

(defn change-team-role
  "Applies a role change pushed by the backend. When the organization
  takes a team away from its owner, the message names the team and its
  new owner, and the former owner is told wherever they are."
  [{:keys [team-id role team-name new-owner-name]}]
  (dm/assert! (uuid? team-id))
  (dm/assert! (contains? ctt/valid-roles role))

  (ptk/reify ::change-team-role
    IDeref
    (-deref [_] {:team-id team-id})

    ptk/WatchEvent
    (watch [_ state _]
      (let [current-team-id (:current-team-id state)]
        (cond
          (some? new-owner-name)
          (rx/of (ntf/info (tr "dashboard.team-owner-changed-by-organization"
                               team-name
                               new-owner-name)))

          (= team-id current-team-id)
          (rx/of (ntf/info (get-change-role-msg role))))))

    ptk/UpdateEvent
    (update [_ state]
      (let [permissions (get ctt/permissions-for-role role)]
        ;; The session's own permissions follow the team it is in; a
        ;; change to any other team only updates that team's entry
        (cond-> (d/update-in-when state [:teams team-id :permissions] merge permissions)
          (= team-id (:current-team-id state))
          (-> (update :permissions merge permissions)
              (update-in [:team :permissions] merge permissions)))))))

(defn change-team-permissions
  "Applies the exact permission flags pushed by the backend for a team,
  as when an organization makes its Viewer's Personal Projects read-only
  or gives editing back. It shows no message: the dashboard explains the
  read-only state itself."
  [{:keys [team-id permissions]}]
  (dm/assert! (uuid? team-id))
  (dm/assert! (map? permissions))

  (ptk/reify ::change-team-permissions
    IDeref
    (-deref [_] {:team-id team-id})

    ptk/UpdateEvent
    (update [_ state]
      (let [permissions (select-keys permissions [:is-owner :is-admin :can-edit])]
        (cond-> (d/update-in-when state [:teams team-id :permissions] merge permissions)
          (= team-id (:current-team-id state))
          (-> (update :permissions merge permissions)
              (update-in [:team :permissions] merge permissions)))))))

(defn team-membership-change
  [{:keys [team-id team-name change]}]
  (dm/assert! (uuid? team-id))
  (ptk/reify ::team-membership-change
    ptk/UpdateEvent
    (update [_ state]
      ;; FIXME: Remove on 2.5
      (assoc state :current-team-id (dm/get-in state [:profile :default-team-id])))

    ptk/WatchEvent
    (watch [_ state _]
      (when (= :removed change)
        (let [message (tr "dashboard.removed-from-team" team-name)
              team-id (-> state :profile :default-team-id)]
          (rx/concat
           (rx/of (go-to-dashboard-recent :team-id team-id))
           (->> (rx/of (ntf/info message))
                ;; Delay so the navigation can finish
                (rx/delay 250))))))))

(defn- check-team-sso
  [team-id]
  (let [query-string (rt/get-current-query-string)]
    (->> (rp/cmd! :check-nitrate-sso {:team-id team-id :query-string query-string})
         (rx/mapcat (fn [{:keys [authorized redirect-uri]}]
                      (if authorized
                        (rx/empty)
                        (if redirect-uri
                          (rx/of (rt/nav-raw :uri (str redirect-uri)))
                          (rx/empty))))))))

(defn handle-change-team-organization
  "Handle :team-organization-change websocket messages on dashboard and workspace.
  Updates local team organization data and redirects to SSO when required.
  `team` and `notification` come from the server-published message (see backend
  app.rpc.notifications/notify-team-change); `notification` is a translation
  key resolved here, dynamic by design.

  The message is broadcast to every connected user, so it cannot carry the
  per-profile `:restrictions-met`: the last known value is kept and the teams
  are fetched again to get the current profile's one."
  [{:keys [team notification]}]
  (ptk/reify ::handle-change-team-organization
    ptk/WatchEvent
    (watch [_ state _]
      (let [current-team-id (:current-team-id state)
            organization    (:organization team)
            team-name       (or (:name team)
                                (dm/get-in state [:teams (:id team) :name]))
            current-team?   (= (:id team) current-team-id)
            known-team?     (contains? (:teams state) (:id team))]
        (when (and (contains? cf/flags :admin-console)
                   (or current-team? known-team?))
          (rx/concat
           (when known-team?
             (rx/of (dtm/fetch-teams)))
           (when (and current-team? notification)
             ;; Execution time translation strings (keys sent by the backend):
             ;;   (tr "dashboard.team-belong-organization")
             ;;   (tr "dashboard.team-no-longer-belong-organization")
             ;; notification is a server-provided key, dynamic by design
             ;; args: team name, organization name
             #_{:clj-kondo/ignore [:penpot/tr-dynamic]}
             (rx/of (ntf/show {:content (tr notification team-name (:name organization))
                               :type :toast
                               :level :info
                               :timeout nil})))
           (when (and current-team? (:id organization))
             (check-team-sso current-team-id))))))
    ptk/UpdateEvent
    (update [_ state]
      (if (contains? cf/flags :admin-console)
        (let [team-id      (:id team)
              team-name    (:name team)
              organization (:organization team)]
          (d/update-in-when state [:teams team-id]
                            (fn [team]
                              (let [same-organization? (= (:id organization)
                                                          (dm/get-in team [:organization :id]))
                                    organization       (cond-> organization
                                                         same-organization?
                                                         (assoc :restrictions-met
                                                                (dm/get-in team [:organization :restrictions-met])))]
                                (cond-> (cto/apply-organization team organization)
                                  team-name (assoc :name team-name))))))
        state))))

(defn handle-organization-change-sso
  "Handle :organization-change-sso websocket messages on dashboard and workspace.
  Redirects to the organization SSO login when the current team belongs to that organization."
  [{:keys [organization-id]}]
  (ptk/reify ::handle-organization-change-sso
    ptk/WatchEvent
    (watch [_ state _]
      (when (contains? cf/flags :admin-console)
        (let [team-id (:current-team-id state)
              team    (dm/get-in state [:teams team-id])
              team-organization-id (dm/get-in team [:organization :id])]
          (when (= organization-id team-organization-id)
            (check-team-sso team-id)))))))


;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; PROGRESS EVENTS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def noop-fn
  (constantly nil))

(def ^:private schema:progress-params
  [:map {:title "Progress"}
   [:key {:optional true} ::sm/text]
   [:index {:optional true} ::sm/int]
   [:total ::sm/int]
   [:hints
    [:map-of :keyword fn?]]
   [:slow-progress-threshold {:optional true} ::sm/int]])

(def ^:private check-progress-params
  (sm/check-fn schema:progress-params))

(def ^:private schema:progress-update-params
  [:map {:title "ProgressUpdate"}
   [:index ::sm/int]
   [:total ::sm/int]])

(def ^:private check-progress-update-params
  (sm/check-fn schema:progress-update-params))

(defn initialize-progress
  [& {:keys [key index total hints slow-progress-threshold] :as params}]

  (assert (check-progress-params params))

  (ptk/reify ::initialize-progress
    ptk/UpdateEvent
    (update [_ state]
      (update state :progress
              (fn [_]
                (let [hint ((:normal hints noop-fn) params)]
                  {:threshold (or slow-progress-threshold 5000)
                   :key key
                   :last-update (ct/now)
                   :healthy true
                   :visible true
                   :hints hints
                   :progress (d/nilv index 0)
                   :total total
                   :hint hint}))))))

(defn update-progress
  [{:keys [index total] :as params}]

  (assert (check-progress-update-params params))

  (ptk/reify ::update-progress
    ptk/UpdateEvent
    (update [_ state]
      (update state :progress
              (fn [state]
                (let [last-update (get state :last-update)
                      hints       (get state :hints)
                      threshold   (get state :threshold)

                      time-diff   (ct/diff-ms last-update (ct/now))
                      healthy?    (< time-diff threshold)

                      hint        (if healthy?
                                    ((:normal hints noop-fn) params)
                                    ((:slow hints noop-fn) params))]

                  (-> state
                      (assoc :progress index)
                      (assoc :total total)
                      (assoc :last-update (ct/now))
                      (assoc :healthy healthy?)
                      (assoc :hint hint))))))))

(defn toggle-progress-visibility
  []
  (ptk/reify ::toggle-progress-visibility
    ptk/UpdateEvent
    (update [_ state]
      (update state :progress
              (fn [state]
                (update state :visible not))))))

(defn clear-progress
  []
  (ptk/reify ::clear-progress
    ptk/UpdateEvent
    (update [_ state]
      (dissoc state :progress))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; NAVEGATION EVENTS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- resolve-team-id
  "The team a team scoped navigation must carry: the UUID the caller
  passes, the team initialized in the store, the team of the route
  already on screen, or the profile default. A navigation carries a nil
  id only when none of the four exists.

  The route goes before the profile default on purpose: the emitters that
  run from a team screen know the team the user is looking at, and the
  personal team would open their file under another team.

  `team-container*` raises `:not-found :invalid-team-id` for a dashboard
  or workspace route without a valid id, and `:not-found` is not reported
  to the error pipeline, so a navigation that loses the id ends on the
  not-found page without leaving a trace."
  [state team-id]
  (or (when (uuid? team-id) team-id)
      (:current-team-id state)
      (some-> (rt/get-query-param (rt/get-params state) :team-id) uuid/parse*)
      (dm/get-in state [:profile :default-team-id])))

(defn go-to-feedback
  []
  (ptk/reify ::go-to-feedback
    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (rt/nav :settings-feedback {}
                     ::rt/new-window true
                     ::rt/window-name "penpot-feedback")))))

(defn go-to-dashboard-files
  [& {:keys [project-id team-id] :as options}]
  (ptk/reify ::go-to-dashboard-files
    ptk/WatchEvent
    (watch [_ state _]
      (let [profile    (get state :profile)
            team-id    (resolve-team-id state team-id)
            project-id (if (= project-id :default)
                         (:default-project-id profile)
                         project-id)

            params     {:team-id team-id
                        :project-id project-id}]
        (rx/of (rt/nav :dashboard-files params options))))))

(defn go-to-dashboard-search
  [& {:keys [term] :as options}]
  (ptk/reify ::go-to-dashboard-search
    ptk/WatchEvent
    (watch [_ state stream]
      (let [team-id (resolve-team-id state nil)]
        (rx/merge
         (->> (rx/of (rt/nav :dashboard-search
                             {:team-id team-id
                              :search-term term})
                     (modal/hide))
              (rx/observe-on :async))

         (->> stream
              (rx/filter (ptk/type? ::rt/navigated))
              (rx/take 1)
              (rx/map (fn [_]
                        (ptk/event ::dom/focus-element
                                   {:name "search-input"})))))))))

(defn go-to-dashboard-libraries
  [& {:keys [team-id] :as options}]
  (ptk/reify ::go-to-dashboard-libraries
    ptk/WatchEvent
    (watch [_ state _]
      (let [team-id (resolve-team-id state team-id)]
        (rx/of (rt/nav :dashboard-libraries {:team-id team-id}))))))


(defn go-to-dashboard-fonts
  [& {:keys [team-id] :as options}]
  (ptk/reify ::go-to-dashboard-fonts
    ptk/WatchEvent
    (watch [_ state _]
      (let [team-id (resolve-team-id state team-id)]
        (rx/of (rt/nav :dashboard-fonts {:team-id team-id}))))))

(defn go-to-dashboard-recent
  [& {:keys [team-id] :as options}]
  (ptk/reify ::go-to-dashboard-recent
    ptk/WatchEvent
    (watch [_ state _]
      (let [profile (get state :profile)
            team-id (if (= :default team-id)
                      (:default-team-id profile)
                      (resolve-team-id state team-id))
            params  {:team-id team-id}]
        (rx/of (modal/hide)
               (rt/nav :dashboard-recent params options))))))

(defn go-to-dashboard-members
  [& {:as options}]
  (ptk/reify ::go-to-dashboard-members
    ptk/WatchEvent
    (watch [_ state _]
      (let [team-id (resolve-team-id state nil)]
        (rx/of (rt/nav :dashboard-members {:team-id team-id}))))))

(defn go-to-dashboard-invitations
  [& {:as options}]
  (ptk/reify ::go-to-dashboard-invitations
    ptk/WatchEvent
    (watch [_ state _]
      (let [team-id (resolve-team-id state nil)]
        (rx/of (rt/nav :dashboard-invitations {:team-id team-id}))))))

(defn go-to-dashboard-webhooks
  [& {:as options}]
  (ptk/reify ::go-to-dashboard-webhooks
    ptk/WatchEvent
    (watch [_ state _]
      (let [team-id (resolve-team-id state nil)]
        (rx/of (rt/nav :dashboard-webhooks {:team-id team-id}))))))

(defn go-to-dashboard-settings
  [& {:as options}]
  (ptk/reify ::go-to-dashboard-settings
    ptk/WatchEvent
    (watch [_ state _]
      (let [team-id (resolve-team-id state nil)]
        (rx/of (rt/nav :dashboard-settings {:team-id team-id}))))))

(defn go-to-workspace
  [& {:keys [team-id file-id page-id layout] :as options}]
  (ptk/reify ::go-to-workspace
    ptk/WatchEvent
    (watch [_ state _]
      (let [team-id (resolve-team-id state team-id)
            file-id (or file-id (:current-file-id state))
            page-id (or page-id (:current-page-id state)
                        (-> (dsh/lookup-file-data state file-id)
                            (get :pages)
                            (first)))

            params  (-> (rt/get-params state)
                        (assoc :team-id team-id)
                        (assoc :file-id file-id)
                        (assoc :page-id page-id)
                        (update :layout  #(or layout %))
                        (d/without-nils))]
        (rx/of (rt/nav :workspace params options))))))

(defn go-to-viewer
  [& {:keys [file-id page-id section frame-id index] :as options}]
  (ptk/reify ::go-to-viewer
    ptk/WatchEvent
    (watch [_ state _]
      (let [page-id (or page-id (:current-page-id state))
            file-id (or file-id (:current-file-id state))
            section (or section :interactions)
            selected (get-in state [:workspace-local :selected])
            objects  (dsh/lookup-page-objects state file-id page-id)
            frame-id (or frame-id
                         (reduce
                          (fn [_ id]
                            (let [obj (get objects id)]
                              (when (and obj
                                         (= :frame (:type obj)))
                                (reduced (:id obj)))))
                          nil
                          selected))
            params  {:file-id file-id
                     :page-id page-id
                     :section section
                     :frame-id frame-id
                     :index index}
            params  (d/without-nils params)
            name    (dm/str "viewer-" file-id)
            options (merge {::rt/new-window true
                            ::rt/window-name name}
                           options)]
        (rx/of ::dps/force-persist
               (rt/nav :viewer params options))))))

(defn go-to-dashboard-deleted
  [& {:keys [team-id] :as options}]
  (ptk/reify ::go-to-dashboard-deleted
    ptk/WatchEvent
    (watch [_ state _]
      (let [profile (get state :profile)
            team-id (if (= :default team-id)
                      (:default-team-id profile)
                      (resolve-team-id state team-id))
            params  {:team-id team-id}]
        (rx/of (modal/hide)
               (rt/nav :dashboard-deleted params options))))))
