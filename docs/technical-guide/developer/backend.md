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

`app.srepl.main` can mark files, projects, teams and profiles for deletion but has no commands to restore them. Use Trash to restore eligible files and projects. Use History to restore a saved version of a live file.

The `delete-profile` RPC revokes account access immediately and sets the first purge deadline seven days ahead. A repeated request does not extend it. This retention period does not offer account restoration. Once the mark is visible, sessions and personal and MCP access tokens no longer authenticate the profile, and the backend rejects new jobs for it. An open WebSocket loses its team and file subscriptions on revalidation.

A mark on the sole owner hides a team immediately if the owner is its only member. With other members, the team stays visible until that profile deadline passes. A co-owner prevents this rule from hiding the team. An earlier invitation cannot reopen it. `verify-token` returns `object-not-found` without consuming the invitation, clearing the access request or activating the invitee.

If a conflicting lock prevents job submission from reading the owner's profile, the RPC returns HTTP 503 with `database-unavailable` and creates no job. The caller can submit a new request after the lock is released. The backend checks the profile again on that request.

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

`app.jobs/submit` inserts durable work into PostgreSQL. An internal runner calls `app.jobs/claim` only when it can take another job. A worker using `app.rpc.management.jobs` calls `claim-job` for the same operation. This management API is separate from the current `exporter/` service: the exporter keeps its own Redis-backed export jobs and `:export-update` notifications, so its worker contract and notifications do not change. A worker using the management API does not connect to the database. Do not infer that a deployment already calls the management API.

`claim-job` takes an empty object `{}`. The backend fixes the tenant, the `:render-exports` queue and the `export-assets` job name from the authenticated key, so `job-id`, `scheduled-at` and a claim scope are not request fields and the old request is rejected. It answers `{:action :skip}` when no job is ready, or `{:action :run :job-id ... :name ... :params ... :attempt-no ... :attempt-token ...}`. Keep the returned `attempt-token` private and use it together with the `job-id` to renew or settle the attempt; the token does not replace the job ID. The management methods `report-job-progress`, `complete-job` and `fail-job` require both `job-id` and `attempt-token`. `report-job-progress` can renew the lease without a progress payload. It returns `{:action :skip}` when the attempt is no longer valid or falls outside the authorized scope. A thread interruption is not a skip. `complete-job` accepts an optional `resource-id` for a valid storage object in the `job-resource` bucket, owned by the job's profile and not marked for deletion. This checks access and availability, not which attempt produced the object.

`scheduled_at` controls when a job becomes eligible. Waiting does not use an attempt or cause a job to expire. A running attempt has a lease, a time limit the worker renews as it makes progress. Only the current attempt can report progress or record a result.

The reconciler checks expired leases and handoffs from the old dispatcher independently of runner capacity. It aborts PostgreSQL jobs left in `scheduled` and repairs terminal rows without repeating their events or hooks. It only recovers a `running` job with an attempt token and an expired lease. Only a job definition can opt into replay with `::jobs/replay-safe true`. Submission stores that decision on the row, defaulting to false. Debounce refreshes the policy of a pending job; an exclusive submission that skips an active job leaves its policy unchanged. Recovery uses the stored value. For example, if the worker cannot tell whether it sent an email, the system does not send it again automatically. Binfile imports and exports do not replay. An export checks the job owner and file read permissions before generating the package without locking the profile. An update that locks the profile does not make the worker regenerate the package.

For `create-import-binfile-job`, send the upload session UUID as `:upload-id` alongside `:params`. The server adds it to the job parameters. Both the command and the worker check that the upload is complete and belongs to the caller. The worker detects the package version if the caller omits it. An `:import-binfile` job requires the session UUID and never reads or releases `job.resource_id`. An `:export-binfile` job uses that column for its result, which only its owner can download.

The five domain purge handlers commit deletion and audit or child submissions before the runner records the outcome. The controller tries to interrupt a revoked handler but cannot guarantee rollback. Only the current attempt can publish a result or reschedule the parent. Only purge jobs request a wait for children. The runner schedules the same job 30 seconds later without spending a retry or checking for an import upload. A lost reply retries the same write, not the handler. If a parent requests a wait but its stored policy forbids replay, the runner records `failed` with `job-not-replay-safe`.

Cancelling an import does not wait for a chunk download to finish. The worker checks the attempt before each read and cannot consume the upload after cancellation commits. If the upload session disappears during the final download, the worker checks the attempt again. It stops normally on cancellation and reports the missing session if the attempt is still active. Consumption commits before package parsing and file creation.

The retention period for a user job's result starts when the job becomes terminal, not when it enters the queue. A binfile import checks its owner but does not hold a lock on the profile through upload preparation and file creation. Concurrent account deletion can cause the import to fail; a consumed upload is not rolled back or replayed. If a PostgreSQL import terminates without consuming its upload, it releases that upload and its quota slot only when no active import still needs it.

For rolling upgrades, follow “Prepare job ownership and PostgreSQL attempts” in `operations/2.21.0-unified.md` instead of running `0163-add-job-ownership` and `0164-add-postgres-job-attempts` at startup. The trigger classifies old writes before the batched backfill. The old FK stays until all owners are classified. Validation and concurrent index builds run outside the short schema changes.

Physical profile deletion clears `profile_id`, not `is_user_job`. The compatibility `:jobs-gc` runs daily and treats detached terminal jobs as internal. With the seven-day defaults, its age rule does not remove PostgreSQL results early: `store-terminal` computes `expires_at` from the same instant it stores in `modified_at`. Check effective `:jobs-retention`, manual `:min-age` and `:jobs-user-ttl`. Only if retention is shorter or rows must survive without expiry, prevent detachment during overlap: keep `objects-gc` drained, exclude manual deletions and start the target with `disable-backend-worker`. Defer worker checks until old workers and their transactions have ended across tenants. Otherwise keep the usual worker order.

During an upgrade from a version that delivers durable jobs through Valkey, the previous binary still serves its own queue. The new binary neither consumes those deliveries nor moves pending jobs to PostgreSQL. The previous dispatcher does not understand `delivery_mode` and can still change a PostgreSQL row during the overlap. Some jobs may be lost during the change. The old storage collector can also mark a newly attached output for deletion during this interval. Migration `0167-delete-legacy-jobs` deletes all legacy jobs and their events across tenants, including completed results, and marks linked storage objects for collection. Stop old writers before upgrading. For rolling upgrades, follow `operations/2.21.0-unified.md`: register the migration before startup. After switching public traffic and stopping all old processes, remove the `objects-gc` schedule and its history once, then delete legacy jobs in batches. Any optional cleanup of verified Valkey import uploads must precede the first batch. Valkey still serves unrelated paths such as Pub/Sub and `app.jobs/request`.

Use `penpot_jobs_claim_wait_ms` to measure time from eligibility to claim, and `penpot_jobs_reconciled_total` to distinguish `lease-recovery`, `unowned-job-state` and `attempt-result-unknown`. Both metrics have a `name` label. When inspecting backlog in SQL, filter by `delivery_mode = 'postgres'`, tenant and the stored queue name. To inspect a purge job on the shared queue, also filter by job name, for example `queue = 'maintenance' AND name = 'purge-file'`. Separate ready rows from future rows by `scheduled_at`. Count `new` rows and only those `retry` rows with `attempt_no > 0 AND lease_until IS NULL`.

`penpot_jobs_gc_pass_ms` measures each deletion pass of `:jobs-gc` separately: `expired` deletes terminal jobs past `expires_at`; `retained` deletes terminal internal jobs past their retention period.

### Internal queues

| `job.queue` | Work |
| --- | --- |
| `application` | Application jobs, including email |
| `webhook-delivery` | Webhook deliveries |
| `binfile-processing` | Binfile package imports and exports |
| `maintenance` | Shared maintenance: scheduled jobs, purge, `:expire-demo-profile`, `:file-gc` and `:offload-file-data` |

`jobs/submit` accepts only the four internal queues and `render-exports`, as simple keywords or strings. Reads, claims and monitoring use the stored string. Use the internal `job.queue` names to set [worker queue parallelism](/technical-guide/configuration/#worker-queue-parallelism) per instance.

Cron always submits to `:maintenance` with `::jobs/skip-if-active true`. The `scheduled_task` lock coordinates concurrent ticks only until commit. PostgreSQL then continues to exclude another exclusive job with the same tenant, job name, queue and entry ID (the label) while the first is `new`, `scheduled`, `running` or `retry`. A later tick can submit again after completion. This does not block nonexclusive jobs, stop a revoked handler or guarantee exactly one execution per tick. Purge schedulers and the individual objects they discover have separate keys.

Other maintenance producers choose it at submission; moving a route does not enable paused jobs or schedulers. Other producers still default to `:application` when they omit the queue. For a manual maintenance submission in SREPL, pass `(srepl/submit-job name params {:queue :maintenance})` with `app.srepl.main` aliased as `srepl`. The existing one- and two-argument forms still use `:application`. SREPL no longer exposes `run-job`. Use `submit-job` so the worker claims a durable row and records the outcome.

The external `:render-exports` queue has no internal dispatcher. The authenticated service identity remains `:exporter`. `export-assets` is the job name handled by this route, not a queue name. Storing this route in PostgreSQL does not change the current `exporter/` service, its Redis-backed export jobs or its notifications, and this queue name is not evidence that the service was ported.

Jobs on `:maintenance` share the configured slots without reservations by job type. Within a queue, `app.jobs/claim` orders eligible jobs by `priority DESC, scheduled_at, id`. Exclusivity and deduplication use the tenant, job name, queue and label as their key.

`create-demo-profile` submits `:expire-demo-profile` as safe to repeat. A transient failure can retry, and the reconciler can requeue the same job after a lost lease. The handler marks the demo profile for deletion and leaves an existing mark unchanged. This policy applies to new submissions, not existing rows.

### Execution controller

The execution controller runs the four internal queues whenever backend workers are enabled and the database pool is writable. Each queue has one dispatcher on a virtual thread and a `permit-ch` with one permit per configured slot. The dispatcher takes a permit before calling `jobs/claim`. When all permits are in use, it waits without querying PostgreSQL or blocking another dispatcher. If the claim finds no job or fails, the dispatcher returns the permit and backs off before trying again. If `jobs/claim` throws `InterruptedException`, the dispatcher exits instead. A permit means local capacity, not that a job was added to PostgreSQL; the polling pattern across instances stays the same. If the commit reply was lost, the dispatcher does not look up or retry that claim. The existing reconciler handles the persisted attempt after its lease expires.

The `:app.worker/runners` component starts the monitor and all dispatchers. It fills each queue's permit channel before starting that dispatcher. The monitor extends the runner configuration with keys in the `app.worker.controller` namespace, such as `::inbox-ch` and `::poll-ms`. The event loop tracks local jobs and reads `inbox-ch` with all queue channels in place. A dispatcher transfers a permit by sending a confirmed claim as a `:job` event. The dispatcher, handler and observer send notices without waiting for decisions from the event loop.

For a confirmed claim, the controller uses `px/run` to submit a `Runnable` that drives a `FutureTask` to the shared `:app.worker/executor`. Promesa installs the Clojure bindings that the controller captured and restores the thread's previous bindings when the `Runnable` returns. This isolates the attempt from context left on a reused thread without changing what other executor consumers leave there.

The silence clock starts at executor submission, including any wait in the executor. The runner calls `jobs/check-active` in PostgreSQL before entering the handler. If that read encounters a connection error, serialization failure or deadlock, the runner waits one second and repeats the read with the same attempt token. The wait does not renew the lease. Cancellation, lease expiry or a different token prevents the handler from starting when the runner checks again. This check does not protect later writes.

Once the handler starts, its errors follow the job's retry policy. If the runner loses the reply while saving the outcome, it retries only the write, not the handler.

The controller tracks only the current local attempt for each job ID. After `FutureTask.run()` returns, including any outcome write, its completion callback registers `:exited` without waiting for inbox space and returns that task's permit without looking up the job. A cancelled future does not prove the attempt has exited. A late notice cannot remove a newer local attempt. If the executor rejects submission, the callback registers `:submission-rejected` instead. The event loop logs a warning and closes admission on all internal queues in that controller. It does not release the durable claim or restart the backend. The reconciler handles the row after its lease expires.

With a read-only pool, the component starts the monitor without dispatchers, so it claims no jobs.

For internal jobs, `app.jobs/heartbeat` sends a checkpoint with its emission time. The bounded channel preserves the order of queued messages; a producer waits for space instead of dropping a checkpoint. If the producer is interrupted while the send is still pending, `sp/alts!` withdraws it. It does not undo a send the channel has already accepted. Accepting a checkpoint does not renew the lease or guarantee a durable progress event. The observer can renew a live lease in its second half if the last heartbeat is still within the silence interval, even if it already supported a renewal. Progress is best effort: the controller hands the latest sample to one observation and clears it from local state. Replacing that observation, skipping a locked row or failing to write can discard the sample. A client can see the outcome without seeing the final sample. The [configured lease duration](/technical-guide/configuration/#durable-job-lease) also sets the silence interval, not a limit on total run time. External management workers still write through `report-job-progress`.

The controller event loop does not execute JDBC. On the polling tick it offers `:jobs-to-check` to `observation-ch`, including local attempts that have not sent a checkpoint. The observer loop starts one PostgreSQL pass and keeps receiving observations while that pass runs. It keeps only the newest pending observation and starts it when the current pass closes `done-ch`. An empty observation replaces pending work without starting a pass. Each pass calls `jobs/get-job-execution-states` once and compares each local attempt's stored `:claim` with the job's current execution state in PostgreSQL. Before writing progress, the observer checks for silence once, and PostgreSQL checks the token and lease under the row lock. No pass or write acknowledgements go back to the controller. The observer only notifies the controller when an attempt finishes or loses its lease. A database error ends that pass without reporting lease loss. At shutdown the observer loop discards the pending observation and exits without waiting for or interrupting the pass in flight.

For writes that require a current attempt when run by a worker but also support direct execution, call `(jobs/protect-attempt cfg)` inside the write transaction before commit. It uses `jobs/*job-id*` to lock the job and check the attempt token and lease. Without a bound job ID it returns `cfg` unchanged without querying PostgreSQL. If the caller supplies the ID separately, use `(jobs/protect-attempt cfg job-id)` to require the check even outside the runner.

The collectors `:purge-file-assets`, `:purge-file-snapshots`, `:upload-sessions-gc`, `:jobs-gc` and `:storage-gc-pending` do not call `protect-attempt`. They check the rows they clean up, not their own lease. A valid batch can commit after lease loss until the handler receives an interruption. Checkpoints between batches still let the controller renew a live lease. Later sweeps rediscover unfinished work. This does not authorize an expired attempt to publish a result or change which jobs can replay. The `:jobs-gc` definition opts into replay.

When an internal ownership check fails, `app.jobs` throws `InterruptedException` without setting the thread interrupt flag. Let it roll back the open transaction. In a handler that recovers from ordinary errors, call `app.common.exceptions/rethrow-interruption` first so a wrapped interruption also reaches the runner. The runner propagates it to `app.worker.controller/run-attempt` without recording a result, failure or retry.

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

`0165-add-storage-object-deleting-status` requires `deleted_at` for `deleting` objects and prevents older uploaders from changing their status by ID. On a rolling upgrade, follow “Protect Storage objects during deletion” in `operations/2.21.0-unified.md` before target startup. Install the check and trigger together. The check stays `NOT VALID`: PostgreSQL enforces it on new writes without scanning old rows.

When a purge releases Storage references, `app.storage/touch-released` locks the matching objects in UUID order and updates their `touched_at` timestamps in one batch. The marks commit or roll back with the reference removal. A shared object can still have other references, so `:storage-gc-touched` checks them before marking it for deletion.

`:storage-gc-pending` marks unpromoted objects at least 24 hours old as `deleting`; it does not delete their blobs. `:storage-gc-deleted` removes the blob and retires the row only once the storage backend confirms deletion or absence. An interrupted or failed batch can be retried from its retained rows. A new upload promotes only a `pending` row. If the collector already claimed its ID, an upload with readable source content creates a fresh object instead of reviving the old ID. If the upload has a `touched_at` timestamp, the replacement uses the later of that timestamp and the retry time. This gives the caller time to attach a reference before `:storage-gc-touched` checks the object. Cron keeps `:storage-pending-gc` as the schedule ID to preserve its history. Only `:storage-gc-pending` is a registered job.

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

A Genesis (base revision) starts a new change sequence. Its `file_change` row has `kind = 2` and `base_source_change_id` points to the history row that supplied the starting state. The reference stays within the file. The schema accepts either a snapshot or a revision as the source; `Restore` in P7.1 selects only snapshots of `main`. The source kind lives on the source row. The base records the installed format version, features, and ordered migrations, and its paired `file_data` row has no blob or external object. The foreign keys protect the source and its payload from independent physical deletion, not from being marked for deletion, and do not guarantee that referenced fragments or media are available.

Each new revision records its effective `vern` in `file_change`; the migration leaves older rows and snapshots without a recorded value. For example, if the file is at `(2, 0)` and you restore snapshot `S0`, revision `3` points to `S0` and records `vern = 1`. The branch's new replay base is `(3, 1)`, and the next ordinary revision also records `vern = 1`. Advancing the branch base leaves those historical values in place. A historical `vern` does not prove that the revision contains replayable changes.

New files, including duplicates and imports, start at `(0, 0)` with a `system` snapshot and a base revision. A restore writes a base revision at the next live revision and points to the selected snapshot without copying it. In P7.1, the first accepted editor save of a file without a base normally creates a snapshot of the saved result and records a base revision instead of retaining that save's commits. The save still returns the ordinary acknowledgement and publishes the normal WebSocket edit. A later read cannot replay across the base; it needs a full file read. An occupied destination snapshot slot preserves the ordinary save and leaves adoption for a later save.

A v3 export checks each file’s external tokens source against its own library links, including indirect links. Including the same source through another root does not authorize the reference. If the link is missing, the exporter copies tokens from a readable same-team source, rejects an inaccessible same-team source and detaches a foreign source without reading its contents for that file.

For v3 exports, `app.binfile.common/get-file` combines `:read-only? true` with `:lock-for-share? true`. The first option keeps migrations in memory. The caller still needs a writable SQL transaction for the row lock.

For links within an imported package, v1 preserves `synced-at` when present and otherwise uses the import timestamp. V3 uses the import timestamp. A failed sync write rolls back the link.

With `:link-later`, v3 imports automatically link a single matching library only if the importer can edit it and the team library graph is available. If another transaction holds the graph, the importer leaves optional links unresolved rather than waiting or failing the import. The `:pending` list includes only original matches still live and published under the same slug in the destination team. If one candidate remains, it still requires a choice. If none remain, the importer omits the entry.

The v3 importer ignores `deleted-at` from the source package. It imports the file as active and records its base from the final stored document after remapping its references.

Base snapshots created by the writers have no expiry and do not count toward the user snapshot quota unless promoted. P7.1 does not certify replay deltas or enable `file-catch-up`. Keep offload disabled until it can skip the base revisions that have no blob. The rolling runbook must apply and verify the same schema as the automatic migration before the target build serves traffic.

The debug repair action (`/dbg/actions/file-repair`) does not create a backup snapshot. In P7.1 it also does not record a reproducible revision for the repair. It leaves existing snapshots and revisions in place.

## File save acceptance

Attaching an image directly, by URL or from a chunked upload creates a `file_media_object` reference. It does not save the design or change `file.modified_at` or `file.has_media_trimmed`.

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

