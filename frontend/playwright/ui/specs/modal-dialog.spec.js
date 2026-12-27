import { test, expect } from "@playwright/test";
import DashboardPage from "../pages/DashboardPage";

test.beforeEach(async ({ page }) => {
  await DashboardPage.init(page);
});

const openDeleteTeamConfirm = async (page) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDashboardFull();
  await DashboardPage.mockRPC(
    page,
    "get-teams",
    "logged-in-user/get-teams-complete-owner.json",
  );
  await dashboardPage.goToDashboard();
  await dashboardPage.teamDropdown.click();
  await page.getByText("Second Team").click();
  await page.getByTestId("team-options-button").click();
  await page.getByTestId("delete-team").click();
  return page.getByRole("dialog");
};

test("A confirm dialog closes once and cancels on Escape", async ({ page }) => {
  const deleteCalls = [];
  page.on("request", (request) => {
    if (request.url().includes("/delete-team")) {
      deleteCalls.push(request);
    }
  });

  const dialog = await openDeleteTeamConfirm(page);
  await expect(dialog).toBeVisible();

  // Clicks and right-clicks inside the dialog keep it open.
  await dialog.getByRole("heading").first().click();
  await dialog.getByRole("heading").first().click({ button: "right" });
  await expect(dialog).toBeVisible();

  // A click outside does not close a confirm.
  await page.mouse.click(5, 5);
  await expect(dialog).toBeVisible();

  await page.keyboard.press("Escape");
  await expect(dialog).toBeHidden();
  expect(deleteCalls).toHaveLength(0);
});

test("A confirm dialog closes with its close button and runs its action on accept", async ({
  page,
}) => {
  let dialog = await openDeleteTeamConfirm(page);
  await dialog.getByRole("button", { name: "Close" }).click();
  await expect(dialog).toBeHidden();

  await page.getByTestId("team-options-button").click();
  await page.getByTestId("delete-team").click();
  dialog = page.getByRole("dialog");

  const deleteRequest = page.waitForRequest("**/delete-team");
  await dialog.getByRole("button", { name: "Delete team" }).click();
  await deleteRequest;
  await expect(dialog).toBeHidden();
});

test("The import dialog cancels the import on Escape", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDrafts();
  await dashboardPage.goToDrafts();

  await page.getByRole("button", { name: "Options" }).first().click();
  const fileChooser = page.waitForEvent("filechooser");
  await page.getByText("Import Penpot files").click();
  await (
    await fileChooser
  ).setFiles({
    name: "broken.penpot",
    mimeType: "application/zip",
    buffer: Buffer.from("not a penpot file"),
  });

  const dialog = page.getByRole("dialog");
  await expect(dialog.getByText("broken.penpot")).toBeVisible();

  await page.keyboard.press("Escape");
  await expect(dialog).toBeHidden();
});
