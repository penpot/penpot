-- Preserve user-job retention after the owner profile is deleted. Old writers
-- omit is_user_job, so classify their inserts and any later owner assignment.
-- The ALTERs, backfill and index build take locks and require a measured
-- deployment gate. Stop old GC binaries before any profile detaches jobs:
-- they still classify retention by profile_id and can delete orphans early.
ALTER TABLE job ADD COLUMN is_user_job boolean NOT NULL DEFAULT false;

UPDATE job SET is_user_job = true WHERE profile_id IS NOT NULL;

CREATE FUNCTION job_classify_user_job() RETURNS trigger AS $$
BEGIN
  IF TG_OP = 'UPDATE' THEN
    NEW.is_user_job := NEW.is_user_job OR OLD.is_user_job;
  END IF;
  NEW.is_user_job := NEW.is_user_job OR NEW.profile_id IS NOT NULL;
  RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER job_classify_user_job__tgr
BEFORE INSERT OR UPDATE OF profile_id, is_user_job ON job
FOR EACH ROW EXECUTE FUNCTION job_classify_user_job();

ALTER TABLE job DROP CONSTRAINT job_profile_id_fkey;
ALTER TABLE job ADD CONSTRAINT job_profile_id_fkey
  FOREIGN KEY (profile_id) REFERENCES profile(id) ON DELETE SET NULL DEFERRABLE;

-- Keep job__retention__idx for old GC binaries during rollout.
CREATE INDEX job__internal_retention__idx ON job (modified_at)
  WHERE status IN ('completed', 'failed', 'cancelled', 'aborted')
    AND NOT is_user_job;
