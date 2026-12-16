// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at http://mozilla.org/MPL/2.0/.
//
// Copyright (c) KALEIDOS SUBSIDIARY SL

// Kitchen release build: weaves core and the registry's experiments
// into a release tree and builds the frontend bundle from it, and with
// --backend the backend jar too. Run it inside the devenv:
//
//   node kitchen/scripts/build.mjs [--registry FILE] [--out DIR] [--version develop] [--backend] [--exporter]
//
// The bundle lands in <out>/frontend/target/dist, as core's
// `frontend/scripts/build` leaves it, and the jar in
// <out>/backend/target/penpot.jar. The woven backend knows the
// experiments: core's backend rejects the changes that carry their
// data, so a release with experiments that store data needs it. A registry with no experiments
// gives core's own bundle, which the checks use as their baseline.
// Only experiments pinned to a commit of their repository are woven:
// `local` entries are for development and are left out, with a report.
//
// It runs the frontend steps of core's `scripts/build`. It installs
// nothing into core: the release tree links core's node_modules, so
// `pnpm` there would change core's packages. The only install is of
// the experiments' own npm packages, at the root of the release tree
// (see npm.mjs). When an experiment brings Rust,
// the renderer is built from the woven tree in release mode (see
// renderer.mjs, which caches it); otherwise it comes from core's last
// `render-wasm/build frontend`. With --exporter the woven exporter gets
// its renderer the same way, in exporter/resources/wasm. The design
// system's styles come from core's last `packages/ui` build, and
// plugins from core's last plugin build, when there is one.
// `manage.sh build-frontend-bundle --kitchen REGISTRY` runs core's
// build first, which installs and builds all of them.
//
// The release compile is the heaviest step: its JVM heap is capped at
// --max-heap (3g by default). Stop the frontend watch first when
// memory is short.

import { spawnSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { buildBundles, installPackages } from "./npm.mjs";
import { parseArgs } from "node:util";
import * as renderer from "./renderer.mjs";

const { values: options } = parseArgs({
  options: {
    registry: {
      type: "string",
      default: "tmp/kitchen/penpot-kitchen-registry/registry.yaml",
    },
    out: { type: "string", default: "tmp/kitchen/release" },
    version: { type: "string", default: "develop" },
    "max-heap": { type: "string", default: "3g" },
    backend: { type: "boolean", default: false },
    exporter: { type: "boolean", default: false },
  },
});

const repoDir = path.resolve(import.meta.dirname, "../..");
const kitchenDir = path.join(repoDir, "kitchen");
const coreFrontendDir = path.join(repoDir, "frontend");
const outDir = path.resolve(repoDir, options.out);
const frontendDir = path.join(outDir, "frontend");
const publicDir = path.join(frontendDir, "resources/public");
const distDir = path.join(frontendDir, "target/dist");

function log(line) {
  console.log(`[kitchen build] ${line}`);
}

function run(command, args, { cwd, env } = {}) {
  log(`${command} ${args.join(" ")}`);
  const result = spawnSync(command, args, {
    cwd,
    env: { ...process.env, ...env },
    stdio: "inherit",
  });
  if (result.error) throw result.error;
  if (result.status !== 0) {
    log(`failed: ${command} ${args.join(" ")} (exit ${result.status})`);
    process.exit(result.status ?? 1);
  }
}

// Removes a folder of the release tree, refusing anything that is a
// link or lies outside it: those could be core's.
function removeOwnFolder(dir) {
  if (!dir.startsWith(outDir + path.sep)) {
    throw new Error(`refusing to remove ${dir}: outside ${outDir}`);
  }
  if (fs.existsSync(dir) && fs.lstatSync(dir).isSymbolicLink()) {
    throw new Error(`refusing to remove ${dir}: it is a link`);
  }
  fs.rmSync(dir, { recursive: true, force: true });
}

function copyIfPresent(from, to) {
  if (fs.existsSync(from)) {
    fs.cpSync(from, to, { recursive: true });
    return true;
  }
  log(`skipped, not built in core: ${path.relative(repoDir, from)}`);
  return false;
}

// ---- Weave

run(
  "clojure",
  [
    "-J-Xmx1g",
    "-M",
    "-m",
    "kitchen.main",
    "weave",
    "--registry",
    path.resolve(repoDir, options.registry),
    "--out",
    outDir,
    "--own-public",
    "--pinned-only",
  ],
  { cwd: kitchenDir },
);

// ---- The experiments' npm packages

installPackages(outDir, path.join(repoDir, ".pnpm-store"));

// ---- Build, as frontend/scripts/build does

const buildTs = Math.floor(Date.now() / 1000);
const versionTag = `${options.version}-${buildTs}`;
const mainOutputDir = `resources/public/js/${versionTag}`;
const env = {
  BUILD_DATE: new Date().toUTCString(),
  BUILD_TS: String(buildTs),
  VERSION: options.version,
  VERSION_TAG: versionTag,
  PENPOT_VERSIONED_ASSETS: "true",
  PENPOT_MAIN_OUTPUT_DIR: mainOutputDir,
  PENPOT_WORKER_OUTPUT_DIR: `${mainOutputDir}/worker`,
  PENPOT_WORKER_ASSET_PATH: `/js/${versionTag}/worker`,
  NODE_ENV: "production",
  JAVA_TOOL_OPTIONS: `-Xmx${options["max-heap"]}`,
};

const { validateBuildId } = await import(
  path.join(frontendDir, "scripts/asset-paths.js")
);
validateBuildId(versionTag);

removeOwnFolder(distDir);
removeOwnFolder(publicDir);
fs.mkdirSync(path.join(publicDir, "css"), { recursive: true });
// The scripts the experiments bundle from their packages (see npm.mjs).
await buildBundles(outDir, true);
fs.mkdirSync(distDir, { recursive: true });

// The renderer: the woven one when an experiment brings Rust, else
// the output of core's last `render-wasm/build frontend`. Placed as
// that build's `copy_artifacts` (render-wasm/_build_env) places it for
// a versioned release: the module, its wasm, and the bundle the worker
// imports.
function getCoreRenderDir() {
  const renderInfoFile = path.join(
    repoDir,
    "render-wasm/target/frontend/build-info.json",
  );
  if (!fs.existsSync(renderInfoFile)) {
    log("no renderer in core: run render-wasm/build frontend first");
    process.exit(1);
  }
  return JSON.parse(fs.readFileSync(renderInfoFile, "utf8")).artifact_dir;
}

function buildWovenRenderer(target) {
  const builtDir = renderer.build(outDir, target, "release", log);
  if (!builtDir) {
    log(`failed: the woven renderer for ${target}`);
    process.exit(1);
  }
  if (!renderer.hasWovenShared(outDir, builtDir)) {
    log(
      "the woven renderer changes the constants it shares with the frontend: experiments may not",
    );
    process.exit(1);
  }
  return builtDir;
}

const wovenRust = renderer.hasRust(outDir);
const renderDir = wovenRust
  ? buildWovenRenderer("frontend")
  : getCoreRenderDir();
if (
  !renderer.placeFrontend(
    renderDir,
    path.join(publicDir, "js", versionTag),
    "render-wasm.wasm",
  )
) {
  log("failed: placing the renderer");
  process.exit(1);
}
log(`renderer from ${path.relative(repoDir, renderDir)}`);

if (options.exporter) {
  if (wovenRust) {
    renderer.placeExporter(
      buildWovenRenderer("exporter"),
      path.join(outDir, "exporter/resources/wasm"),
      `render-wasm.wasm?version=${versionTag}`,
    );
    log("exporter renderer in exporter/resources/wasm");
  } else if (
    !copyIfPresent(
      path.join(repoDir, "exporter/resources/wasm"),
      path.join(outDir, "exporter/resources/wasm"),
    )
  ) {
    log("run render-wasm/build exporter in core first");
    process.exit(1);
  }
}

// The design system's styles, which the `packages/ui` build copies
// into the public folder.
if (
  !copyIfPresent(
    path.join(coreFrontendDir, "packages/ui/dist/ui.css"),
    path.join(publicDir, "css/ui.css"),
  )
) {
  log("run pnpm run build in core's frontend/packages/ui first");
  process.exit(1);
}

run("node", ["scripts/release-shadow.js", "main", "worker"], {
  cwd: frontendDir,
  env,
});
run("node", ["scripts/build-libs.js"], { cwd: frontendDir, env });
run("node", ["scripts/build-app-assets.js"], { cwd: frontendDir, env });

fs.cpSync(publicDir, distDir, { recursive: true });
copyIfPresent(
  path.join(repoDir, "plugins/dist/apps"),
  path.join(distDir, "plugins"),
);
copyIfPresent(
  path.join(repoDir, "mcp/packages/plugin/dist"),
  path.join(distDir, "plugins/mcp"),
);

log(`bundle ${versionTag} in ${path.relative(repoDir, distDir)}`);

const mcpToolsDir = path.join(outDir, "mcp/extra-tools");
if (fs.existsSync(mcpToolsDir)) {
  log(
    `MCP tools of the experiments in ${path.relative(repoDir, mcpToolsDir)}: point the MCP server's PENPOT_MCP_EXTRA_TOOLS_DIR to it`,
  );
}

const mcpDocsDir = path.join(outDir, "mcp/extra-docs");
if (fs.existsSync(mcpDocsDir)) {
  log(
    `MCP instructions and API types of the experiments in ${path.relative(repoDir, mcpDocsDir)}: point the MCP server's PENPOT_MCP_EXTRA_DOCS_DIR to it`,
  );
}

// ---- Backend, as backend/scripts/build makes its jar

if (options.backend) {
  const backendDir = path.join(outDir, "backend");
  const classesDir = path.join(backendDir, "target/classes");
  removeOwnFolder(path.join(backendDir, "target"));
  fs.mkdirSync(classesDir, { recursive: true });
  fs.writeFileSync(
    path.join(classesDir, "version.txt"),
    `${options.version}\n`,
  );
  run("clojure", ["-T:build", "jar"], {
    cwd: backendDir,
    env: { JAVA_TOOL_OPTIONS: `-Xmx${options["max-heap"]}` },
  });
  log(
    `backend jar in ${path.relative(repoDir, path.join(backendDir, "target/penpot.jar"))}`,
  );
}
