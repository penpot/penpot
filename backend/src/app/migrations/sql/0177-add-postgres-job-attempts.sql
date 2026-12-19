-- Keep the default compatible with writers that omit delivery_mode.
ALTER TABLE job
    ADD COLUMN delivery_mode text,
    ADD COLUMN start_before timestamptz,
    ADD COLUMN replay_safe boolean NOT NULL DEFAULT false,
    ADD COLUMN attempt_no bigint NOT NULL DEFAULT 0,
    ADD COLUMN attempt_token uuid,
    ADD COLUMN lease_until timestamptz,
    ADD COLUMN result_ttl_ms bigint;

-- The old unique indexes still arbitrate old ON CONFLICT statements.
-- PostgreSQL jobs use a separate physical queue namespace in those indexes.
CREATE INDEX job__postgres_claim__idx
    ON job (tenant, queue, priority DESC, scheduled_at, id)
    WHERE delivery_mode = 'postgres' AND status IN ('new', 'retry');

-- Gives the planner a due-first range when most pending jobs are future work.
CREATE INDEX job__postgres_ready__idx
    ON job (tenant, queue, scheduled_at)
    WHERE delivery_mode = 'postgres' AND status IN ('new', 'retry');

CREATE INDEX job__postgres_deadline__idx
    ON job (tenant, start_before, id)
    WHERE delivery_mode = 'postgres' AND status IN ('new', 'retry')
      AND start_before IS NOT NULL;

CREATE INDEX job__postgres_lease__idx
    ON job (tenant, lease_until, id)
    WHERE delivery_mode = 'postgres' AND status = 'running';

CREATE INDEX job__postgres_handoff__idx
    ON job (tenant, id)
    WHERE delivery_mode = 'postgres'
      AND (status = 'scheduled'
           OR (status = 'running' AND (lease_until IS NULL OR attempt_token IS NULL))
           OR (status = 'retry' AND (attempt_no = 0 OR lease_until IS NOT NULL))
           OR (status IN ('completed', 'failed', 'cancelled', 'aborted')
               AND (lease_until IS NOT NULL OR attempt_token IS NOT NULL
                    OR (expires_at IS NULL AND result_ttl_ms IS NOT NULL))));
