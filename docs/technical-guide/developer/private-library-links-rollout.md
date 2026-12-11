---
title: Private library links rollout
desc: Remove historical links to private libraries during the library deletion cutover.
---

# Private library links rollout

This one-time procedure removes historical links whose destination is not published. It also removes the sync row for each removed link. It does not copy assets or change file payloads. Consumers can lose access to assets and their designs can be affected. Publishing a library again does not restore removed links. Links already removed and files already physically deleted cannot be recovered by this procedure.

Take and verify a restorable database backup before the maintenance window. Check the target database and credentials independently before running any command. The database account needs read access to `file` and delete access to `file_library_rel` and `file_library_sync`, as well as permission to lock all three tables.

## Hosted rollout

Plan a stop-the-world backend switch. Stop old API instances, workers, schedulers and SREPL processes, and quiesce all other database writers and their transactions before starting any new application binaries. Keep writers stopped while applying the migrations and completing the final cleanup and verification below. There is no activation flag for root-only deletion or its purge jobs: old workers cannot interpret the markers or new payloads, and an old writer can interfere with a later deletion. Do not resume old binaries.

Inspect the actual deployed versions and pending jobs before the switch. Confirm the new version accepts legacy `:delete-object` payloads and does not enqueue `:absorb-library`; resolve any incompatible durable restore payloads from an earlier version of this branch. Do not assume such jobs existed in a pre-branch deployment. The `deletion-generations` flag selects durable restore and also affects legacy admission, permanent-delete locking and SREPL paths; it does not enable root-only deletion or purge. Preserve compatible legacy work rather than assuming the queue is empty.

This maintenance window is required even for new writers: the script deliberately uses table locks rather than the application's per-team graph locks. Deploy a compatible frontend, but do not assume all clients update at the switch. Old browser tabs can omit marked libraries or show the previous unpublish warning until reloaded.

## Self-hosted rollout

Stop Penpot and all other database writers and quiesce their transactions. Update the installation and apply the migrations without starting application instances or workers. Inspect pending jobs for compatibility as in the hosted procedure, then run the cleanup below against the installation database before reopening it. Start the updated installation only after cleanup verification. Do not run an old version again.

## Final cleanup

From a checkout of the deployed version, with `psql` configured for the verified target database, run:

```sh
psql -X -v ON_ERROR_STOP=1 -f backend/scripts/cleanup-private-library-links.sql
```

The script prints the number of affected links before cleanup and the remaining count after cleanup. It obtains write-excluding table locks before counting and rechecks `is_shared` in the same transaction before deleting. A library republished before the locks is left alone. The transaction deletes sync rows and relations together. It leaves outgoing links to published libraries and unrelated orphan sync rows alone.

The locks block file, relation and sync writes across the database. A lock timeout or statement timeout aborts the transaction; do not reopen the service on an error. Investigate the blocker or workload and rerun the whole command. The operation is idempotent. Verify that `private_library_links_after` is zero and that `psql` exits successfully before restarting writers. If a prior pass ran while old writers were still active, it is not the final pass: repeat after the last old writer stops.
