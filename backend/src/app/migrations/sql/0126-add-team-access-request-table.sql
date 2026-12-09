CREATE TABLE team_access_request (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  team_id uuid NOT NULL REFERENCES team(id) ON DELETE CASCADE DEFERRABLE,
  requester_id uuid NULL REFERENCES profile(id) ON DELETE CASCADE DEFERRABLE,
  valid_until timestamptz NOT NULL,
  auto_join_until timestamptz NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (team_id, requester_id)
);
