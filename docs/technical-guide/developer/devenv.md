---
title: 3.03. Dev environment
desc: Dive into Penpot's development environment. Learn about self-hosting, configuration, developer tools, architecture, and more. See the Penpot Technical Guide!
---

# Development environment

## System requirements

You need to have <code class="language-bash">docker</code> and <code class="language-bash">docker-compose V2</code> installed on your system
in order to correctly set up the development environment.

You can [look here][1] for complete instructions.

[1]: /technical-guide/getting-started/docker


Optionally, to improve performance, you can also increase the maximum number of
user files able to be watched for changes with inotify:

```bash
echo fs.inotify.max_user_watches=524288 | sudo tee -a /etc/sysctl.conf && sudo sysctl -p
```


## Getting Started

**The interactive development environment requires some familiarity of [tmux](https://github.com/tmux/tmux/wiki).**

To start it, clone penpot repository, and execute:

```bash
./manage.sh pull-devenv
./manage.sh run-devenv
```

This will do the following:

1. Pull the latest devenv image from dockerhub.
2. Start all the containers in the background.
3. Create a detached tmux session in the **devenv** container.
4. The tmux session automatically starts all the necessary services.

To attach immediately, add `--attach` to `run-devenv`. To work with several repositories in one directory, see [Workdir mode](#workdir-mode).

This is an incomplete list of devenv related subcommands found on
manage.sh script:

```bash
./manage.sh build-devenv                    # builds the local devenv docker image
./manage.sh run-devenv --attach             # bring up main devenv instance and attach to its tmux session
./manage.sh run-devenv --agentic --attach   # bring up main devenv instance in agentic mode and attach tmux
./manage.sh attach-devenv                   # re-attaches to the tmux session of a running instance
./manage.sh stop-devenv                     # stops ws0; add --all to stop all instances and infra
./manage.sh drop-devenv                     # removes containers (data volumes preserved)
```

### Agentic Mode

The `--agentic` flag enables additional features for AI-assisted development.
See the dedicated section [Agentic Dev Environment](../agentic-devenv/) for details.

### Parallel workspaces

The devenv runs as separate compose projects:
  * shared infra (`penpotdev-infra`: Postgres, RustFS, Valkey, mailer, LDAP)
  * `penpotdev-wsN` project per runtime instance.
     - `ws0` (a.k.a. `main`) is the current state of your repo;
     - `ws1` and up are clones that you maintain explicitly under `${PENPOT_WORKSPACES_DIR}/wsN/`
       (default `${XDG_DATA_HOME:-~/.local/share}/penpot-devenv/workspaces/`, or
       `~/.penpot/penpot_workspaces/` when that directory already exists). You
       can explicitly sync them with the `--sync` flag (automatic on first start).

Each call to `run-devenv` brings up one instance. Workspaces are independent
and can be started and stopped in any order:

```bash
./manage.sh run-devenv                 # main (ws0)
./manage.sh run-devenv --ws 1          # ws1
./manage.sh run-devenv --ws 2 --sync   # ws2, re-seeding from the live repo
```

Starting an instance that is already running is an error. `--sync` is only
valid for `ws1+`; on ws0 it errors out. When a `ws1+` workspace directory
does not exist yet, the first start syncs it implicitly from the live repo.
Otherwise the workspace contents are left untouched unless `--sync` is passed
again. Live-repo Git in a fragile state (rebase / merge / cherry-pick /
`index.lock`) blocks all syncs.

`frontend/resources/public/js/config.js` (which is gitignored and configures
the frontend's MCP flag) is copied into each workspace on its initial sync
only. After that the developer maintains it in each workspace; subsequent
`--sync` runs leave the workspace copy alone.

The Claude Code skills link, `.claude/skills`, is seeded the same way: it is
gitignored, so the sync does not carry it, and the first sync creates it as a
link to `.agents/skills`. A workspace that already has that path keeps what it
has. No `CLAUDE.md` is created, because Claude Code reads `AGENTS.md` itself
in a project that has none.

Each workspace can be stopped independently. Stopping ws1+ leaves shared infra running, even when it was the last instance. Stopping ws0 stops shared infra only when no ws1+ instances are running; `--all` stops it unconditionally:

```bash
./manage.sh stop-devenv --ws 1           # stops ws1; ws0 + infra stay up
./manage.sh stop-devenv                  # stops ws0; infra stays up if ws1+ still running
./manage.sh stop-devenv --all            # stops every ws1+ first, then ws0 + infra
```

Host ports are offset by `10000 × N`:

| Service | ws0 | ws1 | ws2 |
|---|---|---|---|
| Penpot UI (HTTPS) | `https://localhost:3449` | `https://localhost:13449` | `https://localhost:23449` |
| MCP HTTP stream | `http://localhost:4401/mcp` | `http://localhost:14401/mcp` | `http://localhost:24401/mcp` |
| Serena MCP | `http://localhost:14181` | `http://localhost:24181` | `http://localhost:34181` |

Container-internal ports stay fixed. Target a specific instance with
`--ws N` on `attach-devenv`, `run-devenv`, `stop-devenv`,
`start-coding-agent`, and `log-devenv`. `--ws`
accepts a **non-negative integer only** — `--ws main` or `--ws ws1` is
rejected, keeping the flag shape uniform across commands. `run-devenv` defaults to ws0 and accepts `--ws N` for other workspaces. It also accepts
`--serena-context CTX` (used together with `--agentic`), `--gpu` to enable
hardware rendering in Chromium (e.g. for benchmarks), and `--git-user-name NAME` 
/ `--git-user-email EMAIL` (see below).

Configuration lives in one tracked file, `docker/devenv/defaults.env` (the
ws0 baseline); `ws1+` values (offset ports, `wsN` container/volume names) are
derived and injected automatically, so there is no per-instance file to edit.

### Git identity inside the container

`run-devenv` wires a Git author identity into the container's
**global** git config (`git config --global user.{name,email}`) so commits
made from inside the devenv carry a real author/committer. Without this,
the container would commit as the unconfigured `penpot@<container>`
fallback — usable but useless for review.

The values come from `--git-user-name NAME` / `--git-user-email EMAIL`
when passed, or from your host's effective `git config user.{name,email}`
otherwise. "Effective" here means the values plain `git config user.X`
returns at the working directory `manage.sh` is invoked from — local
(`<repo>/.git/config`) overrides global (`~/.gitconfig`), matching what
`git commit` on the host would record. If neither is available the script
prints a warning and continues — commits will fail inside the container
until you set an identity. The values are applied every time
`run-devenv` brings an instance up (idempotent), so re-running
with different flags is the way to change the in-container identity.

### Personal opencode config inside the container

`run-devenv --opencode-config-dir DIR` bind-mounts a host directory over the
container's `~/.config/opencode` (opencode's global config dir). This is how
you keep personal agents, prompts, and skills in a separate repository and
use them inside the devenv without committing them here or leaving untracked
files in the repo:

```bash
./manage.sh run-devenv --agentic --opencode-config-dir ../penpot-opencode
```

The path must be an existing directory; `~` is expanded and the value is
resolved to an absolute path automatically. The mount is applied at container
creation, so changing it requires stopping and re-running `run-devenv` for
that instance, and it applies only to instances brought up with the flag —
other workspaces mount nothing. The directory is shared read-write with the
container (same UID mapping as the source tree). Opencode's own state
(sessions, `auth.json`) lives in `~/.local/share/opencode`, which stays in
the container's data volume regardless of this flag.

### Workdir mode

`run-devenv --workdir DIR` selects an alternative ws0 mode, not another workspace. The directory must already contain a Penpot checkout at `DIR/penpot`. Run `manage.sh` from the root of that checkout:

```bash
cd ~/workdir/penpot
./manage.sh run-devenv --workdir ~/workdir
# Or enable MCP and Serena:
./manage.sh run-devenv --agentic --workdir ~/workdir
```

Run only one of these startup commands at a time. In agentic mode, configure `frontend/resources/public/js/config.js` in `penpot` as described in the [agentic guide](../agentic-devenv/). Without `--agentic`, the agentic setup is not required.

The container mounts `DIR` at `/home/penpot/workdir` and the active `DIR/penpot` checkout at `/home/penpot/penpot`; the checkout is visible through both paths. Sibling repositories such as `nitrate` and `prodops` are available under `/home/penpot/workdir`. Both mounts are read-write, subject to host permissions, and are not an isolation boundary. The command does not copy, move, or synchronize repositories. The active checkout must have a `.git` directory inside `DIR`; linked Git worktrees, which use a `.git` file, are not supported. Symlinks to files outside the mounted directory may not work inside the container.

Do not combine `--workdir` with `--ws` (including `--ws 0`) or `--sync`. This mode uses the existing ws0 project, ports, test database, and user volume; it cannot run alongside normal ws0. The usual ws0 `attach-devenv`, `log-devenv`, `stop-devenv`, and `drop-devenv` commands apply. Stop and restart ws0 to change its mounts. Without `--workdir`, normal workspace selection and synchronization remain unchanged.

#### Select the checkout served by Nginx

By default, Nginx serves the checkout mounted at `/home/penpot/penpot`. To select another checkout, run `select-worktree NAME` inside the devenv:

```bash
select-worktree feature-123
```

The command searches for a valid checkout in this order: `/home/penpot/penpot` when `NAME` is `penpot`, `/home/penpot/workdir/NAME`, `/home/penpot/workdir/worktrees/NAME`, then `/home/penpot/penpot/.worktrees/NAME`, a worktree inside the checkout. It selects the first valid candidate with Git metadata, even if its frontend has not been built. If no checkout qualifies, the command reports an error and leaves the active Nginx configuration unchanged. Use `select-worktree penpot` to select the default checkout again.

The command validates the candidate Nginx configuration before installing it and asking Nginx to reload. A successful command means Nginx accepted the reload signal; it does not confirm that Nginx finished applying the new configuration. The command does not poll HTTP responses or logs. It changes which checkout supplies the frontend and related static files; it does not start or switch the backend. Start the backend you want to inspect separately; Nginx continues to proxy API requests to the already-running backend.

`select-worktree` is included in the devenv image. Rebuild the image and recreate the devenv container to install the command. The selected checkout must be mounted under one of the locations above. You can build the frontend after selecting the checkout; until then, Nginx cannot serve any files the build has yet to create.

### Connect to OpenCode from the host

The devenv publishes two OpenCode ports on host loopback. For ws0, `localhost:14280` maps to the standalone server on container port 4096, and `localhost:14180` maps to the shared background service on container port 49374. For wsN, add `10000 * N` to the host port. Publishing these ports does not start a server.

Each OpenCode server serves both the web UI and the API. To start a standalone server, run `opencode serve --hostname 0.0.0.0 --port 4096` inside the container. Alternatively, configure the shared service with `opencode service set hostname 0.0.0.0` and `opencode service set port 49374`, then run `opencode service start`. Changing service settings stops the running service. To pair a browser or desktop app with the shared service, run `opencode pair` inside the container and replace the link's host and port with `localhost:14180` for ws0, or the corresponding workspace port.

OpenCode requires authentication. Keep its password private: listening on `0.0.0.0` also makes the server reachable by peers on the Docker network, even though the published host ports are limited to loopback. Recreate an existing devenv container to apply changes to published ports.

### NVIDIA GPU access

On Linux, `run-devenv --gpu` grants the selected container access to NVIDIA
GPUs. The host needs an NVIDIA driver, NVIDIA Container Toolkit configured
with a Docker runtime named `nvidia`, and a readable Vulkan driver manifest
at `/usr/share/vulkan/icd.d/nvidia_icd.json`. The option checks the runtime
and manifest before provisioning.

Build an image from this checkout to include `xauth` and the Vulkan loader
(`libvulkan1`), then use the same tag when starting the container:

```bash
./manage.sh build-devenv --tag gpu-local
DEVENV_TAG=gpu-local ./manage.sh run-devenv --gpu
```

`--gpu` works with `--ws N`, `--agentic`, `--attach`, and
`--opencode-config-dir DIR`. For example:

```bash
DEVENV_TAG=gpu-local ./manage.sh run-devenv --gpu --ws 1 --agentic
```

The GPU overlay requests all NVIDIA devices and driver capabilities and
mounts the host Vulkan manifest directory read-only. Processes inside the
container inherit `PENPOT_GPU=1` and `NVIDIA_DRIVER_CAPABILITIES=all`.
`PENPOT_GPU` signals GPU access to applications. The explicit `--gpu` flag
selects the overlay.

GPU mode applies at container creation and lasts for that container's
lifetime. To change it, stop the selected instance and run it again with
or without `--gpu`:

```bash
./manage.sh stop-devenv --ws 1
DEVENV_TAG=gpu-local ./manage.sh run-devenv --ws 1
```

Run browser commands inside devenv. The Chromium ANGLE Vulkan backend
needs an X display in this setup, so run those commands under
`xvfb-run -a`. Each caller starts its own Xvfb display. Applications choose
their rendering backend.

### Shared state and workers

All workspaces share one application database and one RustFS bucket, so
they see the same users, teams, files, and MCP tokens. They also share a
Valkey server, but each workspace uses a separate logical database for
runtime keys. Pub/Sub channels are not scoped to a logical database; Penpot
separates them with a workspace-specific tenant prefix.

Background workers (`enable-backend-worker`) run in every workspace by
default. Jobs are stored in shared PostgreSQL but dispatched by tenant: a
worker enabled in `ws0` does not pick up jobs submitted under another
workspace's tenant. `jobs/submit` inserts a row and returns without waiting
for completion, and cron deduplication across instances is best-effort. If a
job stays pending, check the submitting workspace's effective worker flags
and tenant.

Local backend test runs default to the disposable isolated runner described
under [Backend tests](#backend-tests). Each workspace still has its own test
PostgreSQL database and Valkey logical database for direct commands; use the
workspace's `PENPOT_TEST_DATABASE_URI` and `PENPOT_TEST_REDIS_URI` rather
than pointing tests at the runtime databases.

Each workspace can be started and stopped independently; the shutdown rules for shared infrastructure are described above.

### Start-up variables

The start script (`docker/devenv/files/start-workspace.sh`), the watch
scripts, `backend/scripts/_env` and `scripts/ci` read these variables. An
unset variable keeps the default start. `./manage.sh run-devenv` sets none
of them; a launcher that does passes them in the start script's environment
(`docker exec -e`).

| Variable | Read by | Values | Unset means |
|---|---|---|---|
| `PENPOT_DEVENV_SERVICES` | `start-workspace.sh`, `frontend/scripts/watch` | comma list of `frontend`, `storybook`, `exporter`, `backend`, `mcp`, `serena`; empty for no service at all. `storybook` brings `frontend`, whose watch compiles its build | frontend, storybook, exporter and backend, plus mcp and serena in agentic mode |
| `PENPOT_DEVENV_FRONTEND_HEAP` | `frontend/scripts/watch` | the `-Xmx` of the frontend's shadow-cljs JVM, such as `1152m` | no limit |
| `PENPOT_DEVENV_EXPORTER_HEAP` | `exporter/scripts/watch` | the `-Xmx` of the exporter's shadow-cljs JVM | no limit |
| `PENPOT_DEVENV_BACKEND_HEAP` | `backend/scripts/_env` | the `-Xmx` of the backend JVM | no limit |
| `PENPOT_DEVENV_BACKEND_JVM_OPTS` | `backend/scripts/_env` | more options for the backend JVM, after its own; `_env` sets `JAVA_OPTS` and does not read the one it finds | none |
| `PENPOT_DEVENV_TEST_HEAP` | `scripts/ci` | the `-Xmx` of the JVMs of a `--test` run | no limit |
| `PENPOT_DEVENV_WATCH_INSTALL` | `frontend/scripts/watch` | `false` skips the `pnpm install` the watch runs first; then run `./scripts/setup` after a dependency change | the watch installs |
| `PENPOT_DEVENV_CLEAN_CACHE` | `frontend/scripts/clear-caches`, `exporter/scripts/clear-caches` | `always` clears the shadow-cljs caches and the renderer's build before each watch starts; `auto` clears each only when its dependency files changed since its last clear (stamps in `.devenv/run/`, written only when the variable is set); `never` keeps them | `always` |
| `PENPOT_DEVENV_WASM_BUILD` | `frontend/scripts/clear-caches`, `frontend/scripts/build-wasm-for-watch` | `false` keeps the renderer's build output as it is: the frontend watch neither clears nor rebuilds it, for a worktree that has the output of a checkout with the same `render-wasm/` | the watch builds the renderer |
| `PENPOT_DEVENV_FRONTEND_JVM_OPTS` | `frontend/scripts/watch` | more options for the frontend's shadow-cljs JVM, such as `-XX:+UseShenandoahGC` | none |
| `PENPOT_DEVENV_EXPORTER_JVM_OPTS` | `exporter/scripts/watch` | more options for the exporter's shadow-cljs JVM | none |

For the frontend's and the exporter's JVMs, a heap limit and the JVM
options go before `JAVA_OPTS`, so an option in `JAVA_OPTS` wins over
theirs. The backend's `_env` replaces `JAVA_OPTS`: its own options go
after the heap limit, and `PENPOT_DEVENV_BACKEND_JVM_OPTS` after both.

The script runs only on an image whose `/home/start-tmux.sh` supports its
version: `docker inspect -f '{{index .Config.Labels "penpot.devenv.start-version"}}' penpotapp/devenv:latest`
prints the version the image runs, and nothing for an image that runs only
its own start. On such an image, `PENPOT_DEVENV_SERVICES` does not select
the windows.

### Upgrading from a pre-parallel devenv

The devenv compose configuration has been split into two files and reorganized
into separate compose projects per runtime instance:

- `docker/devenv/docker-compose.infra.yml` (Postgres, RustFS, Valkey, mailer,
  LDAP)
  runs under the compose project `penpotdev-infra`.
- `docker/devenv/docker-compose.main.yml` (one main container)
  runs once per runtime instance under `penpotdev-ws0`, `penpotdev-ws1`, ….
- Both projects join the external Docker network `penpot_shared`, created
  idempotently by `manage.sh`.
- Configuration lives in `docker/devenv/defaults.env` (the ws0 baseline);
  ws1+ overrides are computed and injected at compose time.

If you had the devenv running on the previous single-project (`penpotdev`)
layout, leftover containers and the auto-generated `penpotdev_default`
network must be removed before bringing the new ws0 instance up. The named
data volumes (`penpotdev_postgres_data_pg18`, `penpotdev_rustfs_data`,
`penpotdev_mailpit_data`, `penpotdev_user_data`, `penpotdev_valkey_data`) are
pinned by explicit `name:` entries in the new compose files. The legacy
`penpotdev_postgres_data_pg16` and `penpotdev_minio_data` volumes remain
untouched. PostgreSQL 16 data and MinIO objects are not migrated automatically.

PostgreSQL 18 stores its versioned data directory under
`/var/lib/postgresql/18/docker`, so the devenv mounts its volume at
`/var/lib/postgresql`. To retain data from PostgreSQL 16, export and restore it
with `pg_dump` and `pg_restore`; do not mount the PostgreSQL 16 volume directly
in the PostgreSQL 18 container.

One-time cleanup, then bring up ws0:

```bash
# Stop and remove the old single-project containers (data volumes stay).
docker stop penpot-devenv-main penpot-devenv-valkey 2>/dev/null
docker rm   penpotdev-postgres-1 penpotdev-minio-1 penpotdev-minio-setup-1 \
            penpotdev-mailer-1   penpotdev-ldap-1 \
            penpot-devenv-main   penpot-devenv-valkey 2>/dev/null

# Remove the orphaned auto-generated network.
docker network rm penpotdev_default 2>/dev/null

# Bring up infra + ws0 under the new project layout.
./manage.sh run-devenv
```

After the cleanup, normal `./manage.sh start-devenv` / `run-devenv` work against the new layout. The legacy
`penpotdev` compose project is no longer used.

Having the container running and tmux opened inside the container,
you are free to execute commands and open as many shells as you want.

You can create a new shell just pressing the **Ctr+b c** shortcut. And
**Ctrl+b w** for switch between windows, **Ctrl+b &** for kill the
current window.

For more info: https://tmuxcheatsheet.com/

The container's `~/.tmux.conf` is replaced at every start. Personal tmux
settings, such as `set -g mouse on`, go in `~/.tmux.conf.local` inside the
container: it lives in the workspace's home volume and is loaded last.

It may take a minute or so, but once all of the services have started, you can
connect to penpot by browsing to https://localhost:3449 .

<!-- ## Inside the tmux session -->

<!-- By default, the tmux session opens 5 windows: -->

<!-- - **gulp** (0): responsible of build, watch (and other related) of -->
<!--   styles, images, fonts and templates. -->
<!-- - **frontend** (1): responsible of cljs compilation process of frontend. -->
<!--   **storybook** (2): local storybook development server -->
<!-- - **exporter** (3): responsible of cljs compilation process of exporter. -->
<!-- - **backend** (4): responsible of starting the backend jvm process. -->


### Frontend

The frontend build process is located on the tmux **window 0** and
**window 1**. On **window 0** we have the gulp process responsible
for watching and building styles, fonts, icon-spreads and templates.

On **window 1** we can find the **shadow-cljs** process that is
responsible for watching and building frontend clojurescript code.

In addition to the watch process you probably want to be able to open a REPL
process on the frontend application. In order to do this you can split the
window (`Ctrl+b "`) and execute:

```bash
cd penpot/frontend
npx shadow-cljs cljs-repl main
```

In order to have the REPL working you need to have an active browser session
with the penpot application opened (otherwise, you will get the error
`No application has connected to the REPL server.`).

Finally, in case you want to connect to the REPL from your IDE, you can set it
up to use nREPL with the port `3447` and the host `localhost` (you can see the
port in the startup message of the shadow-cljs process in **window 1**). You
will also need to call `(shadow/repl :main)` in the REPL to start the connection,
as explained [here](https://shadow-cljs.github.io/docs/UsersGuide.html#_server_options).


### Storybook

The storybook local server is started on tmux **window 2** and will listen
for changes in the styles, components or stories defined in the folders
under the design system namespace: `app.main.ui.ds`.

You can open the broser on http://localhost:6006/ to see it.

For more information about storybook check:

https://help.penpot.app/technical-guide/developer/ui/#storybook

### Exporter

The exporter build process is located in the **window 3** and in the
same way as frontend application, it is built and watched using
**shadow-cljs**.

The main difference is that exporter will be executed in a nodejs, on
the server side instead of browser.

The window is split into two slices. The top slice shows the build process and
on the bottom slice has a shell ready to execute the generated bundle.

You can start the exporter process executing:

```bash
node target/app.js
```

This process does not start automatically.


### Backend

#### Backend tests

From the repository root inside the devenv, use `scripts/run-isolated` for backend tests with private PostgreSQL and Valkey servers, storage, temporary files and a unique tenant. The image provides PostgreSQL 16 and 18 and `valkey-server`; 18 is the default. Outside the image, install the requested PostgreSQL server binaries under `/usr/lib/postgresql/<major>/bin` and put `valkey-server` on `PATH`. The runner needs Linux with `pidfd` support and a non-root user.

For one focused run, the manager creates an instance and attempts to remove it after the command, including on failure or interruption:

```bash
./scripts/run-isolated run --version 16 -- clojure -M:dev:test --focus backend-tests.db-test
```

For local backend CI, `./scripts/ci --test --isolated backend` uses the same runner with PostgreSQL 18; add `--postgres-version 16` for PostgreSQL 16. Without `--isolated`, `scripts/ci` uses the test environment already configured for the workspace. Each isolated CI run keeps its own logs under `.ci-logs/` and prints their location.

The child command runs from `backend/`. The runner overrides both normal and test database and Valkey connection settings, selects private filesystem storage, sets a unique tenant and enables backend assertions. It attempts cleanup on success, failure and interruption; do not print or share its credentials.

Multiple isolated runs can run concurrently. They exclude the legacy `scripts/test-postgres run` while active, because that runner still uses shared Valkey and temporary files. Other unmanaged tests and processes are not covered by this gate. Descendants that close inherited lock descriptors must not outlive their test command. Isolated runs are not a security boundary between processes running as the same user, and available CPU, memory and disk limit concurrency.

For several sequential runs against the same PostgreSQL instance, the legacy manager also supports named instances:

```bash
./scripts/test-postgres start --name my-plan --version 18
./scripts/test-postgres status --name my-plan
./scripts/test-postgres run --name my-plan -- clojure -M:dev:test --focus backend-tests.db-test
./scripts/test-postgres stop --name my-plan
```

The legacy manager supplies its database URI and private credentials, preserves `PENPOT_TEST_REDIS_URI` and enables backend assertions. A named instance retains its migrations; if a branch changes migrations incompatibly, stop it and start a fresh instance.

The production SQL compatibility floor remains PostgreSQL 15. Initialization skips disk synchronization and data checksums, and these disposable clusters disable durability settings and autovacuum, use minimal WAL without replication and allow more time and WAL between checkpoints. They cannot validate durability, crash recovery, replication, autovacuum or representative performance. A long-lived instance can accumulate dead tuples and WAL files; recreate it when needed.

If an isolated run crashes or cleanup fails, use `./scripts/run-isolated list` and `./scripts/run-isolated inspect NAME` to inspect its recorded state, then `./scripts/run-isolated recover NAME` to stop verified orphan services and remove their private directories. Recovery refuses active or uncertain processes and incomplete records; inspect those manually. Do not remove lock files or delete arbitrary directories.

Use `./scripts/test-postgres list` to inspect instances. If a crash, SIGKILL or disk error leaves an instance behind, inspect its status and the log under `/tmp/penpot-test-postgres-<uid>/instances/`. `./scripts/test-postgres cleanup --name my-plan` removes a verified dead instance; it refuses a live, busy or uncertain instance. Use `stop` for a verified live instance and inspect uncertain ownership manually. Do not remove lock files or delete arbitrary directories.

Devenv also keeps the existing per-workspace test database on the shared PostgreSQL cluster. It injects `PENPOT_TEST_DATABASE_URI` and `PENPOT_TEST_REDIS_URI`, so direct backend test commands continue to work. These databases share cluster-wide state; use the disposable manager when a test needs full PostgreSQL isolation. GitHub Actions supplies its own test DB and Redis configuration. `scripts/psql --test` uses its own `PENPOT_DB_*` configuration, and `scripts/recreate-test-db` uses `PENPOT_TEST_DATABASE_*` with its own defaults; neither automatically selects a managed instance. The latter drops and recreates its selected database, so verify the target before using it. Neither tool is the normal managed cleanup path.

#### Backend development process

The backend related process is located in the tmux **window 4**, and
you can go directly to it using <code class="language-bash">ctrl+b 4</code> shortcut.

By default the backend will be started in a non-interactive mode for convenience
but you can press <code class="language-bash">Ctrl+c</code> to exit and execute the following to start the repl:

```bash
./scripts/repl
```

On the REPL you have these helper functions:
- <code class="language-bash">(start)</code>: start all the environment
- <code class="language-bash">(stop)</code>: stops the environment
- <code class="language-bash">(restart)</code>: stops, reload and start again.

And many other that are defined in the <code class="language-bash">dev/user.clj</code> file.

If an exception is raised or an error occurs when code is reloaded, just use
<code class="language-bash">(repl/refresh-all)</code> to finish loading the code correctly and then use
<code class="language-bash">(restart)</code> again.


### MCP Server

To set up the MCP server local development environment it's needed some additional steps.

### Activate the MCP features variables

Create or modify the file `frontend/resources/public/js/config.js` and add (or modify) the `penpotFlags` to add the following:

```javascript
var penpotFlags = "enable-mcp enable-access-tokens"
```

This will enable the MCP in the workspace and in the user settings profile.

### Start the DEVENV

Start as usual the development environment

```
./manage.sh start-devenv
```

Once the TMUX is showing, create a new tmux tab (Ctrl+b c). And in the new tab run:

```bash
cd mcp
pnpm run bootstrap:multi-user
```

This will start the MCP server and the multi-user plugin that will be loaded automatically by Penpot.

There is a NGINX proxy that makes a proxy-pass from outside the docker container so you don't need to remember the ports it's using.

### Configure the MCP in your tool

You can use the instructions in [/mcp/#remote-mcp-in-5-steps](/mcp/#remote-mcp-in-5-steps) to setup the server.

Warning: by default Cursor won't support HTTPS with a self-signed certificate. In order to work around this issue please use the port `3450` that uses an standard `http` protocol

An example of your cursor configuration can be:

```json
{
    "mcpServers": {
        "penpot-devenv": {
            "url": "http://localhost:3450/mcp/stream?userToken=TOKEN",
            "type": "http"
        }
    }
}
```

## Object storage

The devenv uses RustFS for S3-compatible object storage. Its API is available
at [http://localhost:9000](http://localhost:9000), and its management console
is available at [http://localhost:9001](http://localhost:9001). Log in to the
console with `penpot-devenv` as both the access key and secret key.

Both ports bind only to the host loopback interface and are not exposed to the
local network.

## Email

To test email sending, the devenv includes
[Mailpit](https://mailpit.axllent.org/), an SMTP server for development. It does
not send mail externally. Instead, it stores messages in a persistent Docker
volume and provides a webmail-like interface. Simply navigate to:

[http://localhost:1080](http://localhost:1080)

The inbox persists when the container is recreated. `drop-devenv` preserves
the `penpotdev_mailpit_data` volume, together with the other devenv data
volumes.

## Create user

You can register a new user manually, or create new users automatically with this script. From your tmux instance, run:


```sh
cd penpot/backend/scripts
python3 manage.py create-profile
```

You can also skip tutorial and walkthrough steps:

```sh
python3 manage.py create-profile --skip-tutorial --skip-walkthrough
python3 manage.py create-profile -n "Jane Doe" -e jane@example.com -p secretpassword --skip-tutorial --skip-walkthrough
```

## Feature Flags

### Frontend flags via config.js

You can enable or disable feature flags on the frontend by creating (or editing) a
`config.js` file at `frontend/resources/public/js/config.js`. This file is
**gitignored**, so it has to be created manually. Your local flags won't affect other developers.

Set the `penpotFlags` variable with a space-separated list of flags:

```js
var penpotFlags = "enable-mcp enable-webhooks enable-access-tokens";
```

Each flag entry uses the format `enable-<flag>` or `disable-<flag>`. They are
merged on top of the built-in defaults, so you only need to list the flags you want
to change.

Some examples of commonly used flags:

- `enable-access-tokens` — enables the Access Tokens section under profile settings.
- `enable-mcp` — enables the MCP server configuration section.
- `enable-webhooks` — enables webhooks configuration.
- `enable-login-with-ldap` — enables LDAP login.

The full list of available flags can be found in `common/src/app/common/flags.cljc`.

One flag is off by default in the devenv: the frontend compiles with
`PENPOT_DEVENV=true` in the development containers, which hides all
admin-console UI (links, routes, team menu entries) whether or not you created
a `config.js`. To test the admin-console against a local Nitrate instance,
reactivate it from your `config.js`: `var penpotFlags = "enable-admin-console";`.
Your flags are parsed after the injected default, so your entry wins. Production
builds are unaffected: `PENPOT_DEVENV` only exists in the devenv containers.

After creating or modifying this file, **reload the browser** (no need to restart anything).

### Backend flags via PENPOT_FLAGS

Backend feature flags are controlled through the `PENPOT_FLAGS` environment
variable using the same `enable-<flag>` / `disable-<flag>` format. The devenv
sets its own list in `backend/scripts/_env`.

To change that list for your checkout, create `backend/scripts/_env.local`.
`backend/scripts/start-dev` sources it immediately after `_env`, and the file
is gitignored, so your override never appears in `git status`:

```bash
export PENPOT_FLAGS="$PENPOT_FLAGS enable-access-tokens enable-mcp"
```

Flags are applied left to right and the last entry wins, so appending to
`$PENPOT_FLAGS` both adds flags and switches off ones that `_env` enables:
`disable-demo-users` at the end turns off the demo users that `_env` enables
earlier.

Setting `PENPOT_FLAGS` in the container environment does not work for this,
because `_env` expands the inherited value *before* its own list. Any flag it
sets afterwards wins over yours.

This requires **restarting the backend** to take effect: stop the process in
the `backend` tmux window and run `./scripts/start-dev` again.

> **Note**: Some features (e.g., access tokens, webhooks) need both frontend and
> backend flags enabled to work end-to-end. The frontend flag enables the UI, while
> the backend flag enables the corresponding API endpoints.

### Team Feature Flags

To test a Feature Flag, you can enable or disable them by team through the `dbg` page:

1. Create a new team or navigate to an existing team in Penpot.
2. Copy the `team-id` from the URL (e.g., `?team-id=1234bd95-69dd-805c-8005-c015415436ae`). If no team is selected, the default profile team will be used.
3. Go to [https://localhost:3449/dbg](https://localhost:3449/dbg).
4. Open the Feature Flag panel, enter the `team-id` and the `feature` name in either the enable or disable section, and click `Submit`.
