# Require `file_change.kind`

Migration [`0163-require-file-change-kind`](../backend/src/app/migrations/sql/0163-require-file-change-kind.sql) makes the history kind mandatory. A snapshot has `kind = 1`; a revision has `kind = 2`. `label` names a row but does not classify it. The migration fills only missing kinds using the old label rule, keeps the existing value check, adds `NOT NULL` without a default, updates the column comment, and replaces the quota index. It does not change history deadlines, payloads, or fragment references.

If you use the [unified 2.21.0 runbook for large instances](2.21.0-unified.md), follow its phase order and marker instructions. It uses the SQL here but pre-registers `0163` while blocking the new build from starting. On the standalone manual route, register `0163` only at the end, in the cutover transaction.

## Choose a route

Both routes must pass [the history check](#check-history-before-either-route) before running `0163` or starting the new backend.

- **Automatic:** Use a stop-start upgrade if a rehearsal with representative data shows that the backfill, `SET NOT NULL` scan, and non-concurrent index build fit the window. The migration runner executes all pending steps in one transaction and holds their locks until commit. The backend pool usually has a five-minute `statement_timeout`; check the actual setting and measure the work. Drain and stop old readers and writers, then complete the history check before starting the backend that runs `0163`. Do not add a marker by hand on this route.
- **Manual:** For larger tables, pass the history check, then follow sections 1–5 to backfill in batches and build the index on each partition before a scheduled cutover. It still needs a window: the final DDL takes `ACCESS EXCLUSIVE` locks, which also block readers. Do not start the new backend before the schema is ready.

The manual route assumes PostgreSQL 15 or later, an already partitioned canonical `file_change`, a verified backup and point-in-time recovery, and one operator coordinating all schema changes and backend starts. Rehearse in an isolated PostgreSQL 18 test schema first. Use PostgreSQL 15 too if an isolated test instance is available. Test timings on representative data separately; fixture timings do not size a maintenance window.

## Check history before either route

Use plain SQL on the writable primary. Check the database, server version, schema and role in each session. Set `search_path` to the Penpot schema so unqualified names resolve to the right tables. The examples assume schema `public` and role `penpot`; replace both where needed. The manual route needs the role that owns `file_change` and its partitions and can insert into `migrations`.

```sql
-- runbook: session
SET ROLE penpot;
SET search_path TO public;
SELECT current_database(), current_schema(), current_user,
       current_setting('server_version'), pg_is_in_recovery();
```

Check which tables exist before querying the migration history or partitions:

```sql
-- runbook: layout-state
SELECT to_regclass('migrations') AS migrations_table,
       to_regclass('file_change') AS history_table,
       pg_get_partkeydef(to_regclass('file_change')) AS partition_key,
       to_regclass('file_change_new') AS unfinished_copy,
       to_regclass('file_change_legacy') AS legacy_copy;
```

On an existing installation, check the target build's migration registry and query the recent markers. If `0163` is already recorded, verify the final state in section 5 instead of restarting the standalone procedure. When following the unified runbook, a known pre-registration is expected during preparation; use its resume instructions. Investigate any unexplained marker before proceeding.

```sql
-- runbook: markers
SELECT step
  FROM migrations
 WHERE module = 'main' AND step >= '0157' AND step < '0164'
 ORDER BY step;
```

Choose the check that matches the actual schema:

- **Fresh schema:** If this is a new installation with no existing history, use the automatic route. Skip the marker query and the history inventory.
- **`0158-partition-file-change` is still pending:** If the marker is absent, `file_change` is still unpartitioned, and no manual copy or cutover is in progress, there are no assigned kinds from `0158` to compare. Do not run `inventory` against that layout. If all pending work fits the window, use the automatic route with old readers and writers stopped: `0158` classifies the rows by the old rule before `0163` runs. Otherwise complete [the partitioning procedure](2.20.0-file-change-partition.md) first, then return here and check the partitioned history.
- **`0158-partition-file-change` has completed:** Verify the canonical layout below and run the inventory on **all 16 partitions** before either route can proceed. For a prior manual partitioning, confirm the final delta and cutover in the deployment record. Nothing may still read or write the old table, including through prepared statements; any remaining `file_change_legacy` copy must stay frozen.

The `0158-partition-file-change` marker alone is **not proof of cutover**: the manual procedure records it before copying. Stop if the marker is present but `file_change` is still unpartitioned, a shadow `file_change_new` remains, or the cutover is uncertain. Do not run the backfill while a `0158` delta copy still relies on `updated_at`.

```sql
-- runbook: layout
SELECT t.relid, t.parentrelid, t.isleaf, t.level,
       pg_get_userbyid(c.relowner) AS owner,
       pg_get_expr(c.relpartbound, c.oid) AS partition_bound,
       CASE WHEN t.isleaf THEN pg_size_pretty(pg_total_relation_size(c.oid)) END AS total_size
  FROM pg_partition_tree('file_change'::regclass) AS t
  JOIN pg_class AS c ON c.oid = t.relid
 ORDER BY t.level, t.relid::text;

SELECT pg_get_constraintdef(oid) AS primary_key
  FROM pg_constraint
 WHERE conrelid = 'file_change'::regclass AND contype = 'p';
```

Expect `HASH (file_id)`, a primary key of `(file_id, id)`, and 16 direct leaves at modulus 16, remainders 0 to 15.

Inventory nulls and disagreements before changing anything. Use one leaf at a time, replacing `file_change_00` with each leaf from `layout`. Count all physical history rows, including marked rows and rows for files in trash. A disagreement is a **non-null** `kind` that differs from the old label rule. **Stop either route if any disagreement is unexplained.** Investigate it without starting the new backend, manually recording `0163`, or rewriting the existing kind. A nonzero `missing_kind` count is not a disagreement: the automatic migration or the manual backfill fills those rows only. Neither the backfill nor the readers infer kinds from payloads, changes or dates.

```sql
-- runbook: inventory
SELECT count(*) FILTER (WHERE kind IS NULL) AS missing_kind,
       count(*) FILTER (WHERE kind IS NOT NULL
                          AND kind <> CASE WHEN label IS NOT NULL THEN 1 ELSE 2 END)
         AS disagrees_with_label
  FROM ONLY file_change_00;
```

On the manual route, you may run the inventory while the existing service is up only if the writers that remain active cannot add a disagreement. If a writer could have invalidated the inventory, stop it and repeat the inventory before the cutover, outside the exclusive lock. For both routes, drain the old readers and writers before switching criteria. Include web processes, readers using replicas, workers such as `file-gc` and `objects-gc`, snapshot deletion handlers, cron, scripts and SREPL. Removing a backend from `/readyz` drains ingress only; it does not stop workers or wait for requests and jobs to finish. Prevent automatic restarts and concurrent migration runners.

## 1. Verify the manual route prerequisites

All steps before `0163` must already be applied, including both `0158` and both `0159` steps. Before writing, run `column-state` and `index-tree` from section 5: expect nullable `smallint` with no default and the validated `file_change_kind_check` enforcing `kind IN (1, 2)` on the parent and leaves. The current `file_change__user_snapshots__idx` and its 16 attached indexes must be valid and use `(file_id) WHERE label IS NOT NULL AND created_by = 'user' AND deleted_at IS NULL`.

Before the backfill, stop or upgrade any writer that can omit `kind`. Any service still running during preparation must use a compatible build that precedes `0163`. Do not start the new build to do the preparation.

## 2. Backfill in batches

Run the following batch in its own transaction on each leaf. Start without a cursor predicate. After each **committed** batch, use its returned `(last_file_id, last_id)` as the strict lower bound of the next batch on that leaf. The cursor advances over all visited keys, even when none needed an update; stop only when `visited = 0`. On timeout, roll back and retry from the last committed cursor; if the commit outcome is unknown, repeating the batch from that cursor is safe. Do not use `SKIP LOCKED`: a skipped null could fall behind the cursor. The backfill writes only `kind`; it preserves `updated_at`.

```sql
-- runbook: backfill-batch
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
WITH batch AS MATERIALIZED (
  SELECT file_id, id
    FROM ONLY file_change_00
   -- WHERE (file_id, id) > ('<last_file_id>'::uuid, '<last_id>'::uuid)
   ORDER BY file_id, id
   LIMIT 5000
), updated AS (
  UPDATE ONLY file_change_00 AS fc
     SET kind = CASE WHEN fc.label IS NOT NULL THEN 1 ELSE 2 END
    FROM batch AS b
   WHERE fc.file_id = b.file_id
     AND fc.id = b.id
     AND fc.kind IS NULL
  RETURNING fc.id
)
SELECT (SELECT count(*) FROM batch) AS visited,
       (SELECT count(*) FROM updated) AS filled,
       last_row.file_id AS last_file_id, last_row.id AS last_id
  FROM (VALUES (1)) AS anchor(n)
  LEFT JOIN LATERAL (
    SELECT file_id, id FROM batch ORDER BY file_id DESC, id DESC LIMIT 1
  ) AS last_row ON true;
COMMIT;
```

Set the batch size, lock and statement limits, and pace from measurements. On representative data, check the batch with plain `EXPLAIN` (without `ANALYZE`): make sure the key range and update lookups do not turn each batch into a full leaf scan. Watch disk and `pg_wal` free space, replica lag, replication slots, and heap/index growth as updates leave old row versions behind. Keep room for both quota indexes, build scratch space and retained WAL. If you hit a budget, stop between batches and resume when the system has recovered. The queries below help track replication, but do not report free disk space.

```sql
-- runbook: replication
SELECT application_name, state, replay_lag,
       pg_size_pretty(pg_wal_lsn_diff(pg_current_wal_lsn(), replay_lsn)) AS replay_behind
  FROM pg_stat_replication;

SELECT slot_name, active,
       pg_size_pretty(pg_wal_lsn_diff(pg_current_wal_lsn(), restart_lsn)) AS retained_wal
  FROM pg_replication_slots;
```

Repeat `inventory` for **all 16 leaves** after the last batch. Each `missing_kind` count must be zero. If not, find the writer or missed range and repeat as needed; do not proceed on the assumption that validation will fix data. Do not repeat these heap scans under the cutover lock.

## 3. Build the replacement quota index

Keep the existing quota index while any query still uses its label predicate. Generate both sets of statements below. This query only prints SQL; run **each** `build` statement on its own in autocommit, never in a transaction block or a tool that wraps it in one. In the owner session, set timeouts before running the generated statements. The values below are examples; size the statement timeout to a measured concurrent build. Build one leaf at a time and budget for waits on old snapshots as well as the scans.

```sql
-- runbook: index-build-session
SET lock_timeout = '3s';
SET statement_timeout = '30min';
```

```sql
-- runbook: index-commands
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

Before a build or retry, look up the intended leaf index by table and name. Check the definition, validity, readiness, and attached parent using the catalog, not `IF NOT EXISTS`. A failed concurrent build can leave an invalid index. After checking that the build is no longer active, drop only the **unattached temporary** index with a stand-alone `DROP INDEX CONCURRENTLY`, then rebuild it. Use the same approach for a wrong definition on an unattached temporary index. Skip an existing index only if the definition matches and the index is valid and ready.

```sql
-- runbook: leaf-candidates
SELECT t.relid AS table_name, i.indexrelid::regclass AS index_name,
       i.indisvalid, i.indisready, inh.inhparent::regclass AS attached_to,
       pg_get_indexdef(i.indexrelid) AS definition
  FROM pg_partition_tree('file_change'::regclass) AS t
  JOIN pg_class AS leaf ON leaf.oid = t.relid
  JOIN pg_index AS i ON i.indrelid = leaf.oid
  JOIN pg_class AS idx ON idx.oid = i.indexrelid
  LEFT JOIN pg_inherits AS inh ON inh.inhrelid = i.indexrelid
 WHERE t.isleaf AND idx.relname = leaf.relname || '__user_snapshots_kind__idx'
 ORDER BY t.relid::text;

-- Example, only after verifying that this temporary index is unattached:
-- DROP INDEX CONCURRENTLY file_change_00__user_snapshots_kind__idx;
```

Once the leaves are ready, create the temporary parent index. On retry, an existing parent with an incomplete set of attachments is expected to be invalid; verify its definition and resume attaching only the missing leaves. After parent creation, run each generated `attach` in a separate short transaction with bounded lock and statement timeouts. When all leaves are attached, PostgreSQL marks the parent valid. Use `index-tree` from section 5 to check both index trees before proceeding.

```sql
-- runbook: index-parent
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
CREATE INDEX file_change__user_snapshots_kind__idx ON ONLY file_change (file_id)
 WHERE kind = 1 AND created_by = 'user' AND deleted_at IS NULL;
COMMIT;
```

If the temporary parent's definition is wrong or its attached indexes are damaged, stop and confirm the catalog state. To reset this preparation, drop **only** the verified temporary parent with a normal `DROP INDEX` in a bounded transaction, which also drops its attached indexes. A partitioned parent cannot be dropped concurrently. Inventory the remaining unattached temporary indexes, then build and attach as above. Do not drop the old canonical index during preparation.

## 4. Prove `NOT NULL` outside the cutover lock

Only add this check once every writer supplies `kind` and all leaves have been backfilled. `NOT VALID` skips the existing row scan but enforces the check on new inserts and updates immediately. The `ADD` takes `ACCESS EXCLUSIVE` on the parent and leaves, so commit it in a short transaction by itself. If retrying, use `column-state` to verify the same check already exists and resume from its recorded validation status.

```sql
-- runbook: check-add
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
ALTER TABLE file_change
  ADD CONSTRAINT file_change_kind_nn_check CHECK (kind IS NOT NULL) NOT VALID;
COMMIT;
```

Validate in a **separate transaction**. PostgreSQL scans the leaves under `SHARE UPDATE EXCLUSIVE` without retaining the `ADD` transaction's stronger lock. Set the statement timeout from measurements; the example is not a sizing recommendation. PostgreSQL 15 supports this partitioned `CHECK`; its restriction on `NOT VALID` for partitioned foreign keys does not apply.

```sql
-- runbook: check-validate
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30min';
ALTER TABLE file_change VALIDATE CONSTRAINT file_change_kind_nn_check;
COMMIT;
```

Use `column-state` to verify the exact check and `convalidated = true` on the parent and all 16 leaves. If validation fails, roll back that transaction, investigate, and re-run inventory outside the cutover. In rehearsal on PostgreSQL 15 or 18, use `SET LOCAL client_min_messages = 'debug1'` before `SET NOT NULL` and check for `existing constraints on column ... are sufficient to prove that it does not contain nulls` on the leaves, not `verifying table ...`. If the valid check cannot be confirmed to avoid the `SET NOT NULL` heap scan on the target PostgreSQL version and schema, do not assume a short cutover; require a window measured for that scan under `ACCESS EXCLUSIVE`.

## 5. Cut over and register the migration

Stop and drain all old readers and writers, including any workers in progress, and keep backend starts disabled until verification after commit. If serving through replicas, keep new traffic away from them until they have replayed the cutover. Before taking the cutover lock, verify the proof check, absence of pending nulls from sections 2 and 4, and both index trees. On the standalone route, run the next four SQL blocks **on the same connection in the same transaction**, in order. If you pre-registered `0163` for the unified upgrade, use the first three blocks and follow [its cutover instructions](2.21.0-unified.md#phase-3--complete-the-short-cutover). Do not leave the transaction open while investigating unexpected output. Prepare the commands and expectations ahead of time so the locks stay brief.

```sql
-- runbook: cutover-ddl
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
SET LOCAL idle_in_transaction_session_timeout = '30s';
LOCK TABLE file_change IN ACCESS EXCLUSIVE MODE;
ALTER TABLE file_change ALTER COLUMN kind SET NOT NULL;
-- PostgreSQL needs the validated check during SET NOT NULL, so drop it separately.
ALTER TABLE file_change DROP CONSTRAINT file_change_kind_nn_check;
COMMENT ON COLUMN file_change.kind IS
  'The kind of the row: 1 is a snapshot and 2 is a revision. The label is not used to distinguish them.';
DROP INDEX file_change__user_snapshots__idx;
ALTER INDEX file_change__user_snapshots_kind__idx RENAME TO file_change__user_snapshots__idx;
```

These catalog checks can also run before the cutover or on retry. Inside the cutover, `column-state` must report 17 rows with `smallint NOT NULL`, no default or generated value, and the validated range check still enforcing `kind IN (1, 2)` (PostgreSQL may print `= ANY (ARRAY[1, 2])`). The auxiliary proof check must be absent. Verify the exact comment above on the parent; the migration does not set a comment on each leaf. There is no need for another heap scan here: the validated proof established the absence of nulls and `NOT NULL` now enforces it.

```sql
-- runbook: column-state
SELECT t.relid, format_type(a.atttypid, a.atttypmod) AS type,
       a.attnotnull, a.atthasdef, a.attidentity, a.attgenerated,
       col_description(a.attrelid, a.attnum) AS comment,
       pg_get_constraintdef(allowed.oid) AS allowed_kinds,
       allowed.convalidated AS allowed_valid,
       pg_get_constraintdef(proof.oid) AS non_null_proof,
       proof.convalidated AS proof_valid
  FROM pg_partition_tree('file_change'::regclass) AS t
  JOIN pg_attribute AS a ON a.attrelid = t.relid AND a.attname = 'kind' AND NOT a.attisdropped
  LEFT JOIN pg_constraint AS allowed
    ON allowed.conrelid = t.relid AND allowed.conname = 'file_change_kind_check'
  LEFT JOIN pg_constraint AS proof
    ON proof.conrelid = t.relid AND proof.conname = 'file_change_kind_nn_check'
 ORDER BY t.level, t.relid::text;
```

`index-tree` checks each candidate parent and its attached indexes by catalog relationship and table OID. Expect one row for the parent and one for each of the 16 leaves per index tree. Each row must have an index, `indisvalid`, `indisready`, and `indislive` all true, a `btree` index on **only** `(file_id)`, no expression, and the expected partial predicate. Before cutover, the canonical name must have the old label predicate and the temporary name must have the new kind predicate. After the rename, there must be only the canonical tree with `kind = 1 AND created_by = 'user' AND deleted_at IS NULL`; in particular, the old label predicate must not appear. Leaf index names need not match the names from the automatic route.

```sql
-- runbook: index-tree
WITH parents AS (
  SELECT to_regclass(name) AS index_id
    FROM (VALUES ('file_change__user_snapshots__idx'),
                 ('file_change__user_snapshots_kind__idx')) AS candidate(name)
)
SELECT p.index_id AS parent_index, t.relid AS table_name, i.indexrelid::regclass AS index_name,
       i.indisvalid, i.indisready, i.indislive,
       i.indexprs IS NULL AS no_expression,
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

**Standalone route only:** Once all checks pass, record the exact registered step and commit. Do not use `ON CONFLICT` to silence an unexpected marker. Hand-marking skips the entire automatic migration, so on this route the marker belongs in the same transaction as the final DDL.

```sql
-- runbook: cutover-marker
INSERT INTO migrations (module, step) VALUES ('main', '0163-require-file-change-kind');
COMMIT;
```

If any lock cannot be acquired, a statement times out, or verification fails, `ROLLBACK`. `lock_timeout` limits each lock wait and `statement_timeout` limits each statement; neither bounds the whole window. Monitor elapsed time separately and cancel or roll back if the window is exceeded. From a second session, `pg_blocking_pids(<cutover_pid>)` and `pg_stat_activity` can identify a waiting session's blockers; investigate rather than terminating them by default. Do not start a backend against a partly prepared schema. For an uncertain commit outcome, reconnect and check both the marker and catalog. On ordinary rollback, the old index, temporary index and validated check are still present, `kind` is still nullable, and the marker is absent on the standalone route but remains if pre-registered. Retry the cutover after resolving the cause.

After commit, recheck `markers`, `column-state`, and `index-tree` before starting the new build. In a standalone rehearsal, force an error **after** the marker `INSERT` but before `COMMIT` and verify that neither the cutover nor the marker persisted. Then run a successful cutover and confirm the migration runner skips `0163` because of its marker and still applies any other pending steps normally. Compare the state with the automatic upgrade, including rejection of omitted/`NULL` kinds and values outside the check. Use isolated test data for those write checks.

## Compatibility and rollback

There is no direct rollback to a build that omits `kind`: writes fail as soon as the auxiliary check or `NOT NULL` applies. Do not remove either to make an older build start. `retire-pointer-maps` can materialize pointers but cannot undo this schema change.

For a build that writes `kind` but still reads `label`, inventory the history it would read and require `kind = 1` to agree with `label IS NOT NULL` there, including retained marked rows and history in trash as applicable. If they differ, do not let that build classify snapshots or run cleanup. Confirm quota performance before serving traffic: rebuild and verify a valid index tree for the old predicate if it is no longer available. You can use the same per-leaf concurrent-build and parent-attachment method with a dedicated index name and `label IS NOT NULL AND created_by = 'user' AND deleted_at IS NULL`, preserving the new index. Also check all other release rollback constraints; equivalence and an index alone do not make a downgrade safe.
