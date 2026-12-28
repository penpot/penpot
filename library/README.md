# Penpot Library

A library that exposes a limited set of Penpot's features for
programmatic use. Currently, it provides methods to build Penpot files
in memory and export them as .penpot files (ZIP archives containing
all the necessary data to import them into a Penpot application).

## User Guide

### How to install

```bash
pnpm add @penpot/library
```

### Example of use

```js
import * as penpot from "@penpot/library";
import { createWriteStream } from 'fs';
import { Writable } from "stream";

const context = penpot.createBuildContext();


context.addFile({name: "Test File 1"});
context.addPage({name: "Foo Page"});

context.addBoard({
  name: "Foo Board",
  x: 0,
  y: 0,
  width: 500,
  height: 300,
});

context.closeBoard();
context.closeFile();

// Create a file stream to write the zip to
const output = createWriteStream('sample-stream.zip');

// Wrap Node's stream in a WHATWG WritableStream
const writable = Writable.toWeb(output);
await penpot.exportStream(context, writable);
```

Shape creation methods initialize and validate each shape and throw a `BuilderError` when it fails the shape schema. This does not validate the whole file. Each stroke must have exactly one color source: `strokeColor`, `strokeColorGradient`, or `strokeImage`. To round both ends, use `strokeCapStart: "round"` and `strokeCapEnd: "round"` in the stroke; `strokeCapRound` is not supported.

For shape schema errors, `BuilderError.explain` identifies fields within the shape; stroke errors appear under `strokes` at the corresponding index.

When adding a shape, use an unused UUID on the current page or omit `id` to let the builder generate one. Adding a shape with an occupied ID or the reserved root UUID throws a `BuilderError` with type `validation` and code `duplicate-shape-id` before changing the builder state. This includes boards and groups. Export checks that each page object key is a UUID and matches the shape's `id`; it rejects with `binfile-invalid-shape-identity` before writing the ZIP. This is not a full file validation.

`closeGroup()` requires at least one existing child, including for masked groups. Closing an empty group now throws a `BuilderError` with type `validation` and code `empty-children`, including in release builds. The builder state and parent stack remain unchanged, so callers can add a child and retry. This is a compatibility change for callers that previously closed empty groups. A masked group uses its first child as the mask.

This check only guards `closeGroup()`: catching the error and exporting without fixing the group can still include the open, empty group in the archive. Export does not validate all builder state.

`addPage()` accepts an optional `flows` value. Pass a plain JavaScript object keyed by UUID, with a plain object as each value. Both the outer object and its entries must have `Object.prototype` as their immediate prototype.

Each entry's key must match its `id`, and each `startingFrame` must refer to a different board on that page. Generate the board IDs before adding the page, then use those IDs when adding the boards:

```js
const boardId = context.genId();
const flowId = context.genId();

context.addPage({
  name: "Prototype",
  flows: {
    [flowId]: {id: flowId, name: "Start", startingFrame: boardId},
  },
});
context.addBoard({id: boardId, name: "Home", x: 0, y: 0, width: 400, height: 300});
context.closeBoard();
context.closePage();
```

Older versions ignored `flows`. If you previously passed an array or `null`, omit `flows` or pass a valid object instead. `addPage()` now throws a `BuilderError` for invalid flow input before changing builder state.

The export methods check that each flow starts on a different board on its own page before writing the archive, even if the page is still open. If that check fails, they reject with a `BuilderError`. This is not a full validation of the file.

`exportAsBytes()`, `exportAsBlob()` and `exportStream()` accept the same export options. `version` defaults to `1`, which writes a separate entry for each shape. Pass `version: 2` for a compact archive with chunked pages and packed resources. Older Penpot importers that do not support the compact layout reject these archives.

`chunkSize` sets the compact chunk budget in uncompressed JSON bytes. It must be a positive integer no greater than the default, 5 MiB. An unsupported `version` or invalid `chunkSize` throws synchronously. In contrast, invalid page identities or flow destinations reject the export promise with `BuilderError` before any archive bytes are written. `onProgress` receives `{total, item, path}` after each step: an entry in version `1`, or a whole page or resource family for chunked content in version `2`.

## Developer Guide

### How to publish

Build the library:

```bash
./scripts/build
```

Login on npm:

```bash
npm login
```

Publish on npm:


```bash
npm publish --access public
```

## License

```
This Source Code Form is subject to the terms of the Mozilla Public
License, v. 2.0. If a copy of the MPL was not distributed with this
file, You can obtain one at http://mozilla.org/MPL/2.0/.

Copyright (c) KALEIDOS SUBSIDIARY SL
```
