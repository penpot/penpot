# Production infrastructure (services Penpot depends on)

Backend (`app.config`, `PENPOT_*` env vars) is parameterized; deployments choose providers.

## Services

- **PostgreSQL**: durable store: profiles, teams, files, sessions, audit, the jobs work queue, the cron registry and migrations. File data also lives here depending on the file-data backend. One shared DB across all backends.
- **Redis (Valkey-compatible)**: per-backend message bus and cache: collaborative-editing broadcasts and team/profile notifications, the file-summary cache, rate-limit counters and the dispatcher→runner hand-off. `PENPOT_REDIS_URI`. A burst of client-side `RedisCommandTimeoutException` with the exporter healthy is the JVM paused or starved, not Redis: the timeout fires because nothing reads the reply.
- **Object storage**: backends `:s3` and `:fs`. S3 in prod; devenv uses RustFS. Holds uploaded media, file-data when the file-data backend is `storage`, exports. Backend-side details (resolve, dedup, bucket set, object lifecycle, and file-data backends): `mem:backend/storage`.
- **SMTP mailer**: invitations, password resets, email verification (sent via the `:sendmail` worker job).
- **LDAP** (optional auth provider): helpers in `app.auth.*`, gated by `enable-login-with-ldap`.

## Task queue and worker model

Async jobs are enqueued via `jobs/submit` (`app.jobs`), which inserts a row into the shared Postgres `job` table tagged with its tenant and queue. Submission is **fire-and-forget**: RPC handlers never poll and never wait. The completion signal is the job row's status, which the creation commands read back to answer with the state of the job they just created. A job submitted with an owner profile publishes its progress on that profile's msgbus topic after each transaction commits; the binfile commands are the callers that pass the owner. Soft-delete RPCs return immediately after marking the top-level row, leaving the cascade and reaping to workers.

Workers run on backends with `enable-backend-worker` in `PENPOT_FLAGS`. Each worker-enabled backend has a dispatcher that claims jobs and pushes them to the shared Redis list `penpot.worker.queue:<tenant>:<queue>` (`app.worker/queue-key`), and one or more runners per queue that pop from the same list and update the Postgres row. The tenant segment keeps two tenants sharing one Redis apart; a job handed off by one backend can be popped by any backend running that tenant's queue, and the Postgres row is the only claim. The queues are `default`, `webhooks`, `cron` and `binfile`: `binfile` carries the heavy work of a user job, so a long export or import does not block the default runner that serves the delete cascades.

## Cross-backend safety

Postgres locks coordinate work across backends: job claims, cron firing and job-handler-internal locks use row locks; audit consumers use session advisory locks. These locks make the corresponding work claims safe across worker-enabled backends.

Two known race patterns survive multi-backend operation:

- **Cron dedup is best-effort.** The lock on `scheduled_task` is released when the task body finishes. If two backends' cron timers fire for the same scheduled instant with a gap larger than the task body's runtime, both execute it. Penpot's cron entries are idempotent; the exception is `:telemetry`, which would double-report. Audit consumers run independently of cron and take a session advisory lock for the whole pass.
- **`jobs/submit ::dedupe` / `::debounce`** are not affected by it: the row is inserted as deduped and a partial unique index (`status = 'new'`) admits a single not-started row per tenant/name/queue/label. The insert resolves the conflict with `ON CONFLICT DO NOTHING` (skip) or `DO UPDATE` (refresh the schedule and the params of the pending row), so there is no delete before the insert and no cross-backend duplicate. Neither gives "at most one execution": a row that already left `new` (dispatched, running, retrying) does not block the next submit.
- **`jobs/submit ::skip-if-active true`** works the same way one level up: the row is inserted as exclusive and a partial unique index admits a single live row (`new`/`scheduled`/`running`/`retry`) per tenant/name/queue/label, resolved with `ON CONFLICT DO NOTHING`. What it does not give is "at most one execution": the row can go terminal while its work is still running (a retry, an `aborted` orphan), so the work itself must be claimed on the data it touches.

Penpot in production lives with both: horizontal-scale deployments accept "exactly-once" as "essentially-once for idempotent operations." Devenv parallel instances handle it by running workers only on ws0 (see `mem:devenv/core`).

## Jobs observability

Worker-enabled, writable backends publish unified jobs metrics through the normal Prometheus registry. One submit counter splits by `outcome` (`created`, `skipped`, `refreshed`), and the dispatch and retry counters are keyed by job name; terminal outcomes are the `_count` of the total-time histogram (`completed`, `failed`, `cancelled`, `aborted`), which counts the system-side aborts (an expired orphan lease or a job never claimed after being scheduled), so there is no separate terminal or orphan counter. Histograms separate claim wait (how late the claim happened), handler execution and total job age, plus dispatcher batch timing and size. `queue` survives only on the batch size: a batch mixes job names, and every other measurement is keyed by a name that already determines its queue. SQL-backed events are recorded after the outer PostgreSQL transaction commits. There is no gauge and no sampler: the backlog and the age of the oldest pending job are one SQL query when an operator asks. All labels are bounded operational values; job IDs, profile IDs, params and error text are excluded. Read-only backends do not start the workers.

## Draining one instance

Each backend has a per-process availability flag (`app.health`, a global atom). While offline, `/readyz` answers `503 OFFLINE` without querying the database, so the load balancer removes that instance from rotation while requests in flight still finish. Operator surface: `app.srepl.main/set-offline` / `set-online`; a restart comes back online. Nothing stays stuck after an instance leaves: a job handed to a queue (`scheduled`) that no worker claims within the lost window is aborted with `:lost`, and a `running` job whose lease expires is aborted with `:orphan`. The in-flight work is abandoned, not resumed, and the sweep never retries it.

## Touching production data

Production runs the deployed toolbox, not the devenv one:

- **No psql meta-commands there.** `scripts/psql` and `\set`, `\if`, `\copy` do not exist in production, so a data script must be **plain SQL**, copy-pasteable into any client.
- **Start from the ids, not from an inventory.** The ids come from the error or the logs. Unbounded queries over tables with tens of millions of rows (`storage_object`, `file_media_object`) do not finish in a reasonable time; bounded to an id list they are index lookups.
- **One query per reference column.** Two columns in one `IN (col_a, col_b)` lose the index and scan the whole table; split them.
- The read-only replica cuts long queries: see `mem:prod-infra/grafana`.
- Draining a buffer table by hand (`audit_log`; see `mem:audit-log`): delete in bounded batches behind the consumer cursor, never by age or by an arbitrary head, one transaction per batch, with a `MATERIALIZED` CTE and `FOR UPDATE SKIP LOCKED`. The `id IN (SELECT ... LIMIT ... FOR UPDATE SKIP LOCKED)` form can delete more than its limit when PostgreSQL plans it as a nested loop. A delete returns no disk to the OS: autovacuum reuses the space and `VACUUM FULL`/`pg_repack` reclaims it. Check the `job` table to confirm the owning GC job actually runs before assuming retention is what grows the table.
- Migrations run in a transaction, so they cannot use `CREATE INDEX CONCURRENTLY`; a plain index build blocks writes for its duration. A concurrent out-of-band build must run outside a transaction and an interrupted build can leave an invalid index. `IF NOT EXISTS` checks only the name: verify the index definition and `pg_index.indisvalid` before relying on it. The runner applies **every pending step in one transaction**, so preparing one migration does not avoid the locks of the others.
- A partitioned parent cannot take `CREATE INDEX CONCURRENTLY` (`cannot create index on partitioned table ... concurrently`). Build one index per partition with `CONCURRENTLY`, then `CREATE INDEX ... ON ONLY` on the parent and `ALTER INDEX ... ATTACH PARTITION` for each child; the parent index only becomes valid when every partition is attached. Name each child with the default form PostgreSQL would generate (`<partition>_<columns>_idx`), not a hand-picked name: the migration creates the same parent index without `ONLY`, so PostgreSQL names the children that way, and a faked runbook must leave the same index names. PostgreSQL 18 also records `NOT NULL` as a named constraint whose generated name depends on the table name at creation (`file_change` in the migration, `file_change_new` in the unified runbook), which is why the runbook's parity query excludes `contype = 'n'`; a schema comparison must ignore those names.
- Prefer plain, idempotent migration SQL (`ADD COLUMN IF NOT EXISTS`, `CREATE INDEX IF NOT EXISTS`, `DROP CONSTRAINT IF EXISTS` followed by `ADD CONSTRAINT`) over in-migration `pg_catalog` shape checks, which are easy to get wrong. Out-of-band preparation must verify the actual object definition and validity: `IF NOT EXISTS` does not.
- A reference that a GC task resolves must be `DEFERRABLE INITIALLY IMMEDIATE`, never `INITIALLY DEFERRED`: the immediate check fires inside the transaction that catches the violation and retries the chunk; the deferred one fires at commit, outside the catch. A validated foreign key belongs out of band: `ADD FOREIGN KEY` runs as an `ALTER TABLE` and it scans the whole referencing table; `NOT VALID` on a partitioned table only exists since PostgreSQL 18.
- A backfill that removes a key an old reader uses must run with the old code stopped. Otherwise the old reader loses the reference and can delete a live object, and rows written in the meantime miss the backfill.
- `ADD COLUMN` takes a brief `ACCESS EXCLUSIVE` even when `IF NOT EXISTS` skips it, and `ADD FOREIGN KEY` takes `ACCESS EXCLUSIVE` on the referencing table and `SHARE ROW EXCLUSIVE` on the referenced one. Plan out-of-band work when a deployment cannot take those locks.

## See also

- Devenv composition and the ws0-only worker placement: `mem:devenv/core`.
- Storage backend resolution, dedup, bucket behavior, object lifecycle, and file-data lifecycle: `mem:backend/storage`.
- Storage operation metrics (S3 API calls, logical ops, dedup, asset requests) and the logical-bucket vs physical-target distinction: `mem:backend/storage` (Metrics section).
- Grafana (datasource ids and how to use them, main dashboard, panel conventions and gotchas): `mem:prod-infra/grafana`.
