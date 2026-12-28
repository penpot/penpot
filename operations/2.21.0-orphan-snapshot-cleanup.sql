-- Run with psql -X -v ON_ERROR_STOP=1, as described in 2.21.0-unified.md.
-- This script owns its transaction. Stop and drain all writers first.
BEGIN ISOLATION LEVEL READ COMMITTED;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
LOCK TABLE public.file_change, public.file_data IN SHARE ROW EXCLUSIVE MODE;

CREATE TEMP TABLE orphan_snapshot_batch ON COMMIT DROP AS
SELECT file_id, id
FROM public.file_data
WHERE file_id = :'file_id'::uuid
  AND type = 'snapshot'
  AND (NULLIF(:'after_id', '') IS NULL OR id > NULLIF(:'after_id', '')::uuid)
ORDER BY id
LIMIT LEAST(GREATEST(:'batch_size'::integer, 1), 1000);

CREATE TEMP TABLE orphan_snapshot_released (storage_object_id uuid) ON COMMIT DROP;

WITH removed AS (
  DELETE FROM public.file_data AS fd
  USING orphan_snapshot_batch AS b
  WHERE fd.file_id = b.file_id AND fd.id = b.id
    AND fd.file_id = :'file_id'::uuid AND fd.type = 'snapshot'
    AND NOT EXISTS (
      SELECT 1 FROM public.file_change AS fc
      WHERE fc.file_id = fd.file_id AND fc.id = fd.id
    )
  RETURNING fd.storage_object_id
)
INSERT INTO orphan_snapshot_released SELECT storage_object_id FROM removed;

SELECT so.id
FROM public.storage_object AS so
WHERE so.id IN (SELECT storage_object_id FROM orphan_snapshot_released)
ORDER BY so.id
FOR UPDATE;

UPDATE public.storage_object
SET touched_at = now()
WHERE id IN (SELECT storage_object_id FROM orphan_snapshot_released);

SELECT (SELECT count(*) FROM orphan_snapshot_batch) AS scanned,
       (SELECT count(*) FROM orphan_snapshot_released) AS removed,
       (SELECT id FROM orphan_snapshot_batch ORDER BY id DESC LIMIT 1) AS next_id;
COMMIT;
