// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at http://mozilla.org/MPL/2.0/.
//
// Copyright (c) KALEIDOS SUBSIDIARY SL

// The woven renderer, shared by the release build, the developer tool
// and the checks.
//
// A woven tree needs its own renderer only when an experiment brings
// Rust: the weaver then writes `render-wasm/src/exp/mod.rs`. Otherwise
// the woven renderer differs from core's only in constants nothing
// reads, and core's last build serves.
//
// A wasm build is slow, so each one is kept in tmp/kitchen/renderer,
// by target, mode and the hash of the woven `render-wasm` sources, and
// cargo's own output for the woven trees in tmp/kitchen/renderer-target,
// apart from core's.

import { spawn, spawnSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";

const repoDir = path.resolve(import.meta.dirname, "../..");
const cacheDir = path.join(repoDir, "tmp/kitchen/renderer");
const targetDir = path.join(repoDir, "tmp/kitchen/renderer-target");

// Folders of `render-wasm` that are outputs, not sources.
const outputFolders = new Set(["target", "node_modules"]);

// The build's output files, as the cache keeps them.
export const files = {
  js: "render_wasm.js",
  wasm: "render_wasm.wasm",
  shared: "shared.js",
};

// True when the woven tree at `wovenDir` brings experiment Rust.
export function hasRust(wovenDir) {
  return fs.existsSync(path.join(wovenDir, "render-wasm/src/exp/mod.rs"));
}

function listSources(dir, prefix = "") {
  return fs
    .readdirSync(path.join(dir, prefix), { withFileTypes: true })
    .filter((entry) => !(prefix === "" && outputFolders.has(entry.name)))
    .flatMap((entry) => {
      const relative = path.join(prefix, entry.name);
      if (entry.isDirectory()) return listSources(dir, relative);
      return entry.isFile() ? [relative] : [];
    })
    .sort();
}

// The hash of the `render-wasm` sources of the woven tree at `wovenDir`.
export function getHash(wovenDir) {
  const dir = path.join(wovenDir, "render-wasm");
  const hash = crypto.createHash("sha256");
  for (const file of listSources(dir)) {
    hash.update(file);
    hash.update("\0");
    hash.update(fs.readFileSync(path.join(dir, file)));
    hash.update("\0");
  }
  return hash.digest("hex");
}

// Where the cache keeps the build of `hash` for `target` and `mode`.
export function getCachedDir(target, mode, hash) {
  return path.join(cacheDir, `${target}-${mode}-${hash}`);
}

// The shell commands that build, as `render-wasm/build` does without
// installing anything or placing the output: the woven tree shares
// core's toolchain and packages.
function getBuildScript(target) {
  return [
    "set -e -o pipefail",
    "EMSDK_QUIET=1 . /opt/emsdk/emsdk_env.sh",
    `. ./_build_env ${target}`,
    ". ./_build_lock",
    "acquire_build_lock",
    "build",
  ].join("\n");
}

function getBuildEnv(target, mode, infoFile) {
  return {
    ...process.env,
    BUILD_MODE: mode,
    CARGO_TARGET_DIR: path.join(targetDir, target),
    RENDER_WASM_BUILD_INFO: infoFile,
    RENDER_WASM_LOCK_FILE: path.join(targetDir, `${target}.lock`),
    PENPOT_WASM_PREPARED: "1",
  };
}

// Copies the output the build at `infoFile` lists into the cache.
function keep(infoFile, cachedDir) {
  const info = JSON.parse(fs.readFileSync(infoFile, "utf8"));
  const partial = `${cachedDir}.partial`;
  fs.rmSync(partial, { recursive: true, force: true });
  fs.mkdirSync(partial, { recursive: true });
  fs.copyFileSync(
    path.join(info.artifact_dir, files.js),
    path.join(partial, files.js),
  );
  fs.copyFileSync(
    path.join(info.artifact_dir, files.wasm),
    path.join(partial, files.wasm),
  );
  fs.copyFileSync(info.shared_file, path.join(partial, files.shared));
  fs.rmSync(cachedDir, { recursive: true, force: true });
  fs.renameSync(partial, cachedDir);
}

function prepare(wovenDir, target, mode) {
  const hash = getHash(wovenDir);
  const cachedDir = getCachedDir(target, mode, hash);
  fs.mkdirSync(targetDir, { recursive: true });
  const infoFile = path.join(targetDir, `${target}-build-info.json`);
  return { hash, cachedDir, infoFile };
}

// Builds the renderer of the woven tree at `wovenDir` for `target`
// (frontend or exporter) in `mode` (debug or release), unless the
// cache has it. Returns the folder with its output, or null when the
// build fails.
export function build(wovenDir, target, mode, log) {
  const { hash, cachedDir, infoFile } = prepare(wovenDir, target, mode);
  if (fs.existsSync(cachedDir)) {
    log(`renderer ${target} ${mode} from the cache (${hash.slice(0, 12)})`);
    return cachedDir;
  }
  log(`building the woven renderer for ${target} (${mode})`);
  const result = spawnSync("bash", ["-c", getBuildScript(target)], {
    cwd: path.join(wovenDir, "render-wasm"),
    env: getBuildEnv(target, mode, infoFile),
    stdio: "inherit",
  });
  if (result.status !== 0) return null;
  keep(infoFile, cachedDir);
  return cachedDir;
}

// As `build`, without blocking: resolves to the folder with the output,
// or null when the build fails. `onLine` gets each line of the build's
// output, and `onStart` the build's process, which leads its own
// process group, so stopping the group stops cargo too.
export function buildAsync(wovenDir, target, mode, { log, onLine, onStart }) {
  const { hash, cachedDir, infoFile } = prepare(wovenDir, target, mode);
  if (fs.existsSync(cachedDir)) {
    log(`renderer ${target} ${mode} from the cache (${hash.slice(0, 12)})`);
    return Promise.resolve(cachedDir);
  }
  log(`building the woven renderer for ${target} (${mode})`);
  return new Promise((resolve) => {
    const child = spawn("bash", ["-c", getBuildScript(target)], {
      cwd: path.join(wovenDir, "render-wasm"),
      env: getBuildEnv(target, mode, infoFile),
      detached: true,
      stdio: ["ignore", "pipe", "pipe"],
    });
    onStart?.(child);
    for (const stream of [child.stdout, child.stderr]) {
      let buffer = "";
      stream.setEncoding("utf8");
      stream.on("data", (chunk) => {
        buffer += chunk;
        const lines = buffer.split("\n");
        buffer = lines.pop();
        lines.forEach(onLine);
      });
    }
    child.on("exit", (code) => {
      if (code !== 0) return resolve(null);
      keep(infoFile, cachedDir);
      resolve(cachedDir);
    });
  });
}

// True when the build in `builtDir` has the shared constants of the
// woven frontend in `wovenDir`: core's, with the raw values of the shape
// types experiments add, which the weave writes. Experiments may not
// change them otherwise.
export function hasWovenShared(wovenDir, builtDir) {
  const woven = path.join(
    wovenDir,
    "frontend/src/app/render_wasm/api/shared.js",
  );
  return (
    fs.existsSync(woven) &&
    fs
      .readFileSync(path.join(builtDir, files.shared))
      .equals(fs.readFileSync(woven))
  );
}

// Places the frontend build in `builtDir` into `jsDir`, as
// `render-wasm/build frontend` places it: the module, which loads the
// wasm at `wasmUrl`, the wasm, and the bundle the worker imports.
export function placeFrontend(builtDir, jsDir, wasmUrl) {
  fs.mkdirSync(path.join(jsDir, "worker"), { recursive: true });
  const js = path.join(builtDir, files.js);
  fs.writeFileSync(
    path.join(jsDir, "render-wasm.js"),
    fs.readFileSync(js, "utf8").replaceAll("render_wasm.wasm", wasmUrl),
  );
  fs.copyFileSync(
    path.join(builtDir, files.wasm),
    path.join(jsDir, "render-wasm.wasm"),
  );
  const result = spawnSync(
    "node_modules/.bin/esbuild",
    [
      js,
      "--log-level=error",
      `--outfile=${path.join(jsDir, "worker/render.js")}`,
      "--platform=neutral",
      "--format=iife",
      "--global-name=WasmModule",
    ],
    { cwd: path.join(repoDir, "render-wasm"), stdio: "inherit" },
  );
  return result.status === 0;
}

// Places the exporter build in `builtDir` into `wasmDir`, as
// `render-wasm/build exporter` places it.
export function placeExporter(builtDir, wasmDir, wasmUrl) {
  fs.mkdirSync(wasmDir, { recursive: true });
  fs.writeFileSync(
    path.join(wasmDir, "render-wasm.js"),
    fs
      .readFileSync(path.join(builtDir, files.js), "utf8")
      .replaceAll("render_wasm.wasm", wasmUrl),
  );
  fs.copyFileSync(
    path.join(builtDir, files.wasm),
    path.join(wasmDir, "render-wasm.wasm"),
  );
}

// Runs the renderer's native tests on the woven tree at `wovenDir`,
// the experiments' own Rust tests included. Returns true when they
// pass.
export function test(wovenDir) {
  const result = spawnSync("bash", ["test"], {
    cwd: path.join(wovenDir, "render-wasm"),
    env: {
      ...process.env,
      CARGO_TARGET_DIR: path.join(targetDir, "native"),
      PENPOT_WASM_PREPARED: "1",
    },
    stdio: "inherit",
  });
  return result.status === 0;
}
