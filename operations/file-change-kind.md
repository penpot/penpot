# Check file history and replace the snapshot quota index

Migration [`0160-ensure-file-change-kind-and-revision-uniqueness`](../backend/src/app/migrations/sql/0160-ensure-file-change-kind-and-revision-uniqueness.sql) checks and fills missing kinds using the old label rule, enforces `NOT NULL`, and makes `(file_id, kind, revn)` unique. A snapshot has `kind = 1`; a revision has `kind = 2`. After the upgrade, `label` names a row but does not classify it. Migration [`0163-require-file-change-kind`](../backend/src/app/migrations/sql/0163-require-file-change-kind.sql) keeps its registered name, updates the column comment and replaces the quota index. It does not backfill or change history deadlines, payloads, or fragment references.

For a small installation, rehearse a stop-start upgrade with representative data. The migration runner holds locks from all pending steps until commit. Drain incompatible processes and check the actual database timeouts; do not register any marker by hand. For a large installation, follow the [unified 2.21.0 runbook](2.21.0-unified.md) for the backfill, uniqueness, inherited trash dates and release order. Build and switch the quota index as described below. Register `0163-require-file-change-kind` in the same transaction as the swap.

## Check history before either route

On the writable primary, check the database, role, schema and PostgreSQL version in each session. The examples use unqualified names and assume the owner has set `search_path` to the Penpot schema. Verify your backup and rehearse in an isolated database. Do not run this procedure against a replica.

```sql
SELECT current_database(), current_schema(), current_user,
       current_setting('server_version'), pg_is_in_recovery();

SELECT to_regclass('migrations') AS migrations_table,
       to_regclass('file_change') AS history_table,
       pg_get_partkeydef(to_regclass('file_change')) AS partition_key,
       to_regclass('file_change_new') AS unfinished_copy,
       to_regclass('file_change_legacy') AS legacy_copy;
```

If the registry exists, check the full names of recent steps:

```sql
SELECT step FROM migrations
 WHERE module = 'main' AND step >= '0157' AND step < '0164'
 ORDER BY step;
```

- **Fresh schema:** Use the automatic route. There is no history to check.
- **Unpartitioned history and `0158-partition-file-change` pending:** If no copy is underway and all pending work fits the maintenance window, use the automatic route. `0158-partition-file-change` classifies rows before the uniqueness step. Otherwise first finish the partitioning in the [2.20.0 runbook](2.20.0-unified.md).
- **Partitioned history:** Verify the actual cutover. The `0158-partition-file-change` marker is not proof that it finished. Stop if `file_change_new` remains, any writer can still modify the old table, or a delta copy is active. Expect `HASH (file_id)`, a primary key on `(file_id, id)`, and 16 direct leaves with modulus 16 and remainders 0 through 15. Check the final delta and cutover record if partitioning was manual.

```sql
SELECT t.relid, t.parentrelid, t.isleaf,
       pg_get_expr(c.relpartbound, c.oid) AS partition_bound,
       CASE WHEN t.isleaf THEN pg_size_pretty(pg_total_relation_size(c.oid)) END AS total_size
  FROM pg_partition_tree('file_change'::regclass) AS t
  JOIN pg_class AS c ON c.oid = t.relid
 ORDER BY t.level, t.relid::text;

SELECT pg_get_constraintdef(oid)
  FROM pg_constraint WHERE conrelid = 'file_change'::regclass AND contype = 'p';
```

Before the uniqueness step, inventory all leaves, including marked history and files in trash. Replace `file_change_00` with each leaf name. Missing kinds are expected before backfill; an assigned kind that differs from the old label rule requires investigation. Stop on unexplained disagreement. Repeat the inventory after draining any writer that could invalidate it. If the uniqueness step and quota switch are already complete, verify the catalog instead: kind and label can legitimately diverge after the switch.

```sql
SELECT count(*) FILTER (WHERE kind IS NULL) AS missing_kind,
       count(*) FILTER (WHERE kind IS NOT NULL
                          AND kind <> CASE WHEN label IS NOT NULL THEN 1 ELSE 2 END)
         AS disagrees_with_label
  FROM ONLY file_change_00;
```

Budget disk space for both quota indexes, build scratch space and retained WAL. Monitor disk and replica lag during preparation, and stop between batches if the measured budget is exceeded. `pg_stat_replication` and `pg_replication_slots` can help identify lag and retained WAL but do not report free disk space.

## Build the replacement quota index

Verify that `0160-ensure-file-change-kind-and-revision-uniqueness` completed by checking the column and the unique index, not just its marker. The existing quota index must be valid on the parent and all 16 leaves, with `label IS NOT NULL AND created_by = 'user' AND deleted_at IS NULL`. If `0163-require-file-change-kind` is already recorded, verify the final index instead of rebuilding it. Investigate any unexplained marker or incomplete catalog state before proceeding.

Generate the build and attach statements below. Run each `build` statement on its own in autocommit as the table owner. Size the statement timeout for a concurrent leaf build; budget waits on old snapshots as well as scans. These are example timeouts:

```sql
SET lock_timeout = '3s';
SET statement_timeout = '30min';

SELECT format(
         $ddl$CREATE INDEX CONCURRENTLY %I ON %I.%I (file_id) WHERE kind = 1 AND created_by = 'user' AND deleted_at IS NULL;$ddl$,
         c.relname || '__user_snapshots_kind__idx', n.nspname, c.relname
       ) AS build,
       format(
         'ALTER INDEX file_change__user_snapshots_kind__idx ATTACH PARTITION %I.%I;',
         n.nspname, c.relname || '__user_snapshots_kind__idx'
       ) AS attach
  FROM pg_partition_tree('file_change'::regclass) AS t
  JOIN pg_class AS c ON c.oid = t.relid
  JOIN pg_namespace AS n ON n.oid = c.relnamespace
 WHERE t.isleaf
 ORDER BY c.relname;
```

For a retry, match the leaf table and intended index name in the catalog and check the definition, `indisvalid`, `indisready`, and any `pg_inherits` parent. A failed concurrent build can leave an invalid index. After confirming the build has stopped, drop only the verified **unattached temporary** index with a stand-alone `DROP INDEX CONCURRENTLY`, then rebuild it. Skip a leaf only if its definition matches and it is valid and ready.

Create the temporary parent only once. If it exists, check its definition; an incomplete set of attachments leaves it invalid. In separate short transactions, run the generated `attach` statements for missing leaves. When all 16 are attached, the temporary parent becomes valid. Keep the old quota index while its readers are active.

```sql
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
CREATE INDEX file_change__user_snapshots_kind__idx ON ONLY file_change (file_id)
 WHERE kind = 1 AND created_by = 'user' AND deleted_at IS NULL;
COMMIT;
```

## Switch and verify the quota index

Drain incompatible readers and writers, including workers, cron and manual jobs. Removing an instance from `/readyz` does not stop workers or in-flight work. Keep all target starts blocked. Before the swap, run the catalog queries below. Verify `smallint NOT NULL` with no default and the validated `file_change_kind_check` on all tables. Expect 17 rows per index tree, with an index on only `(file_id)` for each table and `indisvalid`, `indisready` and `indislive` all true. The temporary tree must use the `kind` predicate and the canonical tree the `label` predicate.

```sql
-- runbook: column-state
SELECT t.relid, format_type(a.atttypid, a.atttypmod) AS type,
       a.attnotnull, a.atthasdef, col_description(a.attrelid, a.attnum) AS comment,
       pg_get_constraintdef(allowed.oid) AS allowed_kinds, allowed.convalidated
  FROM pg_partition_tree('file_change'::regclass) AS t
  JOIN pg_attribute AS a ON a.attrelid = t.relid AND a.attname = 'kind' AND NOT a.attisdropped
  LEFT JOIN pg_constraint AS allowed
    ON allowed.conrelid = t.relid AND allowed.conname = 'file_change_kind_check'
 ORDER BY t.level, t.relid::text;

-- runbook: index-tree
WITH parents AS (
  SELECT to_regclass(name) AS index_id
    FROM (VALUES ('file_change__user_snapshots__idx'),
                 ('file_change__user_snapshots_kind__idx')) AS candidate(name)
)
SELECT p.index_id AS parent_index, t.relid AS table_name, i.indexrelid::regclass AS index_name,
       i.indisvalid, i.indisready, i.indislive,
       pg_get_indexdef(i.indexrelid) AS definition,
       pg_get_expr(i.indpred, i.indrelid) AS predicate
  FROM parents AS p
 CROSS JOIN pg_partition_tree('file_change'::regclass) AS t
  LEFT JOIN pg_index AS i ON i.indrelid = t.relid AND (
    (t.level = 0 AND i.indexrelid = p.index_id) OR
    (t.isleaf AND EXISTS (
      SELECT 1 FROM pg_inherits AS attached
       WHERE attached.inhparent = p.index_id AND attached.inhrelid = i.indexrelid
    ))
  )
 WHERE p.index_id IS NOT NULL
 ORDER BY p.index_id::text, t.level, t.relid::text;
```

Swap the indexes and record the migration on the same connection in one transaction. Before `COMMIT`, rerun `column-state` and `index-tree` on that connection. Expect the comment on the parent, only the canonical index tree, and the new `kind` predicate on all 17 indexes. Do not investigate unexpected output while holding the locks: `ROLLBACK` and diagnose first.

```sql
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
SET LOCAL idle_in_transaction_session_timeout = '30s';
LOCK TABLE file_change IN ACCESS EXCLUSIVE MODE;
COMMENT ON COLUMN file_change.kind IS
  'The kind of the row: 1 is a snapshot and 2 is a revision. The label is not used to distinguish them.';
DROP INDEX file_change__user_snapshots__idx;
ALTER INDEX file_change__user_snapshots_kind__idx RENAME TO file_change__user_snapshots__idx;
INSERT INTO migrations (module, step) VALUES ('main', '0163-require-file-change-kind');
-- After catalog verification:
COMMIT;
```

If the cutover rolls back, the old and prepared trees remain and the marker is absent. After an uncertain commit or reconnect, check both the marker and the catalog. Verify the catalog again after commit and wait for replicas to replay the cutover before routing target traffic to them. Keep the target build blocked until all release requirements pass.

## Compatibility and rollback

There is no direct rollback to a build that omits `kind`: writes fail once the check or `NOT NULL` is in place. Retiring pointer maps does not undo the schema change. A reader that still classifies snapshots by label requires verified equivalence across all history it reads, including marked rows and history in trash, and a valid quota index for its old predicate. Build that index with a separate name and the same concurrent leaf preparation if needed. This does not replace the other release rollback checks.
