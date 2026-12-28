-- Run in the READ COMMITTED transaction in 2.21.0-unified.md.
-- No job IDs (or more than 64) means no changes to application rows.
CREATE TEMP TABLE legacy_import_upload_cleanup (
  session_id uuid PRIMARY KEY,
  profile_id uuid NOT NULL
) ON COMMIT DROP;

WITH args AS (
  SELECT coalesce(nullif(current_setting('penpot.legacy_import_job_ids', true), ''), '{}')::uuid[] AS ids
)
INSERT INTO pg_temp.legacy_import_upload_cleanup
SELECT us.id, us.profile_id
  FROM public.upload_session AS us
 WHERE us.deleted_at IS NULL
   AND us.id IN (
       SELECT candidate.id FROM args
       JOIN public.job AS j ON cardinality(args.ids) BETWEEN 1 AND 64 AND j.id = ANY(args.ids)
       JOIN public.upload_session AS candidate
         ON candidate.profile_id = j.profile_id AND candidate.id::text = j.params->>'upload-id'
       WHERE j.delivery_mode IS DISTINCT FROM 'postgres'
         AND j.name = 'import-binfile'
         AND j.status = 'aborted'
         AND j.error->>'code' IN ('legacy-delivery-abandoned', 'lost', 'orphan')
   )
 ORDER BY us.id
 FOR UPDATE OF us SKIP LOCKED;

-- Use a fresh snapshot after acquiring the upload locks. Lock the evidence
-- rows so concurrent job retention cannot erase them before the cleanup.
WITH evidence AS MATERIALIZED (
  SELECT u.session_id
    FROM pg_temp.legacy_import_upload_cleanup AS u
    JOIN public.job AS j
      ON j.profile_id = u.profile_id AND j.params->>'upload-id' = u.session_id::text
   WHERE j.id = ANY(coalesce(nullif(current_setting('penpot.legacy_import_job_ids', true), ''), '{}')::uuid[])
     AND j.delivery_mode IS DISTINCT FROM 'postgres'
     AND j.name = 'import-binfile'
     AND j.status = 'aborted'
     AND j.error->>'code' IN ('legacy-delivery-abandoned', 'lost', 'orphan')
   ORDER BY j.id
   FOR UPDATE OF j SKIP LOCKED
)
DELETE FROM pg_temp.legacy_import_upload_cleanup AS u
 WHERE NOT EXISTS (SELECT 1 FROM evidence AS e WHERE e.session_id = u.session_id)
    OR EXISTS (
       SELECT 1 FROM public.job AS active
        WHERE active.profile_id = u.profile_id
          AND active.name = 'import-binfile'
          AND active.status IN ('new', 'scheduled', 'running', 'retry')
          AND active.params->>'upload-id' = u.session_id::text
    );

WITH chunks AS (
  DELETE FROM public.upload_session_chunk AS c
   USING pg_temp.legacy_import_upload_cleanup AS u
   WHERE c.session_id = u.session_id
   RETURNING c.object_id
)
UPDATE public.storage_object
   SET touched_at = clock_timestamp()
 WHERE id IN (SELECT object_id FROM chunks);

DELETE FROM public.upload_session AS us
 USING pg_temp.legacy_import_upload_cleanup AS u
 WHERE us.id = u.session_id
 RETURNING us.id AS session_id, us.profile_id;
