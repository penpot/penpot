#!/usr/bin/env node

// Checks the builtin templates listed in `backend/resources/app/onboarding.edn`:
// ids are unique, every file exists and is a binfile-v3 package in the verbose
// layout that the oldest supported release can read, every template has a thumbnail, and the sample libraries of the
// workspace libraries dialog are part of the list.
//
// Usage: node scripts/check-templates.mjs

import { existsSync, readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { inflateRawSync } from "node:zlib";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "..");
const TEMPLATES = "backend/resources/app/onboarding.edn";
const LIBRARIES = "frontend/src/app/main/ui/workspace/libraries.cljs";
const THUMBNAILS = "frontend/resources/images/thumbnails";

// `supported-features` of 2.20.0 in `common/src/app/common/features.cljc`. A
// release rejects files with a feature it does not know. Update this list when
// the oldest release that must read the templates changes.
const SUPPORTED_FEATURES = new Set([
  "fdata/objects-map",
  "fdata/pointer-map",
  "fdata/shape-data-type",
  "fdata/path-data",
  "components/v2",
  "styles/v2",
  "layout/grid",
  "plugins/runtime",
  "tokens/numeric-input",
  "design-tokens/v1",
  "text-editor/v2-html-paste",
  "text-editor/v2",
  "text-editor-wasm/v1",
  "text-editor-wasm/v1-html-paste",
  "render-wasm/v1",
  "variants/v1",
]);

const read = (path) => readFileSync(join(ROOT, path), "utf8");

function parseTemplates(text) {
  const entry = /\{:id "([^"]+)"\s+:name "([^"]+)"\s+:file-uri "([^"]+)"\}/g;
  const templates = [...text.matchAll(entry)].map(([, id, name, uri]) => ({
    id,
    name,
    uri,
  }));
  const total = text.match(/\{:id\s/g)?.length ?? 0;
  if (templates.length === 0 || templates.length !== total) {
    throw new Error(`cannot parse ${TEMPLATES}`);
  }
  return templates;
}

// Reads `length` bytes from `start`, or the last `length` bytes when `start` is
// null. Asks only for that range, so that a check does not download the file.
async function fetchRange(uri, start, length) {
  const range = start === null ? `bytes=-${length}` : `bytes=${start}-${start + length - 1}`;
  const response = await fetch(uri, {
    headers: { Range: range, "Accept-Encoding": "identity" },
    signal: AbortSignal.timeout(60_000),
  });
  if (!response.ok) throw new Error(`HTTP ${response.status}`);

  const data = Buffer.from(await response.arrayBuffer());
  if (response.status === 206) return data;
  // The server ignored the range and sent the whole file.
  return start === null ? data.subarray(-length) : data.subarray(start, start + length);
}

// Finds the central directory of a zip, where the names of all entries are.
async function readDirectory(readRange) {
  const tail = await readRange(null, 65_536);
  const end = tail.lastIndexOf("PK\x05\x06", undefined, "latin1");
  if (end < 0) throw new Error("not a binfile-v3 package");

  let size = tail.readUInt32LE(end + 12);
  let offset = tail.readUInt32LE(end + 16);
  // More than 65535 entries or 4 GB: the real values are in the zip64 record.
  if (tail.readUInt16LE(end + 10) === 0xffff || size === 0xffffffff || offset === 0xffffffff) {
    const end64 = tail.lastIndexOf("PK\x06\x06", end, "latin1");
    if (end64 < 0) throw new Error("cannot read the zip64 directory");
    size = Number(tail.readBigUInt64LE(end64 + 40));
    offset = Number(tail.readBigUInt64LE(end64 + 48));
  }

  const directory = await readRange(offset, size);
  const entries = new Map();
  for (let pos = 0; pos + 46 <= directory.length; ) {
    if (directory.readUInt32LE(pos) !== 0x02014b50) throw new Error("broken zip directory");
    const nameLength = directory.readUInt16LE(pos + 28);
    const name = directory.toString("utf8", pos + 46, pos + 46 + nameLength);
    entries.set(name, {
      method: directory.readUInt16LE(pos + 10),
      size: directory.readUInt32LE(pos + 20),
      offset: directory.readUInt32LE(pos + 42),
    });
    pos += 46 + nameLength + directory.readUInt16LE(pos + 30) + directory.readUInt16LE(pos + 32);
  }
  return entries;
}

async function readEntry(readRange, { method, size, offset }) {
  const header = await readRange(offset, 30);
  const start = offset + 30 + header.readUInt16LE(26) + header.readUInt16LE(28);
  const data = await readRange(start, size);
  return method === 0 ? data : inflateRawSync(data);
}

// Returns the reason why the package cannot be used, or null when it is valid.
export async function checkPackage(readRange) {
  const entries = await readDirectory(readRange);
  const entry = entries.get("manifest.json");
  if (!entry) return "no manifest";

  const manifest = JSON.parse(await readEntry(readRange, entry));
  if (manifest.type !== "penpot/export-files") return `unexpected type "${manifest.type}"`;
  if (manifest.version !== 1) return `unexpected manifest version ${manifest.version}`;
  if (!manifest.files?.length) return "no files in the manifest";

  const features = new Set(manifest.files.flatMap((file) => file.features ?? []));
  const unsupported = [...features].filter((feature) => !SUPPORTED_FEATURES.has(feature));
  if (unsupported.length > 0) return `unsupported features: ${unsupported.join(", ")}`;

  // The verbose layout stores every shape in its own entry:
  // files/<file-id>/pages/<page-id>/<shape-id>.json
  const shape = /^files\/[0-9a-f-]{36}\/pages\/[0-9a-f-]{36}\/[0-9a-f-]{36}\.json$/;
  if (![...entries.keys()].some((name) => shape.test(name))) return "not in the verbose layout";
  return null;
}

async function checkFile({ uri }) {
  try {
    const error = await checkPackage((start, length) => fetchRange(uri, start, length));
    return error && `${error}: ${uri}`;
  } catch (cause) {
    return `${cause.message}: ${uri}`;
  }
}

async function main() {
  const templates = parseTemplates(read(TEMPLATES));
  const ids = new Set();
  const errors = [];

  for (const { id } of templates) {
    if (ids.has(id)) errors.push(`${id}: duplicated id`);
    ids.add(id);
    const thumbnail = `${THUMBNAILS}/template-${id}.jpg`;
    if (!existsSync(join(ROOT, thumbnail))) errors.push(`${id}: missing ${thumbnail}`);
  }

  const samples = [...read(LIBRARIES).matchAll(/\{:id "([^"]+)", :name "/g)];
  if (samples.length === 0) errors.push(`no sample libraries found in ${LIBRARIES}`);
  for (const id of new Set(samples.map((match) => match[1]))) {
    if (!ids.has(id)) errors.push(`${id}: used in ${LIBRARIES}, not in ${TEMPLATES}`);
  }

  const results = await Promise.all(templates.map(checkFile));
  results.forEach((error, index) => {
    if (error) errors.push(`${templates[index].id}: ${error}`);
  });

  for (const error of errors) console.error(`ERROR ${error}`);
  console.log(`${templates.length} templates checked, ${errors.length} errors`);
  process.exitCode = errors.length > 0 ? 1 : 0;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) await main();
