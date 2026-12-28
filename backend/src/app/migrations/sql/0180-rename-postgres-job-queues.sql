-- Stop writers on the old PostgreSQL routes before moving pending jobs.
-- Leave Valkey rows and terminal history on their original queues.
SET LOCAL lock_timeout = '5s';
LOCK TABLE job IN EXCLUSIVE MODE;

CREATE TEMP TABLE unsettled_postgres_jobs (
    id uuid NOT NULL,
    queue text NOT NULL,
    CONSTRAINT postgres_queue_rename_requires_settled_attempts CHECK (false)
) ON COMMIT DROP;

INSERT INTO unsettled_postgres_jobs (id, queue)
SELECT id, queue
  FROM job
 WHERE delivery_mode = 'postgres'
   AND queue LIKE 'postgres/%'
   AND status IN ('new', 'scheduled', 'running', 'retry')
   AND (status = 'running' OR attempt_token IS NOT NULL OR lease_until IS NOT NULL)
 LIMIT 1;

-- A conflicting live job makes the unique index abort the move.
UPDATE job
   SET queue = CASE queue
       WHEN 'postgres/default' THEN 'application'
       WHEN 'postgres/webhooks' THEN 'webhook-delivery'
       WHEN 'postgres/binfile' THEN 'binfile-processing'
       WHEN 'postgres/cron' THEN 'maintenance'
       WHEN 'postgres/exporter' THEN 'render-exports'
       ELSE substr(queue, length('postgres/') + 1)
   END
 WHERE delivery_mode = 'postgres'
   AND queue LIKE 'postgres/%'
   AND status IN ('new', 'scheduled', 'retry');
