// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at http://mozilla.org/MPL/2.0/.
//
// Copyright (c) KALEIDOS SUBSIDIARY SL

// Kitchen release checks: compares the woven release build with core's,
// both made by `kitchen/scripts/build.mjs` (core's from a registry with
// no experiments). Run it inside the devenv:
//
//   node kitchen/scripts/check-release.mjs [--core DIR] [--woven DIR]
//     [--e2e] [--project default|render-wasm|ds] [--workers N]
//
// - Load-time check: `kitchen/checks/load-time.spec.js` records the
//   window's properties, storage keys and the listeners on window and
//   document on the dashboard, workspace and viewer of each bundle;
//   any difference fails. Experiments are off, so the woven build must
//   leave the same.
// - With --e2e, off-means-core: runs a Playwright project of core's
//   e2e suite (`default`, as CI does, unless --project says otherwise)
//   on each bundle and fails when a test fails on the woven bundle but
//   not on core's.
//
// Each run serves its tree's bundle on port 3000 through the e2e
// server, so only one runs at a time. Playwright is called directly:
// pnpm must never run in a release tree, which links core's
// node_modules.

import { spawnSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { parseArgs } from "node:util";

const { values: options } = parseArgs({
  options: {
    core: { type: "string", default: "tmp/kitchen/release-core" },
    woven: { type: "string", default: "tmp/kitchen/release" },
    e2e: { type: "boolean", default: false },
    workers: { type: "string", default: "2" },
    project: { type: "string", default: "default" },
  },
});

const repoDir = path.resolve(import.meta.dirname, "../..");
const specFile = path.join(repoDir, "kitchen/checks/load-time.spec.js");
const trees = {
  core: path.resolve(repoDir, options.core),
  woven: path.resolve(repoDir, options.woven),
};

function log(line) {
  console.log(`[kitchen check] ${line}`);
}

function playwright(tree, args, env = {}) {
  const frontendDir = path.join(tree, "frontend");
  log(`${path.relative(repoDir, tree)}: playwright ${args.join(" ")}`);
  return spawnSync(
    "node",
    ["node_modules/@playwright/test/cli.js", "test", ...args],
    {
      cwd: frontendDir,
      env: { ...process.env, ...env },
      stdio: ["ignore", "pipe", "inherit"],
      encoding: "utf8",
      maxBuffer: 256 * 1024 * 1024,
    },
  );
}

// ---- Load-time check

function getFingerprint(tree) {
  const spec = path.join(
    tree,
    "frontend/playwright/ui/specs/kitchen-load-time.spec.js",
  );
  const out = path.join(tree, "load-time.json");
  fs.copyFileSync(specFile, spec);
  fs.rmSync(out, { force: true });
  const result = playwright(
    tree,
    ["kitchen-load-time.spec.js", "--project=default", "--workers=1"],
    {
      KITCHEN_LOAD_OUT: out,
    },
  );
  fs.rmSync(spec);
  process.stdout.write(result.stdout);
  if (result.status !== 0 || !fs.existsSync(out)) {
    log(`load-time spec failed on ${path.relative(repoDir, tree)}`);
    process.exit(1);
  }
  return JSON.parse(fs.readFileSync(out, "utf8"));
}

function compareSets(label, core, woven) {
  const coreSet = new Set(core);
  const wovenSet = new Set(woven);
  return [
    ...woven.filter((x) => !coreSet.has(x)).map((x) => `${label}: added ${x}`),
    ...core
      .filter((x) => !wovenSet.has(x))
      .map((x) => `${label}: missing ${x}`),
  ];
}

function compareCounts(label, core, woven) {
  const types = new Set([...Object.keys(core), ...Object.keys(woven)]);
  return [...types]
    .filter((type) => (core[type] ?? 0) !== (woven[type] ?? 0))
    .map(
      (type) =>
        `${label}: ${type} listeners ${core[type] ?? 0} in core, ${woven[type] ?? 0} woven`,
    );
}

function compareFingerprints(core, woven) {
  return Object.keys(core).flatMap((page) => [
    ...compareSets(
      `${page} globals`,
      core[page].globals,
      woven[page]?.globals ?? [],
    ),
    ...compareSets(
      `${page} storage`,
      core[page].storage,
      woven[page]?.storage ?? [],
    ),
    ...compareCounts(
      `${page} window`,
      core[page].listeners.window,
      woven[page]?.listeners.window ?? {},
    ),
    ...compareCounts(
      `${page} document`,
      core[page].listeners.document,
      woven[page]?.listeners.document ?? {},
    ),
  ]);
}

const coreFingerprint = getFingerprint(trees.core);
const wovenFingerprint = getFingerprint(trees.woven);
const loadDifferences = compareFingerprints(coreFingerprint, wovenFingerprint);
for (const difference of loadDifferences) log(difference);
log(
  loadDifferences.length === 0
    ? `load-time check passed (${Object.keys(coreFingerprint).join(", ")})`
    : `load-time check failed: ${loadDifferences.length} differences`,
);

// ---- Off-means-core: core's e2e suite on both bundles

function runReport(tree, args) {
  const result = playwright(tree, [
    `--project=${options.project}`,
    "--reporter=json",
    ...args,
  ]);
  return JSON.parse(result.stdout);
}

// Returns the failed tests of a JSON report, by name, with the
// location that runs each one alone.
function getFailures(report) {
  const failures = new Map();
  const visit = (suite, titles) => {
    for (const spec of suite.specs ?? []) {
      const failed = spec.tests.some((t) =>
        t.results.some((r) => r.status === "failed" || r.status === "timedOut"),
      );
      if (failed) {
        failures.set(
          [...titles, spec.title].join(" › "),
          `${spec.file}:${spec.line}`,
        );
      }
    }
    for (const child of suite.suites ?? [])
      visit(child, [...titles, child.title]);
  };
  for (const suite of report.suites) visit(suite, [suite.title]);
  return failures;
}

function runSuite(tree) {
  const report = runReport(tree, [`--workers=${options.workers}`]);
  log(
    `${path.relative(repoDir, tree)}: ${report.stats.expected} passed, ` +
      `${report.stats.unexpected} failed, ${report.stats.flaky} flaky, ${report.stats.skipped} skipped`,
  );
  return getFailures(report);
}

// A test can fail under the load of a full run and pass alone: one
// that fails only on the woven bundle runs again three times there,
// alone, and counts only if it fails again.
function failsAgain(tree, location) {
  const report = runReport(tree, ["--workers=1", "--repeat-each=3", location]);
  return report.stats.unexpected > 0;
}

let e2eFailures = [];
if (options.e2e) {
  const coreFailures = runSuite(trees.core);
  const wovenOnly = [...runSuite(trees.woven)].filter(
    ([name]) => !coreFailures.has(name),
  );
  for (const [name, location] of wovenOnly) {
    if (failsAgain(trees.woven, location)) {
      e2eFailures.push(name);
      log(`fails only woven: ${name}`);
    } else {
      log(`flaky, passed 3 times alone: ${name}`);
    }
  }
  log(
    e2eFailures.length === 0
      ? "off-means-core e2e check passed"
      : `off-means-core e2e check failed: ${e2eFailures.length} tests`,
  );
}

process.exit(loadDifferences.length === 0 && e2eFailures.length === 0 ? 0 : 1);
