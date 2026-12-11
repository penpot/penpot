-- Stop writers before running this migration. See operations/2.21.0-unified.md
-- for the rolling upgrade procedure.

-- Preserve the kinds written by existing writers. For untyped rows, inline
-- data identifies a legacy snapshot even if it has no label.
UPDATE file_change
   SET kind = CASE WHEN label IS NOT NULL OR data IS NOT NULL THEN 1 ELSE 2 END
 WHERE kind IS NULL;

ALTER TABLE file_change ALTER COLUMN kind SET NOT NULL;

-- A collision aborts the entire step, including the backfill and registry
-- entry. Expired rows still occupy their slots until physically removed.
CREATE UNIQUE INDEX file_change__file_id__kind__revn__idx
  ON file_change (file_id, kind, revn);
