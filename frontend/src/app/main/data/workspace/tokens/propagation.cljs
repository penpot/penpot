;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.tokens.propagation
  "Sets the shapes to the values of their tokens after the tokens change.

  Only the token attributes that are out of date are set: the ones whose
  shape holds another value than its token resolves to, the stale ones and
  the unassigned ones (§ `app.common.types.token-values`)."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.files.tokens :as cfo]
   [app.common.logging :as l]
   [app.common.logic.tokens-propagation :as cltp]
   [app.common.thumbnails :as thc]
   [app.common.time :as ct]
   [app.common.types.file :as ctf]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence :as-alias dps]
   [app.main.data.persistence.lock :as plk]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.main-propagation :as dwmp]
   [app.main.data.workspace.reflow :as wrf]
   [app.main.data.workspace.thumbnails :as dwt]
   [app.main.data.workspace.tokens.application :as dwta]
   [app.main.data.workspace.tokens.drain :as drain]
   [app.main.data.workspace.tokens.lookup :as lookup]
   [app.main.data.workspace.tokens.page-values :as pv]
   [app.main.data.workspace.tokens.progress :as dwtpr]
   [app.main.data.workspace.undo :as dwu]
   [app.main.fonts :as fonts]
   [app.util.activity :as activity]
   [app.util.timers :as tm]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]
   [potok.v2.core :as ptk]))

;; Change this to :info :debug or :trace to debug this module, or :warn to reset to default
(l/set-level! :warn)

;; Targets ---------------------------------------------------------------------

(defn- token-names
  "Names of the `changed` tokens, nil for any token."
  [changed]
  (when (some? changed) (vec (keys changed))))

(defn- candidate-ids
  "Ids of the shapes of `objects` that may be out of date: the ones that
  apply some of the `changed` tokens, or every shape with tokens when
  `changed` is nil."
  [objects changed]
  (pv/candidate-ids objects (token-names changed)))

(defn- main-ids
  "Ids of the main components on `page-id`, from the components of `fdata`,
  without reading the other shapes of the page."
  [fdata page-id objects]
  (into []
        (comp (remove :deleted)
              (filter #(= page-id (:main-instance-page %)))
              (map :main-instance-id)
              (filter #(contains? objects %)))
        (vals (:components fdata))))

(defn- users-by-root
  "Map of each shape of `root-ids` to the ids of the shapes under it, or
  itself, that apply the `changed` tokens, found without decoding the
  shapes that are still encoded: on the main thread, unlike
  `pv/page-stale-thumbnails` in the drain worker."
  [objects root-ids changed]
  (let [root-ids (set root-ids)
        found    (volatile! {})
        roots-of (fn roots-of [id]
                   (if (contains? @found id)
                     (get @found id)
                     (let [parent-id (when-not (or (nil? id) (= id uuid/zero))
                                       (lookup/parent-id objects id))
                           roots     (cond-> (if (and (some? parent-id) (not= parent-id id))
                                               (roots-of parent-id)
                                               [])
                                       (contains? root-ids id) (conj id))]
                       (vswap! found assoc id roots)
                       roots)))]
    (reduce (fn [users id]
              (reduce #(update %1 %2 (fnil conj []) id) users (roots-of id)))
            {}
            (candidate-ids objects changed))))

(defn- thumbnail-frame-ids
  "Ids of the frames of `page-id` with a stored frame thumbnail."
  [state file-id page-id]
  (let [prefix (dm/str file-id "/" page-id "/")]
    (into []
          (comp (filter #(str/starts-with? % prefix))
                (map thc/parse-object-id)
                (filter #(= "frame" (:tag %)))
                (keep :frame-id))
          (keys (:thumbnails state)))))

(defn- stale-thumbnails
  "Events that clear the thumbnails of the frames `frame-ids` and of the
  main components `main-ids` of `page-id` that hold shapes applying the
  `changed` tokens."
  [file-id page-id objects frame-ids main-ids changed]
  (let [users  (users-by-root objects (concat frame-ids main-ids) changed)
        stale? #(contains? users %)]
    (dwt/clear-stale-thumbnails file-id page-id {:frame-ids (filter stale? frame-ids)
                                                 :main-ids  (filter stale? main-ids)})))

;; Propagation -----------------------------------------------------------------

(defn reconciliation-context-current?
  "Whether a recovery read still refers to the visible live consumer."
  [state {:keys [file-id load-id vern]}]
  (let [file (dsh/lookup-file state file-id)]
    (and (= file-id (:current-file-id state))
         (= load-id (:workspace-load-id state))
         (= vern (:vern file))
         (some? (:data file))
         (not (get-in state [:workspace-global :preview-id])))))

(defn- resolution-input
  [state]
  [(dwta/base-font-size state)
   (dsh/get-token-resolution-input (dsh/lookup-tokens-status state) (dsh/lookup-tokens-lib state))])

(defn- get-resolution-source-scope
  [state]
  (let [source-id (cfo/get-effective-tokens-source (dsh/lookup-file-data state))
        source    (dsh/lookup-file state source-id)]
    [source-id (:vern source) (:library-of source) (:library-link-id source)
     (get-in state [:workspace-library-link-confirmations source-id])]))

(defn- run-current?
  [state {:keys [base context recovery token-input source source-scope current? derived-from]}]
  (let [file-id (:current-file-id state)
        current (dwta/resolution-source state)]
    (and (if recovery
           (reconciliation-context-current? state context)
           (= base (dch/get-commit-context state file-id)))
         (not (get-in state [:workspace-global :preview-id]))
         (or (nil? current?) (current? state))
         (or (nil? context) (= source-scope (get-resolution-source-scope state)))
         (dch/restore-allows-commit? state file-id derived-from)
         (or (and (identical? (:tokens-lib source) (:tokens-lib current))
                  (identical? (:tokens-status source) (:tokens-status current))
                  (= (:base-font-size source) (:base-font-size current)))
             (= token-input (resolution-input state))))))

(defn- propagate-page
  "Events that set the out of date shapes of a scope (`plan-scopes`) to
  `resolved-tokens`, in one commit tagged with `tags`. With
  `:thumbnails-only?` they clear the thumbnails it leaves out of date
  instead. The commit only follows tokens already committed, so it goes
  through while saves fail."
  [it state resolved-tokens changed
   {:keys [page-id root-ids thumbnails-only? main-ids frame-ids background?
           undo-group recovery? guard]
    scope-targets :targets} tags]
  (let [file-id  (get state :current-file-id)
        page     (dsh/lookup-page state file-id page-id)
        objects  (:objects page)
        other?   (not= page-id (get state :current-page-id))

        targets
        (cond
          (some? scope-targets)
          scope-targets

          thumbnails-only?
          {}

          (some? root-ids)
          (cltp/out-of-date-targets objects resolved-tokens
                                    :ids (into [] (comp (mapcat #(cfh/get-children-ids-with-self objects %))
                                                        (distinct))
                                               root-ids)
                                    :unassigned? true)

          :else
          (cltp/out-of-date-targets objects resolved-tokens
                                    :ids (candidate-ids objects changed)
                                    :unassigned? true))

        changes
        (-> (pcb/empty-changes it)
            (pv/page-propagation page resolved-tokens targets
                                 {:fonts @fonts/fontsdb
                                  :geometry (dwta/geometry-mode state page-id)
                                  :record-values? (dwta/lazy? state)
                                  :reset-position-data? other?})
            (cond-> (seq tags) (update :tags (fnil into #{}) tags))
            (cond-> (or background? recovery?) (pcb/set-save-undo? false))
            (cond-> (and (some? undo-group) (not background?) (not recovery?))
              (assoc :undo-group undo-group))
            (assoc :file-id file-id
                   :revision-undo-group (when-not (or background? recovery?)
                                          (:revision-undo-group guard))
                   ::dch/derived-from (:derived-from guard)))]

    (rx/concat
     (dwta/commit-token-values state changes page-id objects targets true)
     (dwt/clear-stale-thumbnails file-id page-id (pv/stale-thumbnail-ids objects (pv/changed-shape-ids changes)))
     (if thumbnails-only?
       (stale-thumbnails file-id page-id objects frame-ids main-ids changed)
       (rx/empty)))))

(defn- page-affected?
  "True when `page` may have something to set for the `changed` tokens."
  [page changed]
  (pv/page-affected? page (token-names changed)))

(defn- page-scopes
  "Scopes that cover the pages of the file that may have something to
  update for the `changed` tokens, the current page first and always.
  With `lazy?` the other pages only clear their out of date thumbnails;
  with `thumbnails-only?` the current page too."
  [state changed lazy? thumbnails-only?]
  (let [fdata           (dsh/lookup-file-data state)
        file-id         (get state :current-file-id)
        current-page-id (get state :current-page-id)]
    (for [page-id (cons current-page-id
                        (remove #(= % current-page-id) (:pages fdata)))
          :let    [current? (= page-id current-page-id)
                   page     (dsh/get-page fdata page-id)
                   thumbs?  (and lazy? (or thumbnails-only? (not current?)))
                   main-ids (when thumbs? (main-ids fdata page-id (:objects page)))
                   frames   (when thumbs? (thumbnail-frame-ids state file-id page-id))]
          :when   (or current?
                      (if thumbs?
                        (or (seq main-ids) (seq frames) (some? (:background-token page)))
                        (page-affected? page changed)))]
      (cond-> {:page-id page-id}
        thumbs? (assoc :thumbnails-only? true :main-ids main-ids :frame-ids frames)))))

(defn- page-done
  "Event emitted when a scope has been set."
  [scope-id]
  (ptk/data-event ::page-done {:scope-id scope-id}))

(defn- page-done?
  [scope-id event]
  (and (ptk/type? ::page-done event)
       (= scope-id (:scope-id (deref event)))))

(defn- wait-for-user
  "Observable that emits once the user makes a pause, or at once when a
  newer change of the tokens waits for this one."
  [state stream]
  (if (> (count (::running state)) 1)
    (rx/of nil)
    (->> (rx/merge (activity/pause)
                   (rx/filter (ptk/type? ::propagate-workspace-tokens) stream))
         (rx/take 1))))

(defn- propagate-scope
  [resolved-tokens changed scope tags scope-id]
  (ptk/reify ::propagate-scope
    cljs.core/IDeref
    (-deref [_] scope-id)

    ptk/WatchEvent
    (watch [it state stream]
      ;; A failure still ends its work, so the dialog closes
      (->> (rx/defer
            (fn []
              (if-not (and (run-current? state (:guard scope))
                           (dsh/lookup-page state (:page-id scope)))
                (rx/of (dwtpr/work-done (:units scope 0))
                       (page-done scope-id))
                (let [whole?  (and (nil? (:targets scope))
                                   (not (:thumbnails-only? scope))
                                   (nil? (:root-ids scope)))
                      objects (when whole? (:objects (dsh/lookup-page state (:page-id scope))))
                      targets (when whole?
                                (cltp/out-of-date-targets objects resolved-tokens
                                                          :ids (candidate-ids objects changed)
                                                          :unassigned? true))]
                  (cond
                    ;; The work in the background waits for a pause of the user
                    (and (:background? scope)
                         (not (::waited? scope)))
                    (->> (wait-for-user state stream)
                         (rx/map #(propagate-scope resolved-tokens changed (assoc scope ::waited? true)
                                                   tags scope-id)))

                    (and whole? (dwtpr/long-work? objects targets))
                    ;; The dialog that blocks the workspace is painted before the work
                    (rx/concat
                     (rx/of (dwtpr/show))
                     (->> (rx/of (propagate-scope resolved-tokens changed (assoc scope :targets targets) tags scope-id))
                          (rx/delay dwtpr/paint-delay-ms)))

                    :else
                    (rx/concat
                     (propagate-page it state resolved-tokens changed
                                     (cond-> scope whole? (assoc :targets targets))
                                     tags)
                     (rx/of (dwtpr/work-done (:units scope 0))
                            (page-done scope-id))))))))
           (rx/catch #(rx/concat (rx/of (dwtpr/work-done (:units scope 0))
                                        (page-done scope-id))
                                 (rx/throw %)))))))

(defn- run-scopes
  "Observable that propagates `resolved-tokens` to each scope of `scopes`,
  one after another, letting the browser paint and handle input between
  them. Each scope reads the state left by the previous one."
  [stream resolved-tokens changed scopes tags]
  (if (empty? scopes)
    (rx/empty)
    (let [scope-id (uuid/next)]
      (rx/concat
       (rx/merge
        (->> stream
             (rx/filter (partial page-done? scope-id))
             (rx/take 1)
             (rx/ignore))
        (rx/of (propagate-scope resolved-tokens changed (first scopes) tags scope-id)))
       (rx/ignore (tm/next-task))
       (rx/defer #(run-scopes stream resolved-tokens changed (rest scopes) tags))))))

(defn changed-tokens
  "Entries of `resolved-tokens` whose resolved value differs from the one
  in `previous-tokens`."
  [resolved-tokens previous-tokens]
  (into {}
        (remove (fn [[token-name token]]
                  (= (:resolved-value token)
                     (dm/get-in previous-tokens [token-name :resolved-value]))))
        resolved-tokens))

(defn running-propagations
  "Ids of the propagations started and not finished yet."
  [state]
  (get state ::running))

(defn- propagation-finished
  [run-id]
  (ptk/reify ::propagation-finished
    cljs.core/IDeref
    (-deref [_] run-id)

    ptk/UpdateEvent
    (update [_ state]
      (update state ::running disj run-id))))

;; Undo actions ----------------------------------------------------------------

(defn- action-shape-ids
  "Ids of the shapes of the current page changed by the history entry of
  the undo action `undo-group`, and of their ancestors: the pipelines that
  resize texts and lay out boards mark their work on them."
  [state undo-group]
  (let [objects (dsh/lookup-page-objects state)
        item    (->> (get-in state [:workspace-undo :items])
                     (filter #(contains? (:undo-groups %) undo-group))
                     (last))]
    (into #{}
          (comp (keep #(when (= :mod-obj (:type %)) (:id %)))
                (filter #(contains? objects %))
                (mapcat #(cons % (cfh/get-parent-ids objects %))))
          (:redo-changes item))))

(def action-max-wait
  "Milliseconds an undo action of the tokens waits for the texts and
  layouts it changed to settle before it is ended as late, so undo and
  redo never wait for a font that does not load."
  5000)

(defn- finish-action-when-settled
  "Ends the undo action `undo-group` once the shapes it changed have no
  layout or text work left (see `app.main.data.workspace.reflow`), so the
  texts it resized are in its history entry. After `action-max-wait`, it
  is ended as late: the work still to come joins its entry only if
  nothing was done since (see `app.main.data.workspace.undo`)."
  [undo-group]
  (ptk/reify ::finish-action-when-settled
    ptk/WatchEvent
    (watch [_ state stream]
      (let [stopper (rx/filter (ptk/type? ::dw/finalize-workspace) stream)]
        (rx/merge
         (->> (rx/merge (wrf/settled (action-shape-ids state undo-group))
                        stopper)
              (rx/take 1)
              ;; Work is often marked done from inside a state update, which
              ;; would overwrite an update made meanwhile
              (rx/observe-on :async)
              (rx/map (fn [_] (dwu/finish-action undo-group))))
         ;; Without effect once the action is ended
         (->> (rx/timer action-max-wait)
              (rx/take-until stopper)
              (rx/map (fn [_] (dwu/finish-action undo-group {:late? true})))))))))

;; Runs ------------------------------------------------------------------------

(defn- plan-scopes
  "The scopes that set the `changed` tokens in `state` (see `run-scopes`),
  each with the `:units` of work it weighs, and their total `:units`;
  whether the pages after the first only clear their thumbnails in the
  background (`:background?`) and whether the drain sets the other pages
  (`:drain-pages?`)."
  [state changed {:keys [page-id root-ids thumbnails-only? undo-group]}]
  (let [lazy?        (dwta/lazy? state)
        drain-pages? (and lazy? (drain/enabled?) (nil? root-ids) (not thumbnails-only?))
        scopes       (if (some? root-ids)
                       [{:page-id page-id :root-ids root-ids}]
                       (cond-> (vec (page-scopes state changed lazy? thumbnails-only?))
                         drain-pages? (subvec 0 1)))
        scopes       (cond->> scopes
                       (some? undo-group) (mapv #(assoc % :undo-group undo-group)))
        background?  (boolean (and (next scopes) (every? :thumbnails-only? (rest scopes))))
        ;; The current page weighs as much as the other pages waited for
        scopes       (into [(assoc (first scopes) :units (if background? 1 (max 1 (dec (count scopes)))))]
                           (map #(if background? (assoc % :background? true :units 0) (assoc % :units 1)))
                           (rest scopes))]
    {:scopes       scopes
     :units        (reduce + (map :units scopes))
     :background?  background?
     :drain-pages? drain-pages?}))

(defn- resolve-changed
  "Observable of `[resolved-tokens changed]`: the active tokens of `state`
  resolved, and the ones that change, the tokens `token-names`, the ones
  whose value differs from `previous-tokens` resolved with
  `previous-base-font-size` (the current one when nil), or nil for any
  token."
  [state previous-tokens previous-base-font-size token-names]
  (->> (dwta/resolve-sets (dwta/active-tokens state) (dwta/base-font-size state))
       (rx/mapcat
        (fn [resolved-tokens]
          (cond
            (some? token-names)
            (rx/of [resolved-tokens (select-keys resolved-tokens token-names)])

            (some? previous-tokens)
            (->> (dwta/resolve-sets previous-tokens (d/nilv previous-base-font-size (dwta/base-font-size state)))
                 (rx/map #(vector resolved-tokens (changed-tokens resolved-tokens %))))

            :else
            (rx/of [resolved-tokens nil]))))))

(defn- mark-unassigned-page
  "Event that makes the unassigned shapes of the page `page-id` that apply
  the `changed` tokens keep the values of their tokens, with the changed
  ones stale: the readers set them until the page is set. A page that is
  gone or became the current one is left alone."
  [page-id resolved-tokens changed guard]
  (ptk/reify ::mark-unassigned-page
    ptk/WatchEvent
    (watch [it state _]
      (let [page (dsh/get-page (dsh/lookup-file-data state) page-id)]
        (if (or (nil? page)
                (= page-id (:current-page-id state))
                (not (run-current? state guard)))
          (rx/empty)
          (let [objects (:objects page)
                changes (-> (pcb/empty-changes it)
                            (pcb/with-page page)
                            (pcb/set-save-undo? false)
                            (cltp/mark-unassigned objects
                                                  (candidate-ids objects changed)
                                                  resolved-tokens
                                                  (token-names changed)))]
            (if (seq (:redo-changes changes))
              (rx/of (dch/commit-changes (assoc changes
                                                :tags #{:token-propagation}
                                                :revision-tags #{:derived/tokens}
                                                :revision-undo-group (:revision-undo-group guard)
                                                ::dch/derived-from (:derived-from guard)
                                                ;; Follows the tokens already committed
                                                :ignore-save-lock true)))
              (rx/empty))))))))

(defn- mark-unassigned-pages
  "Observable of the events that mark the unassigned shapes of the pages of
  `state` other than the current one (`mark-unassigned-page`), one page per
  task: finding them decodes the shapes of the page, so the browser paints
  and handles input between the pages."
  [state resolved-tokens changed guard]
  (let [current (:current-page-id state)]
    (->> (rx/from (remove #(= % current) (:pages (dsh/lookup-file-data state))))
         (rx/mapcat (fn [page-id]
                      (rx/concat
                       (rx/ignore (tm/next-task))
                       (rx/of (mark-unassigned-page page-id resolved-tokens changed guard))))))))

(defn- propagate
  "Events that set the shapes to `resolved-tokens`, for the `changed` tokens,
  as one undo step: the current page first and then the other pages, or
  the drain. With `:action?` the step is the undo action `:undo-group`
  (see `app.main.data.workspace.undo`), ended once the current page has
  settled; otherwise an undo transaction."
  [state stream resolved-tokens changed {:keys [root-ids action? undo-group thumbnails-only? context guard] :as opts}]
  (let [{:keys [scopes units background? drain-pages?]} (plan-scopes state changed opts)
        recovery?  (some? context)
        scopes     (mapv #(assoc % :guard guard :recovery? recovery?) scopes)
        ;; The other pages are set later
        mark?      (and (dwta/lazy? state) (nil? root-ids) (not thumbnails-only?))
        undo-id    (js/Symbol)
        undo-start (if (or action? recovery?)
                     (rx/empty)
                     (rx/of (dwu/start-undo-transaction undo-id :timeout false)))
        closed*    (volatile! false)
        undo-end   (cond
                     action? (rx/of (finish-action-when-settled undo-group))
                     recovery? (rx/empty)
                     :else (rx/defer #(do (vreset! closed* true)
                                          (rx/of (dwu/commit-undo-transaction undo-id)))))
        ;; A failure closes the transaction if still open; an action is
        ;; ended by its run
        undo-abort (rx/defer #(if (or action? recovery? @closed*)
                                (rx/empty)
                                (rx/of (dwu/commit-undo-transaction undo-id))))
        tpoint     (ct/tpoint-ms)
        ;; Covering every shape it updates the copies itself
        tags       (when (nil? root-ids) #{:token-propagation})
        ;; The other pages are set later, so the change and the current page are saved alone
        later?     (or background? drain-pages?)]
    (l/inf :status "START" :hint "propagate-tokens"
           :tokens (count resolved-tokens) :pages (count scopes))
    (->> (rx/concat
          (rx/of (dwtpr/add-work units))
          undo-start
          (run-scopes stream resolved-tokens changed (take 1 scopes) tags)
          (if mark? (mark-unassigned-pages state resolved-tokens changed guard) (rx/empty))
          (if background? undo-end (rx/empty))
          ;; The texts of the current page are laid out before the other
          ;; pages are set
          (if (or (next scopes) drain-pages?)
            (rx/of ::dw/layout-texts)
            (rx/empty))
          ;; The change and the pages set so far are saved once the dialog closes
          (if later? (rx/of (dwtpr/persist-when-closed)) (rx/empty))
          (run-scopes stream resolved-tokens changed (rest scopes) tags)
          (if (and (next scopes) (not later?))
            (rx/of (dwtpr/persist-when-closed))
            (rx/empty))
          (if background? (rx/empty) undo-end)
          ;; The pages left out of date
          (if drain-pages?
            (let [current-page-id (:current-page-id state)]
              (rx/of (drain/start resolved-tokens changed
                                  (into [] (remove #(= % current-page-id))
                                        (:pages (dsh/lookup-file-data state)))
                                  #(run-current? % guard))))
            (rx/empty)))
         (rx/catch #(rx/concat undo-abort (rx/throw %)))
         (rx/finalize
          #(l/inf :status "END" :hint "propagate-tokens" :elapsed (tpoint))))))

(defn tokens-resolved
  "Event emitted when a propagation has resolved the active tokens of the
  workspace: `resolved-tokens`, for `source` (see `dwta/resolution-source`)."
  [source resolved-tokens]
  (ptk/data-event ::tokens-resolved (assoc source :resolved resolved-tokens)))

(defn- apply-resolved-propagation
  [run-id resolved changed {:keys [guard action? undo-group] :as opts}]
  (ptk/reify ::apply-resolved-propagation
    ptk/WatchEvent
    (watch [_ state stream]
      (let [finish (if action? (rx/of (dwu/finish-action undo-group)) (rx/empty))
            done   (rx/of (ptk/data-event ::resolution-applied run-id))]
        (rx/concat
         (->> (rx/defer
               (fn []
                 (if (run-current? state guard)
                   (rx/concat
                    (rx/of (tokens-resolved (dwta/resolution-source state) resolved))
                    (if (or (nil? changed) (seq changed))
                      (propagate state stream resolved changed opts)
                      finish))
                   finish)))
              (rx/catch #(rx/concat finish done (rx/throw %))))
         done)))))

(defn- run-propagation
  "The work of a propagation, from the state when the previous one has
  finished. With `:action?` the undo action `:undo-group` is ended also
  when there is nothing to set or the propagation fails."
  [run-id base {:keys [previous-tokens previous-base-font-size token-names action? undo-group
                       context recovery current? ::dch/derived-from] :as opts}]
  (ptk/reify ::run-propagation
    ptk/WatchEvent
    (watch [_ state stream]
      (let [guard  {:base base
                    :context context
                    :recovery recovery
                    :token-input (resolution-input state)
                    :source (dwta/resolution-source state)
                    :source-scope (when context (get-resolution-source-scope state))
                    :current? current?
                    :derived-from derived-from
                    :revision-undo-group (when-not context
                                           (get opts :revision-undo-group undo-group))}
            finish (if action?
                     (rx/of (dwu/finish-action undo-group))
                     (rx/empty))]
        (rx/concat
         ;; A failure still ends the run, so the next ones go on
         (->> (rx/defer
               (fn []
                 (if (and (or (nil? context) (reconciliation-context-current? state context))
                          (run-current? state guard)
                          (some? (dwta/active-tokens state)))
                   (->> (resolve-changed state previous-tokens previous-base-font-size token-names)
                        (rx/mapcat
                         (fn [[resolved-tokens changed]]
                           (rx/merge
                            (->> stream
                                 (rx/filter #(and (ptk/type? ::resolution-applied %) (= run-id @%)))
                                 (rx/take 1)
                                 (rx/ignore))
                            (rx/of (apply-resolved-propagation run-id resolved-tokens changed
                                                               (assoc opts :guard guard)))))))
                   finish)))
              (rx/catch #(rx/concat
                          finish
                          (rx/of (propagation-finished run-id))
                          (rx/throw %))))
         (rx/of (propagation-finished run-id)))))))

(declare propagate-workspace-tokens)

(defn commit-token-changes
  "Commit `changes`, a change of the tokens or of the base font size, at
  once, and then set the shapes to the new values, as one undo action
  (see `app.main.data.workspace.undo`): one undo brings back the change,
  the values it propagated and the sizes of the texts they resize, even
  when other edits are made meanwhile. While saves fail the change is
  refused, and nothing follows it."
  [changes]
  (ptk/reify ::commit-token-changes
    ptk/WatchEvent
    (watch [_ state _]
      (when (and (seq (:redo-changes changes))
                 (not (plk/locked? state)))
        (let [undo-group (d/nilv (:undo-group changes) (uuid/next))]
          (rx/of
           (dwu/start-action undo-group)
           (dwmp/commit-with-follow-up
            (-> changes
                (assoc :undo-group undo-group)
                ;; The propagation, not the commit watcher, sets the current page.
                (update :tags (fnil conj #{}) :token-propagation))
            (fn [commit]
              (rx/of (propagate-workspace-tokens
                      {:previous-tokens (dwta/active-tokens state)
                       :previous-base-font-size (dwta/base-font-size state)
                       :undo-group undo-group
                       :revision-undo-group (get commit :revision-undo-group undo-group)
                       :action? true
                       ::dch/derived-from (::dch/context commit)})))
            #(rx/of (dwu/finish-action undo-group)))))))))

(defn propagate-library-tokens
  "Set the shapes `root-ids` of the page `page-id` of the library
  `library-id`, open as a library of the current file, and their children,
  to the values of the active tokens of the library. The values follow the
  tokens, so they are not an undo step."
  [library-id page-id root-ids]
  (ptk/reify ::propagate-library-tokens
    ptk/WatchEvent
    (watch [it state _]
      (let [library (dsh/lookup-file state library-id)
            data    (:data library)
            page    (dsh/get-page data page-id)
            objects (:objects page)
            sets    (cfo/get-active-token-sets (cfo/get-tokens-status data) (cfo/get-tokens-lib data))
            ids     (into [] (comp (mapcat #(cfh/get-children-ids-with-self objects %)) (distinct)) root-ids)]
        (when (and (some? page) (seq sets) (seq ids))
          (->> (dwta/resolve-sets sets (d/parse-double (ctf/get-base-font-size data) 16))
               (rx/mapcat
                (fn [resolved-tokens]
                  (let [targets (cltp/out-of-date-targets objects resolved-tokens :ids ids :unassigned? true)
                        changes (-> (pcb/empty-changes it page-id)
                                    (pv/page-propagation page resolved-tokens targets
                                                         {:fonts @fonts/fontsdb
                                                          :record-values? (contains? (:features library) "token-values/v1")
                                                          :reset-position-data? true})
                                    (pcb/set-save-undo? false)
                                    (assoc :file-id library-id))]
                    (if (empty? (:redo-changes changes))
                      (rx/empty)
                      (rx/of (dch/commit-changes changes))))))))))))

(defn propagate-workspace-tokens
  "Set the shapes to the resolved values of the active tokens, where they
  are out of date. Options:
  - `:page-id` and `:root-ids` limit it to those shapes and their
    descendants. Without them it covers every page of the file, with a
    commit each.
  - `:previous-tokens`, the active token sets before a change, limits it to the
    shapes that apply the tokens whose resolved value changed.
  - `:previous-base-font-size`: the base font size `:previous-tokens`
    resolve with, the current one by default.
  - `:token-names` limits it to the shapes that apply those tokens.
  - `:undo-group`: the commits are undone with the other ones of that
    group.
  - `:action?`: `:undo-group` is a pending undo action, ended when the
    current page has settled (see `commit-token-changes`).
  - `:thumbnails-only?`: set no shape, only clear the thumbnails left out
    of date, on every page.
  - `:context`: match the consumer opening and version and do not put the
    resulting token values in local undo.
  - `:recovery`: resolve a recovery read without waiting for older work.
    Requires `:context`; a new persistence proof with the same token input
    does not invalidate this run.
  - `:current?`: check the link that started a recovery before applying
    any of its scopes.

  With the `token-values/v1` feature the pages other than the current
  one only clear their thumbnails left out of date (see `dwta/lazy?`).

  Ordinary propagation waits for previous ordinary work to finish."
  ([]
   (propagate-workspace-tokens nil))
  ([{:keys [recovery] :as opts}]
   (let [run-id        (uuid/next)
         base*         (volatile! nil)
         previous-run* (volatile! nil)]
     (ptk/reify ::propagate-workspace-tokens
       ptk/UpdateEvent
       (update [_ state]
         (vreset! base* (dch/get-commit-context state (:current-file-id state)))
         (when-not recovery
           (vreset! previous-run* (::last-run state)))
         (cond-> (update state ::running (fnil conj #{}) run-id)
           (not recovery) (assoc ::last-run run-id)))

       ptk/WatchEvent
       (watch [_ state stream]
         (let [previous-run @previous-run*]
           (rx/concat
            (if (contains? (::running state) previous-run)
              (->> stream
                   (rx/filter #(and (ptk/type? ::propagation-finished %)
                                    (= previous-run (deref %))))
                   (rx/take 1)
                   (rx/ignore))
              (rx/empty))
            (rx/of (run-propagation run-id @base* opts)))))))))
