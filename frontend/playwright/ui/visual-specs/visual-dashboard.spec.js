import { test, expect } from "@playwright/test";
import DashboardPage from "../pages/DashboardPage";

test.beforeEach(async ({ page }) => {
  await DashboardPage.init(page);
});

test("User goes to an empty dashboard", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);

  await dashboardPage.goToDashboard();
  await expect(dashboardPage.page).toHaveURL(/screen=dashboard/);

  await expect(dashboardPage.mainHeading).toBeVisible();
  await expect(dashboardPage.page).toHaveScreenshot();
});

// Empty dashboard pages

test("User goes to an empty draft page", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDraftsEmpty();

  await dashboardPage.goToDashboard();
  await dashboardPage.draftsLink.click();

  await expect(dashboardPage.mainHeading).toHaveText("Drafts");
  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User goes to an empty fonts page", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);

  await dashboardPage.goToDashboard();
  await dashboardPage.fontsLink.click();

  await expect(dashboardPage.mainHeading).toHaveText("Fonts");
  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User goes to an empty libraries page", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupLibrariesEmpty();

  await dashboardPage.goToDashboard();
  await dashboardPage.librariesLink.click();

  await expect(dashboardPage.mainHeading).toHaveText("Libraries");
  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User goes to an empty search page", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupSearchEmpty();

  await dashboardPage.goToSearch();

  await expect(dashboardPage.mainHeading).toHaveText("Search results");
  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User goes to the dashboard with a new project", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupNewProject();

  await dashboardPage.goToDashboard();

  await expect(dashboardPage.projectName).toBeVisible();
  await expect(dashboardPage.page).toHaveScreenshot();
});

// Dashboard pages with content

test("User goes to a full dashboard", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDashboardFull();

  await dashboardPage.goToDashboard();

  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User goes to a full draft page", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDashboardFull();

  await dashboardPage.goToDashboard();
  await dashboardPage.draftsLink.click();

  await expect(dashboardPage.mainHeading).toHaveText("Drafts");
  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User goes to a full library page", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDashboardFull();

  await dashboardPage.goToDashboard();
  await dashboardPage.librariesLink.click();

  await expect(dashboardPage.mainHeading).toHaveText("Libraries");
  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User goes to a full fonts page", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDashboardFull();

  await dashboardPage.goToDashboard();
  await dashboardPage.fontsLink.click();

  await expect(dashboardPage.mainHeading).toHaveText("Fonts");
  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User goes to a full search page", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDashboardFull();

  await dashboardPage.goToSearch();
  await expect(dashboardPage.searchInput).toBeVisible();

  await dashboardPage.searchInput.fill("3");

  await expect(dashboardPage.mainHeading).toHaveText("Search results");
  await expect(page.getByRole("button", { name: "New File 3" })).toBeVisible();
  await expect(dashboardPage.page).toHaveScreenshot();
});

// Account management

test("User opens user account", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);

  await dashboardPage.goToDashboard();
  await expect(dashboardPage.userAccount).toBeVisible();
  await dashboardPage.goToAccount();

  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User goes to user profile", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);

  await dashboardPage.goToDashboard();
  await dashboardPage.goToAccount();

  await expect(dashboardPage.mainHeading).toHaveText("Your account");
  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User goes to password management section", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);

  await dashboardPage.goToDashboard();
  await dashboardPage.goToAccount();

  await page.getByText("Password").click();

  await expect(
    page.getByRole("heading", { name: "Change Password" }),
  ).toBeVisible();
  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User goes to settings section", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);

  await dashboardPage.goToDashboard();
  await dashboardPage.goToAccount();

  await page.getByTestId("settings-profile").click();

  await expect(page.getByRole("heading", { name: "Settings" })).toBeVisible();
  await expect(dashboardPage.page).toHaveScreenshot();
});

// Teams management

test("User opens teams selector with only one team", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);

  await dashboardPage.goToDashboard();
  await dashboardPage.teamDropdown.click();

  await expect(page.getByText("Create new team")).toBeVisible();
  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User opens teams selector with more than one team", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDashboardFull();

  await dashboardPage.goToDashboard();
  await dashboardPage.teamDropdown.click();

  await expect(page.getByText("Second Team")).toBeVisible();
  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User goes to second team", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDashboardFull();
  await dashboardPage.mockRPC(
    `get-projects?team-id=${DashboardPage.secondTeamId}`,
    "dashboard/get-projects-second-team.json",
  );
  await dashboardPage.goToDashboard();

  await dashboardPage.teamDropdown.click();
  await expect(page.getByText("Second Team")).toBeVisible();

  await page.getByText("Second Team").click();

  await expect(page.getByText("Team Up")).toBeVisible();
  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User opens team management dropdown", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDashboardFull();
  await dashboardPage.mockRPC(
    `get-projects?team-id=${DashboardPage.secondTeamId}`,
    "dashboard/get-projects-second-team.json",
  );

  await dashboardPage.goToSecondTeamDashboard();
  await expect(page.getByText("Team Up")).toBeVisible();

  await page.getByTestId("team-options-button").click();

  await expect(page.getByTestId("team-members")).toBeVisible();
  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User goes to team management section", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDashboardFull();

  await dashboardPage.goToSecondTeamMembersSection();

  await expect(page.getByText("role")).toBeVisible();

  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User goes to an empty invitations section", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDashboardFull();
  await dashboardPage.setupTeamInvitationsEmpty();

  await dashboardPage.goToSecondTeamInvitationsSection();

  await expect(page.getByText("No pending invitations")).toBeVisible();

  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User goes to a complete invitations section", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDashboardFull();
  await dashboardPage.setupTeamInvitations();

  await dashboardPage.goToSecondTeamInvitationsSection();

  await expect(page.getByText("test1@mail.com")).toBeVisible();

  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User invite people to the team", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDashboardFull();
  await dashboardPage.setupTeamInvitationsEmpty();

  await dashboardPage.goToSecondTeamInvitationsSection();
  await expect(page.getByTestId("invite-member")).toBeVisible();

  await page.getByTestId("invite-member").click();
  await expect(page.getByText("Invite with the role")).toBeVisible();

  await page.getByPlaceholder("Emails, comma separated").fill("test5@mail.com");

  await expect(page.getByText("Send invitation")).not.toBeDisabled();
  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User goes to an empty webhook section", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDashboardFull();
  await dashboardPage.setupTeamWebhooksEmpty();

  await dashboardPage.goToSecondTeamWebhooksSection();

  await expect(page.getByText("No webhooks created so far.")).toBeVisible();
  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User goes to a complete webhook section", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDashboardFull();
  await dashboardPage.setupTeamWebhooks();

  await dashboardPage.goToSecondTeamWebhooksSection();

  await expect(page.getByText("https://www.google.com")).toBeVisible();
  await expect(dashboardPage.page).toHaveScreenshot();
});

test("User goes to the team settings section", async ({ page }) => {
  const dashboardPage = new DashboardPage(page);
  await dashboardPage.setupDashboardFull();
  await dashboardPage.setupTeamSettings();

  await dashboardPage.goToSecondTeamSettingsSection();

  await expect(page.getByText("TEAM INFO")).toBeVisible();
  await expect(dashboardPage.page).toHaveScreenshot();
});

test.describe("Delete account modal", () => {
  const shot = { maxDiffPixelRatio: 0, threshold: 0 };

  test("Delete account modal buttons", async ({ page }) => {
    await page.goto("/?screen=settings-profile");
    await page.getByText("Want to remove your account?").click();

    const modal = page.locator("[class*='modal-container']");
    await expect(page.getByTestId("delete-account-btn")).toBeVisible();
    await page.mouse.move(10, 700);
    await expect(modal).toHaveScreenshot(shot);

    await modal.locator("[class*='modal-header'] button").hover();
    await expect(modal).toHaveScreenshot(shot);

    await page.getByTestId("delete-account-btn").hover();
    await expect(modal).toHaveScreenshot(shot);
  });
});

test.describe("Fonts page controls", () => {
  const shot = { maxDiffPixelRatio: 0, threshold: 0 };

  test("Installed font variant, menu and edition", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    await dashboardPage.goToDashboard();
    await dashboardPage.fontsLink.click();
    await expect(dashboardPage.mainHeading).toHaveText("Fonts");

    const installed = page.locator("[class*='dashboard-installed-fonts']");
    const row = installed.locator("[class*='font-item']").first();
    await expect(row).toBeVisible();

    // The variant delete icon only shows on hover.
    await row.locator("[class$='__variant'], [class*='__variant ']").hover();
    await expect(installed).toHaveScreenshot(shot);

    // The menu button: a span before the DS migration, a DS icon button
    // named "Options" after it.
    const options = row.locator("[class*='options']");
    await options
      .locator("span[class*='icon']")
      .or(options.getByRole("button", { name: "Options" }))
      .first()
      .click();
    await expect(page.getByText("Download")).toBeVisible();
    await expect(page).toHaveScreenshot(shot);

    await page.getByText("Edit", { exact: true }).click();
    await expect(row.locator("input")).toBeVisible();
    await page.mouse.move(10, 700);
    await expect(installed).toHaveScreenshot(shot);
  });

  test("Fonts ready to upload", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    await dashboardPage.goToDashboard();
    await dashboardPage.fontsLink.click();
    await expect(dashboardPage.mainHeading).toHaveText("Fonts");

    await page
      .locator("#font-upload")
      .setInputFiles("playwright/data/render-wasm/assets/ebgaramond.ttf");
    await expect(page.getByTestId("upload-all")).toBeVisible();
    await page.mouse.move(10, 700);
    await expect(
      page.locator("[class*='dashboard-fonts-upload']"),
    ).toHaveScreenshot(shot);
  });

  test("Fonts loading placeholder", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    // Never answer, so the page keeps showing the loader.
    await page.route(/get-font-variants/, () => {});
    await dashboardPage.goToDashboard();
    await dashboardPage.fontsLink.click();
    await expect(dashboardPage.mainHeading).toHaveText("Fonts");

    const placeholder = page.locator("[class*='fonts-placeholder']");
    await expect(placeholder).toBeVisible();
    await page.mouse.move(10, 700);
    await expect(placeholder).toHaveScreenshot(shot);
  });
});

test.describe("Subscription controls", () => {
  const shot = { maxDiffPixelRatio: 0, threshold: 0 };

  // An unlimited trial that the logged-in user owns, as in
  // specs/subscriptions-dashboard.spec.js.
  const setupSubscription = async (
    page,
    members,
    secondTeam = true,
    usage = "subscription/get-subscription-usage.json",
  ) => {
    await DashboardPage.mockConfigFlags(page, [
      "enable-subscriptions",
      "disable-onboarding",
    ]);
    await DashboardPage.mockRPC(
      page,
      "get-profile",
      "subscription/get-profile-unlimited-subscription.json",
    );
    await DashboardPage.mockRPC(page, "get-subscription-usage", usage);
    await DashboardPage.mockRPC(
      page,
      "get-team-info",
      "subscription/get-team-info-subscriptions.json",
    );
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    await DashboardPage.mockRPC(
      page,
      "get-teams",
      "subscription/get-teams-unlimited-subscription-owner.json",
    );
    if (secondTeam) {
      await DashboardPage.mockRPC(
        page,
        "get-projects?team-id=*",
        "dashboard/get-projects-second-team.json",
      );
    }
    await DashboardPage.mockRPC(page, "get-team-members?team-id=*", members);
    await DashboardPage.mockRPC(
      page,
      "get-team-stats?team-id=*",
      "dashboard/get-team-stats.json",
    );
    await dashboardPage.mockRPC(
      "push-audit-events",
      "workspace/audit-event-empty.json",
    );
    return dashboardPage;
  };

  test("Sidebar plan card", async ({ page }) => {
    const dashboardPage = await setupSubscription(
      page,
      "subscription/get-team-members-subscription-owner.json",
      false,
      "subscription/get-subscription-usage-one-editor.json",
    );
    await dashboardPage.goToDashboard();

    const name = page.getByTestId("subscription-name");
    await expect(name).toHaveText("Unlimited plan (trial)");
    const card = page.locator("[class*='cta-power-up']").first();
    await page.mouse.move(640, 300);
    await expect(card).toHaveScreenshot(shot);

    await name.click();
    await page.mouse.move(640, 300);
    await expect(card).toHaveScreenshot(shot);
  });

  test("Team settings plan", async ({ page }) => {
    const dashboardPage = await setupSubscription(
      page,
      "subscription/get-team-members-subscription-owner.json",
    );
    await dashboardPage.goToSecondTeamSettingsSection();

    await expect(
      page.getByRole("button", { name: "Manage your subscription" }),
    ).toBeVisible();
    await expect(
      page.locator("[class$='subscription__team']"),
    ).toHaveScreenshot(shot);
  });

  test("Members seats warning", async ({ page }) => {
    const dashboardPage = await setupSubscription(
      page,
      "subscription/get-team-members-subscription-eight-member.json",
    );
    await dashboardPage.goToSecondTeamMembersSection();

    await expect(page.getByTestId("cta")).toHaveCount(2);
    await page.mouse.move(640, 700);
    await expect(page).toHaveScreenshot(shot);
  });
});

test.describe("Dashboard list controls", () => {
  const shot = { maxDiffPixelRatio: 0, threshold: 0 };

  test("Trash project options", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    // Deleted files due in 2100, so the trash keeps them.
    await dashboardPage.mockRPC(
      "get-team-deleted-files?team-id=*",
      "dashboard/get-team-deleted-files-pending.json",
    );
    // A deleted project, so its row shows the options button.
    await dashboardPage.mockRPC(
      "get-projects?team-id=*",
      "dashboard/get-projects-deleted.json",
    );
    await dashboardPage.goToDeleted();

    const options = page.getByTestId("project-options").first();
    await expect(options).toBeVisible();
    const row = page.locator("[class*='dashboard-project-row']").first();
    await page.mouse.move(640, 700);
    await expect(row.locator("header")).toHaveScreenshot(shot);
    await options.hover();
    await expect(row.locator("header")).toHaveScreenshot(shot);
  });

  test("Empty project create button", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupNewProject();
    await dashboardPage.goToDashboard();
    await expect(dashboardPage.projectName).toBeVisible();

    const create = page.locator("[class*='create-new']").first();
    await expect(create).toBeVisible();
    await page.mouse.move(640, 700);
    await expect(create).toHaveScreenshot(shot);
    await create.hover();
    await expect(create).toHaveScreenshot(shot);
  });

  test("Project rename", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    await dashboardPage.goToDashboard();

    await page.getByTestId("project-options").first().click();
    await page.getByText("Rename", { exact: true }).click();
    const edit = page.locator("[class*='edit-wrapper']").first();
    await expect(edit).toBeVisible();
    await expect(edit).toHaveScreenshot(shot);
  });

  test("Comments placeholder", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.mockRPC(
      "get-unread-comment-threads?team-id=*",
      "logged-in-user/get-unread-comment-threads-empty.json",
    );
    await dashboardPage.goToDashboard();

    await page.getByTestId("open-comments").click();
    const placeholder = page.locator("[class*='thread-groups-placeholder']");
    await expect(placeholder).toBeVisible();
    await expect(placeholder).toHaveScreenshot(shot);
    // The whole dropdown, with the header title.
    await expect(
      page.locator("[class*='comment-threads-section']"),
    ).toHaveScreenshot(shot);
  });
});

test.describe("Progress notification controls", () => {
  test("Restore progress and close button", async ({ page }) => {
    const shot = { maxDiffPixelRatio: 0, threshold: 0 };
    await DashboardPage.mockConfigFlags(page, ["disable-onboarding"]);
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    // Deleted files due in 2100, so the trash keeps them.
    await dashboardPage.mockRPC(
      "get-team-deleted-files?team-id=*",
      "dashboard/get-team-deleted-files-pending.json",
    );
    await dashboardPage.mockRPC(
      "get-projects?team-id=*",
      "dashboard/get-projects-deleted.json",
    );
    // Never answer the restore, so the notification stays on screen.
    await page.route(/restore-deleted-team-files/, () => {});
    await dashboardPage.goToDeleted();

    await page.getByRole("button", { name: "Restore All" }).click();
    await page.getByRole("button", { name: "Continue" }).click();

    const notification = page.locator(
      "[class*='components_progress__progress-modal']",
    );
    await expect(notification).toBeVisible();
    await page.mouse.move(10, 10);
    await expect(notification).toHaveScreenshot(shot);
    await notification.getByRole("button").hover();
    await expect(notification).toHaveScreenshot(shot);

    await notification.getByRole("button").click();
    await expect(notification).toBeHidden();
  });
});

test.describe("Team modals controls", () => {
  const shot = { maxDiffPixelRatio: 0, threshold: 0 };

  test("Create team modal", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.goToDashboard();
    await dashboardPage.teamDropdown.click();
    await page.getByText("Create new team").click();

    const modal = page.locator("[class*='modal-container']");
    await expect(modal).toBeVisible();
    await page.mouse.move(10, 700);
    await expect(modal).toHaveScreenshot(shot);

    await modal.locator("[class*='modal-header'] button").hover();
    await expect(modal).toHaveScreenshot(shot);
  });

  test("Leave and reassign modal", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    // The logged-in user owns the second team, which has another member.
    await dashboardPage.mockRPC(
      "get-teams",
      "dashboard/get-teams-second-owner.json",
    );
    await dashboardPage.mockRPC(
      "get-team-members?team-id=*",
      "dashboard/get-team-members-owner.json",
    );
    await dashboardPage.goToSecondTeamMembersSection();
    await expect(page.getByText("role")).toBeVisible();

    const rows = page.locator("[class*='table-rows']");
    await rows
      .locator("[class*='menu-btn']")
      .or(rows.getByRole("button", { name: "Options" }))
      .first()
      .click();
    await rows.getByText("Leave team").click();

    const modal = page.locator("[class*='modal-container']");
    await expect(modal).toBeVisible();
    await page.mouse.move(10, 700);
    await expect(modal).toHaveScreenshot(shot);
  });
});

test.describe("Settings subscription controls", () => {
  const shot = { maxDiffPixelRatio: 0, threshold: 0 };

  test("Plans page and management dialog", async ({ page }) => {
    await DashboardPage.mockConfigFlags(
      page,
      ["enable-subscriptions", "disable-onboarding"],
      { penpotIsSaas: true },
    );
    await DashboardPage.mockRPC(
      page,
      "get-subscription-usage",
      "subscription/get-subscription-usage.json",
    );
    await page.goto("/?screen=settings-subscription");
    await expect(
      page.getByRole("heading", { name: "Subscription", level: 2 }),
    ).toBeVisible();

    const trial = page
      .getByRole("button", { name: "Try it free for 14 days" })
      .first();
    await expect(trial).toBeVisible();
    await page.mouse.move(10, 700);
    await expect(page).toHaveScreenshot(shot);

    await trial.click();
    const dialog = page.locator("[class*='modal-dialog']");
    await expect(dialog).toBeVisible();
    await page.mouse.move(10, 700);
    await expect(dialog).toHaveScreenshot(shot);

    await dialog.locator("button").first().hover();
    await expect(dialog).toHaveScreenshot(shot);
  });
});

test.describe("Dashboard sidebar controls", () => {
  const shot = { maxDiffPixelRatio: 0, threshold: 0 };

  test("Search box, pinned placeholder and profile menu", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.goToDashboard();

    const search = page.locator("[class*='sidebar-search']");
    await expect(search).toBeVisible();
    await expect(search).toHaveScreenshot(shot);

    await expect(page.getByTestId("pinned-projects")).toHaveScreenshot(shot);

    // A search term swaps the search icon for the clear button.
    await page.locator("#search-input").fill("test");
    await expect(page).toHaveURL(/search/);
    const clear = search.locator("button");
    await clear.hover();
    await expect(search).toHaveScreenshot(shot);

    await page.getByTestId("profile-btn").click();
    await expect(page.getByTestId("logout-profile-opt")).toBeVisible();
    await expect(
      page.getByTestId("logout-profile-opt").locator("xpath=.."),
    ).toHaveScreenshot(shot);
  });
});

test.describe("Team pages controls", () => {
  const shot = { maxDiffPixelRatio: 0, threshold: 0 };

  // The row menu button: a raw button with the menu-btn class before the DS
  // migration, a DS icon button named "Options" after it.
  const openRowMenu = (page) => {
    const rows = page.locator("[class*='table-rows']");
    return rows
      .locator("[class*='menu-btn']")
      .or(rows.getByRole("button", { name: "Options" }))
      .first()
      .click();
  };

  test("Members role and actions menus", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    // Han Solo owns the team; the logged-in user is an admin.
    await dashboardPage.mockRPC(
      "get-team-members?team-id=*",
      "dashboard/get-team-members-admin.json",
    );
    await dashboardPage.goToSecondTeamMembersSection();
    await expect(page.getByText("role")).toBeVisible();

    await page.locator("[class*='has-priv']").first().click();
    await expect(page.locator("[class*='roles-dropdown']")).toBeVisible();
    await expect(page).toHaveScreenshot(shot);

    await page.keyboard.press("Escape");
    await page.mouse.click(10, 700);
    await openRowMenu(page);
    await expect(page.locator("[class*='actions-dropdown']")).toBeVisible();
    await expect(page).toHaveScreenshot(shot);
  });

  test("Invitations role menu and resend modal", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    await dashboardPage.setupTeamInvitations();
    await dashboardPage.goToSecondTeamInvitationsSection();
    await expect(page.getByText("test1@mail.com")).toBeVisible();

    await page.locator("[class*='has-priv']").first().click();
    await expect(page.locator("[class*='roles-dropdown']")).toBeVisible();
    await expect(page).toHaveScreenshot(shot);

    await page.mouse.click(10, 700);
    await page.getByText("test1@mail.com").click();
    await page.getByRole("button", { name: "Resend invitation" }).click();
    await expect(page.getByText("Resend invitations")).toBeVisible();
    await page.mouse.move(10, 700);
    await expect(page).toHaveScreenshot(shot);
  });

  test("Webhooks actions menu and modal", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    await dashboardPage.setupTeamWebhooks();
    await dashboardPage.goToSecondTeamWebhooksSection();
    await expect(page.getByText("https://www.google.com")).toBeVisible();

    await openRowMenu(page);
    await expect(
      page.locator("[class*='webhook-actions-dropdown']"),
    ).toBeVisible();
    await expect(page).toHaveScreenshot(shot);

    await page.mouse.click(10, 700);
    await page.getByText("Create webhook").click();
    await expect(page.getByText("Payload URL")).toBeVisible();
    await page.mouse.move(10, 700);
    await expect(page).toHaveScreenshot(shot);
  });

  test("Team settings image overlay", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    await dashboardPage.setupTeamSettings();
    await dashboardPage.goToSecondTeamSettingsSection();
    await expect(page.getByText("TEAM INFO")).toBeVisible();

    await page.locator("[class*='team-icon']").hover();
    await expect(page.locator("[class*='team-icon']")).toHaveScreenshot(shot);
  });
});

test.describe("Dashboard headers", () => {
  const shot = { maxDiffPixelRatio: 0, threshold: 0 };
  const header = (page) => page.getByTestId("dashboard-header");

  test("Page headers", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();

    await dashboardPage.goToDashboard();
    await expect(header(page)).toHaveScreenshot(shot);
    await dashboardPage.goToDrafts();
    await expect(header(page)).toHaveScreenshot(shot);
    await dashboardPage.goToLibraries();
    await expect(header(page)).toHaveScreenshot(shot);
    await dashboardPage.goToFonts();
    await expect(header(page)).toHaveScreenshot(shot);
    await dashboardPage.goToDeleted();
    await expect(header(page)).toHaveScreenshot(shot);
    await dashboardPage.goToSearch();
    await expect(dashboardPage.mainHeading).toBeVisible();
    await expect(header(page)).toHaveScreenshot(shot);
  });

  test("Team header menu", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    await dashboardPage.goToSecondTeamMembersSection();
    await expect(dashboardPage.mainHeading).toHaveText("Members");

    await page.mouse.move(10, 700);
    await expect(header(page)).toHaveScreenshot(shot);
    await header(page).getByText("Invitations").hover();
    await expect(header(page)).toHaveScreenshot(shot);
  });

  test("Libraries page and search placeholder", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    await dashboardPage.goToLibraries();
    await expect(page).toHaveScreenshot(shot);

    await dashboardPage.goToSearch();
    const placeholder = page.locator("[class*='grid-empty-placeholder']");
    await expect(placeholder).toBeVisible();
    await expect(placeholder).toHaveScreenshot(shot);
  });

  test("Account header", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.goToDashboard();
    await dashboardPage.goToAccount();
    await expect(page.getByTestId("account-title")).toBeVisible();
    await expect(header(page)).toHaveScreenshot(shot);
  });
});

test.describe("Settings controls", () => {
  const shot = { maxDiffPixelRatio: 0, threshold: 0 };

  test("Sidebar and change email modal", async ({ page }) => {
    await DashboardPage.mockConfigFlags(page, ["enable-user-feedback"]);
    await page.goto("/?screen=settings-profile");
    const sidebar = page.locator(
      "[class*='settings_sidebar__dashboard-sidebar']",
    );
    await expect(page.getByText("Contact us")).toBeVisible();
    await page.mouse.move(640, 700);
    await expect(sidebar).toHaveScreenshot(shot);

    await page.getByText("Dashboard", { exact: true }).hover();
    await expect(sidebar).toHaveScreenshot(shot);

    await page.getByText("Change email", { exact: true }).click();
    const modal = page.locator("[class*='modal-container']");
    await expect(modal).toBeVisible();
    await page.mouse.move(10, 700);
    await expect(modal).toHaveScreenshot(shot);
    await modal.locator("[class*='modal-header'] button").hover();
    await expect(modal).toHaveScreenshot(shot);
  });
});

test.describe("Onboarding questions controls", () => {
  const shot = { maxDiffPixelRatio: 0, threshold: 0 };

  test("Previous and next buttons", async ({ page }) => {
    await DashboardPage.mockConfigFlags(page, ["enable-onboarding"]);
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.goToDashboard();
    await expect(
      page.getByRole("heading", { name: "Help us get to know you" }),
    ).toBeVisible();

    // Step 1, as in OnboardingPage.fillOnboardingInputsStep1.
    await page.getByText("Personal", { exact: true }).click();
    await page.getByText("Select option").click();
    await page.getByText("Product Management").click();
    await page.getByRole("button", { name: "Next" }).click();

    const previous = page.getByRole("button", { name: "Previous" });
    await expect(previous).toBeVisible();
    const actions = previous.locator("xpath=..");
    await page.mouse.move(10, 700);
    await expect(actions).toHaveScreenshot(shot);

    await previous.hover();
    await expect(actions).toHaveScreenshot(shot);
  });
});

test.describe("Form selects", () => {
  const shot = { maxDiffPixelRatio: 0, threshold: 0 };

  // Shows the select at rest, open, with an option hovered and picked.
  const pick = async (page, select, optionName) => {
    await expect(select).toBeVisible();
    await page.mouse.move(10, 10);
    await expect(page).toHaveScreenshot(shot);

    await select.click();
    const option = page.getByRole("option", { name: optionName, exact: true });
    await expect(option).toBeVisible();
    await page.mouse.move(10, 10);
    await expect(page).toHaveScreenshot(shot);

    await option.hover();
    await expect(page).toHaveScreenshot(shot);

    await option.click();
    await expect(option).toHaveCount(0);
    await page.mouse.move(10, 10);
    await expect(page).toHaveScreenshot(shot);
  };

  const formSelect = (scope) =>
    scope.locator("[class*='forms__select-wrapper']");

  test("Leave and reassign modal member", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    await dashboardPage.mockRPC(
      "get-teams",
      "dashboard/get-teams-second-owner.json",
    );
    await dashboardPage.mockRPC(
      "get-team-members?team-id=*",
      "dashboard/get-team-members-owner.json",
    );
    await dashboardPage.goToSecondTeamMembersSection();
    await expect(page.getByText("role")).toBeVisible();

    const rows = page.locator("[class*='table-rows']");
    await rows.getByRole("button", { name: "Options" }).first().click();
    await rows.getByText("Leave team").click();

    const modal = page.locator("[class*='modal-container']");
    await pick(page, formSelect(modal), "Han Solo");
  });

  test("Leave organization modal member", async ({ page }) => {
    await DashboardPage.mockConfigFlags(page, [
      "disable-onboarding",
      "enable-admin-console",
    ]);
    await DashboardPage.mockRPC(
      page,
      "get-teams",
      "dashboard/get-teams-organization-switcher.json",
    );
    await DashboardPage.mockRPC(
      page,
      "check-nitrate-sso",
      "dashboard/check-nitrate-sso-authorized.json",
    );
    await DashboardPage.mockRPC(
      page,
      /get-leave-organization-summary/,
      "dashboard/get-leave-organization-summary-transfer.json",
    );
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.goToDashboard();
    await dashboardPage.teamDropdown.click();
    await page
      .getByRole("menuitem", { name: "Brand Studio" })
      .first()
      .click({ button: "right" });
    await page.getByRole("menuitem", { name: "Leave org" }).click();

    const select = formSelect(page);
    // Han Solo is the admin, offered first; pick the other member.
    await pick(page, select, "Luke Skywalker");
  });

  test("Webhook content type", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    await dashboardPage.setupTeamWebhooks();
    await dashboardPage.goToSecondTeamWebhooksSection();
    await page.getByText("Create webhook").click();
    await expect(page.getByText("Payload URL")).toBeVisible();

    await pick(page, formSelect(page), "application/transit+json");
  });

  test("Feedback type", async ({ page }) => {
    await DashboardPage.mockConfigFlags(page, ["enable-user-feedback"]);
    await page.goto("/?screen=settings-feedback");
    await expect(page.getByText("Contact us").first()).toBeVisible();

    await pick(page, formSelect(page), "Issue");
  });

  test("Settings language and theme", async ({ page }) => {
    await page.goto("/?screen=settings-options");
    const selects = formSelect(page);
    await expect(selects).toHaveCount(2);

    await pick(page, selects.first(), "Español");
    await pick(page, selects.last(), "Penpot Light");
  });

  test("Onboarding role and team size", async ({ page }) => {
    // The role options are shuffled: a seeded Math.random keeps their order.
    await page.addInitScript(() => {
      let seed = 42;
      Math.random = () => {
        seed = (seed * 16807) % 2147483647;
        return (seed - 1) / 2147483646;
      };
    });
    await DashboardPage.mockConfigFlags(page, ["enable-onboarding"]);
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.goToDashboard();
    await expect(
      page.getByRole("heading", { name: "Help us get to know you" }),
    ).toBeVisible();

    // Work use adds the team size step.
    await page.getByText("Work", { exact: true }).click();
    await pick(page, formSelect(page), "Product Management");
    await page.getByRole("button", { name: "Next" }).click();

    await page.getByText("Figma").click();
    await page.getByRole("button", { name: "Next" }).click();

    await pick(page, formSelect(page), "2 - 100");
  });

  test("Onboarding role placeholder and keyboard", async ({ page }) => {
    await DashboardPage.mockConfigFlags(page, ["enable-onboarding"]);
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.goToDashboard();
    await page.getByText("Work", { exact: true }).click();

    const select = formSelect(page).getByRole("combobox");
    await expect(select).toHaveText("Select option");

    // The placeholder is not an option of the list.
    await select.click();
    await expect(page.getByRole("option")).toHaveCount(7);
    await expect(
      page.getByRole("option", { name: "Select option" }),
    ).toHaveCount(0);
    await page.keyboard.press("Escape");
    await expect(select).toHaveAttribute("aria-expanded", "false");

    const options = page.getByRole("option");
    const focusedLabel = async () => {
      const id = await select.getAttribute("aria-activedescendant");
      return page.locator(`[role='option'][id='${id}']`).innerText();
    };

    // Arrow Down opens the list with the focus on the first option.
    await page.keyboard.press("ArrowDown");
    await expect(select).toHaveAttribute("aria-expanded", "true");
    const first = await options.nth(0).innerText();
    const second = await options.nth(1).innerText();
    const last = await options.last().innerText();
    expect(await focusedLabel()).toBe(first);

    await page.keyboard.press("ArrowDown");
    expect(await focusedLabel()).toBe(second);
    await page.keyboard.press("End");
    expect(await focusedLabel()).toBe(last);
    await page.keyboard.press("ArrowDown");
    expect(await focusedLabel()).toBe(first);
    await page.keyboard.press("ArrowUp");
    expect(await focusedLabel()).toBe(last);
    await page.keyboard.press("Home");
    expect(await focusedLabel()).toBe(first);
    await page.keyboard.press("ArrowDown");

    await page.keyboard.press("Enter");
    await expect(select).toHaveAttribute("aria-expanded", "false");
    await expect(select).toHaveText(second);

    // Space opens the list again on the selected option and picks.
    await page.keyboard.press("Space");
    await expect(select).toHaveAttribute("aria-expanded", "true");
    expect(await focusedLabel()).toBe(second);
    await page.keyboard.press("ArrowUp");
    await page.keyboard.press("Space");
    await expect(select).toHaveAttribute("aria-expanded", "false");
    await expect(select).toHaveText(first);
  });
});

test.describe("Profile page controls", () => {
  const shot = { maxDiffPixelRatio: 0, threshold: 0 };

  test("Profile page avatar, form and links", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.goToDashboard();
    await dashboardPage.goToAccount();

    const container = page.locator(
      "[class*='settings_profile__form-container']",
    );
    await expect(page.getByText("Change email")).toBeVisible();
    await page.mouse.move(10, 700);
    await expect(container).toHaveScreenshot(shot);

    // The "Update" overlay shows when the pointer is on the avatar.
    await page.locator("[class*='image-change-field']").hover();
    await expect(container).toHaveScreenshot(shot);

    // Save turns enabled once the name changes.
    await page.getByLabel("Your name").fill("Renamed user");
    await page.mouse.move(10, 700);
    await expect(container).toHaveScreenshot(shot);

    await page.getByText("Change email").hover();
    await expect(container).toHaveScreenshot(shot);

    await page.getByText("Want to remove your account?").hover();
    await expect(container).toHaveScreenshot(shot);

    // The "Update" overlay is a button: it shows on keyboard focus too.
    await page.mouse.move(10, 700);
    await page.getByRole("button", { name: "Update" }).focus();
    await page.keyboard.press("Shift+Tab");
    await page.keyboard.press("Tab");
    await expect(container).toHaveScreenshot(shot);
  });
});

test.describe("Templates section controls", () => {
  const shot = { maxDiffPixelRatio: 0, threshold: 0 };

  test("Template cards, scroll buttons and collapse", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.mockRPC(
      "get-builtin-templates",
      "dashboard/get-builtin-templates.json",
    );
    await dashboardPage.goToDashboard();

    const section = page.locator("[class*='dashboard-templates-section']");
    const card = section.locator("[class*='template-card']").first();
    await expect(card).toBeVisible();
    await expect(section.locator("img").first()).toHaveJSProperty(
      "complete",
      true,
    );
    await page.mouse.move(640, 100);
    await expect(section).toHaveScreenshot(shot);

    // Hovering a card shows its add icon in the accent color.
    await card.hover();
    await expect(card).toHaveScreenshot(shot);

    // Focused from the keyboard, a card looks like on hover.
    await page.mouse.move(640, 100);
    await page.keyboard.press("Shift");
    await card.focus();
    await expect(card).toHaveScreenshot(shot);
    await card.blur();

    const moveButtons = section.locator("[class*='move-button']");
    await moveButtons.last().hover();
    await expect(moveButtons.last()).toHaveScreenshot(shot);

    await moveButtons.last().click();
    await expect(moveButtons).toHaveCount(2);
    await page.mouse.move(640, 100);
    await expect(moveButtons.first()).toHaveScreenshot(shot);

    await section.locator("[class*='title-btn']").click();
    await expect(section).toHaveClass(/collapsed/);
    await page.waitForTimeout(500);
    await expect(section.locator("[class*='title-btn']")).toHaveScreenshot(
      shot,
    );
  });
});

test.describe("Context notification", () => {
  const shot = { maxDiffPixelRatio: 0, threshold: 0 };

  test("Info and warning levels", async ({ page }) => {
    await page.goto("/?screen=settings-profile");

    // Info: the change email modal.
    await page.getByText("Change email", { exact: true }).click();
    const info = page.locator("[class*='modal-container'] aside");
    await expect(info).toBeVisible();
    await expect(info).toHaveScreenshot(shot);
    await page.keyboard.press("Escape");
    await expect(info).toBeHidden();

    // Warning: the delete account modal.
    await page.getByText("Want to remove your account?").click();
    const warning = page.locator("[class*='modal-container'] aside");
    await expect(warning).toBeVisible();
    await expect(warning).toHaveScreenshot(shot);
  });

  test("Warning with html content", async ({ page }) => {
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.goToDashboard();
    await dashboardPage.fontsLink.click();
    await page
      .locator("#font-upload")
      .setInputFiles("playwright/data/render-wasm/assets/ebgaramond.ttf");
    const warning = page
      .locator("[class*='dashboard-fonts-hero'] aside")
      .last();
    await expect(warning).toBeVisible();
    await expect(warning).toHaveScreenshot(shot);
  });
});

test.describe("Download report", () => {
  test("Error page and feedback page links", async ({ page }) => {
    const shot = { maxDiffPixelRatio: 0, threshold: 0 };
    await DashboardPage.mockConfigFlags(page, [
      "disable-onboarding",
      "enable-user-feedback",
    ]);
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    await page.route("**/api/main/methods/get-projects?*", (route) =>
      route.fulfill({
        status: 500,
        contentType: "application/transit+json",
        body: '["^ ","~:type","~:server-error","~:code","~:unexpected"]',
      }),
    );
    await page.goto(
      `/?screen=dashboard-recent&team-id=${DashboardPage.anyTeamId}`,
    );

    const errorLink = page.getByText("Download report.txt", { exact: true });
    await expect(errorLink).toBeVisible();
    await page.mouse.move(10, 10);
    await expect(errorLink).toHaveScreenshot(shot);
    await errorLink.hover();
    await expect(errorLink).toHaveScreenshot(shot);

    const errorDownload = page.waitForEvent("download");
    await errorLink.focus();
    await page.keyboard.press("Enter");
    expect((await errorDownload).suggestedFilename()).toBe("report.txt");

    await page.getByRole("button", { name: "Contact support" }).click();
    const feedbackLink = page.getByText("Download report.txt", {
      exact: true,
    });
    await expect(page.getByText("Send")).toBeVisible();
    await page.mouse.move(10, 700);
    await expect(feedbackLink).toHaveScreenshot(shot);
    await feedbackLink.hover();
    await expect(feedbackLink).toHaveScreenshot(shot);

    const feedbackDownload = page.waitForEvent("download");
    await feedbackLink.focus();
    await page.keyboard.press("Enter");
    expect((await feedbackDownload).suggestedFilename()).toBe("report.txt");
    // The button is in the feedback form: Enter must not send it.
    await expect(page.getByText("Send", { exact: true })).toBeVisible();
  });
});

test.describe("Request access dialog controls", () => {
  test("Go to Personal Projects and Ask buttons", async ({ page }) => {
    const shot = { maxDiffPixelRatio: 0, threshold: 0 };
    await DashboardPage.mockConfigFlags(page, ["disable-onboarding"]);
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    await page.route("**/api/main/methods/get-projects?*", (route) =>
      route.fulfill({
        status: 404,
        contentType: "application/transit+json",
        body: '["^ ","~:type","~:not-found","~:code","~:object-not-found"]',
      }),
    );
    await page.route("**/api/main/methods/get-team-info?*", (route) =>
      route.fulfill({
        status: 200,
        contentType: "application/transit+json",
        body: `["^ ","~:id","~u${DashboardPage.anyTeamId}","~:is-default",false]`,
      }),
    );
    await page.goto(
      `/?screen=dashboard-recent&team-id=${DashboardPage.anyTeamId}`,
    );

    const actions = page.locator("[class*='static__sign-info']");
    const goToDashboard = actions.getByText("Go to Personal Projects", {
      exact: true,
    });
    await expect(goToDashboard).toBeVisible();
    await page.mouse.move(10, 10);
    await expect(actions).toHaveScreenshot(shot);
    await goToDashboard.hover();
    await expect(actions).toHaveScreenshot(shot);
  });
});

test.describe("Team settings organization", () => {
  test("Shows the Add to an organization link", async ({ page }) => {
    const shot = { maxDiffPixelRatio: 0, threshold: 0 };
    // Organizations need the admin console flag, a team the user owns that
    // is in no organization, and an organization the user belongs to.
    await DashboardPage.mockConfigFlags(page, [
      "disable-onboarding",
      "enable-admin-console",
    ]);
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    await dashboardPage.mockRPC(
      "get-teams",
      "dashboard/get-teams-organization.json",
    );
    await dashboardPage.mockRPC(
      /check-nitrate-sso/,
      "dashboard/check-nitrate-sso-authorized.json",
    );
    await dashboardPage.mockRPC(
      /get-environment-data/,
      "dashboard/get-environment-data-empty.json",
    );
    await dashboardPage.mockRPC(
      "get-team-stats?team-id=*",
      "dashboard/get-team-stats.json",
    );
    await dashboardPage.goToSecondTeamSettingsSection();

    const add = page.getByText("Add to an organization", { exact: true });
    await expect(add).toBeVisible();
    await page.mouse.move(10, 700);
    await expect(add).toHaveScreenshot(shot);

    await add.hover();
    await expect(add).toHaveScreenshot(shot);
  });
});

test.describe("Team hero link", () => {
  test("Shows the Team management link", async ({ page }) => {
    const shot = { maxDiffPixelRatio: 0, threshold: 0 };
    const dashboardPage = new DashboardPage(page);
    await dashboardPage.setupDashboardFull();
    await dashboardPage.mockRPC(
      `get-projects?team-id=${DashboardPage.secondTeamId}`,
      "dashboard/get-projects-second-team.json",
    );
    await dashboardPage.goToSecondTeamDashboard();
    await expect(page.getByText("Team Up")).toBeVisible();

    const link = page.getByText("Team management", { exact: true });
    await page.mouse.move(10, 700);
    await expect(link).toHaveScreenshot(shot);

    await link.hover();
    await expect(link).toHaveScreenshot(shot);
  });
});
