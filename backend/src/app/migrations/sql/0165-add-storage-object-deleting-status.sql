-- The previous CHECK already guarantees all existing rows meet this one.
ALTER TABLE storage_object
  DROP CONSTRAINT storage_object_status_check,
  ADD CONSTRAINT storage_object_status_check
  CHECK (status IN ('pending', 'valid', 'deleting')
         AND (status <> 'deleting' OR deleted_at IS NOT NULL)) NOT VALID;

-- Older writers promote by ID alone. A row handed to physical GC cannot
-- become readable again, even if an old writer tries to promote it.
CREATE FUNCTION storage_object__prevent_deleting_status_change()
RETURNS trigger AS $$
BEGIN
  RAISE EXCEPTION 'cannot change the status of a deleting storage object'
    USING ERRCODE = 'check_violation';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER storage_object__prevent_deleting_status_change__tgr
BEFORE UPDATE OF status ON storage_object
FOR EACH ROW
WHEN (OLD.status = 'deleting' AND NEW.status IS DISTINCT FROM OLD.status)
EXECUTE FUNCTION storage_object__prevent_deleting_status_change();
