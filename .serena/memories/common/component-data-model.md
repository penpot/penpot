# Component and Variant Data Model

## Shape roles relative to components

A shape can occupy multiple roles at once:

1. Master/main instance: defines a component and has `:main-instance true` plus `:component-id`.
2. Copy/non-main instance: produced by instantiating a component and carries `:shape-ref` pointing at the master shape. `(ctk/in-component-copy? shape)` is essentially `(some? (:shape-ref shape))`.
3. Component root: topmost shape of an instance, marked `:component-root true` and carrying surface attrs such as `:component-id` and `:component-file`.

Variant masters are main instances and component roots. Their descendants may themselves be component copies, so master/copy logic must handle nested instances rather than assuming those roles are exclusive.

## :shape-ref chains

`:shape-ref` walks up the inheritance hierarchy and can cross files for remote libraries. `find-ref-shape` and `get-ref-chain-until-target-ref` in `app.common.types.file` follow this chain.

`find-shape-ref-child-of` in `app.common.logic.variants` walks the chain looking for the first ref-shape whose ancestors include a specific parent. Variant switch uses this to locate the equivalent master child in the target variant.

## :touched flags

`:touched` is a set of override-group keywords such as `:geometry-group`, `:fill-group`, and `:text-content-group`. It means a copy diverged from its master for attrs in that sync group.

`sync-attrs` in `app.common.types.component` maps attrs to groups. `set-touched-group` is the legitimate setter; the central `set-shape-attr` path calls it only for copies and only when ignore flags allow it.

Masters are not normally touched through `set-shape-attr`, but touched flags can appear on master shapes through cloning/duplication paths. `add-touched-from-ref-chain` in `app.common.logic.variants` unions touched flags from ancestors into the copy being processed, so upstream/master touched state can affect downstream switch behavior.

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

## Swap slots and positional matching

- A swap slot (stored via `ctk/set-swap-slot`, a `:touched` group `swap-slot-<uuid>`) marks a copy sub-head that was SWAPPED to another component; `compare-children` then pairs it to the main child by slot instead of by `shape-ref`.
- Copy sub-heads without a slot are paired to main children by `shape-ref` (seek, not index). `find-near-match` (positional) is only a validator/repair heuristic; validity requires membership of the ref among the near-main parent's children, not index equality (`mem:common/file-change-validation-migration-subtleties`).
- Copy child ORDER converges to the main's via the async sync (`moved` branch of `compare-children`); local code must never reorder copy children directly (guards in `:mov-objects`/`:reorder-children`).

## Cloning paths

`make-component-instance` in `app.common.types.container` produces a clean component copy through `update-new-shape`, dissociating attrs such as `:touched`, `:variant-id`, and `:variant-name` on cloned shapes.

`duplicate-component` in `app.common.logic.libraries` creates a new component master by cloning existing component shapes, setting component metadata, and applying a position delta. It does not have the same clean-copy semantics as `make-component-instance`, so inherited attrs on the source can matter.

When a bug depends on touched state, identify which cloning path produced the shape before changing sync logic.

## Variant containers

A variant container is a frame with `:is-variant-container true`. Its children are variant masters with `:variant-id` pointing at the container and `:variant-name` naming the variant value. Component records in the library carry `:variant-properties`.

Predicates are broad: `ctk/is-variant?` checks `:variant-id` and applies to both variant master shapes and component rows; `ctk/is-variant-container?` checks the container shape flag.

Moving/dropping a shape into a variant container through the move-to-frame path can auto-convert it into a variant via `generate-make-shapes-variant`, which may duplicate the underlying component. Treat drag/drop into variant containers as a component/variant operation, not a plain reparent.
