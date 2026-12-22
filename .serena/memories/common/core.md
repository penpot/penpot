# Common Architecture and Workflow

`common/` intro: shared CLJC for frontend, backend, exporter, library/file tooling, tests. Small semantic changes can affect multiple runtimes.

## Layering and cross-runtime rules

Use reader conditionals for platform-specific code. Because CLJC runs on JVM and CLJS targets, avoid assuming browser-only or JVM-only behavior unless the reader conditional isolates it.

Respect the intended abstraction direction in new/refactored code:
- generic data utilities should not know Penpot domain concepts;
- `types.*` should preserve invariants for a single domain entity or ADT;
- `files.*` can coordinate several entities inside a file and preserve referential integrity;
- `changes*` should adapt serializable change records to lower-level operations and avoid embedding broad business algorithms;
- `logic.*` and frontend/backend event layers own higher workflow/business behavior.

Some legacy code violates this layering; do not copy those violations into new code when a focused refactor is practical.

- File builder `add-shape`, `add-group`, and `add-board` validate initialized shapes with `types.shape/check-shape` before committing them. The shared commit step rejects IDs already in that page and the reserved root ID before mutating state; it does not enforce cross-page uniqueness. `types.page/check-object-identities` is shared by the native v3 and Library exporters to catch invalid object key/ID pairs in the snapshot they write. Neither check is whole-file referential validation.
- File builder `close-group` rejects groups with no resolved children before updating geometry or popping the parent stack, including when assertions are disabled. This does not validate open groups at export.
- A fill has exactly one paint source. For a legacy solid-plus-gradient fill, binary shape and text writers select the gradient by presence, as SVG does for a valid gradient. An explicitly empty gradient falls back to a valid solid at serialization; mixed fills involving an image are outside this rule. Binary writing rejects gradients with no stops before emitting a gradient record. This is a write-time guard, not full schema validation or a repair of previously packed data. `Fills` stores only the selected source, and Transit sends it as plain maps.
- The component container schema accepts object values as maps for legacy compatibility. Backend `:mod-component` explicitly checks gradients when replacing those objects; `check-shape-gradients` validates each fill or stroke carrying a gradient key, as well as legacy direct gradient values, without enforcing the full current shape schema.
- The shared matrix JSON codec reads six-element vectors in `a,b,c,d,e,f` order, including non-identity and singular matrices, if all coefficients are finite numbers and the resulting `Matrix` passes the existing safe bounds. The JSON encoder writes that vector as the same `a`–`f` object as a `Matrix`; invalid vectors pass through unchanged for boundary validation. This applies to v3 binfile JSON and Library shape inputs, not to the string transformer, Transit or Fressian. The codec handles one matrix at a time and cannot validate its relation to an inverse.

## Focused memory routing

Generic data:
- `app.common.data.object-diff` diffs and applies changes to arbitrary values, including individual vector elements; format and ordering rules: `mem:common/object-diff`.

Model, schema, and persistence shape:
- File/page/shape/component attr changes, import/export surfaces, inspector/codegen, and cross-module checklist: `mem:common/data-model-change-checklist`.
- URL construction on either runtime: `mem:common/uri` for relative-path resolution and preserving a deployment subpath.
- For organization and team permission rules shared across runtimes, start at `app.common.types.organization`.
- Config and team feature flags, activation and persistence, file compatibility, and mixed-version rollout risks: `mem:common/feature-flags`.
- Design token model, import/export, active themes, sets and token schema: `mem:common/tokens`.
- Shared schema coercion, validators and build-mode resolution: `mem:common/schema`.
- Custom `:decode/json` on schemas consumed at the RPC/plugin boundary: type-safe decoders and the unhandled-500 trap: `mem:common/schema-json-decoding`.

Geometry and layout:
- Shape geometry invariants, coordinate drift and approximate comparisons: `mem:common/geometry`.
- Layout/grid assignment, deassignment, metadata cleanup, and auto-positioning: `mem:common/layout`.

Change pipeline, validation, and migrations:
- Change construction, undo/redo, application, compaction and schema validation: `mem:common/changes`.
- Adding, renumbering or replacing a file migration: `mem:common/file-migrations`.

Components, variants, and debugging:
- Components, variants, referential integrity, repair and diagnosis: `mem:common/components`.
- Intended touched/sync semantics per operation (what touches, what sync writes, authored vs derived geometry, eager cascade, settled design decisions): `mem:common/component-sync-contract`.

Text and tests:
- Shared text data conversion, DraftJS compatibility, modern text content, and derived position data: `mem:common/text`.
- Common test commands, helper conventions, production-path test mutations, and runtime coverage choices: `mem:common/testing`.
- Cross-cutting testing principles, anti-patterns, and verification checklist: `mem:testing`.
