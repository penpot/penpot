-- Kitchen: the experiments a file requires, with their variants, and
-- the experiments it excludes. Snapshots keep the value they were
-- taken with, so restoring a version restores its requirements.
ALTER TABLE file
  ADD COLUMN kitchen jsonb NULL;

ALTER TABLE file_change
  ADD COLUMN kitchen jsonb NULL;
