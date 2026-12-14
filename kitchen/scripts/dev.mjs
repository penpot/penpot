// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at http://mozilla.org/MPL/2.0/.
//
// Copyright (c) KALEIDOS SUBSIDIARY SL

// Kitchen developer tool: runs the woven build in place of core's
// frontend watch, with hot reload, on the devenv's usual address
// (https://localhost:3449). Run it inside the devenv:
//
//   node kitchen/scripts/dev.mjs
//
// Stop the normal frontend watch first (tmux window "frontend watch",
// `./scripts/watch app`): both use the same shadow-cljs ports and
// write the same files. The tool starts:
//
// - the weaver in watch mode, which weaves core and the registry's
//   experiments into tmp/kitchen/woven again on every change;
// - shadow-cljs watch of the woven frontend's `main` and `worker`;
// - the woven asset watcher (styles, translations, templates).
//
// The woven tree links `frontend/resources/public` to core's, so the
// woven build writes where nginx serves from. Ctrl-C stops everything;
// then start the normal watch again, which rebuilds core.

import { spawn } from "node:child_process";
import net from "node:net";
import path from "node:path";
import { parseArgs } from "node:util";

const { values: options } = parseArgs({
  options: {
    registry: {
      type: "string",
      default: "tmp/kitchen/penpot-kitchen-registry/registry.yaml",
    },
  },
});

const repoDir = path.resolve(import.meta.dirname, "../..");
const kitchenDir = path.join(repoDir, "kitchen");
const wovenFrontendDir = path.join(repoDir, "tmp/kitchen/woven/frontend");

// shadow-cljs's nREPL and HTTP ports, from frontend/shadow-cljs.edn.
const shadowPorts = [3447, 3448];

const children = new Map();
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
    if (!stopping) {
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
  log(
    "kitchen",
    "stopped. Start the normal watch again: ./scripts/watch app in tmux window 'frontend watch'",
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

process.on("SIGINT", () => stop(0));
process.on("SIGTERM", () => stop(0));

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
      if (line.startsWith("Files:")) startBuilds();
    },
  },
);
