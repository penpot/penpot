-- On large installations, prebuild and verify these indexes concurrently
-- before deploying. This transactional migration otherwise blocks writes.
CREATE INDEX IF NOT EXISTS project_profile_rel__profile_id__idx
    ON project_profile_rel (profile_id);

CREATE INDEX IF NOT EXISTS team_profile_rel__profile_id__idx
    ON team_profile_rel (profile_id);

CREATE INDEX IF NOT EXISTS team_project_profile_rel__profile_id__idx
    ON team_project_profile_rel (profile_id);

CREATE INDEX IF NOT EXISTS comment_thread_status__profile_id__idx
    ON comment_thread_status (profile_id);

CREATE INDEX IF NOT EXISTS team_invitation__created_by__idx
    ON team_invitation (created_by) WHERE created_by IS NOT NULL;
