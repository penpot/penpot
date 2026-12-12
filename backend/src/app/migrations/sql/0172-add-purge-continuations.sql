-- Durable requests are hints, not authorization to delete.
CREATE TABLE purge_continuation (
  tenant text NOT NULL,
  object_type text NOT NULL CHECK (object_type IN ('project', 'team', 'profile')),
  object_id uuid NOT NULL,
  params jsonb NOT NULL,
  next_attempt_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant, object_type, object_id, params)
);

CREATE INDEX purge_continuation_due_idx
  ON purge_continuation (tenant, next_attempt_at, object_type, object_id);
