-- Stop old writers before upgrading. Large installations use the batched
-- procedure in operations/2.21.0-unified.md instead of these table locks.
LOCK TABLE file, file_library_rel, file_library_sync IN SHARE ROW EXCLUSIVE MODE;

-- Match only direct links. A sync row can also describe an indirect dependency.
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
