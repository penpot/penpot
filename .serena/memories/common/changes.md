# File changes

- File changes are both persistence payloads and the basis for undo. Start at `app.common.files.changes` for schemas and application, `app.common.files.changes-builder` for redo/undo construction and `app.common.files.changes-merge` for compaction. Use the production pipeline rather than editing object maps directly.

## Construction and compaction

- Preserve redo and undo order when compacting: merge `:reg-objects` per container and place registrations after changes that resize children. Never compact across commit boundaries; the backend can reject individual commits by `commit-id`. Client save ordering is in `mem:frontend/workspace-persistence`.
- Do not send a deleted component's entire object map for a metadata-only edit. Scope shape edits to `:component-id` using the builder's container context. Omitted `:objects` preserves stored shapes; explicit nil clears them. Reserve `:objects? true` for repairs that intentionally move or clear the whole map.
- Builders that add, remove or reparent children of a copy parent must restore the parent's `:remote-synced` in undo as well as `:touched`: the structural change clears `:remote-synced` even when touched groups stay the same.
- `change-parent` sets `:restore-component-nesting` on the inverse only when the original position already repeats a component, so undo can restore nesting the forward component-loop guard would reject. The applier still rejects object-tree cycles and copy-structure edits.
- For fixture edits and validation controls see `mem:common/testing`.

## Application and schema validation

- `process-changes` validates the change vector once by default, reduces it and then processes collected touched changes; `verify? false` is for callers that already validated. `:set` delegates to `ctn/set-shape-attr`, while `:assign` decodes attrs before per-attr sets. Component touched and copy rules are in `mem:common/components`.
- `:restore-component` restores only the component record: it removes `:objects` and `:deleted`, optionally updates the main instance page, and takes a variant's `:variant-id` from the existing main shape. `prepare-restore-component` generates separate `:add-obj` changes before it to restore the shape tree. Affected-file validation conservatively selects the referenced page for the restore operation itself. `components-changed` reports the restored component from the change itself, because its main is absent from the old page objects; the restored component and its dependents sync in the restore's undo group.
- `shape-tree/add-shape` falls back invalid or missing parents and frames to the root, but never creates a missing parent (it updates it with `d/update-when`) and never lists a shape inside itself. It keeps parent `:shapes` a vector without duplicate IDs and clears `:remote-synced` on copy parents unless `ignore-touched`. `delete-shape` removes descendants from the objects map as well as unlinking the parent; render-wasm deletion has different undo internals.
- Page-object maps can carry metadata indexes. Rebuild them with `start-page-index` / `update-page-index` as appropriate; frontend commit application calls `ctst/update-object-indices` after page changes.
- `update-file` uses change-scoped schema validation: `touched-page-ids` selects pages while non-page data is checked whole. Register new change types as page-writing or file-level; unknown types fall back to the full schema check, which loads every page. Referential integrity and repair are in `mem:common/components`.
