// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at http://mozilla.org/MPL/2.0/.
//
// Copyright (c) KALEIDOS SUBSIDIARY SL

// Kitchen render checks: the woven renderer, with every experiment of
// the registry installed and off, must draw what core's draws and be
// no slower. Run it inside the devenv:
//
//   node kitchen/scripts/check-render.mjs [--registry FILE] [--out DIR]
//     [--filter SUBSTR] [--repetitions N] [--budget PERCENT]
//
// Both renderers run the same cases of the renderer benchmark
// (frontend/performance/benches/render_wasm), on this machine, so the
// committed baselines, made on another GPU, never come into it:
//
// - Parity: the screenshot of each case must hold the same pixels.
// - Speed: the woven renderer fails when it is surely slower than
//   core's by more than --budget percent, that is, when the lower end
//   of the confidence interval of the median change is above it. The
//   devenv renders in software, where one case spreads by several
//   percent, so a smaller change can't be told from noise: the median
//   change is reported either way.
//
// Nothing here sends an active set, so every experiment stays off: an
// experiment that changes drawing while off is a bug either check
// catches.
//
// It never runs pnpm in the woven tree: pnpm would check, and could
// install, the packages the woven tree links from core.

import { spawnSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { parseArgs } from "node:util";
import pngjs from "../../frontend/node_modules/pngjs/lib/png.js";

const { PNG } = pngjs;

const { values: options } = parseArgs({
  options: {
    registry: {
      type: "string",
      default: "tmp/kitchen/penpot-kitchen-registry/registry.yaml",
    },
    out: { type: "string", default: "tmp/kitchen/check-render" },
    filter: { type: "string", default: "/load" },
    repetitions: { type: "string", default: "10" },
    budget: { type: "string", default: "1" },
  },
});

const repoDir = path.resolve(import.meta.dirname, "../..");
const kitchenDir = path.join(repoDir, "kitchen");
const outDir = path.resolve(repoDir, options.out);
const wovenDir = path.join(outDir, "woven");
const budget = Number(options.budget);
const results = [];

function log(line) {
  console.log(`[kitchen render] ${line}`);
}

function run(name, command, args, { cwd, env, capture = false } = {}) {
  log(`${name}: ${command} ${args.join(" ")}`);
  const result = spawnSync(command, args, {
    cwd,
    env: { ...process.env, ...env },
    encoding: "utf8",
    stdio: capture ? ["ignore", "pipe", "inherit"] : "inherit",
  });
  if (result.error) throw result.error;
  const ok = result.status === 0;
  if (!ok) results.push({ name, ok });
  return ok ? (capture ? result.stdout : "") : null;
}

function weave() {
  return run(
    "weave",
    "clojure",
    [
      "-M",
      "-m",
      "kitchen.main",
      "weave",
      "--registry",
      path.resolve(repoDir, options.registry),
      "--out",
      wovenDir,
      "--own-public",
    ],
    { cwd: kitchenDir },
  );
}

// Builds the benchmark runner of the frontend at `frontendDir`, as
// `pnpm run build:renderer-benchmarks:runner` does.
function buildRunner(name, frontendDir) {
  return run(
    `${name}: benchmark runner`,
    "clojure",
    [
      "-J-Xmx2g",
      "-M:dev:renderer-bench",
      "release",
      "bench-render-wasm-commands",
      "bench-render-wasm-runner",
    ],
    { cwd: frontendDir },
  );
}

// Runs the selected cases with the runner of `frontendDir`, which
// builds its renderer from the `render-wasm` next to it.
function runCases(name, frontendDir, env) {
  const output = path.join(outDir, `${name}-run`);
  fs.rmSync(output, { recursive: true, force: true });
  const ok = run(
    `${name}: cases`,
    "node",
    [
      "target/performance/render-wasm/runner.js",
      "run",
      "--filter",
      options.filter,
      "--warmups",
      "1",
      "--repetitions",
      options.repetitions,
      "--screenshots",
      "--output-dir",
      output,
      "--no-color",
    ],
    { cwd: frontendDir, env: { PENPOT_WASM_PREPARED: "1", ...env } },
  );
  return ok === null ? null : output;
}

function readPixels(file) {
  return PNG.sync.read(fs.readFileSync(file));
}

function checkParity(coreRun, wovenRun) {
  const shots = fs.readdirSync(coreRun).filter((file) => file.endsWith(".png"));
  if (shots.length === 0) {
    results.push({ name: "parity: no screenshots", ok: false });
    return;
  }
  for (const shot of shots) {
    const woven = path.join(wovenRun, shot);
    let same = false;
    if (fs.existsSync(woven)) {
      const a = readPixels(path.join(coreRun, shot));
      const b = readPixels(woven);
      same =
        a.width === b.width && a.height === b.height && a.data.equals(b.data);
    }
    results.push({ name: `parity: ${shot}`, ok: same });
  }
}

// The line of a comparison with the change of all renderer calls of a
// case's main phase, one per compared pair: `[:main :global
// :renderer/call-elapsed] median change ...; percent P CI [LO, HI]`.
const changePattern =
  /^\[:main :global :renderer\/call-elapsed\] median change .*; percent (\S+) CI \[(\S+), (\S+)\]$/;

function checkSpeed(coreRun, wovenRun) {
  const report = run(
    "speed: compare",
    "node",
    [
      "target/performance/render-wasm/runner.js",
      "compare",
      path.join(coreRun, "run.transit"),
      path.join(wovenRun, "run.transit"),
      "--allow-build-differences",
      "--no-color",
    ],
    { cwd: path.join(repoDir, "frontend"), capture: true },
  );
  if (report === null) return;
  const pairs = report.split("\n").filter((line) => line.startsWith("Pair "));
  const changes = report
    .split("\n")
    .map((line) => line.match(changePattern))
    .filter(Boolean);
  if (changes.length === 0) {
    results.push({ name: "speed: no renderer timings to compare", ok: false });
    return;
  }
  changes.forEach(([, percent, low, high], index) => {
    const pair = pairs[index] ?? `case ${index + 1}`;
    const name = `speed: ${pair.replace(/^Pair /, "")} ${Number(percent).toFixed(2)}% [${Number(low).toFixed(2)}, ${Number(high).toFixed(2)}]`;
    results.push({ name, ok: !(Number(low) > budget) });
  });
}

fs.mkdirSync(outDir, { recursive: true });

if (
  weave() !== null &&
  buildRunner("core", path.join(repoDir, "frontend")) !== null &&
  buildRunner("woven", path.join(wovenDir, "frontend")) !== null
) {
  const coreRun = runCases("core", path.join(repoDir, "frontend"));
  // cargo builds the woven renderer apart from core's, as renderer.mjs does
  const wovenRun = runCases("woven", path.join(wovenDir, "frontend"), {
    CARGO_TARGET_DIR: path.join(
      repoDir,
      "tmp/kitchen/renderer-target/frontend",
    ),
  });
  if (coreRun && wovenRun) {
    checkParity(coreRun, wovenRun);
    checkSpeed(coreRun, wovenRun);
  }
}

console.log("\nKitchen render summary:");
for (const { name, ok } of results) {
  console.log(`  ${ok ? "pass" : "FAIL"}  ${name}`);
}
process.exit(results.length > 0 && results.every(({ ok }) => ok) ? 0 : 1);
