-- No foreign key: registering a save must not lock the project row.
CREATE TABLE project_modified_pending (
  project_id uuid PRIMARY KEY,
  modified_at timestamptz NOT NULL,
  token uuid NOT NULL
);

CREATE INDEX project_modified_pending__modified_at__idx
  ON project_modified_pending (modified_at, project_id);
