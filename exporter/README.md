# Exporter

Node process that renders shapes, frames and files to bitmap, SVG and PDF. It
is a **consumer**: it polls the backend's `:exporter` job queue on Redis and
drives each export through the backend's management API — claim, report the
milestones, and settle (`complete-job` multipart with the artifact, or
`fail-job` on error). There is no HTTP surface of its own and nothing is
persisted on this side: the row of the job, its cancel button and its result
all live in the backend.

## How a job runs

1. The backend dispatcher pushes `[job-id, scheduled-at]` (JSON) into
   `penpot.worker.queue:<tenant>:exporter`.
2. One of the `K` pollers pops it and owns that connection for the whole run:
   the blocking pop is both the semaphore of the slot and the backpressure, so
   the process never runs more exports than pollers. `K` is
   `PENPOT_EXPORTER_WORKER_CONCURRENCY` (default 2, and the browser and wasm
   pools size themselves to the same figure).
3. The poller claims the job over the management API and, on `:run`, creates an exporter service session (`create-job-session`). The browser and WASM use it for render reads; it does not act as an interactive session of the job requester. The backend checks the requester's access and SSO when the job is created, and the service reads current content without repeating those checks.
4. The milestones are reported as beats (`:preparing`, `:rendering`, `:packaging`, with the `objects` and `pages` counters). During preparation and rendering, a watchdog schedules a repeat of the latest milestone every second; reports are serialized and network delays can postpone them. The watchdog stops before artifact upload, so it does not report beats during upload.
5. It settles with `complete-job` (the artifact rides multipart) or `fail-job`. The backend attempts to close the linked service session after settlement; if cleanup fails, session GC removes it later. A worker that cannot reach the backend leaves the row to the backend's lease sweep.

## Cancellation

A cancellation reaches the worker through the beats: a `skip` answer means the row is terminal, so the runner stops between units of work; mid-Skia cancellation terminates the leased render worker. The row may have been cancelled, aborted or settled elsewhere. Detection is not guaranteed within one second, and beats stop before upload.

On SIGTERM or SIGINT, shutdown gives worker draining, pool shutdown and management-client close one 30-second budget. At the deadline it requests forced cleanup, including Redis disconnection and worker termination. Cleanup of Chromium and other external processes is best effort: it does not guarantee confirmation that every descendant has exited. A blocked Node event loop can delay the deadline.

## Running it

Local (devenv): `./scripts/setup` once (installs deps + Playwright
chromium), then `pnpm run watch` in one pane (builds render-wasm and
recompiles on change) and `pnpm run start:dev` in another (loads the
backend dev env and runs `target/app.js`). Code changes arrive through
shadow hot-reload: `on-before-load` halts the running system and
`on-after-load` reboots it in the same process. The tmux `exporter`
window does the same split (`./scripts/watch` +
`./scripts/wait-and-start.sh`).

`pnpm run start` runs the compiled `target/app.js` with the env as-is
(the same `node target/app.js` the container image uses as `CMD`). The
release bundle is `./scripts/build <version>` (wasm + shadow release +
version stamp + generated `setup`); `./manage.sh build-exporter-bundle`
packs it for the image.

## Configuration

The exporter and backend must use the same `PENPOT_TENANT`. The exporter sends it separately from the service key so the backend can detect a configuration mismatch. This check is not a security boundary; the shared key authenticates the exporter service.

| Variable                                 | Default | Description                                        |
|------------------------------------------|---------|----------------------------------------------------|
| `PENPOT_PUBLIC_URI`                      | `http://localhost:3449` | Public base used for generated render links |
| `PENPOT_INTERNAL_URI`                    | `PENPOT_PUBLIC_URI` | Reachable base for render reads and the backend management API |
| `PENPOT_REDIS_URI`                       | `redis://redis/0` | The queue and the rest of redis           |
| `PENPOT_TENANT`                          | `default` | Queue prefix (workspace name in devenv); lowercased on read |
| `PENPOT_TEMPDIR`                         | `/tmp/penpot` | Temp area owned by the tmpdir service          |
| `PENPOT_SECRET_KEY` / `PENPOT_SECRET_KEY_FILE` | — | Master key source used to derive the service key when no exporter key is set |
| `PENPOT_EXPORTER_SHARED_KEY` / `PENPOT_EXPORTER_SHARED_KEY_FILE` | — | Explicit service key, which must match the backend |
| `PENPOT_EXPORTER_JOB_TTL`                | `3600`  | Minimum age of leftover temp entries removed at startup, in seconds |
| `PENPOT_EXPORTER_WORKER_CONCURRENCY`     | `2`     | `K`: pollers, running exports, pool sizes          |
| `PENPOT_WASM_WORKER_POOL_MIN`            | `1`     | Render workers kept warm; clamped to the max       |
| `PENPOT_WASM_WORKER_IDLE_TIMEOUT`        | `300`   | How long an idle pooled worker is kept before eviction, in seconds |
| `PENPOT_WASM_WORKER_IMAGE_CACHE_SIZE`    | `134217728` | Per-worker image cache budget, in bytes        |

Each exporter process must use an exclusive `PENPOT_TEMPDIR`; sharing the directory between running processes is not supported. At startup, the exporter removes managed temp entries older than `PENPOT_EXPORTER_JOB_TTL`, except entries still owned by active jobs in the same process. It does not run this sweep periodically, so a recent leftover can remain until another startup. Each job has its own directory, which is removed when the job releases its temp files. A render that has not finished retains its directory; after a process exit, a later startup removes it only when it exceeds the TTL.

The exporter needs either a valid explicit service key or a master key source, not both. A present direct service key takes precedence over its file and the master, even if blank; a blank direct service key makes the exporter fail to start. A nonempty service key file path takes precedence over the master; an invalid selected file fails startup. An empty service key file path is treated as unset. For either key, a direct value takes precedence over its file. Selected key files must be readable regular files of at most 4096 bytes; whitespace and the BOM are removed from their contents, which must not then be empty. See the [configuration guide](../docs/technical-guide/configuration.md#service-shared-keys) for backend key behavior.

### Artifact upload limits

The backend's `PENPOT_EXPORTER_MAX_RESULT_SIZE` limits the artifact itself and defaults to 350 MiB (367001600 bytes). The backend checks the artifact path, type and size after its multipart parser has written the upload to a temporary file. Separately, `PENPOT_HTTP_SERVER_MAX_BODY_SIZE` limits the entire request body and defaults to 350 MiB in the backend. Multipart boundaries, headers and fields need variable extra space, so an artifact of 350 MiB cannot fit with both defaults.

Configure the body limit with enough overhead at the backend and at every proxy actually traversed by the exporter upload. The image nginx uses `PENPOT_HTTP_SERVER_MAX_BODY_SIZE`, defaulting to 350 MiB; devenv nginx instead fixes its limit at `300M`. Neither limit applies to a proxy the upload bypasses.

## Inspecting the backend

Nothing about a job is stored here. The public `get-job` RPC returns only the caller's job summary and, when present, its result or public error; it does not return the full row, progress or event history. Progress arrives over the websocket.
