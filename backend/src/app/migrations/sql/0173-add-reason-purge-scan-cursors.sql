-- Discovery hints do not authorize a purge or prove that a parent is empty.
CREATE TABLE reason_purge_scan_cursor (
  parent_type text NOT NULL,
  parent_id uuid NOT NULL,
  child_type text NOT NULL,
  reason_version integer NOT NULL,
  root_type text NOT NULL,
  root_id uuid NOT NULL,
  after_id uuid NOT NULL,
  PRIMARY KEY (parent_type, parent_id, child_type, reason_version, root_type, root_id)
);
