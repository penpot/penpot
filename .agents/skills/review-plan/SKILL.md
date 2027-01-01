---
name: review-plan
description: Review a plan with a read-only reviewer. The parent corrects the plan and requests verification only as needed, up to three rounds.
---

# Review Plan

Review an unimplemented plan with a subagent and improve the plan without implementing it. Use this flow when the user asks for a plan review or invokes `@review-plan`.

Only the parent may edit the specified local plan. Never edit other files, run tests or builds, stage, commit or implement the plan. If the user requests read-only review, report proposed changes without applying them or changing metadata.

## 1. Independent review

Identify and read the complete saved plan. Ask for the path if missing or ambiguous. Do not edit a completed plan; propose a derived plan instead.

Use `select-reviewer` once before the first delegation. Honor an explicit choice (e.g. `@review-plan high`) and keep the selection throughout verification.

Delegate to `general` unless the user specifies a different subagent. Give the reviewer the plan path and instructions to follow `plan-review-criteria` in **read-only mode**, using the repository and its guidance. Withhold the planning discussion and your interpretation in round one: the reviewer must assess what the file conveys on its own. Keep the reviewer session ID and wait for the report before editing.

## 2. Resolve findings in the parent session

After each report, check every finding against the plan, code, available discussion and prior decisions. Compare the design with the original explanations, examples and visuals even if the reviewer found no gaps. Track outcomes by stable ID in the session.

- Correct all valid, actionable findings. Choose the simplest remedy that meets the agreed contract, not necessarily the reviewer's suggestion. Explain rejected findings with evidence and account for deferred optional suggestions.
- Resolve technical questions from evidence. Do not reopen settled decisions without new evidence. If evidence is missing, say what would establish it instead of asking the user to guess.
- Only ask when the choice changes direction, scope, behavior or an agreed guarantee, or when no clear solution follows from the evidence. Explain the practical consequences and recommendation, then use `question` directly (chat if unavailable). No walkthrough or permission prompt. If the user defers a required choice, stop and report it.
- Apply corrections and agreed decisions to the plan itself. Keep reasons, examples, diagrams, tasks and verification consistent. Never invent missing context or silently expand scope.

## 3. Verify only as needed

One reviewer report counts as one round. **Three rounds total by default, including the first, are a ceiling, not a target.** Stop immediately when the current plan stands on its own, all required findings are resolved and no changes or contested findings need verification. A clean first review or successful second review ends the process. Optional suggestions alone do not justify another round.

If verification is needed and rounds remain, resume the same reviewer with the file path, changes, decisions and reasons for disputed findings by ID. Request read-only verification against the actual file and wait for the report. If the original reviewer is unavailable, disclose the substitution and give a replacement the same evidence and prior reports without resetting the count. Return to step 2.

Do not repeat a review with no new edits or evidence to assess. If the file cannot be edited or the review is read-only, report outstanding corrections rather than requesting verification of hypothetical changes. After the last round, still address valid findings, but report any unverified edits or disputes as pending verification. Never start extra rounds without explicit user direction.

## 4. Close the review

Only when the final text is ready and review feedback changed it, follow the plan's metadata conventions. For plans using `Status` and `Review Log`, set `Status: reviewed` and append one UTC ISO 8601 summary for the whole review. Never rewrite entries, record commit hashes or introduce missing metadata. Leave metadata alone for unchanged plans. Metadata alone does not require another round.

Give a concise verdict, path, round count, main changes, decisions and counts of verified fixes, rejected findings and outstanding items. Name unresolved IDs, distinguish blockers from fixes pending verification, and say whether another round would help and why. Recommend `@implement-plan` only for a ready execution plan. For a ready roadmap, suggest `@make-a-plan` for the next eligible item instead.
