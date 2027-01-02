# Prove the competing transition

Name the actor, the fact it relies on, the competing write that could invalidate it and the bad outcome. Trace what each actor reads, when it waits, skips or retries, and what it may commit afterward. Check the actual transaction boundary, isolation level, constraints, row locks, write predicates and revalidation under lock before adding application coordination. Do not make a second authority in Clojure for a guarantee PostgreSQL already provides. Do not assume locking one relation stabilizes every table in a join.

## Example: restore and independent snapshot expiry

1. `:purge-file-snapshots` discovers a due snapshot S of file F in a read-only scan. The result is a candidate, not permission to delete S.
2. A restore takes an exclusive row lock (`FOR UPDATE`) on F before the cleanup write transaction reaches F. The restore has not committed yet.
3. Cleanup requests `FOR SHARE SKIP LOCKED` on F through `app.features.logical-deletion/lock-files-for-cleanup`. It does not wait for the restore or treat F as absent. It leaves S alone and can process other files.
4. The restore commits and releases F. A later sweep can select S again. If it gets the file lock, it must still check the snapshot's current kind, deadline and references before deleting it. A restored file does not by itself extend S's lifetime.

The file lock excludes restore and physical file purge during the write. A project move or ancestor deletion mark does not change independent asset or snapshot expiry. Walking and locking the entire hierarchy would add contention without protecting another relevant transition. This limits **hierarchy** locks, not locks on candidates or released objects. See `mem:backend/deletion-lifecycle` for the two cleanup paths.

## Counterexample: the path authorizes the write

For a file purge triggered by a team's deadline, moving the file out of that team can invalidate authorization. A queued path is not a durable grant. Even a locking join can encounter different row versions as it acquires locks. `app.features.purge/get-locked-authorization` checks current facts; a conflicting `NOWAIT` lock calls for retry, not a wait or a conclusion that the target disappeared. A fresh comparison guards against a mixed path. Do not apply the independent-expiry shortcut here.

Input validation, internal preconditions and concurrent revalidation answer different questions. Checking an immutable option again adds no information. Checking a mutable relationship again after a wait or between discovery and the write can prevent deleting a file that moved. Verify the second read can actually see the change under the chosen isolation level. See `mem:clojure/core` and `mem:backend/db-transactions`.

## Activity, coordination and authorization

- Activity: `jobs/heartbeat` tells the controller the handler made progress. Waiting for space to send is not waiting for permission to commit.
- Coordination: domain locks and eligibility checks determine which rows this batch may safely change. Ask what happens if two sweeps overlap, one stops halfway or the next sweep repeats committed work.
- Authorization: would a valid domain write still be wrong if the attempt had lost its lease? If yes, protect the write under the current attempt. A previous heartbeat cannot do that. If repeating a bounded batch is safe and the same domain checks still hold, requiring `jobs/protect-attempt` as well may add no guarantee the contract needs.

Do not infer safety from `gc` in the name, or confuse safe repetition of a batch with automatic replay of a whole job. See `mem:backend/jobs` for attempt protection, atomic outcomes, interruption and replay policy.
