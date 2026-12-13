# Incremental validation of `update-file-v2`: control and dependency matrix

This is a development experiment, not a new save path. The control is the current strict save in `app.rpc.commands.files-update`, **not** full-file validation. The question is which checks could change their answer after applying the whole batch to a previously checked server state. An unchanged result is not proof of a healthy base.

## What must stay equivalent

- Run the real `process-changes` once per attempt, including touched changes and media collection, then `d/without-nils`. Preserve the order of the submitted changes. A later commit can fix an earlier one. Neither request IDs nor a net difference replace the change history.
- On the first complete attempt, require evidence for the exact prior scope of **both** checks, including rules, features, dependencies and absences. A previous schema check alone cannot establish referential validity. Neither a client revision nor a pointer ID proves this. The [D evidence](save-validation-experiment.md#evidence-and-failure-behavior) is short-lived and specific to the isolated system. It is not a concurrency or storage guarantee.
- Require a complete account of the actual effects, including absent keys, other pages, page fields outside `:objects` and non-page data. A change to a target can invalidate readers that were not written. Check old and new dependencies. Unknown rules, representations, writers or effects require the ordinary path.
- Only a proven success may replace a check. On doubt or a local violation, use the ordinary validators on the same result, referential first. Do not combine speculative errors with ordinary ones. Preserve error order, repetitions, `:shape` and `:args` for repair; the rejection response exposes fewer fields. Propagate infrastructure failures.
- Keep `decode-objects` for multiple commits under schema validation, `preexisting-damage?`, `repair-before-edit`, `apply-prefix`, pointer tracking and media resets unchanged. After repairing the base, reapply the edit, check fixes plus edits and run the **full** schema check. Never reuse a first-attempt decision on a retry.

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

S6 encodes each post-edit validator fixture once. Each variant decodes it independently for the findings, strict exception, schema and optional repair observations. `independent-validator-observations-start-with-cold-objects` checks that earlier walks have not populated the next `ObjectsMap`. Compare successful schema results by value, including the type and all three fields of `TokensLib`, whose instances otherwise compare by identity. This isolation is for differential tests only; a real RPC still shares data between its stages.

The negative controls distinguish missing data from altered diagnostics: `comparator-detects-an-omitted-plugin-write-despite-identical-validation` changes only the applied writes, `comparator-detects-altered-repair-arguments` changes only the findings, and `comparator-detects-an-altered-stored-shape-despite-an-identical-response` changes only the read-back state. An equal response or equal error count is insufficient.

## Detecting the net effect without materializing the page

`save-validation-delta/detect` takes the two `:data` maps around `apply-redo-changes` in **one** server attempt and a page ID. It returns either `:mode :delta` with `:added` and `:removed` ID sets, `:modified` mapping IDs to changed attribute keys, `:inspected` and `:candidates`, or `:mode :full` with a reason and **no partial result**. A candidate can turn out to be unchanged. A delta is not permission to accept an edit. It says nothing about media collected during the edit, transient writes, the prior validity of the base, or the rules that depend on a change.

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
