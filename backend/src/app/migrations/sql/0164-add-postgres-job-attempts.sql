-- Keep the default compatible with writers that omit delivery_mode.
ALTER TABLE job
    ADD COLUMN delivery_mode text,
    ADD COLUMN replay_safe boolean NOT NULL DEFAULT false,
    ADD COLUMN attempt_no bigint NOT NULL DEFAULT 0,
    ADD COLUMN attempt_token uuid,
    ADD COLUMN lease_until timestamptz;

-- The old unique indexes still arbitrate old ON CONFLICT statements.
-- PostgreSQL jobs use a separate physical queue namespace in those indexes.
CREATE INDEX job__postgres_claim__idx
    ON job (tenant, queue, priority DESC, scheduled_at, id)
    WHERE delivery_mode = 'postgres' AND status IN ('new', 'retry');

CREATE INDEX job__postgres_lease__idx
    ON job (tenant, lease_until, id)
    WHERE delivery_mode = 'postgres' AND status = 'running';

CREATE INDEX job__postgres_handoff__idx
    ON job (tenant, id)
    WHERE delivery_mode = 'postgres'
      AND (status = 'scheduled'
           OR (status IN ('completed', 'failed', 'cancelled', 'aborted')
               AND (lease_until IS NOT NULL OR attempt_token IS NOT NULL
                    OR (is_user_job AND expires_at IS NULL))));
