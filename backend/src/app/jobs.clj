;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.jobs
  "Public API for the unified jobs substrate.

  Every job is defined as a job-def map returned by the `ig/init-key` of its
  module: {::name, ::schema, ::handler, ::decoder, ::validator} — decoder and
  validator are precompiled at init time. A def whose result needs its types
  back declares the optional ::result-schema: the substrate compiles the
  decoder from that schema and checks a result against it before storing it,
  while a def without one answers with the JSON the row holds. A job-def may
  also carry the optional metadata {::family, ::resource-role}, which the
  consumers of the job (quotes, storage helpers) read from the registry: the
  substrate never reads them. The registry of job-defs is plain integrant
   wiring (::jobs/defs); submission, execution and management consume it by
  reference.

  Two execution modes are provided:
  - `submit` (durable): validates + JSON-encodes params and inserts a row
     into the `job` table. A runner or management client claims the next
     eligible row only when it has capacity to run it.
  - `request` (ephemeral): synchronous request/response over the redis
    queues with a reply-key and a dedicated, unbounded connection pool;
    external workers answer with `reply`.

  Params payloads are stored as plain JSON (not transit) in the `params` jsonb
  column and decoded back to typed Clojure values using the job-def decoder.
  Results are plain JSON in the `result` jsonb column: they are decoded with the
  decoder the substrate compiled from the schema the def declares, and a result
  that does not conform to that schema is refused before it is stored. Without a
  schema a uuid comes back as the text it is on disk and a uuid used as a map
  key as a keyword, so a def that keys a result map by uuid must declare it.

  A long-running internal job calls `heartbeat` at progress points. Its
  controller takes the local signals and renews the lease in PostgreSQL.
  External workers renew through the management RPC. Reconciliation aborts
  an expired attempt or queues the same job again if the producer permits
  replay. A heartbeat for a stopped attempt raises `:interrupt`. Optional
  progress samples are recorded in `job_event` under a live attempt; a local
  signal alone does not acknowledge durable progress.

  Events of a job with a `profile_id` publish a `:job-event` message on the
  topic of that profile after the transaction commits, so a client can
  follow the job without polling the database.

   `submit` stores the profile, optional resource reference and `result_ttl_ms`
   separately from business params. A terminal transition writes the result or
   error and sets `expires_at` from that retention period when present."
  (:require
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.generic-pool :as gpool]
   [app.common.json :as json]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.profile-purge :as profile-purge]
   [app.jobs.metrics :as metrics]
   [app.metrics :as mtx]
   [app.msgbus :as mbus]
   [app.redis :as rds]
   [app.worker :as wrk]
   [cuerdas.core :as str]
   [integrant.core :as ig])
  (:import
   java.lang.AutoCloseable))

(set! *warn-on-reflection* true)

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; HANDLER CONTEXT
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private schema:context
  "What a handler is allowed to know about the job it is running. The
  schema is closed on purpose: a handler must not be able to reach the
  whole row, and adding a key here is a decision, not an accident.

  `queue` is deliberately absent: it is a routing detail of the
   runner, not a property of the job. `name` already says which job
  this is, and a handler has no use for the queue it happened to be
  scheduled on.

   Retry and attempt fields are absent too. The runner compares `retry-num`
   with `max-retries`; the attempt number advances at every claim, including
   recovery that does not spend that retry budget.

  `profile-id` is the owner of a user-facing job and nil for an internal
  one. It travels here so a handler can revalidate permissions and check
  who owns the resource it is working on without a second query."
  [:map {:closed true
         :title "job-context"}
   [:id ::sm/uuid]
   [:name ::sm/text]
   [:label [:maybe ::sm/text]]
   ;; technical reference kept for garbage collection
   [:resource-id [:maybe ::sm/uuid]]
   ;; owner of a user-facing job; nil for an internal job
   [:profile-id [:maybe ::sm/uuid]]])

(def check-context
  "Validate a handler context; raises with the malli explanation when it
  does not match the closed schema."
  (sm/check-fn schema:context))

(defn make-context
  "Build the handler context from a job row: exactly the five keys a
  handler may see, and nothing else. The result is a plain map, not the
  database row, and it is not modified afterwards.

  The empty label is the `submit` default for \"no label\", so it becomes
  nil here: a handler sees either a label or nothing."
  [job]
  (check-context {:id          (:id job)
                  :name        (:name job)
                  :label       (if (str/blank? (:label job)) nil (:label job))
                  :resource-id (:resource-id job)
                  :profile-id  (:profile-id job)}))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; JOB DEFINITIONS (registry)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def schema:job-name
  "Canonical job name: a keyword, and only a keyword. Callers pass
  `:sendmail`, never \"sendmail\": `submit` and `invoke` reject anything
  else. The database still stores a string (`d/name` at the submit
  boundary), so `get-job-def` coerces back at that boundary."
  :keyword)

(def ^:private schema:job-def
  [:map {:title "job-def"}
   [::name schema:job-name]
   ;; Optional metadata of the job family, read from the registry by the
   ;; consumers that need it (quotes, storage helpers, a future job
   ;; listing). `app.jobs` itself never reads them: they are not part of
   ;; the execution contract.
   [::family {:optional true} ::sm/keyword]
   [::resource-role {:optional true} ::sm/keyword]
   [::schema any?]
   ;; every handler is [context params]. A job-def already closes over its
   ;; own dependencies, so nothing else is handed to it: a handler cannot
   ;; reach the runner cfg, the pool or any other component.
   ;;
   ;; A wrapper forwards the context to its implementation only when that
   ;; implementation takes it. Most jobs have no use for it, so most
   ;; wrappers are (fn [_context params] (execute-X cfg params)) and their
   ;; implementation stays [cfg params].
   [::handler ::sm/fn]
   [::decoder ::sm/fn]
   [::validator ::sm/fn]
   ;; Runs in the winning complete/fail/cancel transaction with the cfg and
   ;; a terminal job map. Params and result are decoded, status is terminal,
   ;; and result or error is present only for its corresponding outcome.
   ;; A throw rolls the transition back; system aborts do not invoke it.
   [::on-terminal {:optional true} ::sm/fn]
   ;; A result crosses a plain JSON column on its way out of the job, so a
   ;; uuid comes back as the text it is on disk and a uuid used as a map
   ;; key comes back as a keyword. A def that declares the schema of its
   ;; result gets its types back when the row is read (the substrate
   ;; compiles the decoder from the schema), and its result is checked
   ;; against that schema before it is stored.
   [::result-schema {:optional true} any?]])

(def ^:private schema:job-defs
  [:map-of :keyword schema:job-def])

;; The worker components name this registry as a bare `::defs` entry in
;; their integrant params schemas, and a bare entry is a registry lookup:
;; without this the backend crashes at boot with
;; `:malli.core/invalid-schema` instead of asserting the config.
(sm/register! ::defs schema:job-defs)

;; Module-level registry of the job-defs, populated by the ::jobs/defs
;; ig component on init. It exists for the submit call-sites that run
;; inside components that cannot reference `::jobs/defs` by ig/ref
;; (the job-def components themselves are part of the registry; an ig
;; ref would create a wiring cycle). Call-sites that can provide the
;; registry via cfg take precedence over this global one.
(def ^:private defs-registry (atom {}))

(defn get-defs
  "The registry for submit/lookup: the one provided on the cfg has
  precedence over the module-level one (used by tests)."
  [cfg]
  (or (get cfg ::defs) @defs-registry))

(def ^:private definitions-validator (sm/validator schema:job-defs))

(defmethod ig/assert-key ::defs
  [_ defs]
  (assert (definitions-validator defs) "expected valid job-defs map")
  (doseq [[name job-def] defs]
    (when-not (= (d/name name) (d/name (::name job-def)))
      (ex/raise :type :assertion
                :code :job-def-name-mismatch
                :hint "job-def name mismatch"
                :job (d/name name)
                :expected (d/name (::name job-def))))))

(defn- compile-result-schema
  "Compile the decoder of a job-def from the result schema it declares, so the
  pair cannot drift from the schema and a def without one keeps working
  untouched. The write path checks the result against the schema itself."
  [job-def]
  (if-let [schema (::result-schema job-def)]
    (assoc job-def ::result-decoder (sm/decoder schema sm/json-transformer))
    job-def))

(defmethod ig/init-key ::defs
  [_ defs]
  (let [defs (reduce-kv (fn [acc name job-def]
                          (assoc acc name (compile-result-schema job-def)))
                        {}
                        defs)]
    (reset! defs-registry defs)
    (l/inf :hint "job definitions initialized" :jobs (count defs))
    defs))

(defmethod ig/halt-key! ::defs
  [_ defs]
  (reset! defs-registry {})
  (l/inf :hint "job definitions halted" :jobs (count defs)))

(defn get-job-def
  "Resolve the job-def for the provided job name; raises if missing.

  Accepts a string as well as a keyword, but only because the runner
  resolves from the database row (whose `name` column is text): every
  other caller passes the canonical keyword."
  [defs name]
  (or (get defs (keyword name))
      (ex/raise :type :not-found
                :hint "no job definition found"
                :code :no-job-definition
                :name (d/name name))))

(defn decode-params
  "Decode the raw JSON params (pgobject or decoded map) into typed params
  using the precompiled decoder of the job-def."
  [job-def params]
  (-> (cond-> params
        (db/pgobject? params)
        db/decode-json-pgobject)
      ((::decoder job-def))))

(defn decode-result
  "Decode the raw JSON result (pgobject or decoded map) with the decoder the
  substrate compiled from the result schema of the job-def. A def without one
  answers with the JSON the row holds: every key keywordized and every uuid as
  the text it is on disk."
  [job-def result]
  (when (some? result)
    (let [value (cond-> result
                  (db/pgobject? result)
                  db/decode-json-pgobject)]
      (if-let [decoder (::result-decoder job-def)]
        (decoder value)
        value))))

(defn- check-result
  "Validate the result of a job against the schema its job-def declares, with
  the malli explanation on failure. A job-def without a result schema has
  nothing to check, and so has a job whose definition is gone."
  [job-def result]
  (when-let [schema (::result-schema job-def)]
    (sm/check schema result
              :hint "invalid result of a job"
              :type :validation
              :code :invalid-result))
  result)

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SUBMIT API
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; Two columns mark the jobs whose key (tenant, name, queue, label) is
;; resolved by the database instead of by the caller: `exclusive` admits a
;; single live row (`job__live_exclusive__uniq`) and `dedupe` admits a
;; single not-started one (`job__new_dedupe__uniq`). Both are resolved by
;; the insert: PostgreSQL admits a single `ON CONFLICT` clause per
;; statement, so a submit is one of these four and never two at once.
;;
;; The conflict target repeats the index predicate on purpose: that is
;; how PostgreSQL infers a partial unique index.
(def ^:private physical-queues
  {"default"  "application"
   "webhooks" "webhook-delivery"
   "binfile"  "binfile-processing"
   "cron"     "maintenance"
   "exporter" "render-exports"})

(def ^:private logical-queues
  (d/invert-map physical-queues))

(defn- physical-queue
  [queue]
  (let [queue (d/name queue)]
    (get physical-queues queue queue)))

(defn- logical-queue
  [queue]
  ;; Historical jobs keep the queue they ran on.
  (if (and (some? queue) (str/starts-with? queue "postgres/"))
    (subs queue (count "postgres/"))
    (get logical-queues queue queue)))

(def ^:private sql:insert-new-job
  "insert into job (id, name, tenant, params, queue, label, priority,
                    max_retries, profile_id, resource_id, result_ttl_ms,
                    created_at, modified_at, scheduled_at, exclusive, dedupe,
                    start_before, replay_safe, delivery_mode)
   values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'postgres')")

;; A single live row per key: `::jobs/skip-if-active` affects no row and
;; the submit reports the job as skipped.
(def ^:private sql:conflict-exclusive
  "on conflict (tenant, name, queue, label)
       where exclusive
         and status in ('new', 'scheduled', 'running', 'retry')
   do nothing
   returning id")

;; A single not-started row per key: `::jobs/dedupe` leaves it alone and
;; `::jobs/debounce` refreshes it in place. The refreshed row keeps its
;; id, its events and its `created_at`; only the schedule and the params
;; travel from the new submission.
(def ^:private sql:conflict-dedupe
  "on conflict (tenant, name, queue, label)
       where dedupe and status = 'new'
   do nothing
   returning id")

(def ^:private sql:conflict-debounce
  "on conflict (tenant, name, queue, label)
       where dedupe and status = 'new'
    do update set params        = excluded.params,
                  scheduled_at  = excluded.scheduled_at,
                  modified_at   = excluded.modified_at,
                  start_before  = excluded.start_before,
                  replay_safe   = excluded.replay_safe,
                  result_ttl_ms = excluded.result_ttl_ms
    where job.delivery_mode = 'postgres'
   returning id")

;; A plain submit has no conflict target but still answers with the id of
;; the row it wrote: every insert returns it, whichever clause it carries.
(def ^:private sql:returning-id
  "returning id")

(def ^:private schema:options
  [:map {:title "submit-options"}
   [::name schema:job-name]
   [::label {:optional true} ::sm/text]
   [::delay {:optional true}
    [:or ::sm/int ::ct/duration]]
   [::queue {:optional true} [:or ::sm/text :keyword]]
   [::priority {:optional true} ::sm/int]
   [::max-retries {:optional true} ::sm/int]
   ;; Skip the insert when a not-started job already covers the same
   ;; (tenant, name, queue, label), whatever its `scheduled_at`. Requires
   ;; an explicit label, like the other two.
   [::dedupe {:optional true} ::sm/boolean]
   ;; Same key as `dedupe`, but instead of skipping, move the pending job
   ;; to `now + delay` and store the new params. That is the sliding
   ;; window of a batch: the receiver gets the last payload, not the
   ;; first. Mutually exclusive with `dedupe`.
   [::debounce {:optional true} ::sm/boolean]
   ;; Skip the insert when a live job already covers the same
   ;; (tenant, name, queue, label). Requires an explicit label: the
   ;; default empty one would block every flagged submission at once.
   [::skip-if-active {:optional true} ::sm/boolean]
   ;; Owner of a user-facing job. Its events are published on the msgbus
   ;; topic of this profile; internal jobs omit it.
   [::profile-id {:optional true} ::sm/uuid]
   ;; Technical reference (storage object) kept for garbage collection. It
   ;; is a column, never part of `params`, and it is never inferred from it.
   [::resource-id {:optional true} ::sm/uuid]
   [::start-before {:optional true} ::ct/inst]
   [::replay-safe {:optional true} ::sm/boolean]
   [::result-ttl {:optional true} ::ct/duration]])

(def check-options
  (sm/check-fn schema:options))

(defn validate-params
  "Validate the params with the precompiled validator of the job-def; on
  failure raises with the malli explanation. Shared by `submit` (raw
  params) and the runner (decoded params). `invoke` deliberately stays
  lenient: it is the in-process escape hatch used by tests (legacy task
  params via `run-task!`) and the REPL."
  [job-def params]
  (when-not ^boolean ((::validator job-def) params)
    (sm/check (::schema job-def) params))
  params)

(defn- check-option-label
  "Raise unless the option that keys the submit of a job has an explicit
  label: the label is the key of the dedupe and of the exclusion, and the
  default empty one would block every flagged submission at once."
  [option label job-name]
  (when (or (not (string? label)) (str/blank? label))
    (ex/raise :type :validation
              :code (keyword (str option "-requires-label"))
              :hint (str option " requires an explicit non-blank label")
              :name job-name)))

(defn- check-keyed-options
  "Validate the options that need an explicit label and the ones that
  contradict each other. Runs before the schema check so the failure names
  the option, not the shape: the schema would reject a blank label with a
  generic \"check error\" either way."
  [{::keys [name label dedupe debounce skip-if-active]}]
  (when (and dedupe debounce)
    (ex/raise :type :validation
              :code :dedupe-and-debounce-are-exclusive
              :hint "dedupe and debounce cannot be used together"
              :name (d/name name)))
  (when (and skip-if-active (or dedupe debounce))
    (ex/raise :type :validation
              :code :skip-if-active-cannot-be-combined
              :hint "skip-if-active cannot be combined with dedupe or debounce"
              :name (d/name name)))
  (when dedupe
    (check-option-label "dedupe" label (d/name name)))
  (when debounce
    (check-option-label "debounce" label (d/name name)))
  (when skip-if-active
    (check-option-label "skip-if-active" label (d/name name))))

(defn submit
  "Submit a durable job: validates the params with the job-def validator,
  encodes them as plain JSON and inserts a row into the `job` table.
  Fire-and-forget: returns the job id immediately.

  The optional ownership and execution policies are separate from `params`.
  `::result-ttl` starts at the terminal transition, not at submit.
  `::start-before` limits claims, including retries. `::replay-safe` opts this
  particular job into recovery after loss of its attempt.

  With `::skip-if-active`, the row is inserted as exclusive: the
  database admits a single live row (a `new`, `scheduled`, `running` or
  `retry` one) per tenant, name, queue and label, and the insert is
  skipped (and `nil` returned) when there is already one. The decision
  is the unique index `job__live_exclusive__uniq`, so it holds across
  backends and does not depend on a check racing an insert. A skip
  inserts nothing and records the submit with `outcome=\"skipped\"`
  instead of `created`, so dashboards can tell withheld work apart from
  new work. The option needs an explicit non-blank `::label`, otherwise
  it raises: the label is the key of the exclusion.

  The exclusion is between the jobs that asked for it: a live job that
  was not submitted as exclusive (a webhook delivery, a notification)
  does not block an exclusive submit, and two such jobs can share a
  label. That is why the flag is a column and not a rule about the
  label: the label stays a label.

  With `::dedupe`, the row is inserted as deduplicated: the database
  admits a single not-started (`new`) row per tenant, name, queue and
  label, whatever its `scheduled_at`, and the insert is skipped (and
  `nil` returned) when there is already one. The pending job is not
  touched: it runs when it is due, with its own params. The decision is
  the unique index `job__new_dedupe__uniq`, so it holds across backends.
  `::debounce` uses the same key and the same index but, instead of
  skipping, refreshes the pending row: it moves `scheduled_at` to
  `now + delay`, stores the new params and returns the id the row already
  had. That is the sliding window of a batch job, where the last event is
  the one worth delivering. A refresh is not a new job, so the submit
  records it with `outcome=\"refreshed\"`, apart from the ones that created
  a row. Both options need an explicit non-blank `::label` and are
  mutually exclusive.

  Only the jobs submitted with `::dedupe` or `::debounce` are part of
  that key, so a plain job never blocks a deduplicated one, and two plain
  jobs can share a label.

  An insert carries a single `ON CONFLICT` clause, so `::skip-if-active`
  cannot be combined with `::dedupe` or `::debounce`: they are different
  keys, an exclusive job already admits a single live row, and the
  combination raises.

  The submit runs joined to the caller's transaction when the cfg
  provides `::db/conn`, wrapped in its own otherwise, so a rollback takes
  the row and the metric with it. There is no read before the write: the
  unique index of the option decides."
  [cfg {:keys [::params ::name ::delay ::queue ::priority ::max-retries
               ::dedupe ::debounce ::skip-if-active ::label
               ::profile-id ::resource-id ::result-ttl ::start-before ::replay-safe]
        :or   {delay 0 queue :default priority 100 max-retries 3 label "" replay-safe false}
        :as   options}]

  (assert (mtx/instance cfg) "missing ::mtx/metrics on the jobs cfg")
  (check-keyed-options options)
  (check-options options)
  (let [job-def      (get-job-def (get-defs cfg) name)
        params       (validate-params job-def params)
        delay        (ct/duration delay)
        now          (ct/now)
        scheduled-at (-> (ct/plus now delay)
                         (ct/truncate :millisecond))
        ;; The :rollback? testing escape hatch must never persist on a
        ;; durable row (the runner would roll everything back yet mark
        ;; the job completed); it stays available in-process via
        ;; invoke/run-task!. Validation above is untouched.
        ;; Duration values are normalized to millis: a Duration object
        ;; does not survive JSON encoding (schemas still accept it for
        ;; in-process callers).
        payload      (db/json (-> (dissoc params :rollback?)
                                  (update-vals #(if (ct/duration? %)
                                                  (inst-ms %)
                                                  %))))
        id           (uuid/next)
        tenant       (cf/get :tenant)
        job-name     (d/name name)
        queue        (d/name queue)
        ;; A single ON CONFLICT clause per insert: the option picks it,
        ;; and the unique index of that option decides. The insert is the
        ;; only statement, so there is nothing to delete and nothing to
        ;; roll back on its own.
        conflict     (cond
                       skip-if-active sql:conflict-exclusive
                       debounce       sql:conflict-debounce
                       dedupe         sql:conflict-dedupe
                       :else          nil)
        sql          (str/join " " [sql:insert-new-job
                                    (or conflict sql:returning-id)])]
    ;; The insert runs inside db/tx-run!: joined to the caller's
    ;; transaction when the cfg provides a connection, wrapped in its own
    ;; otherwise. The statement is what decides: a conflicting one affects
    ;; no row (the skip) or refreshes the pending row (the debounce) and
    ;; answers with its id, so the row it names is always a real one.
    (when (and result-ttl (neg? (inst-ms result-ttl)))
      (ex/raise :type :validation :code :invalid-job-result-ttl
                :hint "job result retention must not be negative"))
    (db/tx-run! cfg
                (fn [{:keys [::db/conn]}]
                  (profile-purge/check-job-admission conn profile-id)
                  (if-let [result
                           (db/exec-one! conn [sql id job-name tenant payload
                                               (physical-queue queue) label priority max-retries
                                               profile-id resource-id (some-> result-ttl inst-ms)
                                               now now scheduled-at
                                               (boolean skip-if-active)
                                               (boolean (or dedupe debounce))
                                               start-before replay-safe])]
                    (let [created? (= id (:id result))]
                      (db/after-commit
                       #(if created?
                          (metrics/record-created cfg job-name)
                          (metrics/record-refreshed cfg job-name)))
                      (l/trc :hint "submit"
                             :outcome (if created? "created" "refreshed")
                             :name job-name
                             :job-id (str (:id result))
                             :tenant tenant
                             :queue queue
                             :label label
                             :dedupe (boolean dedupe)
                             :debounce (boolean debounce)
                             :exclusive (boolean skip-if-active)
                             :delay (ct/format-duration delay))
                      (:id result))
                    (do
                      (db/after-commit
                       #(metrics/record-skipped cfg job-name))
                      (l/trc :hint "submit"
                             :outcome "skipped"
                             :name job-name
                             :tenant tenant
                             :queue queue
                             :label label
                             :dedupe (boolean dedupe)
                             :debounce (boolean debounce)
                             :exclusive (boolean skip-if-active)
                             :delay (ct/format-duration delay))
                      nil))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; JOB API
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- decode-json-col
  [row key]
  (cond-> row
    (db/pgobject? (get row key))
    (assoc key (db/decode-json-pgobject (get row key)))))

(defn- decode-row
  [row]
  (-> row
      (decode-json-col :params)
      (decode-json-col :result)
      (decode-json-col :error)))

(defn- run-on-terminal
  "Run the job definition's terminal hook in the transition transaction."
  [cfg job terminal]
  (when-let [job-def (get (get-defs cfg) (keyword (:name job)))]
    (when-let [hook (::on-terminal job-def)]
      (let [job (-> job
                    (dissoc :result :error)
                    (assoc :params (decode-params job-def (:params job)))
                    (merge terminal))
            job (if (contains? terminal :result)
                  (update job :result #(decode-result job-def %))
                  job)]
        (hook cfg job)))))

(defn- decode-result-of
  "Decode the result of a row with the decoder of the job-def that owns it.
  A kind the registry no longer knows (a retired job-def) answers with the
  row untouched instead of raising."
  [cfg row]
  (if-let [job-def (get (get-defs cfg) (keyword (:name row)))]
    (update row :result #(decode-result job-def %))
    row))

(defn get-job
  "Retrieve the job row, with params and result decoded to plain maps (the
  result only when its job-def declares a result decoder)."
  [cfg job-id]
  (when-let [row (db/get* cfg :job {:id job-id})]
    (let [row (cond-> (dissoc row :attempt-token)
                (= "postgres" (:delivery-mode row))
                (update :queue logical-queue))]
      (decode-result-of cfg (decode-row row)))))

(defn get-user-status
  "Map the internal job status to the user-facing status."
  [status]
  (let [status (d/name status)]
    (case status
      ("new" "scheduled" "retry") "pending"
      "running"                   "running"
      "completed"                 "completed"
      ("failed" "cancelled" "aborted") "failed")))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; JOB EVENTS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; `job_event` is an append-only log: it is the only durable place for
;; progress, and the place where the lifecycle of a job is recorded. There
;; is no Redis key and no mutable column to keep in sync.

;; mirrors the `job_event.kind` CHECK constraint of migration 0154
(def ^:private known-event-kinds
  #{"start" "progress" "retry" "end"})

(def ^:private known-outcomes
  #{"completed" "failed" "cancelled" "aborted"})

(def ^:private known-retry-reasons
  #{"backoff" "noop" "lease-recovery" "waiting-children"})

(def ^:private max-progress-key-length
  "Longest accepted `:stage` or counter key. They name a vocabulary, they
  are not a place for data, so the cap only keeps a runaway key out of the
  log."
  64)

(def schema:progress-counter
  "Counter of one scope of a job: `current` is how many units are done and
  `total` how many there are, when the worker knows it."
  [:map {:closed true
         :title "job-progress-counter"}
   [:current ::sm/int]
   [:total {:optional true} ::sm/int]])

(def schema:progress
  "Progress milestone of a job: the activity in course and the counters of
  the scopes around it, each one under its own key.

  `:stage` is a stable keyword the client resolves (a translation, an
  icon...), never a display string, and `:counters` is open on purpose: a
  worker reports the scopes it knows and names the counter of the activity
  after its own stage, so a client can render `counters[stage]` without a
  table of equivalences. Neither is a place for names, params or exception
  text: the payload is keywords and integers only."
  [:map {:closed true
         :title "job-progress"}
   [:stage    ::sm/keyword]
   [:counters {:optional true} [:map-of ::sm/keyword schema:progress-counter]]])

(def check-progress
  "Validate the shape of a progress milestone."
  (sm/check-fn schema:progress))

(defn- check-counter
  "Check the range rules of one counter: a non-negative `current` and a
  positive `total` never lower than its `current`."
  [key counter]
  (when (neg? (:current counter))
    (ex/raise :type :validation
              :code :invalid-progress
              :hint "progress counter current must not be negative"
              :counter key
              :progress counter))
  (when-let [total (:total counter)]
    (when (or (not (pos? total))
              (> (:current counter) total))
      (ex/raise :type :validation
                :code :invalid-progress
                :hint "progress counter total must be positive and not lower than current"
                :counter key
                :progress counter))))

(defn validate-progress
  "Check what the schema cannot express: non-negative counters, a positive
  total never lower than its `current`, and stage and counter keys short
  enough to be a name and not a payload."
  [progress]
  (let [progress (check-progress progress)]
    (doseq [key (cons (:stage progress) (keys (:counters progress)))]
      (when (> (count (name key)) max-progress-key-length)
        (ex/raise :type :validation
                  :code :invalid-progress
                  :hint (str "progress key must not be longer than "
                             max-progress-key-length " characters")
                  :key key
                  :progress progress)))
    (doseq [[key counter] (:counters progress)]
      (check-counter key counter))
    progress))

(defn decode-progress
  "Read back a stored progress payload as a Clojure map: `:stage` and the
  counter keys come back as the strings the database holds, so they are
  keywordized here, and a payload that is already a map is returned as is."
  [progress]
  (when (some? progress)
    (-> (cond-> progress
          (db/pgobject? progress)
          (db/decode-json-pgobject))
        (d/update-when :stage keyword)
        (d/update-when :counters
                       (fn [counters]
                         (into {} (map (fn [[k v]] [(keyword k) v])) counters))))))

(def ^:private event-payload-keys
  {"start"    #{:attempt}
   "progress" #{:stage :counters}
   "retry"    #{:attempt :reason}
   "end"      #{:outcome}})

(defn- validate-event-payload
  "Reject anything the durable log must never store: unknown kinds, unknown
  outcomes or retry reasons, extra keys, params or exception text."
  [kind payload]
  (let [reject (fn [hint details]
                 (ex/raise :type :validation
                           :code :invalid-job-event
                           :hint hint
                           :kind kind
                           :details details))
        reject-attempt #(reject "job event attempt must be a non negative integer"
                                payload)
        allowed (get event-payload-keys kind)]
    (when-not (contains? known-event-kinds kind)
      (reject "unknown job event kind" kind))
    (when (seq (remove allowed (keys payload)))
      (reject "job event payload has unexpected keys" (keys payload)))
    (case kind
      "start" (do (when-not (nat-int? (:attempt payload)) (reject-attempt))
                  payload)
      "retry" (do (when-not (nat-int? (:attempt payload)) (reject-attempt))
                  (when-not (contains? known-retry-reasons (:reason payload))
                    (reject "unknown job event retry reason" (:reason payload)))
                  payload)
      "end"   (do (when-not (contains? known-outcomes (:outcome payload))
                    (reject "unknown job event outcome" (:outcome payload)))
                  payload)
      "progress" (validate-progress payload))))

(def ^:private sql:insert-job-event
  "INSERT INTO job_event (job_id, kind, payload)
   VALUES (?, ?, ?)
   RETURNING id, created_at")

(def ^:private sql:job-event-owner
  "SELECT profile_id FROM job WHERE id = ?")

(defn- notify-event
  "Publish a `:job-event` message on the topic of the job profile. Runs
  after the commit that inserted the event: a listener that is not
  connected never rolls back durable history. Takes the cfg and resolves
  the msgbus from it, like `record-terminal` does with the metrics."
  [{:keys [::mbus/msgbus]}
   {:keys [profile-id job-id event-id kind payload created-at]}]
  (mbus/pub! msgbus
             :topic profile-id
             :message {:type       :job-event
                       :profile-id profile-id
                       :job-id     job-id
                       :event-id   event-id
                       :kind       kind
                       :payload    payload
                       :created-at created-at}))

(defn- insert-event
  "Insert a `job_event` row, then count it and notify after the commit.

  Must be called inside a transaction that owns the job row. When the job
  has a `profile_id` the cfg must carry a msgbus: the check happens
  before the insert, so a profile job never loses its notification
  silently. Jobs without profile store the event and publish nothing.

  The counter also runs after the commit, so a rolled back transaction
  never inflates it."
  [{:keys [::mbus/msgbus] :as cfg} job-id kind payload]
  (assert (db/connection-map? cfg)
          "expected cfg with valid connection: insert-event must run inside a transaction")
  (assert (some? db/*after-commit-context*)
          "expected transaction context: insert-event must run inside a transaction")
  (let [payload     (validate-event-payload kind payload)
        connectable (db/get-connectable cfg)
        profile-id (:profile-id (db/exec-one! connectable [sql:job-event-owner job-id]))]
    (when (and profile-id
               (not (mbus/msgbus? msgbus)))
      (ex/raise :type :assertion
                :code :missing-msgbus
                :hint "job events of a profile job require ::mbus/msgbus on the cfg"
                :job-id job-id
                :profile-id profile-id))
    (let [{:keys [id created-at]}
          (db/exec-one! connectable [sql:insert-job-event job-id kind (db/json payload)])]
      (db/after-commit #(metrics/record-event cfg))
      (when profile-id
        (db/after-commit
         #(notify-event cfg {:profile-id profile-id
                             :job-id     job-id
                             :event-id   id
                             :kind       kind
                             :payload    payload
                             :created-at created-at})))
      {:event-id id :created-at created-at :kind kind :payload payload})))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; HEARTBEAT / PROGRESS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:dynamic *job-id*
  "Job id of the job being executed on the current thread. The runner
  binds it around handler invocations; handlers call `heartbeat` without
  knowing the id. An in-process `invoke` has no durable job context."
  nil)

(def ^:dynamic *attempt-token*
  "Execution token bound by the runner while invoking the claimed handler."
  nil)

(def ^:dynamic *heartbeat-thread*
  "Thread that owns the bound emitter. Conveying bindings across threads
  does not convey permission to signal progress."
  nil)

(def ^:dynamic *heartbeat-sink*
  "Private local signal function bound in a supervised handler. Takes
  validated progress or nil; heartbeat does not report a durable write."
  nil)

(def ^:private active-statuses
  #{"new" "scheduled" "running" "retry"})

(defn- get-attempt-token
  [cfg job-id]
  (or (::attempt-token cfg)
      (when (= *job-id* job-id) *attempt-token*)))

(defn- get-db-now
  [cfg]
  (:at (db/exec-one! cfg ["SELECT clock_timestamp() AS at"])))

(defn- attempt-owner?
  [cfg {:keys [id status delivery-mode attempt-token] :as row}]
  (and (= delivery-mode "postgres")
       (= status "running")
       (some? attempt-token)
       (= attempt-token (get-attempt-token cfg id))
       (if-let [{:keys [tenant queue names]} (::attempt-scope cfg)]
         (and (= tenant (:tenant row))
              (= (physical-queue queue) (:queue row))
              (contains? (set names) (:name row)))
         true)))

(defn- permitted-attempt?
  [cfg {:keys [lease-until] :as row} at]
  (and (attempt-owner? cfg row)
       (some? lease-until)
       (ct/is-after? lease-until at)))

(def ^:private sql:lock-job
  "SELECT * FROM job WHERE id = ? FOR UPDATE")

(defn- get-locked-attempt
  [cfg job-id]
  (when-let [token (get-attempt-token cfg job-id)]
    (when-let [job (db/exec-one! cfg ["SELECT * FROM job
                                       WHERE id = ? AND attempt_token = ?
                                         AND delivery_mode = 'postgres' AND status = 'running'
                                       FOR UPDATE"
                                      job-id token])]
      ;; Sample the clock only after any wait for the row lock.
      (let [at (get-db-now cfg)]
        (when (permitted-attempt? cfg job at)
          (assoc job :attempt-at at))))))

(defn- interrupt-attempt
  [job-id status]
  (ex/raise :type :interrupt
            :code :job-interrupted
            :hint "the job attempt is no longer active"
            :job-id job-id
            :status (or status "gone")))

(defn- store-progress
  "Skip a repeat of the latest sample in this attempt, including after a
  lost commit reply."
  [cfg job-id sample]
  (when-not (:duplicate
             (db/exec-one! cfg ["SELECT payload = ? AS duplicate
                                   FROM job_event
                                  WHERE job_id = ? AND kind = 'progress'
                                    AND id > (SELECT max(id) FROM job_event WHERE job_id = ? AND kind = 'start')
                                  ORDER BY id DESC LIMIT 1"
                                (db/json sample) job-id job-id]))
    (insert-event cfg job-id "progress" sample)))

(defn check-active
  "Check ownership and lifetime without locking. Use `protect-attempt` before
  committing a business effect."
  [cfg job-id]
  (let [job (db/exec-one! cfg ["SELECT job.*, clock_timestamp() AS attempt_at
                                FROM job WHERE id = ?" job-id])]
    (when-not (and job (permitted-attempt? cfg job (:attempt-at job)))
      (interrupt-attempt job-id (:status job)))
    cfg))

(defn protect-attempt
  "Lock the active attempt in the caller's transaction before a business
  write."
  [cfg job-id]
  (assert (db/connection-map? cfg) "protect-attempt needs the write transaction")
  (when-not (get-locked-attempt cfg job-id)
    (interrupt-attempt job-id nil))
  cfg)

(defn- renew-attempt-lease
  [cfg job-id at]
  (db/exec-one! cfg ["UPDATE job SET modified_at = ?, lease_until = ? WHERE id = ?"
                     at (ct/plus at (cf/get-jobs-lease)) job-id]))

(defn- write-heartbeat
  [cfg job-id progress]
  (db/tx-run! (db/own-transaction cfg)
              (fn [tx-cfg]
                (if-let [{:keys [attempt-at]} (get-locked-attempt tx-cfg job-id)]
                  (do
                    (renew-attempt-lease tx-cfg job-id attempt-at)
                    (when progress
                      (insert-event tx-cfg job-id "progress" progress))
                    (if progress 2 1))
                  (interrupt-attempt job-id
                                     (:status (db/exec-one! tx-cfg
                                                            ["SELECT status FROM job WHERE id = ?"
                                                             job-id])))))))

(defn report-external-progress
  "Renew a scoped external attempt and optionally append progress in the
  same owned transaction. Both the explicit token and server scope are
  required. An expired or out-of-scope attempt raises an interruption."
  [cfg & {:keys [job-id attempt-token progress]}]
  (when-not (and (::attempt-scope cfg) (uuid? job-id) (uuid? attempt-token))
    (interrupt-attempt job-id nil))
  (write-heartbeat (assoc cfg ::attempt-token attempt-token)
                   job-id (some-> progress validate-progress)))

(defn heartbeat
  "Signal a checkpoint from the thread executing this handler. Return zero
   durable writes when enqueued, or nil without a job identity. A closed
   controller or non-owning thread raises an interruption."
  [cfg & {:keys [job-id attempt-token progress]}]
  (when-let [job-id (or job-id (::job-id cfg) *job-id*)]
    (let [token (or attempt-token (get-attempt-token cfg job-id))]
      (when-not (and *heartbeat-sink*
                     (uuid? job-id)
                     (= job-id *job-id*)
                     (some? token)
                     (= token *attempt-token*)
                     (identical? *heartbeat-thread* (Thread/currentThread))
                     (*heartbeat-sink* (some-> progress validate-progress)))
        (interrupt-attempt job-id nil))
      0)))

(def ^:private sql:select-job-execution-states
  "SELECT id, status, attempt_token, attempt_no, tenant, queue, lease_until,
           status = 'retry' AND error->>'code' = 'attempt-result-unknown' AS lease_recovered,
           clock_timestamp() AS attempt_at
      FROM job WHERE id = ANY(?) AND tenant = ? AND delivery_mode = 'postgres'")

(defn- logical-attempt-queue
  [row]
  (update row :queue logical-queue))

(defn classify-attempt-claim
  "Compare a claim with a job row without deciding whether the lease expired."
  [claim job-row]
  (let [{:keys [id tenant queue attempt-no attempt-token]} claim]
    (if (and (= id (:id job-row))
             (= tenant (:tenant job-row))
             (= (d/name queue) (:queue job-row))
             (= attempt-no (:attempt-no job-row)))
      (cond
        (and (= "running" (:status job-row))
             (some? attempt-token)
             (= attempt-token (:attempt-token job-row)))
        :running

        (and (contains? #{"completed" "failed" "retry"} (:status job-row))
             (not (:lease-recovered job-row))
             (nil? (:attempt-token job-row))
             (nil? (:lease-until job-row)))
        :finished

        :else :lost)
      :lost)))

(defn get-job-execution-states
  "Read the current status, claim and lease for these jobs in `::wrk/tenant`,
   keyed by job ID. Queues use the same logical names as `claim`.
   Confirm lease expiry under the row lock."
  [{:keys [::wrk/tenant] :as cfg} job-ids]
  (if (seq job-ids)
    (db/run! cfg
             (fn [{:keys [::db/conn]}]
               (let [ids  (db/create-array conn "uuid" job-ids)
                     rows (db/exec! conn [sql:select-job-execution-states ids tenant])]
                 (->> rows
                      (map logical-attempt-queue)
                      (d/index-by :id)))))
    {}))

(def ^:private sql:lock-supervised-attempt
  "SELECT id, status, delivery_mode, attempt_token, attempt_no, tenant, queue, lease_until,
           status = 'retry' AND error->>'code' = 'attempt-result-unknown' AS lease_recovered
     FROM job WHERE id = ? FOR UPDATE SKIP LOCKED")

(defn check-and-update-attempt
  "Check the private claim's current ownership in PostgreSQL, optionally
   renewing its lease or appending validated progress from an observer snapshot.
   The observer owns its freshness checks. A skipped row returns :deferred;
   a finished attempt is distinct from a lost claim."
  [cfg {:keys [id] :as claim}
   {:keys [half-lease renew-before progress]}]
  (db/tx-run! cfg
              (fn [tx-cfg]
                (if-let [job-row (db/exec-one! tx-cfg [sql:lock-supervised-attempt id])]
                  (let [claim-status (if (= "postgres" (:delivery-mode job-row))
                                       (classify-attempt-claim claim (logical-attempt-queue job-row))
                                       :lost)]
                    (if (= :running claim-status)
                      (let [at    (get-db-now tx-cfg)
                            until (:lease-until job-row)]
                        (cond
                          (not (and until (ct/is-after? until at)))
                          :lost

                          renew-before
                          (if (and (not (ct/is-after? until (ct/plus at half-lease)))
                                   (renew-before))
                            (do
                              (renew-attempt-lease tx-cfg id at)
                              :renewed)
                            :inactive)

                          progress
                          (if (store-progress tx-cfg id progress) :progress :active)

                          :else :active))
                      claim-status))
                  :deferred))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; JOB WRITERS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; The only path that changes the status of a job. Every writer changes
;; the row and stores its event in the same transaction, so the durable
;; history can never contradict the row: if the event cannot be stored,
;; the transition is rolled back. A writer that affects no row writes no
;; event and no metric, which is what makes concurrent transitions safe:
;; the first one wins and the losers see zero.
;;
;; Every metric is registered with `db/after-commit` from inside the
;; transaction, next to the event, so it lands on the outermost commit
;; whatever that is: a rolled back transition is never counted. Lifecycle
;; writers normally own their transaction; `complete-with-write` joins the
;; caller's transaction so its completion commits with the business write.
;;
;; That callback swallows exceptions, which is why every writer below
;; opens with `(assert (mtx/instance cfg) ...)`. It reads like a
;; redundant assertion because the instance is not used here, but it is
;; the only thing that makes a miswired cfg fail loudly: resolve it
;; inside the callback instead and the row is persisted while the count
;; disappears into a log line.

(defn encode-result
  "Serialize a job result to JSON, dropping unserializable values to nil
  with a warning instead of throwing (a throw here would leave the row
  stuck in `running` until the orphan lease fires)."
  [job-name result]
  (try
    (db/json result)
    (catch Throwable cause
      (l/err :hint "unable to serialize job result to JSON"
             :job-name (some-> job-name str)
             :cause cause)
      nil)))

(defn- record-terminal
  "Record the total time of a terminal outcome. Runs after the commit
  that made the job terminal, so a rolled back transition is never
  counted. The histogram `_count` is the terminal total per outcome:
  no separate counter, and `outcome=\"aborted\"` counts the system-side
  aborts (an orphan lease or a job lost on its way to the queue).
  The row always carries `created_at` (`NOT NULL` in the table, and every
  caller reads it), so there is no guard: a caller that forgets it fails
  in `db/after-commit`, which logs it. Takes the cfg and resolves the
  metrics instance from it, so the callback is not tied to an instance
  read at registration time."
  [cfg job outcome]
  (metrics/record-total
   cfg
   (:name job)
   outcome
   (- (inst-ms (ct/now)) (inst-ms (:created-at job)))))

(def schema:job-error
  "Structured error of a job that did not complete. `type` and `code` are
  keywords so they decode back from the stored JSON, `hint` is the human
  message. The map stays open: these three keys are the contract, and
  anything else is a detail the failing component adds for triage."
  [:map {:title "job-error"}
   [:type ::sm/keyword]
   [:code ::sm/keyword]
   [:hint ::sm/text]])

(def check-job-error
  "Validate a job error against its schema; raises with the malli
  explanation when it does not match."
  (sm/check-fn schema:job-error))

(def ^:private decode-job-error-value
  (sm/decoder schema:job-error sm/json-transformer))

(defn decode-job-error
  "Read back a stored `job.error` as a Clojure map, applying the
  transformation of `schema:job-error` so `type` and `code` come back as
  keywords instead of the strings the database holds."
  [error]
  (when (some? error)
    (decode-job-error-value (cond-> error
                              (db/pgobject? error)
                              (db/decode-json-pgobject)))))

;; --- CLAIM

(def ^:private sql:claim
  "WITH candidate AS MATERIALIZED (
     SELECT id
       FROM job
      WHERE delivery_mode = 'postgres'
        AND tenant = ? AND queue = ?
        AND coalesce(name = ANY(?::text[]), true)
        AND status IN ('new', 'retry')
        AND (status = 'new' OR (attempt_no > 0 AND lease_until IS NULL))
        AND scheduled_at <= statement_timestamp()
        AND (start_before IS NULL OR start_before > statement_timestamp())
      ORDER BY priority DESC, scheduled_at, id
      LIMIT 1 FOR UPDATE SKIP LOCKED
   ), started AS MATERIALIZED (
     SELECT id, clock_timestamp() AS at FROM candidate
   )
   UPDATE job
      SET status = 'running', started_at = started.at, modified_at = started.at,
          attempt_no = attempt_no + 1, attempt_token = ?,
          lease_until = started.at + ?::interval
     FROM started
    WHERE job.id = started.id
      AND (job.start_before IS NULL OR job.start_before > started.at)
   RETURNING job.*")

(defn claim
  "Claim one ready PostgreSQL job using this worker's tenant, queue and optional
  job-name allowlist. An empty allowlist claims nothing. Return the committed
  row, including its execution token, or nil if there was no candidate."
  [cfg {:keys [tenant queue names]}]
  (assert (mtx/instance cfg) "missing ::mtx/metrics on the jobs cfg")
  (db/tx-run! (db/own-transaction cfg)
              (fn [{:keys [::db/conn] :as tx-cfg}]
                (let [allowed (when (some? names)
                                (db/create-array conn "text" (mapv d/name names)))]
                  (when-let [{:keys [id attempt-no scheduled-at started-at name] :as job}
                             (db/exec-one! conn [sql:claim tenant (physical-queue queue)
                                                 allowed (uuid/random)
                                                 (db/interval (cf/get-jobs-lease))])]
                    (insert-event tx-cfg id "start" {:attempt attempt-no})
                    (db/after-commit
                     #(metrics/record-claim-wait cfg name (- (inst-ms started-at)
                                                             (inst-ms scheduled-at))))
                    (update job :queue logical-queue))))))

;; --- RETRY

(def ^:private sql:retry-job
  "UPDATE job
      SET status = 'retry', modified_at = ?, scheduled_at = ?, retry_num = ?,
          error = ?, lease_until = NULL, attempt_token = NULL
    WHERE id = ?")

(defn- store-retry
  [cfg {:keys [id attempt-no] :as job} at scheduled-at retry-num error reason]
  (db/exec-one! cfg [sql:retry-job at scheduled-at retry-num (when error (db/json error)) id])
  (insert-event cfg id "retry" {:attempt attempt-no :reason (name reason)})
  (db/after-commit #(metrics/record-retry cfg (:name job) reason))
  1)

(defn retry-job
  "Schedule another invocation when the current attempt permits replay
  or when `:export-binfile` suspended before publication."
  [cfg job-id next-retry-num scheduled-at error reason]
  (assert (mtx/instance cfg) "missing ::mtx/metrics on the jobs cfg")
  (check-job-error error)
  (db/tx-run! (db/own-transaction cfg)
              (fn [tx-cfg]
                (if-let [{:keys [attempt-at] :as job} (get-locked-attempt tx-cfg job-id)]
                  (let [owner-busy (and (= :noop reason)
                                        (wrk/owner-busy-retry? job (assoc error :strategy ::wrk/noop)))]
                    (or (when (or owner-busy (:replay-safe job))
                          (store-retry tx-cfg job attempt-at scheduled-at
                                       (if owner-busy (:retry-num job) next-retry-num)
                                       error reason))
                        0))
                  0))))

(defn reschedule-with-write
  "Yield a replay-safe job while it waits for dependent work. Schedule the same
   row after `delay` without spending a retry, in the caller's write transaction.
   Let an interruption roll back the dependent work if the attempt cannot yield."
  [cfg job-id delay]
  (assert (mtx/instance cfg) "missing ::mtx/metrics on the jobs cfg")
  (assert (and (db/connection-map? cfg)
               (identical? (::db/conn cfg) db/*after-commit-conn*))
          "expected a connection in the caller's transaction")
  (when-not (when-let [{:keys [retry-num replay-safe is-user-job profile-id attempt-at] :as job}
                       (get-locked-attempt cfg job-id)]
              (when (and replay-safe (not (and is-user-job (nil? profile-id))))
                (store-retry cfg job attempt-at (ct/plus attempt-at delay)
                             retry-num nil :waiting-children)))
    (interrupt-attempt job-id nil)))

;; --- TERMINAL TRANSITIONS

(def ^:private sql:terminal-upload-candidate
  "SELECT id, tenant, queue, name, status, profile_id, delivery_mode, attempt_token,
          params->>'upload-id' AS upload_id
     FROM job
    WHERE id = ? AND delivery_mode = 'postgres' AND name = 'import-binfile'
      AND status IN ('new', 'scheduled', 'running', 'retry')
      AND profile_id IS NOT NULL AND params->>'upload-id' IS NOT NULL")

(def ^:private sql:find-unconsumed-upload
  "SELECT id, profile_id FROM upload_session
    WHERE id = ? AND profile_id = ? AND deleted_at IS NULL")

(defn- get-locked-terminal-job
  "Import admission and preparation lock the upload before the job. Do not
  acquire that lock from a terminal hook with the job already locked."
  [cfg job-id eligible? lock-job skip-locked?]
  (let [candidate (db/exec-one! cfg [sql:terminal-upload-candidate job-id])
        upload-id (when (and candidate (eligible? candidate))
                    (uuid/parse* (:upload-id candidate)))
        params    [upload-id (:profile-id candidate)]
        upload    (when upload-id
                    (db/exec-one! cfg (into [(str sql:find-unconsumed-upload " FOR UPDATE"
                                                  (when skip-locked? " SKIP LOCKED"))]
                                            params)))]
    ;; SKIP LOCKED returning no row does not prove the session is gone.
    (when-not (and skip-locked? upload-id (not upload)
                   (db/exec-one! cfg (into [sql:find-unconsumed-upload] params)))
      (when-let [job (lock-job)]
        (cond-> job
          (and upload
               (= "postgres" (:delivery-mode job))
               (= "import-binfile" (:name job))
               (= (:profile-id upload) (:profile-id job))
               (= upload-id (some-> (decode-json-col job :params)
                                    :params :upload-id uuid/parse*)))
          (assoc ::terminal-upload upload))))))

(defn- get-locked-terminal-attempt
  [cfg job-id]
  (get-locked-terminal-job cfg job-id
                           ;; A heartbeat can commit between the pre-read and
                           ;; locking the job. Check the lease only under lock.
                           #(attempt-owner? cfg %)
                           #(get-locked-attempt cfg job-id)
                           false))

(def ^:private sql:active-upload-reference
  "SELECT EXISTS (
      SELECT 1 FROM job
       WHERE profile_id = ? AND name = 'import-binfile'
         AND status IN ('new', 'scheduled', 'running', 'retry')
         AND params->>'upload-id' = ?
    ) AS active")

(defn active-import-for-upload?
  "Check whether an active import references the upload, including legacy jobs
   and other tenants. Call in the transaction holding the upload session lock."
  [cfg {:keys [id profile-id]}]
  (:active (db/exec-one! cfg [sql:active-upload-reference profile-id (str id)])))

(def ^:private sql:retire-upload-chunks
  "WITH chunks AS (
     DELETE FROM upload_session_chunk WHERE session_id = ? RETURNING object_id
   )
   UPDATE storage_object SET touched_at = clock_timestamp()
    WHERE id IN (SELECT object_id FROM chunks)")

(defn- retire-terminal-upload
  [cfg {:keys [id] :as upload}]
  (when-not (active-import-for-upload? cfg upload)
    (db/exec-one! cfg [sql:retire-upload-chunks id])
    (db/delete! cfg :upload-session {:id id})))

(defn- store-terminal
  [cfg {:keys [id delivery-mode result-ttl-ms expires-at] :as job}
   at status {:keys [result error resource-id] :as terminal}]
  (db/exec-one! cfg
                ["UPDATE job SET status = ?, completed_at = ?, modified_at = ?,
                                 result = ?, error = ?, resource_id = coalesce(resource_id, ?),
                                 expires_at = ?, lease_until = NULL, attempt_token = NULL
                   WHERE id = ?"
                 status (when (= status "completed") at) at
                 (when (some? result) (encode-result (:name job) result))
                 (when error (db/json error)) resource-id
                 (if (= "postgres" delivery-mode)
                   (when result-ttl-ms (ct/plus at (ct/duration result-ttl-ms)))
                   expires-at)
                 id])
  (when-let [upload (::terminal-upload job)]
    (retire-terminal-upload cfg upload))
  (when-not (= "aborted" status)
    (run-on-terminal cfg (dissoc (decode-row job) :attempt-token ::terminal-upload)
                     (assoc terminal :status status)))
  (insert-event cfg id "end" {:outcome status})
  (db/after-commit #(record-terminal cfg job (keyword status)))
  1)

(defn- check-resource-id
  "Validate a `resource-id` on its own, before any database work."
  [resource-id]
  (when (some? resource-id)
    (when-not (uuid? resource-id)
      (ex/raise :type :validation
                :code :invalid-resource-id
                :hint "resource-id must be a uuid"
                :resource-id resource-id))))

(defn- complete-job
  [cfg {:keys [job-id result resource-id resource-validator]} {:keys [handler-write]}]
  (if-let [job (get-locked-terminal-attempt cfg job-id)]
    (if (and (:is-user-job job) (nil? (:profile-id job)))
      (do
        (when-not handler-write
          (store-terminal cfg job (:attempt-at job) "cancelled" {}))
        0)
      (do
        (when (and resource-id (:resource-id job))
          (ex/raise :type :validation
                    :code :resource-already-associated
                    :hint "the job already has a resource, it cannot be replaced"
                    :job-id job-id
                    :resource-id (:resource-id job)))
        (check-result (get (get-defs cfg) (keyword (:name job))) result)
        (let [at (if (and resource-id resource-validator)
                   (do
                     (resource-validator cfg job resource-id)
                     ;; The object lock can outlast the lease.
                     (get-db-now cfg))
                   (:attempt-at job))]
          (or (when (permitted-attempt? cfg job at)
                (store-terminal cfg job at "completed" {:result result :resource-id resource-id}))
              0))))
    0))

(defn complete-with-write
  "Complete a job in the caller's write transaction and return its result.
   The caller must let an interruption roll back its writes if the job has
    lost its attempt or its user owner has been detached."
  [cfg job-id result]
  (assert (mtx/instance cfg) "missing ::mtx/metrics on the jobs cfg")
  (assert (db/connection-map? cfg) "expected a connection in the caller's transaction")
  (when (zero? (complete-job cfg {:job-id job-id :result result} {:handler-write true}))
    (interrupt-attempt job-id nil))
  result)

(defn complete
  "Validate and commit the result, resource and end event of the current
  attempt. An optional resource validator runs in that transaction after
  checking ownership of the attempt. A stale or expired attempt returns zero
  without making changes. The current attempt of a detached user job cancels
  the job instead of publishing its result and returns zero."
  [cfg & {:keys [attempt-token resource-id] :as options}]
  (assert (mtx/instance cfg) "missing ::mtx/metrics on the jobs cfg")
  (check-resource-id resource-id)
  (let [cfg (cond-> cfg
              attempt-token (assoc ::attempt-token attempt-token))]
    (db/tx-run! (db/own-transaction cfg) complete-job options nil)))

;; --- FAIL

(defn fail
  "Mark a running job as failed and record the `end` event.

  The error must conform to `schema:job-error`; it is validated here, not
  only at the RPC boundary, so every path writes the same shape. The
  error never reaches the event: `job.error` is where the whole thing
  lives, and the event only says the job failed.

   Only the current running attempt can record the failure. A stale attempt
   writes no event. Returns the number of affected rows."
  [cfg job-id error]
  (assert (mtx/instance cfg) "missing ::mtx/metrics on the jobs cfg")
  (check-job-error error)
  (db/tx-run! (db/own-transaction cfg)
              (fn [tx-cfg]
                (or (when-let [{:keys [attempt-at] :as job} (get-locked-terminal-attempt tx-cfg job-id)]
                      (store-terminal tx-cfg job attempt-at "failed" {:error error}))
                    0))))

;; --- CANCEL

(defn cancel
  "Cancel a pending or running job (new/scheduled/retry/running) and
  record the `end` event.

  An external worker observes cancellation at its next progress report.
  The local controller can also request interruption of a supervised job.
  Neither path guarantees that a blocked handler exits. A terminal job is
  left untouched and writes no event. Returns the number of affected rows."
  [cfg job-id]
  (assert (mtx/instance cfg) "missing ::mtx/metrics on the jobs cfg")
  (db/tx-run! (db/own-transaction cfg)
              (fn [tx-cfg]
                (let [job (get-locked-terminal-job tx-cfg job-id
                                                   (constantly true)
                                                   #(db/exec-one! tx-cfg [sql:lock-job job-id])
                                                   false)]
                  (if (contains? active-statuses (:status job))
                    (store-terminal tx-cfg job (get-db-now tx-cfg) "cancelled" {})
                    0)))))

;; --- LEGACY RETENTION

(def ^:private sql:abandoned-legacy
  "delivery_mode IS DISTINCT FROM 'postgres'
   AND status IN ('new', 'scheduled', 'running', 'retry')
   AND (CASE WHEN status IN ('new', 'retry')
             THEN greatest(modified_at, scheduled_at)
             ELSE modified_at
        END) < ?::timestamptz - (CASE WHEN status = 'running'
                                     THEN ?::interval ELSE interval '24 hours' END)")

(defn get-abandoned-legacy-page
  "Scan one ordered page of potential Valkey leftovers. Only the old
  dispatcher could use queue length to shorten the scheduled grace period."
  [cfg tenant at after-id limit]
  (db/exec! cfg
            (cond-> [(str "SELECT id FROM job WHERE tenant = ? AND " sql:abandoned-legacy
                          (when after-id " AND id > ?") " ORDER BY id LIMIT ?")
                     tenant at (db/interval (cf/get-jobs-lease))]
              after-id (conj after-id)
              true     (conj limit))))

(defn abort-abandoned-legacy
  "Close one abandoned legacy row, without running its handler or terminal
  hook. Recheck the old dispatcher rules after taking the row lock."
  [cfg tenant job-id]
  (when-let [job (db/exec-one! cfg ["SELECT * FROM job WHERE id = ? AND tenant = ?
                                   AND delivery_mode IS DISTINCT FROM 'postgres'
                                   FOR UPDATE SKIP LOCKED" job-id tenant])]
    (let [at (get-db-now cfg)]
      (when (db/exec-one! cfg [(str "SELECT id FROM job WHERE id = ? AND " sql:abandoned-legacy)
                               job-id at (db/interval (cf/get-jobs-lease))])
        (let [ttl     (if (:is-user-job job) (cf/get-jobs-user-ttl) (cf/get-jobs-retention))
              expires (:expires-at job)
              expires (if (and expires (ct/is-after? expires at))
                        expires
                        (ct/plus at ttl))]
          (store-terminal cfg (assoc job :expires-at expires) at "aborted"
                          {:error {:type :internal
                                   :code :legacy-delivery-abandoned
                                   :hint "the legacy job delivery was abandoned"}}))))))

;; --- RECONCILIATION

(def ^:private reconcile-page-size 64)

(def ^:private sql:reconcile-handoff
  "(status = 'scheduled'
    OR (status = 'running' AND (lease_until IS NULL OR attempt_token IS NULL))
    OR (status = 'retry' AND (attempt_no = 0 OR lease_until IS NOT NULL))
    OR (status IN ('completed', 'failed', 'cancelled', 'aborted')
        AND (lease_until IS NOT NULL OR attempt_token IS NOT NULL
             OR (expires_at IS NULL AND result_ttl_ms IS NOT NULL))))")

(defn- get-reconcile-page
  [cfg tenant kind {:keys [cutoff after]}]
  (let [cutoff       (or cutoff (get-db-now cfg))
        [field pred] (case kind
                       :deadline ["start_before" "status IN ('new', 'retry') AND start_before <= ?"]
                       :lease    ["lease_until" "status = 'running' AND lease_until <= ?"]
                       :handoff  [nil sql:reconcile-handoff])
        order        (if field (str field ", id") "id")
        query        (str "SELECT id" (when field (str ", " field " AS position"))
                          " FROM job WHERE tenant = ? AND delivery_mode = 'postgres'"
                          " AND modified_at <= ? AND " pred
                          (when after
                            (if field (str " AND (" order ") > (?, ?)") " AND id > ?"))
                          " ORDER BY " order " LIMIT ?")
        params       (cond-> [query tenant cutoff]
                       field             (conj cutoff)
                       (and field after) (conj (:position after))
                       after             (conj (:id after))
                       true              (conj reconcile-page-size))
        rows         (db/exec! cfg params)]
    {:rows rows
     ;; The time fence keeps a continuous stream of new or changed jobs from
     ;; extending this sweep. The cursor advances even when every row is locked.
     :cursor (when (= reconcile-page-size (count rows))
               {:cutoff cutoff :after (peek rows)})}))

(def ^:private deadline-error
  {:type :validation
   :code :start-deadline-exceeded
   :hint "the job's start deadline has passed"})

(def ^:private uncertain-error
  {:type :internal
   :code :attempt-result-unknown
   :hint "the lease expired before the attempt reported its result"})

(def ^:private unowned-error
  {:type :internal
   :code :unowned-job-state
   :hint "the job state does not belong to a PostgreSQL attempt"})

(defn- reconcile-terminal
  [cfg job at status error]
  (store-terminal cfg job at status {:error error})
  (db/after-commit #(metrics/record-reconciled cfg (:name job) (:code error))))

(defn- reconcile-job
  [cfg {:keys [id status attempt-no attempt-token lease-until start-before replay-safe
               retry-num expires-at result-ttl-ms modified-at]
        :as job} at]
  (cond
    (contains? #{"completed" "failed" "cancelled" "aborted"} status)
    ;; Old code can win a terminal transition without clearing or setting the
    ;; PostgreSQL-only fields. Keep its outcome and terminal event unchanged.
    (when (or attempt-token lease-until (and result-ttl-ms (nil? expires-at)))
      (db/exec-one! cfg ["UPDATE job
                            SET lease_until = NULL, attempt_token = NULL, expires_at = ?
                          WHERE id = ?"
                         (or expires-at
                             (when result-ttl-ms (ct/plus modified-at (ct/duration result-ttl-ms))))
                         id]))

    (or (= status "scheduled")
        (and (= status "running") (or (nil? lease-until) (nil? attempt-token)))
        (and (= status "retry") (or (zero? attempt-no) (some? lease-until))))
    (reconcile-terminal cfg job at "aborted" unowned-error)

    (and (= status "running") (not (ct/is-after? lease-until at)))
    (if replay-safe
      (let [delay-ms  (* 1000 (bit-shift-left 1 (min 6 (dec (max 1 attempt-no)))))
            scheduled (ct/plus at (ct/duration delay-ms))]
        (if (and start-before (not (ct/is-before? scheduled start-before)))
          (reconcile-terminal cfg job at "cancelled" deadline-error)
          (do
            (store-retry cfg job at scheduled retry-num uncertain-error :lease-recovery)
            (db/after-commit #(metrics/record-reconciled cfg (:name job) :lease-recovery)))))
      (reconcile-terminal cfg job at "aborted" uncertain-error))

    (and (contains? #{"new" "retry"} status)
         start-before
         (not (ct/is-after? start-before at)))
    (reconcile-terminal cfg job at "cancelled" deadline-error)

    :else nil))

(defn- reconcile-candidate
  [cfg tenant id]
  (let [failure (try
                  (db/tx-run! cfg
                              (fn [tx-cfg]
                                (when-let [job (get-locked-terminal-job
                                                tx-cfg id #(= tenant (:tenant %))
                                                #(db/exec-one! tx-cfg
                                                               ["SELECT * FROM job
                                                                  WHERE id = ? AND tenant = ?
                                                                    AND delivery_mode = 'postgres'
                                                                  FOR UPDATE SKIP LOCKED" id tenant])
                                                true)]
                                  (reconcile-job tx-cfg job (get-db-now tx-cfg)))))
                  nil
                  (catch InterruptedException cause
                    (throw cause))
                  (catch AssertionError cause
                    cause)
                  (catch Exception cause
                    cause))]
    (when failure
      (l/err :hint "unable to reconcile job" :job-id (str id) :cause failure))))

(defn reconcile-expired
  "Read at most one page from each recovery search. Keep the returned cursors
  between ticks; a missing cursor starts a new sweep of that search. Recheck
  each distinct job in its own transaction."
  ([cfg tenant]
   (reconcile-expired cfg tenant nil))
  ([cfg tenant cursors]
   (let [cfg   (db/own-transaction cfg)
         pages (mapv (fn [kind]
                       [kind (get-reconcile-page cfg tenant kind (get cursors kind))])
                     [:deadline :lease :handoff])]
     (->> pages
          (mapcat (comp :rows second))
          (map :id)
          (distinct)
          (run! (partial reconcile-candidate cfg tenant)))
     (into {} (keep (fn [[kind {:keys [cursor]}]]
                      (when cursor [kind cursor]))) pages))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; REQUEST (ephemeral request/response, no row, no dispatcher)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; NOTE (2026-09-17): this path intentionally has no producer yet; it
;; is kept for an upcoming phase. Do not re-raise as dead code until
;; that phase wires a consumer.

(def ^:private request-command-timeout-margin (ct/duration {:seconds 30}))
(def ^:private reply-expire-seconds 60)

(def reply-key-prefix "penpot.worker.reply")

(defn get-request-context
  [cfg]
  (or (::request-pool cfg)
      (ex/raise :type :assertion
                :code :missing-request-pool
                :hint "missing ::jobs/request-pool on provided cfg")))

(defmethod ig/expand-key ::request-pool
  [k v]
  {k (-> (d/without-nils v)
         (assoc ::command-timeout
                (ct/plus (cf/get-jobs-request-timeout)
                         request-command-timeout-margin)))})

(def ^:private schema:request-pool
  [:map
   [::command-timeout ::ct/duration]
   ::rds/client
   ::mtx/metrics])

(defmethod ig/assert-key ::request-pool
  [_ cfg]
  (sm/check schema:request-pool cfg))

(defmethod ig/init-key ::request-pool
  [_ {::rds/keys [client] ::mtx/keys [metrics] ::keys [command-timeout]}]
  ;; pool without a max size: gpool/get creates a connection when no
  ;; idle one is available and never blocks; the in-flight concurrency
  ;; is bounded upstream by the RPC concurrency limits. Connections are
  ;; created with a command timeout above the per-call request timeout;
  ;; the dispose-fn restores it on return to the pool.
  {::pool     (rds/pool {::rds/client client
                         ::mtx/metrics metrics}
                        {:timeout command-timeout})
   ::mtx/metrics metrics})

(def ^:private schema:request-options
  [:map {:title "request-options"}
   [::queue [:or ::sm/text :keyword]]
   [::cmd [:or ::sm/text :keyword]]
   [::params any?]
   [::timeout {:optional true} [:or ::sm/int ::ct/duration]]])

(def check-request-options
  (sm/check-fn schema:request-options))

(defn reply
  "Respond to an ephemeral request: push the JSON response to the
  reply-key and set a short TTL as a safety net for late replies (a
  reply pushed after the caller timeout would otherwise live forever).
  Response shape: `{:ok ...}` or `{:error {...}}`. Accepts a connectable
  cfg (a redis pool under ::rds/pool)."
  [cfg reply-key response]
  (rds/run! cfg
            (fn [{:keys [::rds/conn]}]
              (rds/rpush conn reply-key [(json/encode response)])
              (rds/expire conn reply-key reply-expire-seconds))))

(defn request
  "Ephemeral request/response (no job row, no dispatcher): pushes a JSON
  payload [request-id, reply-key, cmd, params] to the target queue and
  blocks on the reply-key with a per-call timeout (defaults to
  :jobs-request-timeout). Any per-call override is applied by raising
  the pooled connection command timeout for the duration of the call,
  which the pool dispose-fn restores on return.

  On success returns the decoded `:ok` payload; an `:error` reply
  propagates as an exception; on timeout raises `:request-timeout` and
  the reply-key is deleted (in finally, also on error). The connection
  is always returned to the pool."
  [cfg
   {:keys [::queue ::cmd ::params ::timeout] :as options}]

  (check-request-options options)

  (let [context    (get-request-context cfg)
        pool       (::pool context)
        tenant     (cf/get :tenant)
        timeout    (or timeout (cf/get-jobs-request-timeout))
        request-id (uuid/next)
        reply-key  (str/ffmt "%:%:%" reply-key-prefix tenant request-id)
        queue-key  (wrk/queue-key tenant queue)
        payload    (json/encode [(str request-id)
                                 reply-key
                                 (d/name cmd)
                                 params])]

    (with-open [^AutoCloseable pooled (gpool/get pool)]
      (let [conn    @pooled
            tpoint  (ct/tpoint)
            outcome (volatile! :error)]
        (try
          ;; raise the connection command timeout above the per-call
          ;; blpop timeout; the pool dispose-fn restores the default on
          ;; return.
          (rds/set-timeout conn (ct/plus timeout request-command-timeout-margin))

          (rds/rpush conn queue-key [payload])

          (let [[_ reply] (rds/blpop conn [reply-key] timeout)]
            (if (nil? reply)
              (do
                (vreset! outcome :timeout)
                (ex/raise :type :timeout
                          :code :request-timeout
                          :hint "timeout waiting for the job reply"
                          :tenant tenant
                          :queue queue
                          :timeout timeout))
              (let [response (json/decode reply :key-fn keyword)]
                (if-let [error (:error response)]
                  (do
                    (vreset! outcome :error)
                    (ex/raise :type :internal
                              :code (get error :code)
                              :hint (or (get error :hint) "request failed")
                              :tenant tenant
                              :queue queue
                              :response response))
                  (do
                    (vreset! outcome :replied)
                    (get response :ok))))))

          (finally
            ;; the context, not `cfg`: the caller's cfg only carries the
            ;; request pool, and the metrics instance comes with it
            (metrics/record-request context
                                    @outcome
                                    (inst-ms (tpoint)))
            (l/trc :hint "request"
                   :tenant tenant
                   :queue (d/name queue)
                   :cmd (d/name cmd)
                   :outcome @outcome
                   :elapsed (inst-ms (tpoint)))
            (rds/del conn reply-key)
            (rds/reset-timeout conn)))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; IN-PROCESS INVOCATION
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn invoke
  "Execute a job handler in-process without claiming or mutating a durable job.
  Decode its `::params` and pass the optional validated `::context`."
  [cfg]
  (let [name (get cfg ::name)]
    (when (::job-id cfg)
      (ex/raise :type :validation
                :code :durable-job-requires-claim
                :hint "in-process invocation cannot own a durable job"))
    (when-not (keyword? name)
      (ex/raise :type :validation
                :code :invalid-job-name
                :hint "job name must be a keyword"
                :name name))
    (let [job-def (get-job-def (get-defs cfg) name)
          context (some-> (get cfg ::context) check-context)
          decoded (decode-params job-def (get cfg ::params))]
      (binding [*job-id* nil
                *attempt-token* nil
                *heartbeat-thread* nil
                *heartbeat-sink* nil]
        ((::handler job-def) context decoded)))))
