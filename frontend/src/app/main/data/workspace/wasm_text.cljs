;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.wasm-text
  "Helpers/events to resize wasm text shapes without depending on workspace.texts.

  This exists to avoid circular deps:
  workspace.texts -> workspace.libraries -> workspace.texts"
  (:require
   [app.common.data.macros :as dm]
   [app.common.files.helpers :as cfh]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.render-wasm.api.select :as wselect]
   [app.common.types.modifiers :as ctm]
   [app.common.types.shape.layout :as ctl]
   [app.common.types.text-path :as ctxp]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence :as-alias dps]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.modifiers :as dwm]
   [app.main.data.workspace.pages :as-alias dwpg]
   [app.main.data.workspace.reflow :as wrf]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.undo :as dwu]
   [app.render-wasm.api :as wasm.api]
   [app.render-wasm.api.fonts :as wasm.fonts]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

(def debounce-resize-text-time 40)

(defn- keep-layout-fill-size
  "Keeps the stored size on the axes the parent layout fills, as
  `commit-resize-text` does."
  [objects {:keys [selrect] :as shape} size]
  (if (ctl/any-layout-immediate-child? objects shape)
    (cond-> size
      (ctl/fill-width? shape)  (assoc :width (:width selrect))
      (ctl/fill-height? shape) (assoc :height (:height selrect)))
    size))

(defn get-wasm-text-new-size
  "Computes the new {width, height} for a text shape from WASM text layout.
  :fixed texts and axes that fill a layout parent keep their current size."
  ([objects shape]
   (get-wasm-text-new-size objects shape (:content shape)))

  ([objects {:keys [id selrect grow-type] :as shape} content]
   ;; Skip when the WASM context is not ready (e.g. switching renderer while a
   ;; text shape is being edited): there is no design state to query, and
   ;; returning nil makes callers skip the WASM resize/modifier path.
   (when (and id (wasm.api/initialized?))
     (wselect/use-shape id)
     ;; While the WASM text editor is actively editing it already holds the live
     ;; content and layout. Re-pushing the content here calls `_clear_shape_text`
     ;; + `_update_shape_text_layout`, which resets the editor and drops every
     ;; keystroke after the first, so we just measure the live layout instead.
     (when-not (and (wasm.api/text-editor-has-focus?)
                    (= id (wasm.api/text-editor-get-active-shape-id)))
       (wasm.api/set-shape-text-content id content)
       (wasm.api/set-shape-text-images id content))
     (let [dimension (when (not= :fixed grow-type)
                       (wasm.api/get-text-dimensions))]
       ;; nil dimension = shape not present in WASM state; skip the resize.
       (when (or (= :fixed grow-type) (some? dimension))
         (keep-layout-fill-size
          objects
          shape
          {:width  (if (#{:fixed :auto-height} grow-type)
                     (:width selrect)
                     (:width dimension))
           :height (if (= :fixed grow-type)
                     (:height selrect)
                     (:height dimension))}))))))

(defn content-fonts-ready?
  "True when the renderer has loaded the fonts of the text `content`."
  [content]
  (every? #(wasm.fonts/font-ready? (wasm.fonts/make-font-data %))
          (wasm.fonts/get-content-fonts content)))

(defn resize-wasm-text-modifiers
  ([objects shape]
   (resize-wasm-text-modifiers objects shape (:content shape)))

  ([objects {:keys [id points selrect] :as shape} content]
   (when-let [new-size (get-wasm-text-new-size objects shape content)]
     (let [width-scale  (/ (:width new-size) (:width selrect))
           height-scale (/ (:height new-size) (:height selrect))
           resize-v     (gpt/point width-scale height-scale)
           origin       (first points)]
       {id
        {:modifiers
         (ctm/resize-modifiers
          resize-v
          origin
          (:transform shape (gmt/matrix))
          (:transform-inverse shape (gmt/matrix)))}}))))

(defn- text-path-bounds
  "Bounds of the bent glyphs of text `shape` in its unrotated selrect
  space, from its wasm layout."
  [{:keys [id selrect]}]
  (when-let [{:keys [x y width height]} (wasm.api/get-text-warp-bounds id)]
    (grc/make-rect (+ (:x selrect) x) (+ (:y selrect) y) width height)))

(defn fit-text-path-box
  "Grow the box of text `id` on a curve to hold its bent glyphs.
  `opts` are forwarded to `update-shapes`."
  ([id]
   (fit-text-path-box id nil))
  ([id opts]
   (ptk/reify ::fit-text-path-box
     ptk/WatchEvent
     (watch [_ state _]
       (let [shape (get (dsh/lookup-page-objects state) id)]
         (when (and (ctxp/has-text-path? shape) (wasm.api/initialized?))
           (let [bounds (text-path-bounds shape)
                 fitted (ctxp/fit-box shape bounds)]
             (when-not (grc/close-rect? (:selrect shape) (:selrect fitted))
               (rx/of (dwsh/update-shapes [id]
                                          #(ctxp/fit-box % bounds)
                                          (merge {:ignore-touched true} opts)))))))))))

(defn get-text-revision-undo-group
  "Read the cause of a measurement request without falling back to the last
  local undo entry. An explicit nil means the cause is unknown."
  [state id {:keys [undo-group undo-id save-undo? ::dch/undo-origin] :as opts}]
  (if (contains? opts :revision-undo-group)
    (:revision-undo-group opts)
    (or undo-group undo-origin
        (when-not (false? save-undo?)
          (let [{:keys [transactions-pending transaction]} (:workspace-undo state)]
            (or (when (contains? transactions-pending undo-id)
                  (or (:undo-group transaction) (:commit-group transaction)))
                (dch/action-undo-group state #{id})))))))

(defn resize-wasm-text
  "Resize a single text shape (auto-width/auto-height) by id.
  No-op if the id is not a text shape or is :fixed.
  `opts` are forwarded to `apply-wasm-modifiers`, so a caller whose undo
  transaction is already closed when the resize lands can still get the
  geometry into the right undo entry."
  ([id]
   (resize-wasm-text id nil))
  ([id opts]
   (ptk/reify ::resize-wasm-text
     ptk/WatchEvent
     (watch [_ state _]
       (let [objects    (dsh/lookup-page-objects state)
             shape      (get objects id)
             ;; Auto-grow size is derived from content; never mark geometry overrides.
             apply-opts (assoc opts
                               :ignore-touched true
                               :derived? true
                               :revision-tags #{:derived/text-resize}
                               :revision-undo-group (get-text-revision-undo-group state id opts))
             resize-stream
             (cond
               (not (dch/restore-allows-commit? state (:current-file-id state) (::dch/derived-from opts)))
               (rx/empty)

               (ctxp/has-text-path? shape)
               (rx/of (fit-text-path-box id (select-keys opts [:undo-group])))

               (and (some? shape)
                    (cfh/text-shape? shape)
                    (not= :fixed (:grow-type shape)))
               (rx/of (dwm/apply-wasm-modifiers (resize-wasm-text-modifiers objects shape) apply-opts))

               :else
               (rx/empty))]
         (wrf/with-pending :text-resize [id] resize-stream))))))

(defn- merge-resize-debounce-opts
  "Merge the options of a request into its batch. The batch records no undo
  step, skips the component sync, or goes through the save lock only when
  every request in it asked for that, so a user resize that lands in the
  same window keeps its undo entry, still reaches the copies and is still
  refused while saves fail."
  [prev {:keys [undo-group undo-id skip-component-sync? save-undo? ignore-save-lock]}]
  (let [prev (or prev {:skip-component-sync? true :save-undo? false :ignore-save-lock true})]
    (cond-> (assoc prev
                   :skip-component-sync? (and (:skip-component-sync? prev) (boolean skip-component-sync?))
                   :save-undo?           (or (:save-undo? prev) (not (false? save-undo?)))
                   :ignore-save-lock     (and (:ignore-save-lock prev) (boolean ignore-save-lock)))
      (some? undo-group) (assoc :undo-group undo-group)
      (some? undo-id)    (assoc :undo-id undo-id))))

(defn- get-resize-scope
  [state]
  {:page-id (:current-page-id state)
   :context (dch/get-commit-context state (:current-file-id state))})

(defn- resize-scope-current?
  [state {:keys [page-id context]}]
  (and (= page-id (:current-page-id state))
       (= context (dch/get-commit-context state (:current-file-id state)))))

(defn- with-resize-undo-scope
  [state {:keys [undo-id ::undo-scope] :as opts}]
  (if-let [started (and undo-id (nil? undo-scope)
                        (get-in state [:workspace-undo :transactions-pending undo-id]))]
    (let [scope (get-resize-scope state)]
      (assoc opts ::resize-scope scope
             ::undo-scope [undo-id (get-in scope [:context :opening]) started]))
    opts))

(defn- resize-request-current?
  [state {:keys [page-id ::dch/derived-from ::dch/undo-origin ::resize-scope]}]
  (and (or (nil? undo-origin) (and derived-from (= page-id (:current-page-id state))))
       (or (nil? page-id) (= page-id (:current-page-id state)))
       (or (nil? resize-scope) (resize-scope-current? state resize-scope))
       (dch/restore-allows-commit? state (:current-file-id state) derived-from)))

(defn- get-resize-waits
  [state]
  (some-> (::resize-waits state) deref vals))

(defn- finish-resize-undos
  "Closes delegated transactions no longer held by a waiting or batched resize."
  [undos]
  (ptk/reify ::finish-resize-undos
    ptk/UpdateEvent
    (update [_ state]
      (let [held (into (into #{} (keep (comp ::undo-scope :opts)) (get-resize-waits state))
                       (keep (comp ::undo-scope second))
                       (::resize-wasm-text-debounce-requests state))
            opening (select-keys state [:current-file-id :workspace-load-id])]
        (reduce (fn [state [id owner started :as undo]]
                  (if (and (= owner opening)
                           (identical? started (get-in state [:workspace-undo :transactions-pending id]))
                           (not (contains? held undo)))
                    (ptk/update (dwu/commit-undo-transaction id) state)
                    state))
                state
                undos)))))

(defn- get-resize-modifiers
  [objects ids]
  (reduce (fn [modifiers id]
            (let [shape (get objects id)]
              (if (and (cfh/text-shape? shape) (not= :fixed (:grow-type shape)))
                (merge modifiers (resize-wasm-text-modifiers objects shape))
                modifiers)))
          {}
          ids))

(defn- get-resize-revision-group
  [by-text modifiers]
  ;; Requests with no effective resize must not change the revision cause.
  (let [groups (into #{}
                     (comp (remove (fn [[_ data]] (ctm/empty? (:modifiers data))))
                           (mapcat (fn [[id _]] (get by-text id)))
                           (map (comp :revision-undo-group second)))
                     modifiers)]
    (when (= 1 (count groups)) (first groups))))

(defn- get-resize-opts
  [{:keys [skip-component-sync? save-undo? ignore-save-lock]}]
  (cond-> {:ignore-touched true :derived? true :revision-tags #{:derived/text-resize}}
    skip-component-sync? (assoc :skip-component-sync? true)
    (false? save-undo?) (assoc :save-undo? false)
    ignore-save-lock (assoc :ignore-save-lock true)))

(defn- apply-unowned-resizes
  [state objects requests]
  (let [by-text  (group-by first requests)
        opts     (reduce merge-resize-debounce-opts nil (map second requests))
        {:keys [undo-group undo-id]} opts
        apply-opts (cond-> (get-resize-opts opts)
                     undo-group (assoc :undo-group undo-group)
                     undo-id (assoc :undo-transation? false))

        apply-resize
        (fn [ids opts]
          (let [modifiers (get-resize-modifiers objects ids)
                sources   (into #{}
                                (comp (mapcat by-text) (map (comp ::dch/derived-from second)))
                                (keys modifiers))
                source    (when (= 1 (count sources)) (first sources))]
            (when (seq modifiers)
              (dwm/apply-wasm-modifiers
               modifiers (cond-> (assoc opts :revision-undo-group (get-resize-revision-group by-text modifiers))
                           source (assoc ::dch/derived-from source))))))

        ;; Only requests without explicit ownership may follow token actions.
        by-action (group-by #(dch/action-undo-group state #{%}) (keys by-text))]
    (concat
     (keep (fn [[group ids]]
             (apply-resize ids (assoc apply-opts :undo-group group :undo-transation? false)))
           (dissoc by-action nil))
     (when-let [resize (apply-resize (get by-action nil) apply-opts)]
       [resize]))))

(defn- get-unowned-group
  [{:keys [undo-group save-undo? ::wait-history-group]}]
  (when-not (false? save-undo?)
    (or undo-group wait-history-group)))

(defn- preserve-drain-evidence
  "Transfers the cause of a resize excluded by the drain, not its admission."
  [state requests candidates]
  (if (= :draining (:phase (dch/get-active-restore state)))
    (let [causes (reduce (fn [by-shape [id {:keys [::resize-scope ::evidence-scope
                                                   ::dch/derived-from ::dch/undo-origin] :as opts}]]
                           (if (and (nil? derived-from)
                                    (nil? undo-origin)
                                    (resize-scope-current? state (or resize-scope evidence-scope)))
                             (update by-shape id (fnil conj #{}) (get-unowned-group opts))
                             by-shape))
                         {}
                         candidates)]
      (if (seq causes)
        (mapv (fn [[id opts task :as request]]
                (if-let [groups (and (::dch/undo-origin opts)
                                     (resize-request-current? state opts)
                                     (get causes id))]
                  [id (update opts ::drain-evidence (fnil into #{}) groups) task]
                  request))
              requests)
        requests))
    requests))

(defn- get-resize-owners
  [font-waits [id requests]]
  (let [opts    (map second requests)
        origins (into #{} (keep ::dch/undo-origin) opts)]
    (when (seq origins)
      (let [owned   (filter ::dch/undo-origin opts)
            unowned (remove ::dch/undo-origin opts)
            waiting (get font-waits id)
            evidence (into #{} (mapcat ::drain-evidence) owned)]
        ;; Admitted explicit origins all have the same context. Unowned
        ;; causes describe the geometry even when the drain excludes their
        ;; requests. They never provide admission to the drain.
        {:source (::dch/derived-from (first owned))
         :origin (when (and (= 1 (count origins)) (empty? unowned) (empty? waiting) (empty? evidence))
                   (first origins))
         :groups (-> origins
                     (into (keep get-unowned-group) unowned)
                     (into (keep :history-group) waiting)
                     (into (remove nil?) evidence))}))))

(defn- apply-owned-resize
  [page-id objects [{:keys [source origin groups]} by-text]]
  (let [by-text    (into {} by-text)
        modifiers  (into {} (remove (fn [[_ data]] (ctm/empty? (:modifiers data))))
                         (get-resize-modifiers objects (keys by-text)))]
    (when (seq modifiers)
      (let [opts (reduce merge-resize-debounce-opts nil (map second (mapcat val by-text)))]
        (dwm/apply-wasm-modifiers
         modifiers
         (cond-> (assoc (get-resize-opts opts)
                        :page-id page-id
                        :undo-group (or origin (uuid/next))
                        :undo-transation? false
                        :revision-undo-group (when origin (get-resize-revision-group by-text modifiers))
                        ::dch/derived-from source)
           origin (assoc ::dch/undo-origin origin)
           (nil? origin) (assoc ::dch/mixed-undo-origins groups)))))))

(defn- workspace-ending
  [stream]
  (rx/filter #(or (ptk/type? ::dw/initialize-workspace %)
                  (ptk/type? ::dw/finalize-workspace %))
             stream))

(defn- resize-context-changed
  [stream]
  (rx/filter #(or (ptk/type? ::dw/bundle-fetched %)
                  (ptk/type? ::dw/restored-bundle-fetched %)
                  (ptk/type? ::dps/reconciliation-result %)
                  (ptk/type? ::dwpg/finalize-page %)
                  (ptk/type? ::dwpg/initialize-page %))
             stream))

(defn- buffer-stopped
  [stream]
  (rx/filter (ptk/type? ::dwsh/update-shapes-buffer-stop) stream))

(defn- clear-resize-batch
  [state]
  (dissoc state ::resize-wasm-text-debounce-requests ::resize-batch))

(defn- close-resize-wait
  [{:keys [done$]}]
  (rx/push! done$ nil)
  (rx/end! done$))

(defn- cancel-resize-batch
  [state]
  (close-resize-wait (::resize-batch state))
  (clear-resize-batch state))

(defn- store-closed
  [stream]
  (rx/concat (rx/ignore stream) (rx/of :store-closed)))

(defn- finish-batch-requests
  [{:keys [tasks] :as batch} pending completed-tasks]
  (if (seq pending)
    (do (vswap! tasks #(reduce disj % completed-tasks))
        (wrf/finish-tasks! completed-tasks))
    (close-resize-wait batch)))

(defn- cancel-stale-resizes
  [batch]
  (ptk/reify ::cancel-stale-resizes
    ptk/WatchEvent
    (watch [_ state _]
      (when (identical? batch (::resize-batch state))
        (let [requests (::resize-wasm-text-debounce-requests state)
              stale?   #(when-let [scope (::resize-scope (second %))]
                          (not (resize-scope-current? state scope)))
              stale    (filter stale? requests)]
          (when (seq stale)
            (let [pending (into [] (remove stale?) requests)
                  undos   (into #{} (keep (comp ::undo-scope second)) stale)]
              (->> (rx/of (if (seq pending)
                            #(assoc % ::resize-wasm-text-debounce-requests pending)
                            clear-resize-batch)
                          (finish-resize-undos undos))
                   (rx/finalize #(finish-batch-requests batch pending (map peek stale)))))))))))

(defn- track-resize-batch
  [stream {:keys [done$ tasks] :as batch}]
  ;; A store can complete without emitting finalize-workspace. In that case
  ;; no cleanup event sent to it can run, so finish the exact tasks here.
  (->> (rx/merge
        (->> (store-closed stream)
             (rx/tap (fn [_] (close-resize-wait batch)))
             (rx/ignore))
        (rx/map (constantly (cancel-stale-resizes batch)) (resize-context-changed stream)))
       (rx/take-until done$)
       (rx/finalize #(wrf/finish-tasks! @tasks))))

(defn- get-font-waits-by-shape
  [state owned-ids]
  (when (seq owned-ids)
    (->> (get-resize-waits state)
         (filter #(and (contains? owned-ids (:shape-id %)) (resize-scope-current? state (:scope %))))
         (group-by :shape-id))))

(defn- wait-for-resize
  [stream done$ buffer? fonts? retry]
  (->> (rx/merge
        (rx/map (constantly cancel-resize-batch) (workspace-ending stream))
        (->> (rx/merge
              (if buffer?
                ;; Let both the buffered commit and old-style requests released
                ;; by a stop enter the store before rechecking owned requests.
                (rx/observe-on :async (buffer-stopped stream))
                (rx/empty))
              (if fonts? (rx/timer 20) (rx/empty))
              (resize-context-changed stream)
              (->> stream
                   (rx/filter (ptk/type? ::resize-wasm-text-debounce-inner))
                   (rx/debounce debounce-resize-text-time)))
             (rx/map (constantly retry))))
       (rx/take 1)
       (rx/take-until done$)))

(defn resize-wasm-text-debounce-commit
  []
  (ptk/reify ::resize-wasm-text-debounce-commit
    ptk/WatchEvent
    (watch [_ state stream]
      (let [{:keys [done$] :as batch} (::resize-batch state)
            all       (::resize-wasm-text-debounce-requests state)
            active    (->> (preserve-drain-evidence state all all)
                           (filter (comp (partial resize-request-current? state) second)))
            objects   (dsh/lookup-page-objects state)
            owned-ids (into #{} (comp (filter (comp ::dch/undo-origin second)) (map first)) active)
            by-buffer (when (::dwsh/update-shapes-buffer state)
                        owned-ids)
            ;; Read fonts from the same live content that will be measured.
            ;; Keep every cause for a waiting shape so a ready request cannot
            ;; take ownership of a later request that needs another font.
            by-fonts  (into #{} (remove #(or (contains? by-buffer %)
                                             (content-fonts-ready? (dm/get-in objects [% :content]))))
                            owned-ids)
            waiting?  (comp (into by-fonts by-buffer) first)
            pending   (filterv waiting? active)
            pending-tasks (into #{} (map peek) pending)
            completed (remove (comp pending-tasks peek) all)
            ready     (remove waiting? active)
            font-waits (get-font-waits-by-shape state owned-ids)
            batches   (group-by (partial get-resize-owners font-waits) (group-by first ready))
            unowned   (into #{} (map first) (get batches nil))
            owned     (dissoc batches nil)
            completed-undos (into #{} (keep (comp ::undo-scope second)) completed)
            {:keys [undo-group save-undo?]} (reduce merge-resize-debounce-opts nil (map second ready))
            fit-opts  (cond-> {:ignore-touched true}
                        (some? undo-group) (assoc :undo-group undo-group)
                        (false? save-undo?) (assoc :save-undo? false))
            fits      (into []
                            (comp (map first)
                                  (distinct)
                                  (filter #(ctxp/has-text-path? (get objects %)))
                                  (map #(fit-text-path-box % fit-opts)))
                            ready)]
        (rx/concat
         (->> (rx/concat
               (rx/of (if (seq pending)
                        #(assoc % ::resize-wasm-text-debounce-requests pending)
                        clear-resize-batch))
               (rx/defer #(rx/from (keep (partial apply-owned-resize (:current-page-id state) objects) owned)))
               (rx/defer #(rx/from (apply-unowned-resizes state objects (filter (comp unowned first) ready))))
               (rx/from fits)
               (if (seq completed-undos)
                 (rx/of (finish-resize-undos completed-undos))
                 (rx/empty)))
              (rx/finalize #(finish-batch-requests batch pending (map peek completed))))
         (if (seq pending)
           (wait-for-resize stream done$ (seq by-buffer) (seq by-fonts) (resize-wasm-text-debounce-commit))
           (rx/empty)))))))

;; This event will debounce the resize events so, if there are many, they
;; are processed at the same time and not one-by-one. This will improve
;; performance because it's better to make only one layout calculation instead
;; of (potentialy) hundreds.
(defn resize-wasm-text-debounce-inner
  ([id]
   (resize-wasm-text-debounce-inner id nil))
  ([id opts]
   (let [cur-event   (js/Symbol)
         reflow-task (wrf/task :text-resize [id])]
     (ptk/reify ::resize-wasm-text-debounce-inner
       ptk/UpdateEvent
       (update [_ state]
         (let [opts (cond-> (assoc opts :revision-undo-group (get-text-revision-undo-group state id opts))
                      (::dch/undo-origin opts)
                      (assoc ::resize-scope {:context (::dch/derived-from opts) :page-id (:page-id opts)})

                      (and (nil? (::resize-scope opts)) (nil? (::dch/derived-from opts)))
                      ;; Evidence does not pin the ordinary resize path to a page.
                      (assoc ::evidence-scope (get-resize-scope state)))
               request [id opts reflow-task]]
           (-> state
               (update ::resize-wasm-text-debounce-requests (fnil conj []) request)
               (cond-> (nil? (::resize-batch state))
                 (assoc ::resize-batch {:id cur-event :tasks (volatile! #{}) :done$ (rx/subject)})))))

       ptk/WatchEvent
       (watch [_ state stream]
         (let [{:keys [tasks done$] :as batch} (::resize-batch state)]
           (vswap! tasks conj reflow-task)
           (wrf/start! reflow-task)
           (if (= (:id batch) cur-event)
             (rx/merge
              (track-resize-batch stream batch)
              (->> (rx/merge
                    (->> (rx/merge (rx/filter (ptk/type? ::resize-wasm-text-debounce-inner) stream)
                                   (rx/of :first-request))
                         (rx/debounce debounce-resize-text-time)
                         (rx/map (fn [_] (resize-wasm-text-debounce-commit))))
                    (rx/map (constantly cancel-resize-batch) (workspace-ending stream)))
                   (rx/take 1)
                   (rx/take-until done$)))
             (rx/empty))))))))

(defn- finish-request-wait
  [{:keys [opts done$] :as wait} handoff?]
  (ptk/reify ::finish-request-wait
    ptk/WatchEvent
    (watch [_ state _]
      (if-let [undo (and (not handoff?) (::undo-scope opts))]
        (do
          ;; Close the undo before releasing the task that gates a restore.
          (vswap! (::resize-waits state) dissoc done$)
          (->> (rx/of (finish-resize-undos [undo]))
               (rx/finalize #(close-resize-wait wait))))
        (do
          (close-resize-wait wait)
          (rx/empty))))))

(defn- check-request-wait-context
  [{:keys [scope] :as wait}]
  (ptk/reify ::check-request-wait-context
    ptk/WatchEvent
    (watch [_ state _]
      (when-not (resize-scope-current? state scope)
        (rx/of (finish-request-wait wait false))))))

(defn- ensure-resize-waits
  [state]
  (cond-> state
    (nil? (::resize-waits state)) (assoc ::resize-waits (volatile! {}))))

(defn- track-request-wait
  [state stream ids {:keys [done$] :as wait} resume]
  (let [waits (::resize-waits state)]
    (vswap! waits assoc done$ wait)
    (wrf/with-pending
      :text-resize ids
      (->> (rx/merge (rx/map (constantly (check-request-wait-context wait)) (resize-context-changed stream))
                     resume)
           (rx/take-until done$)
           (rx/take-until (rx/merge (workspace-ending stream) (store-closed stream)))
           (rx/finalize #(do (vswap! waits dissoc done$)
                             (close-resize-wait wait)))))))

(defn- retry-font-wait
  [{:keys [shape-id opts history-group scope done$] :as wait}]
  (ptk/reify ::retry-font-wait
    ptk/WatchEvent
    (watch [_ state _]
      (cond
        (not (resize-scope-current? state scope))
        (rx/of (finish-request-wait wait false))

        (not (resize-request-current? state opts))
        (let [excluded [[shape-id (assoc opts ::resize-scope scope ::wait-history-group history-group)]]]
          (rx/of (fn [state]
                   (if-let [requests (::resize-wasm-text-debounce-requests state)]
                     (assoc state ::resize-wasm-text-debounce-requests
                            (preserve-drain-evidence state requests excluded))
                     state))
                 (finish-request-wait wait false)))

        (content-fonts-ready? (dm/get-in (dsh/lookup-page-objects state) [shape-id :content]))
        ;; Register the debounce request before removing the wait evidence or
        ;; releasing its task. The handoff never unsettles a different wait.
        (let [opts (assoc opts
                          ::resize-scope scope
                          ::wait-history-group history-group)]
          (rx/of (resize-wasm-text-debounce-inner shape-id opts)
                 (finish-request-wait wait true)))

        :else
        (->> (rx/of (retry-font-wait wait))
             (rx/delay 20)
             (rx/take-until done$))))))

(defn- wait-for-font
  [shape-id opts]
  (ptk/reify ::wait-for-font
    ptk/UpdateEvent
    (update [_ state]
      (ensure-resize-waits state))

    ptk/WatchEvent
    (watch [_ state stream]
      (let [wait    {:shape-id shape-id
                     :scope (get-resize-scope state)
                     :opts opts
                     :history-group (when-not (false? (:save-undo? opts))
                                      (or (:undo-group opts) (dch/action-undo-group state #{shape-id})))
                     :done$ (rx/subject)}]
        (track-request-wait state stream [shape-id] wait (rx/delay 20 (rx/of (retry-font-wait wait))))))))

(defn resize-wasm-text-debounce
  ([id]
   (resize-wasm-text-debounce id nil))
  ([id opts]
   (ptk/reify ::resize-wasm-text-debounce
     ptk/WatchEvent
     (watch [_ state _]
       (let [opts (with-resize-undo-scope state opts)]
         (if (resize-request-current? state opts)
           (if (::dch/undo-origin opts)
             ;; Register all explicit causes before checking the live fonts.
             (rx/of (resize-wasm-text-debounce-inner id opts))
             ;; Preserve the unowned path: wait for fonts at admission and do
             ;; not reopen that wait once a request has entered the debounce.
             (let [opts    (assoc opts :revision-undo-group (get-text-revision-undo-group state id opts))
                   objects (dsh/lookup-page-objects state)
                   resize  (if (content-fonts-ready? (dm/get-in objects [id :content]))
                             (resize-wasm-text-debounce-inner id opts)
                             (wait-for-font id opts))]
               (rx/of resize)))
           ;; Release any bridge waiting for this measurement even when the
           ;; restore gate does not admit the resulting resize.
           (wrf/with-pending :text-resize [id]
             (if-let [undo (::undo-scope opts)]
               (rx/of (finish-resize-undos [undo]))
               (rx/empty)))))))))

(defn resize-wasm-text-all
  "Resize all text shapes (auto-width/auto-height) from a collection of ids."
  ([ids]
   (resize-wasm-text-all ids nil))
  ([ids opts]
   (ptk/reify ::resize-wasm-text-all
     ptk/UpdateEvent
     (update [_ state]
       (if (and (:undo-id opts) (::dwsh/update-shapes-buffer state))
         (ensure-resize-waits state)
         state))

     ptk/WatchEvent
     (watch [_ state stream]
       (let [opts    (with-resize-undo-scope state opts)
             resizes (->> (rx/from ids) (rx/map #(resize-wasm-text-debounce % opts)))]
         (if (and (::dwsh/update-shapes-buffer state) (nil? (::dch/undo-origin opts)))
           ;; A commit releases unowned requests even when the buffer stays
           ;; open. Owned requests enter the batch now but wait for the stop.
           (let [release (->> (rx/merge (rx/filter (ptk/type? ::dwsh/update-shapes-buffer-commit) stream)
                                        (rx/observe-on :asap (buffer-stopped stream)))
                              (rx/take 1))]
             (if (::undo-scope opts)
               (let [wait {:scope (::resize-scope opts) :opts opts :done$ (rx/subject)}]
                 (track-request-wait state stream ids wait
                                     (rx/mapcat (fn [_]
                                                  (rx/concat resizes (rx/of (finish-request-wait wait false))))
                                                release)))
               (wrf/with-pending :text-resize ids
                 (->> release
                      (rx/take-until (workspace-ending stream))
                      (rx/mapcat (constantly resizes))))))
           resizes))))))
