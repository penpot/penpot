---
name: issue-walkthrough
description: Walk through findings or open questions one decision at a time. Record clear resolutions without asking. Return decisions to the calling review or offer to prepare a plan where appropriate. Never edit or implement.
---

# Issue Walkthrough

Turn findings or open questions into a decision table. Distinguish an agreed outcome from a choice about how to achieve it. Record resolutions without applying them.

## When to use

- I ask to go through the findings of a review, one by one.
- I ask to discuss a list of issues or open questions and decide each one.
- I ask what to do about something and want options, not an implementation.
- I mention `@issue-walkthrough`.

## Hard rules

- **Read-only for the whole walkthrough.** No edits, no commits, no builds, no test runs that change state. Read-only commands, reads and `SELECT`s are fine. Any later edits belong to a separate flow, not to this walkthrough.
- **One open decision at a time, not one finding per turn.** Record clear resolutions and continue without waiting for another message. Pause for an answer only when a real decision needs the user. When no open decisions remain, return the closing table in the same turn, even if you never needed to ask a question.
- **Never implement.** Not even the "obvious one-line" fix derived from an item.
- **Never invent a finding.** Check the relevant evidence, including documents or workflows for non-code issues. If evidence disproves a finding, explain why and record it as dismissed. Lack of evidence is not disproof.
- **Do not merge items** to finish faster. Only group two items when they share the same decision and the same context.

## Before the first issue

1. Fix the list of items and keep any IDs already assigned. Use `Q1`, `Q2`, … for questions that have no ID, without renaming the findings they come from. Use these IDs to refer to decisions later, in the plan and in the commits.
2. Verify each item against the relevant code, plan, or other available evidence. Say when the evidence is insufficient; do not run tests to fill that gap.
3. Read relevant earlier plans, project guidance and decisions, if they exist. If an item reopens something already decided, say it before asking: the decision, its date, and what changed since.
4. Compare the practical consequences of plausible remedies **before** classifying each item. Apply the same rules after clarifications or new evidence:
   - **Clear resolution:** cite the rule, prior decision or evidence that settles the remedy and explain why no materially different tradeoff remains open. A familiar pattern, a small change or a strong recommendation is not enough.
   - **Decision to ask:** the proposed remedy changes scope or intended behavior, reopens a decision or leaves a meaningful choice of costs, risks, responsibilities or guarantees. Even if the goal is settled, ask about the remaining choice. For example, preventing an old attempt from overwriting a new result does not decide whether an operation already in progress may finish late.
   - **Pending evidence:** a missing fact prevents a fair comparison. Identify the fact and how to verify it. Do not ask the user to guess, count the item as resolved or block unrelated decisions.
5. Before the first question, briefly list items not being asked, with IDs, proposed resolutions and reasons or missing evidence. Do not ask for approval in bulk. Show the order of open decisions by ID and title. Count only those requiring a question. If none remain, go straight to the closing table instead of duplicating the list.

## Per issue: the fixed shape

Finish the previous item **before** the next heading. If the user simply chose a listed option, record it for the closing table without repeating it. If a recap helps, give one sentence with the previous ID, then a horizontal rule. Resolve any new consequence before moving on.

Open the new item with its progress, ID and a title naming the actual choice, for example: `Decision 2 of 5 · Q3 — Should we check access twice? · 3 remaining`. Everything below that heading belongs to this item. Count only decisions requiring a question; remaining means decisions after the current one. Keep the same position when clarifying the current decision.

In this order, in plain words:

**Goal and problem.** Make each decision understandable on its own, especially after a change of topic. Start with what the user or team is trying to accomplish and what must stay possible or protected. Explain what happens today, who is affected, what triggers the case and why a choice is needed now. Say whether it occurs by default when relevant. If nothing breaks and the issue is cost or consistency, say so. Do not lead with a symbol, a review reference or the proposed fix. A simple case may need only one sentence.

**Flow.** Follow one concrete example from its starting state to its outcome, with consistent names and values. Name who acts, what data they send or change, who receives it, and what happens next. For concurrent work, say who waits, for what, and who can keep working. Explain necessary technical terms when they first matter. Point out where the failing path differs from the normal one, and keep the current flow separate from the proposed one.

**Evidence.** Cite the relevant source, such as a prior agreement, policy, `file:line`, test failure or measurement. Separate observations from inferences. If a missing fact changes the scope or options, investigate it or mark the item pending evidence.

**Options and consequences.** Compare two to four real options against today's behavior using the same example. For each, explain what changes, what stays guaranteed, who benefits, and who bears the cost or risk. Name the practical difference that could change the decision: who waits for which lock, which query disappears and how often, who takes on manual work, or which commitment changes. Use only relevant dimensions. Distinguish known effects from unmeasured impact; fewer queries do not prove lower latency. Include doing nothing when viable. Identify any conflict with an earlier decision and its date when known.

**Recommendation.** One option and the reason, in two or three sentences.

Use `question` for the decision and wait for its answer. Once the tool returns the answer, record it and continue without requiring a separate message: ask the next open decision, if any, or deliver the closing table.

## The question

- One `question` call per open decision, unless two items share the same decision and context. If the tool is unavailable, ask in the conversation and wait. Do not use either form to ask whether to continue reviewing findings.
- The recommended option goes first and is marked `(Recommended)`.
- Labels are short (1-5 words) and readable without the explanation.
- Every description says what the option makes the system do and its practical consequence (downtime, data, operator work, future maintenance).
- Skip a question only under the classification rules above. Evidence of current behavior alone does not establish intended behavior.

## When I override the options

My free-form answer wins. Do not re-ask, do not argue, do not treat my previous answer as valid if I said I did not understand.

- Restate the resulting change in one sentence under the current ID, before any new heading. Do not ask for a second confirmation.
- If the override creates a new consequence or an extra decision, explain it before the next issue.
- Record exactly what I said, not the option label.

## When I ask for more context

Answer the exact question first. If I ask “when?”, give the trigger and the conditions that must coincide; if I ask “why?”, give the reason before the mechanism. Identify the missing premise and use the same example or a short timeline to explain it. Do not repeat the explanation in different words or show the options again in the clarification turn. A clarification is not consent. Once it is settled, reapply the classification rules and ask only about any remaining choice.

## Closing and handover

When no answerable decisions remain, including when there were zero questions:

1. Print `ID | problem | resolution and reason | accepted consequence | basis`. Keep one row per item, including decisions to do nothing. Name the concrete remedy and distinguish user choices, cited rules, evidence-based dismissals and pending evidence. For pending items, state what would settle them, not an assumed decision or accepted consequence.
2. Say which items are fixed requirements and which are optional, whether any decision remains open, and that no corrections have been applied. Do not replace the table with “everything is clear.”
3. In **decisions-only** mode, return the table to the calling flow and stop. Do not offer planning or make edits. The caller owns any follow-up.
4. Otherwise, if there is work to plan and `@make-a-plan` accepts the scope under the project rules, use `question` if available (ask in the conversation if not) to offer **Prepare a plan** or **Stop**. If the user chooses planning, pass the table and relevant examples, comparisons and explanations. Preserve reasons and accepted tradeoffs without reopening them. Never treat pending evidence as authorization to implement.
5. If planning does not apply, return the table and stop. Do not apply it; direct corrections require a separate request.

## Check before each turn

Read your own message as someone who does not know this code:

- Can I decide with what is on screen, without opening the editor?
- Does the first sentence under this heading explain the current goal, not the previous decision? Can I follow one example from the starting state to the outcome?
- Can I explain why each unasked item needs no decision or what evidence is missing? Can I tell who gains or loses what under each option?
- Do I know which conditions trigger the case, what was verified, and which details are only examples?
- Is there a recommendation, and does it say why this option and not another?
- On a decision turn, is there exactly one question, with the recommended option first?
- If there is no decision to ask, did I continue or deliver the full closing table rather than wait for another message?
- On a clarification turn, did I answer the question without repeating the menu?
- Did you touch a file? It must be no.

## User context

Text passed after `@issue-walkthrough` can supply the findings or open questions, a review reference, a plan path, or a scope limit. Explicit input overrides session inference but never higher-level instructions.
