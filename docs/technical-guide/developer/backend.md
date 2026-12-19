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

`app.jobs/submit` inserts durable work into PostgreSQL. An internal runner calls `app.jobs/claim-next` only when it can start another job. A worker using `app.rpc.management.jobs` calls `claim-job` for the same operation. The backend sets which tenant, queue and job types the worker can claim. External workers do not connect to the database.

`scheduled_at` controls when a job becomes eligible. Waiting does not use an attempt or cause a job to expire. A producer can set `start_before` if the work becomes invalid after a known time. A running attempt has a lease, a time limit the worker renews as it makes progress. Only the current attempt can report progress or record a result. The management methods `report-job-progress`, `complete-job` and `fail-job` require the token returned by `claim-job`. `report-job-progress` can renew the lease without a progress payload. `complete-job` accepts an optional `resource-id` for a valid storage object in the `job-resource` bucket, owned by the job's profile and not marked for deletion. This checks access and availability, not which attempt produced the object.

The reconciler checks expired leases and deadlines independently of runner capacity. It can replay a lost attempt only if the producer declared the job safe to repeat. For example, if the worker cannot tell whether it sent an email, the system does not send it again automatically. An import or export that reports `:job-owner-busy` before consuming its input or publishing its result can reschedule without spending its retry budget. That does not allow replay if the attempt loses its lease.

Purge and restore jobs commit their result with their business writes. If the attempt is no longer current, the transaction rolls back. The retention period for a user job's result starts when the job becomes terminal, not when it enters the queue. If a PostgreSQL import terminates without consuming its upload, it releases that upload and its quota slot only when no active import still needs it.

During an upgrade from a version that delivers durable jobs through Valkey, the previous binary still serves its own queue. The new binary neither consumes those deliveries nor moves pending jobs to PostgreSQL. The previous dispatcher does not understand `delivery_mode` and can still change a PostgreSQL row during the overlap. Some jobs may be lost during the change. The old storage collector can also mark a newly attached output for deletion during this interval. `:jobs-gc` closes abandoned Valkey jobs without replay and keeps their history until retention expires. The upgrade runbook covers optional cleanup of verified Valkey import uploads after old workers stop; traffic does not wait for this cleanup. Valkey still serves unrelated paths such as Pub/Sub and `app.jobs/request`.

Use `penpot_jobs_claim_wait_ms` to measure time from eligibility to claim, and `penpot_jobs_reconciled_total` to distinguish lease recovery, missed deadlines and attempts with an unknown result. When inspecting backlog in SQL, filter by tenant and physical queue (`postgres/` followed by the logical queue name). Separate ready rows from future rows by `scheduled_at` and exclude expired `start_before` deadlines from ready counts.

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

`file` owns the live `(revn, vern)` and `file_data` (`type = 'main'`) stores the live document. The head trigger mirrors the counters on `file_branch`. The same branch row holds `replay_base_revn` and `replay_base_vern`: the earliest cursor eligible for catch-up in that version. Both are null for a file without an established base. File metadata does not store the replay base.

`revn` orders revisions; `vern` distinguishes the current base from the one it replaced. A History restore increments the live `vern` under the file lock. It is a signed 32-bit counter: `2147483647` wraps to `-2147483648`. Compare `vern` for equality, not order. Existing files keep their value until the next restore; the upgrade does not renumber files or historical revisions.

A base revision is a `file_change` row with `kind = 2` and `base_snapshot_id` pointing to a snapshot of the same file. The paired `file_data` row stores the historical `vern` in metadata but has no blob or external object. The revision records the installed format version, features, and ordered migrations. Advancing the branch base does not change that revision or its snapshot. The foreign keys protect those rows from independent physical deletion, not from a deletion mark, and do not guarantee that referenced fragments or media are available.

New files, including duplicates and imports, start at `(0, 0)` with a `system` snapshot and a base revision. A restore writes a base revision at the next live revision and points to the selected snapshot without copying it. In P7.1, the first accepted editor save of a file without a base normally creates a snapshot of the saved result and records a base revision instead of retaining that save's commits. The save still returns the ordinary acknowledgement and publishes the normal WebSocket edit. A later read cannot replay across the base; it needs a full file read. An occupied destination snapshot slot preserves the ordinary save and leaves adoption for a later save.

The v3 importer ignores `deleted-at` from the source package. It imports the file as active and records its base from the final stored document after remapping its references.

Base snapshots created by the writers have no expiry and do not count toward the user snapshot quota unless promoted. P7.1 does not certify replay deltas or enable `file-catch-up`. Keep offload disabled until it can skip the base revisions that have no blob. The rolling runbook must apply and verify the same schema as the automatic migration before the target build serves traffic.

The debug repair action (`/dbg/actions/file-repair`) does not create a backup snapshot. In P7.1 it also does not record a reproducible revision for the repair. It leaves existing snapshots and revisions in place.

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

