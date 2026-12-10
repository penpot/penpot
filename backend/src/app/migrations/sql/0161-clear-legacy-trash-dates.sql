-- Clear the deletion dates that earlier releases wrote on the children of a
-- file in the trash.
--
-- Those releases dated every `file_data` row and every undated `file_change`
-- row when a file went to the trash, and cleared them again on restore.
-- Retained revisions and manual versions now follow the file, and restore no
-- longer clears their dates. Without this step, a file that is in the trash at
-- the upgrade keeps those dates: the collector deletes its History, and with
-- the pointer map its content, after the file comes back.
--
-- Treat a child date equal to the file date as inherited. A different date
-- stays in place. For a revision or snapshot payload overwritten by the old
-- cascade, restore the matching change's distinct deadline before clearing
-- matching dates. Equality is a convention: the old schema did not record provenance.
-- `updated_at` moves on file_change writes so a delta copy sees the change.
--
-- Big instances run this step by hand with operations/2.21.0-unified.md. The
-- guard below fails fast with SQLSTATE 54000 instead of hitting the pool's
-- statement timeout, which would leave the backend in a restart loop.

DO $$
DECLARE
  byte_limit  CONSTANT bigint := 256 * 1024 * 1024;
  fd_leaves   bigint;
  fc_leaves   bigint;
  total_bytes numeric;
BEGIN
  SELECT count(*) INTO fd_leaves
    FROM pg_partition_tree('file_data'::regclass) AS t
   WHERE t.isleaf;

  SELECT count(*) INTO fc_leaves
    FROM pg_partition_tree('file_change'::regclass) AS t
   WHERE t.isleaf;

  SELECT sum(bytes) INTO total_bytes
    FROM (
      SELECT pg_total_relation_size(t.relid) AS bytes
        FROM pg_partition_tree('file_data'::regclass) AS t
       WHERE t.isleaf
      UNION ALL
      SELECT pg_total_relation_size(t.relid)
        FROM pg_partition_tree('file_change'::regclass) AS t
       WHERE t.isleaf
    ) AS sizes;

  IF fd_leaves <> 16 OR fc_leaves <> 16
     OR total_bytes IS NULL
     OR total_bytes > byte_limit THEN
    RAISE EXCEPTION USING
      ERRCODE = '54000',
      MESSAGE = 'file_data and file_change are too large for the automatic legacy trash cleanup',
      DETAIL = format('Measured %s file_data leaves and %s file_change leaves; total %s bytes (limit %s).',
                      fd_leaves, fc_leaves, coalesce(total_bytes::text, 'unknown'), byte_limit),
      HINT = 'Follow operations/2.21.0-unified.md: run the batches online, verify the result and register this step as applied.';
  END IF;
END $$;

UPDATE file_data AS fd
   SET deleted_at = CASE
         WHEN fd.type IN ('snapshot', 'revision') THEN (
           SELECT CASE
                    WHEN fc.deleted_at IS DISTINCT FROM f.deleted_at THEN fc.deleted_at
                    ELSE NULL
                  END
             FROM file_change AS fc
            WHERE fc.file_id = fd.file_id AND fc.id = fd.id
              AND ((fd.type = 'snapshot' AND fc.label IS NOT NULL)
                   OR (fd.type = 'revision' AND fc.label IS NULL))
         )
         ELSE NULL
       END
  FROM file AS f
 WHERE f.id = fd.file_id
   AND f.deleted_at IS NOT NULL
   AND fd.deleted_at = f.deleted_at
   AND (fd.type NOT IN ('snapshot', 'revision')
        OR EXISTS (SELECT 1 FROM file_change AS fc
                    WHERE fc.file_id = fd.file_id AND fc.id = fd.id
                      AND ((fd.type = 'snapshot' AND fc.label IS NOT NULL)
                           OR (fd.type = 'revision' AND fc.label IS NULL))));

UPDATE file_change AS fc
   SET deleted_at = NULL, updated_at = now()
  FROM file AS f
 WHERE f.id = fc.file_id
   AND f.deleted_at IS NOT NULL
   AND fc.deleted_at = f.deleted_at;
