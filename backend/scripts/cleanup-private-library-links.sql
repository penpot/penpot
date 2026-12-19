-- Run only in the maintenance window described in the rollout runbook.
-- Stop all application writers before starting, including old workers.
BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '5min';

-- These locks exclude publication, relation and sync writers until commit.
-- A busy database fails instead of waiting indefinitely.
LOCK TABLE file, file_library_rel, file_library_sync IN SHARE ROW EXCLUSIVE MODE;

SELECT count(*) AS private_library_links_before
  FROM file_library_rel AS rel
  JOIN file AS library ON library.id = rel.library_file_id
 WHERE library.is_shared IS NOT TRUE;

DELETE FROM file_library_sync AS sync
 USING file_library_rel AS rel, file AS library
 WHERE sync.file_id = rel.file_id
   AND sync.library_file_id = rel.library_file_id
   AND library.id = rel.library_file_id
   AND library.is_shared IS NOT TRUE;

DELETE FROM file_library_rel AS rel
 USING file AS library
 WHERE library.id = rel.library_file_id
   AND library.is_shared IS NOT TRUE;

SELECT count(*) AS private_library_links_after
  FROM file_library_rel AS rel
  JOIN file AS library ON library.id = rel.library_file_id
 WHERE library.is_shared IS NOT TRUE;

COMMIT;
