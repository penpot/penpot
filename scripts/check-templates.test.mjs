// Usage: node --test scripts/check-templates.test.mjs

import assert from "node:assert/strict";
import { test } from "node:test";
import { deflateRawSync } from "node:zlib";

import { checkPackage } from "./check-templates.mjs";

const ID = "00000000-0000-0000-0000-000000000001";
const SHAPE = `files/${ID}/pages/${ID}/${ID}.json`;

// Builds a zip with only the fields that the check reads.
function buildZip(files) {
  const locals = [];
  const directory = [];
  let offset = 0;
  for (const [name, content] of Object.entries(files)) {
    const data = deflateRawSync(content);
    const local = Buffer.alloc(30);
    local.write("PK\x03\x04", "latin1");
    local.writeUInt16LE(name.length, 26);
    const central = Buffer.alloc(46);
    central.write("PK\x01\x02", "latin1");
    central.writeUInt16LE(8, 10);
    central.writeUInt32LE(data.length, 20);
    central.writeUInt16LE(name.length, 28);
    central.writeUInt32LE(offset, 42);
    locals.push(local, Buffer.from(name), data);
    directory.push(central, Buffer.from(name));
    offset += 30 + name.length + data.length;
  }
  const end = Buffer.alloc(22);
  end.write("PK\x05\x06", "latin1");
  end.writeUInt16LE(Object.keys(files).length, 10);
  end.writeUInt32LE(Buffer.concat(directory).length, 12);
  end.writeUInt32LE(offset, 16);
  return Buffer.concat([...locals, ...directory, end]);
}

const check = (data) =>
  checkPackage(async (start, length) =>
    start === null ? data.subarray(-length) : data.subarray(start, start + length),
  );

const checkManifest = (changes, shape = SHAPE) =>
  check(
    buildZip({
      "manifest.json": JSON.stringify({
        type: "penpot/export-files",
        version: 1,
        files: [{ id: ID, features: ["components/v2", "variants/v1"] }],
        ...changes,
      }),
      [shape]: "{}",
    }),
  );

test("accepts a verbose package with supported features", async () => {
  assert.equal(await checkManifest({}), null);
});

test("rejects a feature that the oldest supported release does not know", async () => {
  const files = [{ id: ID, features: ["variants/v1", "token-values/v1"] }];
  assert.equal(await checkManifest({ files }), "unsupported features: token-values/v1");
});

test("rejects other manifest versions and types", async () => {
  assert.equal(await checkManifest({ version: 2 }), "unexpected manifest version 2");
  assert.equal(await checkManifest({ type: "other" }), 'unexpected type "other"');
});

test("rejects packages without the verbose layout or a manifest", async () => {
  assert.equal(await checkManifest({}, `files/${ID}.json`), "not in the verbose layout");
  assert.equal(await check(buildZip({ [SHAPE]: "{}" })), "no manifest");
});

test("rejects files that are not a zip", async () => {
  await assert.rejects(check(Buffer.from("binfile-v1")), /not a binfile-v3 package/);
});
