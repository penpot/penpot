# Incremental validation of `update-file-v2`: control and dependency matrix

The validation experiments use the current strict save in `app.rpc.commands.files-update` as the control, **not** full-file validation. The question is which checks could change their answer after applying the whole batch to a previously checked server state. An unchanged result is not proof of a healthy base. The [integrated writer comparison](#integrated-writer-series-a) tests the product encoding flag without replacing either validator.

**[Initial short screen](#results-2026-12-14):** with current evidence, ordinary leaf edits on the two large imported pages saved 72–78% of the complete RPC. No fallback cleared 10%. The [mixed-page extension](#mixed-page-extension) tests more edits on the same two pages, not the frequency of those edits in production.

## What must stay equivalent

- Run the real `process-changes` once per attempt, including touched changes and media collection, then `d/without-nils`. Preserve the order of the submitted changes. A later commit can fix an earlier one. Neither request IDs nor a net difference replace the change history.
- On the first complete attempt, require evidence for the exact prior scope of **both** checks, including rules, features, dependencies and absences. A previous schema check alone cannot establish referential validity. Neither a client revision nor a pointer ID proves this. The [D evidence](save-validation-experiment.md#evidence-and-failure-behavior) is short-lived and specific to the isolated system. It is not a concurrency or storage guarantee.
- Require a complete account of the actual effects, including absent keys, other pages, page fields outside `:objects` and non-page data. A change to a target can invalidate readers that were not written. Check old and new dependencies. Unknown rules, representations, writers or effects require the ordinary path.
- Only a proven success may replace a check. On doubt or a local violation, use the ordinary validators on the same result, referential first. Do not combine speculative errors with ordinary ones. Preserve error order, repetitions, `:shape` and `:args` for repair; the rejection response exposes fewer fields. Propagate infrastructure failures.
- The control and v3 keep `decode-objects` for multiple commits under schema validation. Only the [mixed-page extension](#mixed-page-extension) defers this cache warmer on a proven base. Keep `preexisting-damage?`, `repair-before-edit`, `apply-prefix`, pointer tracking and media resets unchanged. After repairing the base, reapply the edit, check fixes plus edits and run the **full** schema check. Never reuse a first-attempt decision on a retry.

## Scope is part of the contract

In `common/src/app/common/files/validate.cljc`, `validate-file-affected!` raises `:referential-integrity` with all findings from `validate-file-affected`. Only files with `"components/v2"` enter that walk. `extract-affected-ids` selects existing pages first and then components, in their maps' traversal order. `validate-file-schema-affected!` separately uses `touched-page-ids` and `ctf/check-file-data`, regardless of `"components/v2"`. It checks all non-page data even when the page set is empty. On success it returns the file.

| Changes | Referential selection | Schema page selection | Witness |
| --- | --- | --- | --- |
| `:add-obj`, `:mod-obj`, `:del-obj`, `:fix-obj`, `:mov-objects`, `:reorder-children`, `:reg-objects` | Supplied page and/or component IDs | Supplied page IDs | `validate-file-affected-obj-in-component`, `rename-exposes-preexisting-damage-on-another-leaf` |
| `:add-page`, `:mod-page` | Embedded page ID in preference to the outer ID on add; outer ID on edit | Same | `new-page-uses-the-embedded-id-and-preserves-repeated-errors` |
| `:add-component`, `:mod-component`, `:restore-component` | Component ID; restore also selects its page | None from these records; separate shape changes can select pages | `restoring-a-component-checks-both-its-page-and-its-missing-main` |
| `:set-plugin-data` | None | Page `:object-id` or shape `:page-id`; none for other targets | `plugin-write-selects-the-page-only-for-schema` |
| `:set-guide`, `:set-flow`, `:set-default-grid`, `:set-comment-thread-position` | None | Supplied page ID | `validate-file-schema-affected!-checks-touched-pages` |
| `file-level-change-types` other than the component cases above, including page deletion/order and token changes | None | None | `validate-file-affected-noop-change-types`, `validate-file-schema-affected!-checks-the-rest-of-the-file` |
| Unrecognized type reaching the validators | Adds no ID | All pages, even in a mixed batch | `validate-file-schema-affected!-checks-everything-for-unknown-changes` |

`validate-file` additionally visits all pages and components and calls `check-tokens`: a present `:tokens-lib` without `:tokens-status` yields `:missing-tokens-status`. Neither affected validation nor the optional token fields in `schema:data` enforce that pairing. See `only-full-referential-validation-requires-tokens-status`. Do not strengthen or weaken the control to simplify the experiment.

## What the change processor proves

`app.common.files.changes/process-changes` checks the change vector by default. On the JVM its namespace-level `validate-shape` uses `cts/valid-shape?` and raises `:data-validation` with shape and page context. This is not a check of links, sibling shapes, page metadata or the final file.

| Path | Observed effect and remaining obligation | Witness |
| --- | --- | --- |
| `:add-obj`, `:add-page` | Check the incoming object or each embedded shape. Adding a shape can then clear stored token values, update the parent and collect media. Check final keys, links and containers. | `candidate-ids-of-added-shapes`, `writes-mark-token-values-stale` |
| `:mod-obj` → `process-operations` | A missing target is ignored. For a present shape, reduce operations, invalidate token values when required, record touched changes and media, check the resulting shape, then associate it. `process-touched-change` can mark a component modified afterwards. | `same-name-write-has-no-net-effect`, `opacity-also-invalidates-resolved-token-values` |
| `:reg-objects`, `:mov-objects` | Registration checks recalculated groups. Moves can be ignored or rewrite parents, child order, token values and descendant frame IDs up to frame boundaries. The local `validate-shape` in the move's `letfn` shadows the namespace function; do not credit a move with a successful shape schema check. | `candidate-ids-of-registered-objects`, `candidate-ids-of-moved-group`, `moving-a-malformed-leaf-still-needs-the-final-schema-check` |
| `:del-obj`, `:fix-obj`, `:reorder-children`, `:set-plugin-data` | No general final shape check here. `get-candidate-object-ids` can include unchanged IDs **and miss a real write**: `:set-plugin-data` uses `:object-id` and has no branch in `get-change-candidate-ids`. Use candidates only for diagnostics. | `candidate-ids-of-deleted-group`, `candidate-ids-of-reordered-children`, `plugin-write-is-absent-from-object-candidates` |

## Rule matrix

**L** means the individual predicate can be decided locally once the context is proven. **R** means a bounded relation may suffice for a single ordinary leaf in the same frame. **F** means retain the ordinary path, not necessarily a whole-file walk. These are research classifications, not approved shortcuts. A single F dependency that might have changed prevents an incremental success. For L and R, missing evidence, an unaccounted difference or a failed check also means F.

### Page and shape traversal

`check-page` builds `build-children-sets` only after finding a valid root. It walks the root recursively and then the orphans. `validate-shape` in **`app.common.files.validate`** also builds the page-wide index and descends; it is not the processor's check or a cheap local validator.

| Rule | Read dependencies and invalidators | Minimum proof or reason to delegate | Witness |
| --- | --- | --- | --- |
| L `check-page` / `cfh/root?` | Entry at `uuid/zero`, internal ID and `:type` | Require the zero-ID frame. Missing or invalid root suppresses other checks on that page; preserve `:root-not-found` alone. | `validate-page-without-valid-root` |
| L `check-geometry` | Type and presence of `:x`, `:y`, `:width`, `:height`, `:selrect`, `:points` | Check non-nil fields except on paths and booleans. Not numerical coherence or schema validity. Actual geometry edits remain F until derived effects are covered. | `missing-rectangle-width-fails-both-checks` |
| R `check-parent-children`, `listed-in-parent?` | ID, parent existence, membership except for root, ordered child IDs, duplicates and every child's backlink | Prove the exact list edits for both parents, endpoints and unchanged remaining links. A missing parent skips the child checks here. Unknown inbound links, removed subtrees or unexplained order changes require F. | `repair-parent-not-found`, `new-page-uses-the-embedded-id-and-preserves-repeated-errors` |
| R `get-orphan-shapes` | Each non-root map key, declared parent and that parent's child list | Prove no new missing membership on either side. This is **not** a general reachability or cycle test. A wrong parent can make the same shape appear twice. Delegate on ambiguous IDs or unbounded ancestry. | `repair-child-not-in-parent`, `wrong-declared-parent-invalidates-the-descent` |
| R `check-frame` | Referenced frame existence and type; parent's ID if a frame, otherwise its `:frame-id` | Verify both paths and the effective frame. A frame deletion, type change or subtree move can affect unchanged descendants and other users of the frame; use F. | `rename-exposes-preexisting-damage-on-another-leaf`, `repair-file-until-valid-fixes-frame-not-found` |
| R `check-shape`, `check-shape-not-component` | Propagated parent context, declared ancestry via `inside-component-main?`, head, root, main, reference and slot flags | Prove ordinary ancestry to the root before and after. An ordinary shape must satisfy `check-component-not-main-not-head`, `check-component-not-root`, `check-component-not-ref` and `check-empty-swap-slot`. A context change can reclassify an entire subtree. | `nested-copy-uses-the-outer-main-before-the-inner-component`, `orphan-subtrees-use-declared-parents` |

### Components, copies and slots

`check-shape` dispatches to `check-shape-main-root-top`, `check-shape-main-root-nested`, `check-shape-copy-root-top`, `check-shape-copy-root-nested`, `check-shape-main-not-root`, `check-shape-copy-not-root` or the ordinary branch. Invalid roles can stop descent. Preserve the actual branch, not just the nearest head.

| Rule | Read dependencies and invalidators | Minimum proof or reason to delegate | Witness |
| --- | --- | --- | --- |
| F `check-component-root`, `check-component-not-root`, `check-component-not-main-not-head`, `check-component-not-ref` | `:component-id`, `:component-file`, `:component-root`, `:main-instance`, `:shape-ref`, type and inherited context | Heads must be frames. Top roots require ordinary context. Nested heads and non-heads have different main/copy constraints. Flag or ancestry changes affect descendants. | `repair-nested-main-not-allowed`, `nested-main-without-shape-ref-resolves-to-nil` |
| F `check-component-main-head` | Local owner, component including deleted records, main ID/page, other page's main flag, path and name | Check both directions; ordinary main names must match the merged path and name. Variants use separate rules. Renaming a head is not a local string edit. | `repair-invalid-main-instance-name`, `repair-component-main-not-found-relinks-main-on-another-page` |
| F `check-component-not-main-head`, `check-component-ref`, `check-ref-is-head`, `check-ref-is-not-head`, `check-ref-component-id` | Library presence and inherited availability, top-down parent heads including self, near main, deleted objects, slot and target identity | Keep missing-library guards distinct from a missing target. Check role agreement and unswapped nested IDs. Changing a target, ancestor or library can affect copies elsewhere; `find-ref-shape*` caches hits and misses only per page. | `editing-a-copy-resolves-its-main-in-a-library`, `detached-library-does-not-invent-a-component`, `deleted-outer-component-wins-over-a-nested-match` |
| F `check-empty-swap-slot`, `check-duplicate-swap-slot`, `check-required-swap-slot` | `:touched` swap groups, children of top heads, parent reference and near-main child list | Verify placement and sibling uniqueness. A missing slot requires a swapped subhead and a near match; membership, not position, distinguishes reorder from swap. The positional match supplies repair data. | `missing-swap-slot-uses-the-parent-reference-for-repair`, `reordered-subheads-are-not-swaps` |
| L `check-valid-touched` | Normal touched groups on copies, excluding slots | Text, attribute or structure overrides require `:content-group`. The predicate is local, but changing `:touched` can affect slots and component metadata, so the edit remains F. | `copy-text-overrides-require-the-content-group` |
| F `check-component`, `check-main-inside-main`, `check-not-objects`, `check-component-main` | Presence versus nil `:objects`, deletion state, main page, main ID and ancestors | Reject explicit nil objects. Live components require a main, no main ancestor and no nonempty embedded objects. A page edit alone does not select every component record. | `repair-component-nil-objects-not-allowed`, `repair-non-deleted-component-cannot-have-objects`, `validate-component-main-not-found` |
| F `check-component-duplicate-swap-slot`, `check-ref-cycles` | Deleted component's embedded main, its children and all object keys and refs | Check sibling slots and key equal to own `:shape-ref`, not arbitrary cycles. The page map does not cover these objects. | `repair-component-duplicate-slot`, `repair-shape-ref-cycle` |

### Variants

| Rule | Read dependencies and invalidators | Minimum proof or reason to delegate | Witness |
| --- | --- | --- | --- |
| F `check-variant-container`, `variant-board-main?` | Board flag, normalized path/name, ordered children, child variant IDs and live component ownership | Verify path normalization and each child's board. A lost main flag can still leave a component claiming that child. | `repair-variant-container-bad-name`, `validate-variant-container-child-not-main` |
| F `check-variant`, `check-variant-component` | Parent flag or matching board ID, main flag, variant label, component path, name, properties and ID, live or embedded main | Check derived label and on-board agreement. A pending board rename suppresses some name errors. A live main outside its board can require detachment. | `repair-variant-main-bad-variant-name`, `repair-variant-main-outside-board-page-only-move` |
| F `check-variant-property-set`, `check-variant-component-properties`, `check-objects-only-variant-boards` | Membership, reversed child order, all qualifying components' properties, main labels, other owners and pages | Align the whole set; preserve checked component IDs across the pass. Board walks on pages defer label checks to shapes; component-only checks also compare labels. Avoid repeating a board found on a member page. | `repair-invalid-variant-properties-member-checked-with-its-board`, `objects-only-board-skips-a-board-already-on-a-page` |
| F `find-variant-board`, `check-solo-variant-component` | Board lookup on the main page and in component objects, membership, deleted state, main parent and label | Prove absence or non-membership before treating a component as solo. Preserve outside-board priority or compare sanitized properties and label. | `repair-invalid-variant-properties-solo-deleted`, `repair-variant-main-outside-board` |

### Schema, tokens and media

| Rule | Read dependencies and invalidators | Minimum proof or reason to delegate | Witness |
| --- | --- | --- | --- |
| L `app.common.types.page/schema:objects`, `app.common.types.shape/schema:shape` | UUID map keys, shape record predicate, common and type-specific attributes | For intact containers check changed keys and final whole shapes, not selected fields. Key and internal ID equality is a separate selector guard. Unknown changes, added or removed objects initially require F. | `missing-rectangle-width-fails-both-checks`, `moving-a-malformed-leaf-still-needs-the-final-schema-check` |
| F `schema:pages-index`, `schema:page` | Page key, ID, name, object map, grids, flows, guides, plugin data, background, pixel grid and comment positions | Require unchanged page envelope and page keys to reuse prior validity. A valid leaf does not prove a valid page. | `schema-rejects-a-touched-page-with-an-invalid-name`, `neither-validator-visits-an-untouched-damaged-page` |
| F `app.common.types.file/schema:data`, `app.common.types.container/schema:container` | Page order, options, colors, components, typography, plugin data, token source, library and statuses | Prove all non-page fields unchanged or run their ordinary checks. Embedded component objects use UUID to map, not the page's shape schema. Do not substitute `schema:file`. | `validate-file-schema-affected!-checks-the-rest-of-the-file`, `only-full-referential-validation-requires-tokens-status` |
| L `writes-token-attrs?`, `mark-token-values-stale` | `:set`/`:assign` keys and existence of `:token-values` | A name write preserves values; opacity can reset **all** stored values to `{}` without creating the key on a shape that lacked it. Treat the reset as a separate write, not evidence of a token library edit. | `opacity-also-invalidates-resolved-token-values`, `writes-keep-shapes-without-token-values` |
| F `collect-shape-media-refs`, `relink-media` | Metadata, image fields, fills, strokes, nested content, per-attempt media state and storage | Not a separate referential rule. Even a rename can collect references. Relinking after validation can change data and append repair redo. Do not carry evidence across it. | `repairs-the-base-before-edit-and-relinks-media-last`, `only-the-accepted-prefix-contributes-fragments-and-media` |

## Reproducing the control

Run the test command in [the experiment instructions](save-validation-experiment.md#run) from the repository root. Stop after `isolated save-validation-experiment-test`; no private export is needed. The witnesses above are in `save-validation-incremental-test`, `save-validation-equivalence`, `common-tests.files-changes-test`, `common-tests.files.validate-test` and `common-tests.files.repair-test`. They demonstrate individual dependencies, not completeness of an incremental algorithm.

S6 encodes each post-edit validator fixture once. Each variant decodes it independently for the findings, strict exception, schema and optional repair observations. `independent-validator-observations-start-with-cold-objects` checks that earlier walks have not populated the next `ObjectsMap`. Compare successful schema results and reread data by value, including the type and all three fields of `TokensLib` and the type and both ID sets of `TokensStatus` under `:tokens-status` and `:own-tokens-status`. These types compare by identity across independent reads, which caused an A/A mismatch on `s2-opacity` before the first measurement. `independent-token-status-reads-compare-by-type-and-active-ids` reproduces it without the export. This isolation is for differential tests only; a real RPC still shares data between its stages.

The negative controls distinguish missing data from altered diagnostics: `comparator-detects-an-omitted-plugin-write-despite-identical-validation` changes only the applied writes, `comparator-detects-altered-repair-arguments` changes only the findings, and `comparator-detects-an-altered-stored-shape-despite-an-identical-response` changes only the read-back state. An equal response or equal error count is insufficient.

## Detecting the net effect without materializing the page

`save-validation-delta/detect` takes the two `:data` maps around `apply-redo-changes` in **one** server attempt and a page ID. It returns either `:mode :delta` with `:added` and `:removed` ID sets, `:modified` mapping IDs to changed attribute keys, `:inspected` and `:candidates`, or `:mode :full` with a reason and **no partial result**. The optional `:unchanged` set identifies candidates that compared equal, not all intact shapes. A delta is not permission to accept an edit. It says nothing about media collected during the edit, transient writes, the prior validity of the base, or the rules that depend on a change.

1. Require shared values and identical key sets outside `:pages-index`, outside the chosen page and outside its `:objects`. A nil value is not a missing key. Do not load other pages or components to prove equality. Accept plain pages or already loaded local `PointerMap` pages with matching ownership and shared metadata except for `:created-at`. An edited pointer must be marked modified. Inspect its page even if its fragment ID did not change.
2. Inspect `:data` and `:cache` through `clojure.core.protocols/datafy` on JVM `ObjectsMap`. Walk the old serialized entries for removals and possible changes, then the new ones for additions. `:inspected` counts the entries in both passes, not shape decodes. This is linear in the population for shared entries; comparing distinct strings can also cost time proportional to their length. Do not call `get-data`, `compact`, map equality or hashing on `ObjectsMap`.
3. A missing key means absence. A present nil string requires a pending cached shape even if both sides have nil. A changed string is only a candidate. With equal strings and the same cached object (or neither cached), no decode is needed. If only the result has a cached shape, skip comparison **only** when it still has the very same string object as the base. On this JVM `valAt` fills the cache, `assoc` replaces the string with nil and `compact` writes a fresh string via `transit/bytes->str`. Mere string content equality would miss the distinction. All other cache differences are candidates.
4. For candidates, use cached shapes or decode cold strings directly, without populating either map. Check shape type and internal ID. Compare attribute presence and values, including nested map and vector values: Clojure equality alone equates a vector and a list. Treat representation changes conservatively. No shapes survive the comparison.
5. The experimental defaults cap both passes together at 100,000 entries and comparisons at 1,024 candidates (`:max-entries`, `:max-candidates`). Exceeding either limit, an unsupported scope or representation, or an unreadable or inconsistent candidate returns `:full`. These limits do not bound bytes or time per shape. No ordinary validator has been replaced.

The shortcut assumes immutable server data, stable Transit handlers, no concurrent mutation and a result derived from the base through the current JVM map operations. It does not verify unopened Transit strings or their internal IDs, discover preexisting damage, track arbitrary custom writers, or prove identity across saves. If provenance or decoding context is unknown the caller must retain ordinary validation. Revisit the read-only shortcut if string allocation, compaction or the cache changes. These are not CLJS guarantees.

`save-validation-delta-test` compares against a separate materialized reference on small examples after checking that neither cache nor serialized map changed. A cold rename between two compacted maps decodes exactly two values at both 4 and 1,024 entries. When the processor already has both versions of the leaf, reading the other 31 objects on the result of a 32-object edit requires no extra decodes by the detector. The tests also cover omitted plugin candidates, previously compacted writes, repeated writes, key replacement at equal cardinality, non-page effects and both limits.

### Detector-only measurements (2026-12-13)

One isolated JVM (Java 27.0.1.1, blob v4, PostgreSQL 18 and Valkey) used the [same private export and targets](save-validation-experiment.md#run). After an initial S3 save, observe the two `:data` maps around `apply-redo-changes` before ordinary validation, in order S1, S2, S4-one, S3, S5. Keep both strict checks active. Count `transit/decode-str` calls in a separate detector invocation. For the timed cases, check the expected IDs and attribute sets, warm up 25 times, then measure 50 invocations on the same pair with `System/nanoTime` and current-thread allocated bytes. Check each result outside the timer. These are not 50 independent saves.

| Case | Entries inspected | Candidates | Added / removed / modified | Extra decodes | p50 / p95 (ms) | Median allocated bytes |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| S1, one dense-page leaf | 45,758 | 1 | 0 / 0 / 1 | 0 | 2.51 / 6.05 | 25,960 |
| S2, one sparse-page leaf | 31,910 | 1 | 0 / 0 / 1 | 0 | 1.81 / 2.86 | 25,960 |
| S4-one, four leaves | 45,758 | 4 | 0 / 0 / 4 | 3 | 2.53 / 3.39 | 293,320 |
| S3, all rectangles | 45,758 | 636 | 0 / 0 / 636 | 635 | Not timed | Not measured |
| S5, component copy | 45,758 | 1 | 0 / 0 / 1 | 0 | Not timed | Not measured |

Every reported change was to `:name`. The processor had read the first old value on the base, but subsequent reads occurred on derived maps. The detector therefore decoded three old values in S4-one and 635 in S3. In S1 and S2, treating every cache difference as a candidate had cost three and six extra decodes respectively; preserving the original string identity distinguished these reads from writes. Zero extra decodes does **not** mean zero decodes for the save, nor does it prove a copy rename is safe. The timings exclude fragment loading, applying changes, checking evidence, validating and persisting. They support testing the detector in the local path, not a claim about RPC savings.

## First local check: an ordinary rectangle rename (initial policy)

`save-validation-incremental/hooks` runs only inside the isolated JVM. `save-validation-d/attempt-hooks` owns the shared attempt and transaction boundaries. D keeps its own policy, including its whole-file comparison. The incremental policy never calls `save-validation-d/prove`, uses assumed evidence or compares entire pages. Neither policy changes the application.

For a single `update-file-v2` commit and a single change, use the actual output of `apply-redo-changes`, not a replay. Require both strict flags, no soft checks, no bypass, no migration and no catch-up. Use `get-expected-rename` on the result only to recognize the exact page operation, check reciprocal links and reject component ancestry and cycles. Discard its proposed value without tracking pointers. `ordinary-leaf?` further requires a leaf rectangle without images or variant ancestry. Any collected media reference rules out the shortcut.

Independently require a single net modification to `:name` on the requested ID, a prior string and the requested final string, no additions or removals, no other file changes except the revision increment and all the detector's scope checks. A no-op is not a hit. Checking ancestry on the result reuses the objects read by `process-touched-change`. The delta must prove that those links and ancestors did not change. Checking ancestry on the base instead decoded the root twice in `a-proven-rename-never-decodes-the-same-ancestor-twice`.

The previous strict check covered this page. The name checks in `check-variant` and `check-variant-container` cannot read this leaf as a variant, board or parent. No relationship, geometry, component data or dependency changed. Thus a valid prior page remains referentially valid for this change. This does not certify other pages or the full-file token check.

Use the [D storage checks](save-validation-experiment.md#evidence-and-failure-behavior) with rule version `:incremental-rename-v1`. Compare the evidence with the server base, including effective features and all fragment row versions, not the client cursor. A match (`:ref`) replaces only `validate-file-affected!`. The unmodified `validate-file-schema-affected!` still checks the touched page and non-page data. A missing (`:new`) or mismatched (`:stale`) record requires successful ordinary referential and schema checks before acquisition. An unsupported base or effect uses the ordinary path without issuing evidence.

Consume the opportunity before validation or on entry to `repair-or-reject`, whichever happens first. Never apply it to the base check or to a prefix. Publish only for a clean accepted result after `persist-file!` confirms `:written`, the new dependencies pass the storage checks and `db/after-commit` runs. No publication survives a rollback. SQL and fragment read failures propagate. A prior success cannot guarantee a future read would have succeeded: the experiment assumes immutable available local fragments, stable serialization and sequential writers. A PostgreSQL `xmin` change invalidates this short-lived evidence; it is not a durable identifier.

### Where the decodes went (2026-12-13)

One diagnostic sequence on the same private export, in an isolated PostgreSQL 18 and Valkey run: prepare with S3, acquire and renew evidence on S1, try S5 with the S1 proof, then acquire and renew on S2. Each row represents one `update-file-v2` call. Count `fdata/load-pointer` calls and `transit/decode-str` results of type `Shape` by stage. Check the saved revision and reread the target name and fragment ID outside the counters.

| Case | Path | Fragment loads | Apply | Detector | Referential | Schema | Total shape decodes |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| S1 | `:new` | 19 | 4 | 0 | 24,612 | 0 | 24,616 |
| S1 | `:ref` | 2 | 4 | 0 | 0 | 22,875 | 22,879 |
| S5 | `:ineligible` | 19 | 7 | 0 | 24,609 | 0 | 24,616 |
| S2 | `:new` | 6 | 7 | 0 | 16,082 | 0 | 16,089 |
| S2 | `:ref` | 2 | 7 | 0 | 0 | 15,948 | 15,955 |

Both hits avoided `build-children-sets`, `get-orphan-shapes`, `find-ref-shape` and `resolve-component`. Reading ancestors on the result removed three redundant decodes in S1 and six in S2. The copy rename took the ordinary path and issued no proof. Schema ran in all five calls: zero in its column means the preceding traversal had already decoded the shapes. The ordinary schema still makes total decodes grow with the page population on hits. These observations do not measure RPC time savings.

## Local schema and independent edits

Rule version `:incremental-leaf-v2` supersedes `:incremental-rename-v1`. `save-validation-incremental/hooks` defaults to `:ref` (ordinary schema) and also accepts `:both` (local schema). Both modes require the same evidence for the same page and the same effects. The shared attempt wrapper now passes the entire change vector of **one** commit to the selector. D still accepts only one change. The incremental policy caps the vector at 1,024 changes and keeps the detector's entry and candidate limits.

### Why the schema check can be local

1. For the supported page `:mod-obj` operations, `touched-page-ids` selects exactly one page. The prior strict `validate-file-schema-affected!` covered that page **and all non-page data**. `schema:data` checks those fields and `schema:pages-index` maps UUIDs to `schema:page`. Require the same page key, the same other entries, and shared data outside `:pages-index`, including the page order, components, token library and statuses.
2. `schema:page` checks the other page fields independently of `:objects`. Require the same page ID and unchanged keys and values outside the object map. `schema:objects` checks a map of UUIDs to `schema:shape`; `:gen/max` is a generator setting, not a runtime size limit. The detector requires `ObjectsMap` on both sides, UUID keys, no additions or removals for a hit, and matching internal IDs on candidates. Require every candidate to be a net change and the modified ID set to equal the distinct requested IDs.
3. On a matching base, `:both` checks each resulting key and each **whole final shape** using `cts/valid-shape?`, the boolean validator for the same `schema:shape` as `cts/check-shape`. This includes optional attributes and the type-specific schema. Do not build a partial page. The processor's own checks still run. A false local result delegates the entire batch to the ordinary validators, referential first, on the very same result. Only the ordinary path may produce an exception, rejection or repair.

### Admitted effects

- One or more distinct ordinary rectangle leaves on one page may each receive one `:set :name` with a string. Check the final name against the operation and require `#{:name}` for each ID. `supported-change?` checks the operation directly rather than building proposed pages with `get-expected-rename`. `ordinary-leaf?` still checks the path to the root on the result. No shape may gain or lose an ancestor or change any other attribute.
- One ordinary leaf may receive one `:set :opacity`. A numeric value must match the result and pass the shape schema (`::sm/safe-number`); a nil setter must remove the optional key. Require a real opacity change. `mark-token-values-stale` must leave `:token-values` absent if absent, or replace the existing map with `{}`. Only a previously nonempty map contributes `:token-values` to the changed keys. Neither attribute participates in the affected referential rules for this leaf. A rename cannot clear resolved values.
- A mixed batch, repeated ID, missing target, unsupported operation, component or variant context, media, extra write (including `:touched` or `:remote-synced`), unproven container or geometry edit keeps the ordinary path. No additional intermediate state is validated. Evidence is not issued for a partially proven batch.

### Diagnostic comparison (2026-12-13)

Import the same private export independently for each mode in one isolated JVM with PostgreSQL 18 and Valkey. Check the structural target signatures. For each import, prepare S3, acquire evidence with a strict S1 rename, then rename one and four leaves and change one opacity. Acquire evidence on S2 and repeat the single rename and opacity change there. Use the previous committed proof for each hit. Verify revision, target names and fragment identity on fresh reads; compare the full opacity target against the expected value including any token reset. Each cell is a single observed save, not a timing sample.

| Edit | Entries inspected | Apply decodes | Detector decodes | Ordinary schema decodes in `:ref` | Shapes checked locally in `:both` | Total decodes `:ref` → `:both` |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| S1 rename | 45,758 | 4 | 0 | 22,875 | 1 | 22,879 → 4 |
| S1 opacity | 45,758 | 4 | 0 | 22,875 | 1 | 22,879 → 4 |
| S2 rename | 31,910 | 7 | 0 | 15,948 | 1 | 15,955 → 7 |
| S2 opacity | 31,910 | 7 | 0 | 15,948 | 1 | 15,955 → 7 |
| S4-one, four renames | 45,758 | 20 | 3 | 22,859 | 4 | 22,882 → 23 |

The local schema check reused the processor's final shapes without further decoding. Each hit loaded two fragments in `:ref` and one in `:both`. Both modes still paid the ordinary acquisition cost: 24,616 shape decodes and 19 fragment loads on S1, 16,089 and six on S2. The detector still scans both serialized maps. The results do not establish RPC speedups or durable evidence across concurrent writers.

The small RPC tests double untouched siblings from 16 to 32 at fixed depth. The entire `:both` call stays at two decodes for one rename and four for two renames. `check-final-failure` compares the exception class, message, validation fields, schema error paths and values, and rejection against the unmodified validators on the same request. An invalid final opacity delegates to ordinary schema diagnostics; simultaneous geometry and schema damage keeps referential priority.

## A bounded transfer between groups

Rule version `:incremental-v3` supersedes `:incremental-leaf-v2`. The leaf policies still work on mixed pages. A transfer needs an extra fact about the **whole selected page**, not just the paths to the two groups. The additional evidence is a server-only boolean, `:ordinary-page`, not a child index.

### Why a successful strict save alone is insufficient

`a-second-parent-with-the-same-internal-id-can-hide-an-inbound-link` constructs two groups under one frame, at different keys but both with internal ID A. Both list the same rectangle, which points back to A. The frame lists both keys. The schema checks UUIDs but not key-to-ID agreement. `build-children-sets` keys its sets by internal ID, and `check-parent-children` compares the child's backlink with that ID. Both strict checks pass. Moving the rectangle from A to B changes exactly three entries, but the untouched alias still lists it. The ordinary check now reports `:invalid-parent`. A proof that looked only at A, B and the rectangle would miss the error.

On `:new` or `:stale`, after successful ordinary validation and persistence, inspect the selected `ObjectsMap` cache by serialized key. Require every key to match the cached shape's ID and no component or variant attributes anywhere on the page. A missing cached value also disqualifies the page. This costs up to one extra linear pass over already decoded entries at acquisition; it does not open cold shapes. Keep only the boolean alongside the existing exact-base evidence. On hits, carry it forward without another pass: none of the admitted edits can change keys, IDs or these attributes. The same after-commit publication and retry rules apply. Without this fact a move keeps ordinary validation. Pages with copies, including the private S1 and S2 pages with shape references, cannot count as incremental movement hits.

### Proof on a hit

1. Admit only one page `:mov-objects` with one non-root rectangle ID in a vector, a different non-root destination group and an optional nonnegative index. The source is the leaf's actual prior parent. Reject flags, `:after-shape`, reorders, other change types in the commit and collected media.
2. Require exactly three detector candidates and three net differences: only `:parent-id` on the leaf and only `:shapes` on each group. The new backlink must name the requested group. Check the entire old source vector against the final vector plus one occurrence of the leaf. Check the entire new destination vector against the prior vector with the leaf inserted once at the requested index or appended. The remaining IDs keep their order and inherit uniqueness and reciprocal links from the strict base. No other reachable parent could have listed the leaf without failing the original backlink check. No other object's declared parent or membership changes, including for `get-orphan-shapes`. This argument does not assume that orphan detection finds disconnected cycles.
3. Walk from both groups to the root frame. Check IDs, reciprocal links, frame inheritance, media references and repeated IDs. Allow only groups and frames along these paths. The only changed upward edge is the leaf's, so the two walks plus the old and new list checks prove both states. Both groups and the leaf must share the effective frame. A leaf has no descendants to reclassify. There is no component, copy, slot or variant context to resolve on the certified page. As in the control, a single page move selects no component records or other pages.
4. Limit each path to 64 nodes including the group and root, and each examined child vector to 4,096 IDs. These limits bound the relation check, not the processor, the serialized scan, or schema work. An oversized list, extra write (including clearing nonempty `:token-values`), subtree move, change of frame or unproven effect delegates. `:ref` retains ordinary schema validation; `:both` checks all three final shapes and keys. A selector failure never supplies the diagnostic.

### Synthetic RPC checks (2026-12-13)

`save-validation-relations-test` compares append and indexed insertion with `process-changes` and a separate ordinary save on a fresh file. It checks the reread objects, revision and stored redo. S6 now orders `file_change` rows by `revn` and pairs them with `file_data` revision payloads by ID within the file. PostgreSQL returned the two queries in opposite orders during the multi-save checks. `the-history-comparison-pairs-move-payloads-by-id-not-query-order` reproduces that case.

The work tests count `get-child-id` calls **only in the relation check**, separately from the detector's two serialized passes and all `transit/decode-str` shape results across the `:both` RPC. The two groups each have *w* stationary children and sit below *d* common intermediate groups. The root has a second, untouched rectangle.

| w | d | Serialized entries inspected | Child IDs inspected | Shape decodes | Stationary sibling decodes |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 128 | 0 | 524 | 522 | 5 | 0 |
| 256 | 0 | 1,036 | 1,034 | 5 | 0 |
| 2 | 32 | 84 | 82 | 37 | 0 |

The four endpoint vectors cost `4w + 2` ID reads. Each upward walk reads `d + 4` IDs. The decoded shapes are the rectangle, both groups, the intermediate groups, the frame and the root. Wider groups still cost more ID work. These counts do not establish a time saving. The closed-cycle test calls only the selector: the processor and ordinary traversal can recurse through child links without a cycle bound, so it makes no equivalence claim for that input.

Deletion stays outside the proof. In the copy fixture, deleting the main head leaves an incoming copy reference and the control rejects it with `:ref-shape-not-found`. Deleting only its child leaves a non-head copy with a dangling `:shape-ref` but no `:component-file`. `check-component-ref` checks `library-exists?` on that shape; the control accepts this edit. The experiment preserves both outcomes rather than imposing a new rule.

## Six-arm protocol

`incremental-aa original` runs the original at all six logical positions. `incremental b` runs `original`, `b`, `incremental-ref`, `incremental-both`, `b-incremental-ref` and `b-incremental-both`. A combined arm uses B on the ordinary path. The experiment does not use assumed evidence. Historical `aa`, `b` and `d` schedules and reports remain separate.

### Differential checks

The isolated test entry point is `save-validation-experiment-test`. S6 compares independent files for the same ordered commits and checks the complete response, revision contents, reread state, media, fragments, replay and unmodified history. Four deterministic sequences in `save-validation-equivalence` each run against all six arms. Each RPC gets fresh hooks and only its own arm's last committed evidence. The tests check that hits actually bypass the intended checks, and compare ordered internal failures, repeated details, schema paths, exceptions and repair arguments before the RPC removes private fields.

| Seed | Sequence |
| --- | --- |
| 1201 | Add groups, acquire, invalidate resolved token values with opacity, rename two leaves, move out and back |
| 1202 | Add objects, reacquire, edit, overwrite an attribute twice, write plugin data, delete and invalidate again |
| 1203 | Roll back a hit, retry, reject malformed data and repeated missing children, accept a later correction, keep a valid prefix and recover |
| 1204 | Replace the page at the same revision, repair before the edit, reacquire and reject unrecoverable damage |

In `verify`, independently reread the server base, apply the same changes and run both ordinary validators. Compare the persisted page by value, other page pointers by ID, component data and the rest of the file by value, and both stored redo formats. Fix the clock at the same millisecond for the paired applications only in this phase. Neither `diagnose` nor `measure` runs this comparison. `diagnose` counts shape decodes by stage, loads and distinct owner/fragment pairs, detector entries, writes, local checks and child ID reads. Check reference traces across ordinary traversals within a scenario. Keep identifiers and import logs private.

### Inputs and schedule

- Freeze the export checksum, populations and [original traversal targets](save-validation-experiment.md#run). S1 and S2 use one ordinary leaf with current, absent (`-new`) or superseded (`-stale`) evidence. S3 changes all 636 rectangles. S4 uses four ordinary leaves in one commit (`s4-one`) or four (`s4-four`). S5 edits a copy. S3 and S5 must return `:ineligible`; four commits must return `:batch`. None counts as a hit.
- `s1-opacity` and `s2-opacity` use the same private leaves as S1 and S2. Set opacity to 0.75 and back to 0.25 before timing so any initial token reset is outside the pair. `s1-move` and `s2-move` use **separate synthetic files**, not the export. Match the page populations of 22,879 and 15,955, with a frame, two groups of 128 stationary rectangles each and a rectangle that moves from the end of one list to the end of the other. Put remaining objects in unrelated groups of up to 128 rectangles. Do not infer the cost of a transfer on a mixed page from these files.
- Start each block with S3 and S2 baseline saves. For each scenario that can issue evidence, prepare the changed and baseline values with two strict saves before its first position in every round. After each sample, reset with a strict save, never carrying the measured arm's evidence to its successor. For `-stale`, pass the previous setup or reset proof rather than the current one; a real write separates the proof and the measured base. For `-new`, pass none. The ineligible and batch controls need no proof. Reread each edited target and check the complete reset against its pre-save digest, including token state and both parent lists.
- Rotate scenarios. The order `[0 1 5 2 4 3]` shifted by seed and round balances positions and immediate predecessors twice in 12 measured rounds per JVM. Use 3 warmup rounds, then 12 measured rounds in each of three fresh JVMs with separate PostgreSQL 18 and Valkey instances. Each arm has 36 observations per scenario. Manifest checks bind the series to code hashes, targets, flags, JVM, machine and resource limits.
- `:rpc-ms` measures `th/command!` through the save response. Resource counters bracket the probe and include its setup and result checks. The `:selector` stage includes the detector, base evidence lookup, relation checks and any local schema check. `:evidence` includes both the base lookup and renewal when applicable. `:acquisition` times the extra page certificate check, not the whole first save. The `-new` cells include both ordinary validations. `:persist` times `persist-file!`, not the entire transaction. Do not add overlapping stages.

### Reproduce the long protocol

Run one phase at a time from the repository root after the isolated tests. Inspect each phase and its exit status before continuing. Use a fresh output directory and the same code throughout. Each `measure` invocation must finish before the next starts.

```sh
set -eu
fixture="$HOME/workdir/penpot/bigfile.penpot"
candidate=incremental-aa
previous=original
out="$(mktemp -d /tmp/opencode/p7-incremental-aa-XXXXXX)"
run_case() {
  ./scripts/run-isolated run --version 18 -- \
    env PENPOT_FLAGS="${PENPOT_FLAGS:+$PENPOT_FLAGS }enable-backend-asserts" \
    clojure -M:dev -m save-validation-experiment "$fixture" "$candidate" "$previous" \
    "$1" "$2" "$out/$1-$2" > "$out/$1-$2.log" 2>&1
}
run_case verify 1201
run_case diagnose 1201
for seed in 1201 1202 1203; do run_case measure "$seed"; done
(cd backend && clojure -M:dev -m save-validation-report "$out" > "$out/report.log")
```

For each scenario take the maximum of 1% and the absolute endpoints of all five A/A intervals against the first logical control. Stop and investigate if the S1 or S2 margin exceeds 3%. The comparison requires the complete compatible A/A report and records its SHA-256. After accepting calibration, set the following in the same shell and repeat the `run_case` and report commands above.

```sh
export PENPOT_INCREMENTAL_CALIBRATION="$out/report.edn"
candidate=incremental
previous=b
out="$(mktemp -d /tmp/opencode/p7-incremental-XXXXXX)"
```

`report.edn` pairs by scenario, JVM seed and round. A positive difference means a saving. Use the median of paired percentage gains, not the difference of medians. The 95% percentile interval resamples JVMs, then rounds within each JVM, 10,000 times with seed 1201. Require the lower endpoint to exceed the frozen margin and all JVMs to agree on a gain. Investigate p95, CPU, allocations and GC regressions above 5% in at least two JVMs. Estimate the break-even hit rate and the number of hits to recover acquisition from **mean** savings and losses in milliseconds. Do not assume a traffic mix. If a decision depends on noise, use at most one repetition with seeds 1204–1206, then pass `repeat` and `combined` separately as the second argument to `save-validation-report`. Preserve the first report.

### Calibration and equivalence results before the interruption

The isolated run used PostgreSQL 18.7, Java 27.0.1.1, 16 available processors, a 16,282,288,128-byte maximum heap and blob version 4. The A/A series had 3,024 measured saves. S1 and S2 cleared the calibration gate at 2.7671% and 2.6724%. Regenerating `report.edn` from the five blocks in a second directory gave identical bytes (SHA-256 `0e04d40925fc0dee6faa3ff4ab040be62aed0c895ff916f31fd4150286be10f9`). The long protocol requires the full precision of all 14 margins, not the rounded values below.

A restart interrupted the third comparison JVM after the first two each completed 1,008 timed saves. The temporary directory did not survive. No comparison timings from that series enter the decision. The figures below describe the completed diagnostic runs, not latency estimates. The short screen uses a separate manifest and does not reconstruct a calibration from these figures.

Both `verify` runs passed 158 tests with 7,288 assertions each. In each run, all 84 scenario/arm pairs matched the independent ordinary result and persisted redo. The comparison exercised 14 `:ref` and 14 `:both` hits, 8 acquisitions, 8 stale proofs, 8 ineligible edits, 4 batches and 28 controls. `diagnose` observed the same paths. No measured gain can establish equivalence beyond these inputs and the separate small fixtures.

Each entry below is **shape decodes / fragment loads** for one diagnostic RPC. All loads were distinct by owner and fragment. B and the original had the same counts, as did each incremental arm with and without B. The mode columns include the actual ordinary work on a miss.

| Scenario | A/A margin | Control | `:ref` mode | `:both` mode | Path or reason |
| --- | ---: | ---: | ---: | ---: | --- |
| S1 | 2.77% | 24,616 / 19 | 22,879 / 2 | 4 / 1 | Local |
| S2 | 2.67% | 16,089 / 6 | 15,955 / 2 | 7 / 1 | Local |
| S1 opacity | 4.07% | 24,616 / 19 | 22,879 / 2 | 4 / 1 | Local |
| S2 opacity | 2.09% | 16,089 / 6 | 15,955 / 2 | 7 / 1 | Local |
| S4 one | 3.32% | 24,616 / 19 | 22,882 / 2 | 23 / 1 | Local |
| S1 move (synthetic) | 1.75% | 22,879 / 1 | 22,879 / 1 | 5 / 1 | Transfer |
| S2 move (synthetic) | 2.84% | 15,955 / 1 | 15,955 / 1 | 5 / 1 | Transfer |
| S1 new | 2.89% | 24,616 / 19 | 24,616 / 19 | 24,616 / 19 | `:new` |
| S2 new | 2.55% | 16,089 / 6 | 16,089 / 6 | 16,089 / 6 | `:new` |
| S1 stale | 3.87% | 24,616 / 19 | 24,616 / 19 | 24,616 / 19 | `:stale` |
| S2 stale | 3.49% | 16,089 / 6 | 16,089 / 6 | 16,089 / 6 | `:stale` |
| S3 | 3.21% | 24,616 / 19 | 24,616 / 19 | 24,616 / 19 | `:ineligible` |
| S4 four | 3.24% | 24,616 / 19 | 24,616 / 19 | 24,616 / 19 | `:batch` |
| S5 | 2.22% | 24,616 / 19 | 24,616 / 19 | 24,616 / 19 | `:ineligible` |

On S1 and S2 hits, `:ref` shifted 22,875 and 15,948 decodes to schema validation. `:both` checked the one final shape already read during application. S4 one decoded 20 shapes during application and three in the detector, then checked four final shapes. S4 four still preloaded 22,879 shapes and decoded another 1,737 during ordinary referential validation. The detector inspected 45,758 or 31,910 serialized entries on hits and on `:new` and `:stale`, but did not run on S3, S4 four or S5.

Each synthetic transfer changed one parent ID and two child vectors. The relation check read 872 and 764 child IDs respectively, including walks through the shared frame. `:both` checked three final shapes. All five decodes happened during application. Unlike the private pages, both controls already loaded just one fragment: a reduction in fragment loads cannot explain any transfer speedup.

## Short screen: is the saving obvious?

Compare `original` directly with `incremental-both` in one JVM. Keep both strict checks, the same targets, the same proof preparation, the expected-path assertions and all reset checks. After the two initial saves there are no warmup rounds. Run two pairs per scenario, candidate first then control first with seed 1201. This takes 56 timed saves, 44 setup saves and 56 resets in addition to the two initial saves. No B, assumed evidence, A/A calibration, bootstrap or extra repetitions. The six-arm report rejects a `screen` manifest.

Only count a benefit if **both** pairs save at least 10% of the whole RPC against their own control. A faster validation stage alone does not qualify. Two pairs can expose a large effect; they cannot estimate tail latency, rule out small losses, or tell us how often a live save would qualify.

Run from the repository root. Keep logs private. `samples.edn` contains one flushed row per save; use only `:measure` rows from a successful process for the comparison.

```sh
set -eu
umask 077
mkdir -p .ci-logs
out="$(mktemp -d "$PWD/.ci-logs/incremental-screen-XXXXXX")"
./scripts/run-isolated run --version 18 -- \
  env PENPOT_FLAGS="${PENPOT_FLAGS:+$PENPOT_FLAGS }enable-backend-asserts" \
  clojure -M:dev -m save-validation-experiment "$HOME/workdir/penpot/bigfile.penpot" \
  screen original measure 1201 "$out/measure-1201" > "$out/measure-1201.log" 2>&1
bb -e '(let [rows (map read-string (str/split-lines (slurp *in*)))
             pairs (group-by (juxt :scenario :round) (filter #(= :measure (:phase %)) rows))]
         (assert (= 28 (count pairs)))
         (doseq [[k pair] (sort pairs)]
           (let [{a :original b :incremental-both} (group-by :variant pair)
                 x (:rpc-ms (first a)) y (:rpc-ms (first b))]
             (assert (= 1 (count a) (count b)))
             (prn k (:path (first b)) x y (* 100 (- 1 (/ y x)))))))' < "$out/measure-1201/samples.edn"
```

### Results (2026-12-14)

The run took 3 min 38 s including startup, import and preparation. All 158 saves succeeded. The two initial control RPCs took 10,017 ms (S3, including 6,201 ms in persistence) and 771 ms (S2). Do not count them as paired observations. Among the 28 timed candidate RPCs, 14 used both incremental checks, four acquired evidence, four replaced obsolete evidence, four were ineligible and two had multiple commits. The export checksum, machine fingerprint, PostgreSQL, Java and heap limit matched the earlier diagnostic runs.

Times are whole RPC milliseconds, always written as control → candidate regardless of execution order. Gains use unrounded times. Negative values are slowdowns.

| Scenario | Candidate first | Gain | Control first | Gain |
| --- | ---: | ---: | ---: | ---: |
| S1 rename | 1,239 → 298 | 75.9% | 1,168 → 263 | 77.5% |
| S2 rename | 631 → 173 | 72.6% | 573 → 153 | 73.3% |
| S1 opacity | 1,167 → 290 | 75.1% | 1,201 → 276 | 77.0% |
| S2 opacity | 640 → 180 | 72.0% | 579 → 153 | 73.7% |
| S4 one | 1,288 → 291 | 77.4% | 1,204 → 264 | 78.1% |
| S1 move (synthetic) | 505 → 104 | 79.5% | 442 → 82 | 81.5% |
| S2 move (synthetic) | 342 → 65 | 81.1% | 316 → 56 | 82.2% |
| S1 new | 1,288 → 1,267 | 1.7% | 1,204 → 1,217 | −1.1% |
| S2 new | 649 → 622 | 4.1% | 580 → 583 | −0.6% |
| S1 stale | 1,233 → 1,274 | −3.4% | 1,152 → 1,225 | −6.3% |
| S2 stale | 637 → 630 | 1.0% | 577 → 579 | −0.4% |
| S3 | 1,283 → 1,317 | −2.6% | 1,226 → 1,197 | 2.3% |
| S4 four | 1,297 → 1,317 | −1.6% | 1,258 → 1,213 | 3.6% |
| S5 | 1,248 → 1,287 | −3.2% | 1,207 → 1,228 | −1.8% |

### Where the time went

The ordinary referential and schema checks together took 77.4% of the mean S1 rename RPC and 73.5% of S2 in this run. These shares are specific to these pages, not a reproduction of a different workload's 63% share. On hits `:selector` replaces the ordinary checks. It includes the detector, the first evidence lookup and local schema validation. Renewal is inside the RPC but outside the selector. The evidence column includes both calls, so do not add it to the selector.

| Mean per hit (ms) | Control referential + schema | Selector | Detector | Evidence | Apply (candidate) | Persist (candidate) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| S1 rename | 790.9 + 140.4 | 8.3 | 6.9 | 2.3 | 81.3 | 180.7 |
| S2 rename | 308.7 + 133.7 | 5.2 | 4.1 | 2.0 | 44.7 | 103.7 |
| S1 opacity | 758.8 + 167.8 | 7.9 | 6.9 | 1.6 | 80.8 | 186.9 |
| S2 opacity | 312.2 + 133.1 | 6.6 | 4.9 | 2.3 | 46.0 | 102.6 |
| S4 one | 778.6 + 198.4 | 8.3 | 7.3 | 1.6 | 82.7 | 178.2 |
| S1 move (synthetic) | 287.7 + 100.2 | 5.9 | 4.7 | 1.6 | 27.0 | 55.2 |
| S2 move (synthetic) | 196.6 + 75.1 | 3.2 | 2.1 | 1.4 | 18.3 | 34.7 |

For renames the mean thread CPU time fell from 1,144 to 255 ms on S1 and from 584 to 149 ms on S2. Thread allocations fell from 2,819 to 559 MB and from 1,329 to 366 MB respectively (decimal MB, not retained heap). The detector still scans every serialized entry, but that cost is small next to decoding and validating intact shapes here. Application and persistence now account for most of the time. With four commits, preloading alone still took 460 ms on average in the candidate.

### Decision and limits

- **Keep the combined local check for further work** on renames, opacity and independent renames in a single commit. All five imported hit scenarios cleared 10% in both orders. Do not pursue the referential-only mode as a way to avoid decoding the page: its ordinary schema still reads the intact shapes. The short screen did not time B or rank the modes against one another.
- **Restrict moves to the synthetic conclusion.** The bounded check cleared 10% in both orders on ordinary pages. The two imported pages contain component references and do not qualify. Do not extrapolate those movement timings to them.
- **Keep ordinary validation** for unknown or stale bases, copies, unsupported effects and multiple commits. None showed an obvious speedup. S1 stale lost 57 ms on average, mostly in the ordinary schema stage, versus a mean hit saving of 923 ms. One hit more than covers that observed loss. S2 saved 439 ms per hit and showed no consistent stale penalty. Initial acquisition showed no consistent penalty on either page.
- **Measure coverage before integration.** As an illustration, mix only renames with current evidence and renames with stale evidence on the same page. For hit fraction `p`, mean saving is `p × hit saving + (1 − p) × stale saving`. Compare that with 10% of the same weighted control time. Using the two-pair means gives about 18% hits on S1 and 13% on S2 to save 10% overall in that narrow mix. These are not live hit rates or precise thresholds. Other edits, page sizes and access patterns can change both the costs and the mix.
- **No production guarantee.** This experiment assumes sequential writers, immutable local fragments and no linked libraries. It does not prove that evidence survives other writers, migration, restoration, concurrent saves or unavailable dependencies. A product design would need stable dependency identities and invalidation across all writers, a portable alternative to private JVM map internals, and a way to keep the rule matrix in sync with both validators. No application path or deployment changed.

## Mixed-page extension

The first mixed-page screen used `save-validation-extended/hooks` with `:incremental-v4` at `6c630a9b78`. The [group geometry extension](#group-geometry-extension) supersedes that policy without changing the v3 screen. Both extensions test strict `update-file-v2` in the isolated P7 development environment. They keep the exact-base storage checks, one-page delta, strict flags, ordinary fallback and after-commit publication. There is no persisted index, change to the file format or shared cache of shapes. The experiment does not assume that every file or every editor action will qualify.

### What the proof covers

- **Acquisition.** A successful ordinary save must cover the selected page and all non-page schema fields. Require matching keys and internal IDs in the already populated `ObjectsMap` cache. With these IDs, the strict traversal proves reciprocal child links and no duplicates on the reachable tree. Require the traversal from the root to cover as many entries as the map contains, excluding disconnected cycles. Also require every live component pointing at this page to have a main at its declared ID. Otherwise `get-component-shape` could start a lookup inside an apparently ordinary subtree. Keep one boolean, `:tree`, with the stamp. No child or reverse-reference index survives acquisition.
- **Leaf attributes.** Admit one or more `:mod-obj` changes made of `:set` operations, on rectangle or text leaves. Check the final value of the last setter for each attribute, including removal on nil. Require a net modification on every targeted ID and no other candidates. The only extra attributes allowed are reset `:token-values`, and on copies, normal `:touched` groups and removal of `:remote-synced`. Reject media, swap slots, role or link changes and changes to component records. Check the entire final shape schema, `check-geometry` and, for a copy, `check-valid-touched`. These edits cannot change a head, a variant board, child order, ancestry or resolution of a reference. A local failure delegates to both ordinary validators, not to repair with a partial list of errors.
- **Structure.** Admit a single `:add-obj`, `:del-obj` or `:mov-objects` for one non-component leaf. Check the exact added and removed sets, the ordered insertion or deletion on each parent, affected shape schemas and the final backlink and frame. A transfer can change the effective frame but has no descendants. Check both paths through plain groups or frames up to the root, with the v3 depth and child-vector limits. The paths cannot enter a main, copy or variant. With certified main roots, `cfh/get-child` cannot reach the edited branch from any live component. Deleted components use their own unchanged object maps. A subtree edit, editing inside a component, changing another parent or an unexplained derived write still takes the ordinary path.
- **Multiple commits.** Consider only setters on one page with exact prior evidence, at most 1,024 changes and 32 operations per change. Delay `decode-objects` before the first attempt. Apply the whole batch in order as usual, without merging commits. On an application failure, restore the preload before `repair-or-reject`; on a failed local proof, restore it before the ordinary validators. A hit needs no preload. Missing or stale evidence on a multi-commit request keeps the original preload. The tests check repeated edits to the same ID, an invalid suffix, and unexpected damage outside the requested IDs. This relies on the same immutable, locally readable bytes as the proof; it is not evidence that delaying arbitrary I/O failures is safe.

### Short comparison

Run `save-validation-experiment-test` as above before measuring. Use a fresh directory, keep raw logs private and discard interrupted runs. No other suites should run during measurement.

```sh
set -eu
umask 077
mkdir -p .ci-logs
out="$(mktemp -d "$PWD/.ci-logs/ext-screen-XXXXXX")"
./scripts/run-isolated run --version 18 -- clojure -M:dev -m save-validation-extended-screen \
  "$HOME/workdir/penpot/bigfile.penpot" "$out/run" > "$out/log" 2>&1
bb -e '(let [rows (mapv read-string (str/split-lines (slurp *in*)))
             cases (group-by (juxt :page :scenario) rows)
             gain (fn [x y] (* 100 (- 1 (/ (:rpc-ms y) (:rpc-ms x)))))]
         (assert (= 20 (count cases)))
         (doseq [[k [v b1 a1 a2 b2 :as samples]] (sort cases)]
           (assert (= [:verify :both :original :original :both] (mapv :variant samples)))
           (prn k (:decodes v) (gain a1 b1) (gain a2 b2))))' < "$out/run/samples.edn"
```

The runner checks the export digest, import population and original target signatures. It builds geometry with the common move, size and rotation helpers and generates setters with `changes-builder/update-shapes`. Style changes fill color, opacity and locking. Text replaces content and clears derived position data if present. The copy receives an opacity override. Four commits rename four different rectangles in one request. The structural cases use a new rectangle on the actual imported page, moving from its root into an existing ordinary frame. These are single-purpose backend changes, not recordings of complete UI gestures with layout, registration or sync.

Each case first applies and resets the edit to stabilize derived attributes, including touched groups. The `:verify` save counts shape decodes and checks the persisted result and both redo formats against an independent application with both ordinary validators. It is not timed for comparison. The four measured saves follow in order `:both`, `:original`, `:original`, `:both`, with a strict reset after every save. Check the complete edited endpoints and reset by digest, including child order. Only a gain of at least 10% of `th/command!` in **each** pair counts. Acquisition and reset are outside these hit times. Evidence lookup and renewal are inside. The detector still scans both serialized maps; the claim is about limiting decoding and rule evaluation, not constant time for the entire save.

### Mixed-page results (2026-12-14)

The first attempt stopped before measurement because the first post-import write could not acquire evidence. The completed run uses an ordinary first write, then acquires evidence on a strict reset. It took 4 min 49 s including startup, import, verification and resets. All 20 independent comparisons matched. All 40 timed pairs cleared 10%. S1 has 22,879 objects and 21,557 shape references. S2 has 15,955 objects and 882 references. The structural cases can have one additional rectangle. These are selected **hits**, not an estimate of what fraction of saves will hit.

Each cell shows whole RPC milliseconds (ordinary → incremental) and the saving against that pair's control. For the first pair the candidate ran first, for the second the control ran first. Percentages use unrounded times.

| Edit | S1 pair 1 | S1 pair 2 | S2 pair 1 | S2 pair 2 |
| --- | ---: | ---: | ---: | ---: |
| Position | 1,135 → 283 (75.0%) | 1,199 → 275 (77.0%) | 580 → 156 (73.1%) | 571 → 161 (71.8%) |
| Size | 1,191 → 276 (76.8%) | 1,199 → 272 (77.4%) | 580 → 157 (72.9%) | 577 → 154 (73.3%) |
| Rotation | 1,185 → 267 (77.4%) | 1,199 → 266 (77.8%) | 575 → 151 (73.8%) | 575 → 154 (73.2%) |
| Style | 1,189 → 271 (77.2%) | 1,225 → 270 (78.0%) | 578 → 153 (73.5%) | 559 → 153 (72.6%) |
| Text | 1,180 → 265 (77.5%) | 1,190 → 271 (77.2%) | 570 → 154 (72.9%) | 578 → 154 (73.3%) |
| Copy opacity | 1,186 → 262 (77.9%) | 1,177 → 265 (77.5%) | 567 → 155 (72.6%) | 571 → 157 (72.5%) |
| Four commits | 1,222 → 265 (78.3%) | 1,213 → 270 (77.8%) | 589 → 157 (73.3%) | 595 → 158 (73.5%) |
| Add | 1,146 → 262 (77.1%) | 1,203 → 264 (78.0%) | 580 → 152 (73.7%) | 573 → 152 (73.5%) |
| Transfer | 1,191 → 268 (77.5%) | 1,141 → 265 (76.8%) | 570 → 166 (70.9%) | 580 → 155 (73.3%) |
| Delete | 1,188 → 268 (77.4%) | 1,218 → 265 (78.2%) | 573 → 156 (72.9%) | 573 → 155 (73.0%) |

Across these ten equally represented cases, mean RPC time fell from 1,188.8 to 268.6 ms on S1 (77.4%) and from 575.7 to 155.6 ms on S2 (73.0%). The selector averaged 7.1 and 5.1 ms respectively, including 5.7 and 3.8 ms for the serialized scan. Applying changes took 77.7 and 44.5 ms on the candidate, persistence 174.4 and 97.5 ms. For four commits the ordinary preload alone averaged 445.0 and 277.0 ms. The candidate avoided it in both pairs. This comparison measures the combined benefit, not the separate effect of each optimization.

The initial diagnostic wrapper counted both arities of `transit/decode-str` for a single decode. It was inactive during timing. After fixing it to call the two-argument arity directly, a separate `verify` run matched the ordinary result and both redo formats in all 20 cases. Append `verify` after the output directory in the command above to reproduce just that check in a fresh directory. It writes one row per case, not the five rows expected by the timing report. The table counts shapes decoded across the complete candidate RPC, not just the selector.

| Page | Position | Size | Rotation | Style | Text | Copy | Four commits | Add | Transfer | Delete |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| S1 | 4 | 4 | 1 | 4 | 4 | 7 | 26 | 3 | 3 | 4 |
| S2 | 7 | 7 | 1 | 7 | 3 | 5 | 23 | 3 | 3 | 4 |

**Limits.** Do not extrapolate these results to structural edits inside copies, edits to main component records, subtrees, media, cross-page saves, or batches that also update parent geometry or include `:reg-objects`. The latter takes the ordinary path even when registration makes no net change. A first override can change touched groups; the timed copy already had its override group after setup. The small RPC tests cover the first override separately. The remaining engineering questions are whether full editor batches qualify and how to prove the exact base under other writers. Neither is answered by more repetitions of this screen.

## Group geometry extension

`app.main.data.workspace.shapes/update-shapes` handles `:reg-objects? true` by calling `app.common.files.changes-builder/resize-parents`. For an ordinary group this emits explicit `:mod-obj` setters, not a server-side `:reg-objects`. The `groups` screen runs `app.common.logic.shapes/generate-update-shapes`, `resize-parents` and `app.common.files.changes-merge/merge-reg-objects` on the same rectangle for translation, resize and rotation. It keeps every change in the resulting redo. It does not run the browser, WASM, subsequent layout, text reflow or component sync.

`:incremental-v5` admits geometry and `:svg-viewbox` setters on ordinary groups with `:ignore-touched true`. Check the whole path to the root, the exact set of writes, final values, schema and `check-geometry`. The flag does not prove the origin of an edit. The proof relies on the attributes: none can alter child order, parent links, effective frames or the component context inherited by descendants. Removing `:flip-x`, `:flip-y` or `:rotation` leaves a nil field on the `Shape` record; extension keys must disappear. Unexpected edits, boolean groups, groups in components and actual `:reg-objects` still use ordinary validation.

**Library race.** `process-changes-and-validate` resolves libraries before the evidence query. A second connection can commit an unlink in between. In the regression test, checking only `file_library_rel` then skipped both validators and issued new evidence despite the external library in the validator input. Now require the resolved map to contain only the identical pre-edit file, as well as checking the stored links. `LoadableWeakValueMap` counts keys without loading the libraries. A mismatch runs both ordinary checks and issues no evidence. This does not prove that every writer respects the file lock or that fragment `xmin` is a durable identity. Keep the experiment isolated: its hooks rebind global Vars.

### Group results (2026-12-14)

Append `groups` after the output directory in the mixed-page command and expect six cases instead of 20. The v5 run took 2 min 14 s including import, verification and resets. All six independent comparisons matched the persisted state and both redo formats. All 12 pairs cleared 10%. Columns count edited groups, total setters and shape decodes across the complete verification RPC. Each timing cell gives ordinary → candidate milliseconds and the saving for that pair.

| Page | Edit | Groups | Setters | Decodes | Candidate first | Control first |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| S1 | Position | 4 | 21 | 21 | 1,233 → 285 (76.9%) | 1,216 → 274 (77.4%) |
| S1 | Size | 4 | 21 | 21 | 1,200 → 269 (77.5%) | 1,216 → 270 (77.8%) |
| S1 | Rotation | 4 | 25 | 21 | 1,189 → 270 (77.3%) | 1,181 → 267 (77.4%) |
| S2 | Position | 2 | 16 | 11 | 538 → 157 (70.8%) | 571 → 159 (72.2%) |
| S2 | Size | 2 | 18 | 11 | 570 → 156 (72.6%) | 585 → 160 (72.7%) |
| S2 | Rotation | 2 | 24 | 11 | 573 → 157 (72.7%) | 571 → 158 (72.4%) |

Mean RPC time fell from 1,205.8 to 272.7 ms on S1 and from 568.1 to 157.7 ms on S2. A separate synthetic test changed the number of siblings from 16 to 256 per branch without changing the decode count. This does not make the serialized scan constant time. The comparison covers v5 hits only, before the additional input digest below.

### Exact-base boundaries

**Main input.** A digest computed by a later SQL query alone does not tie the evidence to the bytes handed to `update-file-data!`. A fault-injection test substitutes a main payload with invalid inline `:options` but the same file, revision and fragment IDs. With v5 the save skipped both validators and advanced the revision. This is a synthetic mismatch, not evidence of a production race. Starting with `:incremental-v6`, the hook hashes the actual local main bytes before decoding and requires a match with the PostgreSQL digest before deferring preload, using a proof or acquiring one. A mismatch retains ordinary validation and cannot issue evidence. Renewal checks the newly persisted row rather than comparing it with the old input digest.

With v6, a separate `groups` run with `:verify-only true` in `run-case` matched the independent ordinary result and both redo formats in all six cases. Decode counts stayed at 21 for S1 and 11 for S2. This run did not repeat the timed comparisons.

| Writer or dependency | What the experiment can check | What remains outside the proof |
| --- | --- | --- |
| Another save | `update-file` takes `db/xact-lock!` and `get-file` locks the `file` row. Compare the actual server base, never the POST cursor. Publish only after commit. | No ordering guarantee between callbacks from different transactions. Treat any superseded proof as a miss. |
| Migration | `update-file-data!` sets `::file-migrated` for an in-save migration. `app.binfile.common/get-file` can also persist a migration at the same revision after locking the row. Check content and features, not just `revn`. | A rule or decoder change must invalidate all older evidence, even when no file bytes change. |
| Snapshot restore | `app.features.file-snapshots/restore!` locks the row, increments `revn`, assigns a random `vern` and can reuse fragments. Require all identities together. | Neither the epoch nor a reused pointer identifies the complete base. |
| Fragment persistence and offload | `app.features.fdata/persist-pointers!` writes modified pointers under fresh IDs. Require local, live rows for every recorded dependency. `offload-file-data` takes the file lock and a move to storage disqualifies the file. | The prototype assumes immutable, readable fragments. It cannot certify uncoordinated writers, nested dependencies outside its scan, or durable row identity from PostgreSQL transaction IDs. |

## Direct copy synchronization

`:incremental-v7` keeps the v6 input checks and admits a single commit ending in one `:reg-objects` after leaf setters. `app.common.logic.libraries/generate-sync-shape-direct` can produce one registration per edited leaf. `app.common.files.changes-merge/merge-reg-objects` combines them within that commit. The server recalculates each group once, deepest first, using its children's geometry. Unlike `resize-parents`, the request does not contain explicit setters for those groups.

- Require copy leaves with supported setters and `:ignore-touched true`. The registration must name exactly the union of their ancestors on the certified base, without duplicates and with at most 1,024 IDs. Accept only bounded frame and group paths. Boolean shapes, structural sync, component-scoped changes and registrations spanning multiple commits keep ordinary validation.
- Every edited leaf must change. Require the detector's candidate IDs to be exactly those leaves and the registered groups, including any groups rewritten with identical values. Only geometry and `:svg-viewbox` may change on registered groups. Check the final schema of every modified shape and the local geometry and touched rules. A hidden change to a group link, or registering an unrelated branch, delegates to ordinary validation.
- This proves the validation scope, not that an edit came from a trusted sync producer. The selector does not recompute the geometry. The ordinary change processor can still read the immediate children of every registered group, so a very wide group can be costly even when validation stays local.

### Short sync comparison (2026-12-14)

Append `sync` after the output directory in the mixed-page command and expect two cases. Pick a local direct copy on each imported page. Simulate an out-of-date opacity without marking an override, then use the entire generated redo only if it consists of an opacity setter and a registration. Do not time target selection, the reset or acquisition. This measures syncing the copy, not the preceding edit to the main, a file-wide sync or browser processing.

The isolated run took 1 min 43 s. Both independent comparisons matched the persisted result and both redo formats. The four pairs exceeded 10% with strict validation. Each cell gives ordinary → incremental RPC milliseconds and the saving for that pair.

| Page | Groups recalculated | Shape decodes | Candidate first | Control first |
| --- | ---: | ---: | ---: | ---: |
| S1 | 1 | 15 | 1,410 → 322 (77.2%) | 1,277 → 317 (75.2%) |
| S2 | 0 | 9 | 671 → 178 (73.5%) | 648 → 181 (72.1%) |

S2 registers frames only. S1 registers a group but opacity need not change its bounds. Tests with synthetic local components also cover a moving child, two siblings sharing a parent, and repeated sync without a net group change. The measurements do not establish the speed of a move inside a copy.

## Main edit and copy synchronization

`:incremental-v8` also accepts one opacity setter on a local main's rectangle or text leaf followed by matching setters on its direct copies and one final `:reg-objects`. All edits must target the same page. In a two-commit request the first commit must contain only the main edit. The selector checks that split before deferring `decode-objects`; it never merges the commits. A single commit with the same effects also qualifies. Missing evidence, other splits or additional registrations in a multi-commit save keep the original preload and validators.

`process-touched-change` uses `get-component-shape` with `:allow-main? true` and updates the component's `:modified-at`. Check the page delta before reading additional ancestors into the old `ObjectsMap` cache: an old-only cache entry can otherwise look like another candidate. For this batch only, check `:components` separately with `save-validation-delta/component-touch?`. Require plain maps or loaded pointers under the same ownership and metadata rules as pages. Require the declared live main on this page, the same component keys, shared values for every other component and shared fields on the edited record except `:modified-at`. That optional field can be added or replaced with a `ct/inst?`, the predicate used by the container schema. No referential rule reads this timestamp. The scan is linear in component entries but does not decode their shapes.

The copies must refer to the edited leaf on the certified base. Check their registration against their own paths, not the main's, and check the entire page effect as in v7. If either branch fails, restore the deferred preload before ordinary validation. Fault injection covers a changed name, an invalid timestamp and a damaged copy. In the latter case the ordinary prefix search accepts just the main edit and issues no proof.

### Short main-sync comparison (2026-12-14)

Append `main-sync` to the mixed-page command. Generate the main edit with `generate-update-shapes`, apply it, then call `generate-sync-file-changes` for the component across the whole file. Run `merge-reg-objects` only on the second commit. Keep the entire redo or skip the target. Verification fixes the clock to the same millisecond for both applications to compare the persisted timestamp as well as the page and both redo formats. Timed calls use the normal clock. The runner emits one `:unsupported` row if no complete batch qualifies on a page. This is a selection result, not a timed fallback.

S1 has no same-page pair of eligible leaves. S2 had 24 candidate copy leaves. The selected main text edit updated two copies, registered no groups and decoded 31 shapes. Independent verification passed. Both pairs exceeded 10%: 678 → 219 ms (67.8%, incremental first) and 714 → 223 ms (68.7%, ordinary first). The run took 1 min 32 s including import and selection. The timings cover `update-file-v2`, not generating the sync, acquiring evidence or resetting the endpoints.

The other large page (`:rect-main`, 16,929 objects) had 16 candidate rectangle copies but no eligible complete batch. All seven distinct main edits generated extra `:shadow` setters. Some batches also changed geometry or structure. None was timed under v8.

## Synchronizing nested frame shadows

`:incremental-v9` adds `:shadow` to the leaf setters and admits a specific extra effect in the main-sync batch. The sync can also correct shadows on non-root frames in copies of that component, including nested instance heads with children. Require at least one matching opacity edit on a copy of the edited leaf. For each frame, check the outer component identity, require `:ignore-touched true` and match the shadow against the referenced frame on the certified page and the final value. Include the frame's ancestors in the registration check. The only permitted net changes on that frame are the shadow itself and clearing stale `:token-values` to `{}`. In particular the subtree, swap slot, component links, `:remote-synced` and `:touched` must stay unchanged. Apply the full shape schema, geometry and touched checks. The referential validator does not use shadow values to resolve a copy.

Append `rect-main` to the mixed-page command to run just the previously unsupported page. The first complete file sync generated two opacity setters, six `:shadow` setters on nested heads and one registration spanning six frames. The main edit was a separate commit, for nine setters in all. No groups needed recalculation. Verification matched the independent ordinary result and both persisted redo formats. It decoded 44 shapes. In the isolated comparison (2026-12-14, 1 min 24 s), the two RPC pairs took 913 → 210 ms (77.0%, incremental first) and 889 → 201 ms (77.4%, ordinary first). This does not cover the other batches with path geometry or structural changes.

## Retained fragments during a save

The `restore-file-snapshot` RPC test takes a manual version at revision 1, edits the page and restores it at revision 3. The page has the original fragment ID again. The pre-restore evidence misses, both ordinary validators run, and the next save acquires evidence for revision 4. This does not rely on the random `vern` differing.

Two-connection fault injection exposed a separate problem in v9. A writer that bypasses the file lock and changes a component fragment in place violates the immutable-fragment contract. If that happened after the save loaded the old components but before its first evidence query, ordinary validation could check the old value and publish evidence for the new one. A change after validation but before renewal could also pass, on both ordinary and incremental paths. The tests reproduce all three cases in an isolated database, not in production.

`:incremental-v10` takes the first stamp before applying changes, for single commits as well as multi-commit batches. It requires cold top-level and page pointers. Repeat the query before the decision: any discrepancy or an already loaded input keeps ordinary validation and prevents publication. After persistence, every retained pointer must still have its original row version. A modified pointer must have a fresh ID. A discrepancy here suppresses evidence, not the write. This does not repair a writer that ignores locking or prove that bytes delivered by a faulty loader match the row. The checks still rely on local immutable fragments, stable decoding, the existing pointer layout and short-lived `xmin` values. They are not a durable identity scheme.

The `main-sync` verification on v10 matched the independent result and both redo formats on S2 and `:rect-main` with 31 and 44 shape decodes respectively. No timed pairs were repeated. The v8 and v9 timings above are not v10 measurements.

### Migration controls

Two isolated tests reopen `0031-migrate-stroke-width-token-attr` on a fixture after acquisition. The migration rewrites a legacy stroke token on another page. A normal `app.binfile.common/get-file` persists that change without incrementing `revn` or replacing the certified page pointer. The next `update-file-v2` sees `:stale`, runs both validators and acquires new evidence. If the save itself runs the migration, `::file-migrated` keeps the ordinary checks and no evidence is issued. These controls cover a changed fragment, not a change to migration or validator code without a change to the file.

## Dependency selector

`save-validation-scope/selection` asks the two affected validators for their separate scopes. An empty schema set still checks non-page data; nil selects all pages. `visit-order` follows the actual map traversal, not request order. `obligations` groups the effective attributes per container by reader, irrespective of the operations that produced them. Schema applies to the whole final shape. `:tree` includes old and new membership, orphan, frame and inherited role dependencies; `:context` can invalidate incoming references and variant checks. Normal touched groups and swap slots have different readers. Unknown attributes or readers without an executor require the ordinary path.

`findings` checks the inventory against the control, including the full-file-only token rule. Codes alone cannot detect a new read in `check-shape`, its role dispatch, variant state, media collection or library resolution. Revisit the matrix and invalidate old evidence when those inputs or the UUID-to-shape schema change.

`detect-batch` inspects every replaced page, not only requested IDs. It accumulates both serialized passes (100,000 entries) and candidate comparisons (1,024) across the batch, keeping results keyed by page and object. It reports replaced envelope fields, non-page fields and component fields separately by identity; this can overestimate changes. It never forces a shared cold pointer. Unsupported representations, page or component lifecycle changes and exceeded limits return only a delegation reason. The selector separately bounds the request at 1,024 changes and 32 operations per `:mod-obj`. Non-shared collections without a representation-aware comparison are no longer assumed equal by the shared detector.

`:incremental-scope-v1` uses the same observation window as v10, with separate evidence. A multi-commit request can acquire evidence without deferring the ordinary preload. Only a compatible certificate permits deferral. On an unproven result or an application failure restore that preload once before validation or recovery. Selector bugs must escape the save, not enter prefix selection. Never acquire or renew with collected media, even without a repair: `relink-media` can still change the result. The differential observer can capture the actual `send-notifications` event after commit.

For local effects check the complete final shape against `schema:shape` regardless of type, invoke `check-geometry` for changes to its inputs and distinguish ordinary names from component and variant names. A frame style edit does not require checking its children again. Only verified success replaces both ordinary checks. The original control still diagnoses every failure.

For ordinary structural effects compare the change in parent lists against the change in child backlinks in both directions. A retained edge inherits reciprocity; an ID cannot occur twice. Every changed endpoint must reach the root through ordinary nodes before and after where present. `check-frame` runs on final endpoints. A changed non-frame that passes a different frame ID to its children requires every remaining child to be covered too. A frame itself stops this propagation. Cap paths at 64 nodes, child vectors at 4,096 IDs and structural work at 1,024 distinct nodes. Inspecting sibling IDs is not decoding siblings. A disconnected cycle cannot supply the initial tree certificate; declining a cyclic result does not make the ordinary validator cycle-safe.

The joint stamp binds both selections, present fragments and referential visit order. Only pages in `:scope :pages` inherit the tree fact. A change of either selection requires ordinary validation even with the same union of pages. An unknown schema selection, a missing page, a page outside the schema scope required for preload or a referential page without schema coverage disqualifies this prototype. Publication no longer needs a page ID on the first change.

The two `:map-of` schemas have no minimum size. For changed page fields, verify the UUID key, ID and actual objects container before checking a temporary envelope with an empty objects map. Check the entries separately. For changed token or option fields check the non-page data with the ordinary empty page selection. Never persist a projection. The grid fixture uses `reorder-grid-children`; the token fixture uses `set-tokens-status` and supplies resolved attributes as changes, not a browser token resolver.

Direct and file-wide sync use the same obligations. `:modified-at` alone needs the component schema's `ct/inst?`, not `check-component`. Other changed record inputs, including names, delegate to the control, which runs both component checks in order for selected records. Normal `:touched` changes use `check-valid-touched`; a slot on either side needs the parent and possibly other readers. A main's changed child list, role changes and variant name edits delegate. A single bit from the ordinary traversal identifies scopes that need the variant visit order check below.

One structural case uses the original `check-shape` traversal with its actual file and libraries: an unchanged set of children reordered under a top-level copy directly under the page root. The certificate excludes a main rooted there. Require a flat copy and flat live main on that certified page and budget both before calling the validator. A last-child match can search the entire main. Nested heads can require a failed search followed by another search; deleted components use their own objects. Delegate those structural cases rather than substituting a page lookup. Each page has a fresh reference cache, no partial child index, and shares the pass's variant state.

The scope selector separates `get-local-storage` from the historical link veto. Component-record checks do not take libraries. The permitted edits cannot introduce an external head or change component identity. An unselected page's external copy does not prevent a hit. The control receives the actual resolved libraries, including when a link disappears after resolution. The initial `:incremental-scope-v1` policy vetoed all foreign `:component-file` values on selected pages. The v2 policy below supersedes it.

### Checking the joint selector

Use `save-validation-experiment-test` for the synthetic suite. `check-scope-sequence` starts two independent files, installs fresh observers per request and carries only committed evidence. It compares internal findings and repairs, responses, live fragment counts, extra pages, reloaded data, revisions, media and notification events. A hit must omit the ordinary checks. The corrected two-commit batch, accepted prefix, complete rejection, repair, preexisting damage and media relink each have explicit expectations.

Run `save-validation-extended-screen` as above with `scope-verify` for verification alone or `scope` for verification followed by the two new comparisons. Use a private output directory and the isolated services. Neither mode times the old scenarios again. Each verification compares all selected pages and non-page data by value against a separate strict application, plus the flat redo and the complete revision payload. Unselected, immutable page pointers retain their IDs. Only the reset comparison of a main sync ignores that component's `:modified-at`; verification compares it exactly under a fixed clock.

`scope` selects a native ordinary frame with the most descendants among eligible S1 frames, breaking ties by traversal order. The second case combines that opacity edit with the complete S2 group translation and parent updates in another commit. No warmup rounds. Stabilize derived fields once by applying and resetting the edit. Acquire fresh evidence on every strict reset, check the complete base before reusing it and reject a changed result. Generation, acquisition, reset, comparison and decode counting are outside the timed requests. Keep `:delegated` rows and never time an unverified case.

Read `samples.edn` grouped by `[:page :scenario]`. New cases require `[:verify :both :original :original :both]` in that order. The last row's `:accepted` requires at least 10% off each unrounded whole `:rpc-ms` pair, including selection and renewal. `:by-stage` separates shape decodes in the processor, detector and other selector work; `:inspected` counts both serialized passes, `:records` counts scanned component records and `:child-ids` counts IDs in the lists checked for unique membership. These counters do not measure the same work. The detector still scales with page size even when decoding does not.

### Initial scope v1 outcome on 2026-12-14

**Neither new case met the performance criterion.** The import has no linked libraries, but every selected page contains heads with foreign `:component-file` values. An independent run of the ordinary validator observed `library-exists?` consultations for foreign heads on all three pages. A cold, unresolved reference is not proof of independence. Adding a link can change validation without changing the consumer's page. The historical timings above do not apply to this policy.

| Case | Result | Reason |
| --- | --- | --- |
| Small local fixtures, including mixed types, layout, two-page tokens, ordinary tree changes, flat copy reorder and cross-page sync | `:both` | Scope, dependencies and applicable predicates checked |
| Invalid child link, duplicate slot, changed main child list, variant name or external head | Ordinary validation | Uncovered inverse reader, context change or failed check |
| S1 and S2 historical edits, including groups and direct sync; S2 and rectangle-page main sync (30 cases) | Delegated | External readers on the selected pages |
| S1 frame opacity, 6,122 descendants | Delegated, no timed pair | External readers on S1 |
| Same frame plus the S2 group translation | Delegated, no timed pair | External readers on both pages |

The first `scope` run stopped each case at acquisition without timing it. The updated `scope-verify` run also executed the forward requests without a certificate, compared their persisted results and revision payloads with the independent control and checked the resets. All 32 comparisons passed through ordinary validation with `:reason :external`. None established an incremental hit on the export. No replacement case or additional timing round was run. A different policy for external dependencies would need a separate decision.

### Scope v2: absent libraries

`:incremental-scope-v2` stores the distinct foreign file IDs found in the certified page caches, not shapes, readers or library contents. Each must be absent from the actual `get-resolved-file-libraries` result used during acquisition. Check the set against the next request's resolver before deferring preload and again against the validator's argument. Use `contains?`, not enumeration: `LoadableWeakValueMap` loads values during iteration. A direct or transitive link to one of those files invalidates the proof. An unrelated link does not. The same resolver view governs a save even if a link disappears in storage after resolution. A resolved external dependency still requires ordinary validation.

On the same import v2 verified 29 incremental cases and delegated the three S2 structural cases. Historical cases were not timed. Both new cases passed the 10% threshold in each order:

| Edit | Candidate first, ordinary → candidate | Control first, ordinary → candidate | Serialized entries inspected | Shape decodes |
| --- | ---: | ---: | ---: | ---: |
| S1 frame opacity | 1,315 → 283 ms (78.5%) | 1,294 → 287 ms (77.9%) | 45,758 | 2 in application |
| S1 frame and S2 group | 1,890 → 453 ms (76.0%) | 1,857 → 445 ms (76.0%) | 77,668 | 9 in application, 2 in detection |

A second private import with seven files and 20 links checked both branches without timing. A page of 6,262 objects had two absent dependencies and one unrelated available library: two decodes. A page of 18,476 objects used two available libraries and delegated. Both persisted results matched the strict control. The import used a 540 MiB cumulative text limit for that isolated call only; the standard 500 MiB cap rejected the package.

### Preserving variant visits

S2 had variants unrelated to the three structural edits. On a scope with variants, first prove ordinary paths and reciprocal edges. Then require every added, removed or reparented node to be a leaf on both sides where present. Excluding these leaves, each changed parent's child sequence must stay identical. This preserves the order in which boards update `*checked-variant-component-ids*`. Moving a branch or reordering retained children still delegates. Structural edits also delegate when the referential scope selects component records: `board-on-members-page?` can read page membership even for a board stored in a deleted component.

With that check, `scope-verify` matched the ordinary result and took `:both` in all 32 cases. S2 addition, move and deletion needed 3, 3 and 4 shape decodes respectively. The frame and combined cases still needed 2 and 11. This verification did not collect new timings. The pairs above measure the earlier v2 run, not the cost of structural edits or the frequency of eligible saves.

### Scope v3: active libraries

`:incremental-scope-v3` keeps the v2 absence check and also supports unchanged external inputs for nonstructural edits. During ordinary referential validation, observe `fdata/resolve-file-data` on the request thread. Retain only the ordered triples of owner ID, fragment ID (nil for the main row) and SHA-256 of the bytes returned to the loader. Require one main per resolved foreign ID on the selected pages, each fragment after its owner, no duplicate reads, and at most 64 external rows, all from the database. Do not certify a preloaded library, an incomplete trace or a second load after eviction. The selector never enumerates the lazy library map.

On the next request check membership before deferring preload. If local validation succeeds, repeat the reads in order under `fdata/with-untracked`, using the actual resolver for each main and the bound pointer loader for fragments. Stop at the first differing input, restore any deferred preload and use the ordinary validators without renewing evidence. Do not follow a stale fragment list after its main changes. A link change affecting the scope requires ordinary acquisition. A change in the tree with active dependencies also requires ordinary validation. Read errors follow the RPC's normal failure handling. No library lock, cross-request shape cache or assumption that a library's `revn` identifies its data.

This is a single-writer experiment, not a snapshot across files. Matching the observed reads does not guarantee simultaneous consistency across libraries or cover concurrent reloads under memory pressure. The initial v3 measurements include loading and decoding all observed library blobs; the shape counter only sees individual `transit/decode-str` calls, not all objects inside those blobs. The global Var overrides require isolated runs.

On the second private import, select the unique page with 18,476 objects, three available libraries and two referenced foreign files, both resolved. Take the first ordinary frame, rectangle, text or circle in root traversal without media or the target opacity, and generate the complete opacity edit to `0.376` with `get-edit`. Use `run-case` in `scope` mode as a new case. The selected shape was a frame. Verification matched the ordinary persisted result, with 36,952 serialized entries inspected, one candidate and two individual shape decodes. Both whole-RPC pairs passed: 1,640 → 989 ms (39.7%, candidate first) and 1,676 → 921 ms (45.0%, control first). No other linked case was timed.

The whole-RPC clock included library reads but the first run did not record a separate `:libraries` stage. After fixing the stage binding, untimed verification observed the same two library mains (3,539,294 and 1,421,599 bytes), no external fragments and no load of the third library. Tests cover separate fragment changes, same-revision edits, link changes, a removed component, failed reads and the stage binding. All 32 original cases still matched through `:both` without further timing.

### Scope v3 with fragmented libraries

The preceding linked run called `v3/import-files!` without the destination team's import features. The consumer had fragmented pages by measurement time, but both libraries were still inline. Do not use those timings to estimate saves with fragmented libraries. `save-validation-linked-screen` resolves the team and calls `bfc/import-cfg` with both `:feature-fdata-pointer-map` and `:feature-fdata-objects-map` enabled for the import. Only this known package gets the 540 MiB text limit. The other experiments retain their original import conditions.

```sh
set -eu
umask 077
mkdir -p .ci-logs
out=$(mktemp -d "$PWD/.ci-logs/linked-maps-XXXXXX")
./scripts/run-isolated run --version 18 -- clojure -M:dev -m save-validation-linked-screen \
  "$HOME/workdir/bigfiles/indra.penpot" "$out/run" scope > "$out/log" 2>&1
```

Use `scope-verify` instead of `scope` for verification only. Before any save, read every file without migration. Require the two features, correctly owned page and component pointers, and `ObjectsMap` on every page. The private import passed for 7 files, 20 links, 55 pages and 7 component maps. The independent reads for setup do not supply the RPC with any warmed maps. The test suite also exports and imports a small consumer and library and checks both before saving.

On the same 18,476-object page, the first eligible ordinary frame received the same opacity change. Verification matched the persisted control, including revision data. The candidate confirmed two library mains and four library fragments, inspected 36,952 serialized entries and decoded two individual shapes during application. Neither control nor candidate had to convert the libraries on first use.

| First RPC | Ordinary | Incremental | Gain | Library check inside incremental RPC |
| --- | ---: | ---: | ---: | ---: |
| Incremental | 1,169 ms | 485 ms | 58.5% | 166 ms |
| Ordinary | 1,116 ms | 434 ms | 61.1% | 151 ms |

Both pairs passed the whole-RPC threshold. Import, inspection, acquisition and reset are outside the pairs. Only compare the two arms within each pair: the earlier inline run was a separate experiment, not a controlled estimate of the gain from fragmentation alone.

### Scope v3: skip decoding matching library fragments

A separate diagnostic attributed 93 ms of a 127 ms library check to decoding four fragments (5,137,183 bytes), 23 ms to decoding two mains (156,056 bytes) and less than 3 ms to hashing the six rows. The replay now skips only the fragment decodes. It still reads every row, resolves and decodes each library main normally, and checks the same ordered v3 evidence. No changes to acquisition, storage or the proof format.

`check-fragment` calls the bound loader directly, outside any `PointerMap` dereference. For that call alone, skip `blob/decode` only on the request thread, with no decoder options, for the exact byte array just returned by `fdata/resolve-file-data` and a single matching database read (owner, fragment and SHA-256). The loader result is only a success flag. Nothing stores it in a pointer. This relies on stable decoding within the experiment. Different bytes still go through the decoder. Valid changes restore ordinary validation; read and decode errors follow the RPC failure path. The experiment uses global Var overrides and must not run in a shared server.

Run the linked command above with `fragment-replay` instead of `scope`. The untimed verification still compares against ordinary strict validation and persisted revision data. It requires fragment reads and checks `:library-decodes` against the number of mains. The timed order is `[:verify :both :decoded :decoded :both]` with only the last four requests timed. `:decoded` is the previous incremental path that decodes every fragment, **not** the ordinary RPC. `scope` continues to compare the current candidate with the ordinary RPC.

| First RPC | Previous incremental | Skip matching fragment decodes | Whole-RPC gain | Library check, previous → new |
| --- | ---: | ---: | ---: | ---: |
| New | 349.9 ms | 261.8 ms | 25.2% | 122.7 → 30.4 ms |
| Previous | 349.6 ms | 253.3 ms | 27.6% | 125.4 → 31.1 ms |

Both pairs passed the 10% threshold on the same linked opacity edit. Verification read both mains and all four fragments, decoded only the two mains, and still inspected 36,952 serialized entries with two individual shape decodes. These gains are relative to the incremental control in this run. Do not combine them with percentages from separate runs.

### Streaming page fragments in blob v4

An isolated diagnostic of `persist-file!` on the linked edit measured 142 ms. Across the page and main blobs, `fres/encode` took 78.6 ms (including 0.85 ms of `ObjectsMap` compaction), Zstd took 45.6 ms, and allocating the compression buffer and assembling the final blobs took 4.5 ms. The two `fdata/upsert!` calls took 10.6 ms for the fragment and 1.2 ms for the main row. The page alone contained 43,334,020 Fressian bytes. These timings exclude revision insertion and transaction commit.

`save-validation-encoding` writes Fressian through a 128 KiB buffer into a level 1 Zstd stream. It counts the raw bytes and fills in the standard six-byte v4 header after closing the stream. It retains compressed output, not a full uncompressed page or an output array sized for worst-case compression. The compressed bytes need not match. Tests compare the raw Fressian bytes, check the existing bounded and ordinary readers and force a failed write to check rollback. The hook applies only to pages with `ObjectsMap` in the request thread's persistence stage. It leaves main rows, revision data, other blob versions and transaction boundaries alone.

Use `persist-v4` in the linked command for `[:verify :both :stock-v4 :stock-v4 :both]`. Both arms use the incremental validation and library replay above. `:stock-v4` uses the unmodified v4 encoder. The candidate combines streaming and the compression level change; the paired times do not isolate their individual effects. `:page-ms` is part of `:persist`, not another stage. `:page-bytes` includes the header; `:raw-bytes` counts the Fressian payload. When available, `:allocated-bytes` counts allocations on the request thread around the RPC, not retained heap or native memory. Use `persist-verify` with either screen to check the candidate without timing pairs. All resets use the stock writer.

**Below the latency target, with lower allocation.** Neither whole-RPC pair reached 10%, and persistence stayed above 100 ms. Request-thread allocation fell by about 202 MB per save (35.6%) in both pairs. This is allocation volume, not a measurement of peak memory, collector pauses or throughput. The page grew from 3,839,620 to 4,806,506 bytes (+25.2%) for the same 43,334,020 raw bytes. The `:accepted` flag only scores latency. Keep this mode available separately; the default experiment still uses the stock writer.

| First RPC | Stock → streaming | Gain | Persistence | Page encoding | Thread allocation |
| --- | ---: | ---: | ---: | ---: | ---: |
| Streaming | 299.0 → 272.4 ms | 8.9% | 157.4 → 137.3 ms | 123.7 → 110.8 ms | 568.3 → 366.3 MB |
| Stock | 279.4 → 256.7 ms | 8.1% | 140.0 → 136.9 ms | 119.5 → 112.8 ms | 568.3 → 366.1 MB |

All 32 historical cases passed untimed verification with `:stream` and `:both`. The linked diagnostic wrote one page fragment and the main row, not the other pages. `PointerMap` already avoids rewriting untouched pages here. Neither encoder below avoids processing the whole changed page.

### Separating compression level from buffering

`stream-default` uses the same 128 KiB buffer and passes level 0 to Zstd, as the ordinary v4 writer does. Level 0 selects the library default; it does not turn compression off. Use `stream-default-verify` for untimed checks. A stream and a single compression call can produce different frames at the same level. Compare page size and request-thread allocations as well as the paired RPC times. The persistence screens now record request-thread CPU when available, plus JVM-wide collection count and collection time. Two pairs cannot measure sustained collector pressure, peak memory or tail latency.

### Writing serialized ObjectsMap entries

`objects-v4` uses the same pairing with the stock incremental writer, not the streaming candidate. It keeps the production v4 compressor and level. `objects-verify` checks the new writer without timed pairs. During verification, require the entire page blob to match the ordinary encoder byte for byte before the database write. The normal reader and the independent comparison of the stored result and revision still run.

`save-validation-objects` uses the existing `ObjectsMap` compaction and estimates initial buffer capacity from serialized string lengths, capped at 64 MiB. Its local Fressian handler writes the standard `penpot/objects-map/v2` and `clj/map` tags, preserves key caching and only takes the direct string path for single-block ASCII values of 8–65,536 bytes. An exact Latin-1 round trip of the UTF-8 bytes excludes non-ASCII and malformed surrogate substitutions. Short, chunked and other strings go through Fressian. No shape cache or byte arrays survive the encode.

This experiment depends on Fressian 0.6.8's string codes, the iteration order of Clojure's array and hash maps, and a writer without a footer. Direct writes to the underlying stream bypass the writer's internal checksum and byte counter. Do not reuse this path with a buffered Fressian writer, a footer, or a different wire protocol. The experiment does not change `PointerMap`, `ObjectsMap` or the registered handlers in the application.

### Page sizes across the historical cases

All 32 cases passed through `:both` with each writer. Compare `:page-bytes` by `[:page :scenario]` across the three untimed imports. Each case had the same raw byte count across imports. `:objects` produced identical v4 bytes to the stock encoder on its own input. The other imports can have different IDs, so the size comparison across imports is approximate. Totals count changed page payloads across saves, not unique pages, PostgreSQL disk usage or the size of an export.

| Encoder | Sum of page bytes | Per-case difference from `:objects` |
| --- | ---: | ---: |
| `:objects` | 193,867,746 | Reference |
| `:stream-default` | 194,639,938 | +0.37% to +0.48% |
| `:stream` (level 1) | 225,302,020 | +8.92% to +19.89% |

### Linked v4 comparisons at the default compression level

Each run used a fresh import and its own incremental stock control. Compare within a row, not across runs. The first pair ran the candidate first and the second ran stock first. Both candidates passed independent strict verification on the 18,476-object page. Each wrote 43,334,020 raw bytes before compression. No JVM collections occurred during these eight timed requests.

| Candidate and pair | RPC, stock → candidate | RPC gain | Persistence | Page encoding | Thread CPU | Thread allocation |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `stream-default` 1 | 404.9 → 373.2 ms | 7.8% | 191.7 → 177.1 ms | 166.5 → 152.0 ms | 382.1 → 350.1 ms | 568.5 → 355.2 MB |
| `stream-default` 2 | 368.3 → 340.7 ms | 7.5% | 167.8 → 173.5 ms | 143.1 → 149.4 ms | 347.1 → 322.3 ms | 568.4 → 355.0 MB |
| `objects-v4` 1 | 316.9 → 255.0 ms | 19.5% | 178.1 → 105.6 ms | 146.0 → 74.3 ms | 296.3 → 225.7 ms | 568.3 → 605.8 MB |
| `objects-v4` 2 | 321.9 → 223.1 ms | 30.7% | 191.0 → 95.5 ms | 165.9 → 73.3 ms | 301.4 → 203.8 ms | 568.3 → 605.6 MB |

`stream-default` allocated about 213 MB less per RPC (37.5%) with a page size of 3,854,083 rather than 3,839,764 bytes (+0.37%). It missed the latency threshold. Persistence was slower in the second pair, so the whole-RPC gains cannot be attributed to encoding alone.

`objects-v4` passed the latency threshold in both orders and preserved the 3,837,821-byte blob exactly. The trade-off was about 37 MB more allocation per RPC (+6.6%). Only the second pair reached the separate persistence target of less than 100 ms. These comparisons do not measure a combination of the two writers.

### Combining ObjectsMap and streaming

Run the linked command with `objects-stream` for two pairs against `:stock-v4` or either screen with `objects-stream-verify` for verification only. The candidate sends the optimized `ObjectsMap` output directly to the 128 KiB block buffer and a default-level Zstd stream. It needs neither the initial capacity estimate nor a full uncompressed page array. Fressian tags and direct string bytes go to the same output stream; buffering happens below both, never between them.

During verification require identical bytes to `stream-default`, which uses the ordinary Fressian writer with the same streaming compressor. This is not an assertion of compressed byte identity with the single-call stock writer. Compare the reloaded result and both revision representations against the independent ordinary control as before. All 32 historical cases passed these checks through `:both` with `:objects-stream` and no timed pairs. A separate test starts four encoders together on distinct mixed-string pages spanning multiple blocks and checks each result against its own reference. Only the encoder runs concurrently; the RPC instrumentation still uses global Var overrides.

| First RPC | RPC, stock → combined | RPC gain | Persistence | Page encoding | Thread CPU | Thread allocation |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Combined | 257.8 → 218.4 ms | 15.3% | 135.9 → 93.9 ms | 112.9 → 71.3 ms | 238.8 → 197.2 ms | 568.5 → 440.1 MB |
| Stock | 253.8 → 214.7 ms | 15.4% | 132.7 → 95.4 ms | 110.6 → 72.5 ms | 235.7 → 196.0 ms | 568.4 → 439.9 MB |

Both linked pairs passed the 10% RPC threshold and stayed below 100 ms in persistence. The combined writer reduced thread allocation by 22.6% and CPU by 16.8–17.4%. The 43,334,020-byte raw page occupied 3,854,961 instead of 3,840,840 bytes (+0.37%). There were no JVM collections in these four RPCs. Unlike `stream-default` alone, the combined path still allocates temporary byte arrays and strings for the ASCII check. The pairs do not establish a throughput gain under concurrent saves.

#### Four concurrent encodes, not four RPCs

A separate diagnostic captured the combined page bytes in memory during `objects-stream-verify`. After restoring the global overrides, decode the page four times before each batch, give each copy a distinct name and confirm each has 18,476 objects. Start four workers together and measure from release until the last encoder returns. Sum worker CPU and allocations. Use `blob/encode` with version 4 for stock and `encode-combined` for the candidate. After each batch, decode all outputs with `blob/decode` and compare both the serialized `ObjectsMap` entries and all other page fields. All 16 results matched.

| First batch | Wall time, stock → combined | Gain | Total worker CPU | Total worker allocation |
| --- | ---: | ---: | ---: | ---: |
| Combined | 147.7 → 101.8 ms | 31.1% | 569.2 → 390.9 ms | 928.5 → 412.1 MB |
| Stock | 165.9 → 99.3 ms | 40.1% | 555.2 → 391.1 ms | 928.5 → 412.1 MB |

Allocation fell 55.6% for encoding alone. The JVM reported one collection taking 24 ms during the second stock batch and none in the other three batches. The first pair also improved without a collection. These are short batches on independent copies of the same page. They do not measure sustained collection pressure, peak memory, database writes, row locks or concurrent RPC throughput.

## Integrated writer: series A

On 2026-12-14, `save-validation-product` compared the registered `update-file-v2` method with and without `:file-page-encoding-v4`. Both arms ran `:file-validation` and `:file-schema-validation` with no soft checks, incremental validation, automatic snapshots, `file-catch-up` or `redis-cache`. Unlike the linked `objects-stream` experiment, neither arm used experimental encoding hooks or reused validation results. Do not add the gains from these two comparisons.

The command below defines one series, not a CI check. Use a dedicated JVM on a quiet machine. The sequential persistence timer temporarily rebinds `persist-file!`. Keep the log, source signatures, runtime manifest and samples private. Never repeat a case to improve a result or fill a gap. A wrong route, failed reset or missing observation invalidates the series.

```sh
set -eu
umask 077
mkdir -p .ci-logs
out=$(mktemp -d "$PWD/.ci-logs/product-save-XXXXXX")
./scripts/run-isolated run --version 18 -- clojure -M:dev -m save-validation-product \
  - - "$out/run" writer >"$out/log" 2>&1
```

The generator uses seed 1201, one root and blocks of one frame and up to 127 rectangles. Every fourth generated name includes Unicode; the others use ASCII. The editor helper produces one `:mod-obj` setting one leaf's `:opacity` from 1 to 0.65. Each save starts from a fresh file with the same logical data, `fdata/pointer-map`, `fdata/objects-map`, local `db` storage and v4 pages. The harness restores the real feature resolver, checks the stored base without migration and verifies both arms and their ordinary undo saves before timing. It checks independent reads of the data, revision, flat and grouped redo and restored base for every observation.

One JVM ran the three sizes in ascending order with no warm-up: Java 27.0.1.1+4, Clojure 1.12.7, 16 processors, 15.16 GiB maximum heap, G1, Fressian 0.6.8, zstd-jni 1.5.7-28 and isolated PostgreSQL 18.7. No RPC concurrency limiter was installed in this system. All 12 observations passed. Outside the timer, registry deltas showed one library resolution, change application and pass of each strict validator per save. The streamed page count rose by one for each writer save and zero for controls and resets.

Each pair shows **control → writer** regardless of which ran first. RPC time includes commit and callbacks, not HTTP. Persistence includes the page encoder. Only the writer has a separate encoder metric; ordinary page time and time holding the lock apart from waiting were unavailable. Single commits did not call `decode-objects`. No detector or evidence check ran. CPU and allocations cover the calling thread only. Gains use unrounded values.

| Objects | First RPC | RPC (ms) | RPC gain | Persistence (ms) | Writer page (ms) | CPU (ms) | Allocation (MB) |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 32 | Writer | 12.87 → 15.14 | −17.66% | 3.63 → 4.95 | 1.07 | 9.02 → 10.90 | 2.70 → 2.92 |
| 32 | Control | 12.51 → 12.71 | −1.59% | 2.49 → 2.37 | 0.66 | 8.37 → 10.43 | 2.61 → 2.91 |
| 1,024 | Writer | 36.33 → 33.90 | 6.69% | 7.38 → 5.60 | 2.77 | 32.28 → 31.25 | 59.70 → 56.60 |
| 1,024 | Control | 35.01 → 33.59 | 4.03% | 7.99 → 5.20 | 2.49 | 31.05 → 30.42 | 59.86 → 56.60 |
| 16,384 | Writer | 386.52 → 376.16 | 2.68% | 60.37 → 49.53 | 36.83 | 373.23 → 363.55 | 947.26 → 887.89 |
| 16,384 | Control | 390.40 → 375.78 | 3.75% | 60.46 → 47.23 | 33.36 | 375.76 → 350.58 | 947.26 → 887.89 |

Validation stage counters have whole-millisecond resolution. Library resolution recorded zero milliseconds throughout. The only JVM collection took 11 ms during the last writer RPC. Raw bytes exclude the six-byte header; compressed page bytes include it. Total bytes count the main blob, edited page, revision payload and flat changes, not PostgreSQL overhead.

| Objects | First RPC | Apply (ms) | Referential (ms) | Schema (ms) | Raw bytes | Page bytes | Total bytes |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 32 | Writer | 0 → 1 | 1 → 1 | 0 → 0 | 32,720 | 2,540 → 2,542 | 3,288 → 3,290 |
| 32 | Control | 1 → 0 | 0 → 3 | 0 → 0 | 32,720 | 2,540 → 2,542 | 3,288 → 3,290 |
| 1,024 | Writer | 2 → 2 | 15 → 16 | 5 → 5 | 1,042,345 | 60,024 → 60,012 | 60,770 → 60,760 |
| 1,024 | Control | 2 → 2 | 14 → 15 | 4 → 5 | 1,042,345 | 60,024 → 60,012 | 60,771 → 60,760 |
| 16,384 | Writer | 25 → 25 | 211 → 210 | 85 → 86 | 16,675,934 | 921,040 → 929,883 | 921,787 → 930,631 |
| 16,384 | Control | 27 → 24 | 212 → 228 | 85 → 71 | 16,675,934 | 921,040 → 929,883 | 921,788 → 930,630 |

**Decision after series A:** enable `:file-page-encoding-v4` by default, independently of incremental validation, which stays off. On the largest page the calling thread allocated 59.4 MB less per save (6.3%) in both orders. Persistence fell by 18.0% and 21.9%, and page size grew by 0.96%. Both writers already took less than 100 ms to persist this synthetic page. The two strict checks took much longer than persistence.

**Small-page cost:** on 32 objects both RPCs slowed down. CPU rose by 20.9% and 24.7% (1.89 and 2.06 ms), and allocation by 8.0% and 11.5% (0.22 and 0.30 MB). Both exceed the 5% review threshold. We accept this cost for the larger absolute allocation savings on big pages and will revisit small pages separately. Instances can restore the ordinary writer with `disable-file-page-encoding-v4`.

No size met the 10% RPC latency target. This target does not disqualify individual resource savings. Measure the combined save path directly rather than adding gains across experiments. `save-validation-experiment/with-system` explicitly selects the ordinary writer for the historical control regardless of product defaults. Two pairs do not establish production latency, sustained GC pressure, peak memory, throughput or database durability.

## ObjectsMap writer baseline

`save-validation-objects-baseline` measures the integrated v4 writer, not the ordinary writer used as `:control` in series A. It separately measures `get-data`, v4 page encoding, direct `write-entry` calls and registered `update-file-v2` saves with one or several opacity changes. The micro fixtures use synthetic Transit maps, not full Penpot shapes; the RPC uses full shapes. The RPC does not measure additions, removals or the long-string case. Those cases run only in the compact and page stages.

Use a dedicated quiet JVM and private output. Each run has two warmups and eight samples per cell. The comparator requires four non-overlapping runs in order baseline, candidate, candidate, baseline; match sample positions and report both pairs and their dispersion. Fix the protocol before comparing candidates. The recorded criterion requires a median allocation improvement of at least 5% on a page scenario with at least 12 positive pairs, and reviews a median regression over 5% with at least six pairs worse than 5% in any measured scenario for time, CPU, allocation or compressed size. Missing allocation data is insufficient. The comparator reports the measurements; apply the criterion separately and do not change it after seeing results.

```sh
set -eu
umask 077
mkdir -p .ci-logs/objects-map
./scripts/run-isolated run --version 18 -- clojure -M:dev -m save-validation-objects-baseline \
  ../.ci-logs/objects-map/run0 baseline 0 >.ci-logs/objects-map/run0.log 2>&1
```

For the remaining runs use fresh paths and the same command with `run1 candidate 1`, `run2 candidate 2` and `run3 baseline 3`, in that order, with the corresponding product code and without overlapping runs. `completed.edn` exists only after a complete run. Compare with `(cd backend && clojure -M:dev -m save-validation-objects-baseline compare ../.ci-logs/objects-map/run0 ../.ci-logs/objects-map/run1 ../.ci-logs/objects-map/run2 ../.ci-logs/objects-map/run3)`. Keep the full manifest, samples and logs private.

The 2026-12-16 baseline completed with Java 27.0.1.1, Clojure 1.12.7, Fressian 0.6.8, zstd-jni 1.5.7-28 and isolated PostgreSQL 18.7, on a JVM reporting 16 processors and a 15.16 GiB heap limit. It ran without an RPC concurrency limiter. Every RPC used the integrated writer and both strict validators; no incremental validation, `file-catch-up` or automatic snapshots were enabled. The initial timed-out attempt and a second run overlapping local checks are not part of these results.

| Scenario | Median time, ms | Median calling-thread allocation |
| --- | ---: | ---: |
| Compact, 32 objects, one change | 0.054 | 34,496 bytes |
| Compact, 1,024 objects, one change | 0.023 | 34,224 bytes |
| Compact, 16,384 objects, one change | 0.106 | 34,344 bytes |
| Compact, 16,384 objects, four changes | 0.094 | 131,496 bytes |
| Encode page, 16,384 synthetic entries, one change | 7.643 | 8,076,264 bytes |
| RPC, 16,384 shapes, one change | 394.828 | 887,891,608 bytes |
| RPC, 16,384 shapes, several changes | 384.020 | 888,269,152 bytes |

Each median uses eight measurements from one JVM. Compaction is included in page encoding, and page encoding is included in RPC persistence; these timings cannot be added. Allocations are volume on the calling thread, not retained or peak memory. These observations suggest that removing compaction alone may have limited value for the tested one-change case, but do not establish an optimization gain or a production result.

### Reusable ASCII buffer candidate

On 2026-12-16 a candidate checked each eligible string for ASCII, then copied it through a 4 KiB buffer local to the writer. It preserved the ordinary fallback and the Fressian output in focused tests. The four complete baseline, candidate, candidate and baseline runs used the protocol above. Each comparison below is the median of 16 paired percentage differences; a negative gain means more work or time in the candidate.

| Scenario | Page or RPC time gain | Calling-thread CPU gain | Calling-thread allocation gain |
| --- | ---: | ---: | ---: |
| Page, 1,024 entries, one change | −195.9% | −194.9% | 33.6% |
| Page, 16,384 entries, one change | −267.0% | −265.5% | 62.1% |
| RPC, 1,024 shapes, one change | −39.7% | −46.9% | −14.7% |
| RPC, 16,384 shapes, one change | −57.7% | −62.3% | −15.0% |

All 16 pairs in each listed row showed time and CPU regressions above 5%. The page allocation saving did not translate into an RPC allocation saving. The ASCII microbenchmark called the candidate's compatibility arity, which allocated a fresh buffer per call rather than reusing the page writer's buffer, so it cannot represent the production reuse path. The page and RPC measurements exercised the actual writer.

**Decision:** discard this candidate and retain the existing page writer. It fails the preregistered regression criterion despite reducing allocations during isolated page encoding. The result does not rule out a different implementation; a new candidate needs its own equivalence checks and the same controlled comparison. These synthetic, isolated runs do not establish production latency or sustained throughput.

### Compaction assessment

`ObjectsMap` stores encoded Transit strings in `data` and decoded or pending values in `cache`. `assoc` returns a new map with `nil` in `data` for the changed key and its new value in `cache`; `dissoc` removes the key from both. A lookup of a cold value decodes its string and caches the result. On the JVM, `compact` locks the map, walks `data`, encodes each `nil` entry from `cache`, then replaces `data` and clears `modified` on the same instance. If encoding fails before the update callback, the old `data` and `modified` remain. The cache retains its decoded values. An unchanged map skips the walk.

`get-data` invokes that compaction. The Transit handler, ordinary Fressian handler and specialized page writer all use it; the thumbnail path also reads its encoded entries. The specialized writer preserves the compacted map's iteration order and Fressian key cache. A thread-bound Fressian writer lookup uses the ordinary writer instead. Encoding an entry on the fly rather than calling `get-data` would need to account for the same strings, order, state changes and error timing; simply writing the pending `nil` would lose the edited value.

Evidence acquisition and publication also rely on the compacted state. After pointer persistence and main-file encoding, `attempt/observe-encoding` requires the validated data and written pointers by identity and `delta/compacted-entries-match?` compares each candidate's Transit string with the validated value. Only then can `prepare-publication` produce a callback for the owning transaction's `db/after-commit`. If pending entries remain `nil`, the check does not approve those candidates. A different writer would need to establish the same persisted representation and preserve the existing publication and rollback contract; bypassing compaction is not itself proof.

The repeated baseline on 2026-12-16 measured median compaction of 0.088 ms for one pending change, 0.090 ms for four and 0.197 ms for a long string on 16,384 synthetic entries, eight samples each. The earlier baseline measured 0.106 ms for one pending change against 7.643 ms for complete page encoding on separate fixtures. These are stage-level observations from one machine, not a direct paired saving or a production estimate.

**Decision:** do not build a compaction-skipping prototype for these workloads. The measured cost does not justify changing state and evidence semantics. Keep `get-data` and its existing callers unchanged; skip the plan's conditional integration task. This does not rule out investigating a different workload with many pending changes or different data.

### Outcome

The investigation adds a reproducible benchmark and records the two decisions above; it does not change the production writer, `ObjectsMap`, Transit, v4 or the frontend. The baseline and paired candidate runs verified their samples, including stored results and strict RPC validation, but cover synthetic workloads and a single-writer isolated environment. The ASCII candidate passed focused equivalence tests before its removal; the restored writer and evidence paths passed focused tests afterward. The experimental reference suite includes the new benchmark tests.

There is no new production performance improvement to deploy or enable from this investigation. Retain the benchmark only if its maintenance cost is acceptable. If future profiling identifies a costly workload or a different candidate, compare it against the integrated writer using a fresh controlled series rather than extrapolating these results.
