-- Old producers must stop using the retired routes before this migration.
-- The lock keeps attempts and uniqueness keys stable during the move; it
-- does not prevent an old producer from inserting again after commit.
DO $$
DECLARE
    old_lock_timeout text := current_setting('lock_timeout');
    retired_queues constant text[] := ARRAY['postgres/purge', 'postgres/project-modified'];
    maintenance_names constant text[] := ARRAY['demo-purge', 'file-gc', 'offload-file-data'];
    unsettled_job record;
BEGIN
    PERFORM set_config('lock_timeout', '5s', true);
    LOCK TABLE job IN EXCLUSIVE MODE;

    SELECT id, queue INTO unsettled_job
      FROM job
     WHERE delivery_mode = 'postgres'
       AND (queue = ANY(retired_queues)
            OR (queue = 'postgres/default' AND name = ANY(maintenance_names)))
       AND status IN ('new', 'scheduled', 'running', 'retry')
       AND (status = 'running' OR attempt_token IS NOT NULL OR lease_until IS NOT NULL)
     LIMIT 1;

    IF FOUND THEN
        RAISE EXCEPTION 'unsettled maintenance job attempt: % on %', unsettled_job.id, unsettled_job.queue
            USING HINT = 'Let the worker or reconciler settle the attempt before moving its queue.';
    END IF;

    -- Let the existing unique indexes reject conflicting live jobs. Do not
    -- drop either job or rewrite its schedule, attempt, or event history.
    UPDATE job SET queue = 'postgres/cron'
     WHERE delivery_mode = 'postgres'
       AND (queue = ANY(retired_queues)
            OR (queue = 'postgres/default' AND name = ANY(maintenance_names)))
       AND status IN ('new', 'scheduled', 'retry');

    PERFORM set_config('lock_timeout', old_lock_timeout, true);
END;
$$;
