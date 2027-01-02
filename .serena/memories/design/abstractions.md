# Extract a decision, not a fragment

Before sharing code, compare intent, required data, preconditions, result, failure behavior and guarantees. Should a future change to one caller necessarily change the other? If not, a little duplication can make two contracts easier to see. A helper with a flag for every caller often hides the difference that matters.

For example, `SELECT ... FROM file ...` and `SELECT ... FROM file ... FOR SHARE SKIP LOCKED` may return identical columns. The second can omit a busy file and protects returned rows for a transaction. The first cannot promise that protection; the second cannot promise a complete inventory. Do not trade that distinction for fewer lines. For query definitions and sharing rules see `mem:backend/core`.

## Is there a separate responsibility?

A large namespace is not itself a reason to split it. Ask whether the proposed part owns a decision or merely continues the same operation. Splitting private steps into `file-purge-data` or `profile-purge-data` would make the reader switch files to follow a single purge. Keep those steps near `app.tasks.purge-file` and `app.tasks.purge-profile` when they evolve together. One consumer is evidence, not a ban on extraction; two consumers are not a reason to create `utils`, `helpers` or `common`.

## Direct dependency or shared owner?

- **Direct dependency:** `app.tasks.purge-profile` calls `app.tasks.upload-sessions-gc/delete-session-chunks`. Profile purge chooses all the account's sessions, even recent ones. The periodic collector applies its own eligibility rules. Both need the same deletion of chunk mappings for locked sessions and the released object IDs in the caller's transaction. The profile task does not run the collector or inherit its age policy. A third namespace that only forwards the call would hide a real, one-way relationship.
- **Counterexample:** making file or team purge depend on profile purge to touch released objects would give one task authority over an unrelated task's Storage protocol. Each caller knows which references it released; only Storage should have to know how to order the locks and make the touches commit with removal. `app.storage/touch-released` owns that rule. Profile purge can combine the released chunk IDs with its photo ID in one call. Touching requests a reference check, not unconditional deletion of bytes. See `mem:backend/storage`.
- Prefer the direct dependency when it follows ownership, exposes a meaningful operation and introduces no cycle. If each side needs the other's private state, look for a smaller contract with its own owner. Removing an import is not by itself a responsibility.

`app.db/tx-run!` owns transaction timeout setup, `app.db/lock-not-available?` recognizes lock errors, and `app.db/defer-constraints` and `app.db/check-constraints` manage constraint timing. The caller still decides which constraints and for how long. `app.features.purge` owns shared purge authorization and coordination, not generic database mechanics. See `mem:backend/db-transactions` and `mem:backend/deletion-lifecycle` for those boundaries.

## Require a real variation

Write a small fixed set of cases directly in SQL or Clojure. Do not introduce dispatch, a registry, generated operations or configuration just to represent three or four known cases. Keep a data-driven representation when the cases actually come from input, configuration or a registry. See `mem:clojure/core` for implementation choices.

A version wrapper around `:deletion-source`, alternative encodings, a proposed `::db/deferred-constraints` option or a configurable parameter without a caller would each create another contract to maintain. For example, a caller that must check a constraint again halfway through a transaction needs explicit control there, not just a transaction-start option. Wait for a real second need to show what varies and what should stay shared. This does not excuse ignoring an existing supported format.
