-- Read-only. Run after the old Valkey job workers are gone.
WITH scope AS (
  SELECT nullif(current_setting('penpot.legacy_import_profile_id', true), '')::uuid AS profile_id
)
SELECT j.id AS job_id, j.tenant, us.id AS session_id, us.profile_id,
       j.error->>'code' AS outcome, j.expires_at
  FROM public.job AS j
  JOIN public.upload_session AS us
    ON us.profile_id = j.profile_id AND us.id::text = j.params->>'upload-id'
 CROSS JOIN scope
 WHERE j.delivery_mode IS DISTINCT FROM 'postgres'
   AND j.name = 'import-binfile'
   AND j.status = 'aborted'
   AND j.error->>'code' IN ('legacy-delivery-abandoned', 'lost', 'orphan')
   AND us.deleted_at IS NULL
   AND (scope.profile_id IS NULL OR j.profile_id = scope.profile_id)
   AND NOT EXISTS (
       SELECT 1 FROM public.job AS active
        WHERE active.profile_id = us.profile_id
          AND active.name = 'import-binfile'
          AND active.status IN ('new', 'scheduled', 'running', 'retry')
          AND active.params->>'upload-id' = us.id::text
   )
 ORDER BY j.id
 LIMIT 64;
