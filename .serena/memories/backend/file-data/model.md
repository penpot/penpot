# File data model and invariants

This reference describes file persistence after `0160`: the live file, branch catalog, history, save requests, and stored revision payloads. It distinguishes constraints that PostgreSQL enforces from rules that the application enforces. For the document structure, see the [Penpot file format](../../../../docs/technical-guide/developer/data-model/penpot-file-format.md); for component integrity, see `mem:common/components`.

## Persisted model

The tree shows ownership. The arrows below it show the direction of foreign keys (FKs).

```text
file (id)
  │  Live head: revn, vern
  │
  ├── file_branch (file_id, id)
  │     Branch head: revn, vern
  │     main: id = zero UUID, scoped to the file
  │       │
  │       └── file_change (file_id, id)
  │             Belongs to a branch through (file_id, branch_id)
  │             kind = 1: snapshot; kind = 2: revision
  └── file_data (file_id, id)
        main            → live content, with id = file.id
        snapshot        → content captured by a snapshot
        revision        → ordered commits written by a save
        legacy-revision → flat redo copied from older history
        fragment        → part of the content, resolved by (file_id, id)

file_change.(file_id, id)              ── FK ──► file_data.(file_id, id)
file_branch.(file_id, parent_change_id) ── FK ──► file_change.(file_id, id)
file_branch.created_by                ── FK ──► profile.id  [ON DELETE SET NULL]
file_data.storage_object_id           ── FK ──► storage_object.id
```

`file_branch`, `file_change`, and `file_data` use 16 hash partitions on `file_id`. A snapshot is a `file_change` row plus content, not a separate table. The live content row is keyed by `(file_id, file_id)`, not by branch ID. P7.1 writes only to `main`; it does not keep separate live content for other branches.

| Invariant | Enforcement | Limit |
|---|---|---|
| History belongs to a branch of the same file. | PostgreSQL: FK on `(file_id, branch_id)` to `file_branch(file_id, id)`. | The zero UUID is the default branch ID within each file, not a global branch ID. |
| A branch can have one snapshot and one revision at the same `revn`. | PostgreSQL: `kind` is non-null and restricted to `1` or `2`; `(file_id, branch_id, kind, revn)` is unique. | A row marked for deletion keeps its slot until physically removed. Uniqueness does not guarantee a contiguous history. |
| `main` mirrors the exact live `(revn, vern)` pair from `file`. | `0160` triggers copy the pair in the same transaction. The prefill inserts only missing rows. | `file` remains the only write source for `main`. The mirror is one-way; it neither derives the head from history nor updates other branches. |
| Every history row has a payload row at the same `(file_id, id)`. | PostgreSQL: `file_change_payload_fkey` checks the pair at transaction commit. The writer can insert history before payload in the same transaction. | The FK checks the key, not `type`, format, or readability. It blocks deleting the payload alone, but does not delete the payload when history is deleted. `main` and fragments do not need history rows. |
| `parent_change_id` identifies the history row where a branch began, in the same file. | PostgreSQL: FK on `(file_id, parent_change_id)` to `file_change(file_id, id)`. | Together the two FKs keep the origin row and its payload row from physical deletion while referenced. They do not check `kind`, freeze the reference, keep the payload readable, or encode a mutable merge base. `main` has no parent. |

`file_branch` stores `revn` (`bigint`) and `vern` (`int`), alongside `name`, `created_at`, and `modified_at`. `description`, `created_by`, `deleted_at`, and `parent_change_id` are nullable. The prefill and new file inserts seed the branch's `modified_at` from the file. Later head changes use the database clock; updates that leave the head unchanged do not touch the branch. File trash and restore do not change branch deadlines. The file FK has `ON DELETE CASCADE`, but P10 explicitly removes branches before history and payloads to handle the branch/history dependency cycle. See `mem:backend/deletion-lifecycle`.

Before adding the FK, `0160` rejects any existing payload whose `type` does not match the history row's `kind`. It copies missing snapshot bytes from `file_change.data` and missing flat redo from `file_change.changes`, keeping the original columns and deletion dates. `legacy-revision` is not the canonical commit format and does not qualify for catch-up. If a history row has neither a payload nor the source bytes for its kind, FK validation fails; the migration does not synthesize content or delete history.

The payload FK is `DEFERRABLE INITIALLY DEFERRED` so the target can write history first and its payload second in the same transaction. The 2.20.0 compatibility build pauses history inserts during cutover; it does not turn its inline redo into paired payloads. See `mem:backend/file-data/save` for the compatibility behavior.

P7.1 alone pauses `objects-gc`; the combined P10 build retires it. `:file-history-gc` never removes an origin while a branch row references it, even if either row is marked for deletion. See `mem:backend/file-data/reads-and-versions`.

**Sources:** [`file_data` DDL](../../../../backend/src/app/migrations/sql/0141-add-file-data-table.sql), [partitioned `file_change`](../../../../backend/src/app/migrations/sql/0158-partition-file-change.sql), [`storage_object_id` FK](../../../../backend/src/app/migrations/sql/0159-add-file-data-storage-object-id.sql), and [`0160` branch and history DDL](../../../../backend/src/app/migrations/sql/0160-ensure-file-change-kind-and-revision-uniqueness.sql). For storage ownership and retention, see `mem:backend/file-data-storage` and `mem:backend/file-data/reads-and-versions`.

## Save request and stored revision

| | `update-file-v2` request | `file_data(type = 'revision')` payload |
|---|---|---|
| Envelope | Closed map with `id`, `session-id`, `revn`, `vern`, `commits`, and optional `features`. | Closed map containing `commits`. |
| Commit | `commit-id`, `base-revn`, `undo-group`, `tags`, `changes`. | `id`, `base-revn`, `undo-group`, `tags`, `redo-changes`. |
| Rules | At least one commit, each with at least one change. The server checks each declared base against the live revision under the file lock. `:skip-validate` is rejected with HTTP 400. | At least one commit. The format also admits commits that the server generates, and supports unknown bases and empty redo in legacy saves. |

Both commit maps are closed and require the `undo-group` key even when its value is `nil`. An editor commit ID identifies the submitted edit; it is not the revision row ID and does not deduplicate requests.

A v2 save with accepted commits advances `revn` once and writes one revision, even if it includes a repair. It writes only the accepted prefix of editor commits; a wholly rejected save writes no revision. `file_change.changes` keeps the flat redo (the forward operations in commit order) for existing readers. The revision payload has no undo.

**Sources:** [`schema:update-file-v2` and `write-revision`](../../../../backend/src/app/rpc/commands/files_update.clj), and [`schema:payload`](../../../../common/src/app/common/types/file/revision.cljc). For validation flags and the partial-save contract, see `mem:backend/file-data/save`.
