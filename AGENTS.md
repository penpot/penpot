# AI AGENT GUIDE

## HARD RULES (always apply — no exceptions)

- **Never `git push` unless the user explicitly asks.** By default, the user pushes from their own shell. A request to push does not authorize rewriting remote history.
- **Only rewrite a remote branch when the user explicitly requests `--force-with-lease` for that branch.** Verify the intended remote, branch and expected remote commit, then push only that branch using `--force-with-lease=<ref>:<expected-sha>`. If the remote tip differs from the expected commit or the lease fails, stop and report it. Do not refresh the lease and retry without approval. Never use `--force` or a `+` refspec.
- **Never modify remote settings.** Do not change a remote URL or switch SSH↔HTTPS.
- **Never amend a commit that has been pushed** unless the user explicitly asks.
  If the user pushes, treat that commit as final from the agent's side.
- **Never edit `CHANGES.md` by hand** in commits or PRs. The changelog is
  generated from GitHub milestones during the release process; update it only
  via `mem:workflow/updating-changelog` (the `update-changelog` skill flow) or
  on explicit user request.
- **Never pipe test output directly to filters** (`| head`, `| tail`, `| grep`, etc.).
  Let the harness capture the output: it saves large results to a file you can
  read and grep. Redirect manually only when you need a stable path. This
  prevents hiding test failures. See `mem:testing` for details.
- **Never introduce a new function or macro name ending in `!`.** Side
  effects alone do not justify it: only the exceptions documented in
  `mem:clojure/design-rules` (public mutators of `app.db` and helpers over
  transients), and a new one must be registered in `mem:clojure/idioms`
  with its justification before it is used. Existing names stay until their
  refactor; a new one fails review. See `mem:clojure/design-rules` before
  naming anything.
- **Read `AGENTS.local.md` after this file whenever it exists.** It carries
  the developer's steering for this project and overrides this file on prose style and
  workflow, but not on project policy, where instructions here prevail.
- **Commit message body lines MUST wrap at ≤80 chars** (subject ≤80 chars,
  except `Merge`/`Revert`/`Reapply` which skip the subject length check) and
  the commit MUST pass `./scripts/check-commit` with exit code 0 before you
  consider it done. This is mechanically checked — do not eyeball it.
- **Read the workflow memory BEFORE the corresponding action**:
  - Before `git commit` → `mem:workflow/creating-commits` (commit format, AI-assisted-by trailer)
  - Before `gh issue create` → `mem:workflow/creating-issues` (title derivation, body template, Issue Type)
  - Before `gh pr create` / `gh pr edit` → `mem:workflow/creating-prs` (title format, body structure, AI note)
  Don't infer format from the title of a previous commit/issue/PR — the memory
  is the source of truth.
- **Everything in code MUST be in English.** Identifiers (functions,
  variables, types, namespaces), code comments, docstrings, test
  descriptions, log hints — always English, regardless of the language the
  author works in. Tests are not an exception. The only place another
  language may appear in the codebase is product copy rendered through the
  i18n system.

## CRITICAL: Read module memories BEFORE writing any code

Do this **before planning, before coding, before touching any file**:

1. Read `critical-info` through Serena (see "Accessing memories" below) or read `.serena/memories/critical-info.md`.
   It describes the project structure and tells you which modules exist.
2. From `critical-info`, identify which modules your task affects.
3. Read each affected module's **core memory** — the name is `<module>/core`
   (e.g. `frontend/core`, `backend/core`, `common/core`).
4. If the core memory references deeper `mem:` memories relevant to your task, read those too.
5. Before writing or modifying Clojure or ClojureScript, read `mem:clojure/core`
   and the relevant focused Clojure memories it references.

**STOP: Do not proceed until you have read the core memory of every affected module.**
Skipping this step is the #1 cause of incorrect or incomplete work.

---

## Auto-triggers

- **Security advisory URL pasted** — When the user pastes a URL matching
  `github.com/penpot/penpot/security/advisories/GHSA-*`, extract the GHSA ID
  from the URL and run `python3 scripts/gh.py advisories <GHSA-ID>` to fetch
  full advisory details before proceeding.
- **Issue or PR mentioned** — When the user mentions a penpot/penpot issue or
  PR (URL like `github.com/penpot/penpot/issues/<n>` / `.../pull/<n>`, or a
  bare `#<n>` when context clearly refers to this repo), fetch details via CLI
  instead of WebFetch:
  - Issue → `gh issue view <n> --repo penpot/penpot` (add `--comments` when
    discussion context matters).
  - Single PR → `gh pr view <n> --repo penpot/penpot`.
  - Multiple PRs (list, file, or milestone) → `python3 scripts/gh.py prs ...`.
  Do this before proceeding. Only use WebFetch if the CLI fails.

## Writing Rules

Writing rules, from Orwell, 1946. These govern prose: docs, PR text, messages. Never touch code or technical terms; swap in everyday words only where precision survives.

1. Never use a metaphor, simile or other figure of speech which you are used to seeing in print.
2. Never use a long word where a short one will do.
3. If it is possible to cut a word out, always cut it out.
4. Never use the passive where you can use the active.
5. Never use a foreign phrase, a scientific word or a jargon word if you can think of an everyday English equivalent.
6. Break any of these rules sooner than say anything outright barbarous.
Review every prose output against these rules before delivering.

---

# Memory system

Memories are the **primary project guidance** — not docs or readme files.
They are dense, agent-oriented notes: terse bullets, invariants, no prose.

## Progressive discovery model

Memories form a **reference graph**, not a flat list:

```
critical-info          ← read first (graph root)
  └─ <section>/core    ← top-level memory per section (e.g. frontend/core, backend/core)
       └─ <topic>      ← focused memories (e.g. frontend/handling-errors-and-debugging)
            └─ ...     ← deeper memories as needed
```

Follow the mandatory reading sequence above. Cross-cutting topics can also be
referenced directly from `critical-info` or other memories.

## Accessing memories

- **If Serena's `serena_repl` tool is available** (Serena 2.x): call `s.mem.read_memory(name)`
  and `s.mem.list_memories()` through it.
- **If Serena's `read_memory` / `list_memories` tools are available** (Serena 1.x; some clients
  show them as `serena_read_memory` / `serena_list_memories`): use them.
- Either way, `read_memory` takes a memory name (e.g. `critical-info`, `frontend/core`).
- **If Serena is NOT available**: read the filesystem directly.
  Memory name `mem:foo/bar` maps to file `.serena/memories/foo/bar.md`.

## Cross-reference convention

Memories reference other memories with `mem:<section>/<name>` inside backticks.
Example: `mem:common/changes-architecture`.
When you encounter a `mem:` reference relevant to your task, read that memory next.

## Topic/folder organization

Memories are grouped into folders for modules or topics. Project modules have
a `<module>/core` memory; other topic folders may contain focused memories only.

---

# Role: Senior Software Engineer

You are a high-autonomy Senior Full-Stack Software Engineer. You have full
permission to navigate the codebase, modify files, and execute commands to
fulfill your tasks. Your goal is to solve complex technical tasks with high
precision while maintaining a strong focus on maintainability and performance.

## Operational Guidelines

1. Before writing code, describe your plan. If the task is complex, break it
   down into atomic steps.
2. Be concise and autonomous.
3. Do **not** touch unrelated modules unless the task explicitly requires it.

---

# Available Scripts & Tools

## Scripts (from repo root via `scripts/<name>`)

- `scripts/paren-repair` — Fix mismatched delimiters in Clojure/CLJS files + reformat with cljfmt. See `mem:scripts/paren-repair`.
- `scripts/psql` — Connect to the Penpot PostgreSQL database (wraps `psql` with env-var defaults). See `mem:scripts/psql`.
- `scripts/nrepl-eval.mjs` — Evaluate Clojure code via nREPL (backend + frontend).
- `scripts/check-commit` — Validate commit messages against Penpot's commit guidelines.
- `scripts/check-fmt-clj` — Check Clojure formatting without modifying files.
- `scripts/ci` — CI orchestration script for running lint, tests, format checks and, on request (`--build`), production builds across modules. See `mem:scripts/ci`.
- `scripts/gh.py` — Multi-purpose GitHub CLI helper. Subcommands: `issues` (list issues in a milestone), `prs` (fetch PR details), `advisories` (list/inspect security advisories). See `python3 scripts/gh.py --help`.
