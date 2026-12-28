---
title: Private library links rollout
desc: Remove historical links to private libraries during the library deletion cutover.
---

# Private library links rollout

This one-time procedure removes historical links whose destination is not published. It also removes the sync row for each removed link. It does not copy assets or change file payloads. Consumers can lose access to assets and their designs can be affected. Publishing a library again does not restore removed links. Links already removed and files already physically deleted cannot be recovered by this procedure.

Take and verify a restorable database backup before the offline cleanup. Check the target database and credentials independently before running any command. The database account needs read access to `file` and delete access to `file_library_rel` and `file_library_sync`, as well as permission to lock all three tables.

## Hosted rollout

Penpot SaaS tests releases in non-production environments before deploying them to production. The production rolling deploy uses blue/green on a shared database: the old instances serve the public while the release team checks the new ones on a separate domain with its own test teams. Then switch traffic and stop the old backends. The release team accepts that some repeatable jobs from those checks may be lost during the brief overlap. This does not require draining the queue or running an intermediate release.

Migration 0176 removes `object_deletion_order` and `root_only_deletion_marker`, so old branch workers that depend on those tables are incompatible with the new schema. Switching traffic does not stop workers or schedulers. Keep the deletion prerequisites below separate from the job transport switch. Do not use the offline procedure below as the SaaS rollout plan.

Review migrations and historical link cleanup for the live database separately. If ordinary DDL or cleanup locks would block writes for too long, document the online procedure in operations and verify it on representative data. The script below deliberately takes write-excluding table locks rather than the application's per-team graph locks.

Before the 2.21.0 SaaS deployment, deploy the separate temporary 2.20.0 change that disables the queued `:delete-object` handler and both scheduling and execution of `:objects-gc`. Verify that all relevant old processes have stopped executing their previous handlers. Disabling a cron entry does not stop a job already running. Physical deletion and some library operations can be delayed during this window; validate their effects against the deployed build. Old browser tabs can omit marked libraries or show the previous unpublish warning until reloaded.

Restore clears descendant deletion dates that match the restored object's deadline, including dates left by older cascades. This is a compatibility heuristic: an independently deleted descendant with the same deadline can also be restored. A descendant with a different deadline keeps its mark, and restore does not traverse its branch.

Before enabling the new worker configuration, verify in non-production that the last old cron submission and last in-flight `objects-gc` write finish before retirement starts. Stop all producers of that cron entry on the shared database, including across tenants. Confirm the first new claim occurs after retirement, and that old runners cannot claim new job names or payloads. Coordinate new writers as well: old workers must not keep touching these rows after new writers start using the new rules. Record each step explicitly; a traffic switch does not demonstrate any of them.

## Self-hosted rollout

Stop Penpot and any other writers affected by the offline cleanup. Update the installation and apply the migrations before starting application instances or workers. The new version does not register `:delete-object` or `:file-data-gc`, and new workers do not claim pending Valkey jobs. Purge schedulers discover eligible roots from their current state. For a combined P7 upgrade, check the separate migration and deletion-work precautions in `operations/2.21.0-unified.md`. Run the cleanup below against the installation database before restarting. Do not run an old version again after the new version has started processing deletes.

## Retired `objects-gc` jobs

On worker startup, after migrations and before cron, reconciliation or runners start, the backend removes the database-wide `objects-gc` cron history and then its schedule in one transaction. Separately, it cancels active `objects-gc` scans for the worker's tenant across all queues. It keeps the `job` rows, old terminal outcomes, other job names and other cron history. It does not consume the old Valkey deliveries. The step can run again after interruption; it does not stop an old process or undo a batch that already committed.

This startup step handles the `job` queue used by 2.20.0. If the source version still uses the earlier `task` table, verify its queue transition separately; cancelling entries in `job` neither moves nor processes work in `task`.

The cancelled scans carried no object IDs. Their successors find remaining eligible rows in PostgreSQL. `:jobs-gc` closes abandoned Valkey jobs such as `:delete-object` without replay. Check the oldest eligible row and measure claim wait by purge job name during the first sweeps. Replace old `:jobs-gc` processes before profile purge detaches user jobs: they use `profile_id` to decide retention and can remove detached jobs too early. Do not restart an old worker as a rollback once new workers can claim PostgreSQL work or new snapshot producers have written deadlines only to `file_change`. Neither code rollback nor re-adding the old cron can undo a committed deletion.

### Coverage checks

| Former scan | Successor | Backend integration tests (`backend-tests` namespace) |
| --- | --- | --- |
| `delete-files` | `purge-file-scheduler` → `purge-file` | `file-purge-scheduler-reason-test`, `legacy-purge-test` |
| `delete-projects` | `purge-project-scheduler` → `purge-project` | `legacy-hierarchy-purge-test`, `project-purge-test` |
| `delete-teams` | `purge-team-scheduler` → `purge-team` | `legacy-hierarchy-purge-test`, `team-purge-test`, `purge-font-reason-test` |
| `delete-profiles` | `purge-profile-scheduler` → `purge-profile` | `profile-legacy-no-order-test`, `profile-purge-scheduler-reason-test`, `legacy-purge-test` |
| `delete-file-changes` | `file-history-gc` | `file-history-gc-test`, `file-change-retention-test` |
| `delete-file-data` | `purge-file` for file-owned rows, including revision payloads; `file-history-gc` for expired snapshots not referenced by a branch or base revision and their payloads; existing fragments are preserved pending P6 | `purge-file-reason-test`, `file-history-gc-test`, `file-data-ownership-test` |
| `delete-file-media-objects` | `file-assets-gc` | `file-assets-gc-test`, `rpc-file-test` |
| `delete-file-thumbnails` | `file-assets-gc` | `file-assets-gc-test`, `rpc-file-thumbnails-test` |
| `delete-file-object-thumbnails` | `file-assets-gc` | `file-assets-gc-test`, `rpc-file-thumbnails-test` |
| `delete-upload-sessions` | `upload-sessions-gc` | `upload-sessions-gc-test`, `storage-test` |
| `schedule-fonts` | `purge-team-font-variant-scheduler` → `purge-team-font-variant` | `font-gc-discovery-test`, `font-variant-purge-scheduler-test` |

File purge removes the branch catalog, history and payloads in the file's deletion transaction, including any snapshots still referenced by branches or base revisions. Independent history expiry preserves those snapshots. File trash and restore do not change branch deadlines.

`objects-gc-retirement-test` covers startup, stored jobs and a stale Valkey delivery that the new runner leaves untouched. Before rollout, compare eligible counts and the oldest deadline in each class without deleting rows, then measure confirmed deletes, backlog age, lock contention and claim wait by purge job name on representative non-production data. Count jobs admitted separately from objects deleted. `waiting-children` means a parent yielded its slot without spending a retry; distinguish it from lease recovery and backoff on failure. The new runtime does not read historical `purge_continuation` rows. The schedulers rebuild eligible work from current root marks. Isolated tests do not establish production capacity or an environment's deployment order.

## Final cleanup

From a checkout of the deployed version, with `psql` configured for the verified target database, run:

```sh
psql -X -v ON_ERROR_STOP=1 -f backend/scripts/cleanup-private-library-links.sql
```

The script prints the number of affected links before cleanup and the remaining count after cleanup. It obtains write-excluding table locks before counting and rechecks `is_shared` in the same transaction before deleting. A library republished before the locks is left alone. The transaction deletes sync rows and relations together. It leaves outgoing links to published libraries and unrelated orphan sync rows alone.

The locks block file, relation and sync writes across the database. A lock timeout or statement timeout aborts the transaction; do not reopen the service on an error. Investigate the blocker or workload and rerun the whole command. The operation is idempotent. Verify that `private_library_links_after` is zero and that `psql` exits successfully before restarting writers. If a prior pass ran while old writers were still active, it is not the final pass: repeat after the last old writer stops.
