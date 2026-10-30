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
-- Both statements filter by `deleted_at IS NOT NULL`, so a second run rewrites
-- nothing and the planner can use the partial deleted_at indexes. The step
-- clears every `file_data` row of a trashed file and the `file_change` rows
-- with a label (versions). Revision rows without a label keep the date they
-- carry: the latest releases gave every new revision its own hour, older rows
-- had no date and the old trash dated them, and the collector takes them as
-- before. `updated_at` moves in `file_change` as a write mark, like
-- `delete-object :snapshot` does, so a delta copy sees the change.
--
-- Accepted consequences, all on data written before the upgrade:
-- - An automatic snapshot, or a version deleted on purpose, of a file that is
--   in the trash loses its own date, because an old trash date and a
--   deliberate one are indistinguishable.
-- - Fragments that the old `file-gc` marked lose that mark, so they stay until
--   the file expires instead of being collected earlier.
-- - A revision payload is cleared while its revision row may keep its date.
--   That leaves an undated payload behind until the file expires if the row is
--   collected first. No released branch writes this pair yet; it can only
--   appear during a rolling deploy.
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
   SET deleted_at = NULL
  FROM file AS f
 WHERE f.id = fd.file_id
   AND f.deleted_at IS NOT NULL
   AND fd.deleted_at IS NOT NULL;

UPDATE file_change AS fc
   SET deleted_at = NULL, updated_at = now()
  FROM file AS f
 WHERE f.id = fc.file_id
   AND f.deleted_at IS NOT NULL
   AND fc.label IS NOT NULL
   AND fc.deleted_at IS NOT NULL;
