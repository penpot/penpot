---
title: 3.06. Backend Guide
desc: "Penpot Technical Guide: Backend basics - REPL setup, loading fixtures, database migrations, and clj-kondo linting to speed development workflows."
---

# Backend guide #

This guide collects some basic information on the backend application.

## REPL ##

_Note:_ When in development mode, the backend spins up a traditional nREPL socket on port 6064.
If you are experimenting locally, you can connect to it using your Clojure editor or
with `backend/scripts/nrepl`, which starts a [REPLy client](https://github.com/trptcolin/reply),
[see here][1] for more information.

[1]: /technical-guide/developer/devenv/#backend

In the devenv environment you can execute `backend/scripts/repl` to open a
Clojure interactive shell ([REPL](https://codewith.mu/en/tutorials/1.0/repl)) (this is not a socket-based
REPL, but a local, in-process console (over stdin/stdout) with some fancy line-editing and colors). Note
that the backend must be stopped before executing this script, otherwise it will fail with `Port already
in use: 9090`.

Once there, you can execute <code class="language-clojure">(restart)</code> to load and execute the backend
process, or to reload it after making changes to the source code.

Then you have access to all backend code. You can import and use any function
o read any global variable:

```clojure
(require '[app.some.namespace :as some])
(some/your-function arg1 arg2)
```

There is a specific namespace <code class="language-clojure">app.srepl</code> with some functions useful to be
executed from the repl and perform some tasks manually. Most of them accept
a <code class="language-clojure">system</code> parameter. There is a global variable with this name, that contains
the runtime information and configuration needed for the functions to run.

For example:

```clojure
(require '[app.srepl.main :as srepl])
(srepl/send-test-email! system "test@example.com")
```


## Fixtures ##

This is a development feature that allows populating the database with a
good amount of content (typically used to test the application or to run
performance tweaks on queries).

In order to load fixtures, enter the REPL environment with the <code class="language-clojure">backend/scripts/repl</code>
script, and then execute <code class="language-clojure">(app.cli.fixtures/run {:preset :small})</code>.

You also can execute this as a standalone script with:

```bash
clojure -Adev -X:fn-fixtures
```

_NOTE:_ This is an optional step because the application can start with an
empty database.

The above will create several users that can be used to login
into the application. All of them follow the pattern:

- Username: <code class="language-text">profileN@example.com</code>
- Password: <code class="language-text">123123</code>

Where <code class="language-text">N</code> is a number from 0 to 5 on the default fixture parameters.


## Durable jobs

`app.jobs/submit` inserts durable work into PostgreSQL. An internal runner calls `app.jobs/claim` only when it can take another job. A worker using `app.rpc.management.jobs` calls `claim-job` for the same operation. The backend sets which tenant, queue and job types the worker can claim. External workers do not connect to the database.

`scheduled_at` controls when a job becomes eligible. Waiting does not use an attempt or cause a job to expire. A producer can set `start_before` if the work becomes invalid after a known time. A running attempt has a lease, a time limit the worker renews as it makes progress. Only the current attempt can report progress or record a result. The management methods `report-job-progress`, `complete-job` and `fail-job` require the token returned by `claim-job`. `report-job-progress` can renew the lease without a progress payload. `complete-job` accepts an optional `resource-id` for a valid storage object in the `job-resource` bucket, owned by the job's profile and not marked for deletion. This checks access and availability, not which attempt produced the object.

The reconciler checks expired leases and deadlines independently of runner capacity. It can replay a lost attempt only if the producer declared the job safe to repeat. For example, if the worker cannot tell whether it sent an email, the system does not send it again automatically. A binfile export that reports `:job-owner-busy` before publishing its result can reschedule without spending its retry budget. That does not allow replay if the attempt loses its lease.

Purge and restore jobs commit their result with their business writes. If the attempt is no longer current, the transaction rolls back. The retention period for a user job's result starts when the job becomes terminal, not when it enters the queue. A binfile import checks its owner but does not hold a lock on the profile through upload preparation and file creation. Concurrent account deletion can cause the import to fail; a consumed upload is not rolled back or replayed. If a PostgreSQL import terminates without consuming its upload, it releases that upload and its quota slot only when no active import still needs it.

During an upgrade from a version that delivers durable jobs through Valkey, the previous binary still serves its own queue. The new binary neither consumes those deliveries nor moves pending jobs to PostgreSQL. The previous dispatcher does not understand `delivery_mode` and can still change a PostgreSQL row during the overlap. Some jobs may be lost during the change. The old storage collector can also mark a newly attached output for deletion during this interval. `:jobs-gc` closes abandoned Valkey jobs without replay and keeps their history until retention expires. The upgrade runbook covers optional cleanup of verified Valkey import uploads after old workers stop; traffic does not wait for this cleanup. Valkey still serves unrelated paths such as Pub/Sub and `app.jobs/request`.

Use `penpot_jobs_claim_wait_ms` to measure time from eligibility to claim, and `penpot_jobs_reconciled_total` to distinguish lease recovery, missed deadlines and attempts with an unknown result. Both metrics have a `name` label. When inspecting backlog in SQL, filter by `delivery_mode = 'postgres'`, tenant and the stored queue name. To inspect a purge job on the shared queue, also filter by job name, for example `queue = 'maintenance' AND name = 'purge-file'`. Separate ready rows from future rows by `scheduled_at` and exclude expired `start_before` deadlines from ready counts.

`penpot_jobs_gc_pass_ms` measures each deletion pass of `:jobs-gc` separately: `expired` deletes terminal jobs past `expires_at`; `retained` deletes terminal internal jobs past their retention period. Neither measurement includes time spent closing abandoned Valkey jobs.

### Internal queues

| Queue in code | `job.queue` | Work | Default slots per worker instance |
| --- | --- | --- | --- |
| `:default` | `application` | Application jobs, including email | 1 |
| `:webhooks` | `webhook-delivery` | Webhook deliveries | 1 |
| `:binfile` | `binfile-processing` | Binfile package imports and exports | 1 |
| `:cron` | `maintenance` | Shared maintenance: scheduled jobs, purge and purge preview, `:project-modified`, `:demo-purge`, `:file-gc` and `:offload-file-data` | [4 shared slots](/technical-guide/configuration/#maintenance-worker-parallelism) |
| `:restore` | `restore` | `:restore-deleted-team-files` | 1, unchanged |

Cron entries without an explicit queue use `:cron`. Other maintenance producers choose it at submission; moving a route does not enable paused jobs or schedulers. Other producers still default to `:default` when they omit the queue. For a manual maintenance submission in SREPL, pass `(srepl/submit-job name params {:queue :cron})` with `app.srepl.main` aliased as `srepl`. The existing one- and two-argument forms still use `:default`. `run-job` still invokes the handler in process without creating a job row. The backend stores the external `:exporter` route as `render-exports`; its worker protocol does not change.

The four `:cron` slots are not reservations by job type. Within a queue, `app.jobs/claim` orders eligible jobs by `priority DESC, scheduled_at, id`; `:cron` now applies that order across maintenance jobs that used to run in separate queues. Exclusivity and deduplication still use the tenant, job name, physical queue and label as their key.

`create-demo-profile` submits `:demo-purge` as safe to repeat. A transient failure can retry, and the reconciler can requeue the same job after a lost lease. The handler marks the demo profile for deletion and leaves an existing mark unchanged. This policy applies to new submissions, not existing rows.

### Execution controller

The execution controller runs the five internal queues whenever backend workers are enabled and the database pool is writable. Each queue has one dispatcher on a virtual thread and a `permit-ch` with one permit per configured slot. The dispatcher takes a permit before calling `jobs/claim`. When all permits are in use, it waits without querying PostgreSQL or blocking another dispatcher. If the claim finds no job or fails, the dispatcher returns the permit and backs off before trying again. If `jobs/claim` throws `InterruptedException`, the dispatcher exits instead. A permit means local capacity, not that a job was added to PostgreSQL; the polling pattern across instances stays the same. If the commit reply was lost, the dispatcher does not look up or retry that claim. The existing reconciler handles the persisted attempt after its lease expires.

The `:app.worker/runners` component starts the monitor and all dispatchers. It fills each queue's permit channel before starting that dispatcher. The monitor extends the runner configuration with keys in the `app.worker.controller` namespace, such as `::inbox-ch` and `::poll-ms`. The event loop tracks local jobs and reads `inbox-ch` with all queue channels in place. A dispatcher transfers a permit by sending a confirmed claim as a `:job` event. The dispatcher, handler and observer send notices without waiting for decisions from the event loop.

For a confirmed claim, the controller uses `px/run` to submit a `Runnable` that drives a `FutureTask` to the shared `:app.worker/executor`. Promesa installs the Clojure bindings that the controller captured and restores the thread's previous bindings when the `Runnable` returns. This isolates the attempt from context left on a reused thread without changing what other executor consumers leave there.

The silence clock starts at executor submission, including any wait in the executor. The runner calls `jobs/check-active` in PostgreSQL before entering the handler, but that check does not protect later writes.

The controller tracks only the current local attempt for each job ID. After `FutureTask.run()` returns, including any outcome write, its completion callback registers `:exited` without waiting for inbox space and returns that task's permit without looking up the job. A cancelled future does not prove the attempt has exited. A late notice cannot remove a newer local attempt. If the executor rejects submission, the callback registers `:submission-rejected` instead. The event loop logs a warning and closes admission on all internal queues in that controller. It does not release the durable claim or restart the backend. The reconciler handles the row after its lease expires.

With a read-only pool, the component starts the monitor without dispatchers, so it claims no jobs.

For internal jobs, `app.jobs/heartbeat` sends a checkpoint with its emission time. The bounded channel preserves the order of queued messages; a producer waits for space instead of dropping a checkpoint. If the producer is interrupted while the send is still pending, `sp/alts!` withdraws it. It does not undo a send the channel has already accepted. Accepting a checkpoint does not renew the lease or guarantee a durable progress event. The observer can renew a live lease in its second half if the last heartbeat is still within the silence interval, even if it already supported a renewal. Progress is best effort: the controller hands the latest sample to one observation and clears it from local state. Replacing that observation, skipping a locked row or failing to write can discard the sample. A client can see the outcome without seeing the final sample. The [configured lease duration](/technical-guide/configuration/#durable-job-lease) also sets the silence interval, not a limit on total run time. External management workers still write through `report-job-progress`.

The controller event loop does not execute JDBC. On the polling tick it offers `:jobs-to-check` to `observation-ch`, including local attempts that have not sent a checkpoint. The observer loop starts one PostgreSQL pass and keeps receiving observations while that pass runs. It keeps only the newest pending observation and starts it when the current pass closes `done-ch`. An empty observation replaces pending work without starting a pass. Each pass calls `jobs/get-job-execution-states` once and compares each local attempt's stored `:claim` with the job's current execution state in PostgreSQL. Before writing progress, the observer checks for silence once, and PostgreSQL checks the token and lease under the row lock. No pass or write acknowledgements go back to the controller. The observer only notifies the controller when an attempt finishes or loses its lease. A database error ends that pass without reporting lease loss. At shutdown the observer loop discards the pending observation and exits without waiting for or interrupting the pass in flight.

If the handler goes silent or loses its lease, the controller removes it from the local map and dispatches `promesa.core/abort` on its `FutureTask` to the shared cached `::wrk/executor`. Lease recovery to `retry` counts as lease loss. An ordinary settlement removes the local entry without requesting interruption. A new claim for the same job can replace an old local entry without waiting for its task to exit. The old task keeps its own permit until it exits. An interruption does not change the job row, undo committed work or prove the thread exited. Only PostgreSQL authorizes a result or protected write. A handler that has not honored an interrupt can still report an outcome with a valid token and lease. The runner can retry an uncertain outcome write without rerunning the handler; the reconciler still decides replay using the persisted lease and the job's existing policy.

To trace local execution, enable `DEBUG` or `TRACE` for `app.worker.controller` and `app.worker.runner` in Log4j. `INFO` shows controller startup and normal event-loop termination. `DEBUG` shows dispatcher and ticker lifecycle, silence, lease loss, unconfirmed observation operations and outcome write retries. `TRACE` follows confirmed claims, claim backoff, handler starts, attempt exits, observation passes and outcome write replies. Filter by `job-id`, `attempt` and `queue` to follow one attempt. These traces omit attempt tokens and job payloads. An outcome write reply with zero affected rows does not show the current job status; consult the job row and its stored events for the durable history.

The default backend configuration keeps application logs at `INFO`. To see these traces, use dedicated logger entries so the parent appender's `INFO` filter does not discard them:

```xml
<Logger name="app.worker.controller" level="trace" additivity="false">
  <AppenderRef ref="console" />
</Logger>
<Logger name="app.worker.runner" level="trace" additivity="false">
  <AppenderRef ref="console" />
</Logger>
```

When monitoring a rollout, compare claim wait and reconciliation with their previous levels. Use the `penpot_jobs_controller_*` metrics to track occupied and stopping slots (stopping is part of occupied), monitor duration and lag, sampled checkpoint age, renewal outcomes and time from a stop request until the attempt exits. Occupied slots include tasks that have been removed from the local map but have not exited yet. The controller samples checkpoint age from the current jobs without querying PostgreSQL for those attempts. Investigate renewal timeouts, growing recovery rates, or stopping attempts holding slots. Check actual gaps between handler checkpoints and make sure the monitor has time to reach PostgreSQL and commit before leases expire.

To stop a worker, stop its process; draining ingress does not stop jobs. The loops stop when `close-ch` wins their channel selection. Closing it releases channel waiters even when `inbox-ch` is full. A claim already in flight can still commit, an observation can still finish, and a submitted task can start with a valid lease. The controller signals shutdown without waiting for its loops or work in flight. It does not interrupt handlers or shut down the shared executor. Confirm the worker process exited and let reconciliation handle unfinished leases instead of changing job rows by hand. The controller is part of the backend binary, not an environment toggle.

Use a private PostgreSQL database when testing `:jobs-gc`: a test tenant on a shared database does not isolate either retention delete. An isolated test database does not establish production performance or crash recovery.

### Pending storage uploads

`:storage-gc-pending` marks unpromoted objects at least 24 hours old as `deleting`; it does not delete their blobs. `:storage-gc-deleted` removes the blob and retires the row only once the storage backend confirms deletion or absence. An interrupted or failed batch can be retried from its retained rows. A new upload promotes only a `pending` row. If the collector already claimed its ID, an upload with readable source content creates a fresh object instead of reviving the old ID. The former job name `:storage-pending-gc` still resolves for existing jobs; cron submits only `:storage-gc-pending`.

## File revisions and recovery

`update-file-v2` advances `revn` when an accepted edit changes the document or its versioned context. It stores one canonical redo: the changes that reproduce the persisted result from the same base. JSON and Transit carry that same effect. Server-generated values, such as an asset's modification time, are part of the redo. A restore sets a new base rather than providing an edit to replay.

The POST returns the pre-edit `revn` and `vern`, the edit row in `written` if it wrote one, and the ordered rejected suffix, if any. A nonempty prefix with no edit effect returns `accepted-no-effect: true` and an empty `written`. An effective migration can still advance the pre-edit head. Use only `written` to identify a revision saved by the POST; neither a GET nor a WebSocket notice resolves an uncertain POST. A save that persists neither an edit nor a migration does not schedule file cleanup.

`get-file-changes` uses the same direct read permission as `get-file` and returns a complete contiguous range from one database snapshot. With `until`, `expected-next-revision-id` can check the next row's identity and metadata without reading its redo. The response contains only the requested deltas, the observed head and that head's modification time. It reports an unavailable range without partial changes. Exact stored redo can still fail a delivery check, for example when soft validation admits damaged shape links. The editor decides whether to retry or fetch the file. The 24-hour window for missing deltas limits delivery, not retention.

The file's WebSocket channel can carry the complete revision. For an edit to a shared library, the team channel sends `library-revision` with the file ID, `revn` and `vern`, but no changes. Linking a library does not grant access to its history; a consumer that can read the library directly uses `get-file-changes` for its missing revisions.

A History restore publishes `file-restored` on the file channel with the new `revn` and `vern`, the selected snapshot's `created-at`, and its label if it is a named user version. The notice carries no redo. A shared library also sends `library-restored` on the team channel with the new revision and version, but no snapshot date or label.

Catch-up is on by default. `disable-file-catch-up` turns off incremental reads and the reconnect handshake, but does not change stored revisions, save acknowledgements or WebSocket notices. A linked consumer falls back to a full file read rather than receiving the old filtered team delta.

## Migrations ##

The database migrations are located in two directories:

- <code class="language-text">src/app/migrations</code> (contains migration scripts in clojure)
- <code class="language-text">src/app/migrations/sql</code> (contains the pure SQL migrations)

The SQL migration naming consists in the following:

```bash
XXXX-<add|mod|del|drop|[...verb...]>-<table-name>-<any-additional-text>
```

Examples:

```bash
0025-del-generic-tokens-table
0026-mod-profile-table-add-is-active-field
```

**NOTE**: if table name has more than one word, we still use <code class="language-text">-</code> as a separator.

### Maintenance queue migration

Before the new workers start, `0178-consolidate-maintenance-job-queues` moves non-terminal PostgreSQL jobs from `postgres/purge` and `postgres/project-modified` to `postgres/cron`. The same transaction moves `demo-purge`, `file-gc` and `offload-file-data` from `postgres/default`. It changes only `job.queue`; job IDs, payloads, dates, priorities, policies, attempts and events stay intact. Terminal rows, Valkey jobs, other queues and `project_modified_pending` stay untouched.

Stop old producers from writing to the affected routes before running the migration, including the three maintenance names formerly written to `postgres/default`. A traffic switch, an empty queue or the migration lock does not stop an old process from writing later. If any selected job is `running` or still has an attempt token or lease, the migration aborts. Let the attempt finish or let the reconciler resolve it before retrying. If moving the rows would violate an exclusivity or deduplication key in the destination, the migration also aborts without moving any rows; it does not discard or resubmit either job.

`0180-rename-postgres-job-queues` then renames non-terminal PostgreSQL rows on the old routes to the names above without changing the jobs or moving Valkey rows. It requires the old PostgreSQL writers to stop and rejects unsettled attempts or conflicting live jobs. Terminal rows keep their historical queue, so purge preview still consults terminal PostgreSQL rows on `postgres/purge` and `postgres/cron` as well as current rows on `maintenance`.

### Large tables

A migration runs inside a single transaction, so it cannot use `CONCURRENTLY`,
and a `CREATE INDEX` in a migration locks the table against writes until the
whole run commits.

Write the migration as plain, idempotent SQL: `ADD COLUMN IF NOT EXISTS`,
`CREATE INDEX IF NOT EXISTS`, and `DROP CONSTRAINT IF EXISTS` followed by
`ADD CONSTRAINT`. Do not encode shape checks as `pg_catalog` introspection.
They are easy to get wrong (forgetting `NOT condeferred` accepts an
`INITIALLY DEFERRED` foreign key, which moves the integrity check to commit) and
they duplicate what the runbook can verify by hand.

On a large table, build the column and the index out of band before deploying,
with `CREATE INDEX CONCURRENTLY` on its own (never inside a transaction block).
A partitioned table cannot take `CREATE INDEX CONCURRENTLY` on the parent: build
the index on each partition, create the parent index with
`CREATE INDEX ... ON ONLY`, and attach every partition with
`ALTER INDEX ... ATTACH PARTITION`. An interrupted concurrent build leaves the
index `INVALID`: drop it and retry. `CREATE INDEX IF NOT EXISTS` matches the
name, not the definition, so the runbook verifies `pg_index.indisvalid`, that
the index has no predicate or expression, and that every partition is attached.

A validated foreign key is the other expensive DDL: `ADD FOREIGN KEY` runs as an
`ALTER TABLE`, so it takes `ACCESS EXCLUSIVE` on the referencing table and
`SHARE ROW EXCLUSIVE` on the referenced one, and it scans the whole referencing
table. `NOT VALID` on a partitioned table is only available since PostgreSQL 18.
A reference that a GC task resolves must be `DEFERRABLE INITIALLY IMMEDIATE`,
never `INITIALLY DEFERRED`: the immediate check fires inside the transaction
that catches the violation and retries; the deferred one fires at commit,
outside the catch.

The runbook verifies the end state (columns, pending rows, indexes, and constraints) before the target serves traffic. Register a step in `migrations` at the point the runbook specifies: the registry entry skips the automatic migration at startup but does not apply its SQL.

A backfill that removes a key an old reader uses (for example a JSONB pointer
that the previous GC scans) must run with the old code stopped. Otherwise the
old reader loses the reference and can delete a live object, and the rows it
writes in the meantime miss the backfill.

`ADD COLUMN` takes a brief `ACCESS EXCLUSIVE` even when it changes nothing. A
migration accepts that lock; a deployment that cannot take it runs the runbook
and marks the step as applied.

If you need to have a global overview of the all schema of the database you can extract it
using postgresql:

```bash
# (in the devenv environment)
pg_dump -h postgres -s  > schema.sql
```

## File history bases

`file` owns the live `(revn, vern)` and `file_data` (`type = 'main'`) stores the live document. The head trigger mirrors the counters on `file_branch`. The same branch row holds `replay_base_revn` and `replay_base_vern`: the cursor of the installed base, not proof that later revisions can be replayed. Both are null for a file without an established base. File metadata does not store the replay base.

`revn` orders revisions; `vern` distinguishes the current base from the one it replaced. A History restore increments the live `vern` under the file lock. It is a signed 32-bit counter: `2147483647` wraps to `-2147483648`. Compare `vern` for equality, not order. Existing files keep their value until the next restore; the upgrade does not renumber files or historical revisions.

A Genesis (base revision) starts a new change sequence. Its `file_change` row has `kind = 2` and `base_source_change_id` points to the history row that supplied the starting state. The reference stays within the file. The schema accepts either a snapshot or a revision as the source; History restore selects only snapshots of `main`. The source kind lives on the source row. The base records the installed format version, features, and ordered migrations. For creation and restore, its paired `file_data` row has no blob or external object. The foreign keys protect the source and its payload from independent physical deletion, not from being marked for deletion, and do not guarantee that referenced fragments or media are available.

Each new revision records its effective `vern` in `file_change`; the migration leaves older rows and snapshots without a recorded value. For example, if the file is at `(2, 0)` and you restore snapshot `S0`, revision `3` points to `S0` and records `vern = 1`. The branch's new replay base is `(3, 1)`, and the next ordinary revision also records `vern = 1`. Advancing the branch base leaves those historical values in place. A historical `vern` does not prove that the revision contains replayable changes.

A history test reconstructs the old segment after a later restore. It takes the document from the referenced snapshot but uses the context recorded by the restore revision. It applies the following redo from `file_data` in order without reading `main` or applying current migrations. This is a test, not a public restore-by-revision API.

New files, including duplicates and imports, start at `(0, 0)` with a `system` snapshot and a base revision. A restore writes a base revision at the next live revision and points to the selected snapshot without copying it. An effective save can adopt a file without a base by capturing its exact result. The edit keeps its canonical redo and the same revision row references the snapshot. A reader starting at that snapshot does not apply the edit again, and a client with a cursor before the base needs a full read. An occupied destination snapshot slot leaves adoption for a later save without blocking the edit.

The v3 importer ignores `deleted-at` from the source package. It imports the file as active and records its base from the final stored document after remapping its references.

History lists the snapshots that creation and adoption write as autosaves, under the same permissions and list limit as other system snapshots. These base snapshots have no expiry and do not count toward the user quota unless Save version promotes the same row. `file-history-gc` keeps snapshots referenced by a branch origin or a base revision, even if the referencing row is marked for deletion. It rechecks both references under lock before deleting a snapshot and its payload.

Keep offload disabled until it can skip the base revisions that have no blob. The rolling runbook must apply and verify the same schema as the automatic migration before the target build serves traffic.

The debug repair action (`/dbg/actions/file-repair`) records an effective repair without creating a backup snapshot. It leaves existing snapshots and revisions in place.

## File save acceptance

`update-file-v2` applies and validates the whole batch first, so a later commit can fix a problem introduced by an earlier one. If the batch fails because of an edit and repair cannot save it, the server uses bisection to look for an applied and validated prefix. It may keep a shorter valid prefix, or none, because a failed intermediate prefix can hide a longer valid one. The `written` array identifies the revision the save produced, if any; `rejected` lists the suffix the server did not save.

A failure reading file data is not a rejection of the edit. The request fails without saving or publishing a prefix. A temporary Storage failure can return HTTP 503; missing or undecodable bytes do not qualify for retry.

## Linter ##

There are no watch process for the linter; you will need to execute it
manually. We use [clj-kondo][kondo] for linting purposes and the
repository already comes with base configuration.

[kondo]: https://github.com/clj-kondo/clj-kondo

You can run **clj-kondo** as-is (is included in the devenv image):

```bash
cd penpot/backend;
clj-kondo --lint src
```

