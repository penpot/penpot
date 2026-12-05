-- Large tables should use the procedure in operations/file-change-kind.md
-- to avoid a backfill, table scan and index build during startup.

-- Use the old convention only for untyped rows. Leave the updated_at
-- watermark and all other columns unchanged.
UPDATE file_change
   SET kind = CASE WHEN label IS NOT NULL THEN 1 ELSE 2 END
 WHERE kind IS NULL;

ALTER TABLE file_change ALTER COLUMN kind SET NOT NULL;

COMMENT ON COLUMN file_change.kind IS
  'The kind of the row: 1 is a snapshot and 2 is a revision. The label is not used to distinguish them.';

DROP INDEX IF EXISTS file_change__user_snapshots__idx;

CREATE INDEX file_change__user_snapshots__idx
  ON file_change (file_id)
 WHERE kind = 1 AND created_by = 'user' AND deleted_at IS NULL;
