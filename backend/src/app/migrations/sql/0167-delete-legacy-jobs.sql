-- Stop all Valkey job writers first. Rolling upgrades defer this step
-- until after the public traffic switch (operations/2.21.0-unified.md).
DELETE FROM scheduled_task_history WHERE task_id = 'objects-gc';
DELETE FROM scheduled_task WHERE id = 'objects-gc';

SET LOCAL rules.deletion_protection TO off;

WITH deleted AS (
  DELETE FROM job
   WHERE delivery_mode IS DISTINCT FROM 'postgres'
   RETURNING resource_id
)
UPDATE storage_object
   SET touched_at = now()
 WHERE id IN (SELECT resource_id FROM deleted WHERE resource_id IS NOT NULL);

SET LOCAL rules.deletion_protection TO DEFAULT;
