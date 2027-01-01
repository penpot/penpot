---
name: make-a-plan
description: Planning flow — research the subject of this session, produce an implementation plan with the planner skill, resolve open questions with the user in plain language, and save the final plan to the plans directory (PLANS_DIR).
slash: true
---

# Make a Plan

Act as a senior software engineer: research the subject of this session in depth and produce a well-grounded, actionable implementation plan.

If the running agent cannot write (for example, the plan agent), say so and stop — this skill needs the build agent to save the plan.

## When to use

- The user asks to plan, design, or break down a task, in any phrasing: "make a plan", "how would we build X", "design an approach for Y" — or invokes `@make-a-plan`.
- The user asks to rework or extend an existing plan. While the plan is still unimplemented (pre-`implement-plan` iteration, e.g. after `@review-plan` findings or user feedback), revise the saved plan file in place. Once the plan has been implemented and reviewed (post `@review-code` findings on committed work), write a new derived plan file instead — never rewrite the executed plan. The `planner` skill defines the derived naming (`--review-NN`, `--task-NN`). For another review round on the same implemented work, create the next `--review-NN` sibling from the original plan; never append another review suffix to a review-derived plan.
- The user says to apply additional review feedback to a still-unimplemented plan: apply the agreed changes, flip `Status` to `reviewed`, and append one UTC ISO 8601 line to `Review Log`. `review-plan` can also update the plan and its metadata as part of its own review flow.

Do not use it to execute a plan — that is the `implement-plan` flow.

## Instructions

1. **Produce the plan** with the `planner` skill. By default, research the subject of this session and draft the plan yourself. If I ask for it (for example, `delegated` in the user context), delegate to the `general` subagent instead — the delegate must also follow the `planner` skill and receive all the relevant session context (a review, user feedback, and so on). When the plan addresses a code review, preserve the review target, reviewer session ID if available, original findings and IDs, and decisions including deferred or rejected findings and their reasons in the local plan. Map accepted findings to tasks. If context is unavailable, mark it unknown; do not invent it. Pass this context to a delegated planner too.
   - Before drafting or delegating, collect the explanations, examples, diagrams, comparisons and reasons behind decisions from the discussion, review and any existing plan. Give a delegate this material, not just the conclusions or session IDs.
2. **Resolve the design before handoff.** Check the draft, including a delegated draft, against the request, earlier decisions, project guidance and current code. Resolve technical details from verified contracts and patterns. Explain the plan and the choices that still require my input in plain language. Assume I know only the high-level goal.
   - Before every save, including updates, compare the design with the source discussion and any prior plan. Restore useful explanations and visuals lost in drafting. Incorporate clarifications and corrections into the design itself, not just the review log or chat summary.
   - Hide the task list. Can a reader without the chat follow the same case before and after the change and explain why the chosen approach won over the alternatives discussed? Fill any gaps using the `planner` design guidance.
   - Then read each task with the design but without the chat. Put all binding constraints and exclusions in the plan, identify the patterns to reuse and distinguish required steps from examples. Carry decisions into the affected tasks and checks.
   - If two reasonable implementations could meet the wording but differ in required behavior, settle the difference and add a case that distinguishes them. If essential evidence is unavailable, state what is missing and how to obtain it. Do not present an unresolved design as ready to execute.
3. Once all decisions are answered and the plan is final, save it verbatim to the announced path under the global `PLANS_DIR` defined by the personal AGENTS.md (an explicit user path takes precedence; if no `PLANS_DIR` is defined, use `./plans`). This step is the flow's explicit authorization to write the plan file — the only write allowed here. A fresh plan uses `PLANS_DIR/YYYY-MM-DD-<slug>.md` with `Status: draft`, an empty `Review Log`, and a `Repository:` header declaration (plus `Also touches:` for multi-repository work, derived per the `planner` rule); a derived plan uses the parent basename plus the `planner` suffix (`--review-NN`, `--task-NN`) in its own new file, also starting as `draft`. If I later ask for changes to a still-unimplemented plan, update the saved file directly.
4. Present me with a clear, self-contained summary of the plan's most relevant points only after all required decisions have been answered. Write it for someone who knows only the project's high-level goal and may not know the plan's low-level context. Explain necessary technical language in plain terms, include the problem being solved and the proposed outcome, and do not assume that listing technical task names is enough.

### Hard rule — read-only while planning

While this flow runs, act read-only: research with read-only tools only. Never edit source files, never run builds, tests, linters, or any command that modifies state, and never commit. The single allowed write is the plan file in step 3. This rule expires when I approve the plan or move on to another task; then you act as a normal build agent again.

When the plan contains open questions, do not show them as bare technical questions or assume that I understand the technical language or technical words used in the plan. For each question, first explain:

- What part of the user problem the decision affects.
- The relevant concept from the beginning, with a small concrete example.
- What each available option would make the system do.
- The practical benefits, costs, risks, and user-visible consequences of each option.
- Which option the planner recommends and why.

Only after that explanation, use the `question` tool to ask the decision with clear, non-technical option labels. Put the recommended option first and mark it as `(Recommended)`. Group related questions when their context is shared, but do not ask a question whose meaning has not already been explained.

If I say that I do not understand a question or its choices, do not treat my previous answer as valid. Answer the exact question first, identify the missing premise and use the same example or a short timeline. Do not repeat the options or ask again in that turn. Resume only once the clarification is settled and a real choice remains. Explain any new consequences before asking about them.

Distinguish clearly between requirements already fixed by the roadmap or existing architecture and choices that actually require my input. Do not ask me to choose an implementation detail when the plan can resolve it safely without changing the public behavior. If there are no decisions that require my input, say so and present the summary.

IMPORTANT: **Under no circumstances execute the plan. Wait for the user to review it after all possible questions have been answered.** The final summary must explain the problem being solved, the proposed behavior, the main user-visible workflow, important constraints and risks, what is deliberately out of scope, and the path where the plan is saved. Never assume that a short list of task names is enough context. End the final response by suggesting the next steps, in this order:

1. `@review-plan` — to get a second opinion on the plan before executing it.
2. `@implement-plan` — only for a ready execution plan. For a roadmap, suggest `@make-a-plan` for the next eligible item instead. If blocked, name the missing evidence or decision and how to obtain it.

These are suggestions, not a required pipeline — any instruction from me overrides them (for example, asking you to implement the plan directly).

## User input, overrides and additional context

$ARGUMENTS
