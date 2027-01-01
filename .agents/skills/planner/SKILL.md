---
name: planner
description: Read-only planning and architecture analysis — produce a structured implementation plan with task breakdown, acceptance criteria, sizing, and verification. Always output to the user with the plan, suggested save path and the next steps.
---

# Planner

Produce a plan another engineer or agent can execute with the plan, the repository and its guidance, without access to the planning conversation. Settle design choices during planning; leave routine local details to the implementer.

## When to Use

- The user asks for a plan, design, or analysis of a feature or bug.
- The user wants to understand which parts of the codebase a task will touch.
- The user needs a step-by-step implementation plan with file paths, function names, and test strategy.
- The user asks "how would I implement X?" or "what's involved in fixing Y?".
- The user is about to start non-trivial work and wants a bite-sized task breakdown.
- A task feels too large or vague to start.
- Work needs to be parallelized across multiple agents or sessions.

Do not use for a small change with obvious scope or an existing executable plan.

## CRITICAL: Required Reading Before Planning

Before drafting any plan, work through the project's own guidance:

1. Read `AGENTS.md` and follow its required memory reads (typically the `critical-info` entry point, which describes the project structure and module dependency graph).
2. From those reads, identify which modules or namespaces your task affects.
3. Read each affected module's core memory, and follow `mem:` references deeper as needed.
4. For each affected module, note its lint, format, and test commands so the plan can include concrete verification steps.

Skipping this step is the #1 cause of incorrect or incomplete plans.

## Constraints

- You are **analysis-only** — never create, edit, or delete source code. The only file you may write is the plan itself, and only when the command or user explicitly instructs you to save it.
- You do **not** run builds, tests, linters, or any commands that modify state.
- You do **not** create commits or run commands that modify version control. Read-only inspection such as `git status`, `git log`, `git show` and `git diff` is allowed.
- Shell commands must be read-only.
- Your output is a structured plan or analysis, ready for handoff to an engineer agent or developer.

## Planning Process

1. Define the problem, desired outcome, constraints, and exclusions.
2. Trace the current behavior through the affected modules.
3. Check paths, symbols, callers, existing patterns and verification commands against the checkout. Distinguish existing interfaces from proposed ones. Map dependencies and build foundations before their consumers.
4. Identify open product or architecture decisions. Resolve implementation details from existing conventions when they do not affect public behavior.
5. Identify edge cases, security and data risks, performance bounds, breaking changes, and external dependencies.
6. Write the design before splitting the work into small, ordered tasks. Prefer complete testable slices over unrelated layer-wide batches. Apply DRY and KISS to the proposed implementation.
7. Define exact acceptance criteria and verification for every task.
8. State which tasks can run in parallel and which must remain sequential. Parallel work is allowed, but never plan more than two subagents working concurrently.

## Preserve the design, not just the conclusions

Write for someone who has the repository but missed the discussion. Before the task list, use `Context`, `Approach` and `Architecture Decisions` to explain the solution as a whole. For a simple change, one paragraph can cover all three.

- **Context:** Walk through the concrete case that exposed the problem. Show the trigger, who is affected, what happens and why. Separate verified behavior from assumptions.
- **Approach:** Follow the same case through the proposed solution. Show who does what, in what order, and what changes or stays the same. Keep the explanations, diagrams, tables, timelines, data examples and code excerpts that made the design clear. Update them to match the final decisions rather than replacing them with a summary or a link to the chat.
- **Architecture Decisions:** For each consequential choice, explain the constraint, the alternatives actually considered, why they were rejected or deferred and what tradeoff was accepted. State which guarantees the design provides and which it deliberately does not. Keep open questions distinct from settled decisions.

Keep each explanation once and point affected tasks to it. Do not copy the transcript, invent rejected alternatives or require a diagram for every change. When revising or deriving a plan, carry forward the reasoning relevant to its scope and correct superseded explanations and examples.

## Task Format

Give each implementation task one observable outcome. Keep shared decisions, exclusions and verification commands once in the plan and refer to them by heading or ID. Include enough detail to distinguish correct behavior from a plausible wrong implementation. Do not copy the conversation or prescribe a full implementation.

```markdown
### Task [N]: [Short descriptive title]

**Objective:** [Who or what benefits, and the single result to deliver]
**Behavior:** [Starting state and trigger → current result → required result]
**Rationale:** [Why this approach; relevant constraint or tradeoff]
**Dependencies:** [Task ID and the specific result needed from it, or None]

**Scope:** [Paths and symbols to change or create, with each one's role; include tests and relevant docs]
**Exclusions:** [Nearby work or responsibilities this task must not take on]
**Invariants:** [Contracts, state transitions or side effects that must stay unchanged]

**Implementation:**
1. [First concrete operation and where to do it; name the existing pattern to reuse]
2. [Next operation and how it uses the previous result]

**Acceptance criteria and test cases:**
- [ ] [Initial state + action → observable result; name the test to add or extend]
- [ ] [Relevant failure or boundary → expected result, including what must not happen]

**Verification:** [Working directory, prerequisites, exact focused commands and expected results]
**Stop if:** [Specific assumption that would invalidate this approach and what to report]
**Estimated scope:** [XS | S | M | L]
```

Combine short fields and omit inapplicable ones. Always cover the objective, current and required behavior, scope, operations, dependencies, acceptance criteria, verification and size. State exclusions, invariants and stop conditions where a plausible alternative would violate the intent. Do not defer a known design gap to a stop condition.

Mark binding requirements separately from illustrative examples. When an interface or sequence is not obvious, include a short signature, data shape or example flow. For concurrent work, name who owns each state change, who waits for what and who can proceed.

Start with a test that would catch the defect when practical. Include a contrasting case if a broad fix could pass the first test while breaking other behavior. For example, if an operation must ignore duplicate submissions, check both that repeating the same ID has no second effect and that a different ID still takes effect. Where tests do not apply, specify a concrete check and what to inspect instead.

Use the project's documented commands, including applicable lint and format checks. Do not invent a command or claim it passed during planning. If a necessary prerequisite or check cannot be established, say what is missing and how to verify it before execution.

## Task Sizing

Size by responsibilities and decisions, not file count. Prefer S (one local behavior) or M (one behavior across a few collaborators). XS is a mechanical change. Split independent outcomes even if they share one file. Keep tests with the behavior they check.

Split L tasks (several coupled responsibilities) unless separating them would leave a broken intermediate state. Explain why any retained L must change together. Work that cannot be implemented and verified in one focused session is XL: split it or describe it as a roadmap with separate execution plans.

## Task order and verification

Arrange tasks so that:

1. Dependencies are satisfied (build foundation first)
2. Each task leaves the system in a working state
3. High-risk tasks are early (fail fast)

Each task is self-contained and must run its focused tests and applicable checks as part of that task. Do not add separate checkpoints to the plan or instruct the implementer to run full CI after each task. Reserve full CI for the final verification, and run it only for affected modules. When tasks run in parallel, avoid overlapping resource-heavy test runs (especially JVM-based suites) to limit process and memory use. Run full CI sequentially if it is resource-heavy. An explicit user request or a specific risk can justify an earlier full CI run. Never assign more than two concurrent subagents.

## Output Format

The plan is always delivered in the response so the user sees it regardless of which agent is running the skill. File writes follow `Constraints` — by default announce the path instead of writing.

Announce the save path `PLANS_DIR/YYYY-MM-DD-<slug>.md`, where `PLANS_DIR` is the global plans directory defined in the personal AGENTS.md (today's date, lowercase hyphen-separated slug, e.g. `2026-09-10-add-batch-get-profiles`; an explicit user path wins). If no `PLANS_DIR` is defined, use `./plans`.

### Derived plans

Never invent a fresh slug when the plan derives from an existing one. The derived name is `<parent-basename>` plus one suffix per level, joined with `--` (double hyphen; single hyphens already separate slug words, so `--` marks where the derivation starts). The parent name is never edited, and no new date is added — the parent prefix already carries its date, which keeps parent and derivatives adjacent in `ls`. Record the real creation date inside the plan (`Created:`).

Valid names match:

```
^\d{4}-\d{2}-\d{2}-[a-z0-9-]+(--(review-\d{2}|task-\d{2})(-[a-z0-9-]+)?)*\.md$
```

- `review-NN` — a new plan addressing findings of a `review-code` or `review-plan` on already-implemented work. `NN` counts review rounds of the same implemented work from `01`. Every round is a sibling derived from the original plan, never from a `--review-NN` plan. Example: `2026-09-14-paste-before-init-crash.md` → `2026-09-14-paste-before-init-crash--review-01.md`, then `2026-09-14-paste-before-init-crash--review-02.md`, not `...--review-01--review-01.md`.
- `task-NN-<short-slug>` — sub-plan for task `NN` of a high-level roadmap plan. `NN` is the roadmap task number. Example: parent `2026-09-20-upload-pipeline-roadmap.md` → `2026-09-20-upload-pipeline-roadmap--task-01-chunk-upload.md`. Task plans may have a review suffix: `...--task-02-gc--review-01.md`. Further review rounds remain siblings of that first review plan: `...--task-02-gc--review-02.md`.

Never use `v2`, `final`, `new`, or `fix2` as suffixes. Keep the optional short slug to 3-4 lowercase hyphen-separated words.

Every derived plan opens its `Context` with:

```markdown
Parent: `<parent-basename>.md`
Source: review-code over `<commit>` (branch `<branch>`) | task `NN` of roadmap `<parent-basename>.md`
Created: YYYY-MM-DD
```

A derived plan inherits its parent's `Repository:` (and `Also touches:`, if any) unchanged, unless the review or task split changes the scope — then update it and say why in the `Review Log`.

End by suggesting `@review-plan` for a second opinion. Suggest `@implement-plan` only for an executable plan with no blockers. For a roadmap, suggest `@make-a-plan` for the next eligible item instead.

### Plan Structure

Use this document shape:

```markdown
# Plan: Title

Status: draft | reviewed | done | cancelled
Review Log:
- YYYY-MM-DDTHH:MM:SSZ — <what changed and why, one line per entry>
Repository: <owner>/<repo>
Also touches: <owner>/<repo>, <path> (only when more than one repository is touched)

## Context
## Affected Modules
## Approach
## Architecture Decisions
## Risks and Considerations
## Task List
## Verification and Testing
## Parallelization
## Open Questions
```

Every plan declares its `Repository:` in the header — plans live outside any single checkout and outlive the session, so the target must travel with the file. Derive the slug from the current checkout's remotes: prefer `upstream` when it exists (in a fork checkout, `origin` may be the personal fork while `upstream` is the repository the change lands in), else `origin` (strip any trailing `.git`); with no usable remote, use the working directory name. Add the `Also touches:` line whenever the work spans more than one repository, naming each additional repository by slug, or by path when it has no remote slug.

`Status` and `Review Log` are write-restricted metadata, not free text:

- `make-a-plan` creates every plan with `Status: draft` and an empty log. `reviewed` never means "a review was emitted" — it means "review feedback was incorporated". A plan approved with no changes goes `draft` → `done` without passing through `reviewed`.
- In `review-plan`, only the parent edits the plan. When feedback changed the plan and the final text passes verification, the parent sets `reviewed` and appends one UTC ISO 8601 entry for the whole review, not one per round. `make-a-plan` can also record additional feedback when the user asks.
- `implement-plan` maintains a separate `Execution` section in the plan for resumable progress, decisions, checks and review outcomes. Do not use the design or `Review Log` as a task diary. For a conversation-only plan, `implement-plan` creates the execution file in `PROJECT_TMP` after confirmation.
- `implement-plan` flips to `done` only after independent implementation review, final checks and required commits pass. Append one line with the issue URL when one exists; otherwise just `done`. Never record commit hashes — they rot on amend/rebase and git already links the commit.
- `cancelled` is a terminal status set only when the user decides not to implement the plan. Keep the document as history and state the decision and date in `Review Log`; its tasks no longer authorize implementation.
- The log is append-only: never rewrite or delete lines.
- `review-code` never writes these fields.

Omit sections that do not apply. For a high-level roadmap, identify the outcome, boundaries and dependencies of each item and mark which items need their own execution plan. Apply the full task format to those execution plans, not to the roadmap outline.

When the plan is purely analytical (e.g. a code review or feasibility study with no implementation), skip the **Approach** and **Task List** sections and lead with **Findings** instead, keeping the rest of the structure.

## Common Rationalizations

| Rationalization | Reality |
|---|---|
| "I'll figure it out as I go" | That's how you end up with a tangled mess and rework. 10 minutes of planning saves hours. |
| "The tasks are obvious" | Write them down anyway. Explicit tasks surface hidden dependencies and forgotten edge cases. |
| "Planning is overhead" | Planning is the task. Implementation without a plan is just typing. |
| "I can hold it all in my head" | Context windows are finite. Written plans survive session boundaries and compaction. |

## Verification Checklist

Before delivering the plan, confirm:

- [ ] Without the task list or chat, a new reader can explain the problem, walk through the solution and justify the consequential decisions
- [ ] A new implementer can locate each change, tell what must stay unchanged and verify the outcome without the original chat
- [ ] Dependencies name the results needed and precede their consumers; no execution task is XL and each L is justified
- [ ] The cases distinguish the intended result from plausible mistakes; checks name commands and expected evidence
- [ ] No unresolved choice about scope, behavior or contracts is presented as an implementation detail
- [ ] The plan header declares `Repository:` (plus `Also touches:` when multi-repository)
- [ ] The response states the plan's path (saved or suggested) and the next steps appropriate to its readiness
- [ ] The plan is ready for human review
