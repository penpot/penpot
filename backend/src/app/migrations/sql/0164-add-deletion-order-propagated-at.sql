-- The soft cascade and its completion marker commit together. A retry of a
-- successfully applied generation must not apply the cascade or audit again.
ALTER TABLE object_deletion_order ADD COLUMN propagated_at timestamptz;

-- The follow-up job streams only pending file orders of its restore.
CREATE INDEX object_deletion_order__pending__idx
    ON object_deletion_order (generation) WHERE propagated_at IS NULL;
