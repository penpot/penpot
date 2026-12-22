# File data model and invariants

This reference describes file persistence after `0160`: the live file, branch catalog, history, save requests, and stored revision payloads. It distinguishes constraints that PostgreSQL enforces from rules that the application enforces. For the document structure, see the [Penpot file format](../../../../docs/technical-guide/developer/data-model/penpot-file-format.md); for component integrity, see `mem:common/components`.

## Persisted model

The tree shows ownership. The arrows below it show the direction of foreign keys (FKs).

```text
file (id)
  │  Live head: revn, vern
  │
  ├── file_branch (file_id, id)
  │   │  Branch head: revn, vern
  │   │  main: id = zero UUID, scoped to the file
  │   │
  │   └── file_change (file_id, id)
  │         Belongs to a branch through (file_id, branch_id)
  │         kind = 1: snapshot; kind = 2: revision
  └── file_data (file_id, id)
        main     → live content, with id = file.id
        snapshot → content captured by a snapshot
        revision → canonical redo, or metadata only for creation and restore bases
        fragment → part of the content, resolved by (file_id, id)

file_change.(file_id, id)                    ── FK ──► file_data.(file_id, id)
file_change.(file_id, base_source_change_id) ── FK ──► file_change.(file_id, id)
file_branch.(file_id, branch_point_id)       ── FK ──► file_change.(file_id, id)
file_branch.created_by                       ── FK ──► profile.id  [ON DELETE SET NULL]
file_data.storage_object_id                  ── FK ──► storage_object.id
```

`file_branch`, `file_change`, and `file_data` use 16 hash partitions on `file_id`. A snapshot is a `file_change` row plus content, not a separate table. The live content row is keyed by `(file_id, file_id)`, not by branch ID. P7.1 writes only to `main`; it does not keep separate live content for other branches.

After `0160`, history readers use `file_change.kind` to distinguish snapshots from revisions. `label` remains display metadata. The migration uses the old label and inline snapshot bytes only to classify rows whose `kind` is still null.

| Invariant | Enforcement | Limit |
|---|---|---|
| History belongs to a branch of the same file. | PostgreSQL: FK on `(file_id, branch_id)` to `file_branch(file_id, id)`. | The zero UUID is the default branch ID within each file, not a global branch ID. |
| A branch can have one snapshot and one revision at the same `revn`. | PostgreSQL: `kind` is non-null and restricted to `1` or `2`; `(file_id, branch_id, kind, revn)` is unique. | A row marked for deletion keeps its slot until physically removed. Uniqueness does not guarantee a contiguous history. |
| `main` mirrors the exact live `(revn, vern)` pair from `file`. | `0160` triggers copy the pair in the same transaction. The prefill inserts only missing rows. | `file` remains the only write source for `main`. The mirror is one-way; it neither derives the head from history nor updates other branches. |
| Every history row has a payload row at the same `(file_id, id)`. | PostgreSQL: `file_change_payload_fkey` checks the pair at transaction commit. The writer can insert history before payload in the same transaction. | The FK checks the key, not `type`, format, or readability. It blocks deleting the payload alone, but does not delete the payload when history is deleted. `main` and fragments do not need history rows. |
| A Genesis (base revision) starts a new change sequence. | PostgreSQL: `file_change_base_source_check` restricts which rows can store the link; `file_change_base_source_fkey` requires a target in the same file and is `DEFERRABLE INITIALLY IMMEDIATE`. | See [Genesis and branch origin](#genesis-and-branch-origin) for the row that stores the link and the rows it can point to. |
| `branch_point_id` identifies the history row where a branch began. | PostgreSQL: FK on `(file_id, branch_point_id)` to `file_change(file_id, id)`. | The FK does not check `kind`, freeze the reference, or encode a mutable merge base. `main` has no branch point. |

`file_branch` stores `revn` (`bigint`) and `vern` (`int`), alongside `name`, `created_at`, and `modified_at`. `description`, `created_by`, `deleted_at`, and `branch_point_id` are nullable. The prefill and new file inserts seed the branch's `modified_at` from the file. Later head changes use the database clock; updates that leave the head unchanged do not touch the branch. File trash and restore do not change branch deadlines. The file FK has `ON DELETE CASCADE`, but P10 explicitly removes branches before history and payloads to handle the branch/history dependency cycle. See `mem:backend/deletion-lifecycle`.

`revn` orders states; `vern` distinguishes the live base from the one it replaced and does not identify a historical row. Writers record the effective `vern` on each new `file_change` revision, including base revisions. `0160` does not fill the nullable column for existing rows; snapshots leave it unset. New files start at `(0, 0)`; existing files retain their `vern` until the next restore. The signed 32-bit counter can wrap or match a historical legacy value. Neither the upgrade nor a restore rewrites historical values. `file_change.vern` does not replace the live replay-base pair or prove that redo is replayable.

Before adding the FK, `0160` rejects any existing payload whose `type` does not match the history row's `kind`. It removes revision rows with no matching payload, including their inline redo; it does not convert them into canonical revisions or change the live head. For each snapshot group in `main`, it prefers a snapshot with a source, then one with no `file_change.deleted_at`, then a `user` snapshot, then one with `locked_by`; descending creation time and ID break ties. A future expiry counts as a deletion date even when History still shows the snapshot. The winner keeps its own metadata and payload. A `db` payload needs bytes and a `storage` payload needs an object ID. The database does not open either source to test readability. The migration deletes the other history rows and their snapshot payloads, including all snapshots without a source, and marks any external objects for Storage GC in the same transaction. It still copies inline bytes to `file_data` for surviving legacy snapshots with no pair, keeping the original column and deletion dates.

The payload FK is `DEFERRABLE INITIALLY DEFERRED` so the target can write history first and its payload second in the same transaction. The 2.20 compatibility build pauses inserts into `file_change` during cutover; `file_change_cutover` holds v1 deltas, not paired v2 payloads. See `mem:backend/file-data/save` for the compatibility behavior.

P7.1 alone pauses `objects-gc`; the combined P10 build retires it. `:file-history-gc` keeps snapshots referenced by a branch or base revision, even when those rows are marked for deletion. See `mem:backend/file-data/reads-and-versions`.

**Sources:** [`file_data` DDL](../../../../backend/src/app/migrations/sql/0141-add-file-data-table.sql), [partitioned `file_change`](../../../../backend/src/app/migrations/sql/0158-partition-file-change.sql), [`storage_object_id` FK](../../../../backend/src/app/migrations/sql/0159-add-file-data-storage-object-id.sql), and [`0160` branch and history DDL](../../../../backend/src/app/migrations/sql/0160-ensure-file-change-kind-and-revision-uniqueness.sql). For storage ownership and retention, see `mem:backend/file-data-storage` and `mem:backend/file-data/reads-and-versions`.

## Genesis and branch origin

A **Genesis** is a revision that starts from an already known document state. On creation and restore, its `file_data` row has no blob or external object. Its `file_change.base_source_change_id` names the history row that supplied the state. An edit that adopts a base points to a snapshot of its result through the same column but keeps its canonical redo. A reader starting at that snapshot does not replay the adopting edit.

- **Which row stores the link?** Only a revision (`kind = 2`) can have a non-null `base_source_change_id`. A snapshot (`kind = 1`) always leaves it null. `file_change_base_source_check` also prevents a revision from pointing to itself.
- **What can it point to?** The FK allows a snapshot or another revision in the same file, even in a different branch. It protects the target row from physical deletion, and that row's own FK protects its `file_data` row. Neither FK prevents marking a row for deletion or guarantees that its document remains readable.
- **What does History restore do?** If `main` is at `revn = 39` and you restore its snapshot from `revn = 12`, the writer installs that snapshot's document and writes a new Genesis at `revn = 40`. The Genesis points to the snapshot at `12`, not to the revision at `39`. `Restore` accepts only snapshots of `main`, even though the FK allows other targets.

`file_branch.branch_point_id` answers a different question: **where did this branch start?** It records the branch's original history row, not the source of each Genesis or the latest state brought in from `main`. P7.1 does not create branches other than `main`.

**Temporary rule for branch creation before P7.2 (not implemented in P7.1):** To branch from `main` at `revn = 20`, reuse a readable snapshot of that exact state in `main`. If no snapshot exists and the state is available, create the snapshot in `main`, not in the new branch. `branch_point_id` records the selected revision, and the new Genesis points to the snapshot through `base_source_change_id`. Do not substitute another state if the selected one cannot be read. P6 must keep the snapshot and the data it needs readable while a branch depends on it; the FK alone does not do that.

The schema allows a Genesis to point directly to a revision. The application does not create user branches from revisions. Such a writer would need proof it can reconstruct the exact state and keep the required inputs readable.

## Save request and stored revision

| | `update-file-v2` request | `file_data(type = 'revision')` payload |
|---|---|---|
| Envelope | Closed map with `id`, `session-id`, `revn`, `vern`, `commits`, and optional `features`. | Closed map containing `commits` with optional attribution-only `source-commits`. The schema recognizes old `replacement` blobs; creation and restore no longer write those blobs. |
| Commit | `commit-id`, `base-revn`, `undo-group`, `tags`, `changes`. | `id`, `base-revn`, `undo-group`, `tags`, `redo-changes`, and optional server `received-at`. |
| Rules | At least one commit, each with at least one change. The server checks each declared base against the live revision under the file lock. `:skip-validate` is rejected with HTTP 400. | At least one commit for redo. The reader admits unknown bases and empty redo in existing payloads. A legacy replacement blob is not redo. |

Both commit maps are closed and require the `undo-group` key even when its value is `nil`. An editor commit ID identifies the submitted edit; it is not the revision row ID and does not deduplicate requests.

An effective v2 edit advances `revn` once and writes one revision with the exact persisted effect, including any repair. An accepted prefix with no effect writes no edit revision. A required persistent migration has its own revision, even when the accepted edit has no effect; the trigger mirrors only the final live head. A wholly rejected save writes neither revision. `file_change.changes` is not proof for replay. The revision payload has no undo.

An edit on a file without a base can also retain a snapshot of its exact result. The same edit row owns the FK and the canonical redo; no second revision is needed. A reader starting from that snapshot skips the redo that led to it. Creation, restore and adoption set the nullable pair on `file_branch`, not in the live blob's metadata.

When checking an older segment after a later restore, resolve the source snapshot and its fragments for the document, but take `version`, `features`, the ordered migrations and `vern` from the installed base's `file_change` row. Replay the contiguous suffix from paired revision payloads, not `main` or `file_change.changes`. `apply-revision` does not set either history counter. See `restore-records-and-retains-the-base-of-each-replacement`.

**Sources:** [`schema:update-file-v2`](../../../../backend/src/app/rpc/commands/files_update.clj), [`insert-revision`](../../../../backend/src/app/features/file_revisions.clj), and [`schema:payload`](../../../../common/src/app/common/types/file/revision.cljc). For validation flags and the partial-save contract, see `mem:backend/file-data/save`.
