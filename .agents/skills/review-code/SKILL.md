---
name: review-code
description: Code review flow — review a diff, PR, or code change, delegating the review to a subagent that follows the code-review-criteria skill. Use it when the user asks to review code or a PR, in any phrasing.
---

# Review Code

Act as a senior software engineer and perform a thorough code review.

## When to use

- The user asks to review code, in any phrasing: "review this diff", "review the PR", "check my changes", "code review" — or runs `@review-code`.
- A commit, branch, PR, or diff is ready and the user wants it assessed before merge.

## Instructions

1. **Determine what is being reviewed** from the user context: a working-tree diff, a commit range, a branch, a PR (number or URL), or specific files. If the target is ambiguous, ask before reviewing.
2. For a new independent review, use `select-reviewer` once before delegating (e.g. `@review-code high` uses the current model with `high`). For verification of prior corrections, go directly to **Follow-up after implementation**. Delegate a new review to a fresh `general` session unless the user specifies another subagent. Supply the exact target, goal, contracts, relevant decisions, requested focus and available evidence, not the verdict you expect. Include the read-only rules below and these instructions:
   - Load `code-review-criteria` and follow its process and output format.
   - Read `AGENTS.md` and the required memories for the code being reviewed.
   - Return the complete report with stable IDs, evidence, limitations and a verdict. Do not edit or ask the user questions.
   - Use prior results or CI evidence first; state any limits on verification.
   - Do not invent problems: every finding must be real and actionable.
   - Missing required tests are a finding, not a suggestion.
   - For each finding, give a concrete remedy and the verification it needs. If a user decision is needed, include the real options and a recommendation in that finding. Do not pause to ask during the review.
   - Prioritize by impact: one structural issue outweighs ten nits, and "this could be better" is not a finding — say why and how.
   - Inspect generated files and lockfiles when relevant to the change, its dependencies or security; exclude unrelated working-tree modifications.
3. Wait for the report. The parent checks findings against the actual change, agreed contracts, earlier decisions and available evidence. If new evidence or a specific discrepancy needs clarification, resume the same reviewer with the affected IDs and evidence. Do not repeat the review without a reason or start an automatic correction loop.
4. Present a concise verdict and every finding with its original ID, context, evidence, consequence and recommendation. Distinguish confirmed defects, open choices and missing evidence. For disputed or dismissed findings, state the reviewer's claim and the parent's objection and evidence. Explain any difference in verdict. Never silently omit, renumber or implement a finding. Retain the selection, reviewer session ID when available, exact target, full report and dispositions in session context.
5. If no findings remain actionable, say so and stop. Otherwise, use `question` if available (ask in the conversation if not) to offer these next steps:
   - **Walk through findings:** start `@issue-walkthrough` only if the user chooses it. Pass the IDs, goals, examples, evidence, disputed points, decisions and practical consequences. Let the walkthrough offer planning or stopping once it has recorded the decisions.
   - **Prepare a plan directly:** offer `@make-a-plan` only when its scope and the project's rules allow it. Pass the same context plus the review target, reviewer session ID when available, reasons and relevant comparisons. Do not treat undecided recommendations as agreed.
   - **Stop:** end the review without edits. Any direct correction belongs to a separate task after the review.

### Do not review a review

Review code changes, not a review report, findings, or a plan derived from findings. To verify corrections, follow the procedure below and resume the original reviewer against the corrected code and the original findings. If the original reviewer cannot be resumed, delegate verification of those corrections with the original review context; do not start a fresh review of the review report. If the user requests another review round after fixes, review the new code changes and keep any resulting plan as the next sibling review round of the original plan, not as a child of the previous review plan.

### Follow-up after implementation

When the user agrees to verify corrections, resume the original reviewer using its session ID without another selection menu. Give it the original review target and findings, and the exact correction commit range or diff. Include decisions, the plan, and verification evidence if they exist. Require it to inspect the actual corrections and evidence, not rely on its earlier context alone. State what cannot be verified rather than assuming a result. If the original session is unavailable or cannot be resumed, disclose the replacement and delegate with the same context and original selection when known. Ask for missing information only if needed to identify the review or check the correction.

The reviewer follows `code-review-criteria` and remains read-only. It reports each original finding with its unchanged ID as **resolved**, **pending**, or **not addressed** (including the agreed reason); report any new problems with new, non-conflicting IDs. For pending and new problems, give evidence, a remedy, appropriate verification and any user decision as in the original review. Summarize separately whether all agreed corrections are resolved and whether any findings remain, including deferred findings. Do not equate deferred with resolved. Present the result without implementing fixes; the user chooses whether to iterate, request an independent review, or stop.

### Hard rule — read-only while reviewing

Neither parent nor reviewer may fix findings, edit files, commit, run tests, builds, lint, formatting or CI during review or follow-up, including in an isolated worktree. Inspect the diff and existing evidence. When evidence is insufficient, name the missing check and the observable outcomes that would settle the question. Do not present an unverified hypothesis as a confirmed defect.

## Posting as a GitHub comment

Post only when the user asks for it explicitly; otherwise keep the review in the session. PR comments go in English, with this minimal structure:

1. **Intro line** — one sentence: what was found and the overall tone. No greetings.
2. **`## Main issues`** — one subsection per required finding: what breaks, the failure circumstances, and the minimal fix (code snippet when useful). Missing required tests belong here, not under minor suggestions.
3. **`## Minor suggestions`** — one bullet per minor finding: file/function, problem, concrete remedy.
4. **Closing** — optional and short. Cut it when it adds nothing.

Reference every finding by its ID (`F1`, `F2`, … from `code-review-criteria`) so follow-up replies can point to findings unambiguously.

## User input, overrides and additional context

Take the review target, focus, and overrides from the user's message.
