import { readFile } from "node:fs/promises";
import { test, expect } from "@playwright/test";
import DashboardPage from "../pages/DashboardPage";

test.beforeEach(async ({ page }) => {
  await DashboardPage.init(page);
});

test("BUG 12359 - Selected invitations count is not pluralized", async ({
  page,
}) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDashboardFull();
  await dashboardPage.setupTeamInvitations();

  await dashboardPage.goToSecondTeamInvitationsSection();

  await expect(page.getByText("test1@mail.com")).toBeVisible();

  // NOTE: we cannot use check() or getByLabel() because the checkbox
  // is hidden inside the label.
  await page.getByText("test1@mail.com").click();
  await expect(page.getByText("1 invitation selected")).toBeVisible();

  await page.getByText("test2@mail.com").check();
  await expect(page.getByText("2 invitations selected")).toBeVisible();
});

const switcherOrganizationName =
  "Product Studio With a Long Organization Name That Must Remain Available";

async function setupOrganizationTeamSwitcher(page, organizationName) {
  await DashboardPage.mockConfigFlags(page, [
    "disable-onboarding",
    "enable-admin-console",
  ]);
  if (organizationName) {
    const teams = await readFile(
      "playwright/data/dashboard/get-teams-organization-switcher.json",
      "utf8",
    );
    await page.route("**/api/main/methods/get-teams", (route) =>
      route.fulfill({
        status: 200,
        contentType: "application/transit+json",
        body: teams.replace(switcherOrganizationName, organizationName),
      }),
    );
  } else {
    await DashboardPage.mockRPC(
      page,
      "get-teams",
      "dashboard/get-teams-organization-switcher.json",
    );
  }
  await DashboardPage.mockRPC(
    page,
    "check-nitrate-sso",
    "dashboard/check-nitrate-sso-authorized.json",
  );

  const dashboardPage = new DashboardPage(page);
  await dashboardPage.goToDashboard();
  return dashboardPage;
}

test("User sees the destination organization when creating a team", async ({
  page,
}) => {
  const organizationName = switcherOrganizationName;
  const dashboardPage = await setupOrganizationTeamSwitcher(page);

  await dashboardPage.teamDropdown.click();
  await page.getByRole("menuitem", { name: organizationName }).click();
  await page.getByRole("menuitem", { name: "Create new team" }).click();

  const title = page.getByRole("heading", {
    name: `Create new team in ${organizationName}`,
    exact: true,
  });
  await expect(title).toBeVisible();
  await expect(title).toHaveText(`Create new team in ${organizationName}`);

  const titleFits = await title.evaluate(
    (element) => element.scrollWidth <= element.clientWidth,
  );
  expect(titleFits).toBe(true);

  const modal = page.getByRole("dialog");
  const modalBounds = await modal.boundingBox();
  expect(modalBounds.width).toBeLessThanOrEqual(512);
});

test("Creating a team under Other teams does not name an organization", async ({
  page,
}) => {
  const dashboardPage = await setupOrganizationTeamSwitcher(page);

  await dashboardPage.teamDropdown.click();
  await page.getByRole("menuitem", { name: "Other teams" }).click();
  await page.getByRole("menuitem", { name: "Create new team" }).click();

  await expect(
    page.getByRole("heading", { name: "Create new team", exact: true }),
  ).toBeVisible();
});

test("The create team dialog takes a name and closes with Escape", async ({
  page,
}) => {
  const dashboardPage = await setupOrganizationTeamSwitcher(page);

  await dashboardPage.teamDropdown.click();
  await page.getByRole("menuitem", { name: "Other teams" }).click();
  await page.getByRole("menuitem", { name: "Create new team" }).click();

  const dialog = page.getByRole("dialog");
  const name = dialog.getByRole("textbox");
  const submit = dialog.getByRole("button", { name: "Create new team" });
  await expect(name).toBeFocused();
  await expect(submit).toBeDisabled();

  await name.fill("Research");
  await expect(submit).toBeEnabled();

  await page.keyboard.press("Escape");
  await expect(dialog).toBeHidden();
});

test("A long organization name with no spaces stays clear of the close button", async ({
  page,
}) => {
  const organizationName = "ProductStudio".repeat(8);
  const dashboardPage = await setupOrganizationTeamSwitcher(
    page,
    organizationName,
  );

  await dashboardPage.teamDropdown.click();
  await page.getByRole("menuitem", { name: organizationName }).click();
  await page.getByRole("menuitem", { name: "Create new team" }).click();

  const dialog = page.getByRole("dialog");
  const title = dialog.getByRole("heading", {
    name: `Create new team in ${organizationName}`,
  });
  await expect(title).toBeVisible();

  const titleFits = await title.evaluate(
    (element) => element.scrollWidth <= element.clientWidth,
  );
  expect(titleFits).toBe(true);

  // The text of the title ends before the close button starts.
  const textEnd = await title.evaluate((element) => {
    const range = document.createRange();
    range.selectNodeContents(element);
    return Math.max(
      ...Array.from(range.getClientRects(), (rect) => rect.right),
    );
  });
  const closeBounds = await dialog
    .getByRole("button", { name: "Close" })
    .boundingBox();
  expect(textEnd).toBeLessThanOrEqual(closeBounds.x);
});

test("The create team dialog sends the team name on submit", async ({
  page,
}) => {
  const dashboardPage = await setupOrganizationTeamSwitcher(page);
  await page.route("**/api/main/methods/create-team", (route) =>
    route.fulfill({
      status: 200,
      contentType: "application/transit+json",
      body: JSON.stringify({
        "~:id": "~uc7ce0794-0992-8105-8004-38e630f40f6d",
        "~:name": "Research",
      }),
    }),
  );

  await dashboardPage.teamDropdown.click();
  await page.getByRole("menuitem", { name: "Other teams" }).click();
  await page.getByRole("menuitem", { name: "Create new team" }).click();

  const dialog = page.getByRole("dialog");
  await dialog.getByRole("textbox").fill("Research");

  const createRequest = page.waitForRequest("**/create-team");
  await dialog.getByRole("button", { name: "Create new team" }).click();
  expect((await createRequest).postData()).toContain("Research");
  await expect(page.getByText("Team created successfully")).toBeVisible();
});

async function openCreateWebhookDialog(page) {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDashboardFull();
  await dashboardPage.setupTeamWebhooksEmpty();
  await dashboardPage.goToSecondTeamWebhooksSection();

  await page.getByRole("button", { name: "Create webhook" }).click();
  const dialog = page.getByRole("dialog");
  await expect(dialog).toBeVisible();
  return dialog;
}

test("The create webhook dialog sends the webhook on submit and closes", async ({
  page,
}) => {
  const dialog = await openCreateWebhookDialog(page);
  await DashboardPage.mockRPC(page, "create-webhook", "", {
    body: JSON.stringify(["^ "]),
  });

  await dialog
    .getByRole("textbox", { name: "Payload URL" })
    .fill("https://example.com/hook");

  const createRequest = page.waitForRequest("**/create-webhook");
  await dialog.getByRole("button", { name: "Create webhook" }).click();
  expect((await createRequest).postData()).toContain(
    "https://example.com/hook",
  );
  await expect(dialog).toBeHidden();
  await expect(page.getByText("Webhook created successfully.")).toBeVisible();
});

test("The create webhook dialog closes on Cancel without sending it", async ({
  page,
}) => {
  const dialog = await openCreateWebhookDialog(page);
  const createCalls = [];
  page.on("request", (request) => {
    if (request.url().includes("/create-webhook")) {
      createCalls.push(request);
    }
  });

  await dialog
    .getByRole("textbox", { name: "Payload URL" })
    .fill("https://example.com/hook");
  await dialog.getByRole("button", { name: "Cancel" }).click();

  await expect(dialog).toBeHidden();
  expect(createCalls).toHaveLength(0);
});
