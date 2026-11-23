-- 0160-ensure-file-change-kind-and-revision-uniqueness already fills and
-- requires kind. Keep this step name for databases that have applied it.
-- Large tables should use operations/file-change-kind.md to build the
-- quota indexes outside the startup transaction.

COMMENT ON COLUMN file_change.kind IS
  'The kind of the row: 1 is a snapshot and 2 is a revision. The label is not used to distinguish them.';

DROP INDEX IF EXISTS file_change__user_snapshots__idx;

CREATE INDEX file_change__user_snapshots__idx
  ON file_change (file_id)
 WHERE kind = 1 AND created_by = 'user' AND deleted_at IS NULL;
