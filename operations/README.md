# Operations

Procedures that are executed by hand on an instance, not by the application.

They are not part of the product: they describe how to do a one-off operation
on a running database, with the exact statements to run and what to check
between them.

Each procedure lives here while the operation is alive. When the operation is
done, the file is either deleted or marked as historical, so the folder does
not grow with procedures that nobody will run again.

Name release runbooks `X.Y.Z-<slug>.md`. Use `unified` to gather all steps in the same upgrade that can block writes and minimize how long they do so. Separate short schema transactions from scans, batches and concurrent index builds. Separate files can cover operations that the rollout runs independently. Say when an optional runbook applies.

Rolling deploy runbooks have three phases: **Pre-upgrade**, **Post-upgrade**, and **Cleanup**. In Pre-upgrade, list each startup migration to skip separately, with plain SQL to mark it applied and the manual steps that replace it. Use Post-upgrade for checks on the deployed build and Cleanup for removing temporary state after those checks pass. Keep backups in the operator's procedure, outside the release runbook.

| Procedure | Version |
|---|---|
| [Migrate legacy file payloads to `file_data`](2.19.0-migrate-legacy-file-data.md) | 2.19.0 |
| [Unified 2.20.0 upgrade](2.20.0-unified.md) | 2.20.0 |
| [Upgrade and compact the `file` table](2.20.1-file-table.md) | 2.20.1 |
| [Unified 2.21.0 upgrade](2.21.0-unified.md) | 2.21.0 |
