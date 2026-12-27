import { test, expect } from "@playwright/test";
import { WasmWorkspacePage } from "../../pages/WasmWorkspacePage";
import { BaseWebSocketPage } from "../../pages/BaseWebSocketPage";
import { setupEmptyTokensFileRender } from "./helpers";

test.beforeEach(async ({ page }) => {
  await WasmWorkspacePage.init(page);
  await BaseWebSocketPage.mockRPC(page, "get-teams", "get-teams-tokens.json");
});

test.describe("Tokens tab - common tests", () => {
  test("Clicking tokens tab button opens tokens sidebar tab", async ({
    page,
  }) => {
    await setupEmptyTokensFileRender(page);

    const tokensTabPanel = page.getByRole("tabpanel", { name: "tokens" });

    await expect(tokensTabPanel).toHaveText(/TOKENS/);
    await expect(tokensTabPanel).toHaveText(/Themes/);
  });
});

test.describe("Tokens tab - tools menu", () => {
  test("The tools menu opens from the keyboard and runs Export", async ({
    page,
  }) => {
    await setupEmptyTokensFileRender(page);

    const tools = page.getByRole("button", { name: "Tools" });
    await tools.focus();
    await page.keyboard.press("Enter");

    const exportItem = page.getByRole("menuitem", { name: "Export" });
    await expect(exportItem).toBeVisible();
    await expect(page.getByRole("menuitem", { name: "Import" })).toBeVisible();

    await exportItem.click();
    await expect(page.getByRole("menu")).toBeHidden();
    await expect(page.getByText("Export tokens")).toBeVisible();
  });
});
