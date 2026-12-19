-- psql: set file_id to one UUID before including this file.
-- This inventory is a point-in-time finding, not authorization to delete.
-- A snapshot without any matching file_change is safe after locked revalidation.
-- That contract does not apply to fragments, revisions, or other types.
WITH scope AS (
  SELECT :'file_id'::uuid AS file_id
), pairs AS (
  SELECT COALESCE(fd.file_id, fc.file_id) AS file_id,
         COALESCE(fd.id, fc.id) AS id,
         fd.id IS NOT NULL AS data_row_present,
         fd.type AS data_type,
         fd.created_at AS data_created_at,
         fd.deleted_at AS data_deleted_at,
         fd.backend AS data_backend,
         fd.storage_object_id,
         fc.id IS NOT NULL AS change_row_present,
         fc.kind AS change_kind,
         fc.has_label AS change_has_label,
         fc.has_inline_data AS change_has_inline_data,
         fc.created_at AS change_created_at,
         fc.deleted_at AS change_deleted_at
  FROM (SELECT file_id, id, type, created_at, deleted_at, backend, storage_object_id
        FROM public.file_data WHERE file_id = (SELECT file_id FROM scope)) AS fd
  FULL JOIN (SELECT file_id, id, kind, label IS NOT NULL AS has_label,
                    data IS NOT NULL AS has_inline_data, created_at, deleted_at
             FROM public.file_change WHERE file_id = (SELECT file_id FROM scope)) AS fc
    ON fc.file_id = fd.file_id AND fc.id = fd.id
)
SELECT p.*,
       CASE
         WHEN NOT p.data_row_present THEN 'absent'
         WHEN p.data_type IN ('main', 'snapshot', 'revision', 'legacy-revision', 'fragment') THEN p.data_type
         ELSE 'unknown'
       END AS data_class,
       CASE
         WHEN NOT p.change_row_present THEN 'absent'
         WHEN p.change_kind = 1 AND p.change_has_label THEN 'snapshot'
         WHEN p.change_kind = 2 AND NOT p.change_has_label THEN 'revision'
         ELSE 'unknown'
       END AS change_class,
       f.id IS NOT NULL AS file_present,
       f.deleted_at AS file_deleted_at,
       pr.id AS project_id,
       pr.deleted_at AS project_deleted_at,
       t.id AS team_id,
       t.deleted_at AS team_deleted_at
FROM pairs AS p
LEFT JOIN public.file AS f ON f.id = p.file_id
LEFT JOIN public.project AS pr ON pr.id = f.project_id
LEFT JOIN public.team AS t ON t.id = pr.team_id
ORDER BY p.id;
