;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.versions
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.logging :as log]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.event :as ev]
   [app.main.data.helpers :as dsh]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as dwp]
   [app.main.data.persistence.lock :as plk]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.edition :as dwe]
   [app.main.data.workspace.pages :as dwpg]
   [app.main.data.workspace.reflow :as wrf]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.tokens.correction :as-alias dwtc]
   [app.main.data.workspace.pending-pages :as dwpp]
   [app.main.features :as features]
   [app.main.refs :as refs]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.util.i18n :refer [tr]]
   [beicon.v2.core :as rx]
   [beicon.v2.operators :as rxo]
   [cuerdas.core :as str]
   [potok.v2.core :as ptk]))

(defn repair-snapshot?
  "True when `snapshot` is a historical copy taken before an automatic repair."
  [{:keys [label]}]
  (and (string? label)
       (str/starts-with? label "internal/repair/")))

(defonce default-state
  {:status :loading
   :data nil
   :editing nil
   :menu nil})

(declare fetch-versions)

(defn init-versions-state
  []
  (ptk/reify ::init-versions-state
    ptk/UpdateEvent
    (update [_ state]
      (update state :workspace-versions
              #(merge default-state (select-keys % [:backup :preview :restore :restore-read :plugin-restore]))))

    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (fetch-versions)))))

(defn update-versions-state
  [version-state]
  (ptk/reify ::update-versions-state
    ptk/UpdateEvent
    (update [_ state]
      (update state :workspace-versions merge version-state))))

(defn open-menu
  "Record `id` as the open menu of the History panel, so the panel
  knows that the next Escape belongs to the menu."
  [id]
  (ptk/reify ::open-menu
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:workspace-versions :menu] id))))

(defn close-menu
  "Forget the open menu `id`. Leaves the state alone when another menu
  is open already: opening a menu closes the previous one, and the two
  events can arrive in any order."
  [id]
  (ptk/reify ::close-menu
    ptk/UpdateEvent
    (update [_ state]
      (if (= id (dm/get-in state [:workspace-versions :menu]))
        (assoc-in state [:workspace-versions :menu] nil)
        state))))

(defn fetch-versions
  []
  (ptk/reify ::fetch-versions
    ptk/WatchEvent
    (watch [_ state _]
      (when-let [file-id (:current-file-id state)]
        (->> (rp/cmd! :get-file-snapshots {:file-id file-id})
             (rx/map #(update-versions-state {:status :loaded :data %})))))))

(defn- get-opening
  [state]
  (select-keys state [:current-file-id :workspace-load-id]))

(defn- request-file-snapshot
  [file-id label]
  (rp/cmd! :create-file-snapshot {:file-id file-id :label label}))

(defn- refresh-existing-version
  [opening history]
  (ptk/reify ::refresh-existing-version
    ptk/UpdateEvent
    (update [_ state]
      (if (= opening (get-opening state))
        (update state :workspace-versions assoc :status :loaded :data history)
        state))

    ptk/WatchEvent
    (watch [_ state _]
      (when (and (= opening (get-opening state))
                 (not (dwp/visible-rejection-or-repair? (:notification state))))
        (rx/of (ntf/info (tr "workspace.versions.create-existing")))))))

(defn- reveal-saved-version
  [opening id entry history]
  (ptk/reify ::reveal-saved-version
    ptk/WatchEvent
    (watch [_ state _]
      (when (= opening (get-opening state))
        (let [filter (get-in state [:workspace-versions :filter])]
          (rx/of (update-versions-state {:status :loaded
                                         :data history
                                         :filter (when (= filter (:profile-id entry)) filter)
                                         :reveal (:id entry)
                                         :editing id})
                 (dw/toggle-layout-flag :document-history :force? true)))))))

(defn- apply-saved-version
  [opening {:keys [id snapshot-result] :as snapshot} history]
  (let [listed  (d/seek #(= id (:id %)) history)
        ;; An older version can be absent from the capped listing.
        entry   (or listed (when snapshot-result (dissoc snapshot :snapshot-result)))
        history (if (and entry (not listed)) (conj history entry) history)]
    (if (= :existing snapshot-result)
      (refresh-existing-version opening history)
      (reveal-saved-version opening id entry history))))

(defn create-version
  []
  (ptk/reify ::create-version
    ptk/WatchEvent
    (watch [_ state _]
      (let [label   (ct/format-inst (ct/now) :localized-date)
            file-id (:current-file-id state)
            opening (get-opening state)]

        ;; Do not save a version that omits pending changes.
        (rx/concat
         (rx/of ::dwp/force-persist
                (ev/event {::ev/name "create-version"}))

         (->> (dwp/wait-persisted-or-error)
              (rx/mapcat #(request-file-snapshot file-id label))
              (rx/mapcat
               (fn [snapshot]
                 (->> (rp/cmd! :get-file-snapshots {:file-id file-id})
                      (rx/map #(apply-saved-version opening snapshot %)))))
              (rx/catch
               (fn [cause]
                 (let [{:keys [type code]} (ex-data cause)]
                   (cond
                     (= :persistence type)
                     (rx/of (ntf/warn (tr "workspace.versions.create-failed-unsaved")))

                     (= :snapshot-version-conflict code)
                     (rx/of (ntf/warn (tr "workspace.versions.create-conflict")))

                     :else
                     (rx/throw cause)))))))))))

(defn rename-version
  [id label]
  (assert (uuid? id) "expected valid uuid for `id`")
  (assert (sm/valid-text? label) "expected not empty string for `label`")

  (ptk/reify ::rename-version
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id (:current-file-id state)]
        (rx/merge
         (rx/of (update-versions-state {:editing nil})
                (ev/event {::ev/name "rename-version"
                           :file-id file-id}))
         (->> (rp/cmd! :update-file-snapshot {:id id :file-id file-id :label label})
              (rx/map fetch-versions)))))))

(defn- get-active-session
  [state kind]
  (let [session (get-in state [:workspace-versions kind])]
    (when (= (get-opening state) (:opening session))
      session)))

(defn get-version-controls
  [state]
  (if-let [restore (dch/get-active-restore state)]
    (cond-> restore
      (= :draining (:phase restore)) (assoc :phase :restoring))
    (get-active-session state :preview)))

(defn- active-session?
  [state kind token]
  (and (some? token) (= token (:token (get-active-session state kind)))))

(defn- workspace-replacement
  [stream]
  (rx/filter #(or (ptk/type? ::dw/finalize-workspace %)
                  (ptk/type? ::dw/initialize-workspace %))
             stream))

(defn- get-read-only-before-preview
  [state]
  (cond
    (dm/get-in state [:workspace-global :persistence-lock])
    (dm/get-in state [:workspace-global :persistence-lock :read-only?])

    (dm/get-in state [:render-state :lost])
    (dm/get-in state [:render-state :pre-context-lost-read-only?])

    :else
    (dm/get-in state [:workspace-global :read-only?])))

(defn- initialize-version
  [opening token replaced confirmation-id]
  (let [restore-read {:opening opening :token token :replaced replaced :id confirmation-id}
        started      (volatile! false)]
    (ptk/reify ::initialize-version
      IDeref
      (-deref [_] restore-read)

      ptk/UpdateEvent
      (update [_ state]
        (if (and (= opening (get-opening state))
                 (or (nil? token)
                     (and (active-session? state :restore token)
                          (= :restoring (:phase (dch/get-active-restore state))))))
          (do
            (vreset! started true)
            (if token
              (-> state
                  (assoc-in [:workspace-versions :restore-read] restore-read)
                  (assoc-in [:workspace-versions :restore :phase] :loading))
              (assoc-in state [:workspace-versions :plugin-restore] restore-read)))
          state))

      ptk/WatchEvent
      (watch [_ state _]
        (when @started
          (rx/of (if token
                   (dw/initialize-file (:current-team-id state) (:current-file-id state) restore-read)
                   (dw/resume-plugin-restore))))))))

(defn delete-version
  [id]
  (assert (uuid? id) "expected valid uuid for `id`")

  (ptk/reify ::delete-version
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id (:current-file-id state)]
        (->> (rp/cmd! :delete-file-snapshot {:id id :file-id file-id})
             (rx/map fetch-versions))))))

(defn pin-version
  [id]
  (assert (uuid? id) "expected valid uuid for `id`")
  (ptk/reify ::pin-version
    ptk/WatchEvent
    (watch [_ state _]
      (when-let [version (->> (dm/get-in state [:workspace-versions :data])
                              (d/seek #(= (:id %) id)))]
        (let [file-id (:current-file-id state)
              params  {:id      id
                       :file-id file-id
                       :label   (ct/format-inst (:created-at version) :localized-date)}]

          (->> (rp/cmd! :update-file-snapshot params)
               (rx/mapcat (fn [_]
                            (rx/of (update-versions-state {:editing id})
                                   (fetch-versions)
                                   (ev/event {::ev/name "pin-version"}))))))))))

(defn lock-version
  [id]
  (assert (uuid? id) "expected valid uuid for `id`")
  (ptk/reify ::lock-version
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id (:current-file-id state)]
        (->> (rp/cmd! :lock-file-snapshot {:id id :file-id file-id})
             (rx/map fetch-versions))))))

(defn unlock-version
  [id]
  (assert (uuid? id) "expected valid uuid for `id`")
  (ptk/reify ::unlock-version
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id (:current-file-id state)]
        (->> (rp/cmd! :unlock-file-snapshot {:id id :file-id file-id})
             (rx/map fetch-versions))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; RESTORE VERSION EVENTS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- exit-preview-cleanup
  "Restore the backed-up live file data and clear the preview flags."
  []
  (ptk/reify ::exit-preview-cleanup
    ptk/UpdateEvent
    (update [_ state]
      (let [backup       (dm/get-in state [:workspace-versions :backup])
            restore-read (dm/get-in state [:workspace-versions :restore-read])]
        (cond-> (-> (dw/clear-version-preview state)
                    (update :files assoc (:id backup) backup))
          (and restore-read (nil? (:token restore-read)))
          (assoc-in [:workspace-versions :restore-read] restore-read))))))

(defn exit-preview
  "Exit from preview mode and reload the live file data.

  No-op when there is no preview to exit (no backup stored), so it is
  safe to call from the restore dialog dismiss action even when the
  restore was triggered directly without entering preview first."
  ([] (exit-preview nil))
  ([token]
   (ptk/reify ::exit-preview
     ptk/WatchEvent
     (watch [_ state _]
       (let [file-id (:current-file-id state)
             page-id (:current-page-id state)
             backup  (dm/get-in state [:workspace-versions :backup])]
         (when (and backup
                    (= file-id (:id backup))
                    (or (nil? token)
                        (and (active-session? state :preview token)
                             (nil? (get-active-session state :restore)))))
           (rx/concat
            (rx/of (exit-preview-cleanup))
            (when page-id (rx/of (dwpg/initialize-page file-id page-id)))
            (rx/of (dwp/finish-preview-effects file-id)))))))))

(defn- close-restore
  [token phases]
  (let [closed (volatile! false)]
    (ptk/reify ::close-restore
      ptk/UpdateEvent
      (update [_ state]
        (if (and (active-session? state :restore token)
                 (contains? phases (:phase (dch/get-active-restore state))))
          (do
            (vreset! closed true)
            (update state :workspace-versions dissoc :restore))
          state))

      ptk/WatchEvent
      (watch [_ state _]
        (when @closed
          (rx/concat
           (when-let [preview (get-active-session state :preview)]
             (rx/of (exit-preview (:token preview))))
           ;; A confirmation dialog was not blocking a plugin GET.
           (when (and (not (contains? phases :confirm-restore))
                      (get-in state [:workspace-versions :plugin-restore]))
             (rx/of (dw/resume-plugin-restore)))))))))

(defn cancel-restore
  [token]
  (close-restore token #{:confirm-restore}))

(defn- shape-buffer-pending?
  [state]
  (or (::dwsh/update-shapes-buffer state) (::dwsh/update-shapes-buffer-event state)))

(defn- wait-restore-drain
  []
  (->> (rx/merge
        (rx/from-atom refs/persistence {:emit-current-value? true})
        (->> (rx/from-atom st/state)
             (rx/map shape-buffer-pending?)
             (rx/pipe (rxo/distinct-contiguous)))
        (wrf/pending-s))
       ;; The force signal and reflow completion can enqueue more commits.
       ;; Sample after Potok has dispatched those events to persistence.
       (rx/debounce 0)
       (rx/filter (fn [_]
                    (let [persistence @refs/persistence]
                      (or (= :error (:status persistence))
                          (and (not (wrf/pending?))
                               (not (shape-buffer-pending? @st/state))
                               (dwp/terminal-status? persistence))))))
       (rx/take 1)
       (rx/mapcat #(dwp/wait-persisted-or-error nil))
       (rx/timeout (* 2 60 1000)
                   (rx/throw (ex-info "Timed out waiting for changes to be saved"
                                      {:type :persistence :code :save-timeout})))))

(defn- perform-restore
  [id token]
  (let [started (volatile! false)]
    (ptk/reify ::perform-restore
      ptk/UpdateEvent
      (update [_ state]
        (if (and (active-session? state :restore token)
                 (= :draining (:phase (dch/get-active-restore state))))
          (do
            (vreset! started true)
            (assoc-in state [:workspace-versions :restore :phase] :restoring))
          state))

      ptk/WatchEvent
      (watch [_ state stream]
        (when @started
          (let [opening  (get-opening state)
                file-id  (:current-file-id state)
                replaced (select-keys (dw/get-live-file-for-restore state) [:revn :vern])]
            (->> (rx/defer #(rp/cmd! :restore-file-snapshot {:file-id file-id :id id}))
                 (rx/map (fn [_] (initialize-version opening token replaced (uuid/next))))
                 (rx/catch (fn [cause]
                             (rx/concat (rx/of (close-restore token #{:restoring}))
                                        (rx/throw cause))))
                 (rx/take-until (workspace-replacement stream)))))))))

(defn- restore-version
  [id token]
  (assert (uuid? id) "expected valid uuid for `id`")
  (let [accepted (volatile! false)]
    (ptk/reify ::restore-version
      ptk/UpdateEvent
      (update [_ state]
        (if (and (active-session? state :restore token)
                 (= :confirm-restore (:phase (dch/get-active-restore state))))
          (do
            (vreset! accepted true)
            (assoc-in state [:workspace-versions :restore :phase] :draining))
          state))

      ptk/WatchEvent
      (watch [_ _ stream]
        (when @accepted
          (->> (rx/concat
                (rx/of (ptk/data-event ::plk/cancel-gestures)
                       :interrupt
                       (dwe/clear-edition-mode)
                       ::dwp/force-persist
                       (dw/remove-layout-flag :document-history))
                (->> (rx/defer wait-restore-drain)
                     (rx/map #(perform-restore id token))
                     (rx/catch (fn [cause]
                                 (rx/concat (rx/of (close-restore token #{:draining}))
                                            (rx/throw cause))))))
               (rx/take-until (workspace-replacement stream))))))))

(defn confirm-restore
  [token]
  (ptk/reify ::confirm-restore
    ptk/WatchEvent
    (watch [_ state _]
      (let [restore (get-active-session state :restore)]
        (when (and (= token (:token restore)) (= :confirm-restore (:phase restore)))
          (rx/of (restore-version (:snapshot-id restore) token)))))))

(defn enter-restore
  ([id] (enter-restore id nil))
  ([id preview-token]
   (assert (uuid? id) "expected valid uuid for `id`")
   (ptk/reify ::enter-restore
     ptk/UpdateEvent
     (update [_ state]
       (if (and (:current-file-id state)
                (nil? (get-active-session state :restore))
                (or (nil? preview-token) (active-session? state :preview preview-token)))
         (assoc-in state [:workspace-versions :restore]
                   {:opening (get-opening state)
                    :phase :confirm-restore
                    :snapshot-id id
                    :token (uuid/next)})
         state)))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; PREVIEW VERSION EVENTS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- apply-snapshot
  "Swap the file data in app state with the provided snapshot-file
  response. Used by the version preview feature to show historical
  file content without modifying the database"
  [token {:keys [id] :as snapshot}]
  (let [current? (fn [state]
                   (and (= id (:current-file-id state))
                        (active-session? state :preview token)
                        (not= :loading (:phase (get-active-session state :restore)))))]
    (ptk/reify ::apply-snapshot-data
      ptk/UpdateEvent
      (update [_ state]
        (if (current? state)
          (update state :files assoc id snapshot)
          state))

      ptk/WatchEvent
      (watch [_ state _]
        (when (current? state)
          (when-let [page-id (:current-page-id state)]
            (rx/of (dwpg/initialize-page id page-id))))))))

(defn enter-preview
  "Load a snapshot into the workspace for read-only preview without
  modifying any database state. Sets a read-only flag so no changes
  are persisted while previewing and enter on the preview mode"
  [id]
  (assert (uuid? id) "expected valid uuid for `id`")

  (let [token (uuid/next)]
    (ptk/reify ::enter-preview
      ptk/UpdateEvent
      (update [_ state]
        (if-let [file (and (nil? (get-active-session state :restore))
                           (not (dwpp/loading? state (:current-file-id state)))
                           (dsh/lookup-file state))]
          (let [versions (:workspace-versions state)
                current  (get-active-session state :preview)
                backup   (if current (:backup versions) file)
                read-only (if current (:prior-read-only current) (get-read-only-before-preview state))
                snapshot (d/seek #(= id (:id %)) (:data versions))]
            (-> state
                (update :workspace-versions assoc :backup backup
                        :preview {:opening (get-opening state)
                                  :phase :preview
                                  :prior-read-only read-only
                                  :snapshot-id id
                                  :snapshot snapshot
                                  :token token})
                (update :workspace-global assoc :read-only? true :preview-id id)))
          state))

      ptk/WatchEvent
      (watch [_ state stream]
        (when (active-session? state :preview token)
          (let [file-id (:current-file-id state)
                features (features/get-enabled-features state (:current-team-id state))]
            (->> (rp/cmd! :get-file-snapshot {:file-id file-id :id id :features features})
                 (rx/map #(apply-snapshot token %))
                 (rx/catch (fn [err]
                             (log/error :hint "failed to load snapshot" :cause err :file-id file-id :snapshot-id id)
                             (rx/of (exit-preview token))))
                 (rx/take-until (workspace-replacement stream)))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; PLUGINS SPECIFIC EVENTS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn create-version-from-plugins
  [file-id label check-writable resolve reject]

  (assert (uuid? file-id) "expected valid uuid for `file-id`")
  (assert (sm/valid-text? label) "expected not empty string for `label`")

  (ptk/reify ::create-version-from-plugins
    ptk/WatchEvent
    (watch [_ state _]
      (let [current-file-id (:current-file-id state)]
        ;; Do not save a version that omits pending changes.
        (->> (rx/concat
              (when (= file-id current-file-id)
                (rx/of ::dwp/force-persist))

              (->> (if (= file-id current-file-id)
                     (dwp/wait-persisted-or-error)
                     (rx/of :nothing))
                   (rx/tap (fn [_] (check-writable)))
                   (rx/mapcat #(request-file-snapshot file-id label))
                   (rx/mapcat
                    (fn [{:keys [id snapshot-result] :as snapshot}]
                      (if snapshot-result
                        (rx/of (dissoc snapshot :snapshot-result))
                        ;; The old response doesn't include the author's profile ID.
                        (->> (rp/cmd! :get-file-snapshots {:file-id file-id})
                             (rx/take 1)
                             (rx/map #(or (d/seek (fn [entry] (= id (:id entry))) %)
                                          snapshot))))))
                   (rx/tap resolve)
                   (rx/ignore)))

             ;; On error reject the promise and empty the stream
             (rx/catch (fn [error]
                         (reject error)
                         (rx/empty))))))))

(defn- plugin-restore-incomplete
  ([code]
   (plugin-restore-incomplete code nil))
  ([code cause]
   (ex-info "The restore was saved, but the restored page could not be opened"
            {:type :persistence :code code :restore-persisted true}
            cause)))

(defn- await-plugin-restore
  [stream opening replaced resolve]
  (if (= opening (get-opening @st/state))
    (let [confirmation-id (uuid/next)
          confirmation?   (fn [event]
                            (let [data (deref event)]
                              (and (= opening (:opening data))
                                   (= confirmation-id (:confirmation-id data)))))
          installed       (volatile! nil)
          result          (->> stream
                               (rx/map
                                (fn [event]
                                  (let [type (ptk/type event)]
                                    (cond
                                      (contains? #{::dw/initialize-workspace ::dw/finalize-workspace} type)
                                      (plugin-restore-incomplete :restore-opening-changed)

                                      (and (= ::initialize-version type)
                                           (nil? (:token @event))
                                           (= opening (:opening @event))
                                           (not= confirmation-id (:id @event)))
                                      (plugin-restore-incomplete :restore-superseded)

                                      (and (= ::dw/plugin-restore-failed type) (confirmation? event))
                                      (plugin-restore-incomplete :restore-read-failed (:cause @event))

                                      (and (= ::dw/plugin-restore-installed type) (confirmation? event))
                                      (if (:page-id @event)
                                        (do (vreset! installed @event) nil)
                                        :ready)

                                      (and @installed (= ::dwpg/initialized type)
                                           (not= (:page-id @installed) @event))
                                      (plugin-restore-incomplete :restore-page-changed)

                                      (and @installed (= ::dwtc/tokens-ready type)
                                           (nil? (:preview-id @event))
                                           (= (select-keys @installed [:opening :page-id :vern])
                                              (select-keys @event [:opening :page-id :vern])))
                                      (if-let [cause (:cause @event)]
                                        (plugin-restore-incomplete :restore-tokens-failed cause)
                                        :ready)))))
                               (rx/filter some?)
                               (rx/take 1)
                               (rx/timeout (* 2 60 1000)
                                           (rx/of (plugin-restore-incomplete :restore-page-timeout)))
                               (rx/if-empty (plugin-restore-incomplete :restore-opening-changed)))]
      ;; Subscribe first: the restore and token check can finish synchronously.
      (rx/merge
       (rx/mapcat (fn [value]
                    (if (= :ready value)
                      (do (resolve 1) (rx/empty))
                      (rx/throw value)))
                  result)
       (rx/of (initialize-version opening nil replaced confirmation-id))))
    (rx/throw (plugin-restore-incomplete :restore-opening-changed))))

(defn restore-version-from-plugin
  [file-id id resolve reject]
  (assert (uuid? id) "expected valid uuid for `id`")

  (ptk/reify ::restore-version-from-plugins
    ptk/WatchEvent
    (watch [_ state stream]
      (let [opening       (when (= file-id (:current-file-id state)) (get-opening state))
            replaced      (when opening (select-keys (dw/get-live-file-for-restore state) [:revn :vern]))
            preview-token (when opening (:token (get-active-session state :preview)))]
        (->> (rx/concat
              (rx/of (ev/event {::ev/name "restore-version"
                                ::ev/origin "plugins"})
                     ::dwp/force-persist)

              (->> (dwp/wait-persisted-or-error)
                   (rx/mapcat (fn [_]
                                (->> (rp/cmd! :restore-file-snapshot {:file-id file-id :id id})
                                     (rx/take 1)
                                     (rx/throw-if-empty
                                      #(ex-info "The restore RPC did not return a confirmation"
                                                {:type :persistence :code :restore-unconfirmed})))))
                   (rx/mapcat (fn [_]
                                (if opening
                                  (await-plugin-restore stream opening replaced resolve)
                                  (do (resolve 1) (rx/empty)))))))

             ;; Restore the live file before rejecting the plugin promise.
             (rx/catch (fn [error]
                         (rx/concat
                          (when (and preview-token (not (:restore-persisted (ex-data error))))
                            (rx/of (exit-preview preview-token)))
                          (->> (rx/of error)
                               (rx/observe-on :async)
                               (rx/tap reject)
                               (rx/ignore))))))))))
