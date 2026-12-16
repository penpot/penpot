import { test, expect } from "@playwright/test";
import { WorkspacePage } from "../pages/WorkspacePage";

test.beforeEach(async ({ page }) => {
  await WorkspacePage.init(page);
});

test("The slide animation way and direction can be changed", async ({
  page,
}) => {
  const workspace = new WorkspacePage(page);
  await workspace.setupEmptyFile();
  await workspace.goToWorkspace();

  await page.keyboard.press("b");
  await workspace.clickWithDragViewportAt(150, 200, 120, 120);
  await expect(workspace.layers.getByTestId("layer-row")).toHaveCount(1);
  await page.keyboard.press("ControlOrMeta+d");
  await expect(workspace.layers.getByTestId("layer-row")).toHaveCount(2);
  await workspace.rightSidebar.getByRole("tab", { name: "Prototype" }).click();
  await workspace.rightSidebar
    .getByRole("button", { name: "Add interaction" })
    .click();
  await workspace.rightSidebar
    .getByRole("button", { name: "Options" })
    .first()
    .click();
  await workspace.rightSidebar
    .getByRole("combobox")
    .filter({ hasText: "None" })
    .click();
  await page.getByRole("option", { name: "Slide" }).click();

  const out = workspace.rightSidebar.getByRole("button", {
    name: "Out",
    exact: true,
  });
  await out.click();
  await expect(out).toHaveAttribute("aria-pressed", "true");

  const up = workspace.rightSidebar.getByRole("button", {
    name: "Up",
    exact: true,
  });
  await up.click();
  await expect(up).toHaveAttribute("aria-pressed", "true");
});
