import { test, expect } from "@playwright/test";
import { WorkspacePage } from "../pages/WorkspacePage";

// The file has three component copies: one whose main is still on the
// page, one whose main was deleted, and one that points at a file the
// current file does not use.
const fileId = "0810e161-5477-81e1-8008-d94c91d8ab73";
const pageId = "0810e161-5477-81e1-8008-d94c91d8ab74";

const brokenIndicator = (workspacePage) =>
  workspacePage.rightSidebar.getByTestId("broken-copy-indicator");

test.beforeEach(async ({ page }) => {
  await WorkspacePage.init(page);
  const workspacePage = new WorkspacePage(page);
  await workspacePage.setupEmptyFile();
  await workspacePage.mockRPC(
    /get\-file\?/,
    "workspace/get-file-broken-copies.json",
  );
  await workspacePage.goToWorkspace({ fileId, pageId });
});

test("Shows the broken indicator on a copy whose main was deleted", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  await workspacePage.clickLeafLayer("Deleted copy");

  await expect(brokenIndicator(workspacePage)).toBeVisible();
});

test("Shows the broken indicator on a copy from a file not in use", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  await workspacePage.clickLeafLayer("Orphan copy");

  await expect(brokenIndicator(workspacePage)).toBeVisible();
});

test("Shows the tooltip when hovering the broken indicator", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  await workspacePage.clickLeafLayer("Orphan copy");

  await brokenIndicator(workspacePage).hover();

  await expect(page.getByRole("tooltip")).toHaveText(
    "Main component not found. This copy won’t receive updates.",
  );
});

test("Shows no broken indicator on a copy whose main exists", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  await workspacePage.clickLeafLayer("Healthy copy");

  await expect(
    workspacePage.rightSidebar.getByTestId("component-pill-button"),
  ).toBeVisible();
  await expect(brokenIndicator(workspacePage)).toHaveCount(0);
});

test("Shows the broken indicator when every selected copy is broken", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  await workspacePage.clickLeafLayer("Deleted copy");
  await workspacePage.clickLeafLayer("Orphan copy", { modifiers: ["Shift"] });

  await expect(brokenIndicator(workspacePage)).toBeVisible();
});

// "Banner" is a main with a copy of the local "Icon" inside ("Nested in
// main"), and "Banner copy" is a copy of it ("Nested in copy"). Both nested
// copies are healthy until the "Icon" main is deleted.
const breakNestedCopies = async (workspacePage) => {
  await workspacePage.clickLeafLayer("Icon");
  await workspacePage.page.keyboard.press("Delete");

  for (const parent of ["Banner", "Banner copy"]) {
    await workspacePage.layers
      .getByTestId("layer-row")
      .filter({ has: workspacePage.page.getByText(parent, { exact: true }) })
      .getByTestId("toggle-content")
      .click();
  }
};

const openComponentMenu = async (workspacePage) => {
  await workspacePage.rightSidebar
    .getByRole("button", { name: "Options" })
    .click();
};

test("Offers detach on a broken copy nested in a main", async ({ page }) => {
  const workspacePage = new WorkspacePage(page);
  await breakNestedCopies(workspacePage);
  await workspacePage.clickLeafLayer("Nested in main");

  await expect(brokenIndicator(workspacePage)).toBeVisible();
  await openComponentMenu(workspacePage);
  await expect(page.getByText("Detach instance")).toBeVisible();
});

test("Offers no detach on a broken copy nested in a copy", async ({ page }) => {
  const workspacePage = new WorkspacePage(page);
  await breakNestedCopies(workspacePage);
  await workspacePage.clickLeafLayer("Nested in copy");

  await expect(brokenIndicator(workspacePage)).toBeVisible();
  // A copy inside another copy has no menu entries, so no options button.
  await expect(
    workspacePage.rightSidebar.getByRole("button", { name: "Options" }),
  ).toHaveCount(0);
});

// A selection only offers the actions that every selected component allows.

test("Offers only detach on a mix of broken and healthy copies", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  await workspacePage.clickLeafLayer("Deleted copy");
  await workspacePage.clickLeafLayer("Healthy copy", {
    modifiers: ["ControlOrMeta"],
  });

  await expect(brokenIndicator(workspacePage)).toHaveCount(0);
  await openComponentMenu(workspacePage);
  await expect(page.getByText("Detach instances")).toBeVisible();
  await expect(page.getByText("Restore main component")).toHaveCount(0);
  await expect(page.getByText("Reset overrides")).toHaveCount(0);
});

test("Offers only detach on the right-click menu of broken and healthy copies", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  await workspacePage.clickLeafLayer("Deleted copy");
  await workspacePage.clickLeafLayer("Healthy copy", {
    modifiers: ["ControlOrMeta"],
  });
  await workspacePage.layerRow("Healthy copy").click({ button: "right" });

  const contextMenu = workspacePage.contextMenuForShape;
  await expect(contextMenu.getByText("Detach instances")).toBeVisible();
  await expect(contextMenu.getByText("Restore main component")).toHaveCount(0);
  await expect(contextMenu.getByText("Reset overrides")).toHaveCount(0);
});

test("Offers no actions on a main selected with a copy", async ({ page }) => {
  const workspacePage = new WorkspacePage(page);
  await workspacePage.selectLayer("Banner");
  await workspacePage
    .layerRow("Healthy copy")
    .click({ modifiers: ["ControlOrMeta"] });

  await expect(
    workspacePage.rightSidebar.getByTestId("component-pill-button"),
  ).toBeVisible();
  await expect(
    workspacePage.rightSidebar.getByRole("button", { name: "Options" }),
  ).toHaveCount(0);
});

test("Offers no actions when a broken copy nested in a broken copy is selected", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  // Deleting the "Icon" main breaks "Nested in copy", and deleting the
  // "Banner" main breaks "Banner copy", which holds it.
  await breakNestedCopies(workspacePage);
  await workspacePage.selectLayer("Banner");
  await page.keyboard.press("Delete");

  await workspacePage.clickLeafLayer("Nested in copy");
  await workspacePage.clickLeafLayer("Deleted copy", {
    modifiers: ["ControlOrMeta"],
  });

  await expect(brokenIndicator(workspacePage)).toBeVisible();
  await expect(
    workspacePage.rightSidebar.getByRole("button", { name: "Options" }),
  ).toHaveCount(0);
});

test("Keeps the actions of a copy selected with a layer of another copy", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  // The layers inside a copy are not components: they must not take the
  // actions of the selected copies away.
  await workspacePage.clickToggableLayer("Healthy copy");
  await workspacePage.selectLayer("Deleted copy");
  const healthyCopyLayer = page
    .getByTestId("children-d8f8bf78-0231-80d8-8008-d94d164a297d")
    .getByTestId("layer-row");
  await healthyCopyLayer.click({ modifiers: ["ControlOrMeta"] });
  await healthyCopyLayer.click({ button: "right" });

  const contextMenu = workspacePage.contextMenuForShape;
  await expect(contextMenu.getByText("Restore main component")).toBeVisible();
});

// "Chip" has two variants: "Default" and "Active". The "Active" main was
// deleted, so "Active copy 1" and "Active copy 2" are broken and "Default
// copy" is healthy.
const variantProperty = (workspacePage) =>
  workspacePage.rightSidebar.getByText("State", { exact: true });

test("Hides the variant properties of broken and healthy variant copies", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  await workspacePage.clickLeafLayer("Default copy");
  await expect(variantProperty(workspacePage)).toBeVisible();

  await workspacePage.clickLeafLayer("Active copy 1", {
    modifiers: ["ControlOrMeta"],
  });

  await expect(
    workspacePage.rightSidebar.getByTestId("component-pill-button"),
  ).toContainText("Mixed");
  await expect(brokenIndicator(workspacePage)).toHaveCount(0);
  await expect(variantProperty(workspacePage)).toHaveCount(0);
  await openComponentMenu(workspacePage);
  await expect(page.getByText("Detach instances")).toBeVisible();
  await expect(page.getByText("Restore variant")).toHaveCount(0);
});

test("Hides the variant properties of broken variant copies", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  await workspacePage.clickLeafLayer("Active copy 1");
  await workspacePage.clickLeafLayer("Active copy 2", {
    modifiers: ["ControlOrMeta"],
  });

  await expect(
    workspacePage.rightSidebar.getByTestId("component-pill-button"),
  ).toContainText("Mixed");
  await expect(brokenIndicator(workspacePage)).toBeVisible();
  await expect(variantProperty(workspacePage)).toHaveCount(0);
  await openComponentMenu(workspacePage);
  await expect(page.getByText("Detach instances")).toBeVisible();
  await expect(page.getByText("Restore variant")).toBeVisible();
});

test("Describes the broken state on the component button", async ({ page }) => {
  const workspacePage = new WorkspacePage(page);
  await workspacePage.clickLeafLayer("Orphan copy");

  await expect(
    workspacePage.rightSidebar.getByTestId("component-pill-button"),
  ).toHaveAccessibleName("Orphan copy");
  await expect(
    workspacePage.rightSidebar.getByTestId("component-pill-button"),
  ).toHaveAccessibleDescription(
    "Main component not found. This copy won’t receive updates.",
  );
});
