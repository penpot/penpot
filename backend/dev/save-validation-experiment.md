# Measuring `update-file-v2` validation

This development-only experiment compares the original validators against a calibration control (`aa`), propagated component heads (`b`) or selective leaf validation (`d`, with and without B). In A/A both arms run the original validators. `aa` adds a forwarding function around `validate-file-affected`. The paired difference estimates the noise floor, including the cost of redirecting that call. The experiment does not use the overlap, sparse validation, child-index or component membership prototypes.

## Run

Use a quiet machine. Build the Java classes with `clojure -T:build compile` from `common/`. Run the following commands from the repository root. The tests need no private file. The benchmark requires the **local** export `bigfile.penpot` (SHA-256 `492a1a847cad85ab068c73a1d81c456625c24d227aa6a2811db9656c73f41927`). Do not publish the export, raw import logs or private object identifiers.

```sh
set -eu
candidate=d
previous=b # use original with candidate=b or candidate=aa
out="$(mktemp -d "/tmp/opencode/p7-validation-$candidate-XXXXXX")"
echo "$out"
isolated() {
  ./scripts/run-isolated run --version 18 -- \
    env PENPOT_FLAGS="${PENPOT_FLAGS:+$PENPOT_FLAGS }enable-backend-asserts" \
    clojure -M:dev -m "$@"
}
isolated save-validation-experiment-test
run_case() {
  isolated save-validation-experiment "$HOME/workdir/penpot/bigfile.penpot" \
    "$candidate" "$previous" "$1" "$2" "$out/$1-$2" > "$out/$1-$2.log" 2>&1
}
run_case verify 1201
run_case diagnose 1201
for seed in 1201 1202 1203; do
  run_case measure "$seed"
done
(cd backend && clojure -M:dev -m save-validation-report "$out")
```

Each invocation gets its own PostgreSQL and Valkey instances. Never run the probes in an application JVM: they temporarily rebind global Vars. Do not run another benchmark or test suite during measurement. A failed invocation invalidates the series. Preserve its directory for diagnosis and start a new series. The last command can be run separately to regenerate the report from the EDN files without importing the export or issuing RPCs.

## Scope

`verify` checks small independent fixtures and reads back the edited targets in the export. `diagnose` counts Transit decodes returning shapes, parent walks, recursive child visits, sets, and fragment loads keyed by owner and fragment. It reports the edited fragment's byte length, not the size of every row in the transaction. `measure` disables these high-frequency probes. All modes use strict referential and schema validation, no soft checks, no automatic snapshots, no catch-up and no Redis cache invalidation.

| Case | Page | Change |
| --- | --- | --- |
| `s1` | 22,879 shapes | Rename an ordinary leaf rectangle |
| `s2` | 15,955 shapes | Rename an ordinary leaf rectangle |
| `s3` | 22,879 shapes | Rename all 636 rectangles in one commit |
| `s4-one` | 22,879 shapes | Rename four ordinary leaves in one commit |
| `s4-four` | 22,879 shapes | Same four changes in four commits in a single request |
| `s5` | 22,879 shapes | Rename a leaf rectangle in a component copy |

Select targets by structural traversal, not generated IDs. Two initial saves set the baseline names, including the copy overrides. After each timed edit, an untimed ordinary save restores the baseline name. Fresh file reads check the saved revision, expected names, map types and a fingerprint of the other target attributes. Do not retain decoded shapes between saves. Each measuring JVM runs three warm-up rounds followed by twelve measured rounds. Rotate scenario and arm order. Exclude initial saves, setup, warm-ups, resets, diagnostics and verification from latency statistics.

Measure the wrapped RPC, not HTTP transport. Record stage timings inside the RPC; do not add stage medians. Thread CPU and allocation counters describe the calling thread only. GC counters cover the process. Heap readings sample the endpoints, not the true peak or retained memory. The disposable database does not use durable writes. These results do not predict production latency or throughput.

## Equivalence and interpretation

The small fixtures check the ordered errors and repair arguments, accepted prefix, rejection details, infrastructure failures, replayed data, media, fragment and revision rows. One baseline detail matters: the fixture combining preexisting frame damage and an image from another file writes two fresh page fragments but only one revision. The extra fragment contains the repaired page before the edit. The test checks it against the repair redo, separately from the live page. A rejected suffix must not leave extra fragments or copied images. This experiment does not change persistence.

Pair samples by process, scenario and round. Compute the median of `reference − candidate` in ms and the median of `100 × (reference − candidate) / reference` in percent. Do not subtract the arm medians to obtain the paired estimate. Resample processes and then complete pairs within each process 10,000 times with seed 1201. The 95% interval describes variation under these conditions; three processes provide little information on between-JVM variation.

For each case, `:epsilon` is the larger of 1% and the absolute endpoints of the A/A interval. Investigate a calibration margin above 3% in `s1` or `s2` before interpreting small differences. Subsequent comparisons use the frozen margins in the manifests. Inspect the per-process signs, p95 and resource flags separately. Do not make timing assertions in CI. No A/A difference counts as an optimization.

If noise affects the decision, run one repeat with the same verification, diagnosis and output parent. Preserve `report.edn`. The combined report resamples the six processes and their pairs, not the two summary estimates.

```sh
for seed in 1204 1205 1206; do
  run_case measure "$seed"
done
(cd backend && clojure -M:dev -m save-validation-report "$out" repeat)
(cd backend && clojure -M:dev -m save-validation-report "$out" combined)
```

## Initial A/A result (2026-12-12)

AMD Ryzen 7 8845HS, 16 logical processors, JDK 27.0.1.1, default heap limit 16,282,288,128 bytes, PostgreSQL 18.7, Valkey 8.1.1, blob v4. Each row has 36 pairs, 12 per JVM (seeds 1201–1203). Time pairs below are original / forwarding control, in ms. The paired median and its interval use the individual pairs, not the ratio of the two p50 values.

| Case | RPC p50 | RPC p95 | Median saving | Paired % [95% interval] | Margin |
| --- | ---: | ---: | ---: | ---: | ---: |
| S1 | 1258 / 1252 | 1411 / 1490 | +1.4 | +0.11 [−1.50, +0.65] | 1.50% |
| S2 | 601 / 597 | 655 / 694 | +3.0 | +0.46 [−2.06, +1.61] | 2.06% |
| S3 | 1259 / 1255 | 1400 / 1445 | −14.9 | −1.13 [−2.28, +0.48] | 2.28% |
| S4 one | 1259 / 1256 | 1362 / 1341 | −5.8 | −0.47 [−1.28, +1.35] | 1.35% |
| S4 four | 1276 / 1269 | 1359 / 1439 | −3.9 | −0.32 [−1.34, +0.68] | 1.34% |
| S5 | 1263 / 1224 | 1532 / 1402 | +14.0 | +1.12 [−1.24, +2.81] | 2.81% |

| Case | Referential p50 | Schema p50 | Persist p50 | Thread CPU p50 | Allocated MB p50 | GC ms total | Shape decodes | Fragment loads |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| S1 | 801 / 792 | 189 / 189 | 182 / 182 | 1214 / 1214 | 2819 / 2819 | 262 / 286 | 24,616 | 19 |
| S2 | 316 / 313 | 130 / 130 | 103 / 103 | 589 / 584 | 1329 / 1329 | 69 / 52 | 16,089 | 6 |
| S3 | 758 / 762 | 185 / 191 | 199 / 200 | 1208 / 1223 | 2875 / 2875 | 349 / 284 | 24,616 | 19 |
| S4 one | 797 / 802 | 190 / 192 | 185 / 183 | 1219 / 1221 | 2820 / 2820 | 273 / 285 | 24,616 | 19 |
| S4 four | 422 / 427 | 190 / 193 | 183 / 184 | 1232 / 1221 | 2823 / 2823 | 369 / 240 | 24,616 | 19 |
| S5 | 796 / 789 | 191 / 187 | 183 / 183 | 1231 / 1183 | 2819 / 2819 | 265 / 310 | 24,616 | 19 |

Both arms produced the same diagnostic counts. In S4 with four commits, `decode-objects` took 469 / 466 ms and decoded all 22,879 page shapes before validation; referential validation decoded 1,737 more. With one commit, applying the changes decoded 20 and referential validation decoded 24,596. Less time attributed to validation did not mean less work. The S1 control differs from earlier single-rename experiments in target selection, initial copy edits, resets and instrumentation. Use the contemporaneous control, not a historical timing.

All intervals include zero. Neither primary margin exceeded 3%. The process-level GC count in S1 and GC time in S4 one crossed the investigation threshold in two processes, but not in the third. Neither allocation nor p95 showed a repeated regression. Track GC separately in later experiments. The reference remains the original implementation.

## B: propagate component heads during validation

`save-validation-b` starts at a valid page root and carries an immutable vector of instance heads from outermost to innermost, including the current head. Each descent checks the object key and declared parent. An inconsistent link disables propagation below it. Returning from the child restores the parent's frame, including on exceptions. A separate shape check, orphan walk or lookup for another shape uses `get-parent-heads`. In particular, `swapped-subhead?` can ask for the parent rather than the current shape.

Only the validator's `find-ref-shape*` scope can use the vector. The original per-page cache still handles repeated lookups, including misses. `find-ref-shape` still selects the first match and handles libraries, deleted components and context metadata. No new cache spans shapes or saves. The measured cost includes the additional shape lookup, frame construction and function redirection in this JVM prototype.

Diagnosis compares each head sequence with a separate original walk, excluded from the work counters. It also checks an ordered digest of head IDs, library lookups, component attempts including misses and final targets across the two saves. Measurement does neither. The fixtures exercise two possible matches, a miss before success, absent references, detached libraries, swapped and reordered subheads, `:missing-slot` repair and inconsistent ancestry.

| Page | Parent walks, original / B | Nodes including self, original / B | Resolutions, both | Component attempts, both | `get-child` visits, both | Decodes, both | Fragment loads, both |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Dense (S1, S3, both S4, S5) | 21,557 / 0 | 225,533 / 0 | 21,557 | 21,032 | 612,617 | 24,616 | 19 |
| Sparse (S2) | 914 / 32 | 6,804 / 169 | 914 | 768 | 9,888 | 16,089 | 6 |

The traces matched. B used the propagated vector 21,557 times on the dense page and 882 times on the sparse page. All 32 remaining walks requested a different shape. The number of decodes in each stage stayed the same, including the 22,879 preloaded in S4 four. These counts describe the diagnostic saves, not a latency estimate.

### B RPC results (2026-12-12)

The reference was the original; the isolated, marginal and cumulative comparisons coincide. The first S1 interval included zero, so we repeated once. Each series has 36 pairs per case. The pooled estimate uses all 72 pairs. Positive savings mean faster saves.

| Case | Seeds 1201–1203, % [95% interval] | Seeds 1204–1206, % [95% interval] | Combined % [95% interval] | Saving ms | Wins / losses | Margin result |
| --- | ---: | ---: | ---: | ---: | ---: | --- |
| S1 | +1.94 [−1.33, +4.20] | +2.60 [+1.75, +6.26] | +2.44 [+1.58, +4.46] | 29.00 | 60 / 12 | Gain |
| S2 | −0.85 [−2.21, +0.87] | −0.36 [−1.78, +1.36] | −0.54 [−1.51, +0.73] | −3.41 | 31 / 41 | Inconclusive |
| S3 | +2.54 [−3.13, +7.41] | +1.81 [−1.68, +2.47] | +2.33 [−0.05, +3.88] | 29.20 | 48 / 24 | Inconclusive |
| S4 one | +1.88 [+0.57, +4.01] | +2.23 [+1.04, +5.77] | +2.18 [+1.38, +3.44] | 26.45 | 54 / 18 | Gain |
| S4 four | +1.57 [+0.21, +3.14] | +1.99 [−1.37, +3.19] | +1.70 [+0.64, +2.55] | 21.26 | 49 / 23 | Inconclusive |
| S5 | +2.50 [+1.72, +5.18] | +1.91 [+0.001, +2.40] | +2.18 [+1.00, +2.86] | 26.94 | 54 / 18 | Inconclusive |

Combined original / B in ms. Process medians follow seed order. The sign of the difference between arm medians can differ from the sign of the paired estimate, as in S2 and S4 four.

| Case | RPC p50 | RPC p95 | Referential p50 | Schema p50 | RPC p50 by JVM | Paired gain signs |
| --- | ---: | ---: | ---: | ---: | --- | --- |
| S1 | 1227 / 1215 | 1530 / 1519 | 789 / 762 | 188 / 187 | 1227/1225, 1200/1159, 1320/1264, 1434/1368, 1231/1222, 1201/1174 | ++++++ |
| S2 | 597 / 593 | 742 / 750 | 314 / 319 | 128 / 125 | 603/601, 569/577, 624/626, 665/670, 583/595, 580/581 | −−++−+ |
| S3 | 1263 / 1232 | 1741 / 1794 | 756 / 731 | 187 / 187 | 1263/1303, 1228/1200, 1348/1288, 1438/1419, 1239/1218, 1237/1214 | +++−++ |
| S4 one | 1237 / 1215 | 1645 / 1653 | 790 / 772 | 189 / 188 | 1320/1332, 1202/1173, 1272/1261, 1402/1327, 1210/1198, 1206/1186 | ++++++ |
| S4 four | 1248 / 1250 | 1603 / 1586 | 416 / 391 | 189 / 192 | 1271/1298, 1203/1190, 1340/1312, 1412/1411, 1274/1252, 1216/1191 | +++−++ |
| S5 | 1236 / 1231 | 1694 / 1554 | 792 / 770 | 192 / 189 | 1308/1302, 1197/1166, 1283/1268, 1399/1427, 1228/1229, 1207/1179 | ++++++ |

| Case | Thread CPU p50 ms | Allocated MB p50 | GC ms total | Preload p50 ms | Persist p50 ms |
| --- | ---: | ---: | ---: | ---: | ---: |
| S1 | 1181 / 1167 | 2819.1 / 2787.6 | 1020 / 877 | — | 181 / 182 |
| S2 | 581 / 575 | 1328.7 / 1331.2 | 324 / 338 | — | 103 / 103 |
| S3 | 1223 / 1185 | 2874.4 / 2843.0 | 1031 / 1233 | — | 198 / 199 |
| S4 one | 1197 / 1171 | 2819.9 / 2788.5 | 955 / 1112 | — | 183 / 185 |
| S4 four | 1204 / 1198 | 2822.7 / 2791.3 | 917 / 812 | 468 / 469 | 188 / 184 |
| S5 | 1193 / 1173 | 2819.4 / 2787.9 | 878 / 997 | — | 182 / 184 |

The lower bounds narrowly exceeded the margins in S1 (1.58% vs 1.50%) and S4 one (1.38% vs 1.35%). All six JVMs showed positive paired gains in both cases. No case showed a confirmed loss. On the sparse page B allocated 2.5 MB more per call instead of saving about 31.4 MB as on the dense page. It pays for descent even when few shapes need reference lookups.

The per-process p95 rose by more than 5% for S3 in seeds 1201 and 1202 and S4 one in 1203 and 1204. With twelve rounds that percentile is the maximum. In S3 round zero of seed 1202, B took 2961 ms vs 1355 ms, including 61 vs 24 ms of GC. Apply, validation, schema and persistence all took longer. GC time rose by more than 5% in at least two processes in every case, even where the pooled total fell. These signals warrant caution; the measurements do not isolate a cause.

Keep B as a candidate for comparison rather than a production change. The small dense-page gain does not reduce fragment loads or decoding, and the sparse case shows no clear benefit. A separate comparison with the original can isolate the effect of changing component membership lookup.

## D: dependencies of one ordinary leaf rename

`backend/dev/save_validation_d.clj` substitutes save functions only inside the isolated experiment. A hit requires one v2 commit, one page `:mod-obj`, one string `:set :name` accepted by `get-expected-rename`, and an ordinary leaf rectangle without images. The path to the root must have consistent IDs, reciprocal links and no component or variant context. The prototype keeps `process-changes`, including its backend shape checks. It does not replace `validate-file-affected` with a call to full-file validation: the latter also checks `:tokens-status`.

### Dependency boundaries

These exclusions follow `process-changes`, `process-operations`, `process-touched-change`, `set-shape-attr`, `check-shape`, `check-component` and `validate-file-schema-affected!`. An edit can affect more than its input keys. The schema includes the affected pages **and all non-page data**.

| Family | Reads and possible writes beyond the requested value | Decision |
| --- | --- | --- |
| Ordinary leaf name | Read the shape and ascend to the page root. Expect only `:name` to change. Check media collection, token and touched effects and top-level removal of nil values. | Only candidate. Guarded mode compares the actual post-edit document with the expected rename. |
| Opacity and style | `set-shape-attr` may change override groups and `:remote-synced`; operations can invalidate token values. | No proof of those effects. |
| Geometry | Shape-specific comparisons, bounds, transforms and derived data can interact with layout, parent registration and copy overrides. | No geometry equivalence rule. |
| Frame, parent, children or order | Read both endpoints, frame ancestry, sibling lists and descendants. Moves can update descendant frames and both parents. | Need reciprocal checks, duplicate and orphan detection and copy constraints. |
| `:shape-ref`, component or `:touched` | Resolve ancestor heads, main instances, deleted components, slots and library files. Processing touched changes can mark a component modified. | Dependencies span pages, records and files. Reject linked libraries even when unchanged. |
| Variants | Container and master names, paths, parent links, variant properties and component records interact. | Even a name can affect integrity. Exclude the entire ancestry. |
| Media | The processor collects references; relinking can copy media and add redo after validation. | No images, collected references or evidence after relinking. |
| Unknown operations, multiple edits or commits | The affected set can expand to the whole schema. A later commit can fix an earlier one, and retries can accept only a prefix. | Use ordinary validation, including `decode-objects` when applicable. |

### Evidence and failure behavior

`guarded` compares the server's pre-edit file, not the request cursor, with a compact record from the previous committed strict save. The record contains file ID, revision, restore epoch, file version, effective features, experiment rule version, page and fragment IDs, a SHA-256 digest of the main DB payload and all top-level and page pointer IDs with row versions. Require local ownership, live DB-backed rows with data, `components/v2`, a page pointer, an `ObjectsMap` and no linked library rows. This covers inline data, the pointer layout, local component dependencies and the absence of external libraries. It relies on immutable fragments in this isolated cluster. PostgreSQL `xmin` adds a short-term check, not a persistent content identity or a guarantee against storage failures.

`prove` checks the actual resulting shape. On a matching guarded base it also calls `same-data?`, which skips identical entries but compares the two edited page values. `guarded-ref` then runs normal schema validation. `guarded-both` runs `cts/check-shape` on the resulting leaf instead. Neither needs to visit component heads on a hit. B therefore only matters on the ordinary route. `:proof` includes the first evidence read. `:evidence` includes that read **and** the post-persistence read; the two times overlap. The RPC also includes registration and publication via `db/after-commit`.

Missing or stale evidence requires both validators and can establish fresh evidence. An unsupported or unproven effect, migration, bypass, repair, rejected suffix, retry or rollback must not carry a proof forward. The first batch consumes the opportunity before validation. `repair-or-reject` also clears it if application fails before validation. `preexisting-damage?`, `repair-before-edit` and `apply-prefix` retain the original checks. SQL and read failures propagate. Tests cover an interposed committed edit with a stale client cursor, same-revision replacement with unrelated damage, malformed page schema, changed proof fields, library links and edits, extra writes, rollback, retry and the stored redo and data on hits.

`assumed` keeps only the file and page identity fields and trusts the isolated writer, absence of external changes and absence of processor writes outside the leaf. It skips the storage queries and whole-document comparison. `verify` additionally compares the expected document and runs the normal validators on hits, including assumed ones. Neither `diagnose` nor `measure` includes those extra verification checks. Assumed results measure conditional potential, not an acceptance rule. An assumed record cannot authorize a guarded hit.

### D series (2026-12-13)

Same machine and service versions as A/A, no cgroup CPU or memory cap. Each round included O (original), B and all four D modes alone and with B. A ten-round rotation put each arm in each position once and immediately before each other arm once; the last two rounds repeated positions. S1 and S2 use current evidence. Their `-new` cases start without evidence, and `-stale` cases use an older record invalidated by a real save. Two strict setup saves seed each current or stale group. Each reset in those groups supplies a fresh independent base. Timed saves include checking and renewing their own evidence. No measured arm supplies another arm's proof.

The first series did not resolve the marginal S1 gain for `guarded-both`, so we ran one repeat. Each series has 36 pairs per case, 72 combined. All 7,200 measured RPCs succeeded: 1,440 controls, 576 `:ref` and 576 `:both` hits, 1,152 `:new`, 1,152 `:stale`, 1,728 `:batch` and 576 `:ineligible` fallbacks. Those counts reflect the schedule, not a traffic mix. `report.edn`, `report-repeat.edn` and `report-combined.edn` contain all 13 comparisons across ten cases under `:comparisons [reference candidate]`, including per-JVM signs, stage and resource summaries, and diagnostic work. All three regenerated byte for byte.

| Case | D mode | O → D % | O → B+D % | B → B+D % first / repeat | B → B+D combined % [95% interval] | Paired ms | Wins |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| S1 | guarded-ref | −10.84 | −11.39 | −13.49 / −13.08 | −13.41 [−14.26, −12.69] | −158.40 | 2 |
| S1 | guarded-both | +4.83 | +4.97 | +2.35 / +3.21 | +2.97 [+1.95, +3.56] | +35.10 | 62 |
| S1 | assumed-ref | +36.92 | +37.23 | +35.32 / +36.23 | +35.68 [+35.09, +36.48] | +427.79 | 72 |
| S1 | assumed-both | +78.21 | +78.02 | +77.64 / +77.68 | +77.66 [+77.27, +77.91] | +927.23 | 72 |
| S2 | guarded-ref | −44.07 | −44.38 | −43.68 / −43.38 | −43.38 [−44.28, −42.37] | −252.78 | 0 |
| S2 | guarded-both | −21.47 | −21.15 | −20.66 / −20.42 | −20.55 [−21.52, −19.55] | −119.00 | 0 |
| S2 | assumed-ref | +18.69 | +18.65 | +18.79 / +19.12 | +19.02 [+18.51, +19.44] | +111.00 | 72 |
| S2 | assumed-both | +74.17 | +73.99 | +74.04 / +73.99 | +74.01 [+73.76, +74.34] | +430.74 | 72 |

Each marginal hit comparison had the same sign in all six JVMs. The contemporary O → B gains were +1.92% [+1.13, +2.61] in S1 and −0.60% [−1.51, −0.03] in S2. Neither cleared its margin. The small differences between D alone and B+D on hits do not establish an interaction: both skip B's traversal.

Times in ms, rounded to whole units. `<1` includes the local shape check, not a disabled schema check. Allocations are decimal MB per call. GC is total ms over measured calls. Fragment counts are `load-pointer` calls, not the SQL metadata queries.

| Case | Arm | RPC p50 / p95 | Referential | Proof | Schema | Persist | CPU | MB | GC | Decodes | Loads |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| S1 | O | 1210 / 1309 | 761 | — | 188 | 178 | 1169 | 2819.0 | 694 | 24616 | 19 |
| S1 | B | 1189 / 1250 | 741 | — | 187 | 178 | 1153 | 2787.5 | 720 | 24616 | 19 |
| S1 | B+guarded-ref | 1342 / 1428 | — | 887 | 195 | 176 | 1316 | 3341.7 | 597 | 45757 | 2 |
| S1 | B+guarded-both | 1150 / 1237 | — | 886 | <1 | 178 | 1122 | 3294.7 | 890 | 45757 | 1 |
| S1 | B+assumed-ref | 764 / 820 | — | <1 | 498 | 178 | 735 | 1941.2 | 405 | 22882 | 2 |
| S1 | B+assumed-both | 266 / 286 | — | <1 | <1 | 181 | 241 | 558.6 | 101 | 7 | 1 |
| S2 | O | 578 / 611 | 302 | — | 126 | 98 | 564 | 1328.6 | 165 | 16089 | 6 |
| S2 | B | 580 / 631 | 307 | — | 126 | 98 | 567 | 1331.1 | 140 | 16089 | 6 |
| S2 | B+guarded-ref | 832 / 884 | — | 551 | 132 | 98 | 818 | 2136.0 | 293 | 31909 | 2 |
| S2 | B+guarded-both | 699 / 748 | — | 551 | <1 | 97 | 686 | 2095.1 | 303 | 31909 | 1 |
| S2 | B+assumed-ref | 475 / 506 | — | <1 | 325 | 98 | 459 | 1251.2 | 151 | 15961 | 2 |
| S2 | B+assumed-both | 152 / 167 | — | <1 | <1 | 99 | 139 | 366.0 | 58 | 13 | 1 |

The two `ObjectsMap` values in `same-data?` inherit a small cache but decode cold entries separately. The proof alone decoded 45,753 shapes in S1 and 31,902 in S2. Checking and renewing metadata took about 1.8 ms combined. With `assumed-ref`, schema instead decoded 22,875 and 15,948 shapes. Only `assumed-both` avoided both scans. The separate earlier sparse experiment used a different target and excluded the whole-result comparison from timing.

Compared with B, `guarded-both` increased allocations by 507.2 MB in S1 and 764.0 MB in S2. Allocations rose more than 5% in all six JVMs and GC time in five in each case. S2 p95 and CPU rose more than 5% in all six. S1 p95 did not cross this threshold on hits, but did in two JVMs on acquisition. GC totals alone do not establish the cause of individual pauses.

### Falling back and recovering the cost

| Case | B → B+guarded-both RPC p50 | p95 | Paired ms | Paired % [95% interval] | Reason |
| --- | ---: | ---: | ---: | ---: | --- |
| S1 new | 1185 → 1193 | 1254 → 1278 | −7.65 | −0.64 [−1.40, −0.06] | Acquire |
| S1 stale | 1189 → 1184 | 1254 → 1258 | −1.73 | −0.14 [−0.51, +0.29] | Refresh |
| S2 new | 585 → 585 | 626 → 631 | −2.38 | −0.39 [−0.96, +0.21] | Acquire |
| S2 stale | 587 → 585 | 627 → 627 | −1.50 | −0.25 [−0.99, +0.47] | Refresh |
| S3 | 1208 → 1214 | 1289 → 1288 | −5.70 | −0.47 [−1.50, −0.05] | 636 edits |
| S4 one | 1183 → 1185 | 1268 → 1253 | −0.24 | −0.02 [−0.53, +0.82] | Four edits |
| S4 four | 1198 → 1204 | 1282 → 1288 | −3.37 | −0.28 [−0.82, +0.31] | Four commits |
| S5 | 1188 → 1186 | 1266 → 1265 | +0.12 | +0.01 [−0.75, +0.45] | Component copy |

No marginal fallback result cleared its margin. S4 four spent 450 / 454 ms preloading all 22,879 shapes and still decoded 1,737 during referential validation. Extending D to that case would require proving all edits and each attempted prefix, not just removing preload.

`:break-even` uses mean paired RPC savings, not medians. In S1, B+guarded-both saved 39.64 ms per hit versus B, cost 10.81 ms to acquire and 7.72 ms to refresh. One hit covered acquisition. For a mixture of hits and stale records the estimated threshold was `7.72 / (39.64 + 7.72) ≈ 16.3%` hits. The stale interval includes zero, so the threshold is uncertain. S2 lost 118.45 ms per hit; acquisition cost 0.22 ms and stale saves averaged a 9.69 ms saving despite a negative paired median. There is no positive hit saving to amortize acquisition there, or for guarded-ref on either page. No production hit rate follows from this schedule.

## Across experiments

Paired RPC gains in percent. A3 and B used O as their reference. C and D used B, with O in the same rounds. Each column uses its own contemporary control, not historical medians. D below means guarded-both; S3–S5 always fell back. The reverted A and C implementations are not in the runner.

| Case | O → A3 | O → B (B series) | O → C | B → B+C | O → B+C | O → B (D series) | O → D | B → B+D | O → B+D |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| S1 | +1.69 | +2.44 | −1.02 | −0.90 | +1.25 | +1.92 | +4.83 | +2.97 | +4.97 |
| S2 | +2.39 | −0.54 | −0.18 | +0.65 | −0.93 | −0.60 | −21.47 | −20.55 | −21.15 |
| S3 | +2.12 | +2.33 | −1.30 | −0.84 | +1.03 | +2.14 | −0.13 | −0.47 | +1.64 |
| S4 one | +1.91 | +2.18 | −1.33 | −0.63 | +0.85 | +1.73 | −0.50 | −0.02 | +2.15 |
| S4 four | +2.04 | +1.70 | +0.14 | −0.40 | +1.68 | +2.00 | −0.19 | −0.28 | +1.81 |
| S5 | +2.21 | +2.18 | −0.86 | −1.76 | +1.38 | +2.09 | +0.02 | +0.01 | +1.87 |

Do not add D to the general reference. S1 showed a real local gain from restricting both checks, at a high allocation cost. S2 favors the original over guarded D. For S3, S4 and S5 there is no demonstrated incremental benefit over B. B remains an experimental comparison, not a product recommendation. Neither A3 nor C justified its extra paths.

The next question is whether the processor can prove a complete write set without materializing two pages. A separate design would also have to establish durable evidence across all writers, library changes and absences, migrations, restores, retries, storage failures and concurrent transactions, then measure eligibility on real traffic. This experiment supplies none of those production guarantees.
