// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at http://mozilla.org/MPL/2.0/.
//
// Copyright (c) KALEIDOS SUBSIDIARY SL

// Our CLJS test suite already covers the internals:
// - runner_test.cljs tests parse-args,
// - build_test.cljs tests preparation with fake compilers,
// - feature_comparison_test.cljs tests orchestration.
// Those compile to an :esm bundle with :runtime :custom and run in-process from
// target/performance-tests/test.js.
//
// It cannot test the assembled executable, so here we test:
// - exit codes of the real process, including 130/143 for SIGINT/SIGTERM,
// - stdout and stderr separation as the shell sees it,
// - that runner.js finds commands.js next to itself,
// - that help, compare, and merge never load execution dependencies,
// - release-compiled file and manifest behavior on the real filesystem,

// Opt-in: build the release runner and the test bundle first:
//
//   pnpm run build:renderer-benchmarks:runner
//   pnpm run build:renderer-benchmarks:tests
//   RENDER_WASM_RUNNER_BOOT=target/performance/render-wasm/runner.js \
//     node --test test/performance_tests/render_wasm/cli_integration.js
//
// The normal unit test build does not build this CLI.

import assert from "node:assert/strict";
import { execFile, spawn, spawnSync } from "node:child_process";
import { once } from "node:events";
import { setTimeout as pause } from "node:timers/promises";
import { createHash, randomUUID } from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { before, test } from "node:test";
import { pathToFileURL } from "node:url";
import { promisify } from "node:util";

const execute = promisify(execFile);
const testOptions = { timeout: 60000 };
let bootstrap;
let frontendRoot;
let transit;

before(async () => {
  assert.ok(
    process.env.RENDER_WASM_RUNNER_BOOT,
    "Set RENDER_WASM_RUNNER_BOOT to the release-compiled runner.js",
  );
  bootstrap = path.resolve(process.env.RENDER_WASM_RUNNER_BOOT);
  assert.ok(
    fs.existsSync(bootstrap) && fs.statSync(bootstrap).isFile(),
    "Run pnpm run build:renderer-benchmarks:runner before the CLI tests",
  );
  bootstrap = fs.realpathSync(bootstrap);
  frontendRoot = path.resolve(path.dirname(bootstrap), "../../..");
  assert.ok(fs.statSync(path.join(frontendRoot, "deps.edn")).isFile());
  assert.ok(
    fs
      .statSync(
        path.join(frontendRoot, "performance", "benches", "render_wasm"),
      )
      .isDirectory(),
  );
  assert.ok(fs.statSync(path.join(frontendRoot, "node_modules")).isDirectory());

  // Load the actual Transit JS library emitted by Shadow, without starting
  // either the CLJS test runner or the production CLI in this process.
  const transitModule = path.join(
    frontendRoot,
    "target/performance-tests/cljs-runtime/com.cognitect.transit.js",
  );
  assert.ok(
    fs.existsSync(transitModule),
    "Run pnpm run build:renderer-benchmarks:tests before the CLI tests",
  );
  await import(pathToFileURL(transitModule).href);
  transit = globalThis.com.cognitect.transit;
});

function createFrontend(t) {
  const temporary = fs.mkdtempSync(path.join(os.tmpdir(), "render-wasm-cli-"));
  t.after(() => fs.rmSync(temporary, { recursive: true, force: true }));
  const root = path.join(temporary, "frontend");
  const managed = path.join(root, "target", "performance", "render-wasm");
  const renderer = path.join(temporary, "render-wasm");
  const runner = path.join(managed, "runner.js");
  fs.mkdirSync(path.join(root, "performance", "benches", "render_wasm"), {
    recursive: true,
  });
  fs.writeFileSync(path.join(root, "deps.edn"), "{}\n");
  fs.writeFileSync(path.join(root, "package.json"), '{"type":"module"}\n');
  fs.mkdirSync(managed, { recursive: true });
  fs.copyFileSync(bootstrap, runner);
  fs.copyFileSync(
    path.join(path.dirname(bootstrap), "commands.js"),
    path.join(managed, "commands.js"),
  );
  fs.symlinkSync(
    path.join(frontendRoot, "node_modules"),
    path.join(root, "node_modules"),
    "dir",
  );
  fs.mkdirSync(renderer);
  fs.mkdirSync(path.join(managed, "compiler-cache"));
  fs.writeFileSync(
    path.join(managed, "compiler-cache", "retained.cache"),
    "cache\n",
  );
  return {
    managed,
    runner,
    compiler: path.join(renderer, "build"),
    rendererRoot: renderer,
    builds: path.join(managed, "builds"),
    runs: path.join(managed, "runs"),
    comparisons: path.join(managed, "feature-comparisons"),
    env: {},
  };
}

function writeOfflineGuard(file) {
  fs.writeFileSync(
    file,
    `
    const Module = require("node:module");
    const blocked = new Set(["playwright", "http", "node:http", "child_process", "node:child_process"]);
    const message = (id) => "Offline command imported execution dependency: " + id;
    const load = Module._load;
    Module._load = function (id, ...args) {
      if (blocked.has(id)) throw new Error(message(id));
      return load.call(this, id, ...args);
    };
    Module.registerHooks({
      resolve(specifier, context, nextResolve) {
        if (blocked.has(specifier)) throw new Error(message(specifier));
        return nextResolve(specifier, context);
      },
    });
  `,
  );
}

async function runCli(fixture, args) {
  try {
    const output = await execute(
      process.execPath,
      [...(fixture.nodeArgs ?? []), fixture.runner, ...args],
      {
        cwd: os.tmpdir(),
        encoding: "utf8",
        timeout: fixture.timeout ?? 15000,
        killSignal: "SIGKILL",
        maxBuffer: 1024 * 1024,
        env: { ...process.env, ...fixture.env },
      },
    );
    return { exitCode: 0, ...output };
  } catch (error) {
    // A timeout, signal or spawn failure must fail the test, rather than
    // masquerade as the expected nonzero CLI exit.
    if (!Number.isInteger(error.code) || error.killed || error.signal) {
      throw error;
    }
    return {
      exitCode: error.code,
      stdout: error.stdout,
      stderr: error.stderr,
    };
  }
}

function readManifest(file) {
  return transit.reader("json").read(fs.readFileSync(file, "utf8"));
}

function requestText(command, options, color = "never") {
  const k = transit.keyword;
  return transit.writer("json").write(transit.map([
    k("command"), command,
    k("console"), transit.map([k("level"), k("info"), k("color"), k(color)]),
    k("options"), transit.map(Object.entries(options).flatMap(([key, value]) => [k(key), value])),
  ]));
}

test("deferred transport carries a complete request and numeric status", testOptions, async (t) => {
  const fixture = createFrontend(t);
  const capture = path.join(fixture.managed, "request.transit");
  fs.writeFileSync(path.join(fixture.managed, "commands.js"), `
    import fs from "node:fs";
    export function execute(text) {
      if (typeof text !== "string") throw new Error("expected Transit text");
      fs.writeFileSync(${JSON.stringify(capture)}, text);
      return Promise.resolve(37);
    }
  `);
  const result = await runCli(fixture, [
    "run", "--build", "ready", "--warmups", "0", "--quiet", "--no-color", "--memory",
    "--browser", "firefox", "--browser", "chromium",
  ]);
  assert.equal(result.exitCode, 37, result.stderr);
  const k = transit.keyword;
  const request = readManifest(capture);
  assert.equal(request.get(k("command")), "run");
  assert.equal(request.get(k("console")).get(k("level")).toString(), ":warn");
  assert.equal(request.get(k("console")).get(k("color")).toString(), ":never");
  const options = request.get(k("options"));
  assert.equal(options.get(k("build")).get(k("kind")).toString(), ":existing");
  assert.equal(options.get(k("build")).get(k("id")), "ready");
  assert.equal(options.get(k("warmups")), 0);
  assert.equal(options.get(k("memory")), true);
  assert.equal(options.get(k("repetitions")), 10);
  assert.equal(options.get(k("startup-timeout-ms")), 30000);
  assert.deepEqual(options.get(k("browsers")).map(String), [":firefox", ":chromium"]);
});

test("decoded requests reject incomplete, unsupported and policy-invalid commands before acquisition", testOptions, async (t) => {
  const fixture = createFrontend(t);
  fs.unlinkSync(path.resolve(fixture.managed, "../../../deps.edn"));
  const entry = path.join(fixture.managed, "receive.js");
  fs.writeFileSync(entry, `
    import { execute } from "./commands.js";
    const code = await execute(process.env.COMMAND_REQUEST);
    process.exitCode = code;
  `);
  const before = tree(fixture.managed);
  const k = transit.keyword;
  const measurement = { browsers: [k("chromium")], seed: 42, filter: null, warmups: 3, repetitions: 10,
    "timeout-ms": 30000, "startup-timeout-ms": 30000, "output-dir": null,
    screenshots: false, memory: false, "require-gpu": false };
  const ab = { ...measurement, features: ["a"], "max-features": 3, confirm: false,
    "dry-run": false, "build-timeout-ms": 300000, "allow-build-differences": false,
    "allow-scene-differences": false, "allow-all-differences": false };
  const build = { "default-features": true, features: [], "build-timeout-ms": 300000 };
  for (const [text, diagnostic] of [
    ["invalid Transit", /JSON/],
    [requestText("build", {}), /default-features|build-timeout-ms/],
    [requestText("purge", { target: k("all") }, "always"), /unsupported-command/],
    [requestText("build", { ...build, features: ["profile"] }), /diagnostic-features/],
    [requestText("run", { ...measurement, remove: false,
      build: transit.map([k("kind"), k("prepare"), ...Object.entries({ ...build, features: ["stats"] }).flatMap(([key, value]) => [k(key), value])]) }), /diagnostic-features/],
    [requestText("ab", ab), /confirmation-required/],
    [requestText("ab", { ...ab, features: ["a", "b"], "max-features": 1, "dry-run": true }), /too-many-features/],
  ]) {
    fixture.env.COMMAND_REQUEST = text;
    const result = await runCli({ ...fixture, runner: entry }, []);
    assert.equal(result.exitCode, 1, result.stderr);
    assert.equal(result.stdout, "");
    assert.match(result.stderr, diagnostic);
    assert.equal((result.stderr.match(/✖/g) ?? []).length, 1);
    assert.deepEqual(tree(fixture.managed), before);
  }
});

test("final publication failures select a failing status in local and deferred commands", testOptions, async (t) => {
  for (const command of [["--help"], ["build"]]) {
    const fixture = createFrontend(t);
    if (command[0] === "build") installPreparedCompiler(fixture, false);
    const guard = path.join(fixture.managed, "writer.cjs");
    fs.writeFileSync(guard, `process.stdout.write = () => { throw new Error("publication unavailable"); };`);
    fixture.nodeArgs = ["--require", guard];
    const result = await runCli(fixture, command);
    assert.equal(result.exitCode, 1, result.stderr);
    assert.match(result.stderr, /publication unavailable/);
    assert.equal((result.stderr.match(/✖/g) ?? []).length, 1);
    if (command[0] === "build") {
      const [id] = fs.readdirSync(fixture.builds);
      assert.equal(readManifest(path.join(fixture.builds, id, "build.transit")).get(transit.keyword("status")).toString(), ":ready");
    }
  }
});

test("merge and purge execute with unavailable process, HTTP and browser dependencies", testOptions, async (t) => {
  const fixture = createFrontend(t);
  const guard = path.join(fixture.managed, "offline.cjs");
  writeOfflineGuard(guard);
  fixture.nodeArgs = ["--require", guard];
  const base = path.join(fixture.managed, "base.transit");
  const additional = path.join(fixture.managed, "additional.transit");
  for (const [file, runId, value] of [[base, "base", 10], [additional, "additional", 12]]) {
    fs.writeFileSync(file, runFixtureText({ runId, caseId: "case/load", value, gitSha: "same" }));
  }
  const merged = await runCli(fixture, ["merge", base, additional]);
  assert.equal(merged.exitCode, 0, merged.stderr);
  assert.match(merged.stdout, /^Run .+\nOutput .+\n$/);
  seedBuilds(fixture);
  const purged = await runCli(fixture, ["purge", "builds"]);
  assert.equal(purged.exitCode, 0, purged.stderr);
  for (const id of fs.readdirSync(fixture.builds)) {
    assert.deepEqual(fs.readdirSync(path.join(fixture.builds, id)), ["keep.txt"]);
  }
});

function manifestText(id, status, type) {
  const k = transit.keyword;
  return transit
    .writer("json")
    .write(
      transit.map([k("type"), k(type), k("id"), id, k("status"), k(status)]),
    );
}

function seedBuilds(fixture) {
  for (const status of ["building", "failed", "ready"]) {
    const id = randomUUID();
    const directory = path.join(fixture.builds, id);
    fs.mkdirSync(directory, { recursive: true });
    fs.writeFileSync(
      path.join(directory, "build.transit"),
      manifestText(id, status, "renderer-build"),
    );
    fs.writeFileSync(path.join(directory, "build.log"), `${status} build\n`);
    fs.writeFileSync(path.join(directory, "keep.txt"), "keep\n");
  }
}

function seedRuns(fixture) {
  for (const status of ["complete", "failed"]) {
    const id = randomUUID();
    const directory = path.join(fixture.runs, id);
    fs.mkdirSync(directory, { recursive: true });
    fs.writeFileSync(
      path.join(directory, "run.transit"),
      `${status} run output\n`,
    );
    fs.writeFileSync(path.join(directory, "run.log"), "run\n");
    fs.writeFileSync(path.join(directory, "case-load.PNG"), "screenshot\n");
    fs.writeFileSync(path.join(directory, "keep.txt"), "keep\n");
  }
}

function seedComparisons(fixture) {
  const id = randomUUID();
  const directory = path.join(fixture.comparisons, id);
  const config = path.join(directory, "configs", "00");
  const edges = path.join(directory, "comparisons");
  fs.mkdirSync(config, { recursive: true });
  fs.mkdirSync(edges, { recursive: true });
  fs.mkdirSync(path.join(config, "shot.PNG"), { recursive: true });
  fs.writeFileSync(
    path.join(directory, "feature-comparison.transit"),
    "comparison\n",
  );
  fs.writeFileSync(
    path.join(directory, "feature-comparison.log"),
    "progress\n",
  );
  fs.writeFileSync(path.join(directory, "keep.txt"), "keep\n");
  for (const file of ["run.transit", "run.log", "case-load.PNG"]) {
    fs.writeFileSync(path.join(config, file), "configuration output\n");
  }
  fs.writeFileSync(path.join(config, "keep.txt"), "keep\n");
  fs.writeFileSync(path.join(config, "shot.PNG", "keep.txt"), "keep\n");
  for (const file of ["00__10.transit", "keep.txt"]) {
    fs.writeFileSync(path.join(edges, file), "edge output\n");
  }
  fs.writeFileSync(path.join(fixture.comparisons, "keep.txt"), "keep\n");
}

function installCargoMetadata(fixture, definitions) {
  const manifest = path.join(fixture.rendererRoot, "Cargo.toml");
  const bin = path.join(path.dirname(fixture.rendererRoot), "fixture-bin");
  const metadata = path.join(fixture.rendererRoot, "metadata.json");
  const cargo = path.join(bin, "cargo");
  fs.writeFileSync(
    manifest,
    "[package]\nname = 'fixture'\nversion = '0.1.0'\n",
  );
  fs.writeFileSync(
    path.join(fixture.rendererRoot, "Cargo.lock"),
    "version = 4\n",
  );
  fs.mkdirSync(bin, { recursive: true });
  fs.writeFileSync(
    metadata,
    JSON.stringify({
      packages: [{ manifest_path: manifest, features: definitions }],
    }),
  );
  fs.writeFileSync(
    cargo,
    `#!/usr/bin/env node\nconst fs = require("node:fs");\nprocess.stdout.write(fs.readFileSync(process.env.CARGO_METADATA_FIXTURE, "utf8"));\n`,
    { mode: 0o755 },
  );
  fixture.env.PATH = `${bin}${path.delimiter}${process.env.PATH}`;
  fixture.env.CARGO_METADATA_FIXTURE = metadata;
  return cargo;
}

function installClojure(fixture, script) {
  const bin = path.join(fixture.rendererRoot, "fixture-bin");
  const basePath = fixture.env.PATH ?? process.env.PATH;
  fs.mkdirSync(bin, { recursive: true });
  fs.writeFileSync(path.join(bin, "clojure"), script, { mode: 0o755 });
  fixture.env.PATH = `${bin}${path.delimiter}${basePath}`;
}

const preparedCompilerFont = "WorkSans-Regular.ttf";

function installPreparedCompiler(fixture, breakLog, identityId = null) {
  const k = transit.keyword;
  const m = (pairs) => transit.map(pairs);
  const marker = "RENDER_FIXTURE_BUILD_ID";
  const identity = transit
    .writer("json")
    .write(
      m([k("build-id"), identityId ?? marker, k("cljs-profile-marks"), false]),
    );
  const font = m([
    k("file"),
    preparedCompilerFont,
    k("family-id"),
    transit.uuid("852b51d2-8ea2-4719-8aa1-e75eb687c70b"),
    k("weight"),
    400,
    k("style"),
    k("normal"),
  ]);
  const descriptor = m([
    k("id"),
    k("fixture/load"),
    k("scene"),
    k("fixture"),
    k("scene-description"),
    "fixture",
    k("scene-seed"),
    42,
    k("params"),
    m([k("font-fixtures"), [font]]),
    k("view"),
    m([k("scale"), 1, k("x"), 0, k("y"), 0]),
    k("context"),
    k("fresh"),
    k("preparation"),
    m([]),
  ]);
  const catalog = transit
    .writer("json")
    .write(m([k("build-id"), identityId ?? marker, k("cases"), [descriptor]]));
  const frontend = path.resolve(fixture.managed, "../../..");
  const fonts = path.join(frontend, "resources", "fonts");
  fs.mkdirSync(fonts, { recursive: true });
  fs.copyFileSync(
    path.join(frontendRoot, "resources", "fonts", preparedCompilerFont),
    path.join(fonts, preparedCompilerFont),
  );
  const host = path.join(
    frontend,
    "performance",
    "benches",
    "render_wasm",
    "browser",
  );
  fs.mkdirSync(host, { recursive: true });
  fs.writeFileSync(path.join(host, "index.html"), "<html></html>");
  fs.writeFileSync(
    fixture.compiler,
    `#!/usr/bin/env node
const fs = require('node:fs'); const path = require('node:path');
fs.writeFileSync(process.env.RENDER_WASM_BUILD_INFO, JSON.stringify({features: ['default'], profile: {opt_level: '3', debug_assertions: false}}));
for (const file of ['render-wasm.js', 'render-wasm.wasm', 'shared.js']) fs.writeFileSync(path.join(process.env.FRONTEND_DEST, file), 'fixture');
`,
    { mode: 0o755 },
  );
  installClojure(
    fixture,
    `#!/usr/bin/env node
const fs = require('node:fs'); const path = require('node:path');
const id = process.env.RENDER_BENCH_BUILD_ID;
const identity = ${JSON.stringify(identity)}.replaceAll(${JSON.stringify(marker)}, id);
const catalog = ${JSON.stringify(catalog)}.replaceAll(${JSON.stringify(marker)}, id);
fs.writeFileSync(path.join(process.env.RENDER_BENCH_CASES_DIR, 'cases.js'), 'export function buildIdentity() {return ' + JSON.stringify(identity) + ';} export function collectCases() {return ' + JSON.stringify(catalog) + ';}');
const log = path.join(process.env.RENDER_BENCH_CASES_DIR, 'build.log');
const sabotage = ${breakLog ? "'fs.unlinkSync(' + JSON.stringify(log) + '); fs.mkdirSync(' + JSON.stringify(log) + ');'" : "''"};
fs.writeFileSync(path.join(process.env.RENDER_BENCH_BROWSER_DIR, 'browser.js'), 'import fs from "node:fs"; export default {buildIdentity() {' + sabotage + 'return ' + JSON.stringify(identity) + ';}};');
`,
  );
}


test("unresolved compiler ownership exits while retaining its build and lock", testOptions, async (t) => {
  for (const [command, interrupt] of [["build", null], ["run", "SIGINT"], ["ab", "SIGTERM"]]) {
    const fixture = createFrontend(t);
    if (command === "ab") installCargoMetadata(fixture, { default: [], a: [] });
    const groupFile = path.join(fixture.managed, "compiler-group.pid");
    const signalsFile = path.join(fixture.managed, "termination-signals.log");
    const lockFile = path.join(fixture.rendererRoot, "compiler.lock");
    const guard = path.join(fixture.managed, "unresolved-process.cjs");
    fs.writeFileSync(fixture.compiler, `#!/usr/bin/env node
const fs = require("node:fs");
const path = require("node:path");
const { spawn } = require("node:child_process");
fs.writeFileSync(path.join(process.env.FRONTEND_DEST, "partial.js"), "retained compiler output");
const worker = spawn("flock", ["--exclusive", ${JSON.stringify(lockFile)}, process.execPath, "-e",
  "process.stdout.write('compiler ready'); setInterval(() => {}, 1000);"], { stdio: "inherit" });
worker.on("exit", (code) => { process.exitCode = code; });
`, { mode: 0o755 });
    fs.writeFileSync(guard, `
const fs = require("node:fs");
const cp = require("node:child_process");
const spawn = cp.spawn;
const kill = process.kill;
const interrupt = ${JSON.stringify(interrupt)};
let group;
cp.spawn = function (command, ...args) {
  const child = spawn.call(this, command, ...args);
  if (command === ${JSON.stringify(fixture.compiler)} && child.pid) {
    group = child.pid;
    fs.writeFileSync(${JSON.stringify(groupFile)}, String(group));
    if (interrupt) child.stdout.once("data", () => process.kill(process.pid, interrupt));
  }
  return child;
};
process.kill = function (pid, signal) {
  if (pid === -group && ["SIGTERM", "SIGKILL"].includes(signal)) {
    fs.appendFileSync(${JSON.stringify(signalsFile)}, signal + "\\n");
    return true;
  }
  return kill.apply(this, arguments);
};
require("node:module").syncBuiltinESMExports();
`);
    fixture.nodeArgs = ["--require", guard];
    const args = command === "ab" ? ["ab", "--features", "a", "--filter", "rects/load"] : [command];
    if (!interrupt) args.push("--build-timeout-ms", "1000");
    if (command === "run") args.push("--remove");
    args.push("--no-color");
    try {
      const result = await runCli(fixture, args);
      assert.equal(result.exitCode, interrupt === "SIGINT" ? 130 : interrupt === "SIGTERM" ? 143 : 1, result.stderr);
      assert.match(result.stderr, /unresolved/);
      assert.match(result.stderr, /pgid/);
      assert.ok(result.stderr.includes(fixture.compiler), result.stderr);
      assert.deepEqual(fs.readFileSync(signalsFile, "utf8").trim().split("\n"), ["SIGTERM", "SIGKILL"]);
      const group = Number(fs.readFileSync(groupFile, "utf8"));
      assert.ok(process.kill(group, 0));
      assert.equal(spawnSync("flock", ["--nonblock", lockFile, "true"], { timeout: 1000 }).status, 1);
      const ids = fs.readdirSync(fixture.builds);
      assert.equal(ids.length, 1);
      const directory = path.join(fixture.builds, ids[0]);
      const manifest = readManifest(path.join(directory, "build.transit"));
      assert.equal(manifest.get(transit.keyword("status")).toString(), ":failed");
      assert.equal(manifest.get(transit.keyword("failure")).get(transit.keyword("unresolved-process")), true);
      assert.equal(fs.readFileSync(path.join(directory, "renderer", "partial.js"), "utf8"), "retained compiler output");
      if (command === "ab") {
        const k = transit.keyword;
        const [id] = fs.readdirSync(fixture.comparisons);
        const comparison = readManifest(path.join(fixture.comparisons, id, "feature-comparison.transit"));
        assert.equal(comparison.get(k("status")).toString(), ":interrupted");
        assert.deepEqual(comparison.get(k("configurations")).map((entry) => entry.get(k("status")).toString()),
          [":failed", ":unattempted"]);
        assert.deepEqual(comparison.get(k("edges")).map((entry) => entry.get(k("status")).toString()), [":unattempted"]);
      }
    } finally {
      if (fs.existsSync(groupFile)) {
        const group = Number(fs.readFileSync(groupFile, "utf8"));
        assert.ok(Number.isSafeInteger(group) && group > 0);
        try {
          process.kill(-group, "SIGKILL");
        } catch (error) {
          if (error.code !== "ESRCH") throw error;
        }
        const deadline = Date.now() + 3000;
        while (spawnSync("flock", ["--nonblock", lockFile, "true"], { timeout: 1000 }).status === 1) {
          assert.ok(Date.now() < deadline, "Owned fixture lock did not release");
          await pause(10);
        }
      }
    }
  }
});

function runFixtureText({
  runId,
  caseId,
  value,
  environment = { node: "v24" },
  mode = "release",
  features = [],
  scene = "case",
  sceneSeed = 7,
  count = 10,
  fingerprint = "a".repeat(64),
  view = { scale: 1, x: 0, y: 0 },
  context = "fresh",
  warmups = 0,
  repetitions = 1,
  gitSha = runId,
}) {
  const k = transit.keyword;
  const map = (pairs) => transit.map(pairs);
  const event = map([
    k("command"), k("fixture/work"),
    k("metrics"), map([k("command/elapsed"), [value]]),
  ]);
  const preparation = map([
    k("preparation-id"),
    `${runId}-preparation`,
    k("case-id"),
    k(caseId),
    k("warmup?"),
    false,
    k("fingerprint"),
    map([k("algorithm"), k("sha-256"), k("digest"), fingerprint]),
    k("effective-graphics"),
    map([k("webgl2"), true]),
    k("diagnostics"),
    map([]),
    k("phases"),
    [map([
      k("phase"), k("preparation"),
      k("preparation-id"), `${runId}-preparation`,
      k("outcome"), k("completed"),
      k("events"), [],
    ])],
  ]);
  const makeAttempt = (attemptId, warmup) =>
    map([
      k("attempt-id"),
      attemptId,
      k("case-id"),
      k(caseId),
      k("preparation-id"),
      `${runId}-preparation`,
      k("warmup?"),
      warmup,
      k("outcome"),
      k("completed"),
      k("phases"),
      [map([
        k("phase"), k("main"),
        k("preparation-id"), `${runId}-preparation`,
        k("outcome"), k("completed"),
        k("events"), [event],
      ])],
    ]);
  const attempts = [
    ...Array.from({ length: warmups }, (_, index) => makeAttempt(index, true)),
    ...Array.from({ length: repetitions }, (_, index) =>
      makeAttempt(warmups + index, false),
    ),
  ];
  const record = map([
    k("type"),
    k("run-record"),
    k("run-id"),
    runId,
    k("started-at"),
    "2026-10-26T00:00:00.000Z",
    k("ended-at"),
    "2026-10-26T00:01:00.000Z",
    k("plan"),
    map([
      k("cases"),
      [
        map([
          k("id"),
          k(caseId),
          k("scene"),
          k(scene),
          k("scene-seed"),
          sceneSeed,
          k("params"),
          map([k("count"), count]),
          k("view"),
          map(Object.entries(view).flatMap(([key, entry]) => [k(key), entry])),
          k("context"),
          k(context),
          k("preparation"),
          map([]),
        ]),
      ],
      k("warmups"),
      warmups,
      k("repetitions"),
      repetitions,
      k("memory"),
      false,
      k("timeout-policy"),
      map([k("case-ms"), 30000]),
    ]),
    k("metadata"),
    map([
      k("git"),
      map([k("sha"), gitSha, k("dirty"), false]),
      k("build"),
      map([
        k("functional"),
        map([k("mode"), k(mode), k("features"), features]),
      ]),
      k("environment"),
      map(
        Object.entries(environment).flatMap(([key, entry]) => [k(key), entry]),
      ),
      k("scored?"),
      true,
      k("diagnostics"),
      map([]),
    ]),
    k("analysis"),
    map([
      k("draws"),
      2000,
      k("seed"),
      1885695600,
      k("confidence"),
      0.95,
      k("min-ci"),
      10,
      k("min-p95"),
      100,
      k("min-p99"),
      500,
    ]),
    k("quantities"),
    map([k("command/elapsed"), map([k("unit"), k("ms")])]),
    k("preparations"),
    [preparation],
    k("attempts"),
    attempts,
    k("case-outcomes"),
    map([k(caseId), map([k("outcome"), k("completed")])]),
    k("remaining"),
    map([k(caseId), map([k("warmups"), 0, k("repetitions"), 0])]),
    k("termination"),
    map([k("reason"), k("completed")]),
  ]);
  return transit.writer("json").write(record);
}

function tree(directory) {
  return fs
    .readdirSync(directory, { withFileTypes: true })
    .sort((a, b) => a.name.localeCompare(b.name))
    .map((entry) => {
      const file = path.join(directory, entry.name);
      return [
        entry.name,
        entry.isDirectory() ? tree(file) : fs.readFileSync(file),
      ];
    });
}

const failingCompiler = `#!/usr/bin/env node
const fs = require("node:fs");
const path = require("node:path");
const directory = path.dirname(process.env.FRONTEND_DEST);
fs.copyFileSync(
  path.join(directory, "build.transit"),
  path.join(directory, "before-compiler.transit")
);
fs.writeFileSync(
  path.join(process.env.FRONTEND_DEST, "partial.js"),
  "partial renderer output\\n"
);
process.stdout.write("compiler stdout before failure\\n");
process.stderr.write("compiler stderr before failure\\n");
process.exitCode = 23;
`;

test(
  "build prints its allocation and one failure block with retained compiler evidence",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    fs.writeFileSync(fixture.compiler, failingCompiler, { mode: 0o755 });

    const args = ["build", "--build-timeout-ms", "10000"];
    const result = await runCli(fixture, args);
    assert.equal(result.exitCode, 1);
    const [buildLine] = result.stdout.trim().split("\n");
    const id = buildLine.slice("Build ".length);
    assert.match(
      id,
      /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i,
    );
    assert.equal(
      result.stdout,
      `Build ${id}\nOutput ${path.join(fixture.builds, id)}\n`,
    );
    assert.deepEqual(fs.readdirSync(fixture.builds), [id]);

    const directory = path.join(fixture.builds, id);
    const logPath = path.join(directory, "build.log");
    const initial = readManifest(
      path.join(directory, "before-compiler.transit"),
    );
    const manifest = readManifest(path.join(directory, "build.transit"));
    const k = transit.keyword;
    assert.equal(initial.get(k("id")), id);
    assert.equal(initial.get(k("status")).toString(), ":building");
    assert.equal(manifest.get(k("id")), id);
    assert.equal(manifest.get(k("status")).toString(), ":failed");
    const failure = manifest.get(k("failure"));
    assert.equal(failure.get(k("phase")), "renderer");
    assert.equal(failure.get(k("exit-code")), 23);
    assert.equal(failure.get(k("command")), fixture.compiler);
    assert.equal(
      failure.get(k("cause"))[0].get(k("type")).toString(),
      ":process-exit",
    );
    assert.equal(
      fs.readFileSync(path.join(directory, "renderer", "partial.js"), "utf8"),
      "partial renderer output\n",
    );

    const log = fs.readFileSync(logPath, "utf8");
    for (const output of [log, result.stderr]) {
      assert.ok(output.includes("compiler stdout before failure\n"));
      assert.ok(output.includes("compiler stderr before failure\n"));
    }
    assert.match(result.stderr, /renderer build preparation failed/);
    assert.match(
      result.stderr,
      /type\s+:benches.render-wasm.node.runner.build\/preparation-failed/,
    );
    assert.match(result.stderr, new RegExp(`build\\s+${id}`));
    assert.ok(result.stderr.includes(logPath));
    assert.match(result.stderr, /phase\s+:renderer/);
    assert.match(result.stderr, /exit-code\s+23/);
    assert.ok(result.stderr.includes(fixture.compiler), result.stderr);
    assert.equal(result.stderr.split("✖ ").length - 1, 1);
    assert.doesNotMatch(result.stderr, /^compiler (stdout|stderr)/m);
    assert.match(log, /✖ renderer build preparation failed/);
  },
);

test(
  "build retains selected and loaded identities in saved and terminal failures",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    const actualId = `other\n\u001b${"x".repeat(2048)}`;
    installPreparedCompiler(fixture, false, actualId);

    const result = await runCli(fixture, [
      "build",
      "--no-color",
      "--build-timeout-ms",
      "10000",
    ]);

    assert.equal(result.exitCode, 1, result.stderr);
    const id = result.stdout.match(/^Build ([0-9a-f-]+)$/m)?.[1];
    assert.ok(id, result.stdout);
    const k = transit.keyword;
    const manifest = readManifest(
      path.join(fixture.builds, id, "build.transit"),
    );
    const failure = manifest.get(k("failure"));
    assert.equal(manifest.get(k("status")).toString(), ":failed");
    assert.equal(failure.get(k("phase")), "identity");
    assert.equal(
      failure.get(k("cause"))[0].get(k("type")).toString(),
      ":benches.render-wasm.identity/mismatch",
    );
    assert.equal(failure.get(k("expected-id")), id);
    assert.equal(failure.get(k("actual-id")), actualId.slice(0, 1024));
    assert.match(result.stderr, new RegExp(`expected-id\\s+"${id}"`));
    const actualField = result.stderr.match(/^  actual-id\s+(.+)$/m)?.[1];
    assert.ok(actualField, result.stderr);
    assert.ok(actualField.includes("other"), actualField);
    assert.ok(actualField.length <= 1024, actualField.length);
    assert.ok(
      [...actualField].every((character) => character.charCodeAt(0) >= 32),
      actualField,
    );
  },
);

test(
  "build failure diagnostics retain semantic and storage causes",
  testOptions,
  async (t) => {
    for (const [source, reason, broken] of [
      [
        `#!/usr/bin/env node
const fs = require('node:fs');
fs.writeFileSync(process.env.RENDER_WASM_BUILD_INFO, JSON.stringify({features: [], profile: {opt_level: '0', debug_assertions: false}}));
`,
        /Cargo did not produce an optimized renderer/,
      ],
      [
        failingCompiler +
          "\nfs.unlinkSync(require('node:path').join(require('node:path').dirname(process.env.FRONTEND_DEST), 'build.transit'));\n",
        /Command exited unsuccessfully/,
        "manifest",
      ],
      [
        `#!/usr/bin/env node
const fs = require('node:fs');
const path = require('node:path');
const log = path.join(path.dirname(process.env.FRONTEND_DEST), 'build.log');
fs.unlinkSync(log); fs.mkdirSync(log);
process.stdout.write('compiler output\\n');
`,
        /cannot append benchmark log/,
        "log",
      ],
    ]) {
      const fixture = createFrontend(t);
      fs.writeFileSync(fixture.compiler, source, { mode: 0o755 });
      const result = await runCli(fixture, ["build"]);
      const [id] = fs.readdirSync(fixture.builds);
      assert.equal(result.exitCode, 1);
      assert.match(result.stderr, /✖ renderer build preparation failed/);
      assert.match(result.stderr, reason);
      assert.ok(result.stderr.includes(id));
      assert.ok(
        result.stderr.includes(path.join(fixture.builds, id, "build.log")),
      );
      if (broken !== "log") {
        const log = fs.readFileSync(
          path.join(fixture.builds, id, "build.log"),
          "utf8",
        );
        assert.match(log, /✖ renderer build preparation failed/);
        assert.match(log, reason);
      }
      if (broken === "manifest") {
        assert.match(result.stderr, /manifest-error\s+.*ENOENT/);
      } else {
        const manifest = readManifest(
          path.join(fixture.builds, id, "build.transit"),
        );
        assert.equal(
          manifest.get(transit.keyword("status")).toString(),
          ":failed",
        );
      }
    }
  },
);

async function runPreparedBuild(t, breakLog) {
  const fixture = createFrontend(t);
  installPreparedCompiler(fixture, breakLog);
  const result = await runCli(fixture, ["build"]);
  const [id] = fs.readdirSync(fixture.builds);
  const dir = path.join(fixture.builds, id);
  return {
    result,
    dir,
    manifest: readManifest(path.join(dir, "build.transit")),
  };
}

test("build retains font fixtures in a ready build", testOptions, async (t) => {
  const { result, dir, manifest } = await runPreparedBuild(t, false);
  const k = transit.keyword;
  assert.equal(result.exitCode, 0, result.stderr);
  assert.equal(manifest.get(k("status")).toString(), ":ready");
  assert.match(result.stderr, /ready/);
  const font = fs.readFileSync(
    path.join(frontendRoot, "resources", "fonts", preparedCompilerFont),
  );
  assert.deepEqual(
    fs.readFileSync(path.join(dir, "fonts", preparedCompilerFont)),
    font,
  );
  assert.equal(
    manifest
      .get(k("provenance"))
      .get(k("font-digests"))
      ?.get(preparedCompilerFont),
    createHash("sha256").update(font).digest("hex"),
  );
});

test("build reports the original log failure", testOptions, async (t) => {
  const { result, dir, manifest } = await runPreparedBuild(t, true);
  assert.equal(result.exitCode, 1, result.stderr);
  assert.equal(manifest.get(transit.keyword("status")).toString(), ":failed");
  assert.match(result.stderr, /cannot append benchmark log/);
  assert.ok(result.stderr.includes(path.join(dir, "build.log")));
});

test(
  "output flags control progress, raw output and console colors",
  testOptions,
  async (t) => {
    for (const [flags, phases, raw, colors] of [
      [[], true, false, false],
      [["--verbose"], true, true, false],
      [["--quiet"], false, false, false],
      [["--color"], true, false, true],
      [["--no-color"], true, false, false],
    ]) {
      const fixture = createFrontend(t);
      fs.writeFileSync(fixture.compiler, failingCompiler, { mode: 0o755 });
      const result = await runCli(fixture, ["build", ...flags]);
      assert.equal(result.exitCode, 1, result.stderr);
      assert.match(result.stdout, /^Build [^\n]+\nOutput \/[^\n]+\n$/);
      assert.equal(
        /^(?:\u001b\[[0-9;]*m)?Renderer compiling/m.test(result.stderr),
        phases,
      );
      assert.equal(
        result.stderr.includes("· compiler stdout before failure"),
        raw,
      );
      assert.equal(result.stderr.includes("\u001b["), colors);
      assert.match(result.stderr, /! Git provenance unavailable:/);
      const [id] = fs.readdirSync(fixture.builds);
      const log = fs.readFileSync(
        path.join(fixture.builds, id, "build.log"),
        "utf8",
      );
      assert.match(log, /^compiler stdout before failure$/m);
      assert.match(log, /^Renderer compiling$/m);
      assert.doesNotMatch(log, /\u001b\[/);
    }
  },
);

test(
  "ab retains its log and names the nested build tail on failure",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    installCargoMetadata(fixture, { default: [], a: [] });
    fs.writeFileSync(fixture.compiler, failingCompiler, { mode: 0o755 });
    const result = await runCli(fixture, [
      "ab",
      "--features",
      "a",
      "--filter",
      "rects/load",
    ]);
    assert.equal(result.exitCode, 1, result.stderr);
    const [idLine, outputLine, statusLine] = result.stdout.trim().split("\n");
    assert.match(idLine, /^Comparison [0-9a-f-]+$/);
    const directory = outputLine.slice("Output ".length);
    assert.equal(statusLine, "Status failed");
    const logPath = path.join(directory, "feature-comparison.log");
    assert.equal(result.stderr.split("✖ ").length - 1, 1);
    assert.ok(result.stderr.includes(logPath));
    assert.match(result.stderr, /tail-log\s+.*build\.log/);
    assert.match(
      fs.readFileSync(logPath, "utf8"),
      /compiler stderr before failure/,
    );
    await runCli(fixture, ["purge", "comparisons"]);
    assert.equal(fs.existsSync(logPath), false);
  },
);

test(
  "ab prints status once and preserves the build failure when its log becomes unwritable",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    installCargoMetadata(fixture, { default: [], a: [] });
    const output = path.join(fixture.managed, "comparison-output");
    fixture.env.COMPARISON_LOG = path.join(output, "feature-comparison.log");
    fs.writeFileSync(
      fixture.compiler,
      failingCompiler +
        "\nfs.unlinkSync(process.env.COMPARISON_LOG); fs.mkdirSync(process.env.COMPARISON_LOG);\n",
      { mode: 0o755 },
    );
    const result = await runCli(fixture, [
      "ab",
      "--features",
      "a",
      "--filter",
      "rects/load",
      "--output-dir",
      output,
    ]);
    assert.equal(result.exitCode, 1);
    assert.equal(result.stdout.split("Status failed\n").length - 1, 1);
    assert.equal(result.stdout.trim().split("\n").length, 3);
    assert.match(result.stderr, /✖ renderer build preparation failed/);
  },
);

test(
  "run and ab retain signal exit codes during preparation",
  testOptions,
  async (t) => {
    for (const command of ["run", "ab"]) {
      for (const [signal, code] of [
        ["SIGINT", 130],
        ["SIGTERM", 143],
      ]) {
        const fixture = createFrontend(t);
        installCargoMetadata(fixture, { default: [], a: [] });
        const marker = path.join(fixture.managed, "compiler-started");
        fs.writeFileSync(
          fixture.compiler,
          `#!/usr/bin/env node\nconst fs = require('node:fs'); fs.writeFileSync(${JSON.stringify(marker)}, 'ready'); setInterval(() => {}, 1000);\n`,
          { mode: 0o755 },
        );
        const args =
          command === "ab"
            ? ["ab", "--features", "a", "--filter", "rects/load"]
            : ["run"];
        const failPublication = command === "run" && signal === "SIGINT";
        if (failPublication) {
          const writer = path.join(fixture.managed, "writer.cjs");
          fs.writeFileSync(writer, `process.stdout.write = () => { throw new Error("publication unavailable"); };`);
          fixture.nodeArgs = ["--require", writer];
        }
        const child = spawn(process.execPath, [...(fixture.nodeArgs ?? []), fixture.runner, ...args], {
          cwd: os.tmpdir(),
          env: { ...process.env, ...fixture.env },
          stdio: ["ignore", "pipe", "pipe"],
        });
        t.after(() => {
          if (child.exitCode === null) child.kill("SIGKILL");
        });
        const exited = once(child, "exit");
        const closed = once(child, "close");
        let stdout = "";
        let stderr = "";
        child.stdout.on("data", (chunk) => {
          stdout += chunk;
        });
        child.stderr.on("data", (chunk) => {
          stderr += chunk;
        });
        const deadline = Date.now() + 10000;
        while (
          !fs.existsSync(marker) &&
          child.exitCode === null &&
          Date.now() < deadline
        )
          await pause(10);
        assert.ok(fs.existsSync(marker), stderr);
        child.kill(signal);
        assert.deepEqual(await exited, [code, null], stderr);
        await closed;
        if (command === "ab") {
          assert.match(stdout, /^Status interrupted$/m);
          assert.equal(stdout.trim().split("\n").length, 3);
        }
        if (failPublication) assert.match(stderr, /publication unavailable/);
      }
    }
  },
);

test(
  "run records an early retained-build failure in its allocated log",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    const output = path.join(fixture.managed, "early-run");
    const result = await runCli(fixture, [
      "run",
      "--build",
      "missing",
      "--output-dir",
      output,
    ]);
    assert.equal(result.exitCode, 1);
    const logPath = path.join(output, "run.log");
    assert.ok(result.stderr.includes(logPath));
    assert.match(fs.readFileSync(logPath, "utf8"), /✖ /);
  },
);

test(
  "ab dry-run prints the Gray plan without creating comparison output",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    fixture.env.PENPOT_GPU = "0";
    installCargoMetadata(fixture, { default: [], a: [], b: ["a"] });
    const retained = tree(fixture.managed);

    const result = await runCli(fixture, [
      "ab",
      "--features",
      "b,a",
      "--filter",
      "rects/load",
      "--dry-run",
      "--require-gpu",
    ]);

    assert.equal(result.exitCode, 0);
    assert.equal(result.stderr, "");
    assert.match(result.stdout, /^Feature comparison plan/);
    for (const part of [
      "Features: a, b",
      "00: ",
      "01: b",
      "11: a, b",
      "10: a",
      "00 -> 10: a",
      "00 -> 01: b",
      "01 -> 11: a",
      "10 -> 11: b",
      "Cases: 1",
    ]) {
      assert.ok(result.stdout.includes(part), part);
    }
    assert.equal(fs.existsSync(fixture.comparisons), false);
    assert.deepEqual(tree(fixture.managed), retained);
  },
);

test(
  "ab validates requested features before creating comparison output",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    installCargoMetadata(fixture, { default: [], a: [] });
    const retained = tree(fixture.managed);

    const result = await runCli(fixture, [
      "ab",
      "--features",
      "missing",
      "--filter",
      "rects/load",
      "--dry-run",
    ]);

    assert.equal(result.exitCode, 1);
    assert.equal(result.stdout, "");
    assert.match(result.stderr, /unknown requested Cargo features/);
    assert.equal(fs.existsSync(fixture.comparisons), false);
    assert.deepEqual(tree(fixture.managed), retained);
  },
);

test("purge deletes only the selected artifacts", testOptions, async (t) => {
  const fixture = createFrontend(t);
  const retained = tree(fixture.managed);
  seedBuilds(fixture);
  seedRuns(fixture);
  seedComparisons(fixture);
  const runs = tree(fixture.runs);
  const comparisons = tree(fixture.comparisons);

  assert.deepEqual(await runCli(fixture, ["purge", "builds"]), {
    exitCode: 0,
    stdout: "",
    stderr: "",
  });
  for (const id of fs.readdirSync(fixture.builds)) {
    assert.deepEqual(fs.readdirSync(path.join(fixture.builds, id)), [
      "keep.txt",
    ]);
  }
  assert.deepEqual(tree(fixture.runs), runs);
  assert.deepEqual(tree(fixture.comparisons), comparisons);
  assert.deepEqual(
    tree(fixture.managed).filter(
      ([name]) => !["runs", "builds", "feature-comparisons"].includes(name),
    ),
    retained,
  );

  seedBuilds(fixture);
  const builds = tree(fixture.builds);
  assert.deepEqual(await runCli(fixture, ["purge", "runs"]), {
    exitCode: 0,
    stdout: "",
    stderr: "",
  });
  for (const id of fs.readdirSync(fixture.runs)) {
    assert.deepEqual(fs.readdirSync(path.join(fixture.runs, id)), ["keep.txt"]);
  }
  assert.deepEqual(tree(fixture.builds), builds);
  assert.deepEqual(tree(fixture.comparisons), comparisons);
  assert.deepEqual(
    tree(fixture.managed).filter(
      ([name]) => !["runs", "builds", "feature-comparisons"].includes(name),
    ),
    retained,
  );

  const buildsBeforeComparisonPurge = tree(fixture.builds);
  const runsBeforeComparisonPurge = tree(fixture.runs);
  assert.deepEqual(await runCli(fixture, ["purge", "comparisons"]), {
    exitCode: 0,
    stdout: "",
    stderr: "",
  });
  const [comparisonId] = fs.readdirSync(fixture.comparisons);
  const comparison = path.join(fixture.comparisons, comparisonId);
  for (const file of [
    "feature-comparison.log",
    "feature-comparison.transit",
    "configs/00/run.transit",
    "configs/00/run.log",
    "configs/00/case-load.PNG",
    "comparisons/00__10.transit",
  ]) {
    assert.equal(fs.existsSync(path.join(comparison, file)), false, file);
  }
  for (const file of [
    "keep.txt",
    "configs/00/keep.txt",
    "configs/00/shot.PNG/keep.txt",
    "comparisons/keep.txt",
  ]) {
    assert.equal(fs.existsSync(path.join(comparison, file)), true, file);
  }
  assert.deepEqual(tree(fixture.builds), buildsBeforeComparisonPurge);
  assert.deepEqual(tree(fixture.runs), runsBeforeComparisonPurge);
  assert.deepEqual(
    tree(fixture.managed).filter(
      ([name]) => !["runs", "builds", "feature-comparisons"].includes(name),
    ),
    retained,
  );

  seedRuns(fixture);
  seedComparisons(fixture);
  assert.deepEqual(await runCli(fixture, ["purge", "all"]), {
    exitCode: 0,
    stdout: "",
    stderr: "",
  });
  for (const root of [fixture.builds, fixture.runs]) {
    for (const id of fs.readdirSync(root)) {
      assert.deepEqual(fs.readdirSync(path.join(root, id)), ["keep.txt"]);
    }
  }
  for (const id of fs.readdirSync(fixture.comparisons)) {
    const directory = path.join(fixture.comparisons, id);
    if (id === "keep.txt") continue;
    for (const file of [
      "feature-comparison.transit",
      "configs/00/run.transit",
      "configs/00/run.log",
      "configs/00/case-load.PNG",
      "comparisons/00__10.transit",
    ]) {
      assert.equal(fs.existsSync(path.join(directory, file)), false, file);
    }
    assert.equal(fs.existsSync(path.join(directory, "keep.txt")), true);
  }
  assert.deepEqual(
    tree(fixture.managed).filter(
      ([name]) => !["runs", "builds", "feature-comparisons"].includes(name),
    ),
    retained,
  );
});

test(
  "run reserves nested output before the compiler starts",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    const output = path.join(fixture.managed, "missing", "parents", "output");
    const marker = path.join(fixture.managed, "compiler-ran");
    fs.writeFileSync(
      fixture.compiler,
      `#!/usr/bin/env node
const fs = require("node:fs");
if (!fs.statSync(${JSON.stringify(path.join(output, "run.log"))}).isFile()) process.exit(99);
fs.writeFileSync(${JSON.stringify(marker)}, "reserved");
process.exit(23);
`,
      { mode: 0o755 },
    );

    const result = await runCli(fixture, ["run", "--output-dir", output]);

    assert.equal(result.exitCode, 1);
    assert.match(
      result.stdout,
      new RegExp(`^Run [0-9a-f-]+\\nOutput ${output}\\n$`),
    );
    assert.equal(fs.readFileSync(marker, "utf8"), "reserved");
    assert.equal(fs.existsSync(path.join(output, "run.transit")), false);
  },
);

test(
  "run rejects invalid output parents before invoking the compiler",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    const parent = path.join(fixture.managed, "not-a-directory");
    const marker = path.join(fixture.managed, "compiler-ran");
    fs.writeFileSync(parent, "keep");
    fs.writeFileSync(
      fixture.compiler,
      `#!/usr/bin/env node
require("node:fs").writeFileSync(${JSON.stringify(marker)}, "ran");
process.exit(23);
`,
      { mode: 0o755 },
    );

    const result = await runCli(fixture, [
      "run",
      "--output-dir",
      path.join(parent, "output"),
    ]);

    assert.equal(result.exitCode, 1);
    assert.match(result.stderr, /ENOTDIR|cannot create run home/);
    assert.equal(fs.existsSync(marker), false);
    assert.equal(fs.readFileSync(parent, "utf8"), "keep");
  },
);

test(
  "run rejects --remove outputs inside builds including directory aliases",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    const marker = path.join(fixture.managed, "compiler-ran");
    const alias = path.join(path.dirname(fixture.managed), "build-alias");
    fs.mkdirSync(fixture.builds);
    fs.symlinkSync(fixture.builds, alias, "dir");
    fs.writeFileSync(
      fixture.compiler,
      `#!/usr/bin/env node
require("node:fs").writeFileSync(${JSON.stringify(marker)}, "ran");
process.exit(23);
`,
      { mode: 0o755 },
    );

    for (const root of [fixture.builds, alias]) {
      const output = path.join(root, "missing", "output");
      const result = await runCli(fixture, [
        "run",
        "--remove",
        "--output-dir",
        output,
      ]);
      assert.equal(result.exitCode, 1);
      assert.match(result.stderr, /--remove.*inside builds/);
      assert.equal(fs.existsSync(output), false);
    }
    assert.equal(fs.existsSync(marker), false);
  },
);

test(
  "malformed purge categories leave all files intact",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    seedBuilds(fixture);
    seedRuns(fixture);
    const original = tree(fixture.managed);

    for (const args of [
      ["purge"],
      ["purge", "unknown"],
      ["purge", "builds", "runs"],
    ]) {
      const result = await runCli(fixture, args);
      assert.equal(result.exitCode, 1, args.join(" "));
      assert.equal(result.stdout, "");
      assert.match(
        result.stderr,
        /Usage: runner purge/,
      );
      assert.deepEqual(tree(fixture.managed), original, args.join(" "));
    }
  },
);

test(
  "required GPU access rejects run and ab before allocating output or checking builds",
  testOptions,
  async (t) => {
    for (const command of [
      ["run"],
      ["ab", "--features", "a", "--filter", "rects/load"],
    ]) {
      const fixture = createFrontend(t);
      fixture.env.PENPOT_GPU = "";
      const original = tree(fixture.managed);
      const result = await runCli(fixture, [
        ...command,
        "--require-gpu",
        "--output-dir",
        path.join(fixture.managed, "gpu-run"),
      ]);

      assert.equal(result.exitCode, 1);
      assert.equal(result.stdout, "");
      assert.match(result.stderr, /PENPOT_GPU=1/);
      assert.match(result.stderr, /\.\/manage\.sh run-devenv --gpu/);
      assert.match(result.stderr, /pnpm run render-bench/);
      assert.deepEqual(tree(fixture.managed), original);
    }
  },
);

test(
  "run validates an explicit output dir before preparing a build",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    const marker = path.join(fixture.managed, "compiler-ran");
    fs.writeFileSync(
      fixture.compiler,
      `#!/usr/bin/env node
const fs = require("node:fs");
fs.writeFileSync(${JSON.stringify(marker)}, "ran");
`,
      { mode: 0o755 },
    );
    const output = path.join(fixture.managed, "existing-output");
    fs.mkdirSync(output);
    const original = tree(fixture.managed);

    const result = await runCli(fixture, [
      "run",
      "--output-dir",
      output,
      "--warmups",
      "0",
      "--repetitions",
      "1",
    ]);

    assert.equal(result.exitCode, 1);
    assert.equal(result.stdout, "");
    assert.match(result.stderr, /output directory already exists/);
    assert.equal(fs.existsSync(marker), false);
    assert.deepEqual(tree(fixture.managed), original);
  },
);

test(
  "run rejects retained-build feature selection before any work",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    const marker = path.join(fixture.managed, "compiler-ran");
    fs.writeFileSync(
      fixture.compiler,
      `#!/usr/bin/env node
const fs = require("node:fs");
fs.writeFileSync(${JSON.stringify(marker)}, "ran");
`,
      { mode: 0o755 },
    );
    const original = tree(fixture.managed);

    for (const flags of [["--features", "functional"], ["--build-timeout-ms", "1000"]]) {
      const result = await runCli(fixture, ["run", "--build", "retained-id", ...flags]);
      assert.equal(result.exitCode, 1);
      assert.equal(result.stdout, "");
      assert.match(result.stderr, /cannot be combined/);
      assert.equal(fs.existsSync(marker), false);
      assert.deepEqual(tree(fixture.managed), original);
    }
  },
);

test(
  "help and compare work without a frontend checkout or execution dependencies",
  testOptions,
  async (t) => {
    const temporary = fs.mkdtempSync(
      path.join(os.tmpdir(), "render-wasm-offline-"),
    );
    t.after(() => fs.rmSync(temporary, { recursive: true, force: true }));
    const runner = path.join(temporary, "runner.js");
    const guard = path.join(temporary, "guard.cjs");
    fs.writeFileSync(path.join(temporary, "package.json"), '{"type":"module"}\n');
    fs.copyFileSync(bootstrap, runner);
    fs.symlinkSync(
      path.join(frontendRoot, "node_modules"),
      path.join(temporary, "node_modules"),
      "dir",
    );
    writeOfflineGuard(guard);
    const baseline = path.join(temporary, "baseline.transit");
    const candidate = path.join(temporary, "candidate.transit");
    fs.writeFileSync(
      baseline,
      runFixtureText({ runId: "baseline", caseId: "case/load", value: 10 }),
    );
    fs.writeFileSync(
      candidate,
      runFixtureText({ runId: "candidate", caseId: "case/load", value: 12 }),
    );
    const fixture = { runner, nodeArgs: ["--require", guard] };

    const help = await runCli(fixture, ["--help"]);
    assert.equal(help.exitCode, 0, help.stderr);
    assert.match(help.stdout, /runner compare/);
    assert.match(help.stdout, /runner merge/);
    const abHelp = await runCli(fixture, ["ab", "--help"]);
    assert.equal(abHelp.exitCode, 0, abHelp.stderr);
    assert.match(abHelp.stdout, /runner ab --features/);
    assert.match(abHelp.stdout, /--max-features/);
    const mergeHelp = await runCli(fixture, ["merge", "--help"]);
    assert.equal(mergeHelp.exitCode, 0, mergeHelp.stderr);
    assert.match(mergeHelp.stdout, /runner merge BASE ADDITIONAL/);
    for (const args of [["ab"], ["ab", "--dry-run"]]) {
      const invalid = await runCli(fixture, args);
      assert.equal(invalid.exitCode, 1, invalid.stderr);
      assert.match(invalid.stderr, /at least one requested feature/);
      assert.doesNotMatch(
        invalid.stderr,
        /execution dependency|Cannot find module/,
      );
    }
    const comparison = await runCli(fixture, ["compare", baseline, candidate]);
    assert.equal(comparison.exitCode, 0, comparison.stderr);
    assert.match(comparison.stdout, /median change/);
    for (const flag of [
      "--allow-build-differences",
      "--allow-scene-differences",
      "--allow-all-differences",
    ]) {
      const allowed = await runCli(fixture, [
        "compare",
        baseline,
        candidate,
        flag,
      ]);
      assert.equal(allowed.exitCode, 0, allowed.stderr);
      assert.match(allowed.stdout, /median change/);
    }
    assert.equal(fs.existsSync(path.join(temporary, "commands.js")), false);
  },
);

test("offline guard rejects native ESM imports", testOptions, async (t) => {
  const temporary = fs.mkdtempSync(path.join(os.tmpdir(), "render-wasm-guard-"));
  t.after(() => fs.rmSync(temporary, { recursive: true, force: true }));
  const guard = path.join(temporary, "guard.cjs");
  const probe = path.join(temporary, "probe.mjs");
  writeOfflineGuard(guard);
  fs.writeFileSync(probe, 'await import("node:http");\n');
  const result = spawnSync(process.execPath, ["--require", guard, probe], {
    encoding: "utf8",
  });
  assert.notEqual(result.status, 0);
  assert.match(
    result.stderr,
    /Offline command imported execution dependency: node:http/,
  );
});

test(
  "list shows the checkout's scenes and their described cases in color",
  { ...testOptions, timeout: 125000 },
  async () => {
    const result = await runCli({ runner: bootstrap, timeout: 120000 }, [
      "list",
      "--color",
      "--quiet",
    ]);

    assert.equal(result.exitCode, 0, result.stderr);
    const scene = result.stdout
      .split("\n\n")
      .find((block) => /^\x1b\[[0-9;]+mrects\x1b\[0m {2}\S/.test(block));
    assert.ok(
      scene,
      "The listing shows the rectangle scene with a description",
    );
    assert.match(scene, /^ {2}\x1b\[[0-9;]+mrects\/load\x1b\[0m {2}\S/m);
  },
);

test(
  "list reports the compiler diagnostic when progress fills stdout",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    installClojure(
      fixture,
      `#!/usr/bin/env node
process.stdout.write("compiling".repeat(256));
process.stderr.write("scenes/broken.cljs:12: Unmatched delimiter");
process.exitCode = 1;
`,
    );

    const result = await runCli(fixture, ["list", "--no-color"]);

    assert.equal(result.exitCode, 1, result.stderr);
    assert.match(result.stderr, /scenes\/broken\.cljs:12: Unmatched delimiter/);
  },
);

test(
  "help lists run and compare without touching managed storage",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    const original = tree(fixture.managed);

    const result = await runCli(fixture, ["--help"]);

    assert.equal(result.exitCode, 0);
    assert.match(result.stdout, /runner run/);
    assert.match(result.stdout, /runner compare/);
    assert.match(result.stdout, /runner merge/);
    const compareHelp = await runCli(fixture, ["compare", "--help"]);
    assert.equal(compareHelp.exitCode, 0, compareHelp.stderr);
    assert.match(compareHelp.stdout, /--cases/);
    assert.match(compareHelp.stdout, /--allow-build-differences/);
    assert.match(compareHelp.stdout, /--allow-scene-differences/);
    assert.match(compareHelp.stdout, /--allow-all-differences/);
    assert.match(result.stdout, /-q, --quiet/);
    assert.match(result.stdout, /-v, --verbose/);
    assert.match(result.stdout, /--\[no-\]color/);
    assert.deepEqual(tree(fixture.managed), original);
  },
);

test(
  "compare and merge identify unreadable saved inputs",
  testOptions,
  async (t) => {
    const cases = [
      {
        command: "compare",
        role: "baseline",
        kind: "missing",
        message: /run record is missing/,
        type: /storage\.runs\/missing-run/,
      },
      {
        command: "compare",
        role: "candidate",
        kind: "missing",
        message: /run record is missing/,
        type: /storage\.runs\/missing-run/,
      },
      {
        command: "compare",
        role: "candidate",
        kind: "corrupt",
        message: /JSON/,
        type: null,
      },
      {
        command: "compare",
        role: "baseline",
        kind: "unsupported",
        message: /unsupported benchmark format/,
        type: /result\/unsupported-format/,
      },
      {
        command: "compare",
        role: "candidate",
        kind: "invalid",
        message: /invalid schema:run/,
        type: /result\/invalid-record/,
      },
      {
        command: "compare",
        role: "candidate",
        kind: "directory",
        message: /EISDIR/,
        type: null,
      },
      {
        command: "merge",
        role: "base",
        kind: "missing",
        message: /run record is missing/,
        type: /storage\.runs\/missing-run/,
      },
      {
        command: "merge",
        role: "additional",
        kind: "corrupt",
        message: /JSON/,
        type: null,
      },
    ];
    for (const { command, role, kind, message, type } of cases) {
      await t.test(`${command}: ${role} ${kind}`, async (t) => {
        const fixture = createFrontend(t);
        const valid = path.join(fixture.managed, "valid.transit");
        const input = path.join(fixture.managed, `${kind}.transit`);
        fs.writeFileSync(
          valid,
          runFixtureText({ runId: "valid", caseId: "case/load", value: 10 }),
        );
        if (kind === "directory") {
          fs.mkdirSync(input);
        } else if (kind !== "missing") {
          const text =
            kind === "corrupt"
              ? "not JSON"
              : kind === "unsupported"
                ? "{}"
                : transit
                    .writer("json")
                    .write(
                      transit.map([
                        transit.keyword("type"),
                        transit.keyword("run-record"),
                      ]),
                    );
          fs.writeFileSync(input, text);
        }
        const inputs =
          role === "baseline" || role === "base"
            ? [input, valid]
            : [valid, input];
        const result = await runCli(fixture, [
          command,
          ...inputs,
          "--no-color",
        ]);

        assert.equal(result.exitCode, 1);
        assert.match(result.stderr, message);
        assert.ok(result.stderr.includes(input), result.stderr);
        assert.match(result.stderr, new RegExp(`role\\s+:${role}\\b`));
        assert.match(result.stderr, /operation\s+:read-record\b/);
        if (type) assert.match(result.stderr, type);
      });
    }
  },
);

test(
  "compare bounds and escapes the reported input path",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    const prefix = 'missing\n"\\\u001b';
    const prefixLength = JSON.stringify(prefix).length - 1;
    const input = `${prefix}${"x".repeat(1023 - prefixLength)}😀.transit`;
    const result = await runCli(fixture, [
      "compare",
      input,
      "unused.transit",
      "--no-color",
    ]);

    assert.equal(result.exitCode, 1);
    assert.match(result.stderr, /role\s+:baseline\b/);
    const reportedPath = result.stderr.match(/^  path\s+(.+)$/m)?.[1];
    assert.ok(reportedPath, result.stderr);
    assert.match(reportedPath, /^"missing\\n\\"\\\\\\u001b/);
    assert.ok(reportedPath.length <= 1024, reportedPath.length);
    assert.ok(reportedPath.endsWith("x"), reportedPath);
  },
);

test(
  "compare reads saved run files without starting resources",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    const baseline = path.join(fixture.managed, "baseline.transit");
    const candidate = path.join(fixture.managed, "candidate.transit");
    fs.writeFileSync(
      baseline,
      runFixtureText({ runId: "baseline", caseId: "case/load", value: 10 }),
    );
    fs.writeFileSync(
      candidate,
      runFixtureText({ runId: "candidate", caseId: "case/load", value: 12 }),
    );
    const original = tree(fixture.managed);

    const result = await runCli(fixture, ["compare", baseline, candidate]);

    assert.equal(result.exitCode, 0);
    assert.match(result.stdout, /Baseline/);
    assert.match(result.stdout, /case\/load/);
    assert.match(result.stdout, /median change/);
    assert.deepEqual(tree(fixture.managed), original);
  },
);

test(
  "compare supports explicit pairs and all-differences from the CLI",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    const baseline = path.join(fixture.managed, "baseline.transit");
    const candidate = path.join(fixture.managed, "candidate.transit");
    fs.writeFileSync(
      baseline,
      runFixtureText({ runId: "baseline", caseId: "a/pan", value: 10 }),
    );
    fs.writeFileSync(
      candidate,
      runFixtureText({
        runId: "candidate",
        caseId: "b/pan",
        value: 12,
        environment: { node: "v25" },
      }),
    );
    const original = tree(fixture.managed);

    const incompatible = await runCli(fixture, [
      "compare",
      baseline,
      candidate,
    ]);
    assert.equal(incompatible.exitCode, 1);
    assert.deepEqual(tree(fixture.managed), original);

    const selected = ["compare", baseline, candidate, "--cases", "a/pan,b/pan"];
    const strict = await runCli(fixture, selected);
    assert.equal(strict.exitCode, 1);
    assert.match(strict.stderr, /incompatible saved runs/);

    const allowed = await runCli(fixture, [
      ...selected,
      "--allow-all-differences",
    ]);
    assert.equal(allowed.exitCode, 0, allowed.stderr);
    assert.match(allowed.stdout, /:allow-all-differences true/);
    assert.match(allowed.stdout, /ACKNOWLEDGED DIFFERENCE/);
    assert.match(allowed.stdout, /:rule :all/);
    assert.match(allowed.stdout, /Pair a\/pan,b\/pan/);
    assert.deepEqual(tree(fixture.managed), original);

    fs.writeFileSync(
      candidate,
      runFixtureText({
        runId: "candidate",
        caseId: "a/pan",
        value: 12,
        environment: { node: "v25" },
      }),
    );
    const automatic = await runCli(fixture, [
      "compare",
      baseline,
      candidate,
      "--allow-all-differences",
    ]);
    assert.equal(automatic.exitCode, 0, automatic.stderr);
    assert.match(automatic.stdout, /:allow-all-differences true/);
    assert.match(automatic.stdout, /ACKNOWLEDGED DIFFERENCE/);
    assert.match(automatic.stdout, /Pair a\/pan,a\/pan/);
  },
);

test(
  "compare applies build and scene permissions separately and together",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    const baseline = path.join(fixture.managed, "baseline.transit");
    const candidate = path.join(fixture.managed, "candidate.transit");
    fs.writeFileSync(
      baseline,
      runFixtureText({ runId: "baseline", caseId: "case/load", value: 10 }),
    );

    const build = "--allow-build-differences";
    const scene = "--allow-scene-differences";
    for (const scenario of [
      {
        changes: { mode: "debug", features: ["fixture"] },
        allowed: [build],
        denied: [[], [scene]],
        fields: ["functional-build", "effective-features"],
        rules: ["build"],
      },
      {
        changes: {
          scene: "other",
          sceneSeed: 8,
          count: 20,
          fingerprint: "b".repeat(64),
        },
        allowed: [scene],
        denied: [[], [build]],
        fields: ["scene", "fingerprint"],
        rules: ["scene"],
      },
      {
        changes: { mode: "debug", count: 20 },
        allowed: [build, scene],
        denied: [[], [build], [scene]],
        fields: ["functional-build", "scene"],
        rules: ["build", "scene"],
      },
    ]) {
      fs.writeFileSync(
        candidate,
        runFixtureText({
          runId: "candidate",
          caseId: "case/load",
          value: 12,
          ...scenario.changes,
        }),
      );
      const original = tree(fixture.managed);
      for (const flags of scenario.denied) {
        const rejected = await runCli(fixture, [
          "compare",
          baseline,
          candidate,
          ...flags,
        ]);
        assert.equal(rejected.exitCode, 1, rejected.stderr);
        assert.match(rejected.stderr, /incompatible saved runs/);
      }
      const allowed = await runCli(fixture, [
        "compare",
        baseline,
        candidate,
        ...scenario.allowed,
      ]);
      assert.equal(allowed.exitCode, 0, allowed.stderr);
      assert.match(allowed.stdout, /:allow-all-differences false/);
      assert.match(allowed.stdout, /ACKNOWLEDGED DIFFERENCE/);
      for (const flag of scenario.allowed) {
        assert.ok(allowed.stdout.includes(`:${flag.slice(2)} true`));
      }
      for (const field of scenario.fields) {
        assert.ok(allowed.stdout.includes(`:field :${field}`));
      }
      for (const rule of scenario.rules) {
        assert.ok(allowed.stdout.includes(`:rule :${rule}`));
      }
      assert.deepEqual(tree(fixture.managed), original);
    }
  },
);

test(
  "scoped compare permissions keep execution settings and runtime environment strict",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    const baseline = path.join(fixture.managed, "baseline.transit");
    const candidate = path.join(fixture.managed, "candidate.transit");
    fs.writeFileSync(
      baseline,
      runFixtureText({ runId: "baseline", caseId: "case/load", value: 10 }),
    );
    for (const [field, changes] of [
      ["execution", { context: "reuse" }],
      ["execution", { view: { scale: 2, x: 0, y: 0 } }],
      ["environment", { environment: { node: "v25" } }],
    ]) {
      fs.writeFileSync(
        candidate,
        runFixtureText({
          runId: "candidate",
          caseId: "case/load",
          value: 12,
          ...changes,
        }),
      );
      const original = tree(fixture.managed);
      const rejected = await runCli(fixture, [
        "compare",
        baseline,
        candidate,
        "--allow-build-differences",
        "--allow-scene-differences",
      ]);
      assert.equal(rejected.exitCode, 1);
      assert.match(rejected.stderr, /incompatible saved runs/);
      assert.match(rejected.stderr, new RegExp(`difference\\s+:${field}`));

      const allowed = await runCli(fixture, [
        "compare",
        baseline,
        candidate,
        "--allow-all-differences",
      ]);
      assert.equal(allowed.exitCode, 0, allowed.stderr);
      assert.ok(allowed.stdout.includes(`:field :${field}`));
      assert.match(allowed.stdout, /:rule :all/);
      assert.deepEqual(tree(fixture.managed), original);
    }
  },
);

test("compare rejects --force without an alias", testOptions, async (t) => {
  const fixture = createFrontend(t);
  const original = tree(fixture.managed);
  for (const flags of [["--force"], ["--force", "--allow-all-differences"]]) {
    const rejected = await runCli(fixture, [
      "compare",
      "missing-baseline.transit",
      "missing-candidate.transit",
      ...flags,
    ]);
    assert.equal(rejected.exitCode, 1);
    assert.match(rejected.stderr, /Unknown option.*--force/);
    assert.doesNotMatch(rejected.stderr, /ENOENT/);
    assert.deepEqual(tree(fixture.managed), original);
  }
});

test(
  "merge writes a validated run home with appended measured attempts",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    const base = path.join(fixture.managed, "base.transit");
    const additional = path.join(fixture.managed, "additional.transit");
    const baseText = runFixtureText({
      runId: "base",
      caseId: "case/load",
      value: 10,
      warmups: 1,
      repetitions: 2,
      gitSha: "same-sha",
    });
    const additionalText = runFixtureText({
      runId: "additional",
      caseId: "case/load",
      value: 12,
      warmups: 1,
      repetitions: 3,
      gitSha: "same-sha",
    });
    fs.writeFileSync(base, baseText);
    fs.writeFileSync(additional, additionalText);
    const output = path.join(fixture.managed, "merged-run");

    const result = await runCli(fixture, [
      "merge",
      base,
      additional,
      "--output-dir",
      output,
    ]);

    assert.equal(result.exitCode, 0, result.stderr);
    const runId = result.stdout.match(/Run ([0-9a-f-]{36})/)[1];
    assert.ok(fs.existsSync(path.join(output, "run.transit")));
    assert.equal(fs.readFileSync(base, "utf8"), baseText);
    assert.equal(fs.readFileSync(additional, "utf8"), additionalText);

    const k = transit.keyword;
    const merged = readManifest(path.join(output, "run.transit"));
    const plan = merged.get(k("plan"));
    const attempts = merged.get(k("attempts"));
    const remaining = merged.get(k("remaining")).get(k("case/load"));
    const mergeInfo = merged
      .get(k("metadata"))
      .get(k("diagnostics"))
      .get(k("merge"));

    assert.equal(merged.get(k("run-id")), runId);
    assert.equal(plan.get(k("warmups")), 1);
    assert.equal(plan.get(k("repetitions")), 5);
    assert.deepEqual(
    attempts.map((attempt) => attempt.get(k("attempt-id"))),
      [0, 1, 2, 3, 4, 5],
    );
    assert.deepEqual(
      attempts.map((attempt) => attempt.get(k("warmup?"))),
      [true, false, false, false, false, false],
    );
    assert.equal(remaining.get(k("warmups")), 0);
    assert.equal(remaining.get(k("repetitions")), 0);
    assert.equal(mergeInfo.get(k("base-run-id")), "base");
    assert.equal(mergeInfo.get(k("additional-run-id")), "additional");
    assert.equal(mergeInfo.get(k("additional-warmups-excluded")), 1);
    assert.match(
      fs.readFileSync(path.join(output, "run.log"), "utf8"),
      /merge base \+ additional/,
    );
  },
);

test(
  "merge rejects incompatible runs before creating output",
  testOptions,
  async (t) => {
    const fixture = createFrontend(t);
    const base = path.join(fixture.managed, "base.transit");
    const additional = path.join(fixture.managed, "additional.transit");
    fs.writeFileSync(
      base,
      runFixtureText({
        runId: "base",
        caseId: "case/load",
        value: 10,
        gitSha: "sha-a",
      }),
    );
    fs.writeFileSync(
      additional,
      runFixtureText({
        runId: "additional",
        caseId: "case/load",
        value: 12,
        gitSha: "sha-b",
      }),
    );
    const output = path.join(fixture.managed, "merged-run");
    const original = tree(fixture.managed);

    const result = await runCli(fixture, [
      "merge",
      base,
      additional,
      "--output-dir",
      output,
    ]);

    assert.equal(result.exitCode, 1);
    assert.match(result.stderr, /different git provenance/);
    assert.equal(fs.existsSync(output), false);
    assert.deepEqual(tree(fixture.managed), original);
  },
);

test("merge retains rename and temporary-file cleanup failures", testOptions, async (t) => {
  const fixture = createFrontend(t);
  const base = path.join(fixture.managed, "base.transit");
  const additional = path.join(fixture.managed, "additional.transit");
  for (const [file, runId] of [[base, "base"], [additional, "additional"]]) {
    fs.writeFileSync(file, runFixtureText({ runId, caseId: "case/load", value: 10, gitSha: "same" }));
  }
  const output = path.join(fixture.managed, "merged-run");
  const record = path.join(output, "run.transit");
  const guard = path.join(fixture.managed, "storage-failures.cjs");
  fs.writeFileSync(guard, `
    const fs = require("node:fs");
    const rename = fs.renameSync;
    const remove = fs.rmSync;
    const write = fs.writeFileSync;
    const record = ${JSON.stringify(record)};
    fs.writeFileSync = function (file) {
      if (String(file).startsWith(record + ".") && String(file).endsWith(".tmp")) {
        write.call(fs, record, "previous complete record");
      }
      return write.apply(this, arguments);
    };
    fs.renameSync = function (source, destination) {
      if (destination === record) throw new Error("record rename failed");
      return rename.apply(this, arguments);
    };
    fs.rmSync = function (file) {
      if (String(file).startsWith(record + ".") && String(file).endsWith(".tmp")) {
        throw new Error("temporary record removal failed");
      }
      return remove.apply(this, arguments);
    };
  `);
  fixture.nodeArgs = ["--require", guard];

  const result = await runCli(fixture, ["merge", base, additional, "--output-dir", output, "--no-color"]);

  assert.equal(result.exitCode, 1, result.stderr);
  assert.match(result.stderr, /record rename failed/);
  assert.match(result.stderr, /temporary record removal failed/);
  assert.ok(result.stderr.indexOf("record rename failed") < result.stderr.indexOf("temporary record removal failed"), result.stderr);
  assert.equal(fs.readFileSync(record, "utf8"), "previous complete record");
  assert.match(result.stderr, /rename-temporary/);
  assert.match(result.stderr, /remove-temporary/);
  assert.ok(result.stderr.includes(record), result.stderr);
});

test("merge refuses an existing output directory", testOptions, async (t) => {
  const fixture = createFrontend(t);
  const base = path.join(fixture.managed, "base.transit");
  const additional = path.join(fixture.managed, "additional.transit");
  fs.writeFileSync(
    base,
    runFixtureText({
      runId: "base",
      caseId: "case/load",
      value: 10,
      gitSha: "same-sha",
    }),
  );
  fs.writeFileSync(
    additional,
    runFixtureText({
      runId: "additional",
      caseId: "case/load",
      value: 12,
      gitSha: "same-sha",
    }),
  );
  const output = path.join(fixture.managed, "existing-run");
  fs.mkdirSync(output);
  fs.writeFileSync(path.join(output, "keep.txt"), "keep\n");

  const result = await runCli(fixture, [
    "merge",
    base,
    additional,
    "--output-dir",
    output,
  ]);

  assert.equal(result.exitCode, 1);
  assert.match(result.stderr, /already exists/);
  assert.equal(
    fs.readFileSync(path.join(output, "keep.txt"), "utf8"),
    "keep\n",
  );
});
