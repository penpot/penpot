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
- Locking and revalidation for file writes during logical deletion: `mem:backend/file-write-lifecycle`.
- Deletion deadlines, current-state purge authorization and legacy compatibility: `mem:backend/deletion-lifecycle`.
- Job definitions, submission and lifecycle transaction boundaries, dispatch/recovery, user-facing jobs, and metrics: `mem:backend/jobs`.
- File import/export format compatibility, jobs, permissions and cancellation: `mem:backend/binfile`.
- Storage bucket rules, object lifecycle, deduplication, access and GC: `mem:backend/storage`.
- File persistence model, save and revision schemas, and which layer enforces their invariants: `mem:backend/file-data/model`.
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

- Before extending a lock, name the competing write and the fact it could invalidate. Check the existing transaction and constraints first. A lock on one row does not stabilize every relationship in a join. Recheck mutable paths after waiting when a concurrent move can change authorization; do not repeat checks on fixed inputs.

- Read RPC names start with `get-`. Return plain maps/vectors or raise structured `app.common.exceptions`. See the adjacent command and tests for schema and permission patterns.
- `db/get*` and `db/query` do not take column names as trailing args. To include logically deleted rows, pass `{::db/remove-deleted false}` as the single options map. For SQL membership use `ANY(?)` with `db/create-array`; a vector in the where-map is not `IN`.
- SQL migrations must work on PostgreSQL 15 even if devenv runs a newer version; for example, `SET STORAGE DEFAULT` requires PostgreSQL 16. Fresh databases do not need `uuid-ossp`: migrations use the built-in `gen_random_uuid()` and a literal zero UUID. Existing installations keep the extension, and migration 0152 replaces the legacy defaults without dropping it, so a partially migrated database can still depend on it until then; external dependencies or rollback to an older Penpot version may need it too. For shared-env SQL access or a DDL dump, see `mem:scripts/psql`.
- Define new SQL statements and fragments as private namespace vars (`def ^:private sql:…`) with English docstrings explaining intent, lock choices or constraints. Compose static fragments at namespace load. For a fixed set of alternatives, select complete queries with `case` and bind values at execution. Keep SQL out of function bodies and configuration maps.
- Share an operation through a function in its owning namespace only when the callers need the same result, predicates and locking contract. Keep its SQL private and preserve the caller's transaction and lock order. Similar queries with different authorization rules stay separate.
- A table with `deletion_protection__tgr` must be deleted through the owning GC or an explicit transaction-local opt-out; it protects cross-table cleanup that a bare `DELETE` bypasses. Call `db/disable-deletion-protection` on the current transaction connection only when the caller handles that cleanup. Tests use `th/db-force-delete`.
- Stream large reads with `db/plan` inside `db/tx-run!`: without a transaction PostgreSQL JDBC ignores fetch size. A row is a view over the result set: copy the needed values inside the reducer before buffering. Use `reduce`/`transduce`, not `sequence`; use separate transactions for chunks that must commit while the scan holds its connection.

### Review a query as an operation

Start with the call site. What may the caller conclude from a returned row, an empty result or a lock conflict? Follow the connection from the first read through the last dependent write. A function that acquires a lock on a separate transaction and returns the row cannot promise the caller that the row is still protected.

For example, `app.features.logical-deletion` keeps the following operation private to the namespace:

```clojure
(def ^:private sql:lock-files-for-cleanup
  "Share file locks in ID order to exclude restore and physical purge.
  Leave busy files for another sweep; a move cannot change independent
  expiry."
  "SELECT id FROM file WHERE id = ANY(?)
   ORDER BY id FOR SHARE SKIP LOCKED")
```

- A docstring such as “Select files by ID” misses all three decisions: which writer must wait, why the query can omit rows and why it need not lock the parent path. Put the reason beside the statement. Document the caller's obligation to hold the transaction on the function that exposes it.
- `SELECT id FROM file WHERE id = ANY(?)` may look almost identical, but it neither reserves the rows nor omits busy ones for a later sweep. Do not merge the two behind a `lock?` flag. Conversely, asset and snapshot cleanup both need the same file reservation. Share `lock-files-for-cleanup`, not a public SQL string that leaves each caller to interpret skipped rows.
- A missing row under `SKIP LOCKED` is not proof of absence. In `app.features.purge`, skipping a locked membership could falsely establish sole ownership. `sql:lock-team-members` uses `NOWAIT` so contention stops the decision. Retrying is appropriate there; a partial membership set is not.

### Before adding coordination

1. Name the invalid result and the competing statement that could produce it. Check whether a constraint already rejects it, a conditional write already excludes it, or a transaction already rolls back both effects. Inspect the affected-row count when a predicate can cease to match.
2. Identify the isolation level. A consistent snapshot answers what a reader sees; it does not reserve the rows against a competing writer. Conversely, a lock protects the rows it covers, not every relationship that informed a previous read. See `mem:backend/db-transactions` for transaction ownership and boundaries.
3. Compare a primary-key lookup with `app.features.purge/get-locked-joined-path`. Under `READ COMMITTED`, locking the profile row by ID supplies the row needed for that lookup. A joined file path can mix versions during a move. A fresh statement after locking checks that the path still agrees; a mismatch raises `SQLTransientException`. Repeating the read under a fixed snapshot would not provide the same evidence.
4. Only then add a lock or application-level mechanism. State which actor it orders, whether the other actor waits, skips or retries, and which commit releases it. Prefer one source of authority over maintaining a parallel map of database state in the worker.

## Dependencies

- Keep all `io.netty/*` modules on the single version required by `lettuce-core`. Lettuce declares some Netty modules as optional, so tools.deps skips them and the AWS SDK can pull the 4.1 HTTP codecs into Lettuce's 4.2 classpath; `backend/deps.edn` pins the missing Netty modules explicitly. A mixed Netty classpath fails at runtime (for example `NoSuchMethodError` on `DecoderException`) and the async S3 client reports closed connections before sending the request.

## Local verification

- From the repo root, use `./scripts/ci backend` for lint, tests and format. Prefer it over direct tests: `mem:backend/testing` explains the backend assert flag, workspace-specific test services, and focused runs.
- For the running backend use `mem:scripts/nrepl-eval`; starting a second backend can collide with the existing process. For test design and output discipline see `mem:testing`.
- For fixture data and the interactive backend REPL, see `docs/technical-guide/developer/backend.md`.
