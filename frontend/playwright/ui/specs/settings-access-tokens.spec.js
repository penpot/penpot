import { test, expect } from "@playwright/test";
import DashboardPage from "../pages/DashboardPage";

test.beforeEach(async ({ page }) => {
  await DashboardPage.init(page);
});

test("The access token dialog picks an expiration from its select", async ({
  page,
}) => {
  await DashboardPage.mockConfigFlags(page, [
    "disable-onboarding",
    "enable-access-tokens",
  ]);
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupAccessTokensEmpty();
  await dashboardPage.createAccessToken();

  await page.goto("/?screen=settings-integrations");
  await page.getByRole("button", { name: "Create new access token" }).click();

  const dialog = page.getByRole("dialog");
  await expect(dialog).toBeVisible();
  await dialog.getByRole("textbox").fill("CI token");

  // The list opens in a portal, so the dialog does not clip it, and
  // picking an option does not close the dialog.
  await dialog.getByRole("combobox").click();
  await expect(page.getByRole("option")).toHaveCount(5);
  await expect(dialog.getByRole("option")).toHaveCount(0);
  await page.getByRole("option", { name: "180 days" }).click();
  await expect(dialog).toBeVisible();
  await expect(dialog.getByRole("combobox")).toHaveText("180 days");

  await dialog.getByRole("button", { name: "Create access token" }).click();
  await expect(
    dialog.getByRole("heading", { name: "Access token created" }),
  ).toBeVisible();

  await page.keyboard.press("Escape");
  await expect(dialog).toBeHidden();
});
