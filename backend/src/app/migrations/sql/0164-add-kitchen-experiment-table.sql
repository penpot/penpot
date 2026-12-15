-- Kitchen: every experiment this instance has run, compared at startup
-- with the build's registry. Removed experiments stay in the table for
-- good, so files that still hold their data can be cleaned up when
-- they are opened.
CREATE TABLE kitchen_experiment (
  id text PRIMARY KEY,
  state text NOT NULL CHECK (state IN ('installed', 'removed')),
  created_at timestamptz NOT NULL DEFAULT now(),
  modified_at timestamptz NOT NULL DEFAULT now(),
  removed_at timestamptz NULL
);
