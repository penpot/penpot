---
name: implement-plan
description: Execute a ready plan from a file or session context, keeping each task within its agreed scope and verifying its outcome.
slash: true
---

# Implement Plan

Execute a ready implementation plan. It never pushes — the user pushes.

Default to autonomous execution after initial confirmation, one independent review of the complete change and one final commit. Interaction and commit frequency are independent.

## Plan file handling

Use the saved plan itself as the execution record. Never stage or commit the plan or fallback file, change ignore rules or force either file into a commit. Only the parent updates the record.

If the plan exists only in the conversation, after initial confirmation create `PROJECT_TMP/YYYY-MM-DD-NN-IMPLEMENT-<SLUG>.md` without another prompt. Follow the personal AGENTS.md naming and privacy rules, use the next unused sequence and announce the path. If `PROJECT_TMP` is undefined, use the system temporary directory. Include the repository, agreed design, reasons, useful examples, constraints, ordered tasks and verification from the conversation, not just a progress list. Use the `planner` header and log conventions. Reuse this file on resume.

Maintain a compact `## Execution` section separate from the design and `Review Log`. Update it after setup, each task and material decision, each review round and before any pause or stop. Keep the current state, not a chat transcript:

- Repository, branch, issue if any, confirmed interaction and commit policy, starting branch or ref, pre-existing changes and how to identify the implementation range in Git. Record the starting commit's subject and author timestamp; for per-task commits also note the first task commit's subject so its parent can be checked. Keep hashes out of the file.
- Completed task IDs with outcomes, focused checks and results; work in progress, decisions and reasons, deviations, blockers and the next concrete action. Distinguish implemented, verified and committed work.
- Before the first task, record the confirmed reviewer selection (default delegation or exact model and optional variant). Reuse it on resume without a new menu. Track review scope, reviewer session ID when available, rounds used, outstanding findings and verification status. Keep original code-review findings separate from implementation review findings.

## When to use

- The user asks to implement or execute a plan, in any phrasing: "implement the plan", "execute it", "go build it" — or runs `@implement-plan`.
- A ready, reviewed plan is in the session context or a plan file path was given (typically after `@make-a-plan` or `@review-plan`).

Do not use it to produce plans — that is the `make-a-plan` flow.

For a plan derived from a code review, retain its review target, reviewer session ID, original findings and decisions. Record the starting revision and the exact commits or diff produced by this implementation, plus test evidence, in session context for follow-up. Do not put commit hashes in the plan file.

## 1. Read the plan first

Identify the plan to execute — from the file path the user gave, the arguments, or the session context. Read it completely. Read the required memories before writing any code, following the project's required reads (AGENTS.md governs this; typically `critical-info` and the core memory of every module the plan touches, plus deeper memories they reference). Check the plan's declared `Repository:` against this checkout (slug derived preferring `upstream`, else `origin`): when the plan declares a primary repository and this checkout is neither it nor listed in its `Also touches:`, stop and say so before executing — legacy plans without the declaration proceed as before.

Check that the plan defines executable work. If the plan or plan-review reports show unresolved blockers, required decisions, corrections or pending verification, stop before setup and identify what remains. Do not infer readiness from `Status` alone: an unchanged plan can pass review as `draft`. For a roadmap that needs separate plans, stop and suggest `@make-a-plan` for the next eligible item. Older plans need not use the current template.

On resume or after context compaction, reconcile `Execution` with the checkout, Git history, working tree and actual code. Recover the full change boundary, including uncommitted work. Never assume a moving ref still denotes the starting revision. If ownership, scope or progress is ambiguous, stop and explain the discrepancy. Resume the next unfinished action, including pending implementation review or verification, without repeating setup, completed commits or prior approvals. Honor outstanding confirmation gates and review limits.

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
- **Interaction**: autonomous unless the user asks for step-by-step or task-by-task pauses.
- **Commits**: one final commit unless the user requests one per task. Per-task commits do not imply pauses, and pauses do not imply per-task commits.
- **Review**: the final independent review and any earlier design checkpoint explicitly identified in the plan.
- **The design you will implement**: briefly explain the outcome and the decisions that constrain execution, including why a relevant alternative was ruled out. Use the plan's example when it clarifies a boundary or tradeoff. Keep this in the same confirmation message; do not repeat the plan or request separate approval.
- A checklist (todolist) of the plan's tasks, in order.

If the plan has no discrete tasks, agree on a split or propose a single change before asking to start.

After presenting the checklist, use `select-reviewer` in `implement-plan` mode to combine reviewer selection and start approval in one `question` prompt. An explicit reviewer choice skips the menu, not approval. Wait for explicit approval before §4. If declined, stop without making changes. Do not interrupt execution later to choose a reviewer.

## 4. Execute the plan

After approval, announce that plan execution is starting. Describe the reviewer selection in the future tense: the independent review will follow the last task, with earlier reviews only at explicit plan checkpoints. Do not imply that delegation has begun.

Follow the confirmed summary. Initialize the execution record and identify pre-existing changes. For a new branch, use the starting ref shown there (`<start-ref>`): the explicit base or `HEAD` by default. Capture the actual starting revision in session context before implementing. Record setup as it succeeds, including an issue created before a branch failure. If Git fails, stop and report the error.

**Standalone setup** (only when the resolved mode is `standalone`): create the issue with the **`create-issue`** skill, following the project's declared issue flow. Derive the issue title and body from the plan's problem and design, excluding private execution notes. Capture the new issue's number — call it **NNNN** — and create the branch:

```
git checkout -b issue-NNNN <start-ref>
```

If the resolved mode is `no issue` / `without issue`: skip the issue. Create the branch the project's declared default defines for this case (for example `plan-<slug>`, where `<slug>` is the plan title, lowercase and hyphen-separated) from `<start-ref>`; when no declaration defines one, stay on the current branch.

Otherwise (resolved `continue`, resolved `direct`, the generic default, or a declared direct flow): skip the issue and the branch — implement and commit on the current branch as it is. If it is a base branch, the checklist presentation already said so.

### Task boundaries in both execution modes

- Before each task, check its assumptions and required results from earlier tasks against the code in the working tree. Follow the agreed operations and project patterns. Treat examples as illustrative unless the plan fixes the interface or sequence. Do not add nearby refactors or implement deferred work.
- Adapt local details, reuse existing equivalents or reorder independent work only when responsibilities, guarantees, scope and required dependencies stay intact. Record the reason. A failing check calls for investigation and an in-scope fix, never weakening an assertion or skipping a required check.
- **Stop** if a stated stop condition holds, a material premise is false, required evidence is unavailable, or proceeding would require a new design decision, a contract change beyond the plan or broader scope. Report the task ID, the expected and actual state, what remains unverified and the smallest proposed resolution. Wait for direction before continuing. Do not silently rewrite the plan, commit unfinished work or mark it done.
- When delegating, provide the plan or its accessible path, assigned task IDs, relevant constraints and project reading requirements. Point to the design sections and examples that explain the task's guarantees and tradeoffs. Require the same boundaries and stop rules. The delegate reports changes, checks and blockers; the parent verifies the actual diff and owns setup, commits and plan closure.
- Before counting a task as complete, compare its actual diff and focused check results with the design guarantees as well as the task's objective, acceptance cases, exclusions and invariants. Passing tests alone do not excuse a scope change.

### Task loop

Respect dependencies and planned parallelism, with at most two concurrent subagents. Serialize resource-heavy checks, especially JVM suites. Run focused tests and applicable lint and format checks for each task. Reserve full module CI for final verification unless explicitly requested earlier.

Do not review every task independently. Only bring forward a review when the plan identifies a foundational contract whose late correction would require substantial rework. Review that boundary before building its consumers, using the read-only procedure below. This does not replace the final review.

For per-task commits, commit each verified task separately before moving on. For a single commit, leave changes uncommitted until final verification. For every commit, use `create-commit` with the change, rationale, issue reference if any and model ID. Check the staged scope and exclude unrelated changes and execution records. Never rewrite previous task commits to incorporate later fixes.

In step-by-step mode execute exactly one task at a time, show the result, files and checks, then wait for explicit confirmation before the next task. Ask before splitting an unexpectedly large task. Otherwise proceed autonomously within the confirmed scope.

## 5. Independent implementation review

Announce the start of a checkpoint or final review only immediately before launching its reviewer. Name the milestone reached and the selected model and effort or default delegation.

Use the confirmed selection for each planned checkpoint and the final review. For the final review after all tasks, start a fresh `general` reviewer session, not the plan reviewer, an implementer or the original code reviewer. Use `code-review-criteria` directly, not the `review-code` workflow. Require read-only inspection: no edits, commands that change state, tests, commits or questions to the user. Wait for the report before making changes.

Supply the plan, complete change from the actual starting revision (all task commits, staged, unstaged and new files, excluding unrelated work) and check evidence, not the plan reviewer's conclusions. Ask for findings by stable ID on design fidelity, cross-task consistency, duplicate responsibilities, obsolete paths, regressions, test gaps, documentation and memories.

The parent evaluates findings against evidence and prior decisions, explains dismissals by ID and investigates missing evidence during implementation before treating a hypothesis as a defect. Fix valid issues and rerun affected checks. Explain the goal and practical tradeoffs before using `question` for decisions that change the contract, scope or agreed guarantees, not routine fixes. Resume the same implementation reviewer to verify corrections and disputed findings by ID against the actual changes. If unavailable, disclose the replacement and pass the prior evidence and findings without resetting the count.

Stop as soon as the change is clear of required fixes and pending verification. Allow at most three reports per review, including the first. If blockers or unverified corrections remain, record them, recommend the next action and stop without closing the plan. Do not start extra rounds without explicit direction.

## 6. Final verification and closure

Run full CI for every affected module after review, serializing heavy checks. If fixes change reviewed behavior, repeat affected checks and obtain verification within the remaining review budget before rerunning final CI. Never close on failed checks.

After verification, create the single final commit or, in per-task mode, a separate follow-up commit for any cross-task corrections. Do not create an empty commit. Only after all required commits pass their checks, update `Execution`, set `Status: done` and append one UTC ISO 8601 `Review Log` line with the issue URL if available, otherwise `done`. Leave the record uncommitted.

## When you are done

Summarize the implemented design, deviations and decisions, review rounds and outcomes, checks and limitations, commits and record path. Say whether further review would help and why.

After the entire plan is implemented and verified, including the final task in step-by-step mode, if it addresses code review findings, ask whether the user wants the original reviewer to verify the corrections. Use the `question` tool if available; otherwise ask in chat. Wait for the answer. Do not start the follow-up without consent, and do not ask after each intermediate task.

If the user accepts, follow `@review-code`'s follow-up procedure with the original review context, decisions, exact correction range or diff and test evidence. The follow-up is read-only; further fixes require the user's direction. Afterward the parent records the separate outcome in `Execution` (declined, unavailable, or verified by original or replacement reviewer with resolved and outstanding IDs). `done` describes the implementation, not approval by the original reviewer. If declined, record that and stop.

Suggest `@create-pr` when the task is done and the branch is ready to merge. Do not start a second independent review automatically.

## User input, overrides and additional context

$ARGUMENTS
