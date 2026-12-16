CREATE TABLE note (
  profile_id uuid NOT NULL REFERENCES profile(id) ON DELETE CASCADE,
  body text NOT NULL
);
