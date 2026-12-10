-- Upgrade `file_change` for the boot path: measure the table, take the
-- exclusive lock, check the history, fill `kind`, require it and build the
-- unique index.
--
-- This path assumes the instance can stop writers for the duration of the
-- lock. It is the tradeoff path: on a table within the boot budget the work
-- is short; on a larger table the size guard aborts with SQLSTATE 54000
-- before the lock and points to operations/2.21.0-unified.md. An instance
-- that cannot stop uses that runbook, which pre-registers this step and does
-- the same work online.
--
-- The guard runs first. `pg_total_relation_size` opens every leaf with
-- AccessShareLock, so a short `lock_timeout` bounds that wait; a foreign
-- ACCESS EXCLUSIVE (a VACUUM FULL, for example) surfaces as 55P03. The
-- exclusive lock comes after the guard: `NOWAIT` fails with 55P03 when a
-- writer is still active, which also means "use the runbook". From the lock
-- on, the coherence check, the backfill and the index build see the same
-- history.
--
-- The step does not change retention. It fills `kind` only where it is NULL
-- and aborts on a contradiction or a duplicate instead of choosing a row.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
  byte_limit  CONSTANT bigint := 64 * 1024 * 1024;
  leaves      bigint;
  measured    bigint;
  total_bytes numeric;
BEGIN
  -- Measure allocated heap, TOAST and index bytes without scanning rows or
  -- relying on row estimates. Keep the cap low: the backfill can rewrite
  -- every row and the constraint and index build scan the table under lock.
  SELECT count(*), count(bytes), sum(bytes)
    INTO leaves, measured, total_bytes
    FROM (
      SELECT pg_total_relation_size(relid) AS bytes
        FROM pg_partition_tree('file_change')
       WHERE isleaf
    ) AS partitions;

  IF leaves <> 16 OR measured <> leaves OR total_bytes > byte_limit THEN
    RAISE EXCEPTION USING
      ERRCODE = '54000',
      MESSAGE = 'file_change is too large or could not be fully measured for the automatic migration',
      DETAIL = format('Measured %s of %s leaves (expected 16); total %s bytes (limit %s).',
                      measured, leaves, coalesce(total_bytes::text, 'unknown'), byte_limit),
      HINT = 'Follow operations/2.21.0-unified.md. Register the step as applied only after installing and verifying the schema.';
  END IF;
END $$;

SET LOCAL lock_timeout = DEFAULT;

-- The table fits the boot budget. Take the exclusive lock for the rest; a
-- writer still active makes this fail with 55P03, so use the runbook.
LOCK TABLE file_change IN ACCESS EXCLUSIVE MODE NOWAIT;

-- From here the check, backfill and index build see the same history.
DO $$
BEGIN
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
