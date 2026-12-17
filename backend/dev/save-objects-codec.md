# Product ObjectsMap codec and buffer pool

`save-objects-codec` exercises `app.util.blob/encode` (including `{:version 4 :stream true}`) and `app.setup.buffer-pool` without a database in the timed path. It checks that the two disk tags decode to the same page fields and ordered Transit entries before measuring. It includes one v4 revision-like blob without an `ObjectsMap` as a control. It does not measure storage I/O, validation, transaction time or user-facing editor latency.

## Canonical writer spot check

With a 3 GiB heap and no pool, one run per format replayed 112 operations on the private page corpus. Fressian `penpot/objects-map/v2` and `penpot/objects-map/v3` allocated 4.65 and 2.80 GB on reads, and 5.17 and 3.26 GB on read–edit–write operations, respectively.

A separate spot check put the 55 page blobs into one file-shaped value without pointers. Both Fressian tags produced a 439.6 MB uncompressed v4 payload. The first write from legacy strings allocated 2.78 GB with `penpot/objects-map/v2` and 3.70 GB with `penpot/objects-map/v3`; reading the generated blob allocated 2.32 GB and 1.40 GB, respectively. Rewriting each decoded blob without a content change allocated 2.78 GB and 2.75 GB, respectively. These are per-operation allocations (not retained memory) from one JVM per format, not evidence of a production latency change.

## Run

### Ordinary vs. streamed v4 writes

`write-v4` holds the Fressian tag fixed at `penpot/objects-map/v3` and changes only `:stream`. It times encoding, not fixture decoding or fingerprinting. Each measured write rebuilds its input. The revision has no `ObjectsMap`; the small and large pages are the smallest and largest by uncompressed size; the file-shaped value keeps all pages without `PointerMap`. `full-from-strings` starts from the legacy page blobs, and `full-from-bytes` starts from a decoded canonical blob. The synthetic source creates equivalent legacy page blobs.

```sh
export DEV_BENCH_HEAP_LIMIT=3g
for arm in ordinary stream stream ordinary ordinary stream; do
  clojure -J-Xmx"$DEV_BENCH_HEAP_LIMIT" -M:dev -m save-objects-codec \
    write-v4 "$arm" corpus "$CORPUS"
done
```

Set `$CORPUS` as described below, or use `synthetic` in place of `corpus "$CORPUS"` for a smoke test. Run from `backend/`, put each run in a separate private log, and verify that `raw-bytes` and `fingerprint` match for each fixture across arms before comparing allocations, time, and compressed size. A fixture's fingerprint covers its full uncompressed Fressian payload; compressed bytes may differ.

#### Write comparison on the private corpus

Three runs per writer, in alternating pairs, used the same 55 page blobs, a 3 GiB JVM heap and no pool. All five uncompressed Fressian fingerprints matched across the six JVMs. The table uses the median of the three JVM medians, with the time range in brackets. Allocated MB measures allocation volume, not retained heap.

| Fixture | Ordinary time (ms) | Streamed time (ms) | Allocated MB, ordinary → streamed | Compressed bytes, change |
| --- | ---: | ---: | ---: | ---: |
| Small revision | 0.040 [0.028–0.054] | 0.067 [0.051–0.072] | 0.006 → 0.399 | +6.92% |
| Smallest page | 0.167 [0.143–0.254] | 0.201 [0.145–0.241] | 0.014 → 0.401 | +0.36% |
| Largest page (117.5 MB raw) | 688 [656–744] | 677 [642–801] | 986 → 311 | +0.59% |
| Full file from strings (439.6 MB raw) | 2,519 [2,264–2,696] | 2,752 [2,729–2,787] | 3,579 → 1,165 | +0.51% |
| Full file from bytes (439.6 MB raw) | 982 [879–1,070] | 963 [956–1,304] | 2,625 → 211 | +0.51% |

Keep the current selection. Streaming adds about 0.39 MB per tiny write in these fixtures, and the first write of the reconstructed file was slower despite allocating 67% less. Rewriting the decoded file allocated 92% less, with overlapping time ranges and a 0.51% increase in compressed size. Test large full-file writes separately in the real persistence path before widening the selection. These results do not establish a size cutoff, end-to-end latency, or a production default.

### Disk tags and decompression pool

From `backend/`, set `DEV_BENCH_HEAP_LIMIT` to a cap that leaves room for the rest of devenv. Use the same cap throughout a series. Do not run other CI jobs or JVM benchmarks concurrently.

```sh
: "${DEV_BENCH_HEAP_LIMIT:?Set a heap limit that fits devenv}"
clojure -J-Xmx"$DEV_BENCH_HEAP_LIMIT" -M:dev -m save-objects-codec \
  synthetic v2 fresh 32 4 read

clojure -J-Xmx"$DEV_BENCH_HEAP_LIMIT" -M:dev -m save-objects-codec \
  corpus "$CORPUS" v3 native 8 4 read
```

`$CORPUS` is a private directory containing numbered `N.v4` files with the Fressian `penpot/objects-map/v2` tag. Use the pages already captured for the linked fixture, or create equivalent inputs with the benchmark's private legacy handler outside the measured JVM interval. The product writer emits the Fressian `penpot/objects-map/v3` tag. The `v2` benchmark writer uses general Fressian serialization without the former page-local ASCII shortcut; earlier write results in this document are historical. Do not commit, print or share the blobs.

The parameters after the source are disk tag (`v2` or `v3`), scratch mode (`fresh`, `heap` or `native`), cycles per reader, number of readers, and phase. The `read` phase times decode; `edit` adds one name change and page encoding; `wire` adds Transit encoding. Do not report `edit` or `wire` as isolated encode timings. Each run warms up with one pass per reader and a GC outside the timed interval. Readers rotate the starting page. The two pools use exactly 96 MiB of output buffers: 4 × 1 MiB, 3 × 8 MiB, 3 × 16 MiB and 1 × 20 MiB. This is a comparison layout, not a product default.

Use the same corpus, cap, phase, cycles, and readers for compared arms. Run in separate JVMs and reverse the order for a repeat. Compare v2 and v3 without a pool before attributing any change to the disk tag. Compare each pool against `fresh` with the same tag before attributing any change to buffer reuse. Check worker allocation and throughput together: a reduction in allocated bytes is useful but does not establish a latency or RSS improvement. Interpret GC and sampled memory as observations from the run, not upper bounds. Evaluate preallocation at startup separately from timed reads.

## Results: linked fixture and synthetic controls

The product benchmark used the 55 pages from the private linked fixture plus one non-fragment control, with `DEV_BENCH_HEAP_LIMIT=3g`. The read series used four readers, eight measured passes per reader (1,792 reads per JVM) and two JVMs per arm. The ranges are the two observed values, not confidence intervals. Setup includes only constructing and reserving the pool before warm-up.

| Disk tag and scratch | Reads/s | Worker allocation | Pool hits / 1,792 | JVM GC time | Peak sampled RSS | Pool setup |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| v2 fresh | 191–227 | 74.33 GB | — | 392–534 ms | 3.19–3.66 GiB | — |
| v3 fresh | 359–369 | 44.82 GB | — | 387–390 ms | 3.64–3.66 GiB | — |
| v3 heap | 408–411 | 38.93–39.10 GB | 1,619–1,628 | 409–447 ms | 3.64–3.65 GiB | 8–13 ms |
| v3 native | 417–431 | 38.99–39.05 GB | 1,622–1,625 | 311–320 ms | 3.67–3.75 GiB | 13 ms |

The v3 tag reduced worker allocation by about 40% without a pool. Adding a 96 MiB pool cut a further 13% on this mix. The native pool recorded less GC time than heap in this series, but had no lower sampled RSS and did not reduce worker allocation further. In a single synthetic run per arm (640 reads, including the non-fragment control), v2 fresh, v3 fresh, v3 heap and v3 native allocated 20.32, 11.28, 7.94 and 7.94 GB, respectively. The two pools served all synthetic inputs and ran at 913 and 886 reads/s respectively. Neither corpus establishes a default allocator or budget.

A separate batch replayed the v2 blobs with the same heap cap, layout, readers and passes. The heap pool recorded 199–213 reads/s, allocated 68.39–68.48 GB and hit 1,626–1,631 times. Native recorded 242–255 reads/s, allocated 68.37–68.45 GB and hit 1,628–1,632 times. Both trimmed allocation by about 8% from the earlier v2 fresh runs. The throughput ranges are not a matched comparison with the previous batch.

The edit and wire arms ran without a pool, with one reader and two measured passes (112 operations per JVM). Read plus one edit and page encoding went from 29–33 to 44–48 operations/s and from 6.95–6.98 to 3.26 GB allocated. Read plus Transit encoding went from 29–30 to 36 operations/s and from 8.61 to 8.01 GB allocated; both formats returned the same total number of Transit bytes. These are combined codec steps, not RPC latency or standalone write measurements.

Keep both options off by default. The measurements support evaluating the disk tag and pool separately. Before selecting a deployment default, compare RSS, GC, and throughput under the instance's actual workload and memory limits.
