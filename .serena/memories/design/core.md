# Design decisions

Judge simplicity by how many rules a reader needs to predict the result, not by line count. Keep the smallest design that preserves the required guarantees. The extra mechanism needs evidence, not the simpler alternative.

## Establish the contract first

- Follow one case from trigger to durable result. Who may request it, with what input? Which actor reads or changes which state, who waits, what does success leave behind and what can still happen after an error, interruption or partial commit? A caller that stops waiting has not necessarily cancelled the work.
- Separate the product promise, the constraints enforced by the database or another system, and what the current callers happen to allow. A path missing from today's UI is not a database invariant. A schema that accepts a value does not promise that every client supports it.
- Check the agreed requirement, base branch, supported releases, external constraints and real inputs or interleavings. Code and tests introduced together on this branch describe an implementation; neither proves that its behavior is required. If the intended behavior is unclear, say which observation or product decision would settle it before choosing a design.
- Replay the case without the extra mechanism. Name the first observable failure, who suffers it and under which settings. If another guarantee already prevents it, remove the duplicate rule and its wiring. If not, explain why the smaller alternative fails. Apply the decision across the agreed scope, not just the first example.

## Follow the question

- Choosing a term, changing an API or tracing one operation across layers → `mem:design/naming` for outcomes, vocabulary and persisted names.
- Extracting a function, splitting a namespace, sharing SQL or adding an option → `mem:design/abstractions` for ownership, dependency direction and real variation.
- Adding a fallback, retiring a producer or changing stored data → `mem:design/compatibility` for supported overlap and one-time transitions.
- Adding or removing validation, locks, retries or worker coordination → `mem:design/concurrency` for the competing write, timeline and source of authority.
- Writing docstrings or preserving a non-obvious decision, including a deliberate omission → `mem:design/documentation` for what belongs where.
- Reviewing a design or diff, or checking a simplification across the change → `mem:design/review` for the ten questions and contract evidence.
- For Clojure effects, materialization, static operations and validation boundaries use `mem:clojure/core`; for SQL shape and transaction conventions use `mem:backend/core`. Design examples illustrate decisions, not a second specification of those modules.
