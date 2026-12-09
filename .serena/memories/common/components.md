# Components, variants and file integrity

Start at `app.common.types.component`, `app.common.types.container` and the component logic namespaces: `libraries` (`cll`: sync, reset, update main, attribute and placement sync), `instances` (`cli`: create, instantiate, restore, detach), `swap` (`clsw`: swap and the switch's override carry), `duplicate` (`cld`), `library-assets` (`clla`: color and typography sync), `variants` (`clv`: switch, transform into and combine as variants) and `variant-properties` (`clvp`). Each may require `libraries`, never the reverse. Referential validation and repair live in `app.common.files.validate` and `app.common.files.repair`.

## Model and synchronization

- A shape can simultaneously be a main instance, a copy or an instance root. Main instances carry `:main-instance` and `:component-id`; copies carry `:shape-ref`; roots carry `:component-root` and component identity. Nested instances make these roles overlap.
- `:shape-ref` chains can cross files. `find-ref-shape` and `get-ref-chain-until-target-ref` follow them; the nearest component head and the outermost instance root are not interchangeable.
- `:touched` stores override groups from `sync-attrs`. A copy text adds `:content-group` plus `:text-content-text` for its letters and one group per style unit (`cttx/style-units`). `set-shape-attr` marks copies through `set-touched-group`, subject to ignore flags; `:position-data` is derived and never touched. Geometry and content-path comparisons use approximate equality, but width and height are excluded from the `is-geometry?` branch.
- The intended per-operation rules (which writes touch, what sync, reset, update-main, detach and switch do to touched groups) are in `mem:common/component-sync-contract`.
- Main shapes can acquire touched flags through cloning. `add-touched-from-ref-chain` can propagate upstream flags during variant switch, so a locally untouched shape can still act touched. `make-component-instance` cleans attrs including `:touched`, `:remote-synced`, `:variant-id` and `:variant-name`, except that with `:main-instance? true` (library absorption) nested copies keep `:touched` and `:remote-synced`. `cld` duplication of a component master does not have identical clean-copy semantics. Identify the creation path before diagnosing touched.
- An empty touched set is represented by a missing `:touched` (`ctk/remove-swap-group`, `:set-touched`). New clones must follow the same representation, or undo cannot restore the exact prior state.
- Library sync compares exactly first, then tolerates drift in `:x`, `:y`, `:width`, `:height`, `:selrect`, `:points`, path/bool `:content` and numeric fields in text `:position-data`. Other fields remain exact. Unlike `gsh/close-attrs?`, sync checks point counts and uses a length-aware position-data comparator that checks nonnumeric fields exactly; see `mem:common/geometry` for comparator limits.
- A copy sub-head the user swapped keeps `:shape-ref` on the near-main child it replaces (its position); `:component-id`/`:component-file` name the component its content comes from; the touched group `:swap-group` marks it. Its children refer into its own component's main. `ctf/find-ref-shape` gives the position; content goes through `ctf/find-content-ref-shape` / `get-content-ref-shape`, never through `get-ref-shape` with the head's own component.
- Content ref chains (`get-ref-chain-until-target-ref`, touched walks) take the content ref at every link: a swapped intermediate head follows its own main. Collecting the replaced position's overrides instead creates phantom groups. Position advancement still uses `advance-shape-ref` and `find-ref-shape`.
- A copy sub-head whose component differs from its near main's must have `:swap-group`. A later main edit choosing the same component does not clear it; only an explicit swap back does.
- A head takes a position only through `ctf/take-position` (swap in a copy, keep-touched switch, update-main into a copy, the `:ref-not-in-near-main` repair): it remaps descendants too. Setting `:shape-ref`/`:swap-group` by hand leaves the children referring to the wrong main, which validation misses and the next sync turns into delete and re-add.
- Copy children pair with main children by `shape-ref` (seek, not index), swapped or not. Child order converges through async sync. `:mov-objects` and `:reorder-children` guard copy structure unless a sync or swap sets `allow-altering-copies`; new structural changes need the same guard.
- Update main that pushes a swapped head into a main can turn it into a plain nested copy, or remap it to an ordinary position with the same component. Content and orientation that differ from the new reference become authored overrides on the promoted head (geometry compared against the parent's pushed frame, not the stale original container); otherwise a later sync discards what update main just pushed.
- When sync turns a parent, its subtree turns with it before the child walk continues, swapped and authored-geometry children included. Refresh the walk from current builder objects so later direct syncs do not turn stale records.
- Deleting inside a component main propagates to referencing copies transitively across pages to prevent dangling refs. `generate-delete-shapes` skips propagation for the main root itself and for `allow-altering-copies` flows. Adding a shape to a copy parent clears its `:remote-synced` unless `ignore-touched`.

## Variants and swap

- A variant container is a frame with `:is-variant-container`; its variant masters refer to it via `:variant-id` and have `:variant-name`. Component rows carry `:variant-properties`. `is-variant?` applies to rows and shapes. Moving a shape into a variant container can convert it into a variant and duplicate the component, not merely reparent it.
- Frontend `component-swap` re-reads the shape from live page objects: sibling swaps or layout can move it, and a missing shape is a no-op. Variant switch uses `keep-touched?` for eligible overrides; `component-multi-swap` intentionally passes false.
- `clsw/generate-component-swap` makes the replacement; `clv/generate-keep-touched` walks old children, incorporates ref-chain touched groups and finds corresponding target shapes. `clsw/update-attrs-on-switch` compares the old copy, fresh target and origin master. Both the ref-chain walk and the target lookup include deleted near mains: copies keep their values after a main is deleted. Preserve guards for differing masters, shape types, auto text and composite geometry, including fixed-layout and path cases; do not assume roots have identical positions.
- Switch carry compares the two mains' geometry with `gsh/close-attrs?`, never exact equality: the clean target already has the copy's rotation, which turns 100 into 99.99999999999994. Non-geometry scalars compare exactly. After carrying, the switch syncs its new subtree once from the updated builder objects, so untouched children follow a retained root size through constraints.
- Duplication checks `cld/allow-duplicate?`: the copy-structure guard plus the component nesting-loop guard at the actual destination. A finite repeated component tree can become an expanding one when a child is added in its main.

## Referential integrity and repair

- Referential and semantic validation lives in `app.common.files.validate`. Full `validate-file` visits page roots, orphan shapes and component records, and checks that a present tokens library has a `:tokens-status`. Incremental `validate-file-affected` checks affected pages and components but omits that token check. `validate-file!` raises `:validation` / `:referential-integrity` with details. `update-file` uses change-scoped validation; schema validation is separate in `mem:common/changes`.
- A page whose root is missing or not a valid root frame reports only `:root-not-found`, because the rest of the page checks need the root. `repair-error :root-not-found` adds the root that `ctp/make-root-shape` builds from the page's objects.
- `repair-file` produces redo changes that callers must apply or persist. `repair-file-until-valid` stops on no errors, unchanged data, a stable error fingerprint without `:shape`, or its iteration limit. Check the fingerprint before another pass; backend `PointerMap` equality is pointer identity. Multiple `:set` repairs on one shape can need multiple passes because each repair starts from the original file data.
- For `:ref-shape-not-found`, repair can restore a local component's `:main-instance-id` when the recorded main is missing but its matching main exists on the recorded page. Otherwise it tries a near-main reassignment or detaches the copy subtree.
- `:ref-not-in-near-main`: a nested copy head inside a copy must refer to a child of its parent's content ref (a swapped parent counts by its own component). A sibling at a different position is a reorder, valid and realigned by sync. The repair makes the head take the position `cfcp/find-replaced-shape` finds (`take-position` adds `:swap-group` when components differ), else detaches it. `find-near-match` is a repair heuristic, not a positional validity rule. `:misplaced-swap-group`: `:swap-group` anywhere but a nested copy head inside a copy. `:misplaced-slot`: any old swap slot.
- Files older than the `components/swap-group` feature stored swaps as `swap-slot-<uuid>` touched groups with `:shape-ref` on the new component's root; migration `0041-convert-swap-slots-to-swap-groups` converts them before validation. Files older than `components/text-overrides` used `:text-content-attribute`/`:text-content-structure`; `0042-recompute-text-overrides` recomputes them against the near main. `app.common.files.swap-slots` and the slot helpers in `comp-processors` serve only old-file migration, validation, repair and test helpers.

## Diagnosis and tests

- For fixture mutations and swap helpers see `mem:common/testing` and `common/test/common_tests/logic/variants_switch_test.cljc`. `thf/dump-file` prints shape trees.
- To inspect recent changes in a live workspace, examine `[:workspace-undo :items]`, including each item's `:tags`, `:redo-changes` and `:operations` for `:mod-obj`. See `mem:frontend/cljs-repl` for runtime selection and temporary instrumentation. Restore patched vars and remove source traces after debugging.
- To find lost propagation in a real file, `app.common.logic.override-scan/scan` runs every used component's sync in memory and lists copy values in untouched groups that a sync would change; in the browser `debug.scan_overrides()` prints them for the current file.
- To trace `update-attrs-on-switch` during a UI swap, save the original var, wrap it to capture current, previous and origin shapes, then restore it:

```clojure
(def orig (deref #'app.common.logic.swap/update-attrs-on-switch))
(def trace-buf (atom []))
(set! app.common.logic.swap/update-attrs-on-switch
      (fn [& args]
        (swap! trace-buf conj
               (let [[_ curr prev _ _ origin _] args]
                 {:curr (select-keys curr [:name :x :y :selrect :points :touched])
                  :prev (select-keys prev [:name :x :y :selrect :points :touched])
                  :origin-ref (select-keys origin [:id :name :x :y :width :height :selrect])}))
        (apply orig args)))
;; Trigger the UI action and inspect @trace-buf.
(set! app.common.logic.swap/update-attrs-on-switch orig)
```
