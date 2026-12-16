// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at http://mozilla.org/MPL/2.0/.
//
// Copyright (c) KALEIDOS SUBSIDIARY SL

// Kitchen conformance checks. Run it inside the devenv:
//
//   node kitchen/scripts/check-conformance.mjs [--registry FILE]
//     [--out DIR] [--compile] [--skip-own]
//
// - Kitchen's own tests, in core: the weaver's tests, the common
//   property tests (`common-tests.kitchen-test`) and the backend tests
//   (`backend-tests.kitchen-test`: save checks, removal, the
//   installed-experiments table and the kill switch). --skip-own skips
//   them.
// - All on: weaves every experiment of the registry and runs every
//   conformance suite the weaver generated
//   (`common/test/kitchen_conformance/`) and the experiments' own
//   common tests (`common/test/exp/<id>/`), and their frontend tests
//   (`frontend/test/exp/<id>/`), built with the frontend's test build,
//   with the plugin API suites (`frontend/test/kitchen_conformance/`).
//   The backend suites (`backend/test/kitchen_conformance/`) and the
//   experiments' own backend tests (`backend/test/exp/<id>/`) run
//   against isolated services.
// - Pairs: for each pair `kitchen pairs` prints (experiments that
//   override the same form, or one that requires the other), weaves
//   only the pair and what it requires, and runs their suites.
// - Each woven tree where an experiment brings Rust runs the
//   renderer's native tests, the experiments' own Rust tests included.
// - With --compile, each woven tree's frontend `main` and `worker`
//   builds are compiled too, into the tree's `target/kitchen-compile/`,
//   which checks that overrides of one form chain.
//
// Each run weaves into its own folder under --out, so the development
// tree (`tmp/kitchen/woven`) is left alone. Runs go one at a time,
// with capped heaps: the devenv has little memory. The script runs
// every check, then prints a summary and exits 1 when any failed.

import { spawnSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { parseArgs } from "node:util";
import * as renderer from "./renderer.mjs";

const { values: options } = parseArgs({
  options: {
    registry: {
      type: "string",
      default: "tmp/kitchen/penpot-kitchen-registry/registry.yaml",
    },
    out: { type: "string", default: "tmp/kitchen/check" },
    compile: { type: "boolean", default: false },
    "skip-own": { type: "boolean", default: false },
  },
});

const repoDir = path.resolve(import.meta.dirname, "../..");
const kitchenDir = path.join(repoDir, "kitchen");
const registry = path.resolve(repoDir, options.registry);
const outDir = path.resolve(repoDir, options.out);
const suitesFolder = "common/test/kitchen_conformance";
const testsFolder = "common/test/exp";
const frontendTestsFolder = "frontend/test/exp";
const pluginSuitesFolder = "frontend/test/kitchen_conformance";
const backendSuitesFolder = "backend/test/kitchen_conformance";
const backendTestsFolder = "backend/test/exp";
const results = [];

function log(line) {
  console.log(`[kitchen conformance] ${line}`);
}

function run(command, args, { cwd, capture = false } = {}) {
  log(`${path.relative(repoDir, cwd) || "."}: ${command} ${args.join(" ")}`);
  const result = spawnSync(command, args, {
    cwd,
    encoding: "utf8",
    stdio: capture ? ["ignore", "pipe", "inherit"] : "inherit",
  });
  if (result.error) throw result.error;
  return result;
}

function check(name, command, args, cwd) {
  const { status } = run(command, args, { cwd });
  results.push({ name, ok: status === 0 });
  return status === 0;
}

function weave(name, ids) {
  const out = path.join(outDir, name);
  const args = [
    "-M",
    "-m",
    "kitchen.main",
    "weave",
    "--registry",
    registry,
    "--out",
    out,
  ];
  if (ids) args.push("--only", ids.join(","));
  return check(`${name}: weave`, "clojure", args, kitchenDir) ? out : null;
}

// The conformance test namespaces of the experiments `ids` in the woven
// tree `out`, or all of them.
function getSuites(out, ids) {
  const folder = path.join(out, suitesFolder);
  if (!fs.existsSync(folder)) return [];
  return fs
    .readdirSync(folder)
    .filter((file) => file.endsWith("_test.cljc"))
    .map((file) => file.replace(/_test\.cljc$/, "").replaceAll("_", "-"))
    .filter((id) => !ids || ids.includes(id))
    .map((id) => `kitchen-conformance.${id}-test`);
}

// The namespaces of the experiments' own tests in the woven tree `out`,
// those of `ids` or all.
function getOwnTests(out, ids) {
  const folder = path.join(out, testsFolder);
  if (!fs.existsSync(folder)) return [];
  return fs
    .readdirSync(folder, { recursive: true })
    .filter((file) => file.endsWith("_test.cljc"))
    .filter((file) => {
      const id = file.split(path.sep)[0].replaceAll("_", "-");
      return !ids || ids.includes(id);
    })
    .map((file) =>
      `exp.${file.replace(/\.cljc$/, "")}`
        .replaceAll(path.sep, ".")
        .replaceAll("_", "-"),
    );
}

function runSuites(name, out, ids) {
  const suites = [...getSuites(out, ids), ...getOwnTests(out, ids)];
  if (suites.length === 0) {
    log(`${name}: no experiment with data or tests, nothing to run`);
    return;
  }
  check(
    `${name}: ${suites.join(", ")}`,
    "clojure",
    [
      "-J-Xmx2g",
      "-M:dev:test",
      ...suites.flatMap((suite) => ["--focus", suite]),
    ],
    path.join(out, "common"),
  );
}

// The namespaces of the experiments' own frontend tests in the woven
// tree `out`, those of `ids` or all, and their plugin API suites.
function getFrontendTests(out, ids) {
  const folder = path.join(out, frontendTestsFolder);
  const own = !fs.existsSync(folder)
    ? []
    : fs
        .readdirSync(folder, { recursive: true })
        .filter((file) => /_test\.clj[cs]$/.test(file))
        .filter((file) => {
          const id = file.split(path.sep)[0].replaceAll("_", "-");
          return !ids || ids.includes(id);
        })
        .map((file) =>
          `exp.${file.replace(/\.clj[cs]$/, "")}`
            .replaceAll(path.sep, ".")
            .replaceAll("_", "-"),
        );
  return [
    ...own,
    ...getGenerated(out, pluginSuitesFolder, "_plugin_test", ids),
  ];
}

// The generated suites in `folder` of the woven tree `out`, files named
// <id><suffix>.clj[cs], of the experiments `ids` or all.
function getGenerated(out, folder, suffix, ids) {
  const dir = path.join(out, folder);
  if (!fs.existsSync(dir)) return [];
  const pattern = new RegExp(`^(.+)${suffix}\\.clj[cs]?$`);
  return fs
    .readdirSync(dir)
    .map((file) => file.match(pattern))
    .filter(Boolean)
    .map(([, base]) => base.replaceAll("_", "-"))
    .filter((id) => !ids || ids.includes(id))
    .map((id) => `kitchen-conformance.${id}${suffix.replaceAll("_", "-")}`);
}

// The namespaces of the experiments' own backend tests in the woven
// tree `out`, those of `ids` or all.
function getBackendTests(out, ids) {
  const folder = path.join(out, backendTestsFolder);
  if (!fs.existsSync(folder)) return [];
  return fs
    .readdirSync(folder, { recursive: true })
    .filter((file) => file.endsWith("_test.clj"))
    .filter((file) => {
      const id = file.split(path.sep)[0].replaceAll("_", "-");
      return !ids || ids.includes(id);
    })
    .map((file) =>
      `exp.${file.replace(/\.clj$/, "")}`
        .replaceAll(path.sep, ".")
        .replaceAll("_", "-"),
    );
}

// Runs the backend suites and the experiments' own backend tests of the
// woven tree `out` against isolated services: `run-isolated` starts
// them for core's backend folder, so the command changes to the tree's.
function testBackend(name, out, ids) {
  const namespaces = [
    ...getGenerated(out, backendSuitesFolder, "_backend_test", ids),
    ...getBackendTests(out, ids),
  ];
  if (namespaces.length === 0) return;
  const focus = namespaces.map((namespace) => `--focus ${namespace}`);
  check(
    `${name}: ${namespaces.join(", ")}`,
    "./scripts/run-isolated",
    [
      "run",
      "--",
      "bash",
      "-c",
      `cd ${path.join(out, "backend")} && clojure -J-Xmx2g -M:dev:test ${focus.join(" ")}`,
    ],
    repoDir,
  );
}

// Builds the frontend's tests, with the experiments' that the weaver
// added to its runner, and runs those one namespace at a time: the
// runner focuses on one.
function testFrontend(name, out, ids) {
  const namespaces = getFrontendTests(out, ids);
  if (namespaces.length === 0) return;
  const frontendDir = path.join(out, "frontend");
  if (
    !check(
      `${name}: compile frontend tests`,
      "npx",
      ["shadow-cljs", "compile", "test"],
      frontendDir,
    )
  ) {
    return;
  }
  for (const namespace of namespaces) {
    check(
      `${name}: ${namespace}`,
      "node",
      ["target/tests/test.js", "--focus", namespace],
      frontendDir,
    );
  }
}

function testRenderer(name, out) {
  if (!renderer.hasRust(out)) return;
  log(`${name}: renderer tests`);
  results.push({ name: `${name}: renderer tests`, ok: renderer.test(out) });
}

// A woven tree's `resources/public` links to core's, which the dev
// tool serves: the builds write to the tree's own `target` instead, so
// a check doesn't replace the app the browser loads.
function compile(name, out) {
  if (!options.compile) return;
  const frontendDir = path.join(out, "frontend");
  const ok = ["main", "worker"].every(
    (build) =>
      run(
        "npx",
        [
          "shadow-cljs",
          "compile",
          build,
          "--config-merge",
          `{:output-dir "target/kitchen-compile/${build}/"}`,
        ],
        { cwd: frontendDir },
      ).status === 0,
  );
  results.push({ name: `${name}: compile main and worker`, ok });
}

function getPairs() {
  const { status, stdout } = run(
    "clojure",
    ["-M", "-m", "kitchen.main", "pairs", "--registry", registry],
    { cwd: kitchenDir, capture: true },
  );
  if (status !== 0) {
    results.push({ name: "pairs", ok: false });
    return [];
  }
  return stdout
    .split("\n")
    .filter((line) => line.trim() !== "")
    .map((line) => {
      const [ids, closure, reasons] = line.split("\t");
      return {
        ids: ids.split(" "),
        closure: closure.split(" "),
        reasons,
      };
    });
}

if (!options["skip-own"]) {
  check("own: weaver tests", "clojure", ["-M:test"], kitchenDir);
  check(
    "own: Rust helper tests",
    "cargo",
    ["test", "--quiet"],
    path.join(kitchenDir, "rust"),
  );
  check(
    "own: common property tests",
    "clojure",
    ["-J-Xmx2g", "-M:dev:test", "--focus", "common-tests.kitchen-test"],
    path.join(repoDir, "common"),
  );
  check(
    "own: backend tests",
    "../scripts/run-isolated",
    [
      "run",
      "--",
      "clojure",
      "-J-Xmx2g",
      "-M:dev:test",
      "--focus",
      "backend-tests.kitchen-test",
    ],
    path.join(repoDir, "backend"),
  );
}

const allOut = weave("all");
if (allOut) {
  runSuites("all", allOut, null);
  testBackend("all", allOut, null);
  testFrontend("all", allOut, null);
  testRenderer("all", allOut);
  compile("all", allOut);
}

for (const { ids, closure, reasons } of getPairs()) {
  const name = `pair-${ids.join("--")}`;
  log(`${name}: ${reasons}`);
  const out = weave(name, closure);
  if (out) {
    runSuites(name, out, closure);
    testBackend(name, out, closure);
    testFrontend(name, out, closure);
    testRenderer(name, out);
    compile(name, out);
  }
}

console.log("\nKitchen conformance summary:");
for (const { name, ok } of results) {
  console.log(`  ${ok ? "pass" : "FAIL"}  ${name}`);
}
process.exit(results.every(({ ok }) => ok) ? 0 : 1);
