// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at http://mozilla.org/MPL/2.0/.
//
// Copyright (c) KALEIDOS SUBSIDIARY SL

// Kitchen developer tool: runs the woven build in place of core's
// frontend watch and backend, with hot reload of the frontend, on the
// devenv's usual address (https://localhost:3449). Run it inside the
// devenv:
//
//   node kitchen/scripts/dev.mjs [--core-backend] [--exporter]
//
// Stop the normal frontend watch (tmux window "frontend watch",
// `./scripts/watch app`) and the backend (tmux window "backend") first:
// they use the same ports and write the same files. The tool starts:
//
// - the weaver in watch mode, which weaves core and the registry's
//   experiments into tmp/kitchen/woven again on every change;
// - the npm packages the experiments need, installed at the root of the
//   woven tree (see npm.mjs) before the builds start and after a weave
//   that changes them, and the scripts the experiments bundle from
//   them, under js/exp/ of the public folder;
// - shadow-cljs watch of the woven frontend's `main` and `worker`;
// - the woven frontend's libs.js, the npm packages the frontend
//   requires, the experiments' among them, bundled again whenever
//   shadow-cljs changes the list (`target/index.js`);
// - the woven asset watcher (styles, translations, templates);
// - the woven backend, which knows the experiments: it accepts the
//   changes that carry their data and records what each file
//   requires. Core's backend rejects that data. It restarts when a
//   weave changes which experiments are woven, since it would reject
//   the data of one that joined. It does not reload after other
//   weaves: restart the tool after a change to an experiment's backend
//   or common code. With --core-backend the tool leaves the backend
//   alone.
//
// - when an experiment brings Rust, the woven renderer, built in debug
//   mode after every weave that changes it (see renderer.mjs, which
//   caches each build). It goes into core's public folder, in place of
//   core's renderer: run `render-wasm/build frontend` after stopping
//   the tool to put core's back.
//
// - with --exporter, the woven exporter, in place of core's (tmux
//   window "exporter": stop it first): shadow-cljs watch of its `main`
//   build, then `node target/app.js`. When an experiment brings Rust,
//   the woven renderer is built for the exporter too, into the woven
//   exporter's `resources/wasm`. Exports then draw the experiments.
//   Its render workers load the renderer when they start, and the
//   pool replaces them every few minutes: restart the tool to export
//   with a new renderer at once.
//
// The woven tree links `frontend/resources/public` to core's, so the
// woven build writes where nginx serves from. Ctrl-C stops everything;
// then start the normal watch again, which rebuilds core.

import { spawn } from "node:child_process";
import { buildBundles, installPackages } from "./npm.mjs";
import net from "node:net";
import path from "node:path";
import { parseArgs } from "node:util";
import * as renderer from "./renderer.mjs";

const { values: options } = parseArgs({
  options: {
    registry: {
      type: "string",
      default: "tmp/kitchen/penpot-kitchen-registry/registry.yaml",
    },
    "core-backend": { type: "boolean", default: false },
    exporter: { type: "boolean", default: false },
  },
});

const repoDir = path.resolve(import.meta.dirname, "../..");
const kitchenDir = path.join(repoDir, "kitchen");
const wovenFrontendDir = path.join(repoDir, "tmp/kitchen/woven/frontend");
const wovenBackendDir = path.join(repoDir, "tmp/kitchen/woven/backend");
const wovenExporterDir = path.join(repoDir, "tmp/kitchen/woven/exporter");
const wovenDir = path.join(repoDir, "tmp/kitchen/woven");
const publicJsDir = path.join(repoDir, "frontend/resources/public/js");

// shadow-cljs's nREPL and HTTP ports, from frontend/shadow-cljs.edn.
const shadowPorts = [3447, 3448];

// The backend's HTTP port (PENPOT_HTTP_SERVER_PORT's default).
const backendPort = 6060;

// The exporter's HTTP port, and its shadow-cljs server's (the default:
// exporter/shadow-cljs.edn sets none).
const exporterPorts = [6061, 9630];

const children = new Map();
// Children being restarted: their exit starts them again instead of
// stopping the tool. By name, the function that starts them.
const restarts = new Map();
let stopping = false;

function log(name, line) {
  console.log(`[${name}] ${line}`);
}

function pipeLines(name, stream, onLine) {
  let buffer = "";
  stream.setEncoding("utf8");
  stream.on("data", (chunk) => {
    buffer += chunk;
    const lines = buffer.split("\n");
    buffer = lines.pop();
    for (const line of lines) {
      log(name, line);
      onLine?.(line);
    }
  });
}

// Starts a child process in its own process group, so stopping it also
// stops what it started (clojure starts a java process).
function start(name, command, args, { cwd, onLine } = {}) {
  const child = spawn(command, args, {
    cwd,
    detached: true,
    stdio: ["ignore", "pipe", "pipe"],
  });
  children.set(name, child);
  pipeLines(name, child.stdout, onLine);
  pipeLines(name, child.stderr, onLine);
  child.on("exit", (code, signal) => {
    children.delete(name);
    const restart = restarts.get(name);
    restarts.delete(name);
    if (restart && !stopping) {
      restart();
    } else if (!stopping) {
      log(name, `stopped (${signal ?? `exit ${code}`}); stopping the rest`);
      stop(1);
    }
  });
  return child;
}

function stop(code = 0) {
  if (stopping) return;
  stopping = true;
  for (const child of children.values()) {
    try {
      process.kill(-child.pid, "SIGTERM");
    } catch {
      // already gone
    }
  }
  for (const build of Object.values(rendererBuilds)) {
    if (build.child) {
      try {
        process.kill(-build.child.pid, "SIGTERM");
      } catch {
        // already gone
      }
    }
  }
  log(
    "kitchen",
    "stopped. Start the normal watch again: ./scripts/watch app in tmux window 'frontend watch'" +
      (options["core-backend"]
        ? ""
        : ", and the backend: ./scripts/start-dev in tmux window 'backend'") +
      (options.exporter
        ? ", and the exporter: ./scripts/watch and ./scripts/wait-and-start.sh in tmux window 'exporter'"
        : "") +
      (rendererBuilds.frontend.placed
        ? ". The woven renderer replaced core's: run render-wasm/build frontend"
        : ""),
  );
  setTimeout(() => process.exit(code), 500);
}

function isPortFree(port) {
  return new Promise((resolve) => {
    const server = net.createServer();
    server.once("error", () => resolve(false));
    server.once("listening", () => server.close(() => resolve(true)));
    server.listen(port, "0.0.0.0");
  });
}

const busy = [];
for (const port of shadowPorts) {
  if (!(await isPortFree(port))) busy.push(port);
}
if (busy.length > 0) {
  log(
    "kitchen",
    `port ${busy.join(" and ")} is in use: the normal frontend watch is running. ` +
      "Stop it first (Ctrl-C in tmux window 'frontend watch'), then run this again.",
  );
  process.exit(1);
}

if (!options["core-backend"] && !(await isPortFree(backendPort))) {
  log(
    "kitchen",
    `port ${backendPort} is in use: core's backend is running. ` +
      "Stop it first (Ctrl-C in tmux window 'backend'), or pass --core-backend to keep it.",
  );
  process.exit(1);
}

if (options.exporter) {
  const busyExporter = [];
  for (const port of exporterPorts) {
    if (!(await isPortFree(port))) busyExporter.push(port);
  }
  if (busyExporter.length > 0) {
    log(
      "kitchen",
      `port ${busyExporter.join(" and ")} is in use: core's exporter is running. ` +
        "Stop it first (Ctrl-C in both panes of tmux window 'exporter'), then run this again.",
    );
    process.exit(1);
  }
}

process.on("SIGINT", () => stop(0));
process.on("SIGTERM", () => stop(0));

// The woven renderer's builds, by target: the process running, the
// hash last placed, and whether one was placed at all.
const rendererBuilds = {
  frontend: {
    child: null,
    running: false,
    again: false,
    hash: null,
    placed: false,
  },
  exporter: {
    child: null,
    running: false,
    again: false,
    hash: null,
    placed: false,
  },
};

// Puts the build in `builtDir` where the app of `target` loads it.
// Returns true when it did.
function placeRenderer(target, builtDir) {
  const wasmUrl = `render-wasm.wasm?version=${process.env.VERSION_TAG ?? "develop"}`;
  if (target === "exporter") {
    renderer.placeExporter(
      builtDir,
      path.join(wovenExporterDir, "resources/wasm"),
      wasmUrl,
    );
    return true;
  }
  if (!renderer.hasWovenShared(wovenDir, builtDir)) {
    log(
      "renderer",
      "the woven renderer changes the constants it shares with the frontend: experiments may not",
    );
    return false;
  }
  return renderer.placeFrontend(builtDir, publicJsDir, wasmUrl);
}

async function buildRenderer(target = "frontend") {
  const build = rendererBuilds[target];
  if (build.running) {
    build.again = true;
    return;
  }
  if (!renderer.hasRust(wovenDir)) return;
  const hash = renderer.getHash(wovenDir);
  if (hash === build.hash) return;
  build.running = true;
  const builtDir = await renderer.buildAsync(wovenDir, target, "debug", {
    log: (line) => log("renderer", line),
    onLine: (line) => log("renderer", line),
    onStart: (child) => {
      build.child = child;
    },
  });
  build.child = null;
  build.running = false;
  if (stopping) return;
  if (!builtDir) {
    log(
      "renderer",
      `${target} build failed: the ${target} keeps the renderer it had`,
    );
  } else if (placeRenderer(target, builtDir)) {
    build.hash = hash;
    build.placed = true;
    log(
      "renderer",
      target === "exporter"
        ? "woven renderer in place for the exporter"
        : "woven renderer in place: reload the page",
    );
  }
  if (build.again) {
    build.again = false;
    buildRenderer(target);
  }
}

// The frontend's renderer first: the exporter's waits for it, as they
// share cargo's lock.
async function buildRenderers() {
  await buildRenderer("frontend");
  if (options.exporter) await buildRenderer("exporter");
}

// Resolves once `port` is free, or after `timeout` ms.
async function waitForFreePort(port, timeout = 60000) {
  const end = Date.now() + timeout;
  while (Date.now() < end && !(await isPortFree(port))) {
    await new Promise((resolve) => setTimeout(resolve, 500));
  }
}

function startBackend() {
  // Through bash: the woven copy of the script isn't executable.
  start("backend", "bash", ["./scripts/start-dev"], { cwd: wovenBackendDir });
}

// Stops the backend and starts it again once its port is free.
function restartBackend() {
  const child = children.get("backend");
  if (!child || restarts.has("backend")) return;
  log("kitchen", "the woven experiments changed: restarting the backend");
  restarts.set("backend", async () => {
    await waitForFreePort(backendPort);
    if (!stopping) startBackend();
  });
  try {
    process.kill(-child.pid, "SIGTERM");
  } catch {
    // already gone
  }
}

// The experiments of the last weave, as the weaver's `Woven:` line
// lists them.
let woven = null;

function onWoven(line) {
  const list = line.slice("Woven:".length).trim();
  if (woven !== null && list !== woven && !options["core-backend"]) {
    restartBackend();
  }
  woven = list;
}

// Installs the npm packages the woven experiments need (see npm.mjs)
// before the builds look for them.
// Then it builds the scripts they bundle from them.
async function installExperimentPackages() {
  try {
    const installed = installPackages(
      wovenDir,
      path.join(repoDir, ".pnpm-store"),
    );
    if (installed) {
      log("npm", "installed the experiments' packages");
    }
    for (const outfile of await buildBundles(wovenDir, installed)) {
      log("npm", `bundled ${outfile}`);
    }
  } catch (cause) {
    log("npm", cause.message);
  }
}

let builds = false;

function startBuilds() {
  if (builds) return;
  builds = true;
  start("assets", "node", ["scripts/watch.js"], { cwd: wovenFrontendDir });
  start(
    "shadow",
    "clojure",
    ["-M:dev:shadow-cljs", "watch", "main", "worker"],
    {
      cwd: wovenFrontendDir,
    },
  );
  start("libs", "node", ["scripts/build-libs.js", "--watch"], {
    cwd: wovenFrontendDir,
  });
  if (!options["core-backend"]) {
    startBackend();
  }
  if (options.exporter) {
    start(
      "exporter-shadow",
      "clojure",
      ["-M:dev:shadow-cljs", "watch", "main"],
      { cwd: wovenExporterDir },
    );
    // Through bash, after shadow-cljs's first build: it waits for
    // shadow-cljs's port and for target/app.js, as core's does.
    start("exporter", "bash", ["./scripts/wait-and-start.sh"], {
      cwd: wovenExporterDir,
    });
  }
}

start(
  "weaver",
  "clojure",
  [
    "-M",
    "-m",
    "kitchen.main",
    "watch",
    "--registry",
    path.resolve(repoDir, options.registry),
  ],
  {
    cwd: kitchenDir,
    // The builds need the woven tree, so they start after the first weave.
    onLine: (line) => {
      if (line.startsWith("Woven:")) {
        onWoven(line);
      }
      if (line.startsWith("Files:")) {
        installExperimentPackages().then(startBuilds);
        buildRenderers();
      }
    },
  },
);
