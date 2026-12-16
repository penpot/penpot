# Components, variants and file integrity

Start at `app.common.types.component`, `app.common.types.container`, `app.common.logic.libraries` and `app.common.logic.variants`. Referential validation and repair live in `app.common.files.validate` and `app.common.files.repair`.

## Model and synchronization

- A shape can simultaneously be a main instance, a copy or an instance root. Main instances carry `:main-instance` and `:component-id`; copies carry `:shape-ref`; roots carry `:component-root` and component identity. Nested instances make these roles overlap.
- `app.common.types.shape/schema:shape` requires both `:component-id` and `:component-file` to be absent or both to be UUIDs; stored `nil` is invalid. This structural check also covers complete `:add-obj` payloads. `schema:shape-generic-attrs` permits partial attrs. A `:set` operation with `nil` removes the key; file schema validation checks the resulting shape, not each operation. Referential validation separately checks what the two UUIDs point to.
- `:shape-ref` chains can cross files. `find-ref-shape` and `get-ref-chain-until-target-ref` follow them; the nearest component head and the outermost instance root are not interchangeable.
- `:touched` stores override groups from `sync-attrs`. `set-shape-attr` marks copies through `set-touched-group`, subject to ignore flags; `:position-data` is derived and never touched. Geometry and content-path comparisons use approximate equality, but width and height are excluded from the `is-geometry?` branch.
- Main shapes can acquire touched flags through cloning. `add-touched-from-ref-chain` can propagate upstream flags during variant switch, so a locally untouched shape can still act touched. `make-component-instance` cleans attrs including `:touched`, `:variant-id` and `:variant-name`; duplicating a component master does not have identical clean-copy semantics. Identify the creation path before diagnosing touched.
- Library sync compares exactly first, then tolerates drift in `:x`, `:y`, `:width`, `:height`, `:selrect`, `:points`, path/bool `:content` and numeric fields in text `:position-data`. Other fields remain exact. Unlike `gsh/close-attrs?`, sync checks point counts and uses a length-aware position-data comparator that checks nonnumeric fields exactly; see `mem:common/geometry` for comparator limits.
- Swap slots are touched groups `swap-slot-<uuid>` on swapped copy sub-heads. Sync matches those by slot; other children match by `shape-ref`, not index. Child order converges through async sync. `:mov-objects` and `:reorder-children` guard copy structure unless a sync or swap sets `allow-altering-copies`; new structural changes need the same guard.
- Deleting inside a component main propagates to referencing copies transitively across pages to prevent dangling refs. `generate-delete-shapes` skips propagation for the main root itself and for `allow-altering-copies` flows. Adding a shape to a copy parent clears its `:remote-synced` unless `ignore-touched`.
- A structural edit inside a component main (swap, relocate, group, board from selection) syncs that main's copies in the same change set: `generate-main-propagation` runs the component sync on the post-edit data and climbs through mains that contain those copies (capped at 8 levels). A copy left stale fails validation: `:missing-slot` on copy sub-heads after a move, group or new board, `:component-id-mismatch` after a swap. Frontend `workspace.main-propagation/propagate-main-changes` wraps it for `component-swap`, `dwsh/relocate-shapes`, `dwsh/create-artboard-from-shapes`, `dwtr/move-shapes-to-frame` and `dwg/group-shapes`. It returns the ids to lay out and a follow-up that takes the admitted commit to schedule layout and thumbnails for other pages; the watcher's later sync finds nothing to change. `tho/swap-component-` exercises the common generator in tests. Mask, ungroup, bool and grid-cell boards do not propagate yet.

## Variants and swap

- A variant container is a frame with `:is-variant-container`; its variant masters refer to it via `:variant-id` and have `:variant-name`. Component rows carry `:variant-properties`. `is-variant?` applies to rows and shapes. Moving a shape into a variant container can convert it into a variant and duplicate the component, not merely reparent it.
- Frontend `component-swap` re-reads the shape from live page objects: sibling swaps or layout can move it, and a missing shape is a no-op. Variant switch uses `keep-touched?` for eligible overrides; `component-multi-swap` intentionally passes false.
- `generate-component-swap` makes the replacement; `generate-keep-touched` walks old children, incorporates ref-chain touched groups and finds corresponding target shapes. `update-attrs-on-switch` compares the old copy, fresh target and origin master. Preserve guards for differing masters, shape types, auto text and composite geometry, including fixed-layout and path cases; do not assume roots have identical positions.

## Referential integrity and repair

- Referential and semantic validation in `app.common.files.validate` runs for files with `"components/v2"`. Full `validate-file` visits page roots, orphan shapes and component records, and checks that a present tokens library has a `:tokens-status`. Incremental `validate-file-affected` checks affected pages and components but omits that token check. `validate-file!` raises `:validation` / `:referential-integrity` with details. `update-file` uses change-scoped validation; schema validation is separate in `mem:common/changes`.
- Import decodes and relinks before migrations, then checks the migrated file schema. `legacy-5` supplies the local file ID for old page shapes with a `:component-id` and no `:component-file` value; do not infer local ownership for other incomplete links.
- On the JVM `get-affected-order` reports actual referential visits in map order, not redo order. Use only bounded indexes already available to the caller. It skips the component index for an empty selection; ordinary validation still reads it. Never force a cold component index to construct a key.
- `valid-local-checks?` runs supplied checks in one isolated pass, with variant state shared across pages and a fresh reference cache per page. Only `:subtree` recurses and requires prior proof of top-level context and bounded reads. `validate-shape` builds a page-wide index and descends; do not use it as a local predicate. A local failure calls for ordinary validation, not repair from speculative findings.
- Review `affected-rules`, the inventories in `common-tests.files.validate-test` and indirect readers whenever a rule, reader input, handler, schema or selection changes. Bump `:version` for any change to the proof. Error codes alone cannot detect a new dependency. Unlisted attributes have no proof; every modified shape still needs its whole schema.
- A page whose root is missing or not a valid root frame reports only `:root-not-found`, because the rest of the page checks need the root. `repair-error :root-not-found` adds the root that `ctp/make-root-shape` builds from the page's objects.
- `repair-file` produces redo changes that callers must apply or persist. Within each pass, a repair is built on the data left by the previous repairs, though each error carries the original `:shape` from validation. `repair-file-until-valid` stops on no errors, unchanged data, a stable error fingerprint without `:shape`, or its iteration limit. Check the fingerprint before another pass; backend `PointerMap` equality is pointer identity.
- For `:ref-shape-not-found`, repair can restore a local component's `:main-instance-id` when the recorded main is missing but its matching main exists on the recorded page. Otherwise it tries a near-main reassignment or detaches the copy subtree.
- `:missing-slot` is a real swap only when the copy sub-head's `:shape-ref` is no longer a child of the near main parent. A sibling at a different position is a reorder, not a swap; assigning a slot blocks normal sync. `find-near-match` is a repair heuristic, not a positional validity rule. Migration 0019 uses the same membership rule; see `mem:common/file-migrations`.

## Diagnosis and tests

- For fixture mutations and swap helpers see `mem:common/testing` and `common/test/common_tests/logic/variants_switch_test.cljc`. `thf/dump-file` prints shape trees.
- To inspect recent changes in a live workspace, examine `[:workspace-undo :items]`, including each item's `:tags`, `:redo-changes` and `:operations` for `:mod-obj`. See `mem:frontend/cljs-repl` for runtime selection and temporary instrumentation. Restore patched vars and remove source traces after debugging.
- To trace `update-attrs-on-switch` during a UI swap, save the original var, wrap it to capture current, previous and origin shapes, then restore it:

```clojure
(def orig (deref #'app.common.logic.libraries/update-attrs-on-switch))
(def trace-buf (atom []))
(set! app.common.logic.libraries/update-attrs-on-switch
      (fn [& args]
        (swap! trace-buf conj
               (let [[_ curr prev _ _ origin _] args]
                 {:curr (select-keys curr [:name :x :y :selrect :points :touched])
                  :prev (select-keys prev [:name :x :y :selrect :points :touched])
                  :origin-ref (select-keys origin [:id :name :x :y :width :height :selrect])}))
        (apply orig args)))
;; Trigger the UI action and inspect @trace-buf.
(set! app.common.logic.libraries/update-attrs-on-switch orig)
```
