# Devenv startup and configuration

Compose-based dev environment under `docker/devenv/`, driven by `manage.sh`. Parallel instances share PostgreSQL, RustFS and Valkey; each has its own `main` container, source checkout and tmux session. The main database (`penpot`) and S3 bucket (`penpot`) are shared. Each workspace has a backend test database on the shared PostgreSQL cluster; runtime Valkey DB is N and test DB is `6+N`, while Pub/Sub is not isolated by DB number. Backend tests can instead use managed disposable PostgreSQL clusters; see `mem:backend/testing`.

## Compose project layout

- `penpotdev-infra`: shared `postgres`, `rustfs`, `valkey`, `mailer`, `ldap`. File: `docker-compose.infra.yml`.
- `penpotdev-wsN` (N=0,1,…): per-instance `main` only. File: `docker-compose.main.yml`. ws0 (a.k.a. `main`) binds `$PWD`; ws1+ bind clones at `${PENPOT_WORKSPACES_DIR}/wsN/` (default `${XDG_DATA_HOME:-~/.local/share}/penpot-devenv/workspaces/`, or the former `~/.penpot/penpot_workspaces/` when it already exists), maintained by the developer.
- Optional overlay `docker-compose.opencode.yml`: added by `instance-compose` as an extra `-f` only when `PENPOT_OPENCODE_CONFIG_DIR` is set (i.e. `run-devenv --opencode-config-dir DIR` ran in this process). Bind-mounts the host dir at `/home/penpot/.config/opencode` (`:z`). Flag-only, per-call; not read from ambient env. Parser `parse-opencode-config-dir` absolutizes (`~`, realpath) because compose resolves relative bind sources against the compose file's dir. Only instances brought up with the flag get the mount.
- `run-devenv --workdir DIR` selects an alternative ws0 mode: invoke from the existing `DIR/penpot` checkout; reject explicit `--ws` (including 0) and `--sync`. Mount DIR read-write at `/home/penpot/workdir` and its `penpot` at `/home/penpot/penpot`; both paths expose the same checkout. Sibling files are writable subject to host permissions; this is not an isolation boundary. The active checkout must have a `.git` directory inside DIR; linked Git worktrees with a `.git` file are rejected, and symlink targets outside the mount may be inaccessible. No repository copying or syncing; normal mode remains unchanged.
- Workdir mode shares ws0 project, ports, test DB and user volume, so it cannot run alongside normal ws0. Existing ws0 lifecycle commands apply; changing mounts requires restarting. `--agentic` is optional; when enabled, preflight and MCP generation use the active checkout, and explicit Git identity flags override its effective host Git config. Serena starts on `penpot`; siblings are not automatically registered as projects.
- `start-coding-agent` discovers a running workdir ws0's active host checkout from container mounts, not its caller's directory. The workdir overlay sets `com.penpot.devenv.workdir=true` on the container; a marked container without its workdir mount, or missing, ambiguous or inaccessible mount data, fails rather than selecting another checkout. Normal ws0 and ws1+ launcher behavior remains unchanged.
- All projects join external network `penpot_shared`. Created idempotently by `ensure-devenv-network`, never removed by lifecycle commands.

## Source-of-truth files

- `docker/devenv/defaults.env`: ws0 baseline — container/volume names, runtime env, published host ports, tmux defaults. `manage.sh` aborts if unreadable.
- `instance-env-overrides` computes per-workspace overrides (container/volume names, host ports offset `10000·N`, `PENPOT_PUBLIC_URI`, `PENPOT_REDIS_URI`, `PENPOT_TEST_DATABASE_URI`, `PENPOT_TEST_REDIS_URI`) for every workspace and `instance-compose` injects them at compose time. The test DB is `penpot_test` on ws0 and `penpot_test_wsN` on wsN; `ensure-instance-test-database` creates it if absent when starting a workspace, and backend migrations run on first use.
- `backend/scripts/_env`: backend-internal only — secret keys, `PENPOT_FLAGS` (with `enable-backend-worker` gated on `PENPOT_BACKEND_WORKER`), `JAVA_OPTS`, `setup_s3_bucket()`. It also enables `enable-gc-pause-metrics` for local GC pause diagnostics. Never duplicates `defaults.env`.
- Frontend admin-console is off and demo users are on by default in devenv: `docker-compose.main.yml` sets `PENPOT_DEVENV=true`, which makes `app.config` (`goog-define devenv-mode`) prepend `disable-admin-console` and `enable-demo-users` ahead of the user `config.js` flags; flags parse in order and user flags win, so `enable-admin-console` or `disable-demo-users` in `frontend/resources/public/js/config.js` overrides these defaults. Outside devenv (prod builds) the defaults are unset, so admin-console stays on and demo users stay off, matching `flags/default`. The backend `_env` also adds `disable-admin-console` and `enable-demo-users`, and keeps `enable-nexus` commented out, so both cursor consumers are off in devenv: `cf/audit-persist?` is false and no full audit rows are written (telemetry is disabled there too). Uncomment `enable-nexus` in `_env` when integration testing the consumer.
- Compose files use pure `${VAR}` substitution; missing var = compose fails.

## Invariants

- `infra-compose` / `instance-compose` wrap `docker compose` with `env -i`, then re-inject what compose needs. Stripping is required because `defaults.env` is sourced into manage.sh's shell at startup (stale values would leak); workspace overrides are deliberately re-injected as shell env vars precisely because Compose gives shell precedence over `--env-file`.
- Volume names pinned via `name:` (PENPOT_*_VOLUME), decoupled from the compose project name. Replacement services use new volumes and leave old volumes untouched. PostgreSQL 18 mounts `penpotdev_postgres_data_pg18` at `/var/lib/postgresql`; the old PG16 volume is not migrated automatically.
- All workspaces connect to the shared infra service at `valkey`; database numbers separate keys but not Pub/Sub channels. The image also installs `valkey-server` for per-run private backend tests via `scripts/run-isolated`; this server is not started automatically. The image includes `openssh-client` for SSH commands.
- No cross-project `depends_on`. `manage.sh ensure-infra-up` uses Compose `--wait`; PostgreSQL, RustFS, and Mailpit expose healthchecks. PostgreSQL checks TCP so its temporary init server cannot report ready.
- `JAVA_OPTS` in `manage.sh` is shadowed inside the container by `_env`. The `-e JAVA_OPTS=...` flag only matters for processes that don't source `_env`.
- Devenv HTTPS is served by Caddy from `files/selfsigned.crt` and `files/selfsigned.key`; these tracked artifacts are public, development-only credentials, never production secrets. Regenerate together as a self-signed RSA-2048/SHA-256 certificate with `CA:FALSE`, `keyUsage=digitalSignature,keyEncipherment`, `extendedKeyUsage=serverAuth`, SAN `DNS:localhost,IP:127.0.0.1`, and a 10-year validity; for widest TLS client compatibility do not switch to Ed25519. The OpenSSL `req -x509 -newkey rsa:2048 -sha256 -nodes -days 3650` command must include those extensions and keep the existing subject (`/C=US/ST=Local/L=Local/O=Local/OU=Dev/CN=localhost`).
- opencode is not part of the devenv image. `scripts/setup-opencode` installs the `@opencode/cli` global pnpm package into the penpot user's `$PNPM_HOME` (`/home/penpot/.local/share/pnpm`, inside the user-data volume, so it survives a container re-creation); nothing pins the version in the repo, it tracks the `latest` dist-tag at install time. pnpm 12 puts the global packages in `$PNPM_HOME/global` and the bin dir in `$PNPM_HOME/bin`, and aborts with `ERR_PNPM_GLOBAL_BIN_DIR_NOT_IN_PATH` unless that bin dir is on `PATH`; `files/bashrc` and the script both add it. The script exports `PNPM_HOME` itself because non-interactive shells never read `~/.bashrc`.
- `files/entrypoint.sh` chowns penpot's whole `~/.local` and `~/.cache` on every start, because `EXTERNAL_UID` remaps penpot's UID to the host user and build-time ownership then stops matching. That covers pnpm's global dir, store, `package-manager-store` and metadata cache, plus opencode's own state; without it, global installs and pnpm's `packageManager` auto-download fail on permissions. The dotfiles copied from `/root` (`.bashrc`, `.vimrc`, `.tmux.conf`) are chowned in the same pass. `~/.config` stays out on purpose (the opencode overlay bind-mounts a host directory inside it) and so does `/home/penpot` itself, which holds the repo bind mount.

## Worker policy

`_env` enables `enable-backend-worker` by default unless `PENPOT_BACKEND_WORKER=false`; the current Compose configuration does not set it to false for ws1+, so every workspace runs workers by default. Workers are fire-and-forget from the RPC's point of view: `jobs/submit` inserts a row into the shared Postgres `job` table and returns. A job with an owner profile publishes `:job-event` on that profile's msgbus topic after the commit; workspaces share Valkey Pub/Sub even with distinct DB numbers. Cron deduplication across instances is best-effort; see `mem:prod-infra/core`.

Each workspace can be started/stopped independently. Stopping ws1+ leaves shared infra running even when it is the last instance; stopping ws0 also stops infra if no ws1+ is running. `--all` stops all instances and infra.

## Port layout

Container-internal ports fixed; host side offset `10000·N`.

| ws0 | ws1 | wsN | container | role |
|---|---|---|---|---|
| 3449 | 13449 | 3449+10000·N | 3449 | public HTTPS (Caddy; `/mcp/ws` same-origin) |
| 3449/udp | 13449/udp | … | 3449/udp | HTTP/3 |
| 4401 | 14401 | … | 4401 | MCP HTTP stream |
| 4403 | 14403 | … | 4403 | MCP REPL |
| 14181 | 24181 | … | 14281 | Serena MCP |
| 14182 | 24182 | … | 24282 | Serena dashboard |
| 14280 | 24280 | … | 4096 | OpenCode standalone server |
| 14180 | 24180 | … | 49374 | OpenCode shared background service |

OpenCode ports bind to host loopback; publishing them does not start a server. Each server serves both the web UI and the API. For the standalone server run `opencode serve --hostname 0.0.0.0 --port 4096`; for the shared service set `opencode service set hostname 0.0.0.0` and `opencode service set port 49374`, then `opencode service start`. These service settings stop the running service when changed. Use OpenCode authentication and keep the generated or configured password private; listening on all container interfaces also exposes the server to peers on the Docker network. The published shared-service port differs from the container port, so change a pairing URL's host and port to `localhost:14180` (or the workspace's offset port).

Frontend dev, backend API, exporter, REPLs, plugin dev and MCP inspector/WebSocket run in-process or same-origin via Caddy/nginx; Storybook is also published. Infra publishes RustFS S3 API 9000, RustFS console 9001, and Mailpit UI 1080 on loopback; ldap 10389/10636 remains a singleton without offsets. Mailpit stores its SQLite database in `penpotdev_mailpit_data`.

## Tmux + MCP routing

`docker/devenv/files/start-tmux.sh` is session-level idempotent. Reads `PENPOT_TMUX_ATTACH`. If the session exists it attaches or exits; otherwise creates 4 base windows (frontend watch / storybook / exporter / backend) plus `mcp` (when `enable-mcp` in `PENPOT_FLAGS`) and `serena` (when `SERENA_ENABLED=true`). `run-devenv --agentic` sets both env vars; without `--agentic` it starts the base windows. To switch an existing non-agentic session to agentic, `stop-devenv` then `run-devenv --agentic` — the conditional windows are only added at session create time.

MCP plugin routing is same-origin: frontend uses `<public-uri>/mcp/ws`, per-instance nginx proxies to MCP port 4401 in-container. For the plugin↔MCP server wiring (how the browser plugin discovers the URL, the in-memory connection registry, why DB-mediated routing isn't needed), see `mem:mcp/core`.

## Workspace orchestration (ws1+)

Workspace directories are user-maintained at `${PENPOT_WORKSPACES_DIR}/wsN`. `run-devenv --agentic --ws i` syncs only when `--sync` is passed, with one exception: if the workspace directory is missing on first use, sync runs implicitly to seed it.

`sync-workspace wsN`:
1. `assert-clean-git-state` — refuses on `.git/{rebase-apply,rebase-merge,MERGE_HEAD,CHERRY_PICK_HEAD,index.lock}`. No `--sync-force` escape.
2. `rsync -a --delete $PWD/.git/ $workspace/.git/`.
3. `git ls-files -z --cached --others --exclude-standard` → `rsync --files-from` (Git is the authority on tracked files; rsync's gitignore filter would drop committed files under gitignored parents like `.clj-kondo/config.edn`).
4. Initial-only copy of `frontend/resources/public/js/config.js` (gitignored, but agentic mode needs it). After the first sync the workspace's copy belongs to the developer — subsequent syncs leave it alone.
5. `git switch -C "wsN/<current-branch>"` inside the workspace.

No `--delete` on the working-tree pass: gitignored caches in the workspace survive. Workspace dir + named volumes survive `compose down`.

## CLI surface

- `run-devenv [--agentic] [--ws N] [--sync] [--attach] [--serena-context CTX] [--opencode-config-dir DIR] [--workdir DIR]`: bring one instance up; N is a non-negative integer within the configured limit, default 0. `--workdir` is incompatible with explicit `--ws` and `--sync`. `--agentic` enables MCP and Serena; `--attach` attaches after startup. Errors out if the target is already running. `--sync` is rejected on ws0; on ws1+ it is optional (forced only when the workspace dir does not exist yet). Optional mounts apply at container creation.
- `stop-devenv [--ws N] [--all]`: stop instances. Flags mutually exclusive. `--ws N` for N>=1 stops just that workspace and leaves infra running. `--ws 0` or no flag stops ws0; shared infra stops only if no ws1+ instances remain. `--all` stops every ws highest-first then ws0, then infra.
- `attach-devenv [--ws N]`: pure attach. Fails fast if instance/session missing.
- `log-devenv [--ws N]`: tail a workspace's Compose logs. `drop-devenv` follows the stop CLI and never removes volumes.
- `select-worktree NAME` (inside the container): switch the checkout that supplies Nginx static files without switching the backend. Git metadata and path checks gate selection, not frontend build artifacts; compile after selection if needed.

`exporter/scripts/run` and `wait-and-start.sh` source `backend/scripts/_env` then `_env.local` if present.

## Image and dependency pins

Two Dockerfile trees, both multi-arch (`linux/amd64,linux/arm64`): `docker/devenv` (dev) and `docker/images` + `docker/imagemagick` (prod).

- The devenv image installs Debian's `python3-yaml` package, providing PyYAML to the system Python.
- The PostgreSQL package install temporarily blocks service starts with `policy-rc.d`, disables automatic cluster creation, disables the SysV service and masks `postgresql.service` with a systemd symlink to `/dev/null`. The build checks that no cluster exists. Do not call `deb-systemd-helper` directly: Debian requires its dpkg maintainer-script context.
- Hand-pinned versions, one source each:
  - `docker/devenv/Dockerfile`: `NODE_VERSION` (+ per-arch `NODE_SHA256`), `PNPM_VERSION` (+ `PNPM_SHA256`), `CADDY_VERSION`, `CLOJURE_VERSION`, Zulu JDK URL + `ESUM`, `RUSTUP_VERSION`/`RUST_VERSION`/`EMSCRIPTEN_VERSION`, `CLJKONDO_VERSION`, `BABASHKA_VERSION`, `CLJFMT_VERSION`, `PIXI_VERSION`, `GITHUB_CLI_VERSION`, `AWS_CLI_VERSION` (+ `BINARY_SHA256`), `UV_VERSION`, `SERENA_VERSION`, PostgreSQL server and client packages 16 and 18, and the `penpotapp/imagemagick:<tag>` `COPY --from`.
  - `docker/images/Dockerfile.backend`: Zulu JDK URL + `ESUM`. The `jlink` `--add-modules` list must keep `jdk.management` (`mem:backend/subtleties`).
  - `docker/images/Dockerfile.{exporter,mcp,media-processor}`: `ARG PNPM_VERSION` (+ arch SHAs, same values as devenv).
- Node and pnpm must agree in five places: `.nvmrc`, the devenv tarball pin, the two `plugins-deploy-*` workflows that set `runtime: node@<version>`, and the four Dockerfile pins. pnpm procedure: `mem:workflow/updating-pnpm`.
- `dhi.io` base images are pinned `tag@sha256:<index digest>`; Renovate moves them (`penpot-renovate[bot]`, commits titled `:arrow_up: Update DHI base images`). Tag and digest move together: a new tag with the old digest still pulls the old image, and the digest must be the multi-arch index, not a per-platform one.
- Every hand-pinned checksum is per architecture; one wrong value breaks half of the multi-arch build.
- `SERENA_UPDATE_VERSION` in `docker-compose.main.yml` must never be lower than the Dockerfile's `SERENA_VERSION`. Any value makes `start-tmux.sh` install that Serena release on start, overriding the version baked into the image; a stale value silently downgrades Serena (it once replaced 1.7.0 with 1.6.1). If the image already has that version the install is an offline no-op; otherwise it downloads on every start (`run-devenv` recreates the container) and, offline, fails after ~25s and keeps the image version. Bump both together; empty means use the image version.
- Infra images live in `docker-compose.infra.yml`: `rustfs/rustfs` (owns the S3 data volume), `axllent/mailpit` (SQLite in a volume), `valkey/valkey`, `postgres:18.7`, `rroemhild/test-openldap`. Keep the volume names stable when bumping them; replacement services get new volumes and leave the old data untouched.
- Build locally: `docker build -f docker/devenv/Dockerfile docker/devenv/` and `cd docker/images && ./build.sh <image> --local`. CI: `build-docker-devenv.yml`, `build-docker.yml`.
