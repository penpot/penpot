CREATE TABLE purge_discovery_cursor (
  object_type text PRIMARY KEY,
  after_at timestamptz,
  after_id uuid,
  waiting_at timestamptz,
  heartbeat_at timestamptz,
  CHECK ((after_at IS NULL) = (after_id IS NULL))
);

CREATE TABLE purge_file_discovery (
  file_id uuid PRIMARY KEY REFERENCES file(id) ON DELETE CASCADE,
  object_type text NOT NULL DEFAULT 'file' CHECK (object_type = 'file'),
  checked_at timestamptz NOT NULL,
  FOREIGN KEY (object_type, file_id)
    REFERENCES root_only_deletion_marker(object_type, object_id) ON DELETE CASCADE
);
