import { test, expect } from "@playwright/test";
import { WorkspacePage } from "../pages/WorkspacePage";

test.beforeEach(async ({ page }) => {
  await WorkspacePage.init(page);
});

const setupFileWithAssets = async (workspace) => {
  await workspace.setupEmptyFile();
  await workspace.mockRPC(/get\-file\?/, "assets/get-file-with-assets.json");
  await workspace.mockRPC(
    "get-file-fragment?file-id=*&fragment-id=015fda4f-caa6-8103-8004-862a9e4b4d4b",
    "assets/get-file-fragment-with-assets-components.json",
  );
  await workspace.mockRPC(
    "get-file-fragment?file-id=*&fragment-id=015fda4f-caa6-8103-8004-862a9e4ad279",
    "assets/get-file-fragmnet-with-assets-page.json",
  );
  await workspace.goToWorkspace({
    fileId: "015fda4f-caa6-8103-8004-862a00dd4f31",
    pageId: "015fda4f-caa6-8103-8004-862a00ddbe94",
  });
};

test("A cut typography name in the text palette shows its tooltip", async ({
  page,
}) => {
  const workspace = new WorkspacePage(page);
  await setupFileWithAssets(workspace);

  await workspace.palette.getByRole("button", { name: "Typographies" }).click();
  await workspace.palette.getByText("Source Sans Pro Regular").first().hover();

  await expect(page.getByRole("tooltip")).toHaveText("Source Sans Pro Regular");
});

test("A history entry identifier shows the full undo group id", async ({
  page,
}) => {
  const workspace = new WorkspacePage(page);
  await workspace.setupEmptyFile();
  await workspace.goToWorkspace();

  await page.keyboard.press("b");
  await workspace.clickWithDragViewportAt(300, 200, 100, 100);
  await page.keyboard.press("ControlOrMeta+Alt+h");
  await page.getByRole("tab", { name: "Actions" }).click();

  const hash = page.locator("[class*='history-entry-hash']").last();
  const label = await hash.textContent();
  await hash.hover();

  const tooltip = page.getByRole("tooltip");
  await expect(tooltip).toBeVisible();
  await expect(tooltip).toHaveText(new RegExp(`^${label}[0-9a-f-]{20,}$`));
});
