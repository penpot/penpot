CREATE TABLE note (
  profile_id uuid NOT NULL REFERENCES profile(id),
  body text NOT NULL
);
