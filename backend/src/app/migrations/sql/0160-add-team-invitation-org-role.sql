-- The org role a person joins an organization with, chosen by the
-- organization owner on a pending team invitation of one of its teams.
-- NULL until chosen: the person then joins with the org role that the
-- team role implies. Organization invitations keep it in `role`.
ALTER TABLE team_invitation
  ADD COLUMN org_role text NULL;
