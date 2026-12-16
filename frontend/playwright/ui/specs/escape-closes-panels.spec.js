import { test, expect } from "@playwright/test";
import { WorkspacePage } from "../pages/WorkspacePage";

const VIEWPORT_POINTS = [
  [200, 200],
  [400, 220],
  [320, 420],
];

const openSearch = async (page) => {
  await page.getByRole("button", { name: "Search" }).click();
  const findInput = page.getByRole("textbox", { name: /^Find/ });
  await expect(findInput).toBeVisible();
  return findInput;
};

const openShortcuts = async (page) => {
  await page.keyboard.press("?");
  const searchInput = page.getByPlaceholder("Search shortcuts");
  await expect(searchInput).toBeVisible();
  return searchInput;
};

const saveVersionButton = (page) =>
  page.getByRole("button", { name: "Save version" });

const openHistoryAssertion = (page) =>
  expect(saveVersionButton(page)).toBeVisible();

test.beforeEach(async ({ page }) => {
  await WorkspacePage.init(page);
  const workspacePage = new WorkspacePage(page);
  await workspacePage.setupEmptyFile();
  await workspacePage.mockRPC(
    "get-file-snapshots?file-id=*",
    "workspace/versions-snapshot-1.json",
  );
  await workspacePage.goToWorkspace();
});

test("Escape closes the layers search panel", async ({ page }) => {
  const findInput = await openSearch(page);

  await page.keyboard.press("Escape");

  await expect(findInput).toHaveCount(0);
});

test("Escape closes the search filters menu before the search panel", async ({
  page,
}) => {
  const findInput = await openSearch(page);
  await page.getByRole("button", { name: "Filter" }).click();
  const menuItem = page.getByText("Masks", { exact: true });
  await expect(menuItem).toBeVisible();

  await page.keyboard.press("Escape");
  await expect(menuItem).toHaveCount(0);
  await expect(findInput).toBeVisible();

  await page.keyboard.press("Escape");
  await expect(findInput).toHaveCount(0);
});

test("Escape keeps the search panel open after clicking the viewport", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  const findInput = await openSearch(page);

  await workspacePage.clickAt(...VIEWPORT_POINTS[0]);
  await page.keyboard.press("Escape");
  await expect(findInput).toBeVisible();

  // The click moves focus out of the panel, so a real key press would
  // never reach its handler. Dispatch Escape on the input instead, to
  // exercise the case the hook exists for: the event reaches the panel
  // although the user's last action was on the canvas.
  await findInput.dispatchEvent("keydown", {
    key: "Escape",
    code: "Escape",
    keyCode: 27,
    bubbles: true,
  });

  await expect(findInput).toBeVisible();
});

test("Escape closes the shortcuts panel right after it opens", async ({
  page,
}) => {
  const searchInput = await openShortcuts(page);

  await page.keyboard.press("Escape");

  await expect(searchInput).toHaveCount(0);
});

test("Escape closes History opened with its shortcut", async ({ page }) => {
  await page.keyboard.press("ControlOrMeta+Alt+h");
  await openHistoryAssertion(page);

  await page.keyboard.press("Escape");

  await expect(saveVersionButton(page)).toHaveCount(0);
});

test("Escape closes History opened from the main menu", async ({ page }) => {
  await page.getByRole("button", { name: "Main menu" }).click();
  await page.getByText("file").last().click();
  await page.locator("#file-menu-show-version-history").click();
  await openHistoryAssertion(page);

  await page.keyboard.press("Escape");

  await expect(saveVersionButton(page)).toHaveCount(0);
});

test("Escape closes the History filter before the panel", async ({ page }) => {
  await page.keyboard.press("ControlOrMeta+Alt+h");
  await openHistoryAssertion(page);
  const filter = page.getByRole("combobox").filter({ hasText: "All versions" });
  await filter.click();
  const option = page.getByText("My versions");
  await expect(option).toBeVisible();
  await expect(filter).toBeFocused();

  await page.keyboard.press("Escape");
  await expect(option).toHaveCount(0);
  await openHistoryAssertion(page);
  // The panel takes focus back, so the filter shows no focus ring.
  await expect(filter).not.toBeFocused();

  await page.keyboard.press("Escape");
  await expect(saveVersionButton(page)).toHaveCount(0);
});

test("Picking a History filter option with Enter keeps the focus on the filter", async ({
  page,
}) => {
  await page.keyboard.press("ControlOrMeta+Alt+h");
  await openHistoryAssertion(page);
  const filter = page.getByRole("combobox", { name: "Versions filter" });
  await filter.focus();
  await page.keyboard.press("Enter");
  const option = page.getByRole("option", { name: "My versions" });
  await expect(option).toBeVisible();

  await page.keyboard.press("ArrowDown");
  await page.keyboard.press("Enter");
  await expect(option).toHaveCount(0);
  await expect(filter).toHaveText("My versions");
  await expect(filter).toBeFocused();
});

test("Escape closes the version menu before the History panel", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  await workspacePage.mockRPC(
    "get-file-snapshots?file-id=*",
    "workspace/versions-snapshot-3.json",
  );
  await page.keyboard.press("ControlOrMeta+Alt+h");
  await openHistoryAssertion(page);
  const menuButton = page.getByRole("button", { name: "Open version menu" });
  await menuButton.click();
  const restoreItem = page.getByRole("button", { name: "Restore" });
  await expect(restoreItem).toBeVisible();
  await expect(menuButton).toBeFocused();

  await page.keyboard.press("Escape");
  await expect(restoreItem).toHaveCount(0);
  await openHistoryAssertion(page);
  await expect(menuButton).not.toBeFocused();

  await page.keyboard.press("Escape");
  await expect(saveVersionButton(page)).toHaveCount(0);
});

test("Escape cancels a version rename and keeps History open", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  await workspacePage.mockRPC(
    "get-file-snapshots?file-id=*",
    "workspace/versions-snapshot-3.json",
  );
  await page.keyboard.press("ControlOrMeta+Alt+h");
  await openHistoryAssertion(page);
  await page.getByRole("button", { name: "Open version menu" }).click();
  await page.getByRole("button", { name: "Rename" }).click();
  const nameInput = page.getByRole("textbox");
  await expect(nameInput).toBeFocused();

  await page.keyboard.press("Escape");
  await expect(nameInput).toHaveCount(0);
  await openHistoryAssertion(page);

  await page.keyboard.press("Escape");
  await expect(saveVersionButton(page)).toHaveCount(0);
});

test("Escape closes History after a rename confirmed with Enter", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  await workspacePage.mockRPC(
    "get-file-snapshots?file-id=*",
    "workspace/versions-snapshot-3.json",
  );
  await workspacePage.mockRPC(
    "update-file-snapshot",
    "workspace/versions-update-snapshot-1.json",
  );
  await page.keyboard.press("ControlOrMeta+Alt+h");
  await openHistoryAssertion(page);
  await page.getByRole("button", { name: "Open version menu" }).click();
  await page.getByRole("button", { name: "Rename" }).click();
  const nameInput = page.getByRole("textbox");
  await nameInput.fill("Renamed");

  await nameInput.press("Enter");
  await expect(nameInput).toHaveCount(0);

  await page.keyboard.press("Escape");
  await expect(saveVersionButton(page)).toHaveCount(0);
});

test("Escape closes History after a version is deleted", async ({ page }) => {
  const workspacePage = new WorkspacePage(page);
  await workspacePage.mockRPC(
    "get-file-snapshots?file-id=*",
    "workspace/versions-snapshot-3.json",
  );
  await workspacePage.mockRPC("delete-file-snapshot", "", { status: 204 });
  await page.keyboard.press("ControlOrMeta+Alt+h");
  await openHistoryAssertion(page);
  await page.getByRole("button", { name: "Open version menu" }).click();
  await workspacePage.mockRPC(
    "get-file-snapshots?file-id=*",
    "workspace/versions-snapshot-1.json",
  );

  await page.getByRole("button", { name: "Delete" }).click();
  await expect(page.getByText("There are no versions yet")).toBeVisible();

  await page.keyboard.press("Escape");
  await expect(saveVersionButton(page)).toHaveCount(0);
});

test("Escape closes the autosave menu before the History panel", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  await workspacePage.mockRPC(
    "get-file-snapshots?file-id=*",
    "workspace/versions-snapshot-autosave.json",
  );
  await page.keyboard.press("ControlOrMeta+Alt+h");
  await openHistoryAssertion(page);
  await page.getByRole("button", { name: "Expand snapshots" }).click();
  // The menu button of a snapshot only shows while its row is hovered.
  await page.getByRole("listitem").locator("time").hover();
  const menuButton = page.getByRole("button", { name: "Open version menu" });
  await menuButton.click();
  const pinItem = page.getByRole("button", { name: "Pin version" });
  await expect(pinItem).toBeVisible();
  await expect(menuButton).toBeFocused();

  await page.keyboard.press("Escape");
  await expect(pinItem).toHaveCount(0);
  await openHistoryAssertion(page);
  await expect(menuButton).not.toBeFocused();

  await page.keyboard.press("Escape");
  await expect(saveVersionButton(page)).toHaveCount(0);
});

test("Escape finishes a path drawn with the shortcuts panel open", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  const searchInput = await openShortcuts(page);
  await page.getByRole("button", { name: "BASICS" }).click();

  await page.keyboard.press("p");
  for (const [x, y] of VIEWPORT_POINTS) {
    await workspacePage.clickAt(x, y);
  }
  await page.keyboard.press("Escape");

  // The shortcuts panel replaces the layers tree, so the new path is
  // observed through the design tab of the selected shape.
  await expect(
    page.getByRole("region", { name: "Stroke section" }),
  ).toBeVisible();
  await expect(searchInput).toBeVisible();
});
