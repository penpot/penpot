-- Discovery rotates files checked in an earlier tick behind unseen ones.
ALTER TABLE object_deletion_order ADD COLUMN IF NOT EXISTS purge_checked_at timestamptz;
