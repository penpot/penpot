-- Large installations can prepare both index operations before deployment:
-- see operations/2.20.1-comment-thread-created-at-index.md.
CREATE INDEX IF NOT EXISTS comment__thread_id__created_at__idx
    ON comment (thread_id, created_at);

DROP INDEX IF EXISTS comment__thread_id__idx;
