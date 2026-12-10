-- `0127` set 60 for HOT updates that cannot happen: a deduplicated upload
-- refreshes `touched_at` (`put-object!` phase 2a), and `touched_at` is
-- indexed by `storage_object__id_touched_at__idx`; the status and deletion
-- transitions also write columns that sit in partial index predicates. No
-- update of this table is HOT, so the reserve only adds pages. Back to the
-- default 100: the value applies to the next page placement, so new rows
-- reuse the 40% of every page the 60 kept closed. It does not rewrite the
-- table, so the space already allocated stays until a rewrite.
ALTER TABLE storage_object SET (fillfactor = 100);
