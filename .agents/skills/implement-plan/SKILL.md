---
name: implement-plan
description: Execute a ready plan from a file or session context, keeping each task within its agreed scope and verifying its outcome.
slash: true
---

# Implement Plan

Execute a ready implementation plan. It never pushes — the user pushes.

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

Check that the plan defines executable work. If the plan or available review reports show unresolved blockers, required decisions, corrections or pending verification, stop before setup and identify what remains. Do not infer readiness from `Status` alone: an unchanged plan can pass review as `draft`. For a roadmap that needs separate plans, stop and suggest `@make-a-plan` for the next eligible item. Older plans need not use the current template.

Read the tasks in light of the design. If a task or check contradicts the design in a way that changes the outcome, stop and cite both passages and the practical difference. Do not choose one silently or reopen settled decisions just because an alternative is possible.

**Resolve the flow in this order:** (1) explicit user modes and aliases (§2), (2) the project's declared default flow in its `AGENTS.md` or memories, (3) the generic direct default. An explicit mode always beats a declared default; a declared default always beats the generic default.

## 2. Detect the flow (no questions)

Inspect the current branch with `git rev-parse --abbrev-ref HEAD` first — base branch or feature branch decides several defaults below — pick the mode, and announce it in one line before presenting anything. Detection is read-only: nothing is created until the user confirms (step 3). One outcome per mode:

- `standalone`: create a GitHub issue and a branch `issue-NNNN` after the user's confirmation (§4). An explicit `from <base>` with no other mode counts as standalone from that base. On a feature branch without an explicit base, stop to avoid stacking branches. Ask for an explicit base such as `standalone from origin/develop`. This safeguard applies however standalone was chosen (explicitly or by declared default).
- `continue`: keep working on the current branch exactly as-is, creating neither issue nor branch; the branch name provides the issue reference when it follows the `issue-NNNN` pattern.
- `direct` (`direct` / `no branch` / `direct commit`): stay on the current branch as-is, creating neither issue nor branch.
- `no issue` / `without issue`: create no issue. Branch: stay on the current branch, unless the project's declared default defines a no-issue branch (for example `plan-<slug>`), in which case create that branch (§4).

Defaults when the user names no mode: the project's declared default if it has one; otherwise **direct** — no issue and no branch are created, and the implementation and the commit land on the current branch as it is.

## 3. Present the checklist and wait

Before touching the repository, show the user the full picture:

- **The flow**: the resolved mode outcome from §2, stated exactly as execution will perform it — issue created or not, branch created (name and start ref) or current branch stays (name it, and say so when it is a base branch). Never preview a different outcome than §4 will execute.
- **The execution style**: batch or step-by-step (see *Execution modes*).
- **The design you will implement**: briefly explain the outcome and the decisions that constrain execution, including why a relevant alternative was ruled out. Use the plan's example when it clarifies a boundary or tradeoff. Keep this in the same confirmation message; do not repeat the plan or request separate approval.
- A checklist (todolist) of the plan's tasks, in order.

Then WAIT for the user's explicit confirmation. Do not start until you have it. If the plan has no discrete tasks, ask the user how to split it, or propose running it as a single change.

## 4. Execute the plan

Follow the confirmed summary. For a new branch, use the starting ref shown there (`<start-ref>`): the explicit base or `HEAD` by default. If Git fails, stop and report the error.

**Standalone setup** (only when the resolved mode is `standalone`): create the issue with the **`create-issue`** skill, following the project's declared issue flow. Derive the issue title and body from the plan, capture the new issue's number — call it **NNNN** — and create the branch:

```
git checkout -b issue-NNNN <start-ref>
```

If the resolved mode is `no issue` / `without issue`: skip the issue. Create the branch the project's declared default defines for this case (for example `plan-<slug>`, where `<slug>` is the plan title, lowercase and hyphen-separated) from `<start-ref>`; when no declaration defines one, stay on the current branch.

Otherwise (resolved `continue`, resolved `direct`, the generic default, or a declared direct flow): skip the issue and the branch — implement and commit on the current branch as it is. If it is a base branch, the checklist presentation already said so.

### Task boundaries in both execution modes

- Before each task, check its assumptions and required results from earlier tasks against the code in the working tree. Follow the agreed operations and project patterns. Treat examples as illustrative unless the plan fixes the interface or sequence. Do not add nearby refactors or implement deferred work.
- Adapt mechanical details such as a renamed symbol or necessary import only when the same responsibilities, contracts and scope still hold. A failing check calls for investigation and an in-scope fix, never weakening an assertion or skipping a required check.
- **Stop** if a stated stop condition holds, a material premise is false, required evidence is unavailable, or proceeding would require a new design decision, a contract change beyond the plan or broader scope. Report the task ID, the expected and actual state, what remains unverified and the smallest proposed resolution. Wait for direction before continuing. Do not silently rewrite the plan, commit unfinished work or mark it done.
- When delegating, provide the plan or its accessible path, assigned task IDs, relevant constraints and project reading requirements. Point to the design sections and examples that explain the task's guarantees and tradeoffs. Require the same boundaries and stop rules. The delegate reports changes, checks and blockers; the parent verifies the actual diff and owns setup, commits and plan closure.
- Before counting a task as complete, compare its actual diff and focused check results with the design guarantees as well as the task's objective, acceptance cases, exclusions and invariants. Record concise evidence by task in the session, including any adaptations. Passing tests alone do not excuse a scope change. This adds no confirmation step in batch mode.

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
