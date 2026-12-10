import { test, expect } from "@playwright/test";
import DashboardPage from "../pages/DashboardPage";

test.beforeEach(async ({ page }) => {
  await DashboardPage.init(page);

  await DashboardPage.mockRPC(
    page,
    "get-teams",
    "logged-in-user/get-teams-read-only-owner.json",
  );
});

test("A read-only owner can delete a file but not rename or duplicate it", async ({
  page,
}) => {
  await DashboardPage.mockRPC(
    page,
    "get-all-projects",
    "dashboard/get-all-projects.json",
  );

  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDrafts();
  await dashboardPage.goToDrafts();

  await page
    .getByRole("button", { name: /New File 2/ })
    .click({ button: "right" });

  const menu = page.getByRole("menu");
  await expect(menu.getByTestId("file-delete")).toBeVisible();
  await expect(menu.getByTestId("file-rename")).toHaveCount(0);
  await expect(menu.getByTestId("file-duplicate")).toHaveCount(0);
});

test("A read-only owner can delete several files at once", async ({ page }) => {
  await DashboardPage.mockRPC(
    page,
    "get-all-projects",
    "dashboard/get-all-projects.json",
  );

  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDrafts();
  await dashboardPage.goToDrafts();

  const button = page.getByRole("button", { name: /New File 1/ });
  await button.click();
  await page
    .getByRole("button", { name: /New File 2/ })
    .click({ modifiers: ["Shift"] });
  await button.click({ button: "right" });

  const menu = page.getByRole("menu");
  await expect(menu.getByTestId("file-delete-multi")).toBeVisible();
  await expect(menu.getByTestId("duplicate-multi")).toHaveCount(0);
});

test("A read-only owner's pinned project menu offers Delete but no edits", async ({
  page,
}) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.mockRPC(
    "get-projects?team-id=*",
    "dashboard/get-projects-pinned.json",
  );
  await dashboardPage.goToDashboard();

  await page
    .getByTestId("pinned-projects")
    .getByText("New Project 1")
    .click({ button: "right" });

  await expect(page.getByTestId("project-delete")).toBeVisible();
  await expect(page.getByTestId("project-rename")).toHaveCount(0);
  await expect(page.getByTestId("project-duplicate")).toHaveCount(0);
  await expect(page.getByTestId("project-move-to")).toHaveCount(0);
});

test("A read-only owner can delete a trashed project forever but not restore it", async ({
  page,
}) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.mockRPC(
    "get-projects?team-id=*",
    "dashboard/get-projects-deleted.json",
  );
  await dashboardPage.mockRPC(
    "get-team-deleted-files?team-id=*",
    "dashboard/get-team-deleted-files-pending.json",
  );

  const deleteRequest = page.waitForRequest(
    "**/api/main/methods/permanently-delete-team-files",
  );
  await dashboardPage.mockRPC("permanently-delete-team-files", "", {
    status: 500,
  });

  await dashboardPage.goToDeleted();

  await expect(page.getByText("Restore All")).toHaveCount(0);

  await page
    .getByRole("button", { name: /Deleted Design File 1/ })
    .click({ button: "right" });
  await expect(page.getByTestId("delete-file")).toBeVisible();
  await expect(page.getByTestId("restore-file")).toHaveCount(0);
  await page.keyboard.press("Escape");

  const row = page.getByRole("article").filter({ hasText: "Old Project" });
  await row.getByTestId("project-options").click();

  await expect(page.getByTestId("project-restore")).toHaveCount(0);
  await page.getByTestId("project-delete").click();
  await page.getByRole("button", { name: "Delete forever" }).click();

  const body = (await deleteRequest).postData();
  expect(body).toContain("~:project-ids");
  expect(body).toContain("c7ce0794-0992-8105-8004-38e630f7920c");
});
