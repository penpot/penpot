---
name: implement-plan
description: Implementation flow — execute a ready plan from the session context
slash: true
---

# Implement Plan

This flow is run once a plan is ready (for example, from plan mode). Execute the plan already prepared in the current session context. It never pushes — the user pushes.

By default it ends with exactly one commit. When the user asks for it ("step by step"), it commits once per task instead and waits for the user's confirmation after each one (see *Execution modes*).

## Plan file handling

Plan files are local workflow artifacts in the project repository. They must never be staged or committed there, even when `.gitignore` already excludes them. Never use `git add -f`, change ignore rules, or otherwise force a plan file into a project commit. Your personal AGENTS.md defines the plans directory and whether those files are committed in the personal repository. Close and update the plan when this flow requires it, but leave it in the local working tree.

## When to use

- The user asks to implement or execute a plan, in any phrasing: "implement the plan", "execute it", "go build it" — or runs `@implement-plan`.
- A ready, reviewed plan is in the session context or a plan file path was given (typically after `@make-a-plan` or `@review-plan`).

Do not use it to produce plans — that is the `make-a-plan` flow.

For a plan derived from a code review, retain its review target, reviewer session ID, original findings and decisions. Record the starting revision and the exact commits or diff produced by this implementation, plus test evidence, in session context for follow-up. Do not put commit hashes in the plan file.

## 1. Read the plan first

Identify the plan to execute — from the file path the user gave, the arguments, or the session context. Read it completely. Read the required memories before writing any code, following the project's required reads (AGENTS.md governs this; typically `critical-info` and the core memory of every module the plan touches, plus deeper memories they reference). Check the plan's declared `Repository:` against this checkout (slug derived preferring `upstream`, else `origin`): when the plan declares a primary repository and this checkout is neither it nor listed in its `Also touches:`, stop and say so before executing — legacy plans without the declaration proceed as before.

**Resolve the flow in this order:** (1) explicit user modes and aliases (§2), (2) the project's declared default flow in its `AGENTS.md` or memories, (3) the generic direct default. An explicit mode always beats a declared default; a declared default always beats the generic default.

## 2. Detect the flow (no questions)

Inspect the current branch with `git rev-parse --abbrev-ref HEAD` first — base branch or feature branch decides several defaults below — pick the mode, and announce it in one line before presenting anything. Detection is read-only: nothing is created until the user confirms (step 3). One outcome per mode:

- `standalone`: create a GitHub issue and a branch `issue-NNNN` after the user's confirmation (§4). An explicit `from <base>` with no other mode counts as standalone from that base. On a feature branch this would stack branches: stop, explain, and ask the user to re-run with an explicit base such as `standalone from origin/develop` — then branch from that base instead of HEAD. This safeguard applies however standalone was chosen (explicitly or by declared default).
- `continue`: keep working on the current branch exactly as-is, creating neither issue nor branch; the branch name provides the issue reference when it follows the `issue-NNNN` pattern.
- `direct` (`direct` / `no branch` / `direct commit`): stay on the current branch as-is, creating neither issue nor branch.
- `no issue` / `without issue`: create no issue. Branch: stay on the current branch, unless the project's declared default defines a no-issue branch (for example `plan-<slug>`), in which case create that branch (§4).

Defaults when the user names no mode: the project's declared default if it has one; otherwise **direct** — no issue and no branch are created, and the implementation and the commit land on the current branch as it is.

## 3. Present the checklist and wait

Before touching the repository, show the user the full picture:

- **The flow**: the resolved mode outcome from §2, stated exactly as execution will perform it — issue created or not, branch created (name and start ref) or current branch stays (name it, and say so when it is a base branch). Never preview a different outcome than §4 will execute.
- **The execution style**: batch or step-by-step (see *Execution modes*).
- A checklist (todolist) of the plan's tasks, in order.

Then WAIT for the user's explicit confirmation. Do not start until you have it. If the plan has no discrete tasks, ask the user how to split it, or propose running it as a single change.

## 4. Execute the plan

**Standalone setup, after the confirmation** (only when the resolved mode is `standalone`): create the issue with the **`create-issue`** skill, following the project's declared issue flow. Derive the issue title and body from the plan, capture the new issue's number — call it **NNNN** — and create the branch from `<start-ref>` — `HEAD` when no explicit base was given, otherwise the named ref (never from a feature branch's `HEAD` when an explicit base was given):

```
git checkout -b issue-NNNN <start-ref>
```

If the resolved mode is `no issue` / `without issue`: skip the issue. Create the branch the project's declared default defines for this case (for example `plan-<slug>`, where `<slug>` is the plan title, lowercase and hyphen-separated) from `HEAD` or the explicit base; when no declaration defines one, stay on the current branch.

Otherwise (resolved `continue`, resolved `direct`, the generic default, or a declared direct flow): skip the issue and the branch — implement and commit on the current branch as it is. If it is a base branch, the checklist presentation already said so.

### Batch mode (default)

Implement every task in one go. Work methodically, keeping changes focused on what the plan requires. Respect the plan's proposed parallelization when it applies, with no more than two subagents working concurrently. Do not run resource-heavy CI checks in parallel; in particular, serialize JVM-based test suites to limit process and memory use.

During implementation, run focused tests for the changed behavior and applicable lint and format checks; do not run full module CI after each task. After the entire plan is implemented, run the full CI task set for each affected module before committing, sequentially when checks are resource-heavy. If the user explicitly asks for full CI at another point, follow that request.

When the implementation and final verification are complete, load the **`create-commit`** skill and follow its workflow to commit only the implementation, tests, memory, and documentation changes. Before committing, verify that the staged file list does not contain the plan file. Provide a brief summary of what was implemented and why, the issue reference (`issue-NNNN`) when there is one, and the model name you are running as so the `AI-assisted-by` trailer is set correctly.

Only after the commit exists and passes its checks, close the plan: flip `Status` to `done` and append one UTC ISO 8601 line to `Review Log` with the issue URL when one exists; otherwise record `done` without inventing an identifier. Never record commit hashes. Leave the plan local and uncommitted. If the commit or its checks fail, do not close the plan.

### Step-by-step mode (on request)

When the user asks for it — "step by step", "task by task", "one commit per task" — loop one task at a time:

- Execute exactly ONE task.
- Run focused tests and applicable lint and format checks for that task. Run full module CI only after the final task, before its commit, or when the user explicitly requests it; serialize resource-heavy checks such as JVM-based test suites.
- Commit it now: load the **`create-commit`** skill and follow it — one commit per task, never two tasks in one commit. Same inputs as always: what and why, the issue reference, your model name.
- After the final task commit, close the plan file (`Status: done`, one `Review Log` line with the issue URL when one exists). Leave it local and uncommitted; never amend the task commit to include it.
- Show the user the result (what changed, files touched, how it was verified).
- WAIT for the user's confirmation before starting the next task.

Never batch in this mode: no two tasks in one commit, and no new task before the user confirms. If a task turns out much bigger than planned, stop and ask the user before splitting it.

## When you are done

After the entire plan is implemented and verified, including the final task in step-by-step mode, if it addresses code review findings, ask whether the user wants the original reviewer to verify the corrections. Use the `question` tool if available; otherwise ask in chat. Wait for the answer. Do not start the follow-up without consent, and do not ask after each intermediate task.

If the user accepts, follow `@review-code`'s follow-up procedure with the review context, decisions, exact correction range or diff and test evidence. If the original reviewer cannot be resumed, say so and use a new reviewer with the same context. If the user declines, stop without starting a review. The follow-up is read-only; further fixes require the user's direction.

End by suggesting the next steps (suggestions, not a required pipeline — any instruction from me overrides them):

- `@review-code` — for a new independent review of the changes.
- `@create-pr` — when the task is done and the branch is ready to merge.

## User input, overrides and additional context

$ARGUMENTS
