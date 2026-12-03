ALTER TABLE file ADD COLUMN deletion_state text;

ALTER TABLE file ADD CONSTRAINT file__deletion_state__check
  CHECK (deletion_state IS NULL OR
         (deleted_at IS NOT NULL AND deletion_state IN ('pending', 'trashed', 'purging')))
  NOT VALID;
