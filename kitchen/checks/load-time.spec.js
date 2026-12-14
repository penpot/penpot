// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at http://mozilla.org/MPL/2.0/.
//
// Copyright (c) KALEIDOS SUBSIDIARY SL

// Kitchen load-time check: records what loading the app leaves behind
// on the pages where v0 experiments load (dashboard, workspace and
// viewer), with every experiment off. `kitchen/scripts/check-release.mjs`
// copies it into each release tree's e2e specs, runs it against that
// tree's bundle and compares the core baseline with the woven build:
// installed experiments that are off must change none of it.
//
// It records the window's own properties, the keys in local and
// session storage, and the event listeners on window and document.
// The app's own atoms are out of reach in an advanced-compiled bundle;
// what an experiment leaves at load shows up in these. The pages are set up with the e2e suite's
// mocked backend, as the specs next to it.

import fs from "node:fs";
import { test } from "@playwright/test";
import { DashboardPage } from "../pages/DashboardPage";
import { ViewerPage } from "../pages/ViewerPage";
import { WasmWorkspacePage } from "../pages/WasmWorkspacePage";

const fingerprints = {};

async function getListeners(cdp, expression) {
  const { result } = await cdp.send("Runtime.evaluate", { expression });
  const { listeners } = await cdp.send("DOMDebugger.getEventListeners", {
    objectId: result.objectId,
  });
  const counts = {};
  for (const { type } of listeners) {
    counts[type] = (counts[type] ?? 0) + 1;
  }
  return counts;
}

async function record(name, page) {
  // Let deferred work at load (timers, idle callbacks) run first.
  await page.waitForTimeout(2000);
  const cdp = await page.context().newCDPSession(page);
  fingerprints[name] = {
    // Playwright adds its own globals, and Closure names some with a
    // number that changes on every load: those say nothing of the app.
    globals: await page.evaluate(() =>
      Object.getOwnPropertyNames(window)
        .filter((name) => !name.startsWith("__playwright"))
        .map((name) => name.replace(/^(closure_(?:lm|uid))_\d+$/, "$1_*"))
        .sort(),
    ),
    storage: await page.evaluate(() =>
      [
        ...Object.keys(localStorage).map((key) => `local ${key}`),
        ...Object.keys(sessionStorage).map((key) => `session ${key}`),
      ].sort(),
    ),
    listeners: {
      window: await getListeners(cdp, "window"),
      document: await getListeners(cdp, "document"),
    },
  };
  await cdp.detach();
}

test.afterAll(() => {
  fs.writeFileSync(
    process.env.KITCHEN_LOAD_OUT,
    JSON.stringify(fingerprints, null, 2),
  );
});

test("dashboard", async ({ page }) => {
  await DashboardPage.init(page);
  const dashboard = new DashboardPage(page);
  await dashboard.goToDashboard();
  await dashboard.goToFonts();
  await record("dashboard", page);
});

test("workspace", async ({ page }) => {
  await WasmWorkspacePage.init(page);
  const workspace = new WasmWorkspacePage(page);
  await workspace.setupEmptyFile(page);
  await workspace.goToWorkspace();
  await record("workspace", page);
});

test("viewer", async ({ page }) => {
  await ViewerPage.init(page);
  const viewer = new ViewerPage(page);
  await viewer.setupLoggedInUser();
  await viewer.setupFileWithSingleBoard();
  await viewer.goToViewer({
    fileId: "dd5cc0bb-91ff-81b9-8004-77df9cd3edb1",
    pageId: "dd5cc0bb-91ff-81b9-8004-77df9cd3edb2",
  });
  await record("viewer", page);
});
