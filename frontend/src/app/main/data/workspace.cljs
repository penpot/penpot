;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace
  (:require
   [app.common.attrs :as attrs]
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.changes :as cpc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.focus :as cff]
   [app.common.files.helpers :as cfh]
   [app.common.files.variant :as cfv]
   [app.common.geom.align :as gal]
   [app.common.geom.point :as gpt]
   [app.common.geom.proportions :as gpp]
   [app.common.geom.shapes :as gsh]
   [app.common.logging :as log]
   [app.common.math :as mth]
   [app.common.path-names :as cpn]
   [app.common.render-wasm.wasm :as wasm-state]
   [app.common.thumbnails :as thc]
   [app.common.transit :as t]
   [app.common.types.color :as clr]
   [app.common.types.component :as ctc]
   [app.common.types.shape :as cts]
   [app.common.types.shape-tree :as ctst]
   [app.common.types.shape.layout :as ctl]
   [app.common.types.tokens-lib :as ctob]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.changes :as dch]
   [app.main.data.comments :as dcmt]
   [app.main.data.common :as dcm]
   [app.main.data.event :as ev]
   [app.main.data.fonts :as df]
   [app.main.data.helpers :as dsh]
   [app.main.data.modal :as modal]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as dps]
   [app.main.data.plugins :as dp]
   [app.main.data.profile :as du]
   [app.main.data.project :as dpj]
   [app.main.data.workspace.bool :as dwb]
   [app.main.data.workspace.clipboard :as dwcp]
   [app.main.data.workspace.colors :as dwcl]
   [app.main.data.workspace.comments :as dwcm]
   [app.main.data.workspace.common :as dwc]
   [app.main.data.workspace.drawing :as dwd]
   [app.main.data.workspace.edition :as dwe]
   [app.main.data.workspace.fix-deleted-fonts :as fdf]
   [app.main.data.workspace.groups :as dwg]
   [app.main.data.workspace.guides :as dwgu]
   [app.main.data.workspace.highlight :as dwh]
   [app.main.data.workspace.interactions :as dwi]
   [app.main.data.workspace.layers :as dwly]
   [app.main.data.workspace.layout :as layout]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.notifications :as dwn]
   [app.main.data.workspace.pages :as dwpg]
   [app.main.data.workspace.path :as dwdp]
   [app.main.data.workspace.path.shapes-to-path :as dwps]
   [app.main.data.workspace.pending-pages :as dwpp]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.shape-layout :as dwsl]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.texts :as dwtxt]
   [app.main.data.workspace.thumbnails :as dwth]
   [app.main.data.workspace.thumbnails-wasm :as dwth.wasm]
   [app.main.data.workspace.tokens.correction :as dwtc]
   [app.main.data.workspace.tokens.progress :as dwtpr]
   [app.main.data.workspace.tokens.propagation :as dwtp]
   [app.main.data.workspace.transforms :as dwt]
   [app.main.data.workspace.undo :as dwu]
   [app.main.data.workspace.variants :as dwva]
   [app.main.data.workspace.viewport :as dwv]
   [app.main.data.workspace.wasm-text :as dwwt]
   [app.main.data.workspace.zoom :as dwz]
   [app.main.errors]
   [app.main.features :as features]
   [app.main.features.pointer-map :as fpmap]
   [app.main.refs :as refs]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.main.worker :as mw]
   [app.render-wasm :as wasm]
   [app.render-wasm.api :as wasm.api]
   [app.util.dom :as dom]
   [app.util.globals :as ug]
   [app.util.http :as http]
   [app.util.perf :as perf]
   [app.util.storage :as storage]
   [app.util.timers :as tm]
   [app.util.webapi :as wapi]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]
   [potok.v2.core :as ptk]))

(log/set-level! :info)

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Workspace Initialization
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(declare ^:private workspace-initialized)
(declare ^:private fetch-libraries)

;; --- Initialize Workspace

(defn initialize-workspace-layout
  [lname]
  (ptk/reify ::initialize-layout
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (update :workspace-layout #(or % layout/default-layout))
          (update :workspace-global #(or % layout/default-global))))

    ptk/WatchEvent
    (watch [_ _ _]
      (if (and lname (contains? layout/presets lname))
        (rx/of (layout/ensure-layout lname))
        (rx/of (layout/ensure-layout :layers))))))

(defn- datauri->blob-uri
  [uri]
  (->> (http/send! {:uri uri
                    :response-type :blob
                    :method :get})
       (rx/map :body)
       (rx/map (fn [blob] (wapi/create-uri blob)))))

(defn- get-file-object-thumbnails
  [file-id]
  (->> (rp/cmd! :get-file-object-thumbnails {:file-id file-id})
       (rx/mapcat (fn [thumbnails]
                    (->> (rx/from thumbnails)
                         (rx/mapcat (fn [[k v]]
                                      ;; we only need to fetch the thumbnail if
                                      ;; it is a data:uri, otherwise we can just
                                      ;; use the value as is.
                                      (if (str/starts-with? v "data:")
                                        (->> (datauri->blob-uri v)
                                             (rx/map (fn [uri] [k uri])))
                                        (rx/of [k v])))))))
       (rx/reduce conj {})))

(defn- resolve-file
  ([file]
   (resolve-file file nil))
  ([file page-ids]
   (log/inf :hint "resolve file"
            :file-id (str (:id file))
            :features (str/join " " (:features file)))
   ;; fpmap/resolve-file guarantees resolved data or an error; there is
   ;; no leftover-pointer case to handle here.
   (->> (fpmap/resolve-file file page-ids)
        (rx/map :data)
        (rx/map #(assoc file :data %)))))

(defn- check-libraries-synchronization
  [file-id libraries]
  (ptk/reify ::check-libraries-synchronization
    ptk/WatchEvent
    (watch [_ state _]
      (let [file         (dsh/lookup-file state file-id)
            ignore-until (get file :ignore-sync-until)

            needs-check?
            (some #(and (> (:modified-at %) (:synced-at %))
                        (or (not ignore-until)
                            (> (:modified-at %) ignore-until)))
                  libraries)]

        (when needs-check?
          (->> (rx/of (dwl/notify-sync-file))
               (rx/delay 1000)))))))

(defn- fetch-libraries
  [file-id features]
  (ptk/reify ::fetch-libries
    ptk/WatchEvent
    (watch [_ state stream]
      (let [load-id   (:workspace-load-id state)
            stopper-s (rx/filter #(or (ptk/type? ::finalize-workspace %)
                                      (ptk/type? ::initialize-workspace %))
                                 stream)]
        (->> (rx/concat
              (->> (rp/cmd! :get-file-libraries {:file-id file-id})
                   (rx/mapcat
                    (fn [libraries]
                      (let [libraries (mapv #(assoc % :library-link-id [load-id (uuid/next)]) libraries)
                            scope     (fn [library]
                                        {:library-consumer file-id :load-id load-id
                                         :library-link-id (:library-link-id library)})]
                        (rx/concat
                         (rx/of (dwl/libraries-fetched file-id load-id libraries))
                         (rx/merge
                          (->> (rx/from libraries)
                               (rx/merge-map
                                (fn [{:keys [id] :as library}]
                                  (->> (rp/cmd! :get-file {:id id :features features})
                                       (rx/mapcat resolve-file)
                                       (rx/map (partial dps/linked-library-loaded (scope library)))
                                       (rx/catch #(rx/of (dwl/library-load-failed file-id library % (scope library))))))))
                          (->> (rx/from libraries)
                               (rx/mapcat (fn [{:keys [id] :as library}]
                                            (->> (rp/cmd! :get-file-object-thumbnails {:file-id id :tag "component"})
                                                 (rx/map (fn [thumbnails]
                                                           (fn [state]
                                                             (if (dps/library-link-current? state id (scope library))
                                                               (ptk/update (dwl/library-thumbnails-fetched thumbnails) state)
                                                               state)))))))))
                         (rx/of (check-libraries-synchronization file-id libraries)))))))

              ;; This events marks that all the libraries have been resolved
              (rx/of (ptk/data-event ::all-libraries-resolved {:file-id file-id})))
             (rx/take-until stopper-s))))))


(def ^:private position-data-chunk-size
  "Max texts measured per turn before yielding to the event loop."
  16)

(defn- text-needs-position-data?
  [shape]
  (and (cfh/text-shape? shape)
       (nil? (:position-data shape))))

(defn- shape-ready-for-position-data?
  "True when the shape still needs layout and, if WASM is up, is in the pool.
  Checking `has-shape` avoids `use-shape` creating a missing id as a Rect."
  [shape]
  (and (text-needs-position-data? shape)
       (or (not (wasm.api/initialized?))
           (true? (wasm.api/has-shape (:id shape))))))

(defn- position-data-change
  [page-id shape]
  {:type :mod-obj
   :id (:id shape)
   :page-id page-id
   :operations
   [{:type :set
     :attr :position-data
     :val (wasm.api/calculate-position-data shape)
     :ignore-touched true
     :ignore-geometry true}]})

(defn- commit-position-data-changes
  [it file-id changes]
  (dch/commit-changes
   {:redo-changes changes
    :undo-changes []
    :save-undo? false
    :origin it
    :file-id file-id
    :tags #{:position-data}
    :revision-tags #{:derived/position-data}
    :revision-undo-group nil
    :skip-component-sync? true
    ;; position-data is not a WASM attribute; skip the no-op sync/render
    :ignore-wasm? true
    ;; Derived from the text, so it follows it while saves fail
    :ignore-save-lock true}))

(defn- shapes-missing-position-data
  [objects]
  (reduce-kv
   (fn [result _ shape]
     (cond-> result
       (text-needs-position-data? shape) (conj shape)))
   []
   objects))

(defn- position-data-stopper
  "Stop paint waits and chunk fills when the page or workspace goes away.
  Reload initializes the workspace again without finalizing it."
  [stream]
  (rx/filter
   (fn [event]
     (let [event-type (ptk/type event)]
       (or (= event-type ::dwpg/finalize-page)
           (= event-type ::dwpg/initialize-page)
           (= event-type ::finalize-workspace)
           (= event-type ::initialize-workspace))))
   stream))

(defn- fill-position-data-chunk
  "Re-read each id from current state so a later chunk cannot commit a
  stale snapshot after a page change or a newer text edit."
  [origin file-id page-id context ids]
  (ptk/reify ::fill-position-data-chunk
    ptk/WatchEvent
    (watch [_ state _]
      (if-not (and (= file-id (:current-file-id state))
                   (= page-id (:current-page-id state))
                   (= context (dch/get-commit-context state file-id)))
        (rx/empty)
        (let [objects (dsh/lookup-page-objects state file-id page-id)
              changes (->> ids
                           (keep #(get objects %))
                           (filter shape-ready-for-position-data?)
                           (mapv #(position-data-change page-id %)))]
          (if (d/not-empty? changes)
            (rx/of (commit-position-data-changes origin file-id changes))
            (rx/empty)))))))

(defn page-shapes-loaded
  "Event emitted when the renderer holds the shapes of `page-id`."
  [page-id]
  (ptk/data-event ::page-shapes-loaded {:page-id page-id}))

(defn update-page-position-data
  "Fill missing text `:position-data` via WASM layout. Work is split into
  small chunks with async yields so a large page does not freeze the UI
  in one turn."
  ([]
   (update-page-position-data nil nil))
  ([file-id page-id]
   (ptk/reify ::update-page-position-data
     ptk/WatchEvent
     (watch [it state stream]
       (let [file-id (or file-id (:current-file-id state))
             page-id (or page-id (:current-page-id state))
             context (dch/get-commit-context state file-id)
             ids     (->> (shapes-missing-position-data
                           (dsh/lookup-page-objects state file-id page-id))
                          (mapv :id))]
         (if (empty? ids)
           (rx/empty)
           (->> (rx/from (partition-all position-data-chunk-size ids))
                (rx/mapcat
                 (fn [chunk]
                   (->> (rx/of (fill-position-data-chunk it file-id page-id context chunk))
                        (rx/observe-on :async))))
                (rx/take-until (position-data-stopper stream)))))))))

(defn schedule-page-position-data
  "Run `update-page-position-data` after the first WASM paint so reveal is
  not contested by text layout. Without WASM, runs immediately."
  [file-id page-id]
  (ptk/reify ::schedule-page-position-data
    ptk/WatchEvent
    (watch [_ state stream]
      (if (features/active-feature? state "render-wasm/v1")
        (->> stream
             (rx/filter (ptk/type? ::wasm.api/page-painted))
             (rx/filter #(= page-id (deref %)))
             (rx/take 1)
             (rx/take-until (position-data-stopper stream))
             (rx/map (fn [_] (update-page-position-data file-id page-id))))
        (rx/of (update-page-position-data file-id page-id))))))

(defn- text-position-change?
  [objects {:keys [type id]}]
  (and (contains? #{:mod-obj :add-obj} type)
       (cfh/text-shape? objects id)))

(defn- get-position-data-revision-group
  [commits objects page-id file-id file-vern]
  (when (some? file-vern)
    (let [contributes? (fn [commit]
                         (and (= file-id (:file-id commit))
                              (= file-vern (:file-vern commit))
                              (some #(and (= page-id (:page-id %))
                                          (text-position-change? objects %))
                                    (:redo-changes commit))))
          groups       (into #{}
                             (comp (filter contributes?)
                                   (map #(get % :revision-undo-group (:undo-group %))))
                             commits)]
      (when (= 1 (count groups))
        (first groups)))))

(defn get-text-position-data
  "Pairs of `[id position-data]` for the texts added or modified by `commits`.
  Nil while shapes load; `update-page-position-data` fills nil data when the
  page is next loaded."
  [commits objects]
  (let [loading? @wasm.api/shapes-loading?]
    (->> commits
         (mapcat :redo-changes)
         (filter #(text-position-change? objects %))
         (map #(vector
                (:id %)
                (when-not loading?
                  (wasm.api/calculate-position-data (get objects (:id %)))))))))

(defn- commit-text-position-data
  [commits objects page-id]
  (ptk/reify ::commit-text-position-data
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id (:current-file-id state)
            context (dch/get-commit-context state file-id)
            locked? (dch/restore-edit-blocked? state file-id)
            ;; Outside the drain a buffered notification can still trigger
            ;; regeneration on the new file. It is not a cause on that base
            ;; and cannot authorize a commit while the restore gate is set.
            commits (if locked?
                      (filter #(= context (::dch/context %)) commits)
                      commits)
            changes (->> (get-text-position-data commits objects)
                         (mapv (fn [[id position-data]]
                                 {:type :mod-obj
                                  :id id
                                  :page-id page-id
                                  :operations
                                  [{:type :set
                                    :attr :position-data
                                    :val position-data
                                    :ignore-touched true
                                    :ignore-geometry true}]})))]
        (when (and (= page-id (:current-page-id state)) (seq changes))
          (rx/of (dch/commit-changes
                  (cond-> {:redo-changes changes :undo-changes []
                           :save-undo? false
                           :tags #{:position-data}
                           :revision-tags #{:derived/position-data}
                           ::dch/resolve-revision-undo-group
                           (partial get-position-data-revision-group commits objects page-id)
                           :skip-component-sync? true
                           :ignore-save-lock true}
                    locked?
                    (assoc ::dch/derived-from context)))))))))

(defn- workspace-initialized
  [file-id]
  (ptk/reify ::workspace-initialized
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (assoc :workspace-undo {})
          (assoc :workspace-ready file-id)))

    ptk/WatchEvent
    (watch [_ state _]
      ;; Both need the whole file; `pages-loaded` runs them otherwise
      (if (dwpp/loading? state file-id)
        (rx/empty)
        (rx/of (dp/check-open-plugin)
               (fdf/fix-deleted-fonts-for-local-library file-id))))))

(defn- compute-shape-stats
  "Compute shape statistics in a single pass over pages-index.
   Returns {:num-shapes N :max-shapes-per-page M}"
  [pages-index]
  (reduce-kv
   (fn [acc _page-id page]
     (let [n (count (:objects page))]
       (-> acc
           (update :num-shapes + n)
           (update :max-shapes-per-page max n))))
   {:num-shapes 0
    :max-shapes-per-page 0}
   pages-index))

(defn compute-file-stats
  "Compute file statistics. Returns a map of stats without event keys."
  [state file-id]
  (let [file         (dsh/lookup-file state file-id)
        file-data    (:data file)
        libraries    (refs/select-libraries (:files state) file-id)
        pages-index  (:pages-index file-data)
        {:keys [num-shapes max-shapes-per-page]} (compute-shape-stats pages-index)
        n-pages      (count (:pages file-data))
        n-components (reduce-kv (fn [n _ c] (if (:deleted c) n (inc n)))
                                0 (:components file-data))
        n-linked-libs (dec (count libraries))
        tokens-lib   (:tokens-lib file-data)
        n-tokens     (if (some? tokens-lib)
                       (count (ctob/get-all-tokens tokens-lib))
                       0)]
    {:num-pages n-pages
     :num-shapes num-shapes
     :avg-shapes-per-page (if (pos? n-pages)
                            (mth/round (/ num-shapes n-pages))
                            0)
     :max-shapes-per-page max-shapes-per-page
     :num-components n-components
     :num-linked-libraries (max 0 n-linked-libs)
     :is-library (:is-shared file)
     :num-tokens n-tokens}))

(defn- emit-workspace-file-stats
  [file-id team-id]
  (ptk/reify ::emit-workspace-file-stats
    ptk/WatchEvent
    (watch [_ state _]
      (let [stats (compute-file-stats state file-id)]
        (rx/of (ev/event (assoc stats
                                ::ev/name "open-workspace-file"
                                ::ev/origin "workspace"
                                :file-id file-id
                                :team-id team-id
                                :renderer (features/get-active-renderer state))))))))

(defn- restore-pending-changes
  "Applies the edits still waiting to be saved to a freshly loaded `file`.
  An edit that no longer applies to the loaded data leaves the file as the
  server sent it; the save queue keeps the edits either way."
  [state file]
  (let [changes (dps/pending-file-changes state file)]
    (if (empty? changes)
      file
      (try
        (update file :data cpc/process-changes changes false)
        (catch :default cause
          (log/wrn :hint "unable to restore pending changes"
                   :file-id (dm/str (:id file))
                   :cause cause)
          file)))))

(defn- bundle-fetched
  [{:keys [file file-id thumbnails pending] :as bundle}]
  (let [compensation-skipped (volatile! false)]
    (ptk/reify ::bundle-fetched
      IDeref
      (-deref [_] bundle)

      ptk/UpdateEvent
      (update [_ state]
        (let [[state skipped?] (dps/prepare-file-load state file)
              restored         (restore-pending-changes state file)]
          (vreset! compensation-skipped skipped?)
          (-> state
              (assoc :thumbnails (d/update-vals thumbnails (fn [uri] {:uri uri :rendered-at nil})))
              (update :files assoc file-id restored)
              (dps/forget-other-versions file)
              (dps/file-base-loaded file)
              (dwpp/start file-id (keys pending)))))

      ptk/WatchEvent
      (watch [_ _ _]
        (if @compensation-skipped
          (rx/of (dps/notify-kept-compensations))
          (rx/empty))))))

(declare clear-version-preview)
(declare resume-plugin-restore)

(defn get-live-file-for-restore
  [state]
  (or (get-in state [:workspace-versions :backup])
      (dsh/lookup-file state)))

(defn- restore-read-current?
  [state restore-read]
  (let [restore (dch/get-active-restore state)]
    (and (= (:opening restore-read) (select-keys state [:current-file-id :workspace-load-id]))
         (= (:id restore-read) (get-in state [:workspace-versions :restore-read :id]))
         (if-let [token (:token restore-read)]
           (and (= token (:token restore)) (= :loading (:phase restore)))
           (not (dch/restore-edit-blocked? state (:current-file-id state)))))))

(defn- get-covered-plugin-confirmation
  [state {:keys [covered-plugin]}]
  (when (= covered-plugin (get-in state [:workspace-versions :plugin-restore :id]))
    covered-plugin))

(defn- report-restore-read-error
  [state {:keys [opening token] :as restore-read} cause]
  (let [confirmation-id (get-covered-plugin-confirmation state restore-read)]
    (rx/concat
     (if confirmation-id
       (rx/of (ptk/data-event ::plugin-restore-failed
                              {:opening opening :confirmation-id confirmation-id :cause cause}))
       (rx/empty))
     ;; A direct read failure still follows the direct error path. Its gate
     ;; and any newer plugin confirmation remain in state.
     (if (or token (nil? confirmation-id))
       (rx/throw cause)
       (rx/empty)))))

(defn- plugin-restore-installed
  [state opening confirmation-id same-version]
  (let [file (get-live-file-for-restore state)
        page-id (:current-page-id state)]
    (ptk/data-event ::plugin-restore-installed
                    {:opening opening
                     :confirmation-id confirmation-id
                     :file-id (:id file)
                     :vern (:vern file)
                     :page-id (if (dsh/lookup-page state (:id file) page-id)
                                page-id
                                (first (get-in file [:data :pages])))
                     :same-version same-version})))

(defn- restored-bundle-fetched
  [restore-read {:keys [file file-id] :as bundle}]
  (let [install   (bundle-fetched bundle)
        outcome   (volatile! nil)
        plugin    (volatile! nil)
        current?  #(restore-read-current? % restore-read)
        covered?  #(get-covered-plugin-confirmation % restore-read)
        finish    (fn [state]
                    (cond-> (update state :workspace-versions dissoc :restore-read)
                      (covered? state) (update :workspace-versions dissoc :plugin-restore)))]
    (ptk/reify ::restored-bundle-fetched
      ptk/UpdateEvent
      (update [_ state]
        (if (current? state)
          (let [live         (get-live-file-for-restore state)
                replaced     (:replaced restore-read)
                plugin?      (nil? (:token restore-read))
                confirmation (dch/get-active-restore state)
                same-version (and plugin? (= (:vern file) (:vern live)))]
            (if (and (= file-id (:id file))
                     (int? (:vern file))
                     (not= (:vern file) (:vern replaced))
                     (int? (:revn file))
                     (> (:revn file) (:revn replaced -1))
                     (or same-version (>= (:revn file) (or (:revn live) 0)))
                     (some? (:data file)))
              (if same-version
                (do (vreset! outcome :same-version) state)
                (do
                  (vreset! outcome :installed)
                  (when (covered? state)
                    (vreset! plugin (:covered-plugin restore-read)))
                  (cond-> (-> (ptk/update install state)
                              (assoc :workspace-undo {})
                              (clear-version-preview))
                    (and plugin? (= :confirm-restore (:phase confirmation)))
                    (assoc-in [:workspace-versions :restore] confirmation)
                    (covered? state)
                    (update :workspace-versions dissoc :plugin-restore))))
              (do
                (vreset! outcome :stale-file)
                state)))
          state))

      ptk/WatchEvent
      (watch [_ state stream]
        (case @outcome
          :installed
          (do
            ;; The replacement can reuse a page ID that was already scanned.
            (fdf/clear-fixed-pages-state)
            (rx/concat
             (ptk/watch install state stream)
             ;; Existing bundle consumers only see a result that installed.
             (rx/of (ptk/data-event ::bundle-fetched bundle))
             (when @plugin
               (rx/of (plugin-restore-installed state (:opening restore-read) @plugin false)))
             (when-let [page-id (:current-page-id state)]
               (rx/of (dwpg/initialize-page file-id page-id)))
             (when (:token restore-read)
               (rx/of (resume-plugin-restore)))))

          :same-version
          (let [installed (volatile! nil)
                finish    (fn [state]
                            (when (covered? state)
                              (vreset! installed (plugin-restore-installed
                                                  state (:opening restore-read)
                                                  (:covered-plugin restore-read) true)))
                            (finish state))]
            (rx/merge
             ;; `finish` is called only by the update that actually settles the read.
             (->> stream
                  (rx/filter (ptk/type? ::dps/reconcile-plugin-restore-read))
                  (rx/map (fn [_] @installed))
                  (rx/filter some?)
                  (rx/take 1)
                  (rx/take-until
                   (rx/filter #(contains? #{::initialize-workspace ::finalize-workspace ::initialize-file}
                                          (ptk/type %))
                              stream)))
             (rx/of (dps/reconcile-plugin-restore-read file current? finish))))

          :stale-file
          (report-restore-read-error state restore-read
                                     (ex-info "Restore did not load a newer file version"
                                              {:type :internal :code :stale-restored-file}))

          (rx/empty))))))

(defn- finish-loading
  []
  (ptk/reify ::finish-loading
    ptk/UpdateEvent
    (update [_ state]
      (dwpp/finish state))))

(defn- pages-loaded
  "Emitted once the last pending page arrived: leaves the read-only mode,
  applies the remote changes received in the meantime and runs what needs
  the whole file or was refused while it was incomplete."
  [file-id]
  (ptk/reify ::pages-loaded
    ptk/WatchEvent
    (watch [_ state _]
      (let [changes (dm/get-in state [:workspace-pending-pages :changes])
            page-id (:current-page-id state)]
        (fdf/clear-fixed-pages-state)
        (rx/concat
         (rx/of (finish-loading))
         (rx/from (mapv dwn/handle-file-change changes))
         (rx/of (fdf/fix-deleted-fonts-for-local-library file-id))
         (if page-id
           (rx/of (fdf/fix-deleted-fonts-for-page file-id page-id)
                  (update-page-position-data file-id page-id))
           (rx/empty))
         (rx/of (dp/check-open-plugin)))))))

(def ^:private pending-pages-gap-ms 100)

(defn- page-painted
  "Emits once, when the renderer has painted the current page or, if that
  is never notified, after `timeout-ms`."
  [stream timeout-ms]
  (->> (rx/merge
        (rx/filter (ptk/type? ::wasm.api/page-painted) stream)
        (->> (rx/of :timeout)
             (rx/delay timeout-ms)))
       (rx/take 1)))

(defn- fetch-pending-pages
  "Downloads the remaining pages once the visible one is on screen: decoding
  them blocks the main thread, so starting earlier delays the first paint."
  [file-id pending]
  (ptk/reify ::fetch-pending-pages
    ptk/WatchEvent
    (watch [_ state stream]
      (let [stopper-s  (rx/filter #(or (ptk/type? ::finalize-workspace %)
                                       (ptk/type? ::fetch-bundle %))
                                  stream)
            ;; The SVG renderer does not notify when it has painted
            timeout-ms (if (features/active-feature? state "render-wasm/v1")
                         20000
                         3000)]
        (->> (rx/concat
              (->> (page-painted stream timeout-ms)
                   (rx/merge-map
                    (fn [_]
                      (fpmap/resolve-pages file-id pending pending-pages-gap-ms)))
                   (rx/map (fn [[page-id page]]
                             (dwpp/page-loaded file-id page-id page))))
              (rx/of (pages-loaded file-id)))
             (rx/take-until stopper-s))))))

(defn zoom-to-frame
  []
  (ptk/reify ::zoom-to-frame
    ptk/WatchEvent
    (watch [_ state _]
      (let [params (rt/get-params state)
            board-id (get params :board-id)
            board-id (cond
                       (vector? board-id) board-id
                       (string? board-id) [board-id])
            frames-id (->> board-id
                           (map uuid/uuid)
                           (into (d/ordered-set)))]
        (rx/of (dws/select-shapes frames-id)
               dwz/zoom-to-selected-shape)))))

;; FIXME: rename to `fetch-file`
(defn- fetch-bundle
  "Multi-stage file bundle fetch coordinator"
  [file-id features restore-read]
  (ptk/reify ::fetch-bundle
    ptk/WatchEvent
    (watch [_ state stream]
      (when (or (nil? restore-read) (restore-read-current? state restore-read))
        (log/debug :hint "fetch bundle" :file-id (dm/str file-id))

        (let [stopper-s (rx/filter #(or (ptk/type? ::finalize-workspace %)
                                        (and restore-read (ptk/type? ::initialize-workspace %)))
                                   stream)
              restore-read (when restore-read
                             (assoc restore-read :covered-plugin
                                    (get-in state [:workspace-versions :plugin-restore :id])))
              fresh-read (or restore-read (contains? cf/flags :file-catch-up))
              params    (cond-> {:id file-id :features features}
                          fresh-read (with-meta {::rp/cache "no-store"}))]
          (->> (rx/zip (rp/cmd! :get-file params)
                       (get-file-object-thumbnails file-id))
               (rx/take 1)
               (rx/mapcat
                (fn [[file thumbnails]]
                  (let [;; Queued local edits and catch-up rows may touch any
                        ;; page, and restores and reloads keep the user
                        ;; working, so all of them need the whole file.
                        partial? (and (not fresh-read)
                                      (nil? (:workspace-ready state))
                                      (empty? (dps/pending-file-changes state file)))
                        page-id  (dwpp/initial-page-id (:data file)
                                                       (:page-id (rt/get-params state)))
                        pending  (if partial?
                                   (into {}
                                         (filter (comp t/pointer? val))
                                         (dissoc (:pages-index (:data file)) page-id))
                                   {})]
                    (->> (resolve-file file (when partial? [page-id]))
                         (rx/map (fn [file]
                                   (log/trace :hint "file resolved" :file-id file-id)
                                   {:file (cond-> file
                                            fresh-read (vary-meta assoc ::dps/fresh-file-read true))
                                    :file-id file-id
                                    :features features
                                    :pending pending
                                    :thumbnails thumbnails}))))))
               (rx/mapcat
                (fn [{:keys [pending] :as bundle}]
                  (if restore-read
                    (rx/of (restored-bundle-fetched restore-read bundle))
                    (cond-> (rx/of (bundle-fetched bundle))
                      (seq pending)
                      (rx/concat (rx/of (fetch-pending-pages file-id pending)))))))
               (rx/catch (fn [cause]
                           (if restore-read
                             (rx/of (ptk/reify ::restore-read-failed
                                      ptk/WatchEvent
                                      (watch [_ state _]
                                        (when (restore-read-current? state restore-read)
                                          (report-restore-read-error state restore-read cause)))))
                             (rx/throw cause))))
               (rx/take-until stopper-s)))))))

(defn initialize-file
  ([team-id file-id] (initialize-file team-id file-id nil))
  ([team-id file-id restore-read]
   (assert (uuid? team-id) "expected valud uuid for `team-id`")
   (assert (uuid? file-id) "expected valud uuid for `file-id`")

   (ptk/reify ::initialize-file
     ptk/WatchEvent
     (watch [_ state _]
       (when (or (nil? restore-read) (restore-read-current? state restore-read))
         (let [features (features/get-enabled-features state team-id)]
           (log/dbg :hint "initialize-file"
                    :team-id (dm/str team-id)
                    :file-id (dm/str file-id))
           (rx/of (fetch-bundle file-id features restore-read)))))

     ptk/EffectEvent
     (effect [_ state _]
       (when (and restore-read (restore-read-current? state restore-read))
         (dwth/clear-queue!))))))

(defn resume-plugin-restore
  "Load the confirmed plugin restore when no direct restore owns the gate."
  []
  (let [started (volatile! nil)]
    (ptk/reify ::resume-plugin-restore
      ptk/UpdateEvent
      (update [_ state]
        (let [{:keys [opening replaced]} (get-in state [:workspace-versions :plugin-restore])
              file-id (:current-file-id state)]
          (if (and (= opening (select-keys state [:current-file-id :workspace-load-id]))
                   (not (dch/restore-edit-blocked? state file-id)))
            (let [request {:opening opening :replaced replaced :id (uuid/next)}]
              (vreset! started request)
              (assoc-in state [:workspace-versions :restore-read] request))
            state)))
      ptk/WatchEvent
      (watch [_ state _]
        (when-let [request @started]
          (rx/of (initialize-file (:current-team-id state) (:current-file-id state) request)))))))

(defn clear-version-preview
  "Drops the historical session without replacing the displayed file."
  [state]
  (let [preview-id (dm/get-in state [:workspace-global :preview-id])
        read-only  (dm/get-in state [:workspace-versions :preview :prior-read-only])
        locked?    (dm/get-in state [:workspace-global :persistence-lock])
        lost?      (dm/get-in state [:render-state :lost])
        state      (-> state
                       (d/update-in-when [:workspace-versions] dissoc :backup :preview :restore :restore-read)
                       (d/update-in-when [:workspace-global] dissoc :preview-id))]
    (if preview-id
      (cond
        locked?
        (assoc-in state [:workspace-global :persistence-lock :read-only?] (boolean read-only))

        lost?
        (assoc-in state [:render-state :pre-context-lost-read-only?] read-only)

        (some? read-only)
        (assoc-in state [:workspace-global :read-only?] read-only)

        :else
        (update state :workspace-global dissoc :read-only?))
      state)))

(defmethod ptk/resolve ::replace-restored-file
  [_ {:keys [id] :as file}]
  (ptk/reify ::replace-restored-file
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (clear-version-preview)
          (assoc-in [:files id] file)
          (assoc :workspace-undo {})
          (update :workspace-local dissoc :edition :edit-path)
          (assoc-in [:workspace-local :selected] (d/ordered-set))))))

(defn finalize-edit-watchers
  "Stops the watchers started by `initialize-edit-watchers`."
  []
  (ptk/reify ::finalize-edit-watchers
    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (dwsl/finalize-shape-layout)
             (dwtxt/finalize-text-reflow)))))

(defn initialize-edit-watchers
  "Starts the watchers that react to edits while a file is open: the undo
  stack, layout updates, text reflow and the WASM text measurements. They run
  until `finalize-edit-watchers`, or until this event comes again (a file
  reload), which replaces them. Tests that drive edits without the whole
  workspace start them too, so they see the same reactions as the app."
  []
  (ptk/reify ::initialize-edit-watchers
    ptk/WatchEvent
    (watch [_ state stream]
      (let [stopper-s            (rx/filter #(contains? #{::finalize-edit-watchers
                                                          ::initialize-edit-watchers
                                                          ::initialize-workspace}
                                                        (ptk/type %))
                                            stream)
            render-wasm-enabled? (features/active-feature? state "render-wasm/v1")
            render-wasm-ready?   #(and render-wasm-enabled?
                                       (wasm-state/ready?))]
        (rx/merge
         ;; Stop the layout and text watchers a previous start left running.
         (rx/of (dwsl/finalize-shape-layout)
                (dwtxt/finalize-text-reflow)
                (dwsl/initialize-shape-layout)
                (dwtxt/initialize-text-reflow))
         (->> (rx/merge
               ;; Resize auto-grow text shapes whose selrect does not match
               ;; the WASM text layout (on page load or once their fonts
               ;; finish loading). These automatic heals record no undo
               ;; step, so Ctrl+Z reverts the user's own last edit.
               (->> stream
                    (rx/filter (ptk/type? :app.render-wasm.api/stale-text-selrects))
                    (rx/map deref)
                    (rx/map (fn [{:keys [ids]}]
                              (dwwt/resize-wasm-text-all ids {:skip-component-sync? true
                                                              :save-undo? false}))))

               (let [local-commits-s
                     (->> stream
                          (rx/filter dch/commit?)
                          (rx/filter render-wasm-ready?)
                          (rx/map deref)
                          (rx/filter #(and (= :local (:source %))
                                           (not (contains? (:tags %) :position-data))))
                          (rx/filter (complement empty?)))

                     notifier-s
                     (rx/merge
                      (->> local-commits-s (rx/debounce 1000))
                      (->> stream (rx/filter #(or (dps/force-persist? %)
                                                  (= % ::layout-texts)))))

                     objects-s
                     (rx/from-atom refs/workspace-page-objects {:emit-current-value? true})

                     current-page-id-s
                     (rx/from-atom refs/current-page-id {:emit-current-value? true})]

                 (->> local-commits-s
                      (rx/buffer-until notifier-s)
                      (rx/with-latest-from objects-s)
                      (rx/with-latest-from current-page-id-s)
                      (rx/map
                       (fn [[[commits objects] page-id]]
                         (commit-text-position-data commits objects page-id)))))

               (dwu/watch-commits stream))
              (rx/take-until stopper-s)))))))

(defn initialize-workspace
  [team-id file-id]
  (assert (uuid? team-id) "expected valud uuid for `team-id`")
  (assert (uuid? file-id) "expected valud uuid for `file-id`")

  (ptk/reify ::initialize-workspace
    ptk/UpdateEvent
    (update [_ state]
      (let [backup (dm/get-in state [:workspace-versions :backup])
            ;; A reload can skip finalize-workspace. Do not leave the
            ;; historical data in :files as the new opening's live file.
            state  (cond-> state
                     (and backup (= (:id backup) (:current-file-id state)))
                     (assoc-in [:files (:id backup)] backup))]
        (-> state
            (clear-version-preview)
            (d/update-in-when [:workspace-versions] dissoc :plugin-restore)
            (assoc :recent-colors (:recent-colors storage/user))
            (assoc :recent-fonts (:recent-fonts storage/user))
            (assoc :current-file-id file-id)
            (assoc :workspace-load-id (uuid/next))
            (assoc :workspace-presence {})
            (update :workspace-global dissoc :default-font)
            (update :comments-local dcmt/merge-persisted-filters))))

    ptk/WatchEvent
    (watch [_ state stream]
      ;; Fresh deleted-font scan memo for this file open (also covers reload).
      (fdf/clear-fixed-pages-state)
      (let [;; A reload starts a new `initialize-workspace`, which replaces these streams
            stoper-s     (rx/filter #(or (ptk/type? ::finalize-workspace %)
                                         (ptk/type? ::initialize-workspace %))
                                    stream)
            rparams      (rt/get-params state)
            features     (features/get-enabled-features state team-id)
            render-wasm-enabled? (features/active-feature? state "render-wasm/v1")]

        (log/debug :hint "initialize-workspace"
                   :team-id (dm/str team-id)
                   :file-id (dm/str file-id))

        (rx/concat
         (rx/of (finalize-edit-watchers))
         (->> (rx/merge
               (rx/concat
                ;; Fetch all essential data that should be loaded before the file
                (rx/merge
                 (if ^boolean render-wasm-enabled?
                   (->> (rx/from @wasm/module)
                        (rx/filter true?)
                        (rx/tap (fn [_]
                                  (let [event (ug/event "penpot:wasm:loaded")]
                                    (ug/dispatch! event))))
                        (rx/ignore))
                   (rx/empty))

                 (->> stream
                      (rx/filter (ptk/type? ::df/fonts-loaded))
                      (rx/take 1)
                      (rx/ignore))

                 (rx/of (ntf/hide)
                        (dcmt/retrieve-comment-threads file-id)
                        (dcmt/fetch-profiles)
                        (df/fetch-fonts team-id)))

                ;; Once the essential data is fetched, lets proceed to
                ;; fetch the file bundle
                (rx/of (initialize-file team-id file-id)))

               (->> stream
                    (rx/filter (ptk/type? ::bundle-fetched))
                    (rx/take 1)
                    (rx/map deref)
                    (rx/mapcat
                     (fn [{:keys [file]}]
                       (log/debug :hint "bundle fetched"
                                  :team-id (dm/str team-id)
                                  :file-id (dm/str file-id))

                       (rx/of (dpj/initialize-project (:project-id file))
                              (dwn/initialize team-id file-id)
                              (initialize-edit-watchers)
                              (dwtc/initialize file-id)
                              (dwtpr/initialize)
                              (fetch-libraries file-id features)
                              (-> (workspace-initialized file-id)
                                  (with-meta {:team-id team-id
                                              :file-id file-id}))))))

               ;; Install dev perf observers once the workspace is ready
               (when (contains? cf/flags :perf-logs)
                 (->> stream
                      (rx/filter (ptk/type? ::workspace-initialized))
                      (rx/take 1)
                      (rx/tap (fn [_] (perf/setup)))))

               (->> stream
                    (rx/filter (ptk/type? ::dps/persistence-notification))
                    (rx/take 1)
                    (rx/map dwc/set-workspace-visited))

               ;; Emit audit event with file statistics once all libraries are resolved
               (->> stream
                    (rx/filter (ptk/type? ::all-libraries-resolved))
                    (rx/take 1)
                    (rx/map #(emit-workspace-file-stats file-id team-id)))

               (when-let [component-id (some-> rparams :component-id uuid/parse)]
                 (->> stream
                      (rx/filter (ptk/type? ::workspace-initialized))
                      (rx/observe-on :async)
                      (rx/take 1)
                      (rx/map #(dwl/go-to-local-component :id component-id :update-layout? (:update-layout rparams)))))

               (when (:board-id rparams)
                 (->> stream
                      (rx/filter (ptk/type? ::dwv/initialize-viewport))
                      (rx/take 1)
                      (rx/map zoom-to-frame)))

               (when-let [comment-id (some-> rparams :comment-id uuid/parse)]
                 (->> stream
                      (rx/filter (ptk/type? ::workspace-initialized))
                      (rx/observe-on :async)
                      (rx/take 1)
                      (rx/map #(dwcm/navigate-to-comment-id comment-id))))

               ;; Keep comment thread positions in sync on undo/redo
               (rx/of (dwcm/watch-comment-thread-position-changes stoper-s)))

              (rx/take-until stoper-s)))))

    ptk/EffectEvent
    (effect [_ _ _]
      (let [name (dm/str "workspace-" file-id)]
        (unchecked-set ug/global "name" name)))))

(defn finalize-workspace
  [_team-id file-id]
  (ptk/reify ::finalize-workspace
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          ;; FIXME: revisit
          (dissoc
           :current-file-id
           :workspace-pending-pages
           :workspace-ready
           :workspace-editor-state
           :workspace-load-id
           :workspace-wasm-editor-styles
           :workspace-media-objects
           :workspace-presence
           :workspace-tokens
           :workspace-undo
           :workspace-versions)
          (update :workspace-global dissoc :read-only? :preview-id :default-font
                  :persistence-lock)
          (assoc-in [:workspace-global :options-mode] :design)
          (update :files d/update-vals #(dissoc % :data))))

    ptk/WatchEvent
    (watch [_ state _]
      (t/clear-uuid-cache)
      ;; Drop deleted-font page memo so the next open can remap after a
      ;; font upload that landed while this file was closed.
      (fdf/clear-fixed-pages-state)
      (let [project-id (:current-project-id state)]
        (rx/of (dwn/finalize file-id)
               (dpj/finalize-project project-id)
               (finalize-edit-watchers)
               (dwtc/finalize)
               (dwtpr/finalize)
               (dwcl/stop-picker)
               (dwc/set-workspace-visited)
               (modal/hide)
               (ntf/hide))))))

(defn- reload-current-file
  []
  (ptk/reify ::reload-current-file
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id (:current-file-id state)
            team-id (:current-team-id state)]
        (rx/of (initialize-workspace team-id file-id))))))

;; Make this event callable through dynamic resolution
(defmethod ptk/resolve ::reload-current-file [_ _] (reload-current-file))

(defn- refresh-reconciled-viewport
  [file-id page-id load-id]
  (ptk/reify ::refresh-reconciled-viewport
    ptk/EffectEvent
    (effect [_ state _]
      (when (and (= file-id (:current-file-id state))
                 (= page-id (:current-page-id state))
                 (= load-id (:workspace-load-id state))
                 (not (dm/get-in state [:workspace-global :preview-id]))
                 (wasm.api/initialized?))
        (let [page           (dsh/lookup-page state file-id page-id)
              {:keys [zoom vbox]} (:workspace-local state)]
          (when (and page vbox)
            (let [objects (:objects page)
                  focus   (into (d/ordered-set)
                                (filter #(contains? objects %))
                                (:workspace-focus-selected state))]
              (wasm.api/initialize-viewport
               (cff/focus-objects objects focus)
               (d/check-num zoom 1) vbox
               :background (get page :background clr/canvas)
               ;; A new local or remote edit must not be overwritten by a
               ;; later chunk from this snapshot.
               :force-sync true))))))))

(defn- refresh-reconciled-thumbnails
  [state file-id wasm? missing-thumbnail-ids]
  (let [page-id (:current-page-id state)]
    (->> (rx/from (keys (:thumbnails state)))
         (rx/filter #(thc/file-id? % file-id))
         (rx/map
          (fn [object-id]
            (let [{thumbnail-page-id :page-id :keys [frame-id tag]} (thc/parse-object-id object-id)
                  shape (get (dsh/lookup-page-objects state file-id thumbnail-page-id) frame-id)]
              (cond
                (and (nil? shape) (contains? missing-thumbnail-ids object-id))
                (dwth/clear-thumbnail file-id object-id)

                (and shape wasm? (= tag "component") (ctc/main-instance? shape))
                (dwth.wasm/render-thumbnail file-id thumbnail-page-id frame-id)

                (and shape (not wasm?) (= page-id thumbnail-page-id))
                (dwth/update-thumbnail file-id thumbnail-page-id frame-id tag "reconciled-file")))))
         (rx/filter some?)
         ;; Clear-thumbnail batches deletes by watching subsequent clears.
         (rx/observe-on :async))))

(defmethod ptk/resolve ::reconciled-library-effects
  [_ {:keys [file-id library-change tokens-changed] :as params}]
  (ptk/reify ::reconciled-library-effects
    ptk/WatchEvent
    (watch [_ state _]
      (let [context                (select-keys params [:file-id :load-id :vern])
            {:keys [is-shared]} (dsh/lookup-file state file-id)]
        ;; The installed metadata is current, but a reconciled message may
        ;; describe an earlier save while shared.
        (if (dwtp/reconciliation-context-current? state context)
          (rx/from
           (cond-> []
             (or library-change is-shared) (conj (dwl/notify-sync-file))
             tokens-changed (conj (dwtp/propagate-workspace-tokens {:context context :recovery true}))))
          (rx/empty))))))

(defmethod ptk/resolve ::reconciled-file
  [_ {:keys [file-id tokens-changed consumer-context missing-thumbnail-ids] :as params}]
  (ptk/reify ::reconciled-file
    ptk/UpdateEvent
    (update [_ state]
      (let [page-id (:current-page-id state)]
        (if (and (= file-id (:current-file-id state))
                 (some? page-id)
                 (not (dm/get-in state [:workspace-global :preview-id])))
          (dsh/update-page state file-id page-id #(update % :objects ctst/update-page-index))
          state)))

    ptk/WatchEvent
    (watch [_ state stream]
      (let [current-file-id (:current-file-id state)
            page-id         (:current-page-id state)
            file            (dsh/lookup-file state file-id)
            stopper-s       (rx/filter #(or (ptk/type? ::finalize-workspace %)
                                            (ptk/type? ::initialize-workspace %))
                                       stream)]
        (cond
          (or (nil? current-file-id) (nil? (:data file)))
          (rx/empty)

          (= current-file-id file-id)
          (if (dm/get-in state [:workspace-global :preview-id])
            (rx/empty)
            (let [page  (dsh/lookup-page state file-id page-id)
                  wasm? (features/active-feature? state "render-wasm/v1")]
              (->> (rx/merge
                    (when page
                      (->> (mw/ask! {:cmd :index/initialize :page page})
                           (rx/ignore)))
                    (when (and page wasm? (wasm.api/initialized?))
                      (let [refresh (refresh-reconciled-viewport file-id page-id (:workspace-load-id state))]
                        (if @wasm.api/shapes-loading?
                          ;; Finish any bulk load of the old shapes before
                          ;; replacing the pool with the live page.
                          (->> (rx/from-event ug/document "penpot:wasm:set-objects")
                               (rx/filter (fn [_] (not @wasm.api/shapes-loading?)))
                               (rx/take 1)
                               (rx/map (constantly refresh))
                               (rx/take-until (rx/filter (ptk/type? ::dwpg/finalize-page) stream)))
                          (rx/of refresh))))
                    (refresh-reconciled-thumbnails state file-id wasm? missing-thumbnail-ids)
                    (rx/of (ptk/event ::reconciled-library-effects params))
                    (when (and page-id (nil? page))
                      (when-let [next-page-id (first (get-in file [:data :pages]))]
                        (rx/of (dcm/go-to-workspace :file-id file-id :page-id next-page-id ::rt/replace true)))))
                   (rx/take-until stopper-s))))

          (= current-file-id (:library-of file))
          (->> (rx/merge
                (when-not (dm/get-in state [:workspace-global :preview-id])
                  (rx/of (dwl/notify-sync-file)))
                (when (and tokens-changed consumer-context)
                  (rx/of (dwtp/propagate-workspace-tokens {:context consumer-context :recovery true})))
                (->> (ptk/watch (dwl/fetch-library-thumbnails file-id) state stream)
                     (rx/catch rx/empty)))
               (rx/take-until stopper-s))

          :else
          (rx/empty))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; WORKSPACE File Actions
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; FIXME: move to common
(defn rename-file
  [id name]
  {:pre [(uuid? id) (string? name)]}
  (let [name (dm/truncate name 200)]
    (ptk/reify ::rename-file
      IDeref
      (-deref [_]
        {::ev/origin "workspace" :id id :name name})

      ptk/UpdateEvent
      (update [_ state]
        (let [file-id (:current-file-id state)]
          (assoc-in state [:files file-id :name] name)))

      ptk/WatchEvent
      (watch [_ _ _]
        (let [params {:id id :name name}]
          (->> (rp/cmd! :rename-file params)
               (rx/ignore)))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Workspace State Manipulation
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; --- Layout Flags

(dm/export layout/toggle-layout-flag)
(dm/export layout/remove-layout-flag)

;; --- Profile

(defn update-nudge
  [{:keys [big small] :as params}]
  (ptk/reify ::update-nudge
    IDeref
    (-deref [_] (d/without-nils params))

    ptk/UpdateEvent
    (update [_ state]
      (update-in state [:profile :props :nudge]
                 (fn [nudge]
                   (cond-> nudge
                     (number? big) (assoc :big big)
                     (number? small) (assoc :small small)))))

    ptk/WatchEvent
    (watch [_ state _]
      (let [nudge (get-in state [:profile :props :nudge])]
        (rx/of (du/update-profile-props {:nudge nudge}))))))

;; --- Set element options mode

(dm/export layout/set-options-mode)

;; --- Tooltip

(defn assign-cursor-tooltip
  [content]
  (ptk/reify ::assign-cursor-tooltip
    ptk/UpdateEvent
    (update [_ state]
      (if (string? content)
        (assoc-in state [:workspace-global :tooltip] content)
        (assoc-in state [:workspace-global :tooltip] nil)))))

;; --- Update Shape Attrs

;; FIXME: rename to update-shape-generic-attrs because on the end we
;; only allow here to update generic attrs
(defn update-shape
  [id attrs]
  (assert (uuid? id) "expected valid uuid for `id`")
  (let [attrs (cts/check-shape-generic-attrs attrs)]
    (ptk/reify ::update-shape
      ptk/WatchEvent
      (watch [_ _ _]
        (rx/of (dwsh/update-shapes [id] #(merge % attrs)))))))

(defn start-rename-shape
  "Start shape renaming process"
  [id]
  (dm/assert! (uuid? id))
  (ptk/reify ::start-rename-shape
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:workspace-local :shape-for-rename] id))))

(defn end-rename-shape
  "End the ongoing shape rename process"
  ([] (end-rename-shape nil nil))
  ([shape-id name]
   (ptk/reify ::end-rename-shape
     ptk/UpdateEvent
     (update [_ state]
       ;; Remove rename state from workspace local state
       (update state :workspace-local dissoc :shape-for-rename))
     ptk/WatchEvent
     (watch [_ state _]
       (when-let [shape-id (d/nilv shape-id (dm/get-in state [:workspace-local :shape-for-rename]))]
         (let [shape        (dsh/lookup-shape state shape-id)
               name         (str/trim name)
               clean-name   (cpn/normalize-path-name name)
               component-id (:component-id shape)
               undo-id      (js/Symbol)]

           (cond
             ;; Variant formula edits go through rename-shape-or-variant.
             ;; A variant main must not fall through to a plain rename.
             (ctc/is-variant-main? shape)
             (rx/empty)

             (some? clean-name)
             (if (ctc/is-variant-container? shape)
               ;; Rename the full variant when it is a variant container
               (rx/of (dwva/rename-variant shape-id clean-name))
               (rx/of
                (dwu/start-undo-transaction undo-id)

                ;; Rename the component in case shape is a main instance.
                ;; Note that this needs to be done before the shape rename,
                ;; because the shape validation of the rename checks that the
                ;; main instance name matches its component.
                (when (and (some? component-id) (ctc/main-instance? shape))
                  (dwl/rename-component component-id clean-name))

                ;; Rename the shape if string is not empty/blank
                (update-shape shape-id {:name clean-name})
                (dwh/dehighlight-shape shape-id)
                (dwu/commit-undo-transaction undo-id))))))))))

(defn rename-shape-or-variant
  ([id name]
   (rename-shape-or-variant nil nil id name))
  ([file-id page-id id name]
   (ptk/reify ::rename-shape-or-variant
     ptk/WatchEvent
     (watch [_ state _]
       (let [file-id (d/nilv file-id (:current-file-id state))
             page-id (d/nilv page-id (:current-page-id state))
             shape   (-> (dsh/lookup-page-objects state file-id page-id)
                         (get id))
             name    (str/trim name)]
         (if (ctc/variant-formula-rename? shape name)
           (rx/of (dwva/rename-member (:component-id shape) (:variant-id shape) name))
           (rx/of (end-rename-shape id name))))))))

;; --- Update Selected Shapes attrs

(defn update-selected-shapes
  [attrs]
  (ptk/reify ::update-selected-shapes
    ptk/WatchEvent
    (watch [_ state _]
      (let [selected (dsh/lookup-selected state)]
        (rx/from (map #(update-shape % attrs) selected))))))

;; --- Delete Selected

(defn delete-selected
  "Deselect all and remove all selected shapes."
  []
  (ptk/reify ::delete-selected
    ptk/WatchEvent
    (watch [_ state _]
      (let [selected     (dsh/lookup-selected state)
            hover-guides (get-in state [:workspace-guides :hover])]
        (cond
          (d/not-empty? selected)
          (rx/of (dwsh/delete-shapes selected)
                 (dws/deselect-all))

          (d/not-empty? hover-guides)
          (rx/of (dwgu/remove-guides hover-guides)))))))


(defn cut-selected
  "Copy the selected shapes to the clipboard and delete them. The delete
  takes an undo group that the paste of these shapes joins while the cut is
  the last undo step, so one undo reverts the cut and the paste."
  []
  (ptk/reify ::cut-selected
    ptk/WatchEvent
    (watch [_ state _]
      (let [selected (dsh/lookup-selected state)]
        (if (d/not-empty? selected)
          (let [undo-group (uuid/next)]
            (rx/of (dwcp/copy-selected)
                   (dwcp/remember-cut undo-group)
                   (dwsh/delete-shapes nil selected {:undo-group undo-group})
                   (dws/deselect-all)))
          (rx/of (dwcp/copy-selected)
                 (delete-selected)))))))

;; --- Start renaming selected shape

(defn start-rename-selected
  "Rename selected shape."
  []
  (ptk/reify ::start-rename-selected
    ptk/WatchEvent
    (watch [_ state _]
      (let [selected (dsh/lookup-selected state)
            id       (first selected)]
        (when (= (count selected) 1)
          (rx/of (dcm/go-to-workspace :layout :layers)
                 (start-rename-shape id)))))))

;; --- Shape Vertical Ordering

(def valid-vertical-locations
  #{:up :down :bottom :top})

(defn vertical-order-selected
  ([loc]
   (vertical-order-selected loc nil))
  ([loc ids]
   (dm/assert!
    "expected valid location"
    (contains? valid-vertical-locations loc))
   (ptk/reify ::vertical-order-selected
     ptk/WatchEvent
     (watch [it state _]
       (let [page-id         (:current-page-id state)
             objects         (dsh/lookup-page-objects state page-id)
             selected-ids    (or ids (dsh/lookup-selected state))
             selected-shapes (map (d/getf objects) selected-ids)
             undo-id (js/Symbol)

             move-shape
             (fn [changes shape]
               (let [parent        (get objects (:parent-id shape))
                     sibling-ids   (:shapes parent)
                     current-index (d/index-of sibling-ids (:id shape))
                     index-in-selection (d/index-of selected-ids (:id shape))
                     new-index     (case loc
                                     :top (count sibling-ids)
                                     :down (max 0 (- current-index 1))
                                     :up (min (count sibling-ids) (+ (inc current-index) 1))
                                     :bottom index-in-selection)]
                 (pcb/change-parent changes
                                    (:id parent)
                                    [shape]
                                    new-index)))

             changes (reduce move-shape
                             (-> (pcb/empty-changes it page-id)
                                 (pcb/with-objects objects))
                             selected-shapes)]

         (rx/of (dwu/start-undo-transaction undo-id)
                (dch/commit-changes changes)
                (ptk/data-event :layout/update {:ids selected-ids})
                (dwu/commit-undo-transaction undo-id)))))))

(defn set-shape-index
  [file-id page-id id new-index]
  (ptk/reify ::set-shape-index
    ptk/WatchEvent
    (watch [it state _]
      (let [file-id         (or file-id (:current-file-id state))
            page-id         (or page-id (:current-page-id state))

            objects         (dsh/lookup-page-objects state file-id page-id)

            undo-id (js/Symbol)

            shape (get objects id)
            parent (get objects (:parent-id shape))

            current-index (d/index-of (:shapes parent) id)

            new-index
            (if (> new-index current-index)
              (inc new-index)
              new-index)

            changes
            (-> (pcb/empty-changes it page-id)
                (pcb/with-objects objects)
                (pcb/change-parent (:id parent) [shape] new-index))]

        (rx/of (dwu/start-undo-transaction undo-id)
               (dch/commit-changes changes)
               (ptk/data-event :layout/update {:ids [id]})
               (dwu/commit-undo-transaction undo-id))))))

(defn reorder-children
  [file-id page-id parent-id children]

  (ptk/reify ::reorder-children
    ptk/WatchEvent
    (watch [it state _]
      (let [file-id (or file-id (:current-file-id state))
            page-id (or page-id (:current-page-id state))
            objects (dsh/lookup-page-objects state file-id page-id)
            undo-id (js/Symbol)

            changes
            (-> (pcb/empty-changes it page-id)
                (pcb/with-objects objects)
                (pcb/reorder-children parent-id children))]

        (rx/of (dwu/start-undo-transaction undo-id)
               (dch/commit-changes changes)
               (ptk/data-event :layout/update {:ids [parent-id]})
               (dwu/commit-undo-transaction undo-id))))))

;; --- Change Shape Order (D&D Ordering)

(defn relocate-selected-shapes
  [parent-id to-index]
  (ptk/reify ::relocate-selected-shapes
    ptk/WatchEvent
    (watch [_ state _]
      (let [selected (dsh/lookup-selected state)]
        (rx/of (dwsh/relocate-shapes selected parent-id to-index))))))

(defn start-editing-selected
  []
  (ptk/reify ::start-editing-selected
    ptk/WatchEvent
    (watch [_ state _]
      (let [selected (dsh/lookup-selected state)
            objects  (dsh/lookup-page-objects state)]

        (condp = (count selected)
          0 (rx/empty)
          1 (let [{:keys [id type] :as shape} (get objects (first selected))]
              (case type
                :text
                (rx/of (dwe/start-edition-mode id))

                (:group :bool :frame)
                (let [shapes-ids (into (d/ordered-set) (get shape :shapes))]
                  (rx/of (dws/select-shapes shapes-ids)))

                :svg-raw
                nil

                (rx/of (dwe/start-edition-mode id)
                       (dwdp/start-path-edit id))))

          ;; When we have multiple shapes selected, instead of enter
          ;; on the edition mode, we proceed to select all children of
          ;; the selected shapes. Because we can't enter on edition
          ;; mode on multiple shapes and this is a fallback operation.
          (let [shapes-to-select
                (->> selected
                     (reduce
                      (fn [result shape-id]
                        (let [children (dm/get-in objects [shape-id :shapes])]
                          (if (empty? children)
                            (conj result shape-id)
                            (into result children))))
                      (d/ordered-set)))]
            (rx/of (dws/select-shapes shapes-to-select))))))))

(defn select-parent-layer
  []
  (ptk/reify ::select-parent-layer
    ptk/WatchEvent
    (watch [_ state _]
      (let [selected (dsh/lookup-selected state)
            objects (dsh/lookup-page-objects state)
            shapes-to-select
            (->> selected
                 (reduce
                  (fn [result shape-id]
                    (let [parent-id (dm/get-in objects [shape-id :parent-id])]
                      (if (and (some? parent-id)  (not= parent-id uuid/zero))
                        (conj result parent-id)
                        (conj result shape-id))))
                  (d/ordered-set)))]
        (rx/of (dws/select-shapes shapes-to-select))))))

;; --- Change Page Order (D&D Ordering)

(defn relocate-page
  [id index]
  (ptk/reify ::relocate-page
    ptk/WatchEvent
    (watch [it state _]
      (let [prev-index (-> (dsh/lookup-file-data state)
                           (get :pages)
                           (d/index-of id))
            changes    (-> (pcb/empty-changes it)
                           (pcb/move-page id index prev-index))]
        (rx/of (dch/commit-changes changes))))))

;; --- Shape / Selection Alignment and Distribution

(defn can-align? [selected objects]
  (cond
    (empty? selected) false
    (> (count selected) 1) true
    :else
    (not= uuid/zero (:parent-id (get objects (:id (first selected)))))))

(defn align-object-to-parent
  [objects object-id axis]
  (let [object     (get objects object-id)
        parent-id  (:parent-id (get objects object-id))
        parent     (get objects parent-id)]
    [(gal/align-to-parent object parent axis)]))

(defn align-objects-list
  [objects selected axis]
  (let [selected-objs (map #(get objects %) selected)
        rect (gsh/shapes->rect selected-objs)]
    (map #(gal/align-to-rect % rect axis) selected-objs)))

(defn align-objects
  ([axis]
   (align-objects axis nil))
  ([axis selected]
   (dm/assert!
    "expected valid align axis value"
    (contains? gal/valid-align-axis axis))

   (ptk/reify ::align-objects
     ptk/WatchEvent
     (watch [_ state _]
       (let [objects    (dsh/lookup-page-objects state)
             selected   (or selected (dsh/lookup-selected state))
             moved      (if (= 1 (count selected))
                          (align-object-to-parent objects (first selected) axis)
                          (align-objects-list objects selected axis))
             layout-ids (filterv (partial ctl/any-layout-descent-id? objects) selected)
             undo-id    (js/Symbol)]
         (when (can-align? selected objects)
           (rx/concat
            (rx/of (dwu/start-undo-transaction undo-id)
                   (dwt/position-shapes moved))
            (when (seq layout-ids)
              (rx/of (ptk/data-event :layout/update {:ids layout-ids})))
            (rx/of (dwu/commit-undo-transaction undo-id)))))))))

(defn can-distribute? [selected]
  (cond
    (empty? selected) false
    (< (count selected) 3) false
    :else true))

(defn distribute-objects
  ([axis]
   (distribute-objects axis nil))
  ([axis ids]
   (dm/assert!
    "expected valid distribute axis value"
    (contains? gal/valid-dist-axis axis))

   (ptk/reify ::distribute-objects
     ptk/WatchEvent
     (watch [_ state _]
       (let [page-id    (:current-page-id state)
             objects    (dsh/lookup-page-objects state page-id)
             selected   (or ids (dsh/lookup-selected state))
             moved      (-> (map #(get objects %) selected)
                            (gal/distribute-space axis))
             layout-ids (filterv (partial ctl/any-layout-descent-id? objects) selected)
             undo-id    (js/Symbol)]
         (when (can-distribute? selected)
           (rx/concat
            (rx/of (dwu/start-undo-transaction undo-id)
                   (dwt/position-shapes moved))
            (when (seq layout-ids)
              (rx/of (ptk/data-event :layout/update {:ids layout-ids})))
            (rx/of (dwu/commit-undo-transaction undo-id)))))))))

;; --- Shape Proportions

(defn set-shape-proportion-lock
  [id lock]
  (ptk/reify ::set-shape-proportion-lock
    ptk/WatchEvent
    (watch [_ _ _]
      (letfn [(assign-proportions [shape]
                (if-not lock
                  (assoc shape :proportion-lock false)
                  (-> (assoc shape :proportion-lock true)
                      (gpp/assign-proportions))))]
        (rx/of (dwsh/update-shapes [id] assign-proportions))))))

(defn toggle-proportion-lock
  []
  (ptk/reify ::toggle-proportion-lock
    ptk/WatchEvent
    (watch [_ state _]
      (let [page-id       (:current-page-id state)
            objects       (dsh/lookup-page-objects state page-id)
            selected      (dsh/lookup-selected state)
            selected-obj  (-> (map #(get objects %) selected))
            multi         (attrs/get-attrs-multi selected-obj [:proportion-lock])
            multi?        (= :multiple (:proportion-lock multi))]
        (if multi?
          (rx/of (dwsh/update-shapes selected #(assoc % :proportion-lock true)))
          (rx/of (dwsh/update-shapes selected #(update % :proportion-lock not))))))))

(defn workspace-focus-lost
  []
  (ptk/reify ::workspace-focus-lost
    ptk/UpdateEvent
    (update [_ state]
      ;; FIXME: remove the `?` from show-distances?
      (assoc-in state [:workspace-global :show-distances?] false))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Navigation
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn set-assets-section-open
  [file-id section open?]
  (ptk/reify ::set-assets-section-open
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:workspace-assets :open-status file-id section] open?))))

(defn clear-assets-section-open
  []
  (ptk/reify ::clear-assets-section-open
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:workspace-assets :open-status] {}))))


(defn set-assets-group-open
  [file-id section path open?]
  (ptk/reify ::set-assets-group-open
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:workspace-assets :open-status file-id :groups section path] open?))))

(defn- check-in-asset
  [items element]
  (let [items (or items #{})]
    (if (contains? items element)
      (disj items element)
      (conj items element))))

(defn toggle-selected-assets
  [file-id asset-id type]
  (ptk/reify ::toggle-selected-assets
    ptk/UpdateEvent
    (update [_ state]
      (update-in state [:workspace-assets :selected file-id type] check-in-asset asset-id))))

(defn select-single-asset
  [file-id asset-id type]
  (ptk/reify ::select-single-asset
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:workspace-assets :selected file-id type] #{asset-id}))))

(defn select-assets
  [file-id assets-ids type]
  (ptk/reify ::select-assets
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:workspace-assets :selected file-id type] (into #{} assets-ids)))))

(defn unselect-all-assets
  ([] (unselect-all-assets nil))
  ([file-id]
   (ptk/reify ::unselect-all-assets
     ptk/UpdateEvent
     (update [_ state]
       (if file-id
         (update-in state [:workspace-assets :selected] dissoc file-id)
         (update state :workspace-assets dissoc :selected))))))

(defn- get-primary-component-for-assets
  "The component the assets panel must show for `component-id`: the primary
  variant when the component belongs to a variant set, the component itself
  otherwise. The selection and the scroll target must agree on it."
  [state component-id]
  (let [file-id (:current-file-id state)
        fdata   (dsh/lookup-file-data state file-id)]
    (cfv/get-primary-component fdata component-id)))

(defn show-component-in-assets
  [component-id]

  (ptk/reify ::show-component-in-assets
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id           (:current-file-id state)
            primary-component (get-primary-component-for-assets state component-id)
            cpath             (:path primary-component)
            cpath             (cpn/split-path cpath)
            paths             (map (fn [i] (cpn/join-path (take (inc i) cpath)))
                                   (range (count cpath)))]
        (rx/concat
         (rx/from (map #(set-assets-group-open file-id :components % true) paths))
         (rx/of (dcm/go-to-workspace :layout :assets)
                (set-assets-section-open file-id :library true)
                (set-assets-section-open file-id :components true)
                (select-single-asset file-id (:id primary-component) :components)))))

    ptk/EffectEvent
    (effect [_ state _]
      (let [primary-component (get-primary-component-for-assets state component-id)
            wrapper-id        (str "component-shape-id-" (:id primary-component))]
        (tm/schedule-on-idle #(dom/scroll-into-view-if-needed! (dom/get-element wrapper-id)))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Context Menu
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn show-context-menu
  [{:keys [position] :as params}]
  (dm/assert! (gpt/point? position))
  (ptk/reify ::show-context-menu
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:workspace-local :context-menu] params))))

(defn show-shape-context-menu
  [{:keys [shape] :as params}]
  (ptk/reify ::show-shape-context-menu
    ptk/WatchEvent
    (watch [_ state _]
      (let [selected        (dsh/lookup-selected state)
            objects         (dsh/lookup-page-objects state)
            all-selected    (into [] (mapcat #(cfh/get-children-with-self objects %)) selected)
            head            (get objects (first selected))

            not-group-like? (and (= (count selected) 1)
                                 (not (contains? #{:group :bool} (:type head))))

            no-bool-shapes? (->> all-selected (some (comp #{:frame :text} :type)))]

        (cond
          ;; A shape missing from the current page can never become
          ;; selected, so selecting it and retrying would recurse forever
          (and (some? shape) (not (contains? objects (:id shape))))
          (rx/empty)

          (and (some? shape) (not (contains? selected (:id shape))))
          (rx/concat
           (rx/of (dws/select-shape (:id shape)))
           (rx/of (show-shape-context-menu params)))

          :else
          (rx/of (show-context-menu
                  (-> params
                      (assoc
                       :kind :shape
                       :disable-booleans? (or no-bool-shapes? not-group-like?)
                       :disable-flatten? no-bool-shapes?
                       :selected (conj selected (:id shape)))))))))))

(defn show-page-item-context-menu
  [{:keys [position page] :as params}]
  (dm/assert! (gpt/point? position))
  (ptk/reify ::show-page-item-context-menu
    ptk/WatchEvent
    (watch [_ state _]
      (let [id       (:id page)
            selected (dm/get-in state [:workspace-local :selected-pages])
            ;; When the right-clicked page is part of a multi-selection we
            ;; keep it; otherwise the menu targets just that page.
            multi?   (and (contains? selected id) (> (count selected) 1))]
        (rx/concat
         (if multi?
           (rx/empty)
           (rx/of (dwpg/select-page id)))
         (rx/of (show-context-menu
                 (-> params (assoc :kind :page
                                   :selected id
                                   :selected-pages (if multi? selected #{id}))))))))))

(defn show-track-context-menu
  [{:keys [grid-id type index] :as params}]
  (ptk/reify ::show-track-context-menu
    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (show-context-menu
              (-> params (assoc :kind :grid-track
                                :grid-id grid-id
                                :type type
                                :index index)))))))

(defn show-grid-cell-context-menu
  [{:keys [grid-id] :as params}]
  (ptk/reify ::show-grid-cell-context-menu
    ptk/WatchEvent
    (watch [_ state _]
      (let [objects (dsh/lookup-page-objects state)
            grid (get objects grid-id)
            cells (->> (get-in state [:workspace-grid-edition grid-id :selected])
                       (map #(get-in grid [:layout-grid-cells %])))]
        (rx/of (show-context-menu
                (-> params (assoc :kind :grid-cells
                                  :grid grid
                                  :cells cells))))))))
(defn show-guide-context-menu
  [{:keys [position guide] :as params}]
  (dm/assert! (gpt/point? position))
  (ptk/reify ::show-guide-context-menu
    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (show-context-menu
              (-> params (assoc :kind :guide
                                :guide guide)))))))

(defn show-text-context-menu
  "Context menu for the text being edited. Unlike the shape menu it leaves the
   shape selection alone; `has-selection?` is captured at right-click time."
  [{:keys [position] :as params}]
  (dm/assert! (gpt/point? position))
  (ptk/reify ::show-text-context-menu
    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (show-context-menu (assoc params :kind :text))))))

(def hide-context-menu
  (ptk/reify ::hide-context-menu
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:workspace-local :context-menu] nil))))

(defn toggle-distances-display [value]
  (ptk/reify ::toggle-distances-display

    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:workspace-global :show-distances?] value))))


;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Interactions
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(dm/export dwi/start-edit-interaction)
(dm/export dwi/move-edit-interaction)
(dm/export dwi/finish-edit-interaction)
(dm/export dwi/start-move-overlay-pos)
(dm/export dwi/move-overlay-pos)
(dm/export dwi/finish-move-overlay-pos)

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; CANVAS OPTIONS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn change-canvas-color
  ([color]
   (change-canvas-color nil color))
  ([page-id color]
   (ptk/reify ::change-canvas-color
     ptk/WatchEvent
     (watch [it state _]
       (let [page-id (or page-id (:current-page-id state))
             page    (dsh/lookup-page state page-id)
             changes (-> (pcb/empty-changes it)
                         (pcb/with-page page)
                         (pcb/mod-page {:background (:color color)
                                        :background-token nil}))]
         (rx/of (dch/commit-changes changes)))))))

(defn apply-canvas-color-token
  "Sets the canvas background to the resolved value of `token` and
  remembers it as the applied token, so the background badge shows it."
  ([color token-name]
   (apply-canvas-color-token nil color token-name))
  ([page-id color token-name]
   (ptk/reify ::apply-canvas-color-token
     ptk/WatchEvent
     (watch [it state _]
       (let [page-id (or page-id (:current-page-id state))
             page    (dsh/lookup-page state page-id)
             changes (-> (pcb/empty-changes it)
                         (pcb/with-page page)
                         (pcb/mod-page {:background color
                                        :background-token token-name}))]
         (rx/of (dch/commit-changes changes)))))))

(defn detach-canvas-color-token
  "Removes the applied-token link from the canvas background, keeping
  the current background color as a plain value."
  ([]
   (detach-canvas-color-token nil))
  ([page-id]
   (ptk/reify ::detach-canvas-color-token
     ptk/WatchEvent
     (watch [it state _]
       (let [page-id (or page-id (:current-page-id state))
             page    (dsh/lookup-page state page-id)
             changes (-> (pcb/empty-changes it)
                         (pcb/with-page page)
                         (pcb/mod-page {:background-token nil}))]
         (rx/of (dch/commit-changes changes)))))))

(defn change-pixel-grid-color
  "Update the pixel grid color (and optional alpha) for the given page.
  Mirrors `change-canvas-color` — stored on the page so the choice
  travels with the file and persists across sessions."
  ([color]
   (change-pixel-grid-color nil color))
  ([page-id color]
   (ptk/reify ::change-pixel-grid-color
     ptk/WatchEvent
     (watch [it state _]
       (let [page-id (or page-id (:current-page-id state))
             page    (dsh/lookup-page state page-id)
             changes (-> (pcb/empty-changes it)
                         (pcb/with-page page)
                         (pcb/mod-page {:pixel-grid-color (:color color)
                                        :pixel-grid-opacity (:opacity color)}))]
         (rx/of (dch/commit-changes changes)))))))



;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Measurements
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn set-paddings-selected
  [paddings-selected]
  (ptk/reify ::set-paddings-selected
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:workspace-global :paddings-selected] paddings-selected))))

(defn set-gap-selected
  [gap-selected]
  (ptk/reify ::set-gap-selected
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:workspace-global :gap-selected] gap-selected))))

(defn set-margins-selected
  [margins-selected]
  (ptk/reify ::set-margins-selected
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:workspace-global :margins-selected] margins-selected))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Orphan Shapes
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- find-orphan-shapes
  ([state]
   (find-orphan-shapes state (:current-page-id state)))
  ([state page-id]
   (let [objects (dsh/lookup-page-objects state page-id)
         objects (filter (fn [item]
                           (and
                            (not= (key item) uuid/zero)
                            (not (contains? objects (:parent-id (val item))))))
                         objects)]
     objects)))

(defn fix-orphan-shapes
  []
  (ptk/reify ::fix-orphan-shapes
    ptk/WatchEvent
    (watch [_ state _]
      (let [orphans (set (into [] (keys (find-orphan-shapes state))))]
        (rx/of (dwsh/relocate-shapes orphans uuid/zero 0 true))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Components annotations
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn update-component-annotation
  "Update the component with the given annotation"
  [id annotation]
  (dm/assert! (uuid? id))
  (dm/assert! (or (nil? annotation) (string? annotation)))
  (ptk/reify ::update-component-annotation
    ptk/WatchEvent
    (watch [it state _]
      (let [data
            (dsh/lookup-file-data state)

            update-fn
            (fn [component]
              ;; NOTE: we need to ensure the component exists,
              ;; because there are small possibilities of race
              ;; conditions with component deletion.
              (when component
                (if (nil? annotation)
                  (dissoc component :annotation)
                  (assoc component :annotation annotation))))

            changes
            (-> (pcb/empty-changes it)
                (pcb/with-library-data data)
                (pcb/update-component id update-fn))]

        (rx/concat
         (rx/of (dch/commit-changes changes))
         (when (nil? annotation)
           (rx/of (ev/event {::ev/name "delete-component-annotation"}))))))))

(defn set-annotations-expanded
  [expanded]
  (ptk/reify ::set-annotations-expanded
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:workspace-annotations :expanded] expanded))))

(defn set-annotations-id-for-create
  [id]
  (ptk/reify ::set-annotations-id-for-create
    ptk/UpdateEvent
    (update [_ state]
      (if id
        (-> (assoc-in state [:workspace-annotations :id-for-create] id)
            (assoc-in [:workspace-annotations :expanded] true))
        (d/dissoc-in state [:workspace-annotations :id-for-create])))

    ptk/WatchEvent
    (watch [_ _ _]
      (when (some? id)
        (rx/of (ev/event {::ev/name "create-component-annotation"}))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Preview blend modes
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn set-preview-blend-mode
  [ids blend-mode]
  (ptk/reify ::set-preview-blend-mode
    ptk/UpdateEvent
    (update [_ state]
      (reduce #(assoc-in %1 [:workspace-preview-blend %2] blend-mode) state ids))))

(defn unset-preview-blend-mode
  [ids]
  (ptk/reify ::unset-preview-blend-mode
    ptk/UpdateEvent
    (update [_ state]
      (reduce #(update %1 :workspace-preview-blend dissoc %2) state ids))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Components
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn find-components-norefs
  []
  (ptk/reify ::find-components-norefs
    ptk/WatchEvent
    (watch [_ state _]
      (let [objects (dsh/lookup-page-objects state)
            copies  (->> objects
                         vals
                         (filter #(and (ctc/instance-head? %) (not (ctc/main-instance? %)))))

            copies-no-ref (filter #(not (:shape-ref %)) copies)
            find-childs-no-ref (fn [acc-map item]
                                 (let [id (:id item)
                                       childs (->> (cfh/get-children objects id)
                                                   (filter #(not (:shape-ref %))))]
                                   (if (seq childs)
                                     (assoc acc-map id childs)
                                     acc-map)))
            childs-no-ref (reduce
                           find-childs-no-ref
                           {}
                           copies)]
        (js/console.log "Copies no ref" (count copies-no-ref) (clj->js copies-no-ref))
        (js/console.log "Childs no ref" (count childs-no-ref) (clj->js childs-no-ref))))))

(defn- layers-search-config
  [mode]
  {:open? true
   :mode mode
   :scope (if (= mode :find-and-replace) :canvas :layers)
   :find-replace-mode? (= mode :find-and-replace)})

(defn- layers-search-active?
  [current target]
  (and (:open? current false)
       (= (:scope current) (:scope target))
       (= (:find-replace-mode? current) (:find-replace-mode? target))))

(defn open-layers-search
  ([mode] (open-layers-search mode nil))
  ([mode options]
   (let [force? (boolean (:force? options))]
     (ptk/reify ::open-layers-search
       ptk/UpdateEvent
       (update [_ state]
         (let [target  (layers-search-config mode)
               current (get-in state [:workspace-local :layers-search])]
           (if (and (not force?)
                    (layers-search-active? current target))
             (update state :workspace-local dissoc :layers-search)
             (assoc-in state [:workspace-local :layers-search] target))))))))

(def close-layers-search
  (ptk/reify ::close-layers-search
    ptk/UpdateEvent
    (update [_ state]
      (update state :workspace-local dissoc :layers-search))))

(defn update-layers-search-scope
  [scope]
  (ptk/reify ::update-layers-search-scope
    ptk/UpdateEvent
    (update [_ state]
      (if (get-in state [:workspace-local :layers-search])
        (assoc-in state [:workspace-local :layers-search :scope] scope)
        state))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Exports
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; Transform
(dm/export dwt/trigger-bounding-box-cloaking)
(dm/export dwt/start-resize)
(dm/export dwt/update-dimensions)
(dm/export dwt/update-dimensions-coalesced)
(dm/export dwt/change-orientation)
(dm/export dwt/start-rotate)
(dm/export dwt/start-move-line-point)
(dm/export dwt/increase-rotation)
(dm/export dwt/increase-rotation-coalesced)
(dm/export dwt/start-move-selected)
(dm/export dwt/move-selected)
(dm/export dwt/update-position)
(dm/export dwt/update-positions)
(dm/export dwt/flip-horizontal-selected)
(dm/export dwt/flip-vertical-selected)
(dm/export dwt/scale-selected)
(dm/export dwly/set-opacity)

;; Common
(dm/export dwsh/add-shape)
(dm/export dwe/clear-edition-mode)
(dm/export dws/select-shapes)
(dm/export dwe/start-edition-mode)

;; Clipboard
(dm/export dwcp/copy-selected)
(dm/export dwcp/paste-from-clipboard)
(dm/export dwcp/paste-from-event)
(dm/export dwcp/copy-selected-css)
(dm/export dwcp/copy-selected-css-nested)
(dm/export dwcp/copy-selected-props)
(dm/export dwcp/copy-selected-svg)
(dm/export dwcp/copy-selected-text)
(dm/export dwcp/paste-selected-props)
(dm/export dwcp/paste-shapes)
(dm/export dwcp/paste-data-valid?)
(dm/export dwcp/copy-link-to-clipboard)
(dm/export dwcp/copy-id-to-clipboard)
(dm/export dwcp/copy-as-image)

;; Drawing
(dm/export dwd/select-for-drawing)

;; Selection
(dm/export dws/toggle-focus-mode)
(dm/export dws/deselect-all)
(dm/export dws/deselect-shape)
(dm/export dws/duplicate-selected)
(dm/export dws/handle-area-selection)
(dm/export dws/select-all)
(dm/export dws/select-inside-group)
(dm/export dws/select-shape)
(dm/export dws/select-prev-shape)
(dm/export dws/select-next-shape)
(dm/export dws/shift-select-shapes)

;; Highlight
(dm/export dwh/highlight-shape)
(dm/export dwh/dehighlight-shape)
(dm/export dwh/set-search-match-highlight)
(dm/export dwh/clear-search-match-highlight)

;; Shape flags
(dm/export dwsh/update-shape-flags)
(dm/export dwsh/toggle-visibility-selected)
(dm/export dwsh/toggle-lock-selected)
(dm/export dwsh/toggle-file-thumbnail-selected)

;; Groups
(dm/export dwg/mask-group)
(dm/export dwg/unmask-group)
(dm/export dwg/group-selected)
(dm/export dwg/ungroup-selected)

;; Boolean
(dm/export dwb/create-bool)
(dm/export dwb/group-to-bool)
(dm/export dwb/bool-to-group)
(dm/export dwb/change-bool-type)

;; Shapes to path
(dm/export dwps/convert-selected-to-path)
(dm/export dwps/convert-selected-strokes-to-path)

;; Guides
(dm/export dwgu/update-guides)
(dm/export dwgu/remove-guide)
(dm/export dwgu/set-hover-guide)

;; Zoom
(dm/export dwz/center-on-shape)
(dm/export dwz/reset-zoom)
(dm/export dwz/zoom-to-selected-shape)
(dm/export dwz/start-zooming)
(dm/export dwz/finish-zooming)
(dm/export dwz/zoom-to-fit-all)
(dm/export dwz/decrease-zoom)
(dm/export dwz/increase-zoom)
(dm/export dwz/set-zoom)

;; Thumbnails
(dm/export dwth/update-thumbnail)

;; Viewport
(dm/export dwv/initialize-viewport)
(dm/export dwv/update-viewport-position)
(dm/export dwv/update-viewport-size)
(dm/export dwv/sync-wasm-workspace-viewport)
(dm/export dwv/start-panning)
(dm/export dwv/finish-panning)

;; Undo
(dm/export dwu/reinitialize-undo)

;; Pages
(dm/export dwpg/initialize-page)
(dm/export dwpg/finalize-page)
(dm/export dwpg/create-page)
(dm/export dwpg/create-page-and-focus)
(dm/export dwpg/start-rename-page-item)
(dm/export dwpg/stop-rename-page-item)
(dm/export dwpg/duplicate-page)
(dm/export dwpg/rename-page)
(dm/export dwpg/delete-page)
(dm/export dwpg/delete-pages)
(dm/export dwpg/select-page)
(dm/export dwpg/toggle-page-selection)
(dm/export dwpg/select-pages-range)
(dm/export dwpg/clear-page-selection)

;; Shapes
(dm/export dwsh/delete-shapes)
