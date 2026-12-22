-- Drop the dead schema of the `file` table and set a realistic fillfactor.
--
-- `file.data` stays: `sql:files-with-data` still selects it as `legacy_data`
-- and `fdata/resolve-file-data` keeps the read-only `legacy-db` backend.
--
-- The TOAST that `0157-migrate-legacy-file-data` left unreferenced is not
-- reclaimed here: only a table rewrite returns it to the operating system.
-- See `operations/2.20.1-file-table.md`.
--
-- The runner wraps every pending step in one transaction, so a plain
-- `DROP INDEX` takes an `ACCESS EXCLUSIVE` lock on `file`. Instances with
-- steady traffic apply this step by hand and register it before deploying;
-- the `IF EXISTS` keeps it safe for the ones that do not. See
-- `operations/2.20.1-file-table.md`.
DROP INDEX IF EXISTS file__modified_at__with__data__idx;
DROP INDEX IF EXISTS file__data_ref_id__idx;

-- Leftover of `operations/2.19.0-migrate-legacy-file-data.md`: it only exists
-- in instances that followed that procedure.
DROP INDEX IF EXISTS tmp_file_mig;

ALTER TABLE file DROP COLUMN IF EXISTS data_ref_id;
ALTER TABLE file DROP COLUMN IF EXISTS data_backend;

-- `0125` set 50 for HOT updates that cannot happen: `persist-file!` writes
-- `modified_at` and sets `has_media_trimmed = false` in the same update, and
-- `modified_at` is indexed by the partial index on `modified_at` whose
-- predicate is `has_media_trimmed IS FALSE`. Every save rewrites an index
-- entry, so no update is HOT and a reserve only adds pages. Back to the
-- default 100; the value applies to the next page placement, so new rows and
-- new row versions reuse the space the old values kept closed.
ALTER TABLE file SET (fillfactor = 100);
