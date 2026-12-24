CREATE TABLE file_change_cutover (
  file_id uuid NOT NULL REFERENCES file (id) ON DELETE CASCADE DEFERRABLE,
  revn bigint NOT NULL,
  id uuid NOT NULL,
  session_id uuid NOT NULL,
  changes bytea NOT NULL,
  PRIMARY KEY (file_id, revn)
);
