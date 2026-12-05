-- What the undo of the last update of a branch from its source needs
-- (`files_branch.clj::undo-file-branch-update`). The update sets aside
-- the op log rows it replaces (their `deleted_at`) and releases the old
-- merge base with the team's deletion delay; these columns name what to
-- restore and what the update left behind.
--
-- `undo_base_snapshot_id`, `undo_base_source_revn` and
-- `undo_base_branch_revn` are the base and the two counters the update
-- replaced. `undo_snapshot_id` and `undo_branch_revn` are the base the
-- update pinned and the branch file's revn after it: the undo applies
-- only while the branch still stands there, so a later save, apply or
-- update makes it stale. All NULL when there is nothing to undo; ADD
-- COLUMN without a default rewrites no row.

ALTER TABLE file_branch
  ADD COLUMN undo_base_snapshot_id uuid NULL,
  ADD COLUMN undo_base_source_revn bigint NULL,
  ADD COLUMN undo_base_branch_revn bigint NULL,
  ADD COLUMN undo_snapshot_id uuid NULL,
  ADD COLUMN undo_branch_revn bigint NULL;
