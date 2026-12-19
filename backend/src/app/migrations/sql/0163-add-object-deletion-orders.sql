-- Keep the order separate from the entity payload and from deleted_at.
-- One generation can propagate from the same root to several objects.
-- Existing rows have no order. Do not infer one from deletion dates.
CREATE TABLE object_deletion_order (
  object_type text NOT NULL CHECK (object_type IN ('profile', 'team', 'project', 'file')),
  object_id uuid NOT NULL,
  generation uuid NOT NULL,
  root_type text NOT NULL CHECK (root_type IN ('profile', 'team', 'project', 'file')),
  root_id uuid NOT NULL,
  PRIMARY KEY (object_type, object_id)
);

CREATE INDEX object_deletion_order__root__idx
    ON object_deletion_order (root_type, root_id, generation);
