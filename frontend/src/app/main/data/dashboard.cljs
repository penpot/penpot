;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.dashboard
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.features :as cfeat]
   [app.common.files.helpers :as cfh]
   [app.common.logging :as log]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.types.project :refer [valid-project?]]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.constants :as mconst]
   [app.main.data.common :as dcm]
   [app.main.data.event :as ev]
   [app.main.data.fonts :as df]
   [app.main.data.helpers :as dsh]
   [app.main.data.modal :as modal]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as dps]
   [app.main.data.team :as dtm]
   [app.main.data.websocket :as dws]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.util.clipboard :as clipboard]
   [app.util.i18n :as i18n :refer [tr]]
   [app.util.sse :as sse]
   [beicon.v2.core :as rx]
   [clojure.set :as set]
   [cuerdas.core :as str]
   [potok.v2.core :as ptk]))

(log/set-level! :warn)

(defn get-template-name
  "The file name of the `template` of a link, given as a name or as a URL of
  the templates site, without the spaces around it. Nil when it is not a
  `.penpot` file."
  [template]
  (let [template (str/trim template)]
    (when (str/ends-with? template ".penpot")
      (if (str/starts-with? template "http")
        (subs template (count cf/templates-uri))
        template))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Initialization
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(declare fetch-projects)
(declare process-message)

(defn initialize
  [team-id]
  (assert (uuid? team-id) "expected uuid instance for `team-id`")

  (ptk/reify ::initialize
    ptk/WatchEvent
    (watch [_ state stream]
      (let [stopper         (rx/filter (ptk/type? ::finalize) stream)
            profile-id      (:profile-id state)
            organization-id (dm/get-in state [:teams team-id :organization :id])
            initmsg         {:type :subscribe-team :team-id team-id}]

        (->> (rx/merge
              (rx/of (fetch-projects team-id)
                     (df/fetch-fonts team-id)
                     (dws/send initmsg))
              ;; On reconnect, send again the subscription message
              (->> stream
                   (rx/filter (ptk/type? ::dws/opened))
                   (rx/map #(dws/send initmsg)))
              (->> stream
                   (rx/filter (ptk/type? ::dws/message))
                   (rx/map deref)
                   (rx/filter (fn [{:keys [topic] :as msg}]
                                (or (= topic uuid/zero)
                                    (= topic profile-id)
                                    (= topic team-id)
                                    (when (some? organization-id)
                                      (= topic organization-id)))))
                   (rx/map process-message)))

             (rx/take-until stopper))))))

(defn finalize
  [team-id]
  (ptk/data-event ::finalize {:team-id team-id}))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Data Fetching (context aware: current team)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; --- EVENT: fetch-projects

(defn- projects-fetched
  [projects]
  (ptk/reify ::projects-fetched
    ptk/UpdateEvent
    (update [_ state]
      (reduce (fn [state {:keys [id] :as project}]
                ;; Replace completely instead of merge to ensure deleted-at is removed
                (assoc-in state [:projects id] project))
              state
              projects))))

(defn fetch-projects
  [team-id]
  (ptk/reify ::fetch-projects
    ptk/WatchEvent
    (watch [_ _ _]
      (->> (rp/cmd! :get-projects {:team-id team-id})
           (rx/map projects-fetched)))))

;; --- EVENT: search

(def ^:private schema:search-params
  [:map {:closed true}
   [:team-id ::sm/uuid]
   [:search-term [:maybe :string]]])

(def ^:private check-search-params
  (sm/check-fn schema:search-params))

(defn search
  [params]
  (let [params (check-search-params params)]
    (ptk/reify ::search
      ptk/UpdateEvent
      (update [_ state]
        (dissoc state :search-result))

      ptk/WatchEvent
      (watch [_ _ _]
        (->> (rp/cmd! :search-files params)
             (rx/map (fn [result]
                       #(assoc % :search-result result))))))))

;; --- EVENT: recent-files

(defn- recent-files-fetched
  [files]
  (ptk/reify ::recent-files-fetched
    ptk/UpdateEvent
    (update [_ state]
      (let [files (d/index-by :id files)]
        (-> state
            (assoc :recent-files files)
            (update :files d/merge files))))))

(defn fetch-recent-files
  ([] (fetch-recent-files nil))
  ([team-id]
   (ptk/reify ::fetch-recent-files
     ptk/WatchEvent
     (watch [_ state _]
       (when-let [team-id (or team-id (:current-team-id state))]
         (->> (rp/cmd! :get-team-recent-files {:team-id team-id})
              (rx/map recent-files-fetched)))))))

;; --- EVENT: fetch-template-files

(defn builtin-templates-fetched
  [libraries]
  (ptk/reify ::libraries-fetched
    ptk/UpdateEvent
    (update [_ state]
      (assoc state :builtin-templates libraries))))

(defn fetch-builtin-templates
  []
  (ptk/reify ::fetch-builtin-templates
    ptk/WatchEvent
    (watch [_ _ _]
      (->> (rp/cmd! :get-builtin-templates)
           (rx/map builtin-templates-fetched)))))

;; --- EVENT: deleted-files

(defn- deleted-files-fetched
  [files]
  (ptk/reify ::deleted-files-fetched
    ptk/UpdateEvent
    (update [_ state]
      (let [now (ct/now)
            filtered-files (filterv (fn [file]
                                      (let [will-be-deleted-at (:will-be-deleted-at file)]
                                        (or (nil? will-be-deleted-at)
                                            (ct/is-after? will-be-deleted-at now))))
                                    files)
            files (d/index-by :id filtered-files)]
        (-> state
            (assoc :deleted-files files)
            (update :files d/merge files))))))

(defn fetch-deleted-files
  ([] (fetch-deleted-files nil))
  ([team-id]
   (ptk/reify ::fetch-deleted-files
     ptk/WatchEvent
     (watch [_ state _]
       (when-let [team-id (or team-id (:current-team-id state))]
         (->> (rp/cmd! :get-team-deleted-files {:team-id team-id})
              (rx/map deleted-files-fetched)))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Data Selection
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn clear-selected-files
  []
  (ptk/reify ::clear-file-select
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (dissoc :selected-files)
          (dissoc :selected-project)))))

(defn toggle-file-select
  [{:keys [id project-id] :as file}]
  (ptk/reify ::toggle-file-select
    ptk/UpdateEvent
    (update [_ state]
      (let [selected-project-id (get state :selected-project)]
        (if (or (nil? selected-project-id)
                (= selected-project-id project-id))
          (-> state
              (update :selected-files
                      (fn [selected]
                        (let [selected (set selected)]
                          (if (contains? selected id)
                            (disj selected id)
                            (conj selected id)))))
              (assoc :selected-project project-id))
          state)))))

(defn start-edit-file-name
  [file-id]
  (ptk/reify ::start-edit-file-menu
    ptk/UpdateEvent
    (update [_ state]
      (update state :dashboard-local
              assoc :edition true
              :file-id file-id))))

(defn stop-edit-file-name
  []
  (ptk/reify ::stop-edit-file-name
    ptk/UpdateEvent
    (update [_ state]
      (update state :dashboard-local
              assoc :edition false))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Data Modification
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; --- EVENT: create-project

(defn- project-created
  [{:keys [id] :as project}]
  (ptk/reify ::project-created
    IDeref
    (-deref [_] project)

    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (assoc-in [:projects id] project)
          (assoc-in [:dashboard-local :project-for-edit] id)))))

(defn create-project
  []
  (ptk/reify ::create-project
    ptk/WatchEvent
    (watch [_ state _]
      (let [team-id   (:current-team-id state)
            projects  (dsh/lookup-team-projects state team-id)
            unames    (cfh/get-used-names projects)
            base-name (tr "dashboard.new-project-prefix")
            name      (cfh/generate-unique-name base-name unames :immediate-suffix? true)
            team-id   (:current-team-id state)
            params    {:name name
                       :team-id team-id}
            {:keys [on-success on-error]
             :or {on-success identity
                  on-error rx/throw}}
            (meta params)]
        (->> (rp/cmd! :create-project params)
             (rx/tap on-success)
             (rx/map project-created)
             (rx/catch on-error))))))

;; --- EVENT: duplicate-project

(defn project-with-file-count
  "Loads the file count missing from a duplicated project's RPC response."
  [{:keys [id] :as project}]
  (->> (rp/cmd! :get-project-files {:project-id id})
       (rx/map (fn [files]
                 (assoc project :count (count files) :is-pinned false)))))

(defn project-duplicated
  [{:keys [id] :as project}]
  (ptk/reify ::project-duplicated
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:projects id] project))))

(defn duplicate-project
  [{:keys [id name] :as params}]
  (dm/assert! (uuid? id))
  (ptk/reify ::duplicate-project
    ev/Event
    (-data [_]
      {:project-id id
       :name name})

    ptk/WatchEvent
    (watch [_ state _]
      (let [{:keys [on-success on-error]
             :or {on-success identity
                  on-error rx/throw}} (meta params)
            projects (get state :projects)
            unames (cfh/get-used-names projects)
            suffix-fn (fn [copy-count]
                        (str/concat " "
                                    (tr "dashboard.copy-suffix")
                                    (when (> copy-count 1)
                                      (str " " copy-count))))
            new-name (cfh/generate-unique-name name unames :suffix-fn suffix-fn)]
        (->> (rp/cmd! :duplicate-project {:project-id id :name new-name})
             (rx/mapcat project-with-file-count)
             (rx/tap on-success)
             (rx/map project-duplicated)
             (rx/catch on-error))))))

(defn move-project
  [{:keys [id team-id] :as params}]
  (dm/assert! (uuid? id))
  (dm/assert! (uuid? team-id))

  (ptk/reify ::move-project
    ev/Event
    (-data [_]
      {:id id
       :team-id team-id})

    ptk/WatchEvent
    (watch [_ _ _]
      (let [{:keys [on-success on-error]
             :or {on-success identity
                  on-error rx/throw}} (meta params)]

        (->> (rp/cmd! :move-project {:project-id id :team-id team-id})
             (rx/tap on-success)
             (rx/catch on-error))))))

(defn toggle-project-pin
  [{:keys [id is-pinned] :as project}]
  (ptk/reify ::toggle-project-pin
    ptk/UpdateEvent
    (update [_ state]
      (d/update-in-when state [:projects id] assoc :is-pinned (not is-pinned)))

    ptk/WatchEvent
    (watch [_ state _]
      (let [project (get-in state [:projects id])
            params  (select-keys project [:id :is-pinned :team-id])]
        (->> (rp/cmd! :update-project-pin params)
             (rx/ignore))))))

;; --- EVENT: copy-link

(defn copy-link
  "Copy the absolute URL of the route `id` with `params` to the
  clipboard and confirm it with a toast."
  [id params]
  (ptk/reify ::copy-link
    ptk/WatchEvent
    (watch [_ state _]
      (let [url (rt/resolve-uri (:router state) id params)]
        (->> (rx/from (clipboard/to-clipboard url))
             (rx/map (fn [_]
                       (ntf/success (tr "dashboard.success-copy-link"))))
             (rx/catch (fn [cause]
                         (let [message (clipboard/error-message cause)]
                           (when-not message
                             (log/error :hint "unable to copy link" :cause cause))
                           (rx/of (ntf/error (or message (tr "errors.generic"))
                                             {:timeout ntf/default-timeout}))))))))))

;; --- EVENT: rename-project

(defn rename-project
  [{:keys [id name] :as params}]
  (ptk/reify ::rename-project
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (d/update-in-when [:projects id] assoc :name name)
          (update :dashboard-local dissoc :project-for-edit)))

    ptk/WatchEvent
    (watch [_ _ _]
      (let [params (with-meta {:id id :name name} (meta params))]
        (->> (rp/cmd! :rename-project params)
             (rx/ignore))))))

;; --- EVENT: delete-project

(defn delete-project
  [{:keys [id] :as params}]
  (ptk/reify ::delete-project
    ptk/UpdateEvent
    (update [_ state]
      (update state :projects dissoc id))

    ptk/WatchEvent
    (watch [_ _ _]
      (->> (rp/cmd! :delete-project {:id id})
           (rx/ignore)))))

;; --- EVENT: delete-file

(defn file-deleted
  [project-id]
  (ptk/reify ::file-deleted
    ptk/UpdateEvent
    (update [_ state]
      (d/update-in-when state [:projects project-id :count] dec))))

(defn delete-file
  [{:keys [id project-id] :as params}]
  (ptk/reify ::delete-file
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (d/update-when :files dissoc id)
          (d/update-when :shared-files dissoc id)
          (d/update-when :recent-files dissoc id)))

    ptk/WatchEvent
    (watch [_ _ _]
      (->> (rp/cmd! :delete-file {:id id})
           (rx/map (partial file-deleted project-id))))))

;; --- Rename File

(defn rename-file
  [{:keys [id name] :as params}]
  (ptk/reify ::rename-file
    ev/Event
    (-data [_]
      {::ev/origin "dashboard"
       :id id
       :name name})

    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (d/update-in-when [:files id :name] (constantly name))
          (d/update-in-when [:shared-files id :name] (constantly name))
          (d/update-in-when [:recent-files id :name] (constantly name))))

    ptk/WatchEvent
    (watch [_ _ _]
      (let [params (with-meta (select-keys params [:id :name]) (meta params))]
        (->> (rp/cmd! :rename-file params)
             (rx/ignore))))))

;; --- Set File shared

(defn set-file-shared
  [{:keys [id is-shared] :as params}]
  (ptk/reify ::set-file-shared
    ev/Event
    (-data [_]
      {::ev/origin "dashboard"
       :id id
       :shared is-shared})

    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (d/update-in-when [:files id :is-shared] (constantly is-shared))
          (d/update-in-when [:recent-files id :is-shared] (constantly is-shared))
          (cond-> (not is-shared)
            (d/update-when :shared-files dissoc id))))

    ptk/WatchEvent
    (watch [_ _ _]
      (let [mdata  (meta params)
            origin (::ev/origin mdata "dashboard")]
        (rx/concat
         (->> (rp/cmd! :set-file-shared (with-meta {:id id :is-shared is-shared} mdata))
              (rx/ignore))
         (when is-shared
           (->> (rp/cmd! :get-file-summary {:id id})
                (rx/map (fn [summary]
                          (when (-> summary :variants :count pos?)
                            (ev/event (merge {::ev/name "set-file-variants-shared"
                                              ::ev/origin origin}
                                             (select-keys mdata [::ev/context])))))))))))))

(defn set-file-thumbnail
  [file-id thumbnail-id]
  (ptk/reify ::set-file-thumbnail
    ptk/UpdateEvent
    (update [_ state]
      (letfn [(update-search-files [files]
                (->> files
                     (mapv #(cond-> %
                              (= file-id (:id %))
                              (assoc :thumbnail-id thumbnail-id)))))]
        (-> state
            (d/update-in-when [:files file-id] assoc :thumbnail-id thumbnail-id)
            (d/update-in-when [:recent-files file-id] assoc :thumbnail-id thumbnail-id)
            (d/update-in-when [:deleted-files file-id] assoc :thumbnail-id thumbnail-id)
            (d/update-when :dashboard-search-result update-search-files))))))

;; --- EVENT: create-file

(declare file-created)

(defn file-created
  [{:keys [id project-id] :as file}]
  (ptk/reify ::file-created
    IDeref
    (-deref [_] {:file-id id
                 :file-name (:name file)})

    ptk/UpdateEvent
    (update [_ state]
      (let [file (dissoc file :data)]
        (-> state
            (assoc-in [:files id] file)
            (assoc-in [:recent-files id] file)
            (d/update-in-when [:projects project-id :count] inc))))))

(defn create-file
  [{:keys [project-id name] :as params}]
  (dm/assert! (uuid? project-id))

  (ptk/reify ::create-file
    ev/Event
    (-data [_] {:project-id project-id})

    ptk/WatchEvent
    (watch [it state _]
      (let [{:keys [on-success on-error]
             :or {on-success identity
                  on-error rx/throw}}
            (meta params)

            files     (dsh/lookup-team-files state)
            unames    (cfh/get-used-names files)
            base-name (tr "dashboard.new-file-prefix")
            name      (or name
                          (cfh/generate-unique-name base-name unames :immediate-suffix? true))
            features  (-> (get state :features)
                          (set/difference cfeat/frontend-only-features))
            params    (-> params
                          (assoc :name name)
                          (assoc :features features))]

        (->> (rp/cmd! :create-file params)
             (rx/tap on-success)
             (rx/map #(with-meta (file-created %) (meta it)))
             (rx/catch on-error))))))

;; --- EVENT: duplicate-files

;; Longest wait for the pending changes of a file to be saved before copying it.
(def ^:private save-wait-timeout-ms 10000)

(defn- notify-duplicated
  "Tells the user the `n` copies exist. With `unsaved`, warns instead that
  they miss the changes not saved yet."
  [n unsaved]
  (if unsaved
    (ntf/show {:content (tr "dashboard.duplicate-unsaved-changes" (i18n/c n))
               :type :toast
               :level :warning
               :timeout 8000})
    (ntf/success (tr "dashboard.success-duplicate-file" (i18n/c n)))))

(defn- copy-files
  "Copies `files` on the server, then tells the user. A copy that fails
  ends the stream with its error, so nothing is told."
  [files]
  (ptk/reify ::copy-files
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-ids  (into #{} (map :id) files)
            ;; The copies hold the server's data, so what is unsaved now is missing
            unsaved   (dps/unsaved-changes? state file-ids)
            unames    (cfh/get-used-names (get state :files))
            suffix-fn (fn [copy-count]
                        (str/concat " "
                                    (tr "dashboard.copy-suffix")
                                    (when (> copy-count 1)
                                      (str " " copy-count))))]
        (rx/concat
         (->> (rx/from files)
              (rx/merge-map
               (fn [{:keys [id name]}]
                 (let [new-name (cfh/generate-unique-name name unames :suffix-fn suffix-fn)]
                   (->> (rp/cmd! :duplicate-file {:file-id id :name new-name})
                        (rx/map file-created))))))
         (rx/of (notify-duplicated (count files) unsaved)))))))

(defn duplicate-files
  "Sends the pending changes of `files`, copies them and tells the user
  once every copy exists."
  [files]
  (dm/assert! (every? (comp uuid? :id) files))
  (dm/assert! (every? (comp string? :name) files))
  (ptk/reify ::duplicate-files
    ptk/WatchEvent
    (watch [_ _ _]
      ;; The copy is made from the server's data: send the pending changes first.
      (rx/concat
       (dps/force-persist-files-and-wait (into #{} (map :id) files) save-wait-timeout-ms)
       (rx/of (copy-files files))))))

;; --- EVENT: move-files

(defn move-files
  [{:keys [ids project-id origin-project team-id source-team-id] :as params}]
  (assert (uuid? project-id))
  (assert (sm/check-set-of-uuid ids))

  (ptk/reify ::move-files
    ev/Event
    (-data [_]
      {:num-files (count ids)
       :project-id project-id
       :team-id team-id
       :source-team-id source-team-id
       :dest-team-id team-id})

    ptk/UpdateEvent
    (update [_ state]
      (let [origin-project (or origin-project
                               (get-in state [:files (first ids) :project-id]))
            update-project (fn [project delta op]
                             (-> project
                                 (update :count #(op % (count ids)))
                                 (assoc :modified-at (ct/in-future {:milliseconds delta}))))]
        (-> state
            (d/update-in-when [:projects origin-project] update-project 0 -)
            (d/update-in-when [:projects project-id] update-project 10 +))))

    ptk/WatchEvent
    (watch [_ _ _]
      (let [{:keys [on-success on-error]
             :or {on-success identity
                  on-error rx/throw}} (meta params)]
        (->> (rp/cmd! :move-files {:ids ids :project-id project-id})
             (rx/tap on-success)
             (rx/catch on-error))))))

(defn move-selected-files
  "Move the files currently selected in the dashboard to `project-id`.

  The destination project id travels in `params`; the callbacks
  (`:on-success` and `:on-error`) travel in its metadata. The selection,
  origin project and known team ids are read from the store snapshot that
  Potok passes to the watch, so a drag that ends before the next React render
  still uses the current state. Do nothing when there is no selection, the origin is
  unknown or the destination is the origin: `move-files` updates projects
  optimistically even with an empty id set."
  [{:keys [project-id] :as params}]
  (ptk/reify ::move-selected-files
    ptk/WatchEvent
    (watch [_ state _]
      (let [ids            (set (get state :selected-files))
            origin-project (:selected-project state)
            team-id        (get-in state [:projects project-id :team-id])
            source-team-id (get-in state [:projects origin-project :team-id])]
        (if (and (seq ids)
                 (some? origin-project)
                 (not= origin-project project-id))
          (rx/of (move-files (with-meta (cond-> {:ids ids
                                                 :project-id project-id
                                                 :origin-project origin-project}
                                          (uuid? team-id) (assoc :team-id team-id)
                                          (uuid? source-team-id) (assoc :source-team-id source-team-id))
                               (meta params))))
          (rx/empty))))))

;; --- EVENT: clone-template

(defn clone-template
  [{:keys [template-id project-id] :as params}]
  (ptk/reify ::clone-template
    ev/Event
    (-data [_]
      {:template-id template-id})

    ptk/WatchEvent
    (watch [_ state _]
      (let [{:keys [on-success on-error]
             :or {on-success identity
                  on-error rx/throw}} (meta params)
            project-id (or project-id (:current-project-id state))]
        (->> (rp/cmd! ::sse/clone-template {:project-id project-id
                                            :template-id template-id})
             (rx/tap (fn [event]
                       (let [payload (sse/get-payload event)
                             type    (sse/get-type event)]
                         (if (= type "progress")
                           (log/dbg :hint "clone-template: progress" :section (:section payload) :name (:name payload))
                           (log/dbg :hint "clone-template: end")))))

             (rx/filter sse/end-of-stream?)
             (rx/map sse/get-payload)
             (rx/tap on-success)
             (rx/catch on-error))))))

(defn create-element
  []
  (ptk/reify ::create-element
    ptk/WatchEvent
    (watch [_ state _]
      (let [team-id       (:current-team-id state)
            route         (:route state)
            pparams       (:path-params route)
            in-project?   (contains? pparams :project-id)
            name          (if in-project?
                            (let [files  (dsh/lookup-team-files state team-id)
                                  unames (cfh/get-used-names files)]
                              (cfh/generate-unique-name (tr "dashboard.new-file-prefix") unames :immediate-suffix? true))
                            (let [projects (dsh/lookup-team-projects  state team-id)
                                  unames   (cfh/get-used-names projects)]
                              (cfh/generate-unique-name (tr "dashboard.new-project-prefix") unames :immediate-suffix? true)))
            params        (if in-project?
                            {:project-id (:project-id pparams)
                             :name name}
                            {:name name
                             :team-id team-id})
            action-name   (if in-project? :create-file :create-project)
            action        (if in-project? file-created project-created)
            can-edit?     (dm/get-in state [:teams team-id :permissions :can-edit])]

        (when can-edit?
          (->> (rp/cmd! action-name params)
               (rx/map action)))))))

(defn open-selected-file
  []
  (ptk/reify ::open-selected-file
    ptk/WatchEvent
    (watch [_ state _]
      (let [files (get state :selected-files)]
        (if (= 1 (count files))
          (rx/of (dcm/go-to-workspace :file-id (first files)))
          (rx/empty))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Notifications
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- handle-change-team-role
  [{:keys [team-id] :as params}]
  (ptk/reify ::handle-change-team-role
    ptk/WatchEvent
    (watch [_ state _]
      (rx/concat
       (rx/of (dcm/change-team-role params)
              (modal/hide))
       ;; The open members list shows the old role (and, after an
       ;; ownership transfer, the old owner) until it is fetched again
       (when (= team-id (:current-team-id state))
         (rx/of (dtm/fetch-members team-id)))))))

(defn- handle-organization-member-role-change
  "Handle :organization-member-role-change websocket messages: the
  organization owner changed a member between Editor and Viewer, so the
  role selectors of the current team lock or unlock. The message comes on
  the organization topic, which the dashboard only follows for a team of
  that organization."
  []
  (ptk/reify ::handle-organization-member-role-change
    ptk/WatchEvent
    (watch [_ state _]
      (let [team-id (:current-team-id state)
            admin?  (dm/get-in state [:teams team-id :permissions :is-admin])]
        (rx/concat
         (rx/of (dtm/fetch-members team-id))
         ;; The pending invitations are an admin only list
         (when admin?
           (rx/of (dtm/fetch-invitations))))))))

(defn- handle-user-organization-change
  "Handle :user-organization-change websocket messages.
  `organization-id`, `organization-name` and `notification` come from the
  server-published message (see backend app.rpc.notifications/
  notify-user-organization-change); `notification` is a translation key
  resolved here, dynamic by design."
  [{:keys [organization-id organization-name notification]}]
  (ptk/reify ::handle-user-organization-change
    ptk/WatchEvent
    (watch [_ state _]
      (when (and notification (contains? cf/flags :admin-console))
        (let [team-id (:current-team-id state)
              team    (dm/get-in state [:teams team-id])]
          ;; Execution time translation strings (keys sent by the backend):
          ;;   (tr "dashboard.user-no-longer-belong-organization")
          ;; notification is a server-provided key, dynamic by design
          #_{:clj-kondo/ignore [:penpot/tr-dynamic]}
          (rx/of (ntf/show {:content (tr notification organization-name)
                            :type :toast
                            :level :info
                            :timeout nil})
                 (dtm/fetch-teams)
                 ;; When the user is currently on a team of the organization
                 (when (= organization-id (dm/get-in team [:organization :id]))
                   (dcm/go-to-dashboard-recent {:team-id :default}))))))))


(defn- handle-organization-deleted
  [{:keys [organization-id organization-name teams deleted-teams]}]
  (ptk/reify ::handle-organization-deleted
    ptk/WatchEvent
    (watch [_ state _]
      (when (contains? cf/flags :admin-console)
        (let [team-id        (:current-team-id state)
              current-team   (dm/get-in state [:teams team-id])
              current-organization-id (dm/get-in current-team [:organization :id])
              teams-set      (set teams)
              notify?        (contains? teams-set team-id)
              fetch?         (some (:teams state) teams)
              go-to-default? (or (some #{team-id} deleted-teams)
                                 (= organization-id current-organization-id))]
          (rx/concat
           (when go-to-default? ;; If the user is currently on one of the deleted teams
             (rx/of (dcm/go-to-dashboard-recent {:team-id :default})))

           (when notify? ;; If the user is currently on one of the organization teams
             (rx/of (ntf/show {:content (tr "dashboard.organization-deleted" organization-name)
                               :type :toast
                               :level :info
                               :timeout nil})))
           (when fetch? ;; If the user belonged to the organization
             (rx/of (dtm/fetch-teams)))))))))

(defn- process-message
  [{:keys [type] :as msg}]
  (case type
    :notification            (dcm/handle-notification msg)
    :team-role-change        (handle-change-team-role msg)
    :team-permissions-change (dcm/change-team-permissions msg)
    :team-membership-change  (dcm/team-membership-change msg)
    :team-organization-change         (dcm/handle-change-team-organization msg)
    :user-organization-change         (handle-user-organization-change msg)
    :organization-deleted    (handle-organization-deleted msg)
    :organization-change-sso (dcm/handle-organization-change-sso msg)
    :organization-member-role-change (handle-organization-member-role-change)
    nil))


;; --- Delete files immediately

(defn- delete-files
  "Deletes the files `ids` forever, and the trashed projects
  `project-ids` with them."
  [{:keys [team-id ids project-ids on-success on-error]}]
  (assert (uuid? team-id))
  (assert (set? ids))
  (assert (every? uuid? ids))
  (assert (every? uuid? project-ids))
  (assert (fn? on-success))
  (assert (fn? on-error))

  (ptk/reify ::delete-files
    ptk/WatchEvent
    (watch [_ _ _]
      (let [progress-hint #(tr "dashboard.progress-notification.deleting-files")
            slow-hint     #(tr "dashboard.progress-notification.slow-delete")
            params        (cond-> {:team-id team-id :ids ids}
                            (seq project-ids) (assoc :project-ids (set project-ids)))
            stream        (->> (rp/cmd! ::sse/permanently-delete-team-files params)
                               (rx/share))]
        (rx/merge
         (rx/of (dcm/initialize-progress
                 {:slow-progress-threshold
                  mconst/default-slow-progress-threshold
                  :total (count ids)
                  :hints {:normal progress-hint
                          :slow slow-hint}}))

         (->> stream
              (rx/filter sse/progress?)
              (rx/mapcat (fn [event]
                           (if-let [payload (sse/get-payload event)]
                             (let [{:keys [index total]} payload]
                               (if (and index total)
                                 (rx/of (dcm/update-progress {:index index :total total}))
                                 (rx/empty)))
                             (rx/empty))))
              (rx/catch rx/empty))

         (->> stream
              (rx/filter sse/end-of-stream?)
              (rx/map sse/get-payload)
              (rx/merge-map (fn [_]
                              (rx/concat
                               (rx/of (dcm/clear-progress)
                                      (fetch-projects team-id)
                                      (fetch-deleted-files team-id)
                                      (fetch-projects team-id))
                               (on-success))))

              (rx/catch (fn [error]
                          (rx/concat
                           (rx/of (dcm/clear-progress))
                           (on-error error))))))))))

(defn delete-files-immediately
  [{:keys [team-id ids project-ids] :as params}]
  (assert (uuid? team-id))
  (assert (set? ids))
  (assert (every? uuid? ids))
  (assert (every? uuid? project-ids))

  (ptk/reify ::delete-files-immediately
    ptk/WatchEvent
    (watch [_ state _]
      (let [deleted-files
            (get state :deleted-files)

            on-success
            (fn []
              (if (= 1 (count ids))
                (let [fname (get-in deleted-files [(first ids) :name])]
                  (rx/of (ntf/success (tr "dashboard.delete-success-notification" fname))))
                (rx/of (ntf/success (tr "dashboard.delete-files-success-notification" (count ids))))))

            on-error
            #(rx/of (ntf/error (tr "dashboard.errors.error-on-delete-files")))]

        (rx/of (ev/event
                {::ev/name "delete-files"
                 ::ev/origin "dashboard:trash"
                 :team-id team-id
                 :num-files (count ids)})
               (delete-files
                {:team-id team-id
                 :ids ids
                 :project-ids project-ids
                 :on-success on-success
                 :on-error on-error}))))))


(defn delete-project-immediately
  [{:keys [team-id id name] :as project}]
  (assert (valid-project? project))

  (ptk/reify ::delete-project-immediately
    ptk/WatchEvent
    (watch [_ state _]
      (let [ids
            (reduce-kv (fn [acc file-id file]
                         (if (= (:project-id file) id)
                           (conj acc file-id)
                           acc))
                       #{}
                       (get state :deleted-files))

            on-success
            #(rx/of (ntf/success (tr "dashboard.delete-success-notification" name)))

            on-error
            #(rx/of (ntf/error (tr "dashboard.errors.error-on-delete-project" name)))]

        (rx/of (ev/event
                {::ev/name "delete-files"
                 ::ev/origin "dashboard:trash"
                 :team-id team-id
                 :project-id id
                 :num-files (count ids)})
               (delete-files
                {:team-id team-id
                 :ids ids
                 :project-ids #{id}
                 :on-success on-success
                 :on-error on-error}))))))


;; --- Restore deleted files immediately


(defn- get-projects-for-restore
  [team-id]
  (rp/cmd! :get-projects (with-meta {:team-id team-id} {::rp/cache "no-store"})))

(defn- refresh-restore-projects
  [team-id]
  (->> (get-projects-for-restore team-id)
       (rx/map projects-fetched)
       (rx/catch (fn [cause]
                   (log/warn :hint "unable to refresh projects after restore"
                             :team-id (str team-id)
                             :cause cause)
                   (rx/empty)))))

(defn- refresh-restore-deleted-files
  [team-id]
  (->> (rp/cmd! :get-team-deleted-files {:team-id team-id})
       (rx/map deleted-files-fetched)
       (rx/catch (fn [cause]
                   (log/warn :hint "unable to refresh deleted files after restore"
                             :team-id (str team-id)
                             :cause cause)
                   (rx/empty)))))

(defn- restore-project-status
  [team-id project-id restored-ids on-success on-error]
  (let [unconfirmed #(rx/of (ntf/warn (tr "dashboard.restore-project-status-unconfirmed")))]
    (->> (get-projects-for-restore team-id)
         (rx/catch (fn [cause]
                     (log/warn :hint "unable to confirm restored project status"
                               :team-id (str team-id)
                               :project-id (str project-id)
                               :cause cause)
                     (rx/of ::unconfirmed)))
         (rx/mapcat
          (fn [projects]
            (if (= ::unconfirmed projects)
              (unconfirmed)
              (let [project  (some #(when (= project-id (:id %)) %) projects)
                    installed (rx/of (projects-fetched projects))]
                (cond
                  (nil? project)
                  (rx/concat installed (unconfirmed))

                  (some? (:deleted-at project))
                  (rx/concat installed (on-error))

                  :else
                  (rx/concat installed (on-success restored-ids))))))))))

(defn- restore-files
  [{:keys [team-id ids on-success on-error project-id]}]
  (assert (uuid? team-id))
  (assert (set? ids))
  (assert (every? uuid? ids))
  (assert (fn? on-success))
  (assert (fn? on-error))

  (ptk/reify ::restore-files
    ptk/WatchEvent
    (watch [_ _ _]
      (let [progress-hint #(tr "dashboard.progress-notification.restoring-files")
            slow-hint     #(tr "dashboard.progress-notification.slow-restore")]

        (rx/merge
         (rx/of (dcm/initialize-progress
                 {:slow-progress-threshold
                  mconst/default-slow-progress-threshold
                  :total (count ids)
                  :hints {:normal progress-hint
                          :slow slow-hint}}))

         (let [stream (->> (rp/cmd! ::sse/restore-deleted-team-files {:team-id team-id :ids ids})
                           (rx/share))]

           (rx/merge
            (->> stream
                 (rx/filter sse/progress?)
                 (rx/mapcat (fn [event]
                              (if-let [payload (sse/get-payload event)]
                                (let [{:keys [index total]} payload]
                                  (if (and index total)
                                    (rx/of (dcm/update-progress {:index index :total total}))
                                    (rx/empty)))
                                (rx/empty))))
                 (rx/catch rx/empty))

            (->> stream
                 (rx/filter sse/end-of-stream?)
                 (rx/map sse/get-payload)
                 (rx/mapcat (fn [restored-ids]
                              (rx/merge
                               (rx/of (dcm/clear-progress))
                               (refresh-restore-deleted-files team-id)
                               (if (and project-id (empty? restored-ids))
                                 (restore-project-status team-id project-id restored-ids
                                                         on-success on-error)
                                 (rx/merge
                                  (refresh-restore-projects team-id)
                                  (if (seq restored-ids)
                                    (on-success restored-ids)
                                    (on-error)))))))
                 (rx/catch (fn [_]
                             (rx/concat
                              (rx/of (dcm/clear-progress))
                              (on-error))))))))))))

(defn restore-files-immediately
  [{:keys [team-id ids]}]
  (assert (uuid? team-id))
  (assert (set? ids))

  (ptk/reify ::restore-files-immediately
    ptk/WatchEvent
    (watch [_ state _]
      (let [deleted-files
            (get state :deleted-files)

            on-success
            (fn [restored-ids]
              (let [restored-count (count restored-ids)]
                (if (= 1 restored-count)
                  (let [fname (get-in deleted-files [(first restored-ids) :name])]
                    (rx/of (ntf/success (tr "dashboard.restore-success-notification" fname))))
                  (rx/of (ntf/success (tr "dashboard.restore-files-success-notification" restored-count))))))

            on-error
            (fn []
              (if (= 1 (count ids))
                (let [fname (get-in deleted-files [(first ids) :name])]
                  (rx/of (ntf/error (tr "dashboard.errors.error-on-restore-file" fname))))
                (rx/of (ntf/error (tr "dashboard.errors.error-on-restore-files")))))]

        (rx/of (ev/event
                {::ev/name "restore-files"
                 ::ev/origin "dashboard:trash"
                 :team-id team-id
                 :num-files (count ids)})
               (restore-files
                {:team-id team-id
                 :ids ids
                 :on-success on-success
                 :on-error on-error}))))))

(defn restore-project-immediately
  [{:keys [team-id id name] :as project}]
  (assert (valid-project? project))

  (ptk/reify ::restore-project-immediately
    ptk/WatchEvent
    (watch [_ state _]
      (let [ids
            (reduce-kv (fn [acc file-id file]
                         (if (= (:project-id file) id)
                           (conj acc file-id)
                           acc))
                       #{}
                       (get state :deleted-files))

            on-success
            (fn [_]
              (rx/of (ntf/success (tr "dashboard.restore-success-notification" name))))

            on-error
            #(rx/of (ntf/error (tr "dashboard.errors.error-on-restoring-project" name)))]

        (rx/of (ev/event
                {::ev/name "restore-files"
                 ::ev/origin "dashboard:trash"
                 :team-id team-id
                 :project-id id
                 :num-files (count ids)})
               (restore-files
                {:team-id team-id
                 :project-id id
                 :ids ids
                 :on-success on-success
                 :on-error on-error}))))))
