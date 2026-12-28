CREATE TABLE purge_scan_cursor (
  parent_type text NOT NULL,
  parent_id uuid NOT NULL,
  child_type text NOT NULL,
  generation uuid NOT NULL,
  after_id uuid NOT NULL,
  PRIMARY KEY (parent_type, parent_id, child_type)
);
