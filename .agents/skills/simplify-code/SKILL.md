---
name: simplify-code
description: Review code for unnecessary mechanisms, confusing names, misplaced responsibilities and scope creep. Use for simplification requests or an explicit naming, abstractions or scope pass. Read-only by default.
---

# Simplify code

## Set the boundary

- Read the repository instructions, required memories and relevant module contracts. If the project provides `mem:design/simplicity`, use it as the design reference. Do not require a memory system in other projects.
- Accept a path, namespace, symbol, branch comparison or a combination with `naming`, `abstractions` or `scope`. Resolve names to source before drawing conclusions. A focus narrows the findings, not the context needed to verify them.
- With no target, review the current changes. Include staged and unstaged work, identify untracked files separately and distinguish local edits from committed changes. For branch work, verify the intended target and use its merge base with HEAD, not the same-name tracking branch. Ask if the target is ambiguous. For a named module, inspect its current behavior even when there is no diff.
- Stay read-only: no edits, staging, commits, tests, lint, formatting or CI. Do not reset the checkout to inspect an earlier version. Use existing results only with their source and scope.

## Trace before proposing

1. State the requested outcome. Trace one real operation from caller to observable effect, including failure paths that affect the decision. Separate the prior contract, what the change adds and what the user actually requested.
2. For each candidate, identify the failure it prevents, when it occurs and which layer already protects against it. Check callers, constraints, configuration, tests and relevant release contracts. Mark assumptions as unverified. A new test alone cannot justify a new requirement.
3. Consider removing the mechanism first. Walk through the same operation without it. Check for lost permissions, ordering, recovery, compatibility or data guarantees. If removal fails, identify the smallest part that must stay.
4. For naming, compare the state before and after the operation and trace the term through public contracts and persisted values. For abstractions, compare guarantees and reasons to change. For scope, try to reproduce the need without the proposed feature.
5. Search for the same pattern across the agreed scope. Check counterexamples before recommending a blanket change. Separate independent work rather than expanding the review.

## Return decisions

- Lead with the most consequential decision. Group repeated instances by cause. Use **Remove**, **Simplify**, **Rename**, **Consolidate**, **Separate**, **Defer** or **Keep** only where useful. No quota: report no actionable changes when appropriate.
- For each finding give the location, trigger, evidence, current behavior, concrete replacement and the guarantee to preserve. Name proposed symbols and give a small before/after example when useful. Identify a regression case that distinguishes the two designs. For **Keep**, show what breaks without the mechanism. For **Defer**, give a named follow-up and its boundary.
- Follow the user's proposal format when available. Distinguish observed behavior from code inspection. Ask for approval before implementation; do not turn a review into a plan or change files as part of this skill.
