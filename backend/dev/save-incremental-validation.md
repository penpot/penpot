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
