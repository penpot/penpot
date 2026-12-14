// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at http://mozilla.org/MPL/2.0/.
//
// Copyright (c) KALEIDOS SUBSIDIARY SL

// Serves a Kitchen release bundle on the devenv's https://localhost:3449,
// with the real backend, to try the experiments as a release build.
// Run it inside the devenv, with the frontend watch stopped:
//
//   node kitchen/scripts/serve-release.mjs [--out DIR]
//   node kitchen/scripts/serve-release.mjs --restore
//
// nginx serves frontend/resources/public. The script moves that folder
// aside, to tmp/kitchen/public-dev (git ignores it), and puts a link to
// the bundle in its place, with the devenv's own js/config.js copied
// in. --restore removes the link and moves the folder back; start
// `./scripts/watch app` again afterwards.

import { execSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { parseArgs } from "node:util";

const { values: options } = parseArgs({
  options: {
    out: { type: "string", default: "tmp/kitchen/release" },
    restore: { type: "boolean", default: false },
  },
});

const repoDir = path.resolve(import.meta.dirname, "../..");
const publicDir = path.join(repoDir, "frontend/resources/public");
const devDir = path.join(repoDir, "tmp/kitchen/public-dev");
const distDir = path.join(
  path.resolve(repoDir, options.out),
  "frontend/target/dist",
);

function fail(line) {
  console.error(`[kitchen serve] ${line}`);
  process.exit(1);
}

function isLink(file) {
  try {
    return fs.lstatSync(file).isSymbolicLink();
  } catch {
    return false;
  }
}

if (options.restore) {
  if (!isLink(publicDir))
    fail(`${publicDir} is not a link: nothing to restore`);
  if (!fs.existsSync(devDir)) fail(`${devDir} is missing`);
  fs.unlinkSync(publicDir);
  fs.renameSync(devDir, publicDir);
  console.log("[kitchen serve] restored the devenv's public folder");
  process.exit(0);
}

const listening = execSync("ss -ltn", { encoding: "utf8" });
if (/:(3447|3448)\s/.test(listening)) {
  fail("a frontend watch is running (ports 3447/3448): stop it first");
}
if (isLink(publicDir)) fail(`${publicDir} is already a link`);
if (fs.existsSync(devDir)) fail(`${devDir} exists already`);
if (!fs.existsSync(path.join(distDir, "index.html"))) {
  fail(`no bundle in ${distDir}: run kitchen/scripts/build.mjs`);
}

const config = path.join(publicDir, "js/config.js");
if (fs.existsSync(config)) {
  fs.copyFileSync(config, path.join(distDir, "js/config.js"));
}
fs.renameSync(publicDir, devDir);
fs.symlinkSync(path.relative(path.dirname(publicDir), distDir), publicDir);
console.log(
  `[kitchen serve] https://localhost:3449 serves ${path.relative(repoDir, distDir)}; ` +
    "restore with --restore",
);
