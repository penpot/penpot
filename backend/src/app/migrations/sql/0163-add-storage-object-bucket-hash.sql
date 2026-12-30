-- Persist the logical bucket and content hash of storage objects in columns.
--
-- Until now both values lived inside `storage_object.metadata`, a JSONB
-- document that accepts two encodings (legacy Transit `"~:"` keys and
-- plain JSON keys). PostgreSQL cannot enforce a cross-table bucket check
-- over arbitrary JSON, and deduplication needs an expression index per
-- encoding.
--
-- `bucket` and `hash` become columns. `metadata` stays: it is still the
-- source of the remaining attributes (`content-type`, `profile-id`,
-- `organization-id` and the file-data ids) and, during the rollout, the
-- compatibility mirror older binaries read. New code writes both sides
-- and reads the columns first.
--
-- This migration runs on a fresh database and on small instances. A large
-- instance builds the same end state online with `operations/2.22.0-unified.md`,
-- marks this step as applied and does not boot this work. The automatic
-- path refuses tables over 10000 rows because its UPDATE and index build
-- happen inside the single transaction of the migration runner.

-- 0. Guard before touching anything: the count is bounded (reads at most
--    10001 rows) and works before the new columns exist.
DO $$
DECLARE
  row_count bigint;
BEGIN
  SELECT count(*) INTO row_count
    FROM (SELECT 1 FROM storage_object LIMIT 10001) AS sample;
  IF row_count > 10000 THEN
    RAISE EXCEPTION 'storage_object is too large for the automatic bucket/hash migration: follow operations/2.22.0-unified.md';
  END IF;
END;
$$;

-- 1. Nullable columns until the backfill completes. `bucket` becomes
--    NOT NULL below; `hash` stays nullable because some objects have no
--    hash.
ALTER TABLE storage_object
  ADD COLUMN IF NOT EXISTS bucket text,
  ADD COLUMN IF NOT EXISTS hash text;

-- 2. Extraction shared by the trigger and the backfill. It reproduces
--    `app.storage.schema/normalize-metadata` over raw documents whose
--    keys may carry the Transit keyword prefix:
--      - `bucket` / `~:bucket` (non-empty) wins over `reference` /
--        `~:reference`;
--      - a leading "~:" is stripped from the value, without trimming;
--      - an empty or missing value falls through to the default bucket;
--      - a textual `hash` / `~:hash` is copied verbatim, including the
--        algorithm prefix; a non-string value or an absent key leaves
--        NULL without rewriting the document;
--      - a SQL NULL or non-object document derives the default bucket
--        and a NULL hash without rewriting the corrupt document.
--    `search_path` is pinned because the function is called from triggers
--    under whatever path the writer has.
CREATE OR REPLACE FUNCTION storage_object_bucket_hash(metadata jsonb)
  RETURNS TABLE (bucket text, hash text)
  LANGUAGE sql
  IMMUTABLE
  SET search_path TO pg_catalog
AS $$
  WITH input AS (
    SELECT CASE
             WHEN jsonb_typeof(metadata) = 'object' THEN metadata
             ELSE '{}'::jsonb
           END AS doc
  ), candidates AS (
    SELECT doc->>'bucket' AS b1,
           doc->>'~:bucket' AS b2,
           doc->>'reference' AS r1,
           doc->>'~:reference' AS r2,
           CASE WHEN jsonb_typeof(doc->'hash') = 'string'
                THEN doc->>'hash' END AS h1,
           CASE WHEN jsonb_typeof(doc->'~:hash') = 'string'
                THEN doc->>'~:hash' END AS h2
      FROM input
  )
  SELECT COALESCE(nullif(CASE WHEN b1 LIKE '~:%' THEN substr(b1, 3) ELSE b1 END, ''),
                  nullif(CASE WHEN b2 LIKE '~:%' THEN substr(b2, 3) ELSE b2 END, ''),
                  nullif(CASE WHEN r1 LIKE '~:%' THEN substr(r1, 3) ELSE r1 END, ''),
                  nullif(CASE WHEN r2 LIKE '~:%' THEN substr(r2, 3) ELSE r2 END, ''),
                  'file-media-object'),
         COALESCE(h1, h2)
    FROM candidates;
$$;

-- 3. Compatibility trigger for writers that still populate only
--    `metadata`. It fills each null column independently and never
--    rewrites `metadata`. The helper is resolved through the table's
--    schema, not the writer's search path.
CREATE OR REPLACE FUNCTION fill_storage_object_bucket_hash()
  RETURNS trigger
  LANGUAGE plpgsql
  SET search_path TO pg_catalog
AS $$
DECLARE
  derived_bucket text;
  derived_hash   text;
BEGIN
  IF NEW.bucket IS NULL OR NEW.hash IS NULL THEN
    EXECUTE format(
      'SELECT bucket, hash FROM %I.storage_object_bucket_hash($1)',
      TG_TABLE_SCHEMA)
      INTO derived_bucket, derived_hash
      USING NEW.metadata;

    IF NEW.bucket IS NULL THEN
      NEW.bucket := derived_bucket;
    END IF;
    IF NEW.hash IS NULL THEN
      NEW.hash := derived_hash;
    END IF;
  END IF;
  RETURN NEW;
END;
$$;

CREATE OR REPLACE TRIGGER storage_object__fill_bucket_hash__tgr
  BEFORE INSERT OR UPDATE OF metadata ON storage_object
  FOR EACH ROW
  EXECUTE FUNCTION fill_storage_object_bucket_hash();

-- 4. Backfill in one batch: rows with a missing bucket or a missing hash
--    that the metadata still provides. Existing non-null values are
--    never overwritten, and rows already complete or without any hash
--    are not rewritten on a repeat.
WITH derived AS (
  SELECT so.id,
         extraction.bucket,
         extraction.hash
    FROM storage_object AS so
   CROSS JOIN LATERAL storage_object_bucket_hash(so.metadata) AS extraction
   WHERE so.bucket IS NULL
      OR (so.hash IS NULL AND extraction.hash IS NOT NULL)
)
UPDATE storage_object AS so
   SET bucket = COALESCE(so.bucket, derived.bucket),
       hash   = COALESCE(so.hash, derived.hash)
  FROM derived
 WHERE so.id = derived.id;

-- 5. The backfill must leave no bucket NULL and no textual hash behind.
DO $$
DECLARE
  missing_buckets bigint;
  missing_hashes  bigint;
BEGIN
  SELECT count(*) INTO missing_buckets
    FROM storage_object
   WHERE bucket IS NULL;
  IF missing_buckets > 0 THEN
    RAISE EXCEPTION 'storage_object still has % rows without bucket', missing_buckets;
  END IF;

  SELECT count(*) INTO missing_hashes
    FROM storage_object AS so
   CROSS JOIN LATERAL storage_object_bucket_hash(so.metadata) AS extraction
   WHERE so.hash IS NULL AND extraction.hash IS NOT NULL;
  IF missing_hashes > 0 THEN
    RAISE EXCEPTION 'storage_object still has % rows with an untranslated hash', missing_hashes;
  END IF;
END;
$$;

ALTER TABLE storage_object ALTER COLUMN bucket SET NOT NULL;

-- 6. Dedup lookup index over the columns. The legacy expression indexes
--    (`0068` and `0156`) stay until every old binary is retired; the
--    cleanup phase of the runbook drops them.
CREATE INDEX IF NOT EXISTS storage_object__hash_bucket_backend__idx
    ON storage_object (hash, bucket, backend)
 WHERE deleted_at IS NULL AND status = 'valid';
