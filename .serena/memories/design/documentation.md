# Preserve the reason for the code

Write down what a reader cannot easily recover from the body: the problem, the guarantee, who depends on it and why a tempting alternative fails. A docstring that translates the name or SQL into English does not preserve the decision.

## Choose the right location

- A namespace describes a responsibility, not a list of functions. Especially in `app.tasks`, explain what triggers the task, what problem it solves, where it stops, what it delegates and which guarantees survive failure. Include only the parts that explain why the namespace exists.
- A function documents its contract where the name alone leaves a choice. For a hypothetical `purge-expired-snapshots`, “Delete expired snapshots” adds nothing. Prefer “Expire snapshots independently of the file's deletion deadline. Keep snapshots used as branch origins or base sources, even when the referring row is marked for deletion.” This identifies the actual references in `app.tasks.purge-file-snapshots/sql:unreferenced-snapshot`; do not invent an active-restore reference check.
- Put a local ordering constraint next to the code that would break it. For a query, explain the purpose, what it locks, why that mode matters and how to interpret skipped rows. `app.features.logical-deletion/sql:lock-files-for-cleanup` explains why a busy file can wait for another sweep. See `mem:backend/core` for SQL conventions.
- Put a cross-module decision in the owning memory and link to source definitions. Keep user-visible behavior in the relevant docs. Avoid copying a changing protocol into several notes. Distinguish a proposal from implemented behavior.

## Explain deliberate omissions

Record the rejected alternative and the condition that would make it worth reconsidering. Otherwise a future reviewer can mistake a missing check for a bug and add back the same complexity.

- No ancestor check for snapshot expiry: the ancestor's trash deadline cannot extend that resource's lifetime. This does not remove file-level coordination or dependency checks.
- No extra `jobs/protect-attempt` in a repeatable collector when the domain transaction alone authorizes each batch. A result that only the current attempt may publish is a different contract. See `mem:backend/jobs`.
- No copying library resources into consumers on deletion: trash preserves links and scoped reads; physical purge removes relations rather than rewriting surviving designs. Losing the last path can affect a design. Do not promise that deletion preserves a copy, or confuse trash with unpublishing. See `mem:backend/deletion-lifecycle`.
- No permanent retirement worker for `objects-gc`: once old producers stop, the upgrade can remove the schedule once. A continuing producer would invalidate that reasoning.
