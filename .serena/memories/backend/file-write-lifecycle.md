# File write lifecycle

`app.features.file-lifecycle` locks the relevant live rows and rereads paths to catch concurrent moves. A deletion mark on the target or an ancestor rejects the write. Lock contention or a changed path is retryable; use `NOWAIT` because move, restore and deletion can take the rows in another order. Recheck edit permission in the write transaction after locking the hierarchy.

| RPC producer | Locks and transaction boundary |
| --- | --- |
| File and tagged object thumbnails | Upload first; shared file, project and team locks through insert or reactivation. |
| Direct, URL and assembled media uploads | Prepare and upload first; file write lock and shared parent locks through insert and file update. Assembly consumes the upload session in the same transaction. |
| Media clone | Check source read permission; shared destination file and parent locks through insert. |
| Save, including media references, fragments, revisions and automatic snapshots | File advisory lock then exclusive file row read as before. After applying changes and before writing, take a project write lock for `modified_at`, and a shared team lock unless adding team features (take a write lock directly in that case). Reject a changed team path instead of saving against stale team settings. |
| Manual snapshot | Exclusive file row read followed by shared parent locks through snapshot insertion or reuse. |
| Snapshot restore write | Check the observed revision and revalidate the live hierarchy and permission under lock in the restore transaction. A rejected restore sends no restore event. Restore does not create a backup. |
| Project creation | Shared team lock through project, role and pin-row insertion. |
| File creation | Project and team write locks through insertion and updates to project `modified_at` and team features. Validate the project still belongs to the team used for quotas and features, then reread the locked features before merging. |
| Font variant creation | Assemble, validate, convert and upload before taking the shared team lock. Consume sessions once in UUID order in the attachment transaction before locking the team, so a failed attachment leaves them reusable. |
| Move files | Lock all selected files, their projects for the timestamp updates, and their teams together. Reject an incomplete or inactive selection. Lock the destination project for writing and its team for sharing; check permissions for all affected projects. |
| Move project | Wait for the existing project write lock, then lock the live source and destination teams for sharing before checking permissions and compatibility. |
| File and project delete RPCs | Lock a live target for writing and its ancestors for sharing before setting the deletion deadline, even without deletion generations. A repeated delete must not extend an existing deadline. |
| Legacy `file-gc` implementation | Its registered job is paused. Explicit execution locks the file and revalidates its live project/team path, then locks the team, memberships and owner profiles before checking a root-only profile marker. Conflicts are retryable; team exclusivity serializes same-team passes. See `mem:backend/file-data/reads-and-versions`. |
| Team access request | Lock the team, memberships and owner profiles via `deletion-model/lock-team-visibility`, lock any live file path and recheck team identity and visibility before inserting the request and enqueueing email. Locks use `NOWAIT`; an already queued email can be sent after a later deletion. |
| Duplication | Hold shared source locks through the copy; a single-file copy reads and migrates the source in memory under that lock. Project and team copies freeze the source project rows before selecting their live files. |
| Import, including templates | Wait for the destination project write lock, then lock its live team for sharing without waiting. The RPC and job recheck their permission grants under lock; both format writers also guard the destination for direct callers. See `mem:backend/binfile`. |
| Library graph writes | Link, unlink, sync and unpublish use a nonwaiting team graph lock; `:purge-file` holds it through final delete. Link creation validates live paths and a published destination under locks; sync must not recreate a row for a removed relation. Imports and duplication must enforce the same link contract. Cross-project/team moves use the graph lock when preservation is enabled. Do not wait for the graph lock while holding rows. |

Apply the same order to internal callers of these operations, including SREPL team duplication and direct binfile imports. Do not infer that raw persistence helpers such as `bfc/insert-file!` take the caller's locks or check permissions. For blob GC on failed attachments see `mem:backend/media`; for fragment ownership and snapshot lifetime see `mem:backend/file-data/reads-and-versions`.
