---
title: Private library links rollout
desc: Remove historical links to private libraries during the library deletion cutover.
---

# Private library links rollout

This one-time procedure removes historical links whose destination is not published. It also removes the sync row for each removed link. It does not copy assets or change file payloads. Consumers can lose access to assets and their designs can be affected. Publishing a library again does not restore removed links. Links already removed and files already physically deleted cannot be recovered by this procedure.

Take and verify a restorable database backup before the offline cleanup. Check the target database and credentials independently before running any command. The database account needs read access to `file` and delete access to `file_library_rel` and `file_library_sync`, as well as permission to lock all three tables.

## Hosted rollout

Penpot SaaS tests releases in non-production environments before deploying them to production. Production uses blue/green on a shared database: start and smoke-test the new instances alongside the old ones, switch traffic, then shut down the old instances. This release still needs a verified plan for that overlap. Old workers cannot interpret root-only markers or new payloads; routing traffic away from an instance does not stop its workers or schedulers. Do not use the offline procedure below as the SaaS rollout plan.

Review migrations and historical link cleanup for the live database separately. If ordinary DDL or cleanup locks would block writes for too long, document the online procedure in operations and verify it on representative data. The script below deliberately takes write-excluding table locks rather than the application's per-team graph locks.

Inspect the actual deployed versions and pending jobs before the switch. Confirm the new version accepts legacy `:delete-object` payloads and does not enqueue `:absorb-library`. Check for earlier durable restore payloads only if the deployed version could have queued them. Preserve compatible legacy work rather than assuming the queue is empty. Old browser tabs can omit marked libraries or show the previous unpublish warning until reloaded.

## Self-hosted rollout

Stop Penpot and any other writers affected by the offline cleanup. Update the installation and apply the migrations before starting application instances or workers. There is no requirement to wait for scheduled jobs to run or to drain the queue: the new version must handle compatible legacy work already scheduled. Run the cleanup below against the installation database before restarting. Inspect pending jobs if upgrading from a version of this development branch that used a different payload. Do not run an old version again after the new version has started processing deletes.

## Final cleanup

From a checkout of the deployed version, with `psql` configured for the verified target database, run:

```sh
psql -X -v ON_ERROR_STOP=1 -f backend/scripts/cleanup-private-library-links.sql
```

The script prints the number of affected links before cleanup and the remaining count after cleanup. It obtains write-excluding table locks before counting and rechecks `is_shared` in the same transaction before deleting. A library republished before the locks is left alone. The transaction deletes sync rows and relations together. It leaves outgoing links to published libraries and unrelated orphan sync rows alone.

The locks block file, relation and sync writes across the database. A lock timeout or statement timeout aborts the transaction; do not reopen the service on an error. Investigate the blocker or workload and rerun the whole command. The operation is idempotent. Verify that `private_library_links_after` is zero and that `psql` exits successfully before restarting writers. If a prior pass ran while old writers were still active, it is not the final pass: repeat after the last old writer stops.
