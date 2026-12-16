import { test } from "node:test";
import assert from "node:assert/strict";

import { getScopedPrefix } from "./css-names.js";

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
