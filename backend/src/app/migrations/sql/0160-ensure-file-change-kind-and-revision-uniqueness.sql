-- Stop writers before upgrading. Lock the parent and every leaf before
-- measuring so the check, backfill and index build see the same history.
-- Fail fast if another session is still using the table.
LOCK TABLE file_change IN ACCESS EXCLUSIVE MODE NOWAIT;

DO $$
DECLARE
  byte_limit CONSTANT bigint := 64 * 1024 * 1024;
  leaves bigint;
  measured_leaves bigint;
  total_bytes numeric;
BEGIN
  -- Measure allocated heap, TOAST and index bytes without scanning rows or
  -- relying on row estimates. Keep the cap low: the backfill can rewrite
  -- every row and the constraint and index build scan the table under lock.
  SELECT count(*), count(bytes), sum(bytes)
    INTO leaves, measured_leaves, total_bytes
    FROM (
      SELECT pg_total_relation_size(relid) AS bytes
        FROM pg_partition_tree('file_change')
       WHERE isleaf
    ) AS partitions;

  IF leaves <> 16 OR measured_leaves <> leaves OR total_bytes > byte_limit THEN
    RAISE EXCEPTION USING
      ERRCODE = '54000',
      MESSAGE = 'file_change is too large or could not be fully measured for the automatic migration',
      DETAIL = format('Measured %s of %s leaves (expected 16); total %s bytes (limit %s).',
                      measured_leaves, leaves, coalesce(total_bytes::text, 'unknown'), byte_limit),
      HINT = 'Follow operations/2.21.0-unified.md. Register the step as applied only after installing and verifying the schema.';
  END IF;

  -- Validate existing assignments before changing anything. NULL kinds
  -- were allowed for compatibility and are the only rows we can backfill.
  IF EXISTS (
    SELECT 1 FROM file_change
     WHERE kind <> CASE WHEN label IS NOT NULL THEN 1 ELSE 2 END
  ) THEN
    RAISE EXCEPTION USING
      ERRCODE = '23514',
      MESSAGE = 'file_change contains a kind that does not match its label',
      HINT = 'Investigate the inconsistent rows before retrying; see operations/2.21.0-unified.md.';
  END IF;
END $$;

UPDATE file_change
   SET kind = CASE WHEN label IS NOT NULL THEN 1 ELSE 2 END
 WHERE kind IS NULL;

ALTER TABLE file_change ALTER COLUMN kind SET NOT NULL;

-- A collision aborts the entire step, including the backfill and registry
-- entry. Expired rows still occupy their slots until physically removed.
CREATE UNIQUE INDEX file_change__file_id__kind__revn__idx
  ON file_change (file_id, kind, revn);
