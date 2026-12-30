-- Reject cross-bucket media references and storage object bucket changes.
--
-- The v3 export keeps the object bucket as a compatibility label, but the
-- import assigns buckets from the references. A reference pointing to an
-- object of another bucket makes the storage GC skip its blob and the
-- foreign key delete fail. Migration 0163 makes the bucket a column, so
-- the database can enforce the reference table (`app.binfile.common/storage-bucket-by-kind`).
--
-- The check reads the table's schema, not the writer's search patch, and
-- verifies only the `bucket` column: a destination marked for deletion is
-- still a valid reference. A missing destination is rejected here instead
-- of passing silently under `SET CONSTRAINTS ALL DEFERRED`, which could
-- otherwise allow inserting an object of the wrong bucket later.

CREATE OR REPLACE FUNCTION check_file_media_object_bucket()
  RETURNS trigger
  LANGUAGE plpgsql
  SET search_path TO pg_catalog
AS $$
DECLARE
  observed text;
BEGIN
  EXECUTE format('SELECT bucket FROM %I.storage_object WHERE id = $1', TG_TABLE_SCHEMA)
    INTO observed USING NEW.media_id;
  IF observed IS NULL THEN
    RAISE EXCEPTION 'file_media_object media_id references a missing storage object'
      USING ERRCODE = '23503';
  END IF;
  IF observed IS DISTINCT FROM 'file-media-object' THEN
    RAISE EXCEPTION 'file_media_object media_id must reference a file-media-object storage object'
      USING ERRCODE = '23514';
  END IF;

  IF NEW.thumbnail_id IS NOT NULL THEN
    observed := NULL;
    EXECUTE format('SELECT bucket FROM %I.storage_object WHERE id = $1', TG_TABLE_SCHEMA)
      INTO observed USING NEW.thumbnail_id;
    IF observed IS NULL THEN
      RAISE EXCEPTION 'file_media_object thumbnail_id references a missing storage object'
        USING ERRCODE = '23503';
    END IF;
    IF observed IS DISTINCT FROM 'file-media-object' THEN
      RAISE EXCEPTION 'file_media_object thumbnail_id must reference a file-media-object storage object'
        USING ERRCODE = '23514';
    END IF;
  END IF;

  RETURN NEW;
END;
$$;

CREATE OR REPLACE TRIGGER file_media_object__check_bucket__tgr
  BEFORE INSERT OR UPDATE OF media_id, thumbnail_id ON file_media_object
  FOR EACH ROW
  EXECUTE FUNCTION check_file_media_object_bucket();

CREATE OR REPLACE FUNCTION check_file_tagged_object_thumbnail_bucket()
  RETURNS trigger
  LANGUAGE plpgsql
  SET search_path TO pg_catalog
AS $$
DECLARE
  observed text;
BEGIN
  EXECUTE format('SELECT bucket FROM %I.storage_object WHERE id = $1', TG_TABLE_SCHEMA)
    INTO observed USING NEW.media_id;
  IF observed IS NULL THEN
    RAISE EXCEPTION 'file_tagged_object_thumbnail media_id references a missing storage object'
      USING ERRCODE = '23503';
  END IF;
  IF observed IS DISTINCT FROM 'file-object-thumbnail' THEN
    RAISE EXCEPTION 'file_tagged_object_thumbnail media_id must reference a file-object-thumbnail storage object'
      USING ERRCODE = '23514';
  END IF;

  RETURN NEW;
END;
$$;

CREATE OR REPLACE TRIGGER file_tagged_object_thumbnail__check_bucket__tgr
  BEFORE INSERT OR UPDATE OF media_id ON file_tagged_object_thumbnail
  FOR EACH ROW
  EXECUTE FUNCTION check_file_tagged_object_thumbnail_bucket();

CREATE OR REPLACE FUNCTION guard_storage_object_bucket()
  RETURNS trigger
  LANGUAGE plpgsql
  SET search_path TO pg_catalog
AS $$
BEGIN
  IF OLD.bucket IS DISTINCT FROM NEW.bucket THEN
    RAISE EXCEPTION 'storage_object bucket is immutable'
      USING ERRCODE = '23514';
  END IF;
  RETURN NEW;
END;
$$;

CREATE OR REPLACE TRIGGER storage_object__guard_bucket__tgr
  BEFORE UPDATE OF bucket ON storage_object
  FOR EACH ROW
  EXECUTE FUNCTION guard_storage_object_bucket();
