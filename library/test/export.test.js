import assert from "node:assert/strict";
import test from "node:test";
import * as fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

import { Uint8ArrayReader, Uint8ArrayWriter, ZipReader, TextWriter } from "@zip.js/zip.js";

import * as penpot from "#self";


const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

// Buckets that can appear inside a `.penpot` file. Oracle kept in sync
// by hand with the backend `app.storage/valid-buckets` and
// `lib.export/valid-buckets` (`organization`, `tempfile`,
// `upload-session` and `job-resource` are runtime-only and never travel
// inside a file).
const ALLOWED_BUCKETS = new Set([
  "file-media-object",
  "team-font-variant",
  "file-object-thumbnail",
  "file-thumbnail",
  "profile",
  "file-data",
  "file-data-fragment",
  "file-change",
]);

async function readEntries(bytes) {
  const reader = new ZipReader(new Uint8ArrayReader(bytes));
  const entries = await reader.getEntries();
  return new Map(entries.map((entry) => [entry.filename, entry]));
}

async function readJson(entry) {
  return JSON.parse(await entry.getData(new TextWriter()));
}

test("exports exclude plugin data from shapes and library resources", async () => {
  const context = penpot.createBuildContext();
  context.addFile({ name: "file" });
  context.addPage({ name: "page" });

  const pluginData = { "shared/example": { key: "private-plugin-sentinel" } };
  context.addRect({ name: "rect", x: 0, y: 0, width: 10, height: 10, pluginData });
  context.addLibraryColor({ name: "red", color: "#FF0000", opacity: 1, pluginData });
  context.addLibraryTypography({
    name: "Body",
    fontId: "sourcesanspro",
    fontFamily: "Source Sans Pro",
    fontVariantId: "regular",
    fontSize: "16",
    fontWeight: "400",
    fontStyle: "normal",
    lineHeight: "1.4",
    letterSpacing: "0",
    textTransform: "none",
    pluginData,
  });
  context.addBoard({ name: "board", x: 0, y: 0, width: 20, height: 20, pluginData });
  context.addComponent({ componentId: context.genId(), name: "component" });
  context.closeBoard();
  assert.ok(JSON.stringify(context.getInternalState()).includes("private-plugin-sentinel"));
  context.closeFile();

  for (const version of [1, 2]) {
    const entries = await readEntries(await penpot.exportAsBytes(context, { version }));
    for (const [name, entry] of entries) {
      if (name.endsWith(".json")) {
        const text = await entry.getData(new TextWriter());
        assert.ok(!text.includes("private-plugin-sentinel"), `${name} leaked plugin data`);
        assert.ok(!text.includes('"pluginData"'), `${name} contains pluginData`);
      }
    }
  }
});

test("export a file with media writes one coherent object per media", async () => {
  const context = penpot.createBuildContext();

  const fileId = context.addFile({ name: "file with media" });
  context.addPage({ name: "page" });

  const jpeg = fs.readFileSync(
    path.join(__dirname, "..", "playground", "sample.jpg")
  );
  context.addFileMedia(
    { name: "photo.jpg", width: 32, height: 16 },
    new Blob([jpeg], { type: "  image/jpeg ; charset=binary" })
  );
  context.addFileMedia(
    { name: "icon.png", width: 8, height: 8 },
    new Blob([new Uint8Array([137, 80, 78, 71])], { type: "image/png" })
  );

  context.closeFile();

  const bytes = await penpot.exportAsBytes(context);
  const entries = await readEntries(bytes);

  const manifest = await readJson(entries.get("manifest.json"));
  assert.equal(manifest.type, "penpot/export-files");
  assert.ok(
    manifest.files.some((file) => file.id === fileId),
    "the manifest should list the exported file"
  );

  const fileMedia = [];
  for (const [name, entry] of entries) {
    const match = /^files\/([^/]+)\/media\/([^/]+)\.json$/.exec(name);
    if (match) {
      fileMedia.push(await readJson(entry));
    }
  }
  assert.equal(fileMedia.length, 2, "one metadata entry per added media");

  const objectJsonEntries = [...entries.entries()].filter(([name]) =>
    /^objects\/[^/]+\.json$/.test(name)
  );

  // (a) one `objects/<id>.json` entry per media referenced by the file.
  const referencedMediaIds = new Set(fileMedia.map((item) => item.mediaId));
  const objectIds = new Set(
    objectJsonEntries.map(([name]) => name.slice("objects/".length, -".json".length))
  );
  assert.equal(objectIds.size, 2);
  assert.deepEqual(objectIds, referencedMediaIds);

  const contentTypes = new Set();
  for (const [name, entry] of objectJsonEntries) {
    const object = await readJson(entry);
    const id = name.slice("objects/".length, -".json".length);

    assert.equal(object.id, id, "the object id should match its entry name");
    // (b) media objects always live in the `file-media-object` bucket.
    assert.equal(object.bucket, "file-media-object");
    // (c) no object may use a bucket outside the allowed file buckets.
    assert.ok(ALLOWED_BUCKETS.has(object.bucket), `unexpected bucket: ${object.bucket}`);
    // The builder does not compute a hash, and the importer accepts its absence.
    assert.equal(object.hash, undefined);
    assert.equal(typeof object.size, "number");
    assert.equal(typeof object.contentType, "string");
    contentTypes.add(object.contentType);
    if (object.contentType === "image/jpeg") {
      assert.ok(entries.has(`objects/${id}.jpg`));
      const exported = await entries.get(`objects/${id}.jpg`).getData(new Uint8ArrayWriter());
      assert.deepEqual(exported, new Uint8Array(jpeg));
    } else {
      assert.equal(object.contentType, "image/png");
      assert.ok(entries.has(`objects/${id}.png`));
    }
    // No other keys may leak into the entry: the malli encoder only
    // transforms the declared ones.
    assert.deepEqual(Object.keys(object).sort(), [
      "bucket",
      "contentType",
      "id",
      "size",
    ]);
  }
  assert.deepEqual(contentTypes, new Set(["image/jpeg", "image/png"]));

  // The object blob (not only its metadata) is part of the bundle.
  const objectBlobs = new Set(
    [...entries.keys()]
      .filter((name) => /^objects\/[^/]+\.[a-z0-9]+$/.test(name) && !name.endsWith(".json"))
      .map((name) => name.slice("objects/".length).replace(/\.[^.]+$/, ""))
  );
  assert.deepEqual(objectBlobs, referencedMediaIds);
});

test("export rejects a media blob without a MIME type", async () => {
  const context = penpot.createBuildContext();
  context.addFile({ name: "file" });
  context.addFileMedia(
    { name: "image", width: 1, height: 1 },
    new Blob([new Uint8Array([1])])
  );
  context.closeFile();

  await assert.rejects(penpot.exportAsBytes(context));
});

test("export rejects a MIME type with a known extension but not allowed in storage", async () => {
  const context = penpot.createBuildContext();
  context.addFile({ name: "file" });
  context.addFileMedia(
    { name: "image", width: 1, height: 1 },
    new Blob([new Uint8Array([1])], { type: "image/apng" })
  );
  context.closeFile();

  await assert.rejects(penpot.exportAsBytes(context));
});

test("compact export normalizes the MIME type and writes the matching binary", async () => {
  const context = penpot.createBuildContext();
  context.addFile({ name: "file" });
  context.addFileMedia(
    { name: "photo", width: 1, height: 1 },
    new Blob([new Uint8Array([1, 2, 3])], { type: "image/jpeg; charset=binary" })
  );
  context.closeFile();

  const entries = await readEntries(await penpot.exportAsBytes(context, { version: 2 }));
  const chunks = [...entries.entries()].filter(([name]) => /^objects\/chunks\/\d+\.json$/.test(name));
  const objects = [];
  for (const [, entry] of chunks) {
    for (const line of (await entry.getData(new TextWriter())).trim().split("\n")) {
      objects.push(JSON.parse(line));
    }
  }
  assert.equal(objects.length, 1);
  const [id, object] = objects[0];
  assert.equal(object.contentType, "image/jpeg");
  assert.ok(entries.has(`objects/${id}.jpg`));
});

test("compact export rejects a media blob without a MIME type", async () => {
  const context = penpot.createBuildContext();
  context.addFile({ name: "file" });
  context.addFileMedia({ name: "image", width: 1, height: 1 }, new Blob([new Uint8Array([1])]));
  context.closeFile();

  await assert.rejects(penpot.exportAsBytes(context, { version: 2 }));
});

test("compact export rejects a MIME type not allowed in storage", async () => {
  const context = penpot.createBuildContext();
  context.addFile({ name: "file" });
  context.addFileMedia(
    { name: "image", width: 1, height: 1 },
    new Blob([new Uint8Array([1])], { type: "image/apng" })
  );
  context.closeFile();

  await assert.rejects(penpot.exportAsBytes(context, { version: 2 }));
});
