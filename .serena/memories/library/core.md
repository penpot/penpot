# Library Architecture and Workflow

`library/`: builds `@penpot/library`; JS-facing in-memory Penpot file builder and `.penpot` ZIP exporter. Separate from main app runtime.

## Layout and commands

- Source: `library/src/`; tests: `library/test/`; experimentation/docs: `playground/`, `docs/`; config: `shadow-cljs.edn`, `deps.edn`, `package.json`.
- From `library/`: build `pnpm run build`; bundle helper `pnpm run build:bundle` or `./scripts/build`; incremental bundle for tests `pnpm run build:lib`; tests `pnpm run test`; watch `pnpm run watch` / `pnpm run watch:test`; lint `pnpm run lint`; format check/fix `pnpm run check-fmt` / `pnpm run fmt`.
- Public JS tests import the released bundle via `#self` (`target/library/penpot.js`). `pnpm run test` only compiles the separate CLJS test target and runs the tests; it does not rebuild the public bundle. Build first with `pnpm run build:lib` (incremental release: no cache clear and no `%version%` substitution) or `pnpm run build:bundle` (clear cache and substitute the version). `scripts/ci` chains `build:lib` before `pnpm run test`; the GitHub workflow calls `./scripts/test`, which runs `build:bundle` first. Neither pipeline builds the bundle twice.
- When changing file-format construction or export behavior in `common/`, consider whether `@penpot/library` should be tested because it constructs Penpot files outside the app UI.
- Cross-cutting testing principles and anti-patterns: `mem:testing`.

## JS API and builder state

- The JS build context wraps an atom and implements `IDeref`; `getInternalState` exposes the CLJ state converted to JS.
- Public methods decode JS objects through the JSON transformer before calling common builder functions. Exceptions become JS `BuilderError` objects with enumerable `cause` and an `explain` getter for Malli explain data.
- JS shape parameters must supply exactly six own positions in `transform` and `transformInverse` arrays. Check the normalized top-level fields before recursive JS conversion: `Array.reduce` skips holes and can read inherited indices. Reject with `BuilderError` (`data-validation`) before mutating state; the common JSON matrix codec still validates coefficient values.
- Shape creation validates the initialized shape against `schema:shape` before mutating builder state; schema-invalid shapes raise `BuilderError`. Nested strokes require exactly one of `strokeColor`, `strokeColorGradient` or `strokeImage`. Rounded ends use `strokeCapStart` and `strokeCapEnd`, not `strokeCapRound`. This is not whole-file validation.
- `create-build-context` can store an optional `referer`, later written into the export manifest.
- The builder is stateful: call `addFile` before `addPage`. `addPage` resets the frame/group stack to the root and clears page-local naming state when the page closes.
- `addPage` accepts optional `flows` as a UUID-keyed plain JS object whose values are also plain objects, not a list or `null`. Reject non-plain entries with `BuilderError` (`data-validation`) before decoding: `json/->clj` may accept a custom prototype through its inherited `constructor`, merging ambiguous keys. Check own keys before normalizing and validate IDs before changing builder state; internal CLJS maps still use the shared map decoder. All three export methods validate board references on the same snapshot they write and reject with `BuilderError` before writing bytes, even if the page is open. No full-file validation is added.
- `addBoard` and `addGroup` push onto the parent stack; matching close calls pop it. `closeGroup` rejects a group without resolved children with a `BuilderError` (`validation` / `empty-children`) before state or stack changes, including in release builds; callers can add a child and retry. This is a public compatibility change from release builds that allowed empty closure and could produce null points. Masked groups use the first child as mask and copy its geometry.
- The guard applies only to closure: after catching the error, export still writes the open empty group; export does not validate all builder state.
- `commit-shape` rejects occupied IDs on the current page and the reserved root ID before emitting `:add-obj` with `:ignore-touched true`, using the current parent, frame, and page from the stack. This prevents the later shape from overwriting a live shape before export can check the snapshot.
- Layer names are uniqued per current page; duplicate names get generated suffixes.
- `addBool` converts an existing group into a bool shape and updates style/content/geometry via `:mod-obj` operations rather than adding a new object.
- Media blobs are stored separately from file-media metadata; `add-file-media` requires a `BlobWrapper`.

## Export package

- `.penpot` ZIPs include `manifest.json`, file/page/shape JSON, components/colors/typographies/tokens, media metadata, and media object blobs.
- Storage object entries (`objects/<id>.json`) are validated against `schema:storage-object` and encoded through `encode-storage-object` before writing. MIME types are normalized by trimming, lowercasing and removing parameters, then checked against `app.common.media/storage-object-types`; the canonical value determines both metadata and blob extension. Invalid or empty MIME types reject the export. `:hash` is optional (the builder computes no hash and the importer only checks it when present); `:bucket` must be in `valid-buckets`, a subset of the backend's.
- Path/bool shape `:content` is converted to vectors before JSON encoding.
- The three export methods check that every page object key is a UUID matching the shape's `:id` on the snapshot they will write. Reject with `BuilderError` before creating the writer; this is not a full-file or component-object check.
- File export intentionally includes only selected top-level attrs plus data options; color export removes `:file-id` and drops empty paths.
- Manifest type is `penpot/export-files`, version 1, generated by `penpot-library/%version%`, with optional referer and file relations.
- Export generation is sequential and lazy: delayed JSON/blob work is computed only as each zip entry is written, and the progress callback receives `{total,item,path}` after each entry.
- The library has compatibility defaults for features/migrations in the common builder; do not assume it always exports with the newest app-default migrations/features.
