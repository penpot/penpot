;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.tokens.drain
  "Sets in the background the pages that a lazy change of the tokens left
  out of date, so the readers don't have to set them every time.

  The pages are computed in a worker of their own (`app.worker.tokens-drain`),
  not the one that answers selection, hover and snap, one at a time; the
  main thread only applies the result, in chunks, and saves each page. A
  first pass asks the worker for the thumbnails that each page leaves out of
  date and clears them, so they are right before the pages are set. The
  drain is optional: a page it doesn't set is set when it is opened or read,
  so an error, a timeout or a dead worker only stop it; the run is tried
  once more after a while, with a new worker.

  Each request carries the version of the tokens it is for, the resolved
  values: a request for the same version adds only the pages that are not
  waiting yet; a new version takes the pages of the run it follows that are
  not set yet, and the token names of both, and a page computed for an
  older one is discarded. A page is applied only when its shapes still hold
  the values the worker read; otherwise it is left for the editors. A
  failed save that reverts commits of the file stops the run, as the change
  of the tokens it follows may be one of them. A change of the tokens by
  another session stops it too, and it goes on with the new tokens
  (`resume`): that session drains only the pages of its own change."
  (:require
   [app.common.files.tokens :as cfo]
   [app.common.logging :as l]
   [app.common.logic.tokens-propagation :as cltp]
   [app.common.types.objects-map :as omap]
   [app.config :as cf]
   [app.main.data.changes :as dch]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence :as-alias dps]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.main-propagation :as dwmp]
   [app.main.data.workspace.thumbnails :as dwt]
   [app.main.data.workspace.tokens.leader :as leader]
   [app.main.data.workspace.tokens.page-values :as pv]
   [app.main.data.workspace.versions :as-alias dwv]
   [app.main.fonts :as fonts]
   [app.util.activity :as activity]
   [app.util.timers :as tm]
   [app.util.worker :as uw]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

(l/set-level! :info)

(defn enabled?
  "True when the pages left out of date by a lazy change of the tokens are
  set in the background."
  []
  (contains? cf/flags :lazy-token-propagation-drain))

(def page-timeout-ms
  "Longest wait for the worker to compute a page."
  120000)

(def idle-terminate-ms
  "Time without pages to drain before the worker is stopped."
  30000)

(def retry-ms
  "Wait before a run stopped by a failure of the worker is tried again."
  30000)

(def max-attempts
  "Runs of the same pages after failures of the worker: the first one and
  its retry."
  2)

(def chunk-size
  "Shapes set in each commit of a drained page, so the main thread paints
  between them."
  500)

;; --- Worker

(defonce ^:private worker* (atom nil))

(defn- on-worker-error
  [& args]
  (l/wrn :hint "drain worker error" :cause (last args)))

(defn- worker
  "The drain worker, started when it is first needed."
  []
  (or @worker*
      (reset! worker* (uw/init cf/worker-uri on-worker-error))))

(defn- terminate-worker
  []
  (when-let [w @worker*]
    (reset! worker* nil)
    (uw/terminate w)))

(defn ask-worker
  "Observable of the result of the drain worker for `message`, that fails
  after `page-timeout-ms`, or when the worker can't start."
  [message]
  (->> (rx/defer #(uw/ask! (worker) message))
       (rx/timeout page-timeout-ms)))

;; --- Applying a page

(defn- holds?
  "True when `shape` holds the value that the undo operation `op` sets back."
  [shape {:keys [type attr val values touched]}]
  (case type
    :set              (= val (get shape attr))
    :set-token-values (every? (fn [[attr value]] (= value (get-in shape [:token-values attr]))) values)
    :set-touched      (= touched (:touched shape))
    true))

(defn holds-read-values?
  "True when `page` still holds the values that `undo-changes`, the undo of
  a drained page, set back: nothing changed them since the worker read it."
  [page undo-changes]
  (every? (fn [{:keys [type id operations] :as change}]
            (case type
              :mod-obj  (let [shape (get (:objects page) id)]
                          (and (some? shape) (every? #(holds? shape %) operations)))
              :mod-page (every? (fn [[k v]] (= v (get page k))) (dissoc change :type :id))
              true))
          undo-changes))

(defn- chunks
  "The commits of a drained page: the `:mod-obj` changes of `chunk-size`
  shapes at a time with their undo, all the changes of a shape in the same
  one, and the other changes in the last one."
  [{:keys [redo-changes undo-changes]}]
  (let [mod-obj? #(= :mod-obj (:type %))
        redo-by  (group-by :id (filter mod-obj? redo-changes))
        undo-by  (group-by :id (filter mod-obj? undo-changes))
        parts    (->> (filter mod-obj? redo-changes)
                      (map :id)
                      (distinct)
                      (partition-all chunk-size))
        parts    (if (seq parts) (vec parts) [[]])
        others   [(remove mod-obj? redo-changes) (remove mod-obj? undo-changes)]]
    (map-indexed (fn [i ids]
                   (let [last? (= i (dec (count parts)))]
                     {:redo-changes (cond-> (into [] (mapcat redo-by) ids) last? (into (first others)))
                      :undo-changes (cond-> (into [] (mapcat undo-by) ids) last? (into (second others)))}))
                 parts)))

(defn- commit-chunk
  [file-id {:keys [redo-changes undo-changes]} next refused]
  (dwmp/commit-with-follow-up
   {:file-id file-id
    :redo-changes redo-changes
    :undo-changes undo-changes
    :save-undo? false
    :tags #{:token-propagation}
    :revision-tags #{:derived/tokens}
    :revision-undo-group nil
    ;; Follows the tokens already committed, but cannot join a Restore drain.
    :ignore-save-lock true}
   next
   refused))

;; --- Queue
;;
;; The drain of the state (`::drain`) is a run, `{:run-id :version
;; :token-names :thumbnails :queue :current :pass :attempt}`: the pages of
;; `:thumbnails` go first, to clear their stale thumbnails, and then the ones
;; of `:queue`, to set them. Every event of its loop carries the run id and
;; does nothing once the run is not the one of the state. A run stopped by
;; another change of the tokens or a failure leaves its pages not set yet in
;; `::left`, `{:file-id :token-names :page-ids :attempt}`, for the run that
;; follows. The version of the last run started is kept in `::last`,
;; `{:file-id :version}`.

(declare next-page)
(declare retry)
(declare leaves-file?)

(defn- current-run?
  [state run-id]
  (= run-id (get-in state [::drain :run-id])))

(defn- merge-names
  "The token names of both, nil (any token) when either is nil."
  [names other]
  (when (and (some? names) (some? other))
    (into (vec names) (remove (set names)) other)))

(defn- merge-pages
  "`page-ids` followed by those of `other` that are not in it."
  [page-ids other]
  (into (vec page-ids) (remove (set page-ids)) other))

(defn- not-set
  "The pages of the run `drain` not set yet, the one in progress included,
  and the token names they wait for."
  [{:keys [token-names queue current pass]}]
  {:token-names token-names
   :page-ids    (cond-> (vec queue)
                  (and (= pass :values) (some? current)) (conj current))})

(defn- stop
  "Event that ends the run `run-id` for `reason`: `:replaced`, by a change
  of the tokens or a failed save; `:failed`, by a failure of the worker; or
  `:closed`, when the file is closed or loaded again. Its pages not set yet
  are left for the next run unless `:closed`. The worker stops when it
  failed or the file closes, and a failed run is tried again after
  `retry-ms`, unless another run starts first."
  [run-id reason]
  (let [stopped (volatile! nil)]
    (ptk/reify ::stop
      cljs.core/IDeref
      (-deref [_] run-id)

      ptk/UpdateEvent
      (update [_ state]
        (if (current-run? state run-id)
          (let [drain (::drain state)]
            (vreset! stopped drain)
            (cond-> (dissoc state ::drain)
              (not= reason :closed)
              (assoc ::left (assoc (not-set drain)
                                   :file-id (:current-file-id state)
                                   :guard (:guard drain)
                                   :attempt (:attempt drain)))))
          state))

      ptk/WatchEvent
      (watch [_ _ stream]
        (when-let [{:keys [version]} (and (= reason :failed) @stopped)]
          (->> (rx/timer retry-ms)
               (rx/map (fn [_] (retry version)))
               (rx/take-until (rx/filter #(or (ptk/type? ::start %) (leaves-file? %)) stream)))))

      ptk/EffectEvent
      (effect [_ _ _]
        (when (and (not= reason :replaced) @stopped)
          (terminate-worker))))))

(defn- terminate-when-idle
  "Event that stops the worker when no drain runs."
  []
  (ptk/reify ::terminate-when-idle
    ptk/EffectEvent
    (effect [_ state _]
      (when (nil? (::drain state))
        (terminate-worker)))))

(defn- tokens-commit?
  [file-ids event]
  (when (or (dch/commit? event) (ptk/type? ::dch/remote-changes-applied event))
    (let [{target-id :file-id :keys [source redo-changes]} @event]
      (and (contains? file-ids target-id)
           (contains? #{:local :remote} source)
           (pv/tokens-change? redo-changes)))))

(defn leaves-file?
  "True when `event` closes the workspace, restores a version or loads the
  file again: the pages of the run won't be the ones of the file."
  [event]
  (or (ptk/type? ::dw/finalize-workspace event)
      (ptk/type? ::dw/initialize-workspace event)
      (ptk/type? ::dw/initialize-file event)
      (ptk/type? ::dwv/restore-version event)
      (ptk/type? ::dwv/restore-version-from-plugins event)))

(defn forget
  "Event that forgets the last run and the pages a stopped run left, when
  the file is closed, restored or loaded again."
  []
  (ptk/reify ::forget
    ptk/UpdateEvent
    (update [_ state]
      (dissoc state ::last ::left))))

(defn- rolled-back?
  "True when `event` tells that commits of `file-id` were reverted after a
  failed save: the tokens a run drains for may be among them."
  [file-id event]
  (and (ptk/type? ::dps/rolled-back event)
       (contains? (:file-ids (deref event)) file-id)))

(defn- stopper
  "Observable of the event that ends the run `run-id` of `file-id` when the
  tokens change again (a new drain follows the propagation of the change,
  or the correction of the page when it doesn't propagate), a failed save
  reverts commits of the file, or the workspace closes, restores a version
  or loads its file again, while the run lasts."
  [stream state run-id]
  (let [file-id   (:current-file-id state)
        source-id (cfo/get-effective-tokens-source (dsh/lookup-file-data state))
        file-ids  (cond-> #{file-id} source-id (conj source-id))]
    (->> stream
         (rx/filter #(or (tokens-commit? file-ids %) (rolled-back? file-id %) (leaves-file? %)))
         (rx/take 1)
         (rx/map #(stop run-id (if (leaves-file? %) :closed :replaced)))
         (rx/take-until (rx/filter #(and (ptk/type? ::run-ended %) (= run-id (deref %))) stream)))))

(defn- run-ended
  [run-id]
  (ptk/reify ::run-ended
    cljs.core/IDeref
    (-deref [_] run-id)

    ptk/UpdateEvent
    (update [_ state]
      (if (current-run? state run-id)
        (dissoc state ::drain)
        state))

    ptk/WatchEvent
    (watch [_ _ stream]
      ;; The worker stops when no drain comes for a while
      (->> (rx/timer idle-terminate-ms)
           (rx/take-until (rx/filter (ptk/type? ::start) stream))
           (rx/map (fn [_] (terminate-when-idle)))))))

(defn- page-open?
  "True when an editor has `page-id` open, this session or another one: the
  values of an open page are set by the editors on it
  (`app.main.data.workspace.tokens.correction`)."
  [state page-id]
  (or (= page-id (:current-page-id state))
      (leader/page-editor? (:workspace-presence state) page-id)))

(defn- run-admitted?
  [state]
  (let [{:keys [guard base]} (::drain state)
        file-id (:current-file-id state)]
    (and (not (dch/restore-edit-blocked? state (:current-file-id state)))
         (not (get-in state [:workspace-global :preview-id]))
         (= base (dch/get-commit-context state file-id))
         (or (nil? guard) (guard state)))))

(defn- apply-chunks
  "Event that applies the first of `chunks`, what is left of `result`, the
  drain of `page-id` for the tokens `version`, and then the next ones. Each
  one goes only while the run and the version are the ones to drain, no
  editor has the page open and its shapes still hold what the worker read:
  the objects are still `sent-objects`, or the values match. The page is
  saved and its thumbnails cleared once some chunk is `applied?`."
  [run-id page-id version sent-objects result chunks applied?]
  (ptk/reify ::apply-chunks
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id (:current-file-id state)
            page    (dsh/lookup-page state page-id)
            chunk   (first chunks)
            run?    (current-run? state run-id)
            done    (rx/concat
                     (if applied?
                       (rx/concat
                        (dwt/clear-stale-thumbnails file-id page-id result)
                        ;; Each page is saved as soon as it is set
                        (rx/of (ptk/data-event ::page-applied {:page-id page-id})
                               ::dps/force-persist))
                       (rx/empty))
                     (if run? (rx/of (next-page run-id)) (rx/empty)))]
        (cond
          (and run? (not (run-admitted? state)))
          (rx/of (stop run-id :replaced))

          (or (not run?)
              (nil? chunk)
              (nil? page)
              (not= version (get-in state [::drain :version]))
              (page-open? state page-id))
          done

          ;; The same objects: nothing changed the page since it was sent
          (not (or (identical? sent-objects (:objects page))
                   (holds-read-values? page (:undo-changes chunk))))
          (do (l/inf :hint "drained page changed meanwhile, left for the editors" :page-id (str page-id))
              done)

          :else
          (rx/of (commit-chunk file-id chunk
                               (fn [_]
                                 (rx/concat
                                  (rx/ignore (tm/next-task))
                                  (rx/of (apply-chunks run-id page-id version nil result (rest chunks) true))))
                               #(rx/of (stop run-id :replaced)))))))))

(defn- page-drained
  "Event that applies `result`, the drain of `page-id` for the tokens
  `version` from its objects `sent-objects`, and goes on with the next page
  of the run."
  [run-id page-id version sent-objects result]
  (ptk/reify ::page-drained
    ptk/WatchEvent
    (watch [_ state _]
      (cond
        (not (current-run? state run-id))
        (rx/empty)

        (nil? result)
        (rx/of (next-page run-id))

        :else
        (rx/of (apply-chunks run-id page-id version sent-objects result (chunks result) false))))))

(defn- thumbnails-found
  "Event that clears `result`, the stale thumbnails of `page-id` for the
  tokens `version`, and goes on with the next page of the run."
  [run-id page-id version result]
  (ptk/reify ::thumbnails-found
    ptk/WatchEvent
    (watch [_ state _]
      (cond
        (not (current-run? state run-id))
        (rx/empty)

        (not (run-admitted? state))
        (rx/of (stop run-id :replaced))

        (= version (get-in state [::drain :version]))
        (rx/concat
         (dwt/clear-stale-thumbnails (:current-file-id state) page-id result)
         (rx/of (next-page run-id)))

        :else
        (rx/of (next-page run-id))))))

(defn- page-message
  "The request `cmd` for `page`, with its shapes as they are encoded."
  [cmd page version token-names]
  (cond-> {:cmd cmd
           :page page
           :values version
           :token-names token-names}
    (= cmd :tokens/drain-page) (assoc :custom-fonts (fonts/custom-fonts))))

(defn- ask-page
  "Observable of the answer of the worker to `message`, that fails when the
  request ends with none: a job that throws in the worker ends it so."
  [message]
  (->> (rx/defer #(ask-worker message))
       (rx/throw-if-empty #(ex-info "no answer from the drain worker" {:cmd (:cmd message)}))))

(defn- encode-changed
  "Observable that completes once the shapes of `objects` changed in memory
  are encoded again, `chunk-size` of them per task: the message to the
  worker would otherwise encode them all at once. The others travel as they
  are encoded."
  [objects]
  (if (omap/objects-map? objects)
    (->> (rx/from (partition-all chunk-size (omap/changed-ids objects)))
         (rx/mapcat (fn [ids]
                      (rx/concat
                       (rx/defer #(do (omap/compact-ids objects ids)
                                      (rx/empty)))
                       (tm/next-task))))
         (rx/ignore))
    (rx/empty)))

(defn- next-page
  "Event that takes the first page waiting in the run `run-id`, to clear its
  thumbnails or to set it, or ends the run when there is none."
  [run-id]
  (ptk/reify ::next-page
    ptk/UpdateEvent
    (update [_ state]
      (if (current-run? state run-id)
        (update state ::drain
                (fn [{:keys [thumbnails queue] :as drain}]
                  (if (seq thumbnails)
                    (assoc drain :pass :thumbnails :current (first thumbnails) :thumbnails (vec (rest thumbnails)))
                    (assoc drain :pass :values :current (first queue) :queue (vec (rest queue))))))
        state))

    ptk/WatchEvent
    (watch [_ state stream]
      (let [{:keys [current pass version token-names]} (::drain state)
            page (some->> current (dsh/lookup-page state))]
        (cond
          (not (current-run? state run-id))
          (rx/empty)

          (not (run-admitted? state))
          (rx/of (stop run-id :replaced))

          (nil? current)
          (rx/of (run-ended run-id))

          ;; The worker tells the pages with nothing to set: looking for
          ;; them here would decode every shape on the main thread
          (or (nil? page) (page-open? state current))
          (rx/of (next-page run-id))

          :else
          (->> (rx/concat
                (encode-changed (:objects page))
                ;; Asked once the shapes are encoded
                (if (= pass :thumbnails)
                  (->> (ask-page (page-message :tokens/stale-thumbnails page version token-names))
                       (rx/map #(thumbnails-found run-id current version %)))
                  (->> (ask-page (page-message :tokens/drain-page page version token-names))
                       (rx/mapcat (fn [result]
                                    (rx/concat (rx/ignore (activity/pause))
                                               (rx/of (page-drained run-id current version (:objects page) result))))))))
               (rx/catch (fn [cause]
                           (l/wrn :hint "drain stopped" :page-id (str current) :cause cause)
                           (rx/of (stop run-id :failed))))
               ;; A run stopped leaves its page
               (rx/take-until (rx/filter #(and (ptk/type? ::stop %) (= run-id (deref %))) stream))))))))

(defn- left-pages
  "The pages that a stopped run of the current file left, if any."
  [state]
  (let [left (::left state)]
    (when (and (= (:file-id left) (:current-file-id state))
               (seq (:page-ids left)))
      left)))

(defn- start-run
  "Event that drains the pages `page-ids`, out of date with the tokens
  `version` (token name to resolved value), for the token names
  `token-names` (nil for any token); a new run takes the pages a stopped
  run left too, and is the attempt `attempt` of its pages."
  [version token-names page-ids attempt guard]
  (let [new-run-id (random-uuid)]
    (ptk/reify ::start
      ptk/UpdateEvent
      (update [_ state]
        (if (and guard (not (guard state)))
          state
          (let [base (dch/get-commit-context state (:current-file-id state))
                {:keys [queue current] :as drain} (::drain state)
                left  (::left state)
                ;; The pages left by a run stopped in this file
                left  (when (= (:file-id left) (:current-file-id state)) left)
                state (-> state
                          (dissoc ::left)
                          (assoc ::last {:file-id (:current-file-id state) :version version}))]
            (cond
              (nil? drain)
              (let [pages (merge-pages page-ids (:page-ids left))]
                (assoc state ::drain {:run-id new-run-id
                                      :attempt attempt
                                      :guard guard
                                      :base base
                                      :version version
                                      :token-names (if (some? left)
                                                     (merge-names token-names (:token-names left))
                                                     token-names)
                                      :thumbnails pages
                                      :queue pages}))

              (and (= version (:version drain)) (= base (:base drain)))
              ;; The same tokens: only the pages that don't wait yet
              (let [waiting (cond-> (set queue) (some? current) (conj current))
                    added   (into [] (remove waiting) page-ids)]
                (update state ::drain
                        #(-> %
                             (assoc :guard guard)
                             (update :thumbnails (fn [pages] (into (vec pages) added)))
                             (update :queue (fn [queue] (into (vec queue) added)))
                             (update :token-names merge-names token-names))))

              :else
              ;; Newer tokens: their pages and the ones not set yet, the page
              ;; in progress included, as its result is discarded when it comes
              (let [{left-names :token-names left-pages :page-ids} (not-set drain)
                    pages (merge-pages page-ids left-pages)]
                (update state ::drain assoc
                        :version version
                        :guard guard
                        :base base
                        :token-names (merge-names token-names left-names)
                        :thumbnails pages
                        :queue pages))))))

      ptk/WatchEvent
      (watch [_ state stream]
        ;; A new run starts its loop; a run in progress takes the new pages
        (when (current-run? state new-run-id)
          (rx/merge
           (stopper stream state new-run-id)
           (rx/of (next-page new-run-id))))))))

(defn start
  "Event that drains the pages `page-ids`, left out of date with
  `resolved-tokens` by a lazy change of the tokens `changed` (a map of
  token name to token, nil for any token)."
  ([resolved-tokens changed page-ids]
   (start resolved-tokens changed page-ids nil))
  ([resolved-tokens changed page-ids guard]
   (start-run (cltp/resolved-values resolved-tokens)
              (when (some? changed) (vec (keys changed)))
              page-ids
              1 guard)))

(defn restart
  "Event that drains again `page-ids`, for any token, after a change of the
  tokens that sets no page, when `resolved-tokens` differ from the ones of
  the last run; otherwise only the pages a stopped run left, if any."
  [resolved-tokens page-ids]
  (ptk/reify ::restart
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id (:current-file-id state)
            version (cltp/resolved-values resolved-tokens)]
        (cond
          (not= {:file-id file-id :version version} (::last state))
          (rx/of (start resolved-tokens nil page-ids))

          (left-pages state)
          ;; No changed token: the run takes the token names of the pages left
          (rx/of (start resolved-tokens {} []))

          :else
          (rx/empty))))))

(defn resume
  "Event that drains, with `resolved-tokens`, the pages that a run stopped
  by a change of the tokens of another session left, if any: that session
  drains only the pages of its own change."
  [resolved-tokens]
  (ptk/reify ::resume
    ptk/WatchEvent
    (watch [_ state _]
      (when (left-pages state)
        ;; No changed token: the run takes the token names of the pages left
        (rx/of (start resolved-tokens {} []))))))

(defn- retry
  "Event that drains again, for the tokens `version`, the pages that a run
  stopped by a failure of the worker left, when no run started since and
  they have attempts left."
  [version]
  (ptk/reify ::retry
    ptk/WatchEvent
    (watch [_ state _]
      (when-let [{:keys [attempt guard]} (and (nil? (::drain state)) (left-pages state))]
        (when (< attempt max-attempts)
          (rx/of (start-run version [] [] (inc attempt) guard)))))))
