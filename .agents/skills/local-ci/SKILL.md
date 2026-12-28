---
name: local-ci
description: Run local CI-style checks (lint, tests, format, and on request production builds) per module with the commands the project declares. Use when verifying changes before declaring work done, running lint or tests locally, fixing formatting, repairing delimiter errors, or checking that a module still compiles.
---

# Local CI

## When to use

Use after changing code or when asked to run checks. Skip while exploring or planning. If a shared module changed, include its affected consumers (see the project's required memory reads).

## Workflow

1. Before running anything, follow the project's required memory reads and read the CI memory it declares, when it declares one: flags, module commands, exceptions, and prerequisites such as test isolation. If Clojure or ClojureScript delimiters are broken, repair them with the project's declared tool before lint. When the project declares no CI memory or commands, ask the user how to verify instead of inventing commands.
2. Run only the applicable task and module during implementation. Reserve the full task set for the end of a plan, an explicit full-CI request, or a step of the `resolve-git-conflicts` flow: that flow runs the full task set of the modules a step touches before continuing, because the step becomes a commit. A request for a specific check does not imply a request for full CI. Production builds run only on request.
3. Check the exit code and summary. For failures, read the full log file the run wrote or the harness-saved output; never pipe test output directly to filters. Give long runs a generous timeout or run them in the background.
