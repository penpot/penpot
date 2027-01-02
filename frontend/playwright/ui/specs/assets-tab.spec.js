import { test, expect } from "@playwright/test";
import { WasmWorkspacePage } from "../pages/WasmWorkspacePage";

test.beforeEach(async ({ page }) => {
  await WasmWorkspacePage.init(page);
  await WasmWorkspacePage.mockConfigFlags(page, ["enable-token-lib-sync"]);
});

async function mockLinkedLibraryInventory(page) {
  const inventory = { linked: false };
  await page.route("**/api/main/methods/get-file-libraries?*", (route) =>
    route.fulfill({
      status: 200,
      contentType: "application/transit+json",
      path: `playwright/data/workspace/${
        inventory.linked
          ? "get-file-libraries-library.json"
          : "get-file-libraries-empty.json"
      }`,
    }),
  );
  return inventory;
}

test("User adds a library and its automatically selected in the color palette", async ({
  page,
}) => {
  const workspacePage = new WasmWorkspacePage(page);
  await workspacePage.setupEmptyFile();

  // The workspace refreshes the linked-library inventory after linking and
  // unlinking, so the mock follows the link state.
  const inventory = await mockLinkedLibraryInventory(page);

  await workspacePage.mockRPC(
    "link-file-to-library",
    "workspace/link-file-to-library.json",
  );
  await workspacePage.mockRPC(
    "unlink-file-from-library",
    "workspace/unlink-file-from-library.json",
  );
  await workspacePage.mockRPC(
    "get-team-shared-files?team-id=*",
    "workspace/get-team-shared-libraries-non-empty.json",
  );

  await workspacePage.goToWorkspace();

  // Add Testing library 1
  await workspacePage.clickColorPalette();
  await workspacePage.clickAssets();
  // Now the get-file call should return a library
  await workspacePage.mockRPC(/get\-file\?/, "workspace/get-file-library.json");
  await workspacePage.openLibrariesModal();
  await workspacePage.librariesModal.getByRole("tab", { name: "Libraries" }).click();
  inventory.linked = true;
  await workspacePage.clickLibrary("Testing library 1");
  await workspacePage.closeLibrariesModal();

  await expect(
    workspacePage.palette.getByRole("button", { name: "test-color-187cd5" }),
  ).toBeVisible();

  // Remove Testing library 1
  await workspacePage.openLibrariesModal();
  await workspacePage.librariesModal.getByRole("tab", { name: "This file" }).click();
  inventory.linked = false;
  await workspacePage.clickLibrary("Testing library 1");
  await workspacePage.closeLibrariesModal();

  await expect(
    workspacePage.palette.getByText(
      "There are no color styles in your library yet",
    ),
  ).toBeVisible();
});

test("BUG 10090 - Local library should be expanded by default", async ({
  page,
}) => {
  const workspacePage = new WasmWorkspacePage(page);
  await workspacePage.setupEmptyFile(page);

  await workspacePage.goToWorkspace();

  await workspacePage.clickAssets();

  await expect(workspacePage.sidebar.getByText("Local library")).toBeVisible();
  await expect(workspacePage.sidebar.getByText("Components")).toBeVisible();
  await expect(workspacePage.sidebar.getByText("Colors")).toBeVisible();
  await expect(workspacePage.sidebar.getByText("Typographies")).toBeVisible();
});

test("The assets filter button shows its name in a tooltip", async ({
  page,
}) => {
  const workspacePage = new WasmWorkspacePage(page);
  await workspacePage.setupEmptyFile(page);
  await workspacePage.goToWorkspace();
  await workspacePage.clickAssets();

  await workspacePage.sidebar.getByRole("button", { name: "Filter" }).hover();

  await expect(page.getByRole("tooltip")).toHaveText("Filter");
});

test("A connected library shows the open library link tooltip", async ({
  page,
}) => {
  const workspacePage = new WasmWorkspacePage(page);
  await workspacePage.setupEmptyFile();
  const inventory = await mockLinkedLibraryInventory(page);
  await workspacePage.mockRPC(
    "link-file-to-library",
    "workspace/link-file-to-library.json",
  );
  await workspacePage.mockRPC(
    "get-team-shared-files?team-id=*",
    "workspace/get-team-shared-libraries-non-empty.json",
  );
  await workspacePage.goToWorkspace();
  await workspacePage.clickAssets();
  await expect(
    workspacePage.sidebar.getByRole("link", { name: "Open library file" }),
  ).toHaveCount(0);
  await workspacePage.mockRPC(/get\-file\?/, "workspace/get-file-library.json");
  await workspacePage.openLibrariesModal();
  await workspacePage.librariesModal
    .getByRole("tab", { name: "Libraries" })
    .click();
  inventory.linked = true;
  await workspacePage.clickLibrary("Testing library 1");
  await workspacePage.closeLibrariesModal();

  const link = workspacePage.sidebar.getByRole("link", {
    name: "Open library file",
  });
  await link.hover();

  await expect(page.getByRole("tooltip")).toHaveText("Open library file");
});

test("A variant component shows its number of variants in a tooltip", async ({
  page,
}) => {
  const workspacePage = new WasmWorkspacePage(page);
  await workspacePage.setupEmptyFile();
  await workspacePage.mockRPC(
    /get\-file\?/,
    "workspace/get-file-not-empty.json",
  );
  await workspacePage.mockRPC(
    "update-file?id=*",
    "workspace/update-file-create-rect.json",
  );
  await workspacePage.goToWorkspace({
    fileId: "6191cd35-bb1f-81f7-8004-7cc63d087374",
    pageId: "6191cd35-bb1f-81f7-8004-7cc63d087375",
  });

  await workspacePage.clickLeafLayer("Rectangle");
  await page.keyboard.press("ControlOrMeta+k");
  await expect(
    workspacePage.layers
      .getByTestId("layer-row")
      .filter({ hasText: "Rectangle" })
      .getByTestId("icon-component"),
  ).toBeVisible();
  await page.keyboard.press("ControlOrMeta+k");

  await workspacePage.clickAssets();
  await workspacePage.sidebar.getByText("Components", { exact: true }).click();
  await workspacePage.sidebar
    .locator("[class*='component-item-variant-mark']")
    .first()
    .hover();

  await expect(page.getByRole("tooltip")).toHaveText("2 Variants");
});
