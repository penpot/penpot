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
- File persistence model, save and revision schemas, and which layer enforces their invariants: `mem:backend/file-data/model`.
- File-data blob references, offload and partition-aware lookups: `mem:backend/file-data-storage`.
- Graph projection parity, debug sessions, access and native resource ownership: `mem:backend/graph-experiment`.
- Session lifetime, token `:exp` and session GC: `mem:backend/session-expiration`.
- Personal and MCP token authentication: `mem:backend/auth-tokens`. Resource, share-link and invitation permissions: `mem:backend/permissions`.
- Admin API session authorization, delegated permissions, and mixed-version token isolation: `mem:backend/admin-api`.
- LDAP identity, SSO redirects and invitation-based registration: `mem:backend/auth-sso`.
- WebSocket connection ownership and revocation: `mem:backend/websocket-subscriptions`.
- Audit event attribution, fan-out and privacy: `mem:audit-log`; cursor ordering, archival and retention: `mem:backend/audit-consumers`.
- Service layout, task queues versus Pub/Sub, and horizontal scaling: `mem:prod-infra/core`.
- Public URLs and base subpaths: `mem:common/uri`.

## RPC and DB conventions

- Read RPC names start with `get-`. Return plain maps/vectors or raise structured `app.common.exceptions`. See the adjacent command and tests for schema and permission patterns.
- `db/get*` and `db/query` do not take column names as trailing args. To include logically deleted rows, pass `{::db/remove-deleted false}` as the single options map. For SQL membership use `ANY(?)` with `db/create-array`; a vector in the where-map is not `IN`.
- SQL migrations must work on PostgreSQL 15 even if devenv runs a newer version; for example, `SET STORAGE DEFAULT` requires PostgreSQL 16. Fresh databases do not need `uuid-ossp`: migrations use the built-in `gen_random_uuid()` and a literal zero UUID. Existing installations keep the extension, and migration 0152 replaces the legacy defaults without dropping it, so a partially migrated database can still depend on it until then; external dependencies or rollback to an older Penpot version may need it too. For shared-env SQL access or a DDL dump, see `mem:scripts/psql`.
- A table with `deletion_protection__tgr` must be deleted through the owning GC or an explicit transaction-local opt-out; it protects cross-table cleanup that a bare `DELETE` bypasses. Tests use `th/db-force-delete`.
- Stream large reads with `db/plan` inside `db/tx-run!`: without a transaction PostgreSQL JDBC ignores fetch size. A row is a view over the result set: copy the needed values inside the reducer before buffering. Use `reduce`/`transduce`, not `sequence`; use separate transactions for chunks that must commit while the scan holds its connection.

## Dependencies

- Keep all `io.netty/*` modules on the single version required by `lettuce-core`. Lettuce declares some Netty modules as optional, so tools.deps skips them and the AWS SDK can pull the 4.1 HTTP codecs into Lettuce's 4.2 classpath; `backend/deps.edn` pins the missing Netty modules explicitly. A mixed Netty classpath fails at runtime (for example `NoSuchMethodError` on `DecoderException`) and the async S3 client reports closed connections before sending the request.

## Local verification

- From the repo root, use `./scripts/ci backend` for lint, tests and format. Prefer it over direct tests: `mem:backend/testing` explains the backend assert flag, workspace-specific test services, and focused runs.
- For the running backend use `mem:scripts/nrepl-eval`; starting a second backend can collide with the existing process. For test design and output discipline see `mem:testing`.
- For fixture data and the interactive backend REPL, see `docs/technical-guide/developer/backend.md`.
