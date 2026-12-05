-- An apply closes the open review of its branch as `applied`, and keeps
-- on the review how many changes it left out
-- (`files_branch.clj::apply-file-branch`). A review closed by an earlier
-- apply stays `merged`: nothing tells it apart from the review of a
-- merge, and both accepted what entered main. The count is NULL on every
-- review no apply closed.

ALTER TABLE file_branch_review
  DROP CONSTRAINT file_branch_review_status_check;

ALTER TABLE file_branch_review
  ADD CONSTRAINT file_branch_review_status_check
      CHECK (status IN ('open', 'merged', 'closed', 'applied'));

ALTER TABLE file_branch_review
  ADD COLUMN left_out_count integer NULL;
