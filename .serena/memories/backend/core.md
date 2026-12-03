# Backend Architecture and Workflow

JVM Clojure backend. Start in `app.main` for Integrant wiring, `app.rpc.commands` for RPC, `app.http` for HTTP, and `app.config` for environment defaults and feature flags.

## Focused memories

- RPC wrapper order, HTTP middleware and session identity: `mem:backend/http-rpc`.
- Environment coercion and PostgreSQL driver settings: `mem:backend/config`.
- Local and remote media processing, upload validation and SVG handling: `mem:backend/media`.
- Metric recording, HTTP and JVM sampling, and log-derived counters: `mem:backend/metrics`.
- Transaction ownership, after-commit callbacks and advisory locks: `mem:backend/db-transactions`.
- RPC concurrency limit declarations, acquisition order and queue diagnosis: `mem:backend/rpc-concurrency`.
- Injected component schemas and startup assertion failures: `mem:backend/integrant-schemas`.
- Read-time migrations, fragments and snapshots: `mem:backend/file-data/reads-and-versions`. Partial save and failure handling: `mem:backend/file-data/save`.
- Job definitions, submission and lifecycle transaction boundaries, dispatch/recovery, user-facing jobs, and metrics: `mem:backend/jobs`.
- File import/export format compatibility, jobs, permissions and cancellation: `mem:backend/binfile`.
- Storage bucket rules, object lifecycle, deduplication, access and GC: `mem:backend/storage`.
- File-data blob references, offload and partition-aware lookups: `mem:backend/file-data-storage`.
- Graph projection parity, debug sessions, access and native resource ownership: `mem:backend/graph-experiment`.
- Session lifetime, token `:exp` and session GC: `mem:backend/session-expiration`.
- Personal and MCP token authentication: `mem:backend/auth-tokens`. Resource, share-link and invitation permissions: `mem:backend/permissions`.
- LDAP identity, SSO redirects and invitation-based registration: `mem:backend/auth-sso`.
- WebSocket connection ownership and revocation: `mem:backend/websocket-subscriptions`.
- Audit event attribution, fan-out and privacy: `mem:audit-log`; cursor ordering, archival and retention: `mem:backend/audit-consumers`.
- Service layout, task queues versus Pub/Sub, and horizontal scaling: `mem:prod-infra/core`.
- Public URLs and base subpaths: `mem:common/uri`.

## RPC and DB conventions

- Read RPC names start with `get-`. Return plain maps/vectors or raise structured `app.common.exceptions`. See the adjacent command and tests for schema and permission patterns.
- `db/get*` and `db/query` do not take column names as trailing args. To include logically deleted rows, pass `{::db/remove-deleted false}` as the single options map. For SQL membership use `ANY(?)` with `db/create-array`; a vector in the where-map is not `IN`.
- SQL migrations must work on PostgreSQL 15 even if devenv runs a newer version; for example, `SET STORAGE DEFAULT` requires PostgreSQL 16. For shared-env SQL access or a DDL dump, see `mem:scripts/psql`.
- A table with `deletion_protection__tgr` must be deleted through the owning GC or an explicit transaction-local opt-out; it protects cross-table cleanup that a bare `DELETE` bypasses. Tests use `th/db-force-delete`.
- Stream large reads with `db/plan` inside `db/tx-run!`: without a transaction PostgreSQL JDBC ignores fetch size. A row is a view over the result set: copy the needed values inside the reducer before buffering. Use `reduce`/`transduce`, not `sequence`; use separate transactions for chunks that must commit while the scan holds its connection.

## The exporter queue (external consumer)

- The `:exporter` queue is consumed by the separate Node worker, not a backend runner; see `mem:exporter/core`. `app.rpc.management.jobs` authenticates it with `X-Shared-Key: exporter <key>`; an explicit exporter key takes precedence over the master-derived key, which uses the `exporter` salt. The worker also sends `X-Penpot-Tenant`: middleware rejects a mismatch with the backend's configured tenant, while a missing header remains compatible with existing callers. This header detects configuration errors, not a security boundary; job operations use the backend's tenant.
- Management supports claim, progress, an exporter service session, completion and failure. Claim requires the exact `scheduled-at` from the queue and returns decoded job params. Progress includes the configured tenant in its heartbeat write. Only a running `export-assets` job on the exporter queue can obtain a service session; the requester must still be active and unblocked. Multipart completion validates the upload path, media type and size after the parser writes a temporary file, before using or storing the artifact. Session cleanup after settlement is best effort and can close only the exporter session linked to that job. See `app.rpc.management.jobs` for terminal and missing-row responses.
- `create-export-assets-job` checks file access, page and object existence, and the requesting session's SSO before submission. Membership takes precedence over a supplied share; when access relies on a share, the page must be included in it. Its closed public params cannot supply the optional server-owned `:public-uri` stored for a trusted origin. The export-assets decoder discards legacy `:scope` before decoding, including on claim, runner and terminal-hook paths; old rows are not rewritten.
- The authenticated exporter service session can read only render page and file-scoped font RPCs and file-media assets without rechecking the requester's membership, share or SSO. It reads current content, including when those grants later change; old jobs may predate the initial SSO check. The browser uses its session cookie and WASM uses Bearer for RPC and the cookie for assets. Design content can trigger the allowed reads; do not treat the job ID as a resource authorization scope.

## The wake-up contract of a worker queue (public surface)

What an out-of-JVM process needs to learn about work WITHOUT reading the
dispatcher's guts. Verified against `app.worker/queue-key`,
`encode-payload` (`app.worker.dispatcher`) and the runner's local
`decode-payload`; a change there is a change of this contract.

- The key: `penpot.worker.queue:<tenant>:<queue>` (`app.worker/queue-key`).
  `job.queue` stores the bare name, so the prefix is composed at use. The
  tenant prefix keeps instances sharing one Redis from handing each other
  jobs.
- The payload: a JSON array of exactly two items, `["<job-id>",
  "<scheduled-at>"]`, the instant formatted by `ct/format-inst`. Fewer
  than two is not a payload; the runner's decoder reads exactly those
  two and drops and logs anything it cannot parse as uuid + instant.
- Dispatcher order: the rows are marked `scheduled` FIRST, pushed LAST
  (RPUSH). A crash between the two leaves `scheduled` rows that the abort
  sweep terminates (grace 5 min, cap 24 h, `LLEN` only inside the grace).
  The reverse order could leave a duplicate payload. A consumer must never
  rely on a lost payload being re-dispatched.
- The `scheduled-at` in the payload must be handed back AS-IS on `claim-job`:
  the claim demands an exact match and answers `{:action :skip :status ...}`
  for a stale payload. That is what makes a claim idempotent and what turns
  the queue into a mere notification: a pop that is not confirmed by a claim
  is not work.
- The queue is not the truth: the management API is (`claim-job`,
  `report-job-progress`, `complete-job`, `fail-job` in
  `app/rpc/management/jobs.clj`), shared-key authenticated by the route
  resolver. Everything a consumer decides about a job goes through it.
- The queue has NO owner: anyone with Redis access can BLPOP it. Operational
  rule that follows: do NOT wire a JVM runner for a queue an external
  process consumes — the dispatcher hands each payload to whoever pops, so
  both would start taking the same jobs.
- Cancellation travels the beats: `report-job-progress` answers
  `{:action :skip}` once the row stopped being active — the only signal that
  distinguishes "cancelled" from "network down". Same mechanism as the
  internal `heartbeat` `:interrupt` (see `mem:backend/jobs`); do not
  build a second channel.
- Not part of this contract: `app.jobs/request`/`reply` (the ephemeral lane;
  in retirement, `P1/F5/T16`). A comment in `app/jobs.clj` (2026-09-17) saying
  that lane "waits for a producer" predates that decision and must not guide
  anything here.

For worker dispatch, cron, retry semantics (`ex/raise :type ::wrk/retry` with `:delay`/`:strategy`), deduplication, job events, and queue internals: `mem:backend/jobs` and `mem:prod-infra/core`.

## Local verification
