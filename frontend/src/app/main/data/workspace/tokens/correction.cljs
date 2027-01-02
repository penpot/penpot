;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.tokens.correction
  "Keeps the shapes of the current page set to the values of their tokens.

  After the commits that may leave shapes out of date (remote commits,
  changes of the tokens, undo and redo, shapes from other files...) and when
  a page is opened, the out of date token attributes of the page are set
  again. Editors save the result; when other sessions have the page open
  only one of them does (`app.main.data.workspace.tokens.leader`). Users
  that can't edit, and version previews, set them in memory only.

  A local change of the tokens that sets no page (undo, redo, a new set...)
  stops the drain of the other pages; editors start it again
  (`app.main.data.workspace.tokens.drain`). Editors also drain the other
  pages when the file opens, as a drain that didn't end leaves them out of
  date.

  Without the `token-values/v1` feature the pages are not checked, and only
  the tokens source is: when it changed while the file was closed, editors
  set every page again when the file opens."
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.logging :as l]
   [app.common.logic.tokens-propagation :as cltp]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence :as-alias dps]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.libraries :as-alias dwl]
   [app.main.data.workspace.pages :as-alias dwpg]
   [app.main.data.workspace.thumbnails :as dwt]
   [app.main.data.workspace.tokens.application :as dwta]
   [app.main.data.workspace.tokens.drain :as drain]
   [app.main.data.workspace.tokens.leader :as leader]
   [app.main.data.workspace.tokens.lookup :as lookup]
   [app.main.data.workspace.tokens.page-values :as pv]
   [app.main.data.workspace.tokens.progress :as dwtpr]
   [app.main.data.workspace.tokens.propagation :as dwtp]
   [app.main.features :as features]
   [app.main.fonts :as fonts]
   [app.render-wasm.api :as-alias wasm.api]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

(l/set-level! :warn)


;; --- Tokens

(declare editor?)

(defn current-resolution
  "The active tokens of `state` resolved by the last check of the page or
  propagation of the tokens, when the tokens, their status and the base
  font size haven't changed since; nil otherwise."
  [state]
  (let [source   (dwta/resolution-source state)
        snapshot (get state ::snapshot)]
    (when (and (some? snapshot)
               (identical? (:tokens-lib source) (:tokens-lib snapshot))
               (identical? (:tokens-status source) (:tokens-status snapshot))
               (= (:base-font-size source) (:base-font-size snapshot)))
      (:resolved snapshot))))

(defn- resolved-tokens
  "Observable of the active tokens of `state` resolved, the ones whose value
  changed since the last check (nil when unknown) and, when they were
  resolved again, what the resolution depends on; empty when the file has
  no tokens."
  [state]
  (if-let [resolved (current-resolution state)]
    (rx/of [resolved {}])
    (if-let [sets (dwta/active-tokens state)]
      (let [source (dwta/resolution-source state)]
        (->> (dwta/resolve-sets sets (:base-font-size source))
             (rx/map (fn [resolved]
                       [resolved
                        (when-let [previous (:resolved (get state ::snapshot))]
                          (dwtp/changed-tokens resolved previous))
                        source]))))
      (rx/empty))))

(defn- set-snapshot
  "Keep the resolution of the tokens with what it depends on, `source`,
  when the shapes keep the values of their tokens: only then can they be
  out of date."
  [source resolved]
  (ptk/reify ::set-snapshot
    ptk/UpdateEvent
    (update [_ state]
      (cond-> state
        (dwta/lazy? state)
        (assoc ::snapshot (assoc source :resolved resolved))))))

;; --- Loop guard

(defn- guard-key
  [id attr resolved shape]
  [id attr (get-in resolved [(get-in shape [:applied-tokens attr]) :resolved-value])])

(defn- without-guarded
  "`targets` without the token attributes this session already set to the
  same value: two sessions that resolve a token differently answer each
  other once and stop."
  [targets objects resolved guard]
  (into {}
        (keep (fn [[id attrs]]
                (let [shape (get objects id)
                      attrs (into #{} (remove #(contains? guard (guard-key id % resolved shape))) attrs)]
                  (if (seq attrs)
                    [id attrs]
                    (do (l/dbg :hint "token value already set in this session" :shape-id (str id))
                        nil)))))
        targets))

(defn- background-guard-key
  [page-id color]
  [page-id ::background color])

(defn- add-to-guard
  "Remember the token attributes `targets` and the `background` of
  `page-id` as set by this session."
  [targets objects resolved page-id background]
  (ptk/reify ::add-to-guard
    ptk/UpdateEvent
    (update [_ state]
      (update state ::guard (fnil into #{})
              (cond-> (for [[id attrs] targets
                            attr       attrs]
                        (guard-key id attr resolved (get objects id)))
                (some? background)
                (conj (background-guard-key page-id background)))))))

(defn- stale-background
  "Color of the background token of `page` when it is not the background of
  the page and this session hasn't set it before; nil otherwise."
  [page resolved guard]
  (let [color (cltp/page-background page resolved)]
    (when (and (some? color)
               (not= color (:background page))
               (not (contains? guard (background-guard-key (:id page) color))))
      color)))

(defn- clear-guard
  "Forget the token attributes of the shapes `ids`, after a local edit
  changed them."
  [ids]
  (ptk/reify ::clear-guard
    ptk/UpdateEvent
    (update [_ state]
      (let [ids (set ids)]
        (update state ::guard #(into #{} (remove (fn [[id]] (contains? ids id))) %))))))

(defn- reset-guard
  "Forget every token attribute set, after a change of the tokens: the
  values to set are new."
  []
  (ptk/reify ::reset-guard
    ptk/UpdateEvent
    (update [_ state]
      (dissoc state ::guard))))

;; --- Check

(defn editor?
  "True when this session can save changes to the file."
  [state]
  (and (true? (get-in state [:permissions :can-edit]))
       (nil? (get-in state [:workspace-global :preview-id]))))

(defn- get-page-scope
  [state]
  {:opening    (select-keys state [:current-file-id :workspace-load-id])
   :page-id    (:current-page-id state)
   :vern       (:vern (dsh/lookup-file state))
   :preview-id (get-in state [:workspace-global :preview-id])})

(defn- tokens-ready
  "Completion of a token check for an exact workspace page and base."
  [scope cause]
  (ptk/data-event ::tokens-ready (cond-> scope cause (assoc :cause cause))))

(declare check-page)

(defn- page-opened
  "Record that `page-id` has been opened and the renderer loads its shapes."
  [page-id]
  (ptk/reify ::page-opened
    ptk/UpdateEvent
    (update [_ state]
      (if (= page-id (:current-page-id state))
        (assoc state ::opened-page (get-page-scope state))
        state))))

(defn- shapes-loaded
  "Record that the renderer holds the shapes of `page-id`."
  [page-id]
  (ptk/reify ::shapes-loaded
    cljs.core/IDeref
    (-deref [_] page-id)

    ptk/UpdateEvent
    (update [_ state]
      (if (= page-id (:current-page-id state))
        (assoc state ::shapes-page (get-page-scope state))
        state))))

(defn- loading-shapes?
  "True when `page-id` has been opened and the renderer doesn't hold its
  shapes yet. The values of a page go through the renderer, so they wait
  for them."
  [state scope]
  (and (features/active-feature? state "render-wasm/v1")
       (= scope (::opened-page state))
       (not= scope (::shapes-page state))))

(defn- apply-in-memory
  "Set the values without saving them, for sessions that can't save."
  [file-id changes]
  (dch/commit {:file-id file-id
               :redo-changes (:redo-changes changes)
               :undo-changes []
               :save-undo? false
               :source :in-memory}))

(defn- edit-undo-group
  "`undo-group`, the undo group of an edit of this session, when its history
  entry is still the last one (or the open undo transaction): the values
  that the edit leaves out of date are then undone with it."
  [state undo-group]
  (let [{:keys [items index transaction]} (:workspace-undo state)
        entry (if (some? transaction)
                transaction
                (when (and (some? index) (>= index 0))
                  (get items index)))]
    (when (and (some? undo-group)
               (contains? (:undo-groups entry) undo-group))
      undo-group)))

(defn- set-page-values
  "Set the token values `targets` of `page-id`, and its `background` when
  given. With `undo-group`, the history entry of the edit that left them
  out of date takes them; otherwise they are not undone."
  [it state page-id objects resolved targets background undo-group]
  (let [file-id (:current-file-id state)
        page    (dsh/lookup-page state file-id page-id)
        editor  (editor? state)
        changes (-> (pcb/empty-changes it page-id)
                    (pcb/with-page page)
                    (cond-> (nil? undo-group) (pcb/set-save-undo? false))
                    (cltp/generate-token-propagation objects resolved targets
                                                     {:fonts @fonts/fontsdb
                                                      :geometry (if editor
                                                                  (dwta/geometry-mode state page-id)
                                                                  :cljs)})
                    (cond-> (some? background) (pcb/mod-page page {:background background}))
                    (assoc :tags #{:token-propagation})
                    (cond-> (some? undo-group)
                      (assoc :undo-group undo-group :stack-undo? true)))]
    (cond
      (empty? (:redo-changes changes))
      (rx/empty)

      editor
      (rx/concat
       (dwta/commit-token-values state changes page-id objects targets true)
       (dwt/clear-stale-thumbnails file-id page-id (pv/stale-thumbnail-ids objects (keys targets))))

      :else
      (rx/of (apply-in-memory file-id changes)))))

(defn- queue-position
  "Position of this session in the queue of the editors that set the
  current page after a change of other sessions (`:remote?` in `opts`): 0
  goes first, and also when nobody waits for anybody."
  [state {:keys [remote? author-id]}]
  (if (and (editor? state) remote?)
    (let [presence (:workspace-presence state)
          page-id  (:current-page-id state)]
      (leader/position presence
                       (:session-id state)
                       page-id
                       (leader/author-first presence page-id author-id (dwta/lazy? state))))
    0))

(defn- set-values
  "Set the token values `targets` and the `background` of `page-id` from its
  shapes when it runs."
  [{:keys [page-id] :as scope} resolved targets background undo-group]
  (ptk/reify ::set-values
    ptk/WatchEvent
    (watch [it state _]
      (when (= scope (get-page-scope state))
        (let [objects (:objects (dsh/lookup-page state page-id))]
          (set-page-values it state page-id objects resolved targets background
                           (edit-undo-group state undo-group)))))))

(defn- set-out-of-date
  "Set the out of date token attributes of the page for `resolved` tokens,
  reading the shapes when it runs."
  [{:keys [ids opening? remote? undo-group scope] :as opts} resolved changed source]
  (ptk/reify ::set-out-of-date
    ptk/WatchEvent
    (watch [it state _]
      (if (= scope (get-page-scope state))
        (let [page-id  (:current-page-id state)
              file-id  (:current-file-id state)
              page     (dsh/lookup-page state file-id page-id)
              objects  (:objects page)
              editor   (editor? state)
              guard    (get state ::guard #{})
              ids      (if (or (nil? ids) (nil? changed))
                         (into #{} cat (vals (lookup/token-shape-ids objects)))
                         (into (set ids) (lookup/shapes-using objects (keys changed))))
              targets  (-> (cltp/out-of-date-targets objects resolved
                                                     :ids ids
                                                     :unassigned? (and editor (or opening? (nil? changed))))
                           (without-guarded objects resolved guard))
              background (stale-background page resolved guard)
              position (queue-position state opts)
              undo-group (when-not remote? undo-group)
              failure (volatile! nil)]
          (rx/concat
           (when source (rx/of (set-snapshot source resolved)))
           (cond
             (and (empty? targets) (nil? background))
             (rx/of (tokens-ready scope nil))

             (pos? position)
             ;; Another session goes first; check again after a wait and take
             ;; over if the page is still out of date.
             (->> (rx/of (check-page (-> opts
                                         (dissoc :remote?)
                                         (assoc :ids (keys targets)))))
                  (rx/delay (leader/wait-ms position)))

             :else
             (rx/concat
              (->> (rx/concat
                    (rx/of (dwtpr/add-work 1)
                           (add-to-guard targets objects resolved page-id background))
                    (if (dwtpr/long-work? objects targets)
                      ;; The dialog that blocks the workspace is painted before the work
                      (rx/concat
                       (rx/of (dwtpr/show))
                       (->> (rx/of (set-values scope resolved targets background undo-group))
                            (rx/delay dwtpr/paint-delay-ms)))
                      (try
                        (set-page-values it state page-id objects resolved targets background
                                         (edit-undo-group state undo-group))
                        (catch :default cause
                          (rx/throw cause))))
                    ;; The other sessions on the page wait for these values: they
                    ;; are saved now, not after the pause that groups the edits
                    (if (and editor remote?)
                      (rx/of ::dps/force-persist)
                      (rx/empty)))
                   ;; A failure still ends the work, so the dialog closes, and
                   ;; the shapes are not taken as set
                   (rx/catch (fn [cause]
                               (vreset! failure cause)
                               (l/err :hint "unable to set the token values of the page" :cause cause)
                               (rx/of (clear-guard (keys targets))))))
              (rx/defer #(rx/of (dwtpr/work-done 1)
                                (tokens-ready scope @failure)))))))
        (rx/empty)))))

(defn check-page
  "Set again the out of date token attributes of the current page: of the
  shapes `ids`, or of all of them without `ids`, and of the shapes that
  apply a token changed since the last check. Options:
  - `:opening?`: the page has just been opened; the unassigned attributes
    count as out of date for editors.
  - `:remote?`: what changed comes from other sessions, so this session
    only sets the values when it is the first in line, or after a wait.
  - `:author-id`: session of the last change of the tokens, first in line.
  - `:undo-group`: undo group of the last edit of this session checked;
    the values it left out of date are undone with it.

  Without the `token-values/v1` feature every page is set when the tokens
  change, or when the file opens after a change of its tokens source (see
  `propagate-changed-source`), so the page is ready as it is."
  [{:keys [scope libraries-loaded?] :as opts}]
  (ptk/reify ::check-page
    ptk/WatchEvent
    (watch [_ state stream]
      (let [{:keys [page-id] :as current} (get-page-scope state)
            opts (assoc opts :scope current)
            source-id (:tokens-source (dsh/lookup-file-data state (:current-file-id state)))
            missing-source? (and source-id (nil? (dsh/lookup-tokens-source-data state)))]
        (cond
          (or (nil? page-id) (and scope (not= scope current)))
          (rx/empty)

          (not (dwta/lazy? state))
          (rx/of (tokens-ready current nil))

          (and missing-source? (not libraries-loaded?))
          (rx/empty)

          missing-source?
          (rx/of (tokens-ready current (ex-info "The token source could not be loaded"
                                                {:type :internal :code :missing-token-source})))

          (loading-shapes? state current)
          (->> stream
               (rx/filter (ptk/type? ::shapes-loaded))
               (rx/filter #(= page-id (deref %)))
               (rx/take 1)
               (rx/map (fn [_] (check-page opts)))
               (rx/take-until
                (rx/filter #(contains? #{::finalize ::dwpg/initialized} (ptk/type %))
                           stream)))

          :else
          (->> (resolved-tokens state)
               (rx/map
                (fn [[resolved changed source]]
                  (set-out-of-date opts resolved changed source)))
               ;; Without tokens the page holds its values already
               (rx/if-empty (tokens-ready current nil))
               (rx/catch (fn [cause]
                           (l/err :hint "unable to check the token values" :cause cause)
                           (rx/of (tokens-ready current cause))))))))))

;; --- Tokens source

(defn- tokens-source-changed?
  "True when the library the file takes its tokens from is loaded and
  changed after the last sync of the file with it."
  [state]
  (let [source-id (:tokens-source (dsh/lookup-file-data state))
        library   (when source-id (dsh/lookup-file state source-id))]
    (and (dsh/installed-library? state library)
         (> (:modified-at library) (or (:synced-at library) 0)))))

(defn- propagate-changed-source
  "Set every page to the tokens of the tokens source when it changed while
  the file was closed. The values are saved, but are not an undo step. With
  the `token-values/v1` feature the check of the page and the drain do it.

  It waits until the renderer holds the current page, and goes on waiting
  when the user opens another one meanwhile: unlike the check of a page,
  opening a page doesn't start it again."
  []
  (ptk/reify ::propagate-changed-source
    ptk/WatchEvent
    (watch [_ state stream]
      (cond
        (or (dwta/lazy? state)
            (not (editor? state))
            (not (tokens-source-changed? state)))
        (rx/empty)

        (or (nil? (:current-page-id state))
            (loading-shapes? state (get-page-scope state)))
        (->> stream
             (rx/filter #(contains? #{::page-opened ::shapes-loaded} (ptk/type %)))
             (rx/take 1)
             (rx/map (fn [_] (propagate-changed-source)))
             (rx/take-until (rx/filter #(contains? #{::finalize ::initialize} (ptk/type %))
                                       stream)))

        :else
        (let [context   {:file-id (:current-file-id state)
                         :load-id (:workspace-load-id state)
                         :vern    (:vern (dsh/lookup-file state))}
              source-id (:tokens-source (dsh/lookup-file-data state))
              run-id    (uuid/next)]
          ;; The first event follows the run of the second one
          (rx/of (ptk/event ::dwl/tokens-source-propagation
                            {:run-id run-id
                             :context context
                             :library-id source-id
                             :modified-at (:modified-at (dsh/lookup-file state source-id))})
                 (dwtp/propagate-workspace-tokens {:run-id run-id :context context :recovery true})))))))

;; --- Drain

(defn- drain-with
  "Observable of the drain event `drain-event` makes of the current tokens
  of `state` resolved, when the drain is on for this session."
  [state drain-event]
  (when-let [sets (and (editor? state)
                       (dwta/lazy? state)
                       (drain/enabled?)
                       (dwta/active-tokens state))]
    (->> (if-let [resolved (current-resolution state)]
           (rx/of resolved)
           (dwta/resolve-sets sets (dwta/base-font-size state)))
         (rx/map drain-event)
         (rx/catch (fn [cause]
                     (l/err :hint "unable to drain the other pages" :cause cause)
                     (rx/empty))))))

(defn- drain-other-pages
  "Event that sets in the background the pages other than the current one
  that the tokens may leave out of date, when the drain is on for this
  session (see `drain/restart`)."
  []
  (ptk/reify ::drain-other-pages
    ptk/WatchEvent
    (watch [_ state _]
      (let [current (:current-page-id state)
            pages   (into [] (remove #(= % current)) (:pages (dsh/lookup-file-data state)))]
        (drain-with state #(drain/restart % pages))))))

(defn- resume-drain
  "Event that drains, with the current tokens, the pages that a drain of
  this session stopped by a change of the tokens of another session left
  (see `drain/resume`)."
  []
  (ptk/reify ::resume-drain
    ptk/WatchEvent
    (watch [_ state _]
      (drain-with state drain/resume))))

;; --- Watcher

(def ^:private shape-change-types
  #{:add-obj :mod-obj :mov-objects})

(defn- commit-info
  "What a commit may leave out of date: the token change, and the shapes it
  changes on any page."
  [{:keys [redo-changes undo-changes source tags save-undo? undo-group session-id]}]
  {:tokens? (pv/tokens-change? redo-changes)
   :author-id (when (= :remote source) session-id)
   ;; An edit of this session with a history entry
   :undo-group (when (and (= :local source) save-undo? (seq undo-changes))
                 undo-group)
   :remote? (= :remote source)
   :local?  (= :local source)
   ;; The texts laid out again after a change, not an edit
   :layout? (contains? tags :position-data)
   :skip?   (or (contains? tags :token-propagation)
                (= :in-memory source))
   :ids     (into #{}
                  (comp (filter #(contains? shape-change-types (:type %)))
                        (mapcat (fn [{:keys [type id shapes]}]
                                  (if (= type :mov-objects) shapes [id]))))
                  redo-changes)})

(defn initialize
  "Watch the commits of `file-id` and set again the out of date token
  values of the current page after them, and when a page is opened."
  [file-id]
  (ptk/reify ::initialize
    ptk/WatchEvent
    (watch [_ _ stream]
      (let [;; A workspace reload starts a new one, which replaces this one
            stopper   (rx/filter #(or (ptk/type? ::finalize %)
                                      (ptk/type? ::initialize %))
                                 stream)
            pending*  (volatile! {:ids #{} :remote? false})
            ;; The opening finished trying to load libraries. The configured
            ;; tokens source may still be missing.
            libraries?* (volatile! false)

            infos
            (->> stream
                 (rx/filter #(or (dch/commit? %)
                                 (ptk/type? ::dch/remote-changes-applied %)))
                 (rx/map deref)
                 (rx/filter #(= file-id (:file-id %)))
                 (rx/map commit-info)
                 (rx/share))

            commits
            (rx/filter #(and (not (:skip? %))
                             (or (:tokens? %) (seq (:ids %))))
                       infos)]

        (->>
         (rx/merge
          (rx/of (drain/forget))

          ;; The pages of the last drain may not be the ones of the file any more
          (->> stream
               (rx/filter drain/leaves-file?)
               (rx/map (fn [_] (drain/forget))))

          ;; A change of the tokens goes with the values of the current page
          (->> infos
               (rx/filter :tokens?)
               (rx/map (fn [_] (reset-guard))))

          ;; A local edit may set again what this session set before
          (->> commits
               (rx/filter #(and (:local? %) (not (:layout? %))))
               (rx/filter #(seq (:ids %)))
               (rx/map #(clear-guard (:ids %))))

          ;; A change of the tokens without propagation stops the drain; it starts again
          (->> commits
               (rx/filter #(and (:local? %) (:tokens? %)))
               (rx/debounce leader/settle-ms)
               (rx/map (fn [_] (drain-other-pages))))

          ;; A change of the tokens by another session stops the drain too:
          ;; that session drains only its own change, so this one goes on
          ;; with what it left
          (->> commits
               (rx/filter #(and (:remote? %) (:tokens? %)))
               (rx/debounce leader/settle-ms)
               (rx/map (fn [_] (resume-drain))))

          (->> commits
               (rx/tap (fn [{:keys [ids tokens? remote? undo-group author-id]}]
                         (vswap! pending* (fn [pending]
                                            (-> pending
                                                (update :ids into ids)
                                                (update :tokens? #(or % tokens?))
                                                (update :remote? #(or % remote?))
                                                (cond-> tokens?
                                                  (assoc :author-id author-id))
                                                (cond-> (some? undo-group)
                                                  (assoc :undo-group undo-group)))))))
               (rx/debounce leader/settle-ms)
               (rx/map (fn [_]
                         (let [{:keys [ids tokens? remote? undo-group author-id]} @pending*]
                           (vreset! pending* {:ids #{} :remote? false})
                           (check-page {:ids (if tokens? ids (seq ids))
                                        :remote? remote?
                                        :author-id author-id
                                        :libraries-loaded? @libraries?*
                                        :undo-group undo-group})))))

          ;; A propagation resolves the current tokens, for `current-resolution`
          (->> stream
               (rx/filter (ptk/type? ::dwtp/tokens-resolved))
               (rx/map deref)
               (rx/map (fn [{:keys [resolved] :as snapshot}]
                         (set-snapshot (dissoc snapshot :resolved) resolved))))

          (->> stream
               (rx/filter #(contains? #{::dw/page-shapes-loaded ::wasm.api/page-painted} (ptk/type %)))
               (rx/map #(shapes-loaded (if (ptk/type? ::dw/page-shapes-loaded %)
                                         (:page-id @%)
                                         @%))))

          (->> stream
               (rx/filter (ptk/type? ::dwpg/initialized))
               (rx/mapcat (fn [event]
                            (rx/of (page-opened (deref event))
                                   (check-page {:opening? true :libraries-loaded? @libraries?*})))))

          ;; Verification of an already-installed base need not reinitialize
          ;; its page. A preview still checks the live page when it exits.
          (->> stream
               (rx/filter (ptk/type? ::dw/plugin-restore-installed))
               (rx/map deref)
               (rx/filter #(and (= file-id (:file-id %)) (:same-version %)))
               (rx/map (fn [scope]
                         (check-page {:opening? true
                                      :scope (select-keys (assoc scope :preview-id nil)
                                                          [:opening :page-id :vern :preview-id])
                                      :libraries-loaded? @libraries?*}))))

          ;; Settle the page check even if the tokens source failed to load.
          (->> stream
               (rx/filter (ptk/type? ::dw/all-libraries-resolved))
               (rx/filter #(= file-id (:file-id (deref %))))
               (rx/tap (fn [_] (vreset! libraries?* true)))
               (rx/mapcat (fn [_]
                            (rx/of (check-page {:opening? true :libraries-loaded? true})
                                   (propagate-changed-source)))))

          ;; A drain that didn't end (the tab closed, the drain was off) left
          ;; pages out of date, the main components among them, and nothing
          ;; else sets them: they are drained once the opened page holds its
          ;; values, with the tokens of the libraries already there. The
          ;; check of the page may answer at once, so this watches from the
          ;; start instead of from the libraries
          (->> stream
               (rx/filter (ptk/type? ::tokens-ready))
               (rx/filter #(nil? (:cause @%)))
               (rx/filter (fn [_] @libraries?*))
               (rx/take 1)
               (rx/map (fn [_] (drain-other-pages)))))
         (rx/take-until stopper))))))

(defn finalize
  []
  (ptk/reify ::finalize
    ptk/UpdateEvent
    (update [_ state]
      (dissoc state ::snapshot ::guard ::opened-page ::shapes-page))))
