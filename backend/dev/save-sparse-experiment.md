# Sparse validation of a single leaf rename

Experimental evidence for P7/T12 ([#13735](https://github.com/penpot/penpot/issues/13735)). The experiment uses the real `update-file-v2` RPC and replaces validation only in its isolated JVM. It adds no cache and does not change the application path.

## Run

From the repository root, with the common Java classes built (`clojure -T:build compile` from `common/`):

```sh
./scripts/run-isolated run --version 18 -- \
  env PENPOT_FLAGS="${PENPOT_FLAGS:+$PENPOT_FLAGS }enable-backend-asserts" \
  clojure -M:dev -m save-sparse-experiment "$HOME/workdir/penpot/bigfile.penpot" 15
```

The harness imports one file with no linked libraries and selects an ordinary rectangle leaf without media references or component or variant ancestry on the largest page. The first two saves validate the touched page and its applicable context through the standard path. Later saves rename the same leaf, one at a time, with no other writer. The harness passes the exact last accepted file head into each attempt; this is an experimental precondition, not a proof that the production system can make today.

- `serial`: standard referential and schema validation.
- `leaf-referential`: skip the page's referential sweep, but run the standard schema check.
- `leaf-both`: skip the referential sweep and validate the resulting leaf against the shape schema instead of checking the page and non-page data again. The usual inline `process-changes` checks run in all modes.

The experiment counts Transit decodes that return a `Shape`, separated by stage; it does not count page decompression or a read served by the existing `ObjectsMap` cache. It also times the wrapped RPC, excluding HTTP transport, in the disposable PostgreSQL cluster without durable writes. There is no parallel work within or between requests. After measuring, a shadow save checks that the ordinary change processor yields exactly the expected name-only edit and that the production validators accept it. A save without that base evidence must use the standard path.

## Results

The target page contains 22,879 shapes. After two warm-up saves, the harness ran 15 interleaved samples per mode. All 45 saves accepted the rename. Median results:

| Mode | RPC | Shape decodes during application | During referential check | During schema check | Total |
| --- | ---: | ---: | ---: | ---: | ---: |
| `serial` | 1,184 ms | 14 | 24,602 | 0 | 24,616 |
| `leaf-referential` | 751 ms (−36.6%) | 14 | 0 | 22,865 | 22,879 |
| `leaf-both` | 253 ms (−78.7%) | 14 | 0 | 0 | 14 |

The standard schema check took 185 ms after referential validation had already decoded the page. With no referential sweep, it decoded the page itself and took 490 ms. The persistence stage stayed at 173 ms across modes. The application stage still had to load the page fragment and took about 70 ms. The shadow save passed the exact-data comparison and both full checks; the next save, without base evidence, used both standard validators again and decoded 24,616 shapes.

These measurements show the potential for this single safe-by-construction rename, not a production acceptance rule or an estimate for arbitrary edits. A production path would need to verify the exact change and know that the stored base passed the relevant checks with unchanged dependencies. It must fall back after unproven writes, migrations, restores or library changes. The experiment does not provide that proof or measure its cost. Raw log: `/tmp/opencode/p7-save-sparse.log`.
