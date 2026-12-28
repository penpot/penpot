---
name: issue-walkthrough
description: Walk through findings or open questions one decision at a time. Record clear resolutions without asking. Return decisions to the calling review or offer to prepare a plan where appropriate. Never edit or implement.
---

# Issue Walkthrough

Turn a list of findings or open questions into a decision table. Ask the user only about decisions the evidence cannot settle. Record clear resolutions without applying them.

## When to use

- I ask to go through the findings of a review, one by one.
- I ask to discuss a list of issues or open questions and decide each one.
- I ask what to do about something and want options, not an implementation.
- I mention `@issue-walkthrough`.

## Hard rules

- **Read-only for the whole walkthrough.** No edits, no commits, no builds, no test runs that change state. Read-only commands, reads and `SELECT`s are fine. Any later edits belong to a separate flow, not to this walkthrough.
- **One issue per turn.** Explain it and ask only if a decision remains. Do not start the next issue in the same turn.
- **Never implement.** Not even the "obvious one-line" fix derived from an item.
- **Never invent a finding.** Before presenting an item, check it in the code. If it does not hold, say so and drop it.
- **Do not merge items** to finish faster. Only group two items when they share the same decision and the same context.

## Before the first issue

1. Fix the list of items and keep any IDs already assigned. Use `Q1`, `Q2`, … for questions that have no ID, without renaming the findings they come from. Use these IDs to refer to decisions later, in the plan and in the commits.
2. Verify each item against the relevant code, plan, or other available evidence. Say when the evidence is insufficient; do not run tests to fill that gap.
3. Read relevant earlier plans, project guidance and decisions, if they exist. If an item reopens something already decided, say it before asking: the decision, its date, and what changed since.
4. Separate **Decisions to ask** from **Clear resolutions**. A fix that restores agreed behavior is a clear resolution, even if a reviewer framed it as a decision. State its ID, the proposed fix and the rule it follows. Do not ask permission to agree with the rule or describe the fix as applied. Ask only when the remedy would change scope or intended behavior, reopen a decision, or require choosing between alternatives with different practical consequences.
5. Show the order of the questions by ID and title, then ask the first one. Count only decisions that require a question. If none remain, skip the question round and go to closing.

## Per issue: the fixed shape

Start each decision turn with its progress, ID and title, for example: `Decision 2 of 5 · Q3 — title · 3 remaining`. Count only decisions requiring a question; remaining means decisions after the current one. Keep the same position when clarifying the current decision.

In this order, in plain words:

**Problem.** Start with what goes wrong or what choice matters, who is affected, and what triggers it. Say whether it happens with the default setup when that matters. If nothing breaks and the choice is only about cost or consistency, say so. Do not open with file names, a symptom label, or the proposed fix.

**Flow.** Follow one concrete example from its starting state to its outcome, with consistent names and values. Name who acts, what data they send or change, who receives it, and what happens next. For concurrent work, say who waits, for what, and who can keep working. Explain necessary technical terms when they first matter. Point out where the failing path differs from the normal one, and keep the current flow separate from the proposed one.

**Evidence.** Cite the relevant `file:line`, test failure, measurement, or `EXPLAIN`. Separate a reproduced case from one inferred from the code. Say when production occurrence is unknown. If an unconfirmed assumption changes the scope or options, settle it before asking about its consequences.

**Options.** Two to four real options. For each: what changes, cost, and risk. Include "do nothing" when it is a real choice. When an option contradicts an earlier decision of mine, say so with the decision and its date.

**Recommendation.** One option and the reason, in two or three sentences.

Then ask, and stop.

## The question

- One `question` call per issue, unless two items share the same decision and context. If the tool is unavailable, ask in the conversation and wait.
- The recommended option goes first and is marked `(Recommended)`.
- Labels are short (1-5 words) and readable without the explanation.
- Every description says what the option makes the system do and its practical consequence (downtime, data, operator work, future maintenance).
- Never ask about something the code or the plan can settle alone.

## When I override the options

My free-form answer wins. Do not re-ask, do not argue, do not treat my previous answer as valid if I said I did not understand.

- Restate the resulting shape in one or two sentences — the concrete SQL, function, text or command you would write — so I can confirm you understood.
- If the override creates a new consequence or an extra decision, explain it before the next issue.
- Record exactly what I said, not the option label.

## When I ask for more context

Answer the exact question first. If I ask “when?”, give the trigger and the conditions that must coincide; if I ask “why?”, give the reason before the mechanism. Identify the missing premise and use the same example or a short timeline to explain it. Do not repeat the explanation in different words or show the options again in the clarification turn. Resume the decision only when the clarification is settled and a real choice remains. If the existing contract already resolves it, record a clear resolution without asking again.

## Closing and handover

When every item has a decision:

1. Print the decision table: `ID | finding | decision | task sketch`. One row per item, including clear resolutions and any "do nothing" decisions, with the reason. Distinguish user decisions from clear resolutions.
2. Say which items are fixed requirements and which are optional.
3. In **decisions-only** mode, return the table to the calling flow and stop. Do not offer planning or make edits. The caller owns any follow-up.
4. Otherwise, if there is work to plan and `@make-a-plan` accepts the scope under the project rules, use `question` if available (ask in the conversation if not) to offer **Prepare a plan** or **Stop**. Hand over the table only if the user chooses to plan. Carry forward the agreed decisions and clear resolutions without reopening them.
5. If planning does not apply, return the table and stop. Do not apply it; direct corrections require a separate request.

## Check before each turn

Read your own message as someone who does not know this code:

- Can I decide with what is on screen, without opening the editor?
- Does the first sentence say what goes wrong or what choice matters? Can I follow one example from the starting state to the outcome?
- Do I know which conditions trigger the case, what was verified, and which details are only examples?
- Is there a recommendation, and does it say why this option and not another?
- On a decision turn, is there exactly one question, with the recommended option first?
- On a clarification turn, did I answer the question without repeating the menu?
- Did you touch a file? It must be no.

## User context

Text passed after `@issue-walkthrough` can supply the findings or open questions, a review reference, a plan path, or a scope limit. Explicit input overrides session inference but never higher-level instructions.
