-- Membership and defaults disappear with the profile. Preserve the
-- verified handoff of each team to the account's purge order.
CREATE TABLE profile_purge_target (
  team_id uuid NOT NULL REFERENCES team(id) ON DELETE CASCADE,
  generation uuid NOT NULL,
  profile_id uuid NOT NULL,
  default_project_id uuid,
  PRIMARY KEY (team_id, generation)
);

CREATE INDEX profile_purge_target__profile__idx
    ON profile_purge_target (profile_id, generation);
