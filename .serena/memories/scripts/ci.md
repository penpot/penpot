# CI (scripts/ci)

`scripts/ci` runs CI-style checks — lint, tests, format — and, on request, the production build of each module, for one or more monorepo modules, and prints a per-task summary. It is the local equivalent of CI.

It also exports `PENPOT_FLAGS` with `enable-backend-asserts` appended (keeping whatever the caller already set), which is what puts `clojure.core/assert` into the compiled test code. Prefer it over calling `clojure -M:dev:test` by hand for that reason alone: without the flag the suite passes while every assertion is compiled out. GitHub Actions sets the same flag.

## When to use

- During implementation, run focused tests and applicable lint and format checks for the changed code.
- Run the full task set for each affected module at the end of a plan, whenever the user explicitly asks for full CI, or for a step of the `resolve-git-conflicts` flow. Do not run it after each plan task or for ordinary implementation work.
- When `common/` changed: run focused checks for affected consumers too (frontend, backend, exporter; see the dependency graph in `mem:critical-info`), and include them in final full module CI.
- For a full task-set run, pass every affected module, `common` included: the backend `lint:clj` lints `../common/src` with clj-kondo but does not run `cljfmt` over it, so a `common/` formatting error only shows in the `common:fmt` task (its own `check-fmt:clj`), which is what CI runs.
- To fix formatting across a module (`--fix`) or repair delimiters (`--paren-repair`) before linting.

## How to use (CLI)

Run from the repo root:

```bash
./scripts/ci MODULE...                  # full task set: lint + test + fmt
./scripts/ci --build MODULE             # production build only
./scripts/ci --all --no-test            # lint + fmt on all modules
./scripts/ci --lint frontend            # lint only
./scripts/ci --test --isolated --postgres-version 16 backend # isolated backend test on PG16
./scripts/ci --fix --no-test frontend   # format files, skip tests
./scripts/ci --paren-repair --all       # fix delimiters in all Clojure modules
./scripts/ci --dry-run --all            # preview what would run
```

Modules: `frontend backend common render-wasm exporter mcp plugins library media-processor`.

Flags:

- Default tasks: `lint`, `test`, `fmt` (format check; `--fix` formats instead). Build is **not** in the default set.
- `--lint` / `--test` / `--fmt` / `--build` run one task only; `--no-lint` / `--no-test` / `--no-fmt` / `--no-build` drop one task from the default set.
- `scripts/ci` uses the existing test environment unless passed `--isolated`; follow the agent isolation rule in `mem:backend/testing` whenever backend tests are selected. `--isolated` runs them via `scripts/run-isolated` with private PostgreSQL and Valkey, tenant, filesystem storage and temporary directory. PostgreSQL 18 is the default; `--postgres-version 16` selects 16 and requires `--isolated`. See `mem:backend/testing` for prerequisites, concurrency limits, diagnostics and recovery. GitHub Actions uses an explicitly configured external service.
- `--paren-repair` runs only the delimiter repair — it wraps `scripts/paren-repair` over each module's Clojure/CLJS sources; see `mem:scripts/paren-repair`.
- For routine implementation checks, select only the needed module and task (for example, `./scripts/ci --lint backend`); use the module's focused test command for changed behavior. The no-task-flags form runs the full task set and is reserved for plan completion, an explicit full-CI request, or a `resolve-git-conflicts` step.
- `--all` selects every module; `--exclude MOD` drops one (repeatable).
- `--fail-fast` stops at the first failure; `--quiet` suppresses failure output; `--dry-run` prints commands without running; `--clean` removes the log directory.

## Build task

`--build` compiles each module the way production does, reusing caches (`.shadow-cljs`, `target/`, `node_modules`) instead of clearing them. It does not package bundles: `manage.sh build-bundle` remains the way to produce deployable artifacts.

| Module | Command | Output |
|---|---|---|
| `frontend` | `NODE_ENV=production pnpm run build:wasm && NODE_ENV=production pnpm run build:app:main && pnpm run build:app:libs && pnpm run build:app:assets` | `frontend/resources/public/`, `frontend/target/` |
| `backend` | `clojure -T:build jar` | `backend/target/penpot.jar` |
| `common` | *(none; skipped)* | — |
| `render-wasm` | `./build` (targets `frontend` and `exporter`) | `render-wasm/target/` |
| `exporter` | `NODE_ENV=production pnpm run build:wasm && NODE_ENV=production pnpm run build:app` | `exporter/target/` |
| `mcp` | `pnpm run build` | `mcp/*/dist` |
| `plugins` | `pnpm run build:runtime && pnpm run build:plugins && pnpm run build:styles-example && pnpm run build:doc` | `plugins/dist/` |
| `library` | `NODE_ENV=production clojure -M:dev:shadow-cljs release library` | `library/target/library/` |
| `media-processor` | `pnpm run types:check && pnpm run build` | `media-processor/dist/` |

- Every output path above is gitignored, so a build leaves `git status` clean.
- The module `build` scripts in each `scripts/build` are **not** used: they delete `node_modules`, wipe `resources/public` and run `pnpm install`, which belongs to the bundle pipeline, not to a local check.
- `frontend` and `library` have a `build` script that clears the shadow-cljs cache first; the task calls the inner commands to stay incremental. `exporter` uses `build:app` for the same reason.
- `common` has no artifact of its own: its compilation is exercised by its `test` task and by the builds of `frontend`, `backend` and `exporter`.
- The `shared.js` and `.wasm` files under `frontend/` and `exporter/` are gitignored build output. `frontend` and `exporter` start their build with `build:wasm`, so `--build` works in a clean checkout; `render-wasm` is first in `ALL_MODULES` for the same reason. GitHub Actions uses `scripts/test` wrappers that also build the WASM before testing.
- `media-processor` is the ninth module. It has no lint, so that task shows as skipped; its build runs `tsc --noEmit` before esbuild because esbuild does not type-check.
- Cold-cache cost measured on the devenv: `library` ~120 s, `frontend` ~120 s, `exporter` ~80 s, `backend` ~35 s. With warm caches the whole set (8 builds) takes ~4 min. The first run of `clojure -T:build jar` downloads `tools.build` if it is not in `~/.m2`.
- `pnpm run` may trigger a dependency check/install when `node_modules` drifts from the lockfile (`verify-deps-before-run`), so the first run after a dependency change can need network.
- `render-wasm/build` takes a lock (`_build_lock`): never run two builds at once in the same checkout.

## Logs and exit codes

- Full output of every task: `.ci-logs/<module>-<task>.log`; `--isolated` uses a unique `.ci-logs/isolated-<id>/` directory and prints it, avoiding concurrent log overwrites.
- `--clean` refuses while a CI run holds the log lock; never remove the lock file while a run is active.
- On failure the script prints the last 30 lines; the final summary lists every failed `module:task` with its log path.
- Exit code 0 when all selected tasks passed, 1 otherwise.
- Color is on only when stdout is a terminal, `NO_COLOR` is unset and `TERM` is not `dumb`. Pipes, redirected logs and agent runs get plain text, so escape sequences never reach a log file.
- Diagnose failures by reading the log file — never pipe test output through filters (AGENTS.md hard rule).

## Notes

- `mcp` has no lint task and `media-processor` has no lint task; both show as skipped. `render-wasm` uses `./lint`, `./test`, and `cargo fmt`.
- `scripts/test_ci.py` (unittest, `python3 scripts/test_ci.py`) covers the flag wiring, one build command per module and the help text through `--dry-run`; it also checks library's format check and fix commands and executes no real build.
- Library formatting uses its `check-fmt` and `fmt` package scripts, not the `:clj` suffixed names used by other modules.
- Library tests need the public bundle at `target/library/penpot.js`. `TEST_CMD[library]` chains `pnpm run build:lib` before `pnpm run test`: the build belongs to the pipeline, and `pnpm run test` itself does not rebuild the bundle. `build:lib` is incremental; `build:bundle` remains the slower release path that substitutes `%version%`.
- Exports `PENPOT_FLAGS` with `enable-backend-asserts` appended to any existing value, so backend test runs compile in and exercise precondition asserts; see `mem:backend/testing`.
- Test and build tasks are long-running (backend: `clojure -M:dev:test`; frontend build: ~2 min warm); use a generous timeout when calling it from an agent shell.
- Skill entry point: `.agents/skills/local-ci/SKILL.md`.
- Testing principles and output discipline: `mem:testing`.
