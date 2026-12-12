# Calibrating `update-file-v2` validation measurements

This is a development-only A/A experiment: both arms run the original validators. `aa` adds a forwarding function around `validate-file-affected`. The paired difference estimates the noise floor, including the cost of redirecting that call. Neither arm implements a proposed optimization. The experiment does not use the overlap or sparse validation prototypes.

## Run

Use a quiet machine. Build the Java classes with `clojure -T:build compile` from `common/`. Run the following commands from the repository root. The tests need no private file. The benchmark requires the **local** export `bigfile.penpot` (SHA-256 `492a1a847cad85ab068c73a1d81c456625c24d227aa6a2811db9656c73f41927`). Do not publish the export, raw import logs or private object identifiers.

```sh
set -eu
out="$(mktemp -d /tmp/opencode/p7-validation-aa-XXXXXX)"
echo "$out"
isolated() {
  ./scripts/run-isolated run --version 18 -- \
    env PENPOT_FLAGS="${PENPOT_FLAGS:+$PENPOT_FLAGS }enable-backend-asserts" \
    clojure -M:dev -m "$@"
}
isolated save-validation-experiment-test
run_case() {
  isolated save-validation-experiment "$HOME/workdir/penpot/bigfile.penpot" \
    aa original "$1" "$2" "$out/$1-$2" > "$out/$1-$2.log" 2>&1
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
