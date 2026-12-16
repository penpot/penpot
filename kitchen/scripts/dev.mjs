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
//   node kitchen/scripts/dev.mjs [--core-backend]
//
// Stop the normal frontend watch (tmux window "frontend watch",
// `./scripts/watch app`) and the backend (tmux window "backend") first:
// they use the same ports and write the same files. The tool starts:
//
// - the weaver in watch mode, which weaves core and the registry's
//   experiments into tmp/kitchen/woven again on every change;
// - shadow-cljs watch of the woven frontend's `main` and `worker`;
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
// The woven tree links `frontend/resources/public` to core's, so the
// woven build writes where nginx serves from. Ctrl-C stops everything;
// then start the normal watch again, which rebuilds core.

import { spawn } from "node:child_process";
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
  },
});

const repoDir = path.resolve(import.meta.dirname, "../..");
const kitchenDir = path.join(repoDir, "kitchen");
const wovenFrontendDir = path.join(repoDir, "tmp/kitchen/woven/frontend");
const wovenBackendDir = path.join(repoDir, "tmp/kitchen/woven/backend");
const wovenDir = path.join(repoDir, "tmp/kitchen/woven");
const publicJsDir = path.join(repoDir, "frontend/resources/public/js");

// shadow-cljs's nREPL and HTTP ports, from frontend/shadow-cljs.edn.
const shadowPorts = [3447, 3448];

// The backend's HTTP port (PENPOT_HTTP_SERVER_PORT's default).
const backendPort = 6060;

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
  if (rendererBuild.child) {
    try {
      process.kill(-rendererBuild.child.pid, "SIGTERM");
    } catch {
      // already gone
    }
  }
  log(
    "kitchen",
    "stopped. Start the normal watch again: ./scripts/watch app in tmux window 'frontend watch'" +
      (options["core-backend"]
        ? ""
        : ", and the backend: ./scripts/start-dev in tmux window 'backend'") +
      (rendererBuild.placed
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

process.on("SIGINT", () => stop(0));
process.on("SIGTERM", () => stop(0));

// The woven renderer's build: the process running, the hash last
// placed, and whether one was placed at all.
const rendererBuild = {
  child: null,
  running: false,
  again: false,
  hash: null,
  placed: false,
};

async function buildRenderer() {
  if (rendererBuild.running) {
    rendererBuild.again = true;
    return;
  }
  if (!renderer.hasRust(wovenDir)) return;
  const hash = renderer.getHash(wovenDir);
  if (hash === rendererBuild.hash) return;
  rendererBuild.running = true;
  const builtDir = await renderer.buildAsync(wovenDir, "frontend", "debug", {
    log: (line) => log("renderer", line),
    onLine: (line) => log("renderer", line),
    onStart: (child) => {
      rendererBuild.child = child;
    },
  });
  rendererBuild.child = null;
  rendererBuild.running = false;
  if (stopping) return;
  if (!builtDir) {
    log("renderer", "build failed: the app keeps the renderer it had");
  } else if (!renderer.hasWovenShared(wovenDir, builtDir)) {
    log(
      "renderer",
      "the woven renderer changes the constants it shares with the frontend: experiments may not",
    );
  } else if (
    renderer.placeFrontend(
      builtDir,
      publicJsDir,
      `render-wasm.wasm?version=${process.env.VERSION_TAG ?? "develop"}`,
    )
  ) {
    rendererBuild.hash = hash;
    rendererBuild.placed = true;
    log("renderer", "woven renderer in place: reload the page");
  }
  if (rendererBuild.again) {
    rendererBuild.again = false;
    buildRenderer();
  }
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
  if (!options["core-backend"]) {
    startBackend();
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
        startBuilds();
        buildRenderer();
      }
    },
  },
);
