# Simplicity in design and review

For a skill starting here, read `mem:design/core` for the contract and the applicable naming, ownership, compatibility, concurrency, documentation and review notes. Apply the removal test before adding code and again to the full diff.

## Justify complexity, not simplicity

For each state, query, callback, worker or special case, answer all five questions:

1. What concrete failure does it prevent, and for whom?
2. What input, sequence of events or resource limit triggers it?
3. Can it happen under normal settings, only during an upgrade, under contention or with unusual configuration?
4. Why can't the existing mechanism handle it? Name the guarantee it lacks.
5. What actually happens if we remove it? Trace the same case through success and failure, rather than assuming the opposite of the guard.

A theoretical possibility is not enough to justify another lock, retry, intermediate state, defensive check, acknowledgement, reply channel, coordination process or index. For a retry, identify the transient failure and what can safely run twice. For an index, identify the query, workload and evidence that existing access paths fall short. For an acknowledgement, identify the action that must wait and what receipt would actually prove. If evidence is missing, name what to inspect or reproduce; uncertainty alone supports neither adding protection nor deleting a safety check.

## Try removal across the operation

- Check denied access, stale input, interrupted work and concurrent changes as well as the usual path. A rare but demonstrated risk of data loss matters. A shorter path that can expose another team's data is not equivalent. If full removal fails, keep only the part that prevents the failure.
- Follow callers, configuration, initialization, schema, persisted values, retries, tests and docs. Removing an option while a second path reconstructs it preserves the same rule. Search for equivalent mechanisms under other names and explain any exception that needs different treatment.
- In repeatable cleanup, try removing `jobs/protect-attempt`, not the domain checks that make repetition safe. For independently expiring assets and snapshots, try removing ancestor checks, not exclusion of concurrent restore or physical file purge. For snapshots, a special owner check would need its own retention rule; actual branch and base references still matter. For the precise exceptions see `mem:backend/jobs` and `mem:backend/deletion-lifecycle`.
- For a temporary component, ask what it will do when every installation has upgraded. Retiring `objects-gc` does not justify permanent configuration, initialization, execution and maintenance. See `mem:design/compatibility` for why the last old writer matters.

## Separate nearby problems

Try to reproduce the problem without the new feature. Take three active same-team files with direct links A → B, A → C and C → B. Let A use B as its external tokens source. Manually unlink A → B. The direct link is gone, but B remains reachable through C. Resetting A's token source merely because the direct edge disappeared would confuse losing one edge with losing the last path. Compare that with removing the only path to B.

This case needs no trash, restore or purge. `app.rpc.commands.files/unlink-file-from-library` removes the direct relation and sync row; that alone does not establish how the client handles tokens. Record **Manual unlink with a surviving indirect tokens source** separately with the graph, action, observed reset if verified and expected behavior for both paths. Do not silently enlarge a deletion change to fix it. Include a nearby problem only if the change causes the regression, the agreed contract requires the fix, or scope explicitly changes. A useful improvement is not automatically a prerequisite.
