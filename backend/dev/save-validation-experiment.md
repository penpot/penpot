# Calibrating `update-file-v2` validation measurements

This development-only experiment compares the original validators to either a calibration control (`aa`) or a parent/child check prototype (`a`). `aa` adds a forwarding function around `validate-file-affected`. Its paired difference estimates the noise floor, including the cost of redirecting that call. The experiment does not use the overlap or sparse validation prototypes.

## Run

Use a quiet machine. Build the Java classes with `clojure -T:build compile` from `common/`. Run the following commands from the repository root. The tests need no private file. The benchmark requires the **local** export `bigfile.penpot` (SHA-256 `492a1a847cad85ab068c73a1d81c456625c24d227aa6a2811db9656c73f41927`). Do not publish the export, raw import logs or private object identifiers.

```sh
set -eu
candidate=aa # or a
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
    "$candidate" original "$1" "$2" "$out/$1-$2" > "$out/$1-$2.log" 2>&1
}
if [ "$candidate" = a ]; then run_case explore 1201; fi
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

Pair samples by process, scenario and round. Compute the median of `original − aa` in ms and the median of `100 × (original − aa) / original` in percent. Do not subtract the arm medians to obtain the paired estimate. Resample processes and then complete pairs within each process 10,000 times with seed 1201. The 95% interval describes variation under these conditions; three processes provide little information on between-JVM variation.

For each case, `:epsilon` is the larger of 1% and the absolute endpoints of that interval. Investigate a margin above 3% in `s1` or `s2` before interpreting small differences. Inspect the per-process signs, p95 and resource flags separately. Do not make timing assertions in CI. No A/A difference counts as an optimization.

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

## A: avoid repeated parent and child checks

`save-validation-a` uses the existing page-local binding for the child index. A1 builds it with a transient map, checks duplicate IDs by comparing child and set counts and verifies reciprocal edges. A2 keeps short vectors instead of building sets, with a bounded duplicate check. A3 uses A1's sets at all widths. It takes the parent's completed check of the outgoing edge as proof of membership when descending. It needs no extra parent index or set of visited shapes.

With consistent object keys, distinct siblings and a single reciprocal parent per child, no two visited parents can account for the same child. Only when the clean root walk accounts for every object can A3 omit the orphan scan. An inconsistent edge disables the shortcut for the rest of the page. A count mismatch keeps the original orphan scan, including its order. Key mismatches or unsupported child collections use the original index and error path. The original reporter handles malformed nodes. The fixtures include the original `:data-validation` failure when duplicate repair produces a sequence instead of the required vector.

`explore` runs the affected-file validator repeatedly **within one read**, after a first ordinary save, with six warm-up and twelve measured rounds per arm on each page. It rotates the arms and keeps decoded data for that read only. This isolates the cost of traversal; it does not estimate save latency. Results in ms and decimal MB allocated on the calling thread, medians:

| Arm | Dense ms | Dense MB | Sparse ms | Sparse MB |
| --- | ---: | ---: | ---: | ---: |
| Original | 175.58 | 130.21 | 62.27 | 18.62 |
| A1 | 177.20 | 123.93 | 65.06 | 14.17 |
| A2 ≤4 | 175.62 | 123.61 | 64.79 | 14.07 |
| A2 ≤8 | 177.13 | 124.15 | 62.69 | 14.57 |
| A2 ≤16 | 179.19 | 124.59 | 61.44 | 14.92 |
| A3 | 157.94 | 121.89 | 45.05 | 12.87 |

Only A3 reduced traversal time clearly on both pages. We selected `:a3` before the independent RPC runs and froze the six A/A margins at full precision. The formal comparison uses fresh reads and ordinary reset saves as in calibration. Its `:work` data counts child-index sets and entries, not the original temporary duplicate-detection sets. Membership probes count one hash lookup per set test or the number of vector entries examined. Inspect both `:fallbacks` and `:skipped-scans` in diagnostic mode; do not infer coverage from timing alone.

The first series did not resolve the effect in S1. Run only one repeat, using the same runner, output parent, verification and diagnosis. Keep all three reports. The combined report resamples six independent processes and twelve pairs per process, not two summary estimates.

```sh
for seed in 1204 1205 1206; do
  run_case measure "$seed"
done
(cd backend && clojure -M:dev -m save-validation-report "$out" repeat)
(cd backend && clojure -M:dev -m save-validation-report "$out" combined)
```

### A3 RPC results (2026-12-12)

The reference was still the original, so the isolated and cumulative comparisons coincide. Each series has 36 pairs per case. Positive values mean faster saves. All six cases remained inconclusive against the frozen margins in each series and in the combined report.

| Case | Seeds 1201–1203, % [95% interval] | Seeds 1204–1206, % [95% interval] | All 72 pairs, % [95% interval] | Paired saving ms |
| --- | ---: | ---: | ---: | ---: |
| S1 | −0.24 [−3.63, +4.75] | +2.17 [−1.01, +3.77] | +1.69 [−1.19, +3.57] | 21.22 |
| S2 | +2.68 [+1.19, +5.94] | +2.38 [+1.26, +3.98] | +2.39 [+1.63, +4.23] | 15.64 |
| S3 | +0.80 [−5.17, +6.47] | +2.52 [+1.98, +4.39] | +2.12 [+0.25, +3.92] | 28.79 |
| S4 one | +1.87 [−1.46, +5.88] | +1.91 [−1.24, +3.21] | +1.91 [−0.40, +4.20] | 23.62 |
| S4 four | +1.77 [−3.38, +8.46] | +3.12 [−2.33, +4.58] | +2.04 [−0.32, +4.40] | 26.82 |
| S5 | +4.53 [−1.15, +11.10] | +1.80 [+0.13, +2.59] | +2.21 [+0.13, +4.73] | 28.01 |

Combined original / A3 times in ms. The last column lists the RPC p50 per JVM in seed order. S3 illustrates why the paired saving need not have the same sign as the difference of aggregate medians.

| Case | RPC p50 | RPC p95 | Referential p50 | Schema p50 | RPC p50 by JVM |
| --- | ---: | ---: | ---: | ---: | --- |
| S1 | 1328 / 1303 | 1845 / 1951 | 845 / 835 | 200 / 201 | 1543/1475, 1490/1395, 1412/1440, 1292/1300, 1280/1262, 1237/1212 |
| S2 | 643 / 630 | 944 / 803 | 340 / 320 | 136 / 137 | 704/702, 693/675, 745/653, 636/608, 604/594, 597/581 |
| S3 | 1380 / 1391 | 1830 / 1899 | 819 / 805 | 202 / 206 | 1513/1561, 1491/1629, 1488/1460, 1377/1309, 1300/1273, 1284/1258 |
| S4 one | 1348 / 1323 | 1737 / 1779 | 850 / 836 | 201 / 200 | 1550/1511, 1538/1481, 1449/1365, 1325/1343, 1263/1249, 1254/1226 |
| S4 four | 1335 / 1311 | 1792 / 1855 | 449 / 432 | 198 / 189 | 1552/1547, 1642/1512, 1360/1372, 1341/1316, 1251/1224, 1266/1242 |
| S5 | 1340 / 1298 | 1901 / 1728 | 854 / 848 | 202 / 201 | 1569/1574, 1526/1478, 1376/1350, 1381/1305, 1257/1232, 1245/1221 |

| Case | Thread CPU p50 ms | Allocated MB p50 | GC ms total | Preload p50 ms | Persist p50 ms | Decodes, both | Fragment loads, both |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| S1 | 1276 / 1257 | 2818.8 / 2810.5 | 901 / 1196 | — | 195 / 198 | 24,616 | 19 |
| S2 | 624 / 612 | 1328.5 / 1322.8 | 313 / 240 | — | 111 / 109 | 16,089 | 6 |
| S3 | 1335 / 1337 | 2874.2 / 2865.8 | 916 / 859 | — | 219 / 212 | 24,616 | 19 |
| S4 one | 1311 / 1272 | 2819.6 / 2811.3 | 921 / 1088 | — | 195 / 199 | 24,616 | 19 |
| S4 four | 1291 / 1264 | 2822.4 / 2814.1 | 1138 / 1294 | 497 / 498 | 201 / 197 | 24,616 | 19 |
| S5 | 1292 / 1252 | 2819.1 / 2810.8 | 1042 / 1111 | — | 201 / 194 | 24,616 | 19 |

Verification passed. A3 avoided 45,756 membership tests on the dense page and 31,908 on the sparse page. It skipped one orphan scan per case with no fallback in diagnosis. Neither the number of decodes nor their distribution across stages changed. S4 four still paid for the full page preload.

The S1 control p50 fell from 1510 to 1275 ms between series. Keep both series; the cause of this variation is unknown. A3 increased p95 by more than 5% in two JVMs for S1 and both S4 cases and in three for S5. GC time crossed that threshold in five JVMs for S1, two for S2 and S4 one, four for S4 four and three for S5. These signals do not establish causation.

Recommendation: keep the original as the reference. S1 and both S4 intervals include zero. S2 showed the clearest gain, but its lower bound of 1.63% falls below the 2.06% margin. Neither S3 nor S5 cleared its margin. The allocation reduction alone does not justify the additional validation paths.
