You are working on the GitHub project `penpot/penpot`, a monorepo.

# Cross-cutting guidance

- Edits/stale refs/duplication cleanup: `mem:memory-maintenance`.
- Cross-cutting testing principles, TDD workflow, and anti-patterns: `mem:testing`.
- Structured logging conventions (`:hint` casing and fields, log levels): `mem:clojure/logging` — read before adding or changing any log call.
- Verified Clojure language behaviors that contradict common assumptions (e.g. `int?` covers `Long`; `integer?` is the general predicate): `mem:clojure/idioms` — read before assuming stdlib predicate semantics.
- Read `mem:clojure/core` (function shape, boundary checks, naming) before writing or modifying Clojure/ClojureScript code — not only when designing a solution or an API.
- Align the values of multi-line Clojure/CLJS `let` bindings to the same column.
- Promises: which call style to use where (`fmap`/`mcat`/`merr` vs `then`/`catch`) and how they bridge to rx: `mem:clojure/promesa` — read before chaining promises or mixing them with observables.

# Development workflow

- Never create a branch whose name contains `/`, regardless of its purpose. Use dash-separated names instead; do not rename existing branches automatically.
- Plan execution default for this project (`implement-plan` skill): explicit invocation modes win first; otherwise `standalone` on a base branch (`main`, `develop`, `staging`) and `continue` on a feature branch. Present the checklist and wait for confirmation; standalone creates the issue first (*Creating Issues from Draft Body* in `mem:workflow/creating-issues`) and branches `issue-NNNN` from HEAD (or from an explicit `from <base>`), continue creates neither. Overrides: `from <base>` alone → standalone from that base; `no issue` / `without issue` → branch `plan-<slug>` without an issue; `direct` → stay on the current branch as-is. Commit through `mem:workflow/creating-commits`.
- Before a repo-wide pnpm version update → `mem:workflow/updating-pnpm` (workspace layout, `scripts/sync-pnpm-version` flow, the stamp-missing-field and ignored-builds gotchas, verification steps)
- Before a Node version update → `mem:workflow/updating-node` (the six pin sites in `.nvmrc`, the devenv and image Dockerfiles and the plugins-deploy workflows, the DHI tag and digest rules, what to verify)
- Before bumping a non-JS dependency pinned in `docker/images/` (JDK, ImageMagick) → `mem:workflow/docker-images`
- Before adding or editing a `pull_request_target` workflow → `mem:workflow/github-actions` (Actions event policy opt-in, default-branch rule, App secrets and token choice)
- Before releasing the plugins libs or `@penpot/mcp` to npm → `mem:workflow/releasing-plugins-and-mcp` (release order, the release script flags, pins and release-age exclusions to bump, `build:types` traps, MCP version rule, tarball smoke test, npm dist-tag and unpublish behavior)
- Follow `AGENTS.md` for pushes: explicit request for a normal push, separate explicit authorization for a remote rewrite with `--force-with-lease=<ref>:<expected-sha>`, and no remote settings changes. Never amend a commit that the user has already pushed unless explicitly asked.
- **Never edit `CHANGES.md` by hand.** The changelog is generated from GitHub milestones during the release process; update it only via `mem:workflow/updating-changelog` (the `update-changelog` skill flow) or on explicit user request.
- You have access to the GitHub CLI `gh` or corresponding MCP tools.
- Before writing code, analyze the task in depth and describe your plan. If the task is complex, break it down into atomic steps. After making changes, run the applicable lint and format checks for the affected module before considering the work done (per example `mem:backend/core` or `mem:frontend/core`).
- Align `let` binding values: when a `let` form has multiple bindings spanning several lines, align the value forms to the same column with spaces.
- If you introduce delimiter errors (mismatched parens/brackets) in Clojure/CLJS files, fix them with `scripts/paren-repair` BEFORE running lint/format checks.
- Never run anything that destroys data without explicit permission, including `drop-devenv`, `docker compose down -v`, `docker volume rm ...`. The user's real work lives in the volumes of the shared infra.
- **Never wait for background work with a sleep.** A long command moved to the background reports its own completion: do not poll it with `sleep 150` (or any other wait) inside a foreground command, and do not re-read its output file to check whether it finished. Keep working on something else, or end the response and wait for the notification.

# Project modules

This is a monorepo. Principles that apply to one module do *not* generally apply to others. Do not make assumptions.

- `frontend/`: ClojureScript + SCSS SPA/design editor; core conventions: `mem:frontend/core`.
- `backend/`: JVM Clojure HTTP/RPC server with PostgreSQL, Redis, storage, mail, and workers; core conventions: `mem:backend/core`. Runtime services and the task-queue vs Pub/Sub topology that constrains horizontal scaling: `mem:prod-infra/core`.
- `common/`: shared CLJC data types, geometry, schemas, file/change logic, and utilities; core conventions: `mem:common/core`.
- `render-wasm/`: Rust -> WebAssembly Skia renderer consumed by frontend; core conventions: `mem:render-wasm/core`.
- `exporter/`: ClojureScript/Node headless Playwright SVG/PDF export; core conventions: `mem:exporter/core`.
- `mcp/`: TypeScript Model Context Protocol integration; core conventions: `mem:mcp/core`.
- `plugins/`: TypeScript plugin runtime/examples and Plugin API types; core conventions: `mem:plugins/core`.
- `library/`: design library workflows; core conventions: `mem:library/core`.
- `docs/`: documentation site; core workflow and conventions: `mem:docs/core`.
- `media-processor/`: TypeScript/Node.js HTTP service for image (sharp) and font (FontForge) processing; core conventions: `mem:media-processor/core`.

# Low-centrality project paths

- `docker/` contains devenv related code, not needed unless specifically instructed. When working on devenv startup, compose layout, instance config (`defaults.env`), tmux session lifecycle, RustFS provisioning, or anything in `manage.sh`'s `*-devenv` commands, read `mem:devenv/core`.
- `experiments/` contains standalone experimental HTML/JS/scripts; treat it as non-core unless the user explicitly asks about it.
- `sample_media/` contains sample image/icon media and config used as fixtures/demo material; do not infer app behavior from it.

# Dev Scripts (scripts/)

- `scripts/nrepl-eval.mjs` — Evaluate Clojure/ClojureScript code via nREPL. Supports `--backend` (port 6064) and `--frontend` (port 3447) aliases. See `mem:scripts/nrepl-eval`.
- `scripts/psql` — PostgreSQL client wrapper with devenv defaults. Companion: `scripts/db-schema` for DDL dumps. See `mem:scripts/psql`.
- `scripts/gh.py` — GitHub operations helper: list milestone issues, fetch PR details, compare against CHANGES.md, create issues with their Issue Type, and create PRs with optional issue linking. Requires `gh` CLI. See `mem:scripts/gh`.
- `scripts/coverage-summary.mjs` and `scripts/coverage-comment.mjs` — Write test coverage summaries and update the coverage PR comment. See `mem:scripts/coverage-reporting`.
- Before changing coverage summaries or PR comments, read `mem:scripts/coverage-reporting` for metrics, concurrent comment updates, and fork permissions.
- `scripts/check-templates.mjs` — Checks the dashboard carousel templates in `backend/resources/app/onboarding.edn`: published, binfile-v3 in the verbose layout, only with features of the oldest supported release (`SUPPORTED_FEATURES`), with a thumbnail, and in sync with the sample libraries of the workspace libraries dialog. Run it after editing any of them; CI runs it in `check-templates.yml`, with its tests (`node --test scripts/check-templates.test.mjs`).
- `scripts/project-anomalies.py` — Main-board anomaly check for a milestone (`check` writes `YYYY-MM-DD-NN-ANOMALIES-<MILESTONE>.md` under `PROJECT_TMP`, the key defined in the personal AGENTS.md). Bulk resolution via `scripts/gh.py`. See `mem:scripts/project-anomalies`.
- Changelog release and audit workflow: `mem:workflow/updating-changelog`.
- `scripts/error-reports.mjs` — Query error reports via RPC API with token authentication. Supports list/get operations with filtering and pagination. See `mem:scripts/error-reports`.
- `scripts/clean-node-modules` — Remove stale `node_modules` from all pnpm workspaces (root, modules, member packages). Keeps the shared pnpm store at `<repo>/.pnpm-store` unless `--store`; ignores `external/` and `.opencode/`. Usage and reinstall steps: `mem:workflow/updating-pnpm`.
- `scripts/setup-opencode` — Install the opencode CLI in-container as a global pnpm package in `$PNPM_HOME`. Not part of the devenv image; see `mem:devenv/core`.
- `scripts/ci` — Per-module lint, tests and format checks; task logs go to `.ci-logs/`. Local backend tests default to isolated services: pass `--isolated` (`--postgres-version N` selects the major). Run the full task set at plan completion or on explicit request, focused checks during implementation. See `mem:scripts/ci` for flags, logs and the backend assert flag; see `mem:backend/testing` for the isolation rule.
- `scripts/run-isolated` and `scripts/test-postgres` — Private PostgreSQL and Valkey for backend test runs; prerequisites, concurrency limits and recovery in `mem:backend/testing`.
- `backend/scripts/test-repl` — Warm backend test JVM for the edit-and-rerun loop; see `mem:backend/testing` for commands and constraints.

# Dependency graph

`frontend -> common`, `backend -> common`, `exporter -> common`, and `frontend -> render-wasm`. Changes in `common` can affect frontend, backend, exporter, file migrations, and design-library behavior; validate across consumers when semantics change.

# Working with Penpot designs

- Before automating or inspecting Penpot designs through the Plugin API, call the Penpot MCP `high_level_overview` tool.
- connection between the JavaScript plugin API and the ClojureScript code: `mem:frontend/plugin-api-to-cljs-binding`.
- executing ClojureScript code in the frontend: `mem:frontend/cljs-repl`.
- Failed ClojureScript build or stale hot reload: `mem:frontend/compile-diagnostics`.

- Frontend Internal Error or runtime crash: `mem:frontend/handling-crashes` for store inspection and recovery.
