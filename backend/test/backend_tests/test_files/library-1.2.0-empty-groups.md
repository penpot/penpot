# Library 1.2.0 empty group fixtures

These are unmodified v3 exports from the published `@penpot/library` 1.2.0 package. The normal group has a valid selection rectangle and null points; the masked group has null geometry and points. Their IDs and ZIP timestamps are fixed by the captured files, not by the generation script. Tests read the checked-in packages and need no network or Library installation.

The `.zip` extension keeps these fixtures visible to Git; the bytes are the unmodified `.penpot` exports. SHA-256: `library-1.2.0-empty-group.zip` = `9b16d5b3689bc7802e1775265adfec5e69ebe1bc0345fdbcbbbc49582d20e0a3`; `library-1.2.0-empty-masked-group.zip` = `271c720a25abea7b446e8f531b7db1776b40b940d22d4f0d2ff168642cb8b43f`.

Generation used the published package's `target/library/penpot.js`, with this script adapted only for the output paths:

```js
import * as p from './package/target/library/penpot.js';
import { createWriteStream } from 'node:fs';
import { Writable } from 'node:stream';

for (const masked of [false, true]) {
  const context = p.createBuildContext();
  context.addFile({ name: 'file' });
  context.addPage({ name: 'page' });
  context.addGroup({ name: 'empty', maskedGroup: masked });
  context.closeGroup();
  context.closeFile();
  await p.exportStream(context, Writable.toWeb(createWriteStream(`${masked}.penpot`)));
}
```
