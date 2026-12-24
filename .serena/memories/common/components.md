# Components, variants and file integrity

Start at `app.common.types.component`, `app.common.types.container`, `app.common.logic.libraries` and `app.common.logic.variants`. Referential validation and repair live in `app.common.files.validate` and `app.common.files.repair`.

## Model and synchronization

- A shape can simultaneously be a main instance, a copy or an instance root. Main instances carry `:main-instance` and `:component-id`; copies carry `:shape-ref`; roots carry `:component-root` and component identity. Nested instances make these roles overlap.
- `:shape-ref` chains can cross files. `find-ref-shape` and `get-ref-chain-until-target-ref` follow them; the nearest component head and the outermost instance root are not interchangeable.
- `:touched` stores override groups from `sync-attrs`. `set-shape-attr` marks copies through `set-touched-group`, subject to ignore flags; `:position-data` is derived and never touched. Geometry and content-path comparisons use approximate equality, but width and height are excluded from the `is-geometry?` branch.
- Main shapes can acquire touched flags through cloning. `add-touched-from-ref-chain` can propagate upstream flags during variant switch, so a locally untouched shape can still act touched. `make-component-instance` cleans attrs including `:touched`, `:variant-id` and `:variant-name`; duplicating a component master does not have identical clean-copy semantics. Identify the creation path before diagnosing touched.

### Overrides written by a newer version

`ctk/newer-touched-groups` lists the groups only newer versions write (`:swap-group`, `:flip-group` and the per-style text groups). A newer swap keeps `:shape-ref` at the shape it replaces instead of the swapped-in component's root. This version can't sync such a copy without losing overrides, so `ctn/newer-copy?` (the copy or a shape inside it has one of the groups) guards:
- `generate-sync-shape-direct` (sync and reset) and `generate-sync-shape-inverse` (update main): no changes, except that a sync makes the copy follow its main where it would be invalid (`generate-sync-newer-copy`): nested heads the main swapped or detached, and shapes it no longer has, with the swaps of this version that replaced them. A newer swap does the same with the main of its own component, though its `:shape-ref` isn't there. Otherwise `:component-id-mismatch`, `:ref-shape-is-not-head` or `:ref-shape-not-found` would block every save of the page;
- the frontend events for reset, update main, swap, variant switch and detach: a warning toast. Resetting a swap of this version also resets the copy around it, so it checks that copy too (`ctn/resets-newer-copy?`). The variant switch also warns when the newer overrides come from an outer main (`ctf/inherits-newer-overrides?`), as `generate-keep-touched` can't carry them over;
- `sync-file`: the library isn't marked as synced when `cll/has-newer-copies?`;
- validation: no `:component-id-mismatch` on `ctk/newer-swap?` shapes, and no `:missing-slot` inside a newer copy, whose shapes can stay behind their main.
A newer version has no `:text-content-structure`: it marks added paragraphs and runs as `:text-content-text`, which doesn't make a newer copy. A sync and a variant switch check `text-fits?` before they merge the texts with `txt/copy-text-keys`, which drops the text that has no place in the main's nodes.
Accepted limit: a copy resized by a newer version has only `:geometry-group` on its root and nothing on the shapes that followed the resize, so a sync here puts those back to the main's geometry. The next sync in the newer version restores them.
A new action that rewrites a copy's references or overrides needs the same guard.

Copying a newer swap out of its copy is allowed: `ctf/get-advanced-refs` points the copied head at the root of its own component and drops `:swap-group`. A newer swap inside the copied head keeps the group and follows the shape it replaces.

This version still writes swaps and text overrides in its own form, also in files that a newer version converted. So `upsert-migrations!` in `app.features.file-migrations` leaves the newer conversion (`0045-convert-component-overrides`) as not applied on every save, and a newer version runs it again. The id must match the one the newer version uses, and that migration must be safe to run on a converted file.

- Accepted rollback limit: a copy with `:geometry-group` (for example, its own rotation) but no `:flip-group` can still await a flip from its main. If this version saves that file, even for an unrelated edit, the newer conversion can mistake the pending difference for a flip override. The copy then keeps its previous flip when it syncs. A read that does not persist the file leaves the migration record intact.
- An open tab from the newer version can send `:validate-shapes` with its save. `update-file` accepts it at the request boundary in both `:changes` and `:changes-with-metadata` and discards it before applying, storing or broadcasting changes. The server still validates the resulting file, and the marker does not change commit boundaries or rejection behavior.
- Library sync compares exactly first, then tolerates drift in `:x`, `:y`, `:width`, `:height`, `:selrect`, `:points`, path/bool `:content` and numeric fields in text `:position-data`. Other fields remain exact. Unlike `gsh/close-attrs?`, sync checks point counts and uses a length-aware position-data comparator that checks nonnumeric fields exactly; see `mem:common/geometry` for comparator limits.
- Swap slots are touched groups `swap-slot-<uuid>` on swapped copy sub-heads. Sync matches those by slot; other children match by `shape-ref`, not index. Child order converges through async sync. `:mov-objects` and `:reorder-children` guard copy structure unless a sync or swap sets `allow-altering-copies`; new structural changes need the same guard.
- Deleting inside a component main propagates to referencing copies transitively across pages to prevent dangling refs. `generate-delete-shapes` skips propagation for the main root itself and for `allow-altering-copies` flows. Adding a shape to a copy parent clears its `:remote-synced` unless `ignore-touched`.
- A structural edit inside a component main (swap, relocate, group, board from selection) syncs that main's copies in the same change set: `generate-main-propagation` runs the component sync on the post-edit data and climbs through mains that contain those copies (capped at 8 levels). A copy left stale fails validation: `:missing-slot` on copy sub-heads after a move, group or new board, `:component-id-mismatch` after a swap. Frontend `workspace.main-propagation/propagate-main-changes` wraps it for `component-swap`, `dwsh/relocate-shapes`, `dwsh/create-artboard-from-shapes`, `dwtr/move-shapes-to-frame` and `dwg/group-shapes`, and returns the ids to lay out plus the layout and thumbnail events for other pages, because the watcher's later sync finds nothing to change. `tho/swap-component-` calls the function in tests. Mask, ungroup, bool and grid-cell boards do not propagate yet.

## Variants and swap

- A variant container is a frame with `:is-variant-container`; its variant masters refer to it via `:variant-id` and have `:variant-name`. Component rows carry `:variant-properties`. `is-variant?` applies to rows and shapes. Moving a shape into a variant container can convert it into a variant and duplicate the component, not merely reparent it.
- Frontend `component-swap` re-reads the shape from live page objects: sibling swaps or layout can move it, and a missing shape is a no-op. Variant switch uses `keep-touched?` for eligible overrides; `component-multi-swap` intentionally passes false.
- `generate-component-swap` makes the replacement; `generate-keep-touched` walks old children, incorporates ref-chain touched groups and finds corresponding target shapes. `update-attrs-on-switch` compares the old copy, fresh target and origin master. Preserve guards for differing masters, shape types, auto text and composite geometry, including fixed-layout and path cases; do not assume roots have identical positions.

## Referential integrity and repair

- Referential and semantic validation in `app.common.files.validate` runs for files with `"components/v2"`. Full `validate-file` visits page roots, orphan shapes and component records, and checks that a present tokens library has a `:tokens-status`. Incremental `validate-file-affected` checks affected pages and components but omits that token check. `validate-file!` raises `:validation` / `:referential-integrity` with details. `update-file` uses change-scoped validation; schema validation is separate in `mem:common/changes`.
- `check-shape` is cycle-safe: it keeps a per-page `*checked-shape-ids*` set (bound by `check-page` and `validate-shape`) and checks each shape once, so a cycle in `:shapes` is reported by `check-parent-children` instead of overflowing the stack.
- A page whose root is missing or not a valid root frame reports only `:root-not-found`, because the rest of the page checks need the root. `repair-error :root-not-found` adds the root that `ctp/make-root-shape` builds from the page's objects.
- `repair-file` produces redo changes that callers must apply or persist. `repair-file-until-valid` stops on no errors, unchanged data, a stable error fingerprint without `:shape`, or its iteration limit. Check the fingerprint before another pass; backend `PointerMap` equality is pointer identity. Multiple `:set` repairs on one shape can need multiple passes because each repair starts from the original file data. Variant repairs that write a main stored inside a deleted component (`:main-instance-not-a-variant` and `:invalid-variant-properties`) use `:mod-component` with `:objects? true`; scoped `:mod-obj` changes would validate a shape the broken file may not provide in full, so see `mem:common/changes` for the change-construction rule.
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
