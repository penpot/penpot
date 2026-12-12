# Measuring `update-file-v2` validation

This development-only experiment compares the original validators against a calibration control (`aa`), propagated component heads (`b`) or guarded component membership (`c`, with and without `b`). In A/A both arms run the original validators. `aa` adds a forwarding function around `validate-file-affected`. The paired difference estimates the noise floor, including the cost of redirecting that call. The experiment does not use the overlap, sparse validation or child-index prototypes.

## Run

Use a quiet machine. Build the Java classes with `clojure -T:build compile` from `common/`. Run the following commands from the repository root. The tests need no private file. The benchmark requires the **local** export `bigfile.penpot` (SHA-256 `492a1a847cad85ab068c73a1d81c456625c24d227aa6a2811db9656c73f41927`). Do not publish the export, raw import logs or private object identifiers.

```sh
set -eu
candidate=c
previous=b # use original for candidate=b or candidate=aa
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

Select targets by structural traversal, not generated IDs. Two initial saves set the baseline names, including the copy overrides. After each timed edit, an untimed ordinary save restores the baseline name. Fresh file reads check the saved revision, expected names, map types and a fingerprint of the other target attributes. Do not retain decoded shapes between saves. Each measuring JVM runs three warm-up rounds followed by twelve measured rounds. Rotate scenario order and alternate which arm runs first. Exclude initial saves, warm-ups, resets, diagnostics and verification from latency statistics.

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

## C: guarded ascent to the component root

`save-validation-c` changes only live component lookups inside `find-ref-shape*`. It uses the same component page, checks the target's key and internal ID and walks up at most 128 links. Each parent must list the child. Only reaching the requested main instance proves membership. A cycle, missing object, inconsistent edge or depth limit delegates to `get-child`. The original lookup still handles deleted components. The fixtures compare context metadata and two libraries and check that a broken `:parent-id` does not hide a match reachable by descent. The cycle fixture puts a cycle outside the searched component. This does not fix or establish equivalence for cycles that already prevent the original descent from terminating.

An unguarded direct read can fail on an unrelated corrupt shape. Conversely, returning a reachable target can hide a decoding failure in an earlier sibling. The prototype inspects only the existing `ObjectsMap` cache via the JVM `Datafiable` implementation, without retaining it. It skips earlier siblings only when they are already materialized leaves. Otherwise the original descent performs the reads in its normal order. The corrupt Transit, malformed branch and missing fragment tests exercise these limits. No measurements below represent an unchecked direct lookup.

### Work and fragment reads

The four arms returned identical ordered resolution traces, including failed attempts. Counts below apply with and without B. Read counts include separate probes of parents and earlier siblings, not just successful ascents. The diagnostic trace no longer requires identical `get-child` visit counts because C changes that traversal.

| Page | Descending visits without / with C | Ascent reads | Parent links | Sibling comparisons | Proven | Unavailable | Unverified prefix | Decodes in `get-ref-shape` | Total decodes | Fragment loads |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Dense | 612,617 / 601,558 | 174,399 | 53,845 | 172,321 | 3,627 | 2,123 | 15,282 | 1,737 | 24,616 | 19 |
| Sparse | 9,888 / 9,011 | 2,270 | 1,077 | 2,248 | 359 | 155 | 222 | 134 | 16,089 | 6 |

On the dense page C avoided 11,059 descending visits but made 174,399 additional reads. It delegated 17,405 of 21,032 live lookups. Sparse had 736 live lookups out of 768 component attempts. Neither B nor C changed decode counts or fragment loads. S4 four still preloaded 22,879 shapes.

A separate synthetic probe used one JVM and a warm `ObjectsMap` with a root listing integer IDs 0–722. It alternated batches of 1,000 calls to `get-child` and `lookup-child` without counters, with six warm-up and twelve measured pairs. Median batch times in ms, original / C: first child 0.048 / 0.104, last child 19.78 / 17.93, absent ID 22.06 / 22.10. Giving the first child one descendant forced a fallback for the last target: 22.43 / 27.25 ms (−21.26% paired). These are traversal costs, not RPC estimates.

### C RPC results (2026-12-12)

B was the approved reference. Each round included O (original), B, C and BC (B+C). Over four rounds each arm occupied each position once and immediately preceded each other arm once. All comparisons use the same rounds, including O → B. The first series was inconclusive for the primary B → BC comparison, so we repeated once. Each series has 36 pairs per case. The table gives the paired percentages for each series, then the pooled estimate and interval for 72 pairs. Positive means faster. The last column gives the sign of the median paired gain in each JVM, seeds 1201–1206.

| Case | Pair | 1201–1203 % | 1204–1206 % | Saving ms | Combined % [95% interval] | Wins | Signs |
| --- | --- | ---: | ---: | ---: | ---: | ---: | --- |
| S1 | O → B | +1.85 | +2.01 | +22.97 | +1.93 [+1.18, +2.43] | 58 | −+++++ |
| S1 | O → C | −0.98 | −1.05 | −12.26 | −1.02 [−2.18, −0.66] | 22 | −−−−−− |
| S1 | B → BC | −0.20 | −1.24 | −10.54 | −0.90 [−1.83, +0.22] | 27 | +−−−−− |
| S1 | O → BC | +2.07 | +1.07 | +15.08 | +1.25 [+0.74, +2.18] | 51 | −+++++ |
| S2 | O → B | −2.00 | −1.06 | −7.55 | −1.33 [−2.51, −0.68] | 19 | −−−−−− |
| S2 | O → C | −0.89 | +0.06 | −1.01 | −0.18 [−1.04, +0.77] | 35 | −−−+−− |
| S2 | B → BC | −0.05 | +0.82 | +3.75 | +0.65 [−0.86, +1.28] | 40 | −−++++ |
| S2 | O → BC | −1.15 | −0.80 | −5.27 | −0.93 [−2.05, −0.10] | 23 | −−−−−− |
| S3 | O → B | +2.30 | +1.55 | +20.88 | +1.73 [+0.83, +2.74] | 55 | ++−+++ |
| S3 | O → C | −0.63 | −1.88 | −15.97 | −1.30 [−2.59, +0.16] | 27 | −++−−− |
| S3 | B → BC | −1.14 | −0.65 | −9.99 | −0.84 [−2.13, +0.22] | 28 | −−+−−− |
| S3 | O → BC | +0.71 | +1.28 | +12.91 | +1.03 [−0.95, +1.79] | 47 | −+−+++ |
| S4 one | O → B | −0.30 | +2.35 | +23.18 | +1.94 [−0.48, +3.01] | 46 | ++−+++ |
| S4 one | O → C | −1.85 | −1.31 | −16.02 | −1.33 [−2.59, −0.37] | 21 | −−−−−− |
| S4 one | B → BC | −0.76 | −0.33 | −7.59 | −0.63 [−1.64, +0.62] | 28 | −−−+−− |
| S4 one | O → BC | +0.25 | +1.21 | +10.07 | +0.85 [−0.64, +1.78] | 45 | ++−+++ |
| S4 four | O → B | +2.96 | +2.13 | +27.95 | +2.32 [+1.54, +3.26] | 55 | ++++++ |
| S4 four | O → C | +0.79 | −0.57 | +1.67 | +0.14 [−0.82, +1.04] | 37 | +++−+− |
| S4 four | B → BC | −0.40 | −0.43 | −4.67 | −0.40 [−1.16, +0.08] | 25 | +−+−−− |
| S4 four | O → BC | +2.46 | +1.44 | +20.23 | +1.68 [+1.11, +2.86] | 58 | ++++++ |
| S5 | O → B | +3.44 | +2.89 | +36.10 | +3.01 [+2.10, +4.46] | 60 | ++++++ |
| S5 | O → C | −1.35 | −0.76 | −10.40 | −0.86 [−1.41, −0.11] | 24 | −−−−−− |
| S5 | B → BC | −3.75 | −1.37 | −20.47 | −1.76 [−4.13, −1.09] | 11 | −−−−−− |
| S5 | O → BC | +1.37 | +1.48 | +18.52 | +1.38 [+0.50, +2.23] | 53 | ++++++ |

Combined times in ms. Stage, thread CPU and decimal MB allocated are medians. GC is total process time across measured calls. `load-pointer` is a single diagnostic save per arm, not a latency estimate. The reports include per-process medians under `:rpc-ms :by-seed`.

| Case | Arm | RPC p50 / p95 | Referential | Schema | Preload | Persist | CPU | MB | GC | `load-pointer` |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| S1 | O | 1196 / 1445 | 755 | 186 | — | 174 | 1161 | 2819.1 | 843 | 348 |
| S1 | B | 1167 / 1453 | 730 | 184 | — | 175 | 1134 | 2787.6 | 959 | 309 |
| S1 | C | 1208 / 1543 | 767 | 181 | — | 175 | 1170 | 2825.8 | 970 | 316 |
| S1 | BC | 1183 / 1382 | 740 | 184 | — | 175 | 1147 | 2794.4 | 957 | 402 |
| S2 | O | 573 / 685 | 299 | 124 | — | 98 | 557 | 1328.6 | 349 | 77 |
| S2 | B | 579 / 741 | 303 | 125 | — | 99 | 564 | 1331.1 | 221 | 100 |
| S2 | C | 572 / 715 | 298 | 125 | — | 99 | 558 | 1328.7 | 308 | 79 |
| S2 | BC | 576 / 726 | 303 | 124 | — | 99 | 562 | 1331.2 | 250 | 133 |
| S3 | O | 1223 / 1539 | 721 | 185 | — | 190 | 1186 | 2874.5 | 982 | 468 |
| S3 | B | 1207 / 1512 | 700 | 186 | — | 193 | 1168 | 2843.0 | 966 | 379 |
| S3 | C | 1241 / 1651 | 735 | 187 | — | 190 | 1205 | 2881.3 | 890 | 471 |
| S3 | BC | 1216 / 1502 | 707 | 186 | — | 194 | 1178 | 2849.8 | 975 | 379 |
| S4 one | O | 1200 / 1485 | 753 | 186 | — | 176 | 1162 | 2819.9 | 974 | 364 |
| S4 one | B | 1173 / 1438 | 734 | 186 | — | 175 | 1141 | 2788.5 | 889 | 476 |
| S4 one | C | 1215 / 1446 | 767 | 185 | — | 177 | 1175 | 2826.7 | 823 | 385 |
| S4 one | BC | 1183 / 1449 | 740 | 186 | — | 175 | 1148 | 2795.3 | 1061 | 362 |
| S4 four | O | 1210 / 1606 | 401 | 186 | 447 | 175 | 1177 | 2822.7 | 932 | 378 |
| S4 four | B | 1185 / 1470 | 375 | 185 | 446 | 175 | 1149 | 2791.3 | 850 | 361 |
| S4 four | C | 1216 / 1465 | 410 | 180 | 449 | 174 | 1182 | 2829.5 | 991 | 339 |
| S4 four | BC | 1189 / 1440 | 382 | 182 | 447 | 175 | 1155 | 2798.1 | 955 | 383 |
| S5 | O | 1199 / 1460 | 755 | 184 | — | 175 | 1163 | 2819.3 | 868 | 316 |
| S5 | B | 1164 / 1375 | 733 | 180 | — | 175 | 1130 | 2787.9 | 1013 | 343 |
| S5 | C | 1207 / 1459 | 764 | 185 | — | 175 | 1172 | 2826.1 | 768 | 288 |
| S5 | BC | 1187 / 1471 | 743 | 185 | — | 176 | 1147 | 2794.7 | 877 | 312 |

Only O → B in S4 four cleared the calibrated gain margin in this series. The other comparisons were inconclusive against the margins. B's S1 interval no longer cleared 1.50%, even though its point estimate remained positive. On S2, C alone cost less relative to O than BC did; B alone also slowed S2. B still avoided 882 walks there with or without C, while C performed the same membership work with or without B. The results do not establish a benefit from combining them.

For B → BC, p95 rose by more than 5% in two processes in S4 four and S5. GC time crossed that threshold in at least two processes in each case. The pooled S5 interval excludes zero but not the negative margin of −2.81%. Do not add C to B: it added work and allocations without reducing decoding or fragment loads, and the paired estimate was negative in all five dense cases.
