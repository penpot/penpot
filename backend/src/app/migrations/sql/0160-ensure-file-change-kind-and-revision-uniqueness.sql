-- Stop writers before running this migration. See operations/2.21.0-unified.md
-- for the rolling upgrade procedure.

-- BEGIN BRANCH PREPARATION
CREATE TABLE file_branch (
  file_id uuid NOT NULL,
  id uuid NOT NULL,
  revn bigint NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  modified_at timestamptz NOT NULL DEFAULT now(),
  deleted_at timestamptz,
  vern int NOT NULL,
  parent_change_id uuid,
  created_by uuid,
  name text NOT NULL,
  description text,
  PRIMARY KEY (file_id, id),
  CONSTRAINT file_branch_file_fkey FOREIGN KEY (file_id)
    REFERENCES file (id) ON DELETE CASCADE DEFERRABLE,
  CONSTRAINT file_branch_parent_change_fkey FOREIGN KEY (file_id, parent_change_id)
    REFERENCES file_change (file_id, id) ON DELETE NO ACTION DEFERRABLE,
  CONSTRAINT file_branch_created_by_fkey FOREIGN KEY (created_by)
    REFERENCES profile (id) ON DELETE SET NULL
) PARTITION BY HASH (file_id);

CREATE TABLE file_branch_00 PARTITION OF file_branch FOR VALUES WITH (MODULUS 16, REMAINDER 0);
CREATE TABLE file_branch_01 PARTITION OF file_branch FOR VALUES WITH (MODULUS 16, REMAINDER 1);
CREATE TABLE file_branch_02 PARTITION OF file_branch FOR VALUES WITH (MODULUS 16, REMAINDER 2);
CREATE TABLE file_branch_03 PARTITION OF file_branch FOR VALUES WITH (MODULUS 16, REMAINDER 3);
CREATE TABLE file_branch_04 PARTITION OF file_branch FOR VALUES WITH (MODULUS 16, REMAINDER 4);
CREATE TABLE file_branch_05 PARTITION OF file_branch FOR VALUES WITH (MODULUS 16, REMAINDER 5);
CREATE TABLE file_branch_06 PARTITION OF file_branch FOR VALUES WITH (MODULUS 16, REMAINDER 6);
CREATE TABLE file_branch_07 PARTITION OF file_branch FOR VALUES WITH (MODULUS 16, REMAINDER 7);
CREATE TABLE file_branch_08 PARTITION OF file_branch FOR VALUES WITH (MODULUS 16, REMAINDER 8);
CREATE TABLE file_branch_09 PARTITION OF file_branch FOR VALUES WITH (MODULUS 16, REMAINDER 9);
CREATE TABLE file_branch_10 PARTITION OF file_branch FOR VALUES WITH (MODULUS 16, REMAINDER 10);
CREATE TABLE file_branch_11 PARTITION OF file_branch FOR VALUES WITH (MODULUS 16, REMAINDER 11);
CREATE TABLE file_branch_12 PARTITION OF file_branch FOR VALUES WITH (MODULUS 16, REMAINDER 12);
CREATE TABLE file_branch_13 PARTITION OF file_branch FOR VALUES WITH (MODULUS 16, REMAINDER 13);
CREATE TABLE file_branch_14 PARTITION OF file_branch FOR VALUES WITH (MODULUS 16, REMAINDER 14);
CREATE TABLE file_branch_15 PARTITION OF file_branch FOR VALUES WITH (MODULUS 16, REMAINDER 15);

CREATE INDEX file_branch__parent_change__idx ON file_branch (file_id, parent_change_id)
  WHERE parent_change_id IS NOT NULL;

CREATE INDEX file_branch__created_by__idx ON file_branch (created_by)
  WHERE created_by IS NOT NULL;

CREATE FUNCTION insert_default_file_branch() RETURNS trigger
  LANGUAGE plpgsql SET search_path TO pg_catalog AS $$
BEGIN
  -- Use the source table's schema, not the writer's search path.
  -- Restore can write a historical file.modified_at. Only initial file
  -- creation seeds the branch timestamp from the file.
  EXECUTE format(
    'INSERT INTO %I.file_branch (file_id, id, name, created_at, revn, vern, modified_at)
       VALUES ($1, $2, $3, $4, $5, $6, $7)
     ON CONFLICT (file_id, id) DO UPDATE
       SET revn = EXCLUDED.revn, vern = EXCLUDED.vern, modified_at = EXCLUDED.modified_at',
    TG_TABLE_SCHEMA)
  USING NEW.id, '00000000-0000-0000-0000-000000000000'::uuid, 'main', NEW.created_at,
        NEW.revn, NEW.vern, CASE WHEN TG_OP = 'UPDATE' THEN clock_timestamp() ELSE NEW.modified_at END;
  RETURN NEW;
END;
$$;

CREATE TRIGGER file__insert_default_branch__tgr
  AFTER INSERT ON file
  FOR EACH ROW EXECUTE FUNCTION insert_default_file_branch();

CREATE TRIGGER file__update_default_branch__tgr
  AFTER UPDATE OF revn, vern ON file
  FOR EACH ROW
  WHEN (OLD.revn IS DISTINCT FROM NEW.revn OR OLD.vern IS DISTINCT FROM NEW.vern)
  EXECUTE FUNCTION insert_default_file_branch();

-- The constant default also assigns existing history to its file's main
-- branch without updating the rows.
ALTER TABLE file_change ADD COLUMN branch_id uuid NOT NULL
  DEFAULT '00000000-0000-0000-0000-000000000000';
-- END BRANCH PREPARATION

-- BEGIN BRANCH PREFILL
INSERT INTO file_branch (file_id, id, name, created_at, revn, vern, modified_at)
SELECT id, '00000000-0000-0000-0000-000000000000', 'main', created_at, revn, vern, modified_at
FROM file
ON CONFLICT (file_id, id) DO NOTHING;
-- END BRANCH PREFILL

-- Preserve the kinds written by existing writers. For untyped rows, inline
-- data identifies a legacy snapshot even if it has no label.
UPDATE file_change
   SET kind = CASE WHEN label IS NOT NULL OR data IS NOT NULL THEN 1 ELSE 2 END
 WHERE kind IS NULL;

ALTER TABLE file_change ALTER COLUMN kind SET NOT NULL;

-- The FK checks keys, not types. Do not mistake an existing payload of
-- another type for the content of a history row.
DO $$
DECLARE
  mismatch record;
BEGIN
  SELECT fc.file_id, fc.id, fc.kind, fd.type INTO mismatch
  FROM file_change AS fc
  JOIN file_data AS fd USING (file_id, id)
  WHERE (fc.kind = 1 AND fd.type <> 'snapshot')
     OR (fc.kind = 2 AND fd.type <> 'revision')
  LIMIT 1;

  IF FOUND THEN
    RAISE EXCEPTION 'History row % of file % has payload type % for kind %',
      mismatch.id, mismatch.file_id, mismatch.type, mismatch.kind
      USING ERRCODE = '23514';
  END IF;
END;
$$;

-- BEGIN LEGACY REVISION RETIREMENT
-- Unpaired revisions belong to the old save history. Do not migrate their
-- inline redo into the new model. A paired row was checked above.
DELETE FROM file_change AS fc
WHERE fc.kind = 2
  AND NOT EXISTS (SELECT 1 FROM file_data AS fd WHERE (fd.file_id, fd.id) = (fc.file_id, fc.id));
-- END LEGACY REVISION RETIREMENT

-- BEGIN HISTORY PAYLOAD BACKFILL
INSERT INTO file_data (file_id, id, created_at, modified_at, deleted_at, type, backend, data)
SELECT fc.file_id, fc.id, fc.created_at, COALESCE(fc.updated_at, fc.created_at), fc.deleted_at,
       'snapshot', 'db', fc.data
FROM file_change AS fc
WHERE fc.kind = 1 AND fc.data IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM file_data AS fd WHERE (fd.file_id, fd.id) = (fc.file_id, fc.id))
ON CONFLICT (file_id, id) DO NOTHING;
-- END HISTORY PAYLOAD BACKFILL

-- BEGIN BRANCH CONSTRAINT
ALTER TABLE file_change ADD CONSTRAINT file_change_branch_fkey
  FOREIGN KEY (file_id, branch_id) REFERENCES file_branch (file_id, id) DEFERRABLE;
-- END BRANCH CONSTRAINT

-- BEGIN HISTORY PAYLOAD CONSTRAINT
-- A snapshot with neither a payload nor inline bytes fails validation.
ALTER TABLE file_change ADD CONSTRAINT file_change_payload_fkey
  FOREIGN KEY (file_id, id) REFERENCES file_data (file_id, id)
  ON DELETE NO ACTION DEFERRABLE INITIALLY DEFERRED;
-- END HISTORY PAYLOAD CONSTRAINT

-- A collision aborts the entire step, including the backfill and registry
-- entry. Expired rows still occupy their slots until physically removed.
CREATE UNIQUE INDEX file_change__file_id__branch_id__kind__revn__idx
  ON file_change (file_id, branch_id, kind, revn);

CREATE INDEX file_change__active_user_snapshots__idx
  ON file_change (file_id)
  WHERE kind = 1 AND created_by = 'user' AND deleted_at IS NULL;

DROP INDEX file_change__user_snapshots__idx;
