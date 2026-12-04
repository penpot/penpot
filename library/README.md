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

For shape validation errors, `BuilderError.explain` identifies fields within the shape; stroke errors appear under `strokes` at the corresponding index.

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
