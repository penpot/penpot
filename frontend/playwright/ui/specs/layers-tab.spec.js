import { test, expect } from "@playwright/test";
import { WasmWorkspacePage } from "../pages/WasmWorkspacePage";

test.beforeEach(async ({ page }) => {
  await WasmWorkspacePage.init(page);
});

test("BUG 7466 - Layers tab height extends to the bottom when 'Pages' is collapsed", async ({
  page,
}) => {
  const workspace = new WasmWorkspacePage(page);
  await workspace.setupEmptyFile();

  await workspace.goToWorkspace();

  const { height: heightExpanded } = await workspace.layers.boundingBox();
  await workspace.togglePages();
  const { height: heightCollapsed } = await workspace.layers.boundingBox();

  expect(heightExpanded > heightCollapsed);
});

test("The layer visibility and lock buttons show their names in DS tooltips", async ({
  page,
}) => {
  const workspace = new WasmWorkspacePage(page);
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

  const row = workspace.layers.getByTestId("layer-row").first();
  await row.hover();

  await row.getByRole("button", { name: "Hide" }).hover();
  await expect(page.getByRole("tooltip", { name: "Hide" })).toBeVisible();

  await row.getByRole("button", { name: "Lock" }).hover();
  await expect(page.getByRole("tooltip", { name: "Lock" })).toBeVisible();
});
