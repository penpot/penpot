;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.errors
  "Generic error handling"
  (:require
   [app.common.exceptions :as ex]
   [app.common.time :as ct]
   [app.config :as cf]
   [app.main.data.auth :as da]
   [app.main.data.event :as ev]
   [app.main.data.helpers :as dsh]
   [app.main.data.modal :as modal]
   [app.main.data.nitrate :as dnt]
   [app.main.data.notifications :as ntf]
   [app.main.data.workspace :as-alias dw]
   [app.main.features :as features]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.main.worker]
   [app.util.dom :as dom]
   [app.util.globals :as g]
   [app.util.http :as http]
   [app.util.i18n :as i18n :refer [tr]]
   [app.util.timers :as ts]
   [app.util.webapi :as wapi]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]
   [potok.v2.core :as ptk]))

;; From app.main.data.workspace we can use directly because it causes a circular dependency
(def reload-file nil)

;; Will contain the latest error report assigned
(def last-report nil)

;; Will contain last uncaught exception
(def last-exception nil)

(defn is-plugin-error?
  "This is a placeholder that always return false. It will be
  overwritten when plugin system is initialized. This works this way
  because we can't import plugins here because plugins requires full
  DOM.

  This placeholder is set on app.plugins/initialize event"
  [_]
  false)

;; Re-entrancy guard: prevents on-error from calling itself recursively.
;; If an error occurs while we are already handling an error (e.g. the
;; notification emit itself throws), we log it and bail out immediately
;; instead of recursing until the call-stack overflows.
(def ^:private handling-error? (volatile! false))

;; --- Stale-asset error detection and auto-reload
;;
;; When the browser loads JS modules from different builds (e.g.  shared.js from
;; build A and main-dashboard.js from build B because you loaded it in the
;; middle of a deploy per example), keyword constants referenced across modules
;; will be undefined. This manifests as TypeError messages containing
;; "$cljs$cst$" and "is undefined" or "is null".

(defn stale-asset-error?
  "Returns true if the error matches a cross-build module mismatch or
  a browser failure to load a dynamic import.

  Two mismatch patterns can appear depending on which cross-module
  reference is accessed first:

  1. Keyword constants  – names contain '$cljs$cst$'; these arise when a
     compiled keyword defined in shared.js is absent in the version of
     shared.js already resident in the browser.

  2. Protocol dispatch – names contain '$cljs$core$I'; these arise when
     main-workspace.js (new build) tries to invoke a protocol method on
     an object whose prototype was stamped by an older shared.js that
     used different mangled property names (e.g. the LazySeq /
     instaparse crash: 'Cannot read properties of undefined (reading
     \\'$cljs$core$IFn$_invoke$arity$1$\\')').

  Dynamic imports can also fail when a deployment removes the old
  build's assets. The same browser messages can have other causes;
  throttled-reload limits repeated reloads."
  [cause]
  (when (some? cause)
    (let [message (ex-message cause)]
      (and (string? message)
           (or (str/includes? message "Failed to fetch dynamically imported module")
               (str/includes? message "error loading dynamically imported module")
               (str/includes? message "Importing a module script failed")
               (and (or (str/includes? message "$cljs$cst$")
                        (str/includes? message "$cljs$core$I"))
                    (or (str/includes? message "is undefined")
                        (str/includes? message "is null")
                        (str/includes? message "is not a function")
                        (str/includes? message "Cannot read properties of undefined"))))))))

(defn exception->error-data
  [cause]
  (let [data (ex-data cause)]
    (-> data
        (assoc :hint (or (:hint data) (ex-message cause)))
        (assoc ::instance cause)
        (assoc ::trace (.-stack cause)))))

;; Events in flight when each exception was caught, as report lines
(defonce ^:private in-flight-by-cause (js/WeakMap.))

;; Events kept from each end of a long in-flight list
(def ^:private in-flight-edge-size 10)

(defn- in-flight-lines
  "Report lines for the in-flight `events`, outermost first; a long list
  keeps only both ends."
  [events]
  (let [total (count events)
        size  in-flight-edge-size]
    (if (<= total (* 2 size))
      (mapv ptk/repr-event events)
      (-> []
          (into (map ptk/repr-event) (take size events))
          (conj (str "... " (- total (* 2 size)) " more ..."))
          (into (map ptk/repr-event) (take-last size events))))))

(defn- record-in-flight!
  "Keeps the events the store is processing for the report of `cause`.
  Runs synchronously on the error path: when an event's `update`, `effect`
  or synchronous `watch` throws, the last line is that event. When a
  `watch` pipeline fails on a value from the store stream, the store has
  already finished that value, so the lines show the events that emitted
  it, not the event that owns the pipeline."
  [cause]
  (try
    (when (ex/exception? cause)
      (when-let [events (not-empty (ptk/in-flight-events st/state))]
        (.set in-flight-by-cause cause (in-flight-lines events))))
    (catch :default _
      nil)))

(defn on-error
  "A general purpose error handler.

  Protected by a re-entrancy guard: if an error is raised while this
  function is already on the call stack (e.g. the notification emit
  itself fails), we print it to the console and return immediately
  instead of recursing until the call-stack is exhausted."
  [error]
  (if @handling-error?
    (do
      (js/console.error "[on-error] re-entrant call suppressed")
      (ex/print-throwable error))
    (do
      (vreset! handling-error? true)
      (record-in-flight! (if (map? error) (::instance error) error))
      (try
        (if (map? error)
          (ptk/handle-error error)
          (let [data (exception->error-data error)]
            (ptk/handle-error data)))
        (finally
          (vreset! handling-error? false))))))

;; Inject dependency to remove circular dependency
(set! app.main.worker/on-error on-error)

;; Set the main potok error handler
(reset! st/on-error on-error)

;; --- Environment failures
;;
;; Failures caused by the user's environment (connectivity, a degraded or
;; misconfigured service) are not application defects. They are reported to the
;; audit log as compact events and must never reach the internal error reports
;; (`unhandled-exception`/`exception-page`), which trigger alerts.

(def environment-error-types
  "Error types produced by the environment rather than by an application
  defect: the shared transient transport set (`repo/retryable-types`) plus
  the nitrate-specific failures and the lazy module download failure."
  (into rp/retryable-types #{:nitrate-unavailable
                             :nitrate-not-configured
                             :module-load}))

(defn environment-error?
  [cause]
  (contains? environment-error-types (:type (ex-data cause))))

(defn- report-context
  "Common context header for every report format."
  [cause]
  (let [team-id    (:current-team-id @st/state)
        file-id    (:current-file-id @st/state)
        profile-id (:profile-id @st/state)
        data       (ex-data cause)]
    (with-out-str
      (println "Context:")
      (println "--------------------")
      (println "Timestamp:" (ct/format-inst (ct/now) :rfc1123))
      (println "Hint:     " (or (ex/get-hint cause) "--"))
      (println "Prof ID:  " (str (or profile-id "--")))
      (println "Team ID:  " (str (or team-id "--")))
      (when-let [file-id (or (:file-id data) file-id)]
        (println "File ID:  " (str file-id)))
      (println "Version:  " (:full cf/version))
      (println "HREF:     " (rt/get-current-href)))))

(defn- generate-full-report
  "Complete report: context, formatted throwable (including `ex-data`), the
  events in flight when the error was caught (when recorded) and the last
  events."
  [cause]
  (with-out-str
    (print (report-context cause))
    (println)

    (println
     (ex/format-throwable cause))
    (println)

    (when-let [lines (.get in-flight-by-cause cause)]
      (println "Events in flight when the error was caught (outermost first):")
      (println "--------------------")
      (run! println lines)
      (println))

    (println "Last events:")
    (println "--------------------")
    (println (st/format-last-events))
    (println)))

(defn- generate-compact-report
  "Reduced report for environment failures: context plus the error type, code
  and uri. It skips the stack trace, the `ex-data` dump (which may contain
  request headers) and the last-events list."
  [cause]
  (let [data (ex-data cause)]
    (with-out-str
      (print (report-context cause))
      (println)
      (println "Error:")
      (println "--------------------")
      (println "Type: " (or (:type data) "--"))
      (println "Code: " (or (:code data) "--"))
      (when-let [uri (:uri data)]
        (println "URI:  " uri)))))

(defn generate-report
  "Build the report string for `cause`.

  `:format` selects the payload: `:full` (default) includes the formatted
  throwable, the in-flight and the last events; `:compact` keeps only the
  context and the error type/code/uri, for environment failures. The option
  is accepted both as keyword arguments and as a trailing map."
  [cause & {:keys [format] :or {format :full}}]
  (try
    (case format
      :compact (generate-compact-report cause)
      (generate-full-report cause))
    (catch :default err
      (.error js/console "error on generating report" err)
      ;; Keep this function total: `flash` reserves a report slot before
      ;; generating it, so returning nil here would consume the slot
      ;; without emitting anything.
      (str "Report generation failed: " (or (ex-message err) "--")
           "\nOriginal hint: " (or (ex/get-hint cause) "--")))))

;; --- Error report governor
;;
;; Bounds the volume of reports emitted by a single browser session. Each
;; report carries a fingerprint; the first occurrence is always emitted and
;; repeated occurrences of the same fingerprint within `report-window-ms`
;; are counted but not emitted. The next emitted report carries the number
;; of occurrences since the previous one as `:occurrences`. The report name
;; is part of the fingerprint, so a handled report never coalesces with an
;; unhandled/exception-page report of the same cause.
;;
;; The fingerprint cache is bounded: when it is full, the fingerprint
;; inserted first is evicted (FIFO order), so memory cannot grow without
;; limit. Eviction drops the evicted fingerprint's pending counter with
;; it, so its next occurrence emits as a fresh report (`:occurrences`
;; 1): a bounded precision trade-off, not an accounting bug.

(def report-window-ms
  "Minimum time between two reports with the same fingerprint."
  (* 2 60 1000))

(def max-tracked-fingerprints
  "Maximum number of fingerprints kept in the governor cache."
  2000)

(defn initial-report-state
  []
  {:entries {}
   :order   #queue []})

(defonce ^:private report-governor
  (atom (initial-report-state)))

(defn reset-report-governor!
  "Testing helper: clear the governor state."
  []
  (reset! report-governor (initial-report-state)))

(defn- label
  [v]
  (cond
    (nil? v)     ""
    (keyword? v) (name v)
    (string? v)  v
    :else        (str v)))

(defn error-fingerprint
  "Stable identity of an error, used to group repeated reports.

  The report name is part of the identity, so a `handled-exception` report
  never coalesces with an `unhandled-exception`/`exception-page` report of
  the same cause (those two do reach the error reports and alerts).

  Environment failures drop the stack frame: their internal call site is an
  implementation detail, and keeping it would fragment the grouping."
  [event-name cause]
  (let [data  (ex-data cause)
        ftype (or (:type data) :unknown)
        code  (or (:code data) :unknown)
        hint  (or (ex/get-hint cause) "")
        base  (str (label event-name) "|" (label ftype) "|" (label code) "|"
                   (str/prune hint 120))]
    (if (environment-error? cause)
      base
      (let [;; A JS stack string starts with "Error: <message>". The first
            ;; actual frame is the first subsequent line shaped like a
            ;; frame: skipping the message line and matching on `(` tolerates
            ;; wrapper-prepended stacks instead of trusting the position.
            frame (or (some->> (.-stack cause)
                               (str/lines)
                               (drop 1)
                               (filter #(str/includes? % "("))
                               (first))
                      "")]
        (str base "|" (str/prune frame 120))))))

(defn- evict-oldest
  "Drops the fingerprint inserted first. `:order` mirrors the insertion
  order of `:entries`, so this is O(1)."
  [state]
  (let [fingerprint (peek (:order state))]
    (-> state
        (update :entries dissoc fingerprint)
        (update :order pop))))

(defn reserve-report*
  "Pure decision step of the report governor.

  Given the governor `state`, an error `fingerprint` and the current time in
  milliseconds, returns the next governor state with this occurrence's
  decision attached: `::emit` tells whether it must be emitted and
  `::occurrences` carries the counter (present only when `::emit` is true)."
  [state fingerprint now]
  (let [entry   (get-in state [:entries fingerprint])
        emit?   (or (nil? entry)
                    (>= (- now (:emitted-at entry)) report-window-ms))
        pending (or (:pending entry) 0)]
    (cond
      ;; New fingerprint: insert it, evicting the oldest when the cache
      ;; is full.
      (and emit? (nil? entry))
      (let [state (cond-> state
                    (>= (count (:entries state)) max-tracked-fingerprints)
                    (evict-oldest))]
        (-> state
            (assoc-in [:entries fingerprint] {:emitted-at now :pending 0})
            (update :order conj fingerprint)
            (assoc ::emit true)
            (assoc ::occurrences (inc pending))))

      ;; Known fingerprint re-emitted after the window: keep its position.
      emit?
      (-> state
          (assoc-in [:entries fingerprint] {:emitted-at now :pending 0})
          (assoc ::emit true)
          (assoc ::occurrences (inc pending)))

      ;; Suppressed occurrence: only the counter moves.
      :else
      (-> state
          (update-in [:entries fingerprint :pending] inc)
          (assoc ::emit false)
          (dissoc ::occurrences)))))

(defn reserve-report!
  "Reserve a slot for a report. Returns the updated governor state, whose
  `::emit`/`::occurrences` describe the decision for this occurrence."
  [fingerprint now]
  (swap! report-governor reserve-report* fingerprint now))

(defn- reserve!
  "Common reservation step shared by `submit-report` and the `flash`
  pipeline: fingerprint the cause and ask the governor. Returns the
  occurrence count when this report must be emitted, nil when the
  governor suppresses it."
  [event-name cause]
  (let [state (reserve-report! (error-fingerprint event-name cause)
                               (inst-ms (ct/now)))]
    (when (::emit state)
      {:occurrences (::occurrences state)})))

(defn- emit-report!
  "Emit the audit event for a report that is already reserved by the
  governor."
  [event-name report hint occurrences]
  (st/emit!
   (ev/event {::ev/name event-name
              :hint hint
              :href (rt/get-current-href)
              :report report
              :occurrences occurrences
              :renderer (features/get-active-renderer @st/state)})))

(defn submit-report
  "Report the error report to the audit log subsystem, subject to the
  report governor.

  `cause` must be the exception the report describes: a report without a
  cause is ignored (and does not consume a governor reservation), so every
  report shares the same fingerprint format.

  `report` is either the report string or a zero-arg function building
  it: the function runs only when the governor grants emission, so
  suppressed occurrences never pay the report-building cost."
  [& {:keys [event-name report hint cause]
      :or {event-name "unhandled-exception"}}]
  (when (and (ex/exception? cause)
             (not (str/empty? hint))
             (or (string? report) (fn? report))
             (string? event-name))
    (when-let [{:keys [occurrences]} (reserve! event-name cause)]
      (emit-report! event-name
                    (if (fn? report) (report) report)
                    hint
                    occurrences))))

(def ^:private update-loop-observe-ms
  "Time the scheduler trips are counted after the first one, so the report
  tells a loop that goes on (many trips) from a long chain of updates that
  ends (one trip)."
  5000)

(def ^:private update-loop-stack-lines
  "Lines kept from the stack of the last trip."
  25)

(defonce ^:private update-loop-warned-at
  (volatile! 0))

;; The trips counted since the first one of the current report, or nil
(defonce ^:private update-loop-run
  (volatile! nil))

(defn- current-stack
  []
  (.-stack (js/Error.)))

(defn- stack-head
  [stack]
  (some->> (str/lines stack)
           (take update-loop-stack-lines)
           (str/join "\n")))

(defn- report-update-loop
  []
  (try
    (when-let [{:keys [rounds trips stack last-stack events objects]} @update-loop-run]
      (vreset! update-loop-run nil)
      (if (< trips 2)
        ;; One trip is a long chain of updates that ended (per example a
        ;; burst of plugin changes), not a loop: no report, and the window
        ;; stays open for a real loop
        (vreset! update-loop-warned-at 0)
        (let [cause (ex-info "update loop throttled"
                             (cond-> {:type :internal
                                      :code :update-loop-throttled
                                      :rounds rounds
                                      :trips trips
                                      :observed-ms update-loop-observe-ms}
                               (some? objects)
                               (assoc :page-objects objects)

                               (some? last-stack)
                               (assoc :last-trip-stack (stack-head last-stack))))]
          ;; The trace must show where the first trip happened, not this
          ;; delayed call.
          (set! (.-stack cause) stack)
          (when (seq events)
            (.set in-flight-by-cause cause (in-flight-lines events)))
          (submit-report :event-name "unhandled-exception"
                         :hint (ex-message cause)
                         :report (fn [] (generate-report cause))
                         :cause cause))))
    (catch :default _
      nil)))

(defn on-update-loop
  "Handler for the rumext update scheduler trips: logs the throttled
  update loop and reports it as an unhandled exception with the events
  being processed, at most once per `report-window-ms`. The report waits
  `update-loop-observe-ms` and counts the trips meanwhile; a single trip
  is not reported. Runs inside
  store watchers and effect bodies, so it never throws."
  [{:keys [rounds]}]
  (try
    (if (some? @update-loop-run)
      (vswap! update-loop-run #(-> %
                                   (update :trips inc)
                                   (assoc :last-stack (current-stack))))
      (let [now (inst-ms (ct/now))]
        (when (>= (- now @update-loop-warned-at) report-window-ms)
          (vreset! update-loop-warned-at now)
          (let [events (ptk/in-flight-events st/state)]
            (.warn js/console "[update-scheduler] update loop throttled; in-flight events:"
                   (into-array (map ptk/repr-event events)))
            (vreset! update-loop-run
                     {:rounds rounds
                      :trips 1
                      :stack (current-stack)
                      :events events
                      :objects (some-> (dsh/lookup-page-objects @st/state) count)})
            ;; Report outside the loop that tripped the scheduler, as an
            ;; unhandled exception: a throttled loop is an application
            ;; defect, so it must reach the error reports and alerts, not
            ;; only audit.
            (ts/schedule update-loop-observe-ms report-update-loop)))))
    (catch :default _
      nil)))

(defn- download-report!
  [report event]
  (dom/prevent-default event)
  (let [blob (wapi/create-blob report "text/plain")
        uri  (wapi/create-uri blob)]
    (dom/trigger-download-uri "report" "text/plain" uri)
    (ts/schedule-on-idle #(wapi/revoke-uri uri))))

(defn- report-format
  "Payload format for `cause`: compact for environment failures, full
  otherwise."
  [cause]
  (if (environment-error? cause) :compact :full))

(defn- emit-flash-report!
  "Reserves, generates and emits the flash report. Returns the generated
  report string, or nil when nothing is emitted (non-exception cause,
  `:silent` type, empty hint or denied governor reservation)."
  [type cause]
  (when (ex/exception? cause)
    (when-let [event-name (case type
                            :handled "handled-exception"
                            :unhandled "unhandled-exception"
                            :silent nil)]
      (let [format      (report-format cause)
            report-hint (ex/get-hint cause)]
        (when (and (string? report-hint) (not (str/empty? report-hint)))
          (when-let [{:keys [occurrences]} (reserve! event-name cause)]
            (let [generated (generate-report cause {:format format})]
              (emit-report! event-name
                            generated
                            report-hint
                            occurrences)
              generated)))))))

(defn flash
  "Show error notification banner and emit error report.
  A nil timeout keeps the notification visible until dismissed or replaced.
  A `:tag` lets the notification be hidden later by that tag. `:level`
  defaults to `:error`.

  The payload format is derived from the cause: environment failures get a
  compact report. The audit event name is the canonical one requested by
  `:type` (`handled-exception`/`unhandled-exception`); it is an external
  contract, so flash never reclassifies it.

  The report is reserved before being generated, so repeated errors that
  fall inside the governor window do not pay the report-building cost.
  With `:report-link?` the toast always carries a download link: when no
  report is emitted (suppressed repeat, empty hint, `:silent`), one is
  generated for the link alone, without emitting it.

  The whole body (report pipeline first, toast after) runs inside a single
  `ts/schedule` callback: nothing report- or toast-related executes
  synchronously on the error handler's stack. A failure while reporting or
  notifying is logged to the console and never propagates; the toast is
  still attempted.

  Returns a promise resolving with the generated report (or nil when
  nothing is emitted) once the scheduled callback completes. The promise
  is total: it never rejects. Production callers ignore it
  (fire-and-forget); it exists so tests can await completion instead of
  reasoning about timer order.

  The notification is scheduled asynchronously (via `ts/schedule`) to
  avoid pushing a new event into the potok store while the store's own
  error-handling pipeline is still on the call stack.  Emitting
  synchronously from inside an error handler creates a re-entrant
  event-processing cycle that can exhaust the JS call stack
  (RangeError: Maximum call stack size exceeded)."
  [& {:keys [type hint cause timeout tag report-link? links level]
      :or {type :handled timeout 5000 level :error}}]
  (js/Promise.
   (fn [resolve _reject]
     (ts/schedule
      (fn []
        (let [report      (try (emit-flash-report! type cause)
                               (catch :default err
                                 (.error js/console "error on emitting report" err)
                                 nil))
              link-report (when report-link?
                            (or report
                                (when (ex/exception? cause)
                                  (generate-report cause {:format (report-format cause)}))))
              ;; The download link comes first because `:report-link?` is
              ;; what puts the report on the toast at all; caller links are
              ;; the recovery actions and follow it.
              all-links   (cond-> []
                            link-report
                            (conj {:label (tr "labels.download" "report.txt")
                                   :callback (partial download-report! link-report)})
                            (seq links) (into links))]
          (try (st/emit!
                (ntf/show
                 (cond-> {:content (or ^boolean hint (tr "errors.generic"))
                          :type :toast
                          :level level
                          :timeout timeout}
                   (some? tag)
                   (assoc :tag tag)

                   (seq all-links)
                   (assoc :links all-links))))
               (catch :default err
                 (.error js/console "error on emitting toast" err)))
          (resolve report)))))))

(defn- handle-connectivity-error
  "Report a failure caused by the user's connectivity. These are audit-only
  telemetry with a compact payload: they never reach the internal error
  reports and a stack trace adds nothing for a network condition."
  [error prefix]
  (when-let [cause (::instance error)]
    (ex/print-throwable cause :prefix prefix))
  (flash :cause (::instance error)
         :type :handled
         :hint (tr "errors.connection-error")))

(defn- handle-transport-error
  "Reports a failure whose answer did not come from the backend. These affect
  one request and pass on their own, so the user keeps the page and gets a
  toast."
  [error prefix]
  (when-let [cause (::instance error)]
    (ex/print-throwable cause :prefix prefix))
  (flash :cause (::instance error) :type :handled))

(defmethod ptk/handle-error :network
  [error]
  ;; Transient network errors (e.g. lost connectivity, DNS failure)
  ;; should not replace the entire page with an error screen. Show a
  ;; non-intrusive toast instead and let the user continue working.
  (handle-connectivity-error error "Network Error"))

(defmethod ptk/handle-error :offline
  [error]
  ;; Status 0 (browser offline) must not fall through to `:default`:
  ;; that would report it as an unhandled application error.
  (handle-connectivity-error error "Offline Error"))

(defmethod ptk/handle-error :gateway-error
  [error]
  (handle-connectivity-error error "Gateway Error"))

(defmethod ptk/handle-error :rate-limit
  [error]
  (handle-transport-error error "Rate Limit Error"))

(defmethod ptk/handle-error :unexpected-response
  [error]
  (handle-transport-error error "Unexpected Response"))

(def ^:private delegated-persistence-types
  "Save failure causes routed to their own error handler: retaining the
  changes cannot resolve them. A save answered not-found (file gone, edit
  rights lost, missing data) is not here: it keeps the workspace open and
  notifies like any other failed save."
  #{:authentication})

(defn- delegated-persistence-failure?
  [{:keys [type cause-type code]}]
  (or (contains? delegated-persistence-types type)
      (contains? delegated-persistence-types cause-type)
      ;; The retained changes no longer apply to the restored version.
      (= :vern-conflict code)))

(def ^:private unhandled-persistence-types
  "Save failure causes that are application defects, not expected
  outcomes: the client asked for something the server refused, or the
  server or our own code broke. They must reach the internal reports and
  the alerts, so they are reported as unhandled.
  Environment failures are deliberately absent: the user's connection is
  not our bug, and they land here once the retry budget is spent.
  `:assertion` is absent on purpose too, because its own handler already
  reports it as handled."
  #{:validation :server-error :internal})

(defn- persistence-report-type
  "The audit event name a save failure gets. `persistence-failed` wraps the
  original cause under `:type :persistence` and keeps the real type in
  `:cause-type`, so `:cause-type` wins: reading `:type` alone would match the
  wrapper and never the cause."
  [{:keys [type cause-type]}]
  (if (contains? unhandled-persistence-types (or cause-type type))
    :unhandled
    :handled))

(defn- reload-page-link
  "Recovery action for a save failure: reload the window.

  Persistence stops for the session once a save fails terminally, and
  reloading is the only way to get a fresh one without the user having to
  know they can also leave the file and come back. `location.reload` is the
  pattern used elsewhere in the app for a full restart."
  []
  {:label (tr "labels.reload-page")
   :callback (fn [event]
               (dom/prevent-default event)
               (js/location.reload))})

(def persistence-failed-tag
  "Tag of the save failure notification, hidden once a save lands."
  :persistence-failed)

(defn flash-persistence
  "Notifies a save failure. With `:retrying` the failure is transient and
  the queue keeps trying in the background, so the toast says the changes
  are kept and offers no reload, which would lose them. `:busy` tells that
  the server was too busy, not out of reach."
  [cause & {:keys [retrying busy]}]
  (let [data (ex-data cause)]
    (cond
      (delegated-persistence-failure? data)
      ;; The persistence state wraps the failure and records the original
      ;; type under :cause-type; dispatch on it to reach the cause's handler.
      (on-error (-> (exception->error-data cause)
                    (assoc :type (or (:cause-type data) (:type data)))))

      retrying
      (flash :cause cause
             :type (persistence-report-type data)
             :timeout nil
             :tag persistence-failed-tag
             :report-link? true
             :hint (if busy
                     (tr "errors.save-still-retrying-busy")
                     (tr "errors.save-still-retrying")))

      (= :save-permission-denied (:code data))
      (flash :cause cause
             :type (persistence-report-type data)
             :timeout nil
             :tag persistence-failed-tag
             :report-link? true
             :links [(reload-page-link)]
             :hint (tr "errors.save-permission-lost" (i18n/c (:unsaved-commits data 0))))

      :else
      (flash :cause cause
             :type (persistence-report-type data)
             :timeout nil
             :tag persistence-failed-tag
             :report-link? true
             :links [(reload-page-link)]
             :hint (tr "errors.save-failed")))))

(defmethod ptk/handle-error :persistence
  [error]
  ;; The persistence failure event reports the original cause. Waiters still
  ;; reject, but must not report that same incident again.
  (when-not (::handled? error)
    (flash-persistence (::instance error))))

(defmethod ptk/handle-error :internal
  [error]
  (st/emit! (rt/assign-exception error))
  (when-let [cause (::instance error)]
    (ex/print-throwable cause :prefix "Internal Error")))

(defmethod ptk/handle-error :default
  [error]
  (if (and (string? (:hint error))
           (str/starts-with? (:hint error) "Assert failed:"))
    (ptk/handle-error (assoc error :type :assertion))
    (when-let [cause (::instance error)]
      (ex/print-throwable cause :prefix "Unexpected Error")
      (flash :cause cause :type :unhandled))))

(def recoverable-wasm-codes
  "WASM error codes that show a toast; any other code shows the error page."
  #{:non-blocking :wasm-reload-context-failure :viewer-canvas-failed})

(defmethod ptk/handle-error :wasm-error
  [error]
  (when-let [cause (::instance error)]
    (ex/print-throwable cause)
    (if (contains? recoverable-wasm-codes (:code error))
      (flash :type :handled :cause cause)
      (st/emit! (rt/assign-exception error)))))

(defn- handle-wasm-effect-error
  [cause]
  (let [{:keys [type code]} (ex-data cause)]
    (if (and (= type :wasm-error) (contains? recoverable-wasm-codes code))
      (on-error cause)
      (throw cause))))

(defn wrap-wasm-effect
  "Runs the React effect fn `f` and guards the cleanup fn it returns: a
  recoverable WASM error goes to `on-error`, any other error is rethrown."
  [f]
  (let [result (try
                 (f)
                 (catch :default cause
                   (handle-wasm-effect-error cause)
                   nil))]
    (if (fn? result)
      (fn []
        (try
          (result)
          (catch :default cause
            (handle-wasm-effect-error cause))))
      result)))

;; We receive a explicit authentication error; If the uri is for
;; workspace, dashboard, viewer or settings, then assign the exception
;; for show the error page. Otherwise this explicitly clears all
;; profile data and redirect the user to the login page.
(defn- show-authentication-error
  [error]
  (let [message (tr "errors.auth.unable-to-login")
        uri     (rt/get-current-href)

        show-error?
        (or (str/includes? uri "workspace")
            (str/includes? uri "dashboard")
            (str/includes? uri "view")
            (str/includes? uri "settings"))]

    (if show-error?
      (st/async-emit! (rt/assign-exception error))
      (do
        (st/emit! (da/logout))
        (ts/schedule 500 #(st/emit! (ntf/warn message)))))))

;; The user does belong to an organization with SSO active, but there is
;; no provider to send them to (unusable or incomplete SSO config). Show
;; the SSO error dialog, which offers an explicit retry, rather than
;; claiming they have no access.
(defn- show-sso-error
  [{:keys [organization-id team-id]}]
  (let [uri (rt/get-current-href)]
    (st/async-emit!
     (rt/assign-exception {:type :sso-error
                           :organization-id organization-id
                           :team-id team-id
                           :is-workspace (str/includes? uri "workspace")
                           :is-dashboard (str/includes? uri "dashboard")}))))

;; A page issues many SSO-guarded requests at once, and all of them fail
;; together the moment the organization SSO session lapses; without this
;; only-one-in-flight guard each of them would start its own identity
;; provider round-trip.
(def ^:private sso-renewal-pending? (volatile! false))

(defn- renew-organization-sso
  "Recover from a request rejected by the organization SSO gate.

  Asks the backend what can be done for the current location and acts on
  the answer: go through the identity provider when there is one (it
  re-authenticates transparently while the user still has a live session
  with it), retry the location when the gate turns out to be satisfied
  already (another tab renewed the session, or SSO was turned off), show
  the SSO error dialog when SSO is required but unusable, and report a
  permission failure only when the user really has no access to the team.
  A failing check is left to the generic error handling, so a network
  blip is not turned into a permission error."
  [{:keys [organization-id team-id] :as error}]
  (when-not @sso-renewal-pending?
    (vreset! sso-renewal-pending? true)
    (let [query-string (rt/get-current-query-string)]
      (->> (dnt/check-organization-sso
            {:organization-id organization-id
             :team-id team-id
             :query-string query-string})
           ;; Release the guard however the check ends, including an
           ;; unsubscription or a completion without a result: a stuck guard
           ;; would silently drop every later rejection.
           (rx/finalize (fn [] (vreset! sso-renewal-pending? false)))
           (rx/subs! (fn [{:keys [authorized reason redirect-uri]}]
                       (cond
                         ;; SSO must be renewed and we know where to send them
                         (some? redirect-uri)
                         (st/emit! (rt/nav-raw :uri (str redirect-uri)))

                         ;; The gate is satisfied after all, so the request
                         ;; that failed can be retried. Only an affirmative
                         ;; reason is accepted here: reloading on any
                         ;; unrecognized "authorized" answer would spin
                         ;; whenever the reload hits the same rejection.
                         (= :sso-satisfied reason)
                         (st/emit! (rt/reload false))

                         ;; SSO is required but the provider is unusable
                         (not authorized)
                         (show-sso-error error)

                         ;; No access to the team, so the gate was never
                         ;; evaluated: this really is a permission failure
                         :else
                         (show-authentication-error error)))
                     on-error)))))

(defmethod ptk/handle-error :authentication
  [error]
  ;; Without an organization or a team there is nothing to check, and asking
  ;; anyway would fail schema validation and report that instead of the
  ;; authentication problem the user actually hit.
  (if (and (= :nitrate-sso-required (get error :code))
           (or (some? (get error :organization-id))
               (some? (get error :team-id))))
    (renew-organization-sso error)
    (show-authentication-error error)))

;; User-facing permission errors show a translated message and report as
;; handled with the raw backend hint. Every other authorization code is a
;; service-auth, edge (Cloudflare challenge) or unknown failure and keeps
;; the generic handling, including the unhandled report name.
(defn- authorization-toast-hint
  [code]
  (case code
    :not-share-link-owner (tr "errors.not-share-link-owner")
    :profile-blocked      (tr "errors.profile-blocked")
    :profile-not-active   (tr "errors.profile-not-active")
    nil))

(defmethod ptk/handle-error :authorization
  [{:keys [code] :as error}]
  (if-let [hint (authorization-toast-hint code)]
    (do
      (when-let [cause (::instance error)]
        (ex/print-throwable cause :prefix "Authorization Error"))
      (flash :type :handled
             :hint hint
             :cause (::instance error)))
    (ptk/handle-error (assoc error :type :default))))

;; Error that happens on an active business model validation does not
;; passes an validation (example: profile can't leave a team). From
;; the user perspective a error flash message should be visualized but
;; user can continue operate on the application. Can happen in backend
;; and frontend.

(defmethod ptk/handle-error :validation
  [{:keys [code] :as error}]

  (when-let [instance (get error ::instance)]
    (ex/print-throwable instance :prefix "Validation Error"))

  (cond
    (= code :invalid-paste-data)
    (let [message (tr "errors.paste-data-validation")]
      (st/async-emit!
       (ntf/show {:content message
                  :type :toast
                  :level :error
                  :timeout 3000})))

    (= code :vern-conflict)
    (st/emit! (ptk/event ::dw/reload-current-file))

    (= code :snapshot-is-locked)
    (let [message (tr "errors.version-locked")]
      (st/async-emit!
       (ntf/show {:content message
                  :type :toast
                  :level :error
                  :timeout 3000})))

    (= code :only-creator-can-lock)
    (let [message (tr "errors.only-creator-can-lock")]
      (st/async-emit!
       (ntf/show {:content message
                  :type :toast
                  :level :error
                  :timeout 3000})))

    (= code :only-creator-can-unlock)
    (let [message (tr "errors.only-creator-can-unlock")]
      (st/async-emit!
       (ntf/show {:content message
                  :type :toast
                  :level :error
                  :timeout 3000})))

    ;; Rejected profile write: notify and keep the app running
    (= code :props-too-large)
    (let [message (tr "errors.profile-props-too-large")]
      (st/async-emit!
       (ntf/show {:content message
                  :type :toast
                  :level :error
                  :timeout 5000})))

    (= code :snapshot-already-locked)
    (let [message (tr "errors.version-already-locked")]
      (st/async-emit!
       (ntf/show {:content message
                  :type :toast
                  :level :error
                  :timeout 3000})))

    (= code :invalid-sso-config)
    ;; SSO error page needs :organization-id to retry
    (if (:organization-id error)
      (st/async-emit! (rt/assign-exception (assoc error :type :sso-error)))
      (st/async-emit! (rt/assign-exception error)))

    (= code :referential-integrity)
    ;; A rejected local change: validating the shapes of the commit found
    ;; referential integrity errors, so applying it locally aborted. Keep the
    ;; app running and tell the user; the edit was not applied. Report it as
    ;; unhandled too, so the validation details reach the internal reports.
    (let [message (tr "errors.referential-integrity")]
      (flash :cause (get error ::instance)
             :type :unhandled
             :hint message
             :timeout nil
             :report-link? true))

    :else
    (st/async-emit! (rt/assign-exception error))))

;; This is a pure frontend error that can be caused by an active
;; assertion (assertion that is preserved on production builds).
(defmethod ptk/handle-error :assertion
  [error]
  (when-let [cause (::instance error)]
    (flash :cause cause :type :handled)
    (ex/print-throwable cause :prefix "Assertion Error")))

;; ;; All the errors that happens on worker are handled here.
(defmethod ptk/handle-error :worker-error
  [error]
  (ts/schedule
   #(st/emit!
     (ntf/show {:content (tr "errors.internal-worker-error")
                :type :toast
                :level :error
                :timeout 3000})))

  (some-> (::instance error)
          (ex/print-throwable :prefix "Web Worker Error")))

;; Error on parsing an SVG
(defmethod ptk/handle-error :svg-parser
  [_]
  (ts/schedule
   #(st/emit! (ntf/show {:content (tr "errors.svg-parser.invalid-svg")
                         :type :toast
                         :level :error
                         :timeout 3000}))))

;; TODO: should be handled in the event and not as general error handler
(defmethod ptk/handle-error :comment-error
  [_]
  (ts/schedule
   #(st/emit! (ntf/show {:content (tr "errors.comment-error")
                         :type :toast
                         :level :error
                         :timeout 3000}))))

;; That are special case server-errors that should be treated
;; differently.

(defn- handle-exceptional-state
  [error]
  (when-let [instance (get error ::instance)]
    (ex/print-throwable instance :prefix "Exceptional State"))
  (ts/schedule #(st/emit! (rt/assign-exception error))))

(defmethod ptk/handle-error :not-found [error] (handle-exceptional-state error))
(defmethod ptk/handle-error :bad-gateway [error] (handle-exceptional-state error))
(defmethod ptk/handle-error :service-unavailable [error] (handle-exceptional-state error))
(defmethod ptk/handle-error :nitrate-unavailable [error] (handle-exceptional-state error))
(defmethod ptk/handle-error :nitrate-not-configured [error] (handle-exceptional-state error))

(defn- redirect-to-dashboard
  []
  (let [team-id    (:current-team-id @st/state)
        project-id (:current-project-id @st/state)]
    (if (and project-id team-id)
      (st/emit! (rt/nav :dashboard-files {:team-id team-id :project-id project-id}))
      (set! (.-href g/location) ""))))

(defmethod ptk/handle-error :restriction
  [{:keys [code] :as error}]
  (cond
    (= :team-feature-mismatch code)
    (let [message    (tr "errors.team-feature-mismatch" (:feature error))
          on-accept  (constantly nil)]
      (st/emit! (modal/show {:type :alert :message message :on-accept on-accept})))

    (= :file-feature-mismatch code)
    (let [message (tr "errors.file-feature-mismatch" (:feature error))]
      (st/emit! (modal/show {:type :alert :message message :on-accept redirect-to-dashboard})))

    (= :feature-mismatch code)
    (let [message (tr "errors.feature-mismatch" (:feature error))]
      (st/emit! (modal/show {:type :alert :message message :on-accept redirect-to-dashboard})))

    (= :feature-not-supported code)
    (let [message (tr "errors.feature-not-supported" (:feature error))]
      (st/emit! (modal/show {:type :alert :message message :on-accept redirect-to-dashboard})))

    (= :file-version-not-supported code)
    (let [message (tr "errors.version-not-supported")]
      (st/emit! (modal/show {:type :alert :message message :on-accept redirect-to-dashboard})))

    (= :max-quote-reached code)
    (let [message (tr "errors.max-quota-reached" (:target error))]
      (st/emit! (modal/show {:type :alert :message message})))

    (or (= :paste-feature-not-enabled code)
        (= :missing-features-in-paste-content code)
        (= :paste-feature-not-supported code))
    (let [message (tr "errors.feature-not-supported" (:feature error))]
      (st/emit! (modal/show {:type :alert :message message})))

    (= :file-in-components-v1 code)
    (st/emit! (modal/show {:type :alert
                           :message (tr "errors.deprecated")
                           :link-message {:before (tr "errors.deprecated.contact.before")
                                          :text (tr "errors.deprecated.contact.text")
                                          :after (tr "errors.deprecated.contact.after")
                                          :on-click #(st/emit! (rt/nav :settings-feedback))}}))
    :else
    (when-let [cause (::instance error)]
      (ex/print-throwable cause :prefix "Restriction Error")
      (flash :cause cause :type :unhandled))))

;; This happens when the backed server fails to process the
;; request. This can be caused by an internal assertion or any other
;; uncontrolled error.

(defmethod ptk/handle-error :server-error
  [error]
  (when-let [instance (get error ::instance)]
    (ex/print-throwable instance :prefix "Server Error"))
  (st/async-emit! (rt/assign-exception error)))

(defn- from-extension?
  "True when the error stack trace originates from a browser extension."
  [cause]
  (let [stack (.-stack cause)]
    (and (string? stack)
         (or (str/includes? stack "chrome-extension://")
             (str/includes? stack "moz-extension://")
             ;; Safari/WebKit masks extension and Web Inspector URLs
             ;; with this internal scheme.
             (str/includes? stack "webkit-masked-url://")))))

(defn- from-posthog?
  "True when the error stack trace originates from PostHog analytics."
  [cause]
  (let [stack (.-stack cause)]
    (and (string? stack)
         (str/includes? stack "posthog"))))

;; Captures the script location of a stack frame: the part preceding
;; ":line:column", in both the V8 ("at fn (location:1:2)") and the
;; SpiderMonkey/JSC ("fn@location:1:2") formats.
(def ^:private frame-location-rx
  #"(?:at |[@(])([^\s()]+):\d+:\d+")

(defn- stack-frames
  "The frame lines of a stack trace, without the leading message line
  that V8 puts before them."
  [stack]
  (into []
        (comp (map str/trim)
              (filter (fn [line]
                        (or (str/starts-with? line "at ")
                            (str/includes? line "@")))))
        (str/lines stack)))

(defn- located-frame?
  "True when a stack frame names the script it belongs to. Code injected
  into the page carries no script to name and reports `<anonymous>`."
  [frame]
  (when-let [location (second (re-find frame-location-rx frame))]
    (not (str/starts-with? location "<"))))

(defn- from-injected-code?
  "True when the stack is blank, or has frames but none of them names a
  script. Either way the error was raised by third-party code injected
  into the page (an extension content script, a desktop wrapper, a
  bookmarklet) rather than by application code. Firefox, for instance,
  raises \"can't access dead object\" with a blank stack when an unloaded
  extension's code runs.

  Anything our own code calls keeps our frames further down the stack, so
  a stack without a single named script never belongs to us and there is
  nothing actionable on our side."
  [cause]
  (let [stack (.-stack cause)]
    (and (string? stack)
         (or (str/blank? stack)
             (let [frames (stack-frames stack)]
               (and (some? (seq frames))
                    (not (some located-frame? frames))))))))

;; Inkeep's widget throws the same readonly-property failure in Safari,
;; Chrome and Firefox, but each browser gives it a different message and
;; stack format. The URL may carry the exact version or the range the widget
;; was requested with (`@%5E0.5.40` in Firefox).
(def ^:private inkeep-readonly-messages
  #{"Attempted to assign to readonly property."
    "Cannot assign to read only property 'constructor' of object '[object Object]'"
    "\"constructor\" is read-only"})

(def ^:private inkeep-insert-before-frame-rx
  #"^(?:insertBefore@https://unpkg\.com/@inkeep/cxkit-js@[^/]+/dist/embed\.js:\d+:\d+|at Object\.insertBefore \(https://unpkg\.com/@inkeep/cxkit-js@[^/]+/dist/embed\.js:\d+:\d+\))$")

(defn- inkeep-readonly-error?
  [cause]
  (let [stack (.-stack ^js cause)]
    (and (= (.-name ^js cause) "TypeError")
         (contains? inkeep-readonly-messages (ex-message cause))
         (string? stack)
         (boolean (some->> (first (stack-frames stack))
                           (re-find inkeep-insert-before-frame-rx))))))

(defn is-ignorable-exception?
  "True when the error is known to be harmless (browser extensions, injected
   third-party code, analytics, React/extension DOM conflicts, etc.) and
   should NOT be surfaced to the user."
  [cause]
  (let [message (ex-message cause)]
    (or (ex/handled? cause)
        (from-extension? cause)
        (from-posthog? cause)
        (from-injected-code? cause)
        (inkeep-readonly-error? cause)
        (= message "Possible side-effect in debug-evaluate")
        (= message "Unexpected end of input")
        (str/starts-with? message "invalid props on component")
        (str/starts-with? message "Unexpected token ")
        ;; Native AbortError DOMException: raised when an in-flight
        ;; HTTP fetch is cancelled via AbortController (e.g. by an
        ;; RxJS unsubscription / take-until chain).  These are
        ;; handled gracefully inside app.util.http/fetch and must NOT
        ;; be surfaced as application errors.
        (= (.-name ^js cause) "AbortError")
        ;; Zone.js (injected by browser extensions such as Angular
        ;; DevTools) wraps event listeners and assigns a custom
        ;; .toString to its wrapper functions using
        ;; Object.defineProperty.  When the wrapper was previously
        ;; defined with {writable: false}, a subsequent plain assignment
        ;; in strict mode (our libs.js uses "use strict") throws this
        ;; TypeError.  This is a known Zone.js / browser-extension
        ;; incompatibility and is NOT a Penpot bug.
        (str/starts-with? message "Cannot assign to read only property 'toString'")
        ;; Safari TypeError: "Attempting to change value of a readonly
        ;; property".  Raised when browser extensions or Web Inspector
        ;; devtools (e.g., jsonPrune) try to mutate ClojureScript's
        ;; immutable data structures via Object.defineProperty.
        ;; ClojureScript defines getter-only properties on its maps
        ;; and records, making them readonly.  This is NOT a Penpot bug.
        (and (= (.-name ^js cause) "TypeError")
             (= message "Attempting to change value of a readonly property"))
        ;; NotFoundError DOMException: "Failed to execute
        ;; 'removeChild' on 'Node'" — Thrown by React's commit
        ;; phase when the DOM tree has been modified externally
        ;; (typically by browser extensions like Grammarly,
        ;; LastPass, translation tools, or ad blockers that
        ;; inject/remove nodes).  The entire stack trace is inside
        ;; React internals (libs.js) with no application code,
        ;; so there is nothing actionable on our side.  React's
        ;; error boundary already handles recovery.
        (and (= (.-name ^js cause) "NotFoundError")
             (str/includes? message "removeChild")))))

(defn network-failure->error
  "Wrap a raw network TypeError as a connectivity error, so it is reported
  as an environment failure instead of an application crash."
  [cause]
  (ex-info (ex-message cause)
           {:type (if (false? (.-onLine ^js g/navigator)) :offline :network)
            :hint "unable to perform fetch operation"}
           cause))

(defn- from-plugin?
  "Check if the error is marked as originating from plugin code. The
  plugin runtime tracks plugin errors in a WeakMap, which works even
  in SES hardened environments where error objects may be frozen."
  [cause]
  (try
    (is-plugin-error? cause)
    (catch :default _
      false)))

(defn install-uncaught-error-handler
  "Install global error listeners and return a function that removes them."
  []
  (letfn [(on-unhandled-error [event]
            (.preventDefault ^js event)
            (when-let [cause (unchecked-get event "error")]
              (cond
                ;; Plugin errors: log to console and ignore
                (from-plugin? cause)
                (ex/print-throwable cause :prefix "Plugin Error")

                ;; Other ignorable exceptions: ignore silently
                (is-ignorable-exception? cause)
                nil

                (stale-asset-error? cause)
                (cf/throttled-reload :reason (ex-message cause))

                ;; Raw fetch failures: connectivity, not a crash
                (http/network-failure? cause)
                (on-error (network-failure->error cause))

                ;; All other errors: show exception page
                :else

                (let [data (ex-data cause)
                      type (get data :type)]
                  (set! last-exception cause)
                  (if (= :wasm-error type)
                    (on-error cause)
                    (do
                      (ex/print-throwable cause :prefix "Uncaught Exception")
                      (ts/asap #(flash :cause cause :type :unhandled))))))))

          (on-unhandled-rejection [event]
            (.preventDefault ^js event)
            (when-let [cause (unchecked-get event "reason")]
              (cond
                ;; Plugin errors: log to console and ignore
                (from-plugin? cause)
                (ex/print-throwable cause :prefix "Plugin Error")

                ;; Other ignorable exceptions: ignore silently
                (is-ignorable-exception? cause)
                nil

                (stale-asset-error? cause)
                (cf/throttled-reload :reason (ex-message cause))

                ;; Raw fetch failures: connectivity, not a crash
                (http/network-failure? cause)
                (on-error (network-failure->error cause))

                ;; All other errors: show exception page
                :else
                (let [data (ex-data cause)
                      type (get data :type)]
                  (set! last-exception cause)
                  (if (= :wasm-error type)
                    (on-error cause)
                    (do
                      (ex/print-throwable cause :prefix "Uncaught Rejection")
                      (ts/asap #(flash :cause cause :type :unhandled))))))))]

    (.addEventListener g/window "error" on-unhandled-error)
    (.addEventListener g/window "unhandledrejection" on-unhandled-rejection)
    (fn []
      (.removeEventListener g/window "error" on-unhandled-error)
      (.removeEventListener g/window "unhandledrejection" on-unhandled-rejection))))

(defonce uncaught-error-handler
  (install-uncaught-error-handler))
