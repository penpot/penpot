// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at http://mozilla.org/MPL/2.0/.
//
// Copyright (c) KALEIDOS SUBSIDIARY SL

// Installs the experiments' npm packages: the `package.json` the
// weaver writes at the root of the woven tree when an experiment's
// manifest lists `frontend.npm`. They go into `<woven>/node_modules`,
// which every resolver of the woven frontend (shadow-cljs, esbuild and
// Node) reaches by walking up after core's `frontend/node_modules`.
//
// pnpm runs at the woven root only, with --ignore-workspace, so it
// neither climbs to core's workspace nor goes into the woven
// `frontend/`, whose `node_modules` links to core's: core's packages
// stay untouched. --ignore-scripts keeps the packages' install scripts
// from running. The install runs again only when the `package.json`
// changes.

import { spawnSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";

const stampName = ".kitchen-package.json";

// Returns true when it installed, false when nothing changed, and
// throws when pnpm fails.
export function installPackages(wovenDir, storeDir) {
  const packageFile = path.join(wovenDir, "package.json");
  const stampFile = path.join(wovenDir, "node_modules", stampName);
  if (!fs.existsSync(packageFile)) {
    return false;
  }
  const wanted = fs.readFileSync(packageFile, "utf8");
  if (
    fs.existsSync(stampFile) &&
    fs.readFileSync(stampFile, "utf8") === wanted
  ) {
    return false;
  }
  const result = spawnSync(
    "pnpm",
    [
      "install",
      "--dir",
      wovenDir,
      "--ignore-workspace",
      "--ignore-scripts",
      "--store-dir",
      path.resolve(storeDir),
    ],
    { stdio: "inherit" },
  );
  if (result.status !== 0) {
    throw new Error(
      `pnpm install of the experiments' packages failed (${result.status})`,
    );
  }
  fs.writeFileSync(stampFile, wanted);
  return true;
}
