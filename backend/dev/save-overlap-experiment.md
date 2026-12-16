# `update-file-v2` overlap experiment

Exploratory evidence for P7/T12 ([#13735](https://github.com/penpot/penpot/issues/13735)), not an implementation. Base: `6f1b2aa2f7fb721b5338532cc2ad7666c7a81337`.

## Run

From the repository root, with the common Java classes built (`clojure -T:build compile` from `common/`):

```sh
./scripts/run-isolated run --version 18 -- \
  env PENPOT_FLAGS="${PENPOT_FLAGS:+$PENPOT_FLAGS }enable-backend-asserts" \
  clojure -M:dev -m save-overlap-experiment "$HOME/workdir/penpot/bigfile.penpot" 24 all
```

The harness imports one file into disposable PostgreSQL, selects its largest page, and alternates between renaming one rectangle and renaming 636 rectangles. It enables `file-validation` and `file-schema-validation`, disables both soft checks, and excludes automatic snapshots, Redis cache invalidation, and catch-up. It measures the wrapped RPC, not HTTP transport. Discard the first two serial saves; the remaining 72 saves interleave the modes, with 12 samples per combination. Each save uses the previous saved revision.

- `serial`: unchanged save path.
- `overlap-encode`: detach the touched page and components from lazy maps and run the schema check on one worker; buffer the save's writes until it passes.
- `overlap-write`: run the same isolated schema check while the original thread encodes and writes to PostgreSQL behind a `SAVEPOINT`. Wait for the check before the response and commit. The failure probe injects a schema failure, sees the uncommitted revision and its payload, and verifies that the file revision and both rows roll back.

## Observations

The fixture contains 69 pages. The target page has 22,879 shapes. Import took about 45 s and is not included. Median RPC times:

| Edits | Serial | Overlap schema and encoding | Overlap schema, encoding and writes |
| ---: | ---: | ---: | ---: |
| 1 | 1,265 ms | 1,146 ms (−9.4%) | 1,120 ms (−11.4%) |
| 636 | 1,279 ms | 1,178 ms (−7.9%) | 1,180 ms (−7.7%) |

In serial mode, median referential validation was 825 ms and 772 ms, respectively. Median schema validation was 188 ms and 173 ms. Detaching the schema input took about 6–7 ms. Within interleaved rounds, encoding overlap beat serial in 11 of 12 one-edit rounds and all 12 bulk rounds. Speculative writes beat encoding overlap in only 7 and 8 rounds, respectively, with median paired gains below 8 ms. The first save after import took 10.5 s in the serial warm-up; we did not compare the three modes on that first save.

In this run, overlapping schema and encoding captured most of the gain. Do not infer throughput or production latency from it: saves ran one at a time, PostgreSQL did not flush durable writes, and the harness did not exercise object storage, real HTTP, or a multi-client lock queue. It models the ordinary accepted-save path; the probe rolls back an injected failure but does not implement prefix recovery or repair after a speculative write. Raw logs for this session: `/tmp/opencode/p7-save-overlap-all.log` and `/tmp/opencode/p7-save-overlap-rollback.log`.
