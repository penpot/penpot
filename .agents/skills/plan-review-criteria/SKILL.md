---
name: plan-review-criteria
description: Criteria for reviewing implementation plans, including evidence, severity and verdicts. Loaded by the review-plan subagent.
---

# Plan Review Criteria

Evaluate whether the plan can deliver its stated goal safely and whether a skilled implementer can execute and verify it without guessing. Perfect plans do not exist: do not block on personal preferences or missing sections that add no useful information. Apply each criterion in proportion to the plan's scope and risks; explain when a criterion is not applicable.

You are the read-only reviewer. Never edit files, ask the user questions, delegate the review, run tests or builds, or change state. Return one report to the parent, who owns decisions, edits and the final verdict.

## Evidence and scope

- Read the plan, relevant code, project guidance and module memories. Check that cited paths, symbols and proposed commands exist and are appropriate; distinguish verified facts from assumptions and unknowns. Do not invent findings or claim checks were run when they were not.
- Check that tasks serve the stated goal and respect existing requirements and decisions. Identify scope creep, contradictions and dependencies on external work. A consequential change in scope, behavior or tradeoffs needs the user's decision.
- Evaluate the proposed approach even without code snippets: does it solve the problem, fit existing conventions and avoid unnecessary complexity? If the plan includes code, also check its types, signatures and examples.

## Six review axes

### 1. Completeness

Without the task list or conversation, can a new reader follow a concrete case from trigger to outcome before and after the change? Can they explain why the chosen design won over alternatives considered, which guarantees it provides and which tradeoffs were accepted? Flag missing explanations that matter to understanding the design, not missing headings or diagrams as such.

Check that the affected areas, constraints and testing strategy are clear. Require risk, rollback, migration or parallelization details only when relevant.

### 2. Task quality

For each implementation task, use only the plan, repository and project guidance to trace the starting state, required change and observable result. Can a new agent locate the paths and symbols, identify the pattern to reuse, tell what is out of scope and know when to stop? In follow-up rounds, flag binding decisions supplied by the parent but missing from the plan. Judge the content, not the template. For a roadmap, check the boundaries between items and which ones need execution plans instead.

Compare tasks and checks with the design, including its examples and diagrams. Look for two reasonable implementations that fit the text but produce different required behavior. Name the concrete input and differing outcomes. Check for hidden design decisions, independent responsibilities bundled together and dependencies that do not say what the earlier task supplies. Do not block on equivalent local choices or the number of files.

### 3. Architecture and sequencing

Does the approach fit the existing architecture and reuse appropriate facilities? Do dependencies precede their consumers, and can the work be verified as it progresses? Prefer independently testable slices where useful; use checkpoints where risk or coordination warrants them, not at a fixed interval. Flag unrelated work or abstractions that add complexity without helping the goal.

### 4. Risk coverage

Consider relevant edge cases, security, performance, compatibility, data integrity, migrations and external dependencies. Where failure has meaningful consequences, check detection, mitigation and rollback or recovery. Do not invent risks or demand a rollback section for changes that do not need one.

### 5. Actionability and verification

Check the working directory, prerequisites, commands and expected evidence. Could a plausible incorrect change pass all the proposed checks? If so, give the missing case and the observable assertion that distinguishes it. Cover relevant failure paths and invariants. Surface unknowns honestly rather than presenting an unverified command or assumption as fact.

### 6. Proposed solution quality

Assess correctness, clarity, architecture, security and performance of the proposed solution, even when the plan contains no code. For any code sketches, also check boundary cases, names, types and contracts. Preserve intended behavior unless a change is explicitly agreed; prefer the simplest solution that meets the requirements.

## Findings and verdict

Use stable IDs: `F1`, `F2`, … for findings and `Q1`, `Q2`, … for questions that require a user decision. Number each series independently. If a question comes from a finding, cite the finding's ID rather than renaming it. Preserve existing IDs across rounds, including those from code review. Assign unused IDs only to new items.

For each finding, state the evidence, impact, concrete remedy and verification needed. For each question, include real options, consequences and a recommendation.

- **Blocking:** implementation cannot proceed safely, a required guarantee remains unclear or an essential user decision remains open. Explain what blocks it. Missing rationale alone is not a blocker when the contract is clear.
- **Improvement:** recommend a clear correction that preserves the agreed goal, scope and behavior.
- **Optional:** a suggestion that does not prevent implementation. Do not silently expand scope or override the user's decisions.

In the first round, assess the complete plan independently. In later rounds, read the updated file and report each requested ID as verified, still open or dismissed with evidence. Check corrections, disputed findings and affected parts of the design, tasks and tests for inconsistencies or new problems. Do not restart the entire review or reopen settled decisions without new evidence. An explanation from the parent does not fix a gap in the file.

Give a concise verdict on the text you actually read, never on proposed edits:

- **Ready:** no required correction, blocking issue or essential decision remains. An execution plan must not require the implementer to infer scope, contracts or intended behavior from the planning conversation. Readiness of a roadmap is not readiness to execute its outline.
- **Changes required:** specific corrections remain that the parent can make without a user decision.
- **Awaiting decisions:** user decisions are needed before the plan is ready.
- **Blocked:** required work or evidence is missing and cannot be resolved by applying clear improvements or obtaining the current decisions alone.

Do not approve an unresolved blocker. A plan may be ready with optional suggestions; identify them without treating them as required.
