-- When the author took a reviewer off a branch review. A reviewer who had
-- submitted a verdict or a comment keeps the row, marked removed, so what
-- they said stays on the review
-- (`files_branch_review.clj::update-branch-review-info`). A NULL value is
-- a current reviewer, which every row written before this column existed
-- is.

ALTER TABLE file_branch_reviewer
  ADD COLUMN removed_at timestamptz NULL;
