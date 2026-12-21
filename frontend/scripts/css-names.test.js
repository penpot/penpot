import { test } from "node:test";
import assert from "node:assert/strict";

import {
  getOverlayCorePath,
  getScopedPrefix,
  sortOverlaysLast,
} from "./css-names.js";

test("core stylesheets leave the app folder out", () => {
  assert.equal(
    getScopedPrefix(
      "/home/penpot/frontend/src/app/main/ui/workspace",
      "sidebar",
    ),
    "main_ui_workspace_sidebar__",
  );
});

test("experiment stylesheets keep the exp folder", () => {
  assert.equal(
    getScopedPrefix("/home/penpot/woven/frontend/src/exp/tilt", "workspace"),
    "exp_tilt_workspace__",
  );
});

test("the last root folder of the path counts", () => {
  assert.equal(
    getScopedPrefix("/home/exp/frontend/src/app/main/ui", "button"),
    "main_ui_button__",
  );
  assert.equal(
    getScopedPrefix("/srv/app/frontend/src/exp/skew", "workspace"),
    "exp_skew_workspace__",
  );
});

test("an experiment's overlay of a core stylesheet takes core's names", () => {
  assert.equal(
    getScopedPrefix(
      "/home/penpot/woven/frontend/src/exp/motion/overlays/app/main/ui",
      "workspace",
    ),
    "main_ui_workspace__",
  );
});

test("overlays group with the core stylesheet they stand for", () => {
  assert.equal(
    getOverlayCorePath("exp/motion/overlays/app/main/ui/ds/button.scss"),
    "app/main/ui/ds/button.scss",
  );
  assert.equal(
    getOverlayCorePath("exp/motion/main/ui/timeline.scss"),
    "exp/motion/main/ui/timeline.scss",
  );
});

test("overlays come after core's stylesheets", () => {
  assert.deepEqual(
    sortOverlaysLast([
      "exp/motion/overlays/app/main/ui/workspace.scss",
      "app/main/ui/workspace.scss",
      "exp/motion/main/ui/timeline.scss",
    ]),
    [
      "app/main/ui/workspace.scss",
      "exp/motion/main/ui/timeline.scss",
      "exp/motion/overlays/app/main/ui/workspace.scss",
    ],
  );
});
