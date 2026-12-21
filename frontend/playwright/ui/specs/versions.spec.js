import { test, expect } from "@playwright/test";
import { WasmWorkspacePage } from "../pages/WasmWorkspacePage";

test.beforeEach(async ({ page }) => {
  await WasmWorkspacePage.init(page);
  const workspacePage = new WasmWorkspacePage(page);
  await workspacePage.setupEmptyFile(page);
});

test("Save and restore version", async ({ page }) => {
  const workspacePage = new WasmWorkspacePage(page);

  await workspacePage.mockRPC(/get\-file\?/, "workspace/versions-init.json");
  await workspacePage.mockRPC(
    "get-file-fragment?file-id=*&fragment-id=406b7b01-d3e2-80e4-8005-3138b7cc5f0b",
    "workspace/versions-init-fragment.json",
  );

  await workspacePage.mockRPC(
    "update-file-v2?id=*",
    "workspace/update-file-empty.json",
  );

  await workspacePage.mockRPC(
    "push-audit-events",
    "workspace/audit-event-empty.json",
  );

  await workspacePage.mockRPC(
    "update-profile-props",
    "workspace/update-profile-empty.json",
  );

  await workspacePage.goToWorkspace({
    fileId: "406b7b01-d3e2-80e4-8005-3138ac5d449c",
    pageId: "406b7b01-d3e2-80e4-8005-3138ac5d449d",
  });

  await workspacePage.moveButton.click();

  await workspacePage.mockRPC(
    "get-file-snapshots?file-id=*",
    "workspace/versions-snapshot-1.json",
  );

  await page.getByLabel("History").click();

  const saveVersionButton = page.getByRole("button", { name: "Save version" });
  await saveVersionButton.waitFor();

  await workspacePage.mockRPC(
    "create-file-snapshot",
    "workspace/versions-take-snapshot-1.json",
  );

  await workspacePage.mockRPC(
    "get-file-snapshots?file-id=*",
    "workspace/versions-snapshot-2.json",
  );

  await workspacePage.mockRPC(
    "update-file-snapshot",
    "workspace/versions-update-snapshot-1.json",
  );

  await saveVersionButton.click();

  await workspacePage.mockRPC(
    "get-file-snapshots?file-id=*",
    "workspace/versions-snapshot-3.json",
  );

  const textbox = page.getByRole("textbox");
  await textbox.waitFor();

  await page.getByRole("textbox").fill("INIT");
  await page.getByRole("textbox").press("Enter");

  await page
    .getByLabel("History", { exact: true })
    .locator("div")
    .nth(3)
    .hover();

  await workspacePage.mockRPC(
    "restore-file-snapshot",
    "workspace/versions-restore-snapshot-1.json",
  );

  await workspacePage.mockRPC(/get\-file\?/, "workspace/versions-init-2.json");


  await page.getByRole("button", { name: "Open version menu" }).click();
  await page.getByRole("button", { name: "Restore" }).click();
  await page.getByRole("button", { name: "Restore" }).click();

  // check that the history panel is closed after restore
  await expect(page.getByRole("tab", { name: "design" })).toBeVisible();
});

test("BUG 11006 - Fix history panel shortcut", async ({ page }) => {
  const workspacePage = new WasmWorkspacePage(page);
  await workspacePage.mockRPC(/get\-file\?/, "workspace/versions-init.json");
  await workspacePage.mockRPC(
    "get-file-snapshots?file-id=*",
    "workspace/versions-snapshot-1.json",
  );

  await workspacePage.goToWorkspace();

  await page.keyboard.press("ControlOrMeta+Alt+h");

  await expect(
    workspacePage.rightSidebar.getByText("There are no versions yet"),
  ).toBeVisible();
});

test("BUG 13385 - Fix viewport not updating when restoring version", async ({ page }) => {
  const workspacePage = new WasmWorkspacePage(page);
  await workspacePage.setupEmptyFile();
  await workspacePage.mockGetFile("workspace/get-file-13385.json");
  await workspacePage.mockRPC("get-profiles-for-file-comments?file-id=*", "workspace/get-profiles-for-file-comments-13385.json");

  await workspacePage.mockRPC(
    "update-file-v2?id=*",
    "workspace/update-file-empty.json",
  );

  // navigate to workspace and check that the circle shape is not there
  await workspacePage.goToWorkspace();
  await expect(workspacePage.layers.getByText("Ellipse")).not.toBeVisible();

  // mock network requests to restore the version
  await workspacePage.mockGetFile("workspace/get-file-13385-2.json");
  await workspacePage.mockRPC("get-file-snapshots?file-id=*", "workspace/get-file-snapshots-13385.json");
  await workspacePage.mockRPC("restore-file-snapshot", "", {
    status: 204,
  });

  // request to restore the version
  await workspacePage.rightSidebar.getByRole("button", { name: "History" }).click();
  await workspacePage.rightSidebar.getByRole("button", { name: "Open version menu" }).click();
  await workspacePage.rightSidebar.getByRole("button", { name: "Restore" }).click();
  // confirm modal
  await workspacePage.page.getByRole("button", { name: /Restore/i }).click();

  // assert that the circle shape exists
  await expect(workspacePage.layers.getByText("Ellipse")).toBeVisible();
});

test("BUG 14289 - Fix WASM crash when restoring version directly without preview", async ({ page }) => {
  const workspacePage = new WasmWorkspacePage(page);
  await workspacePage.setupEmptyFile();
  await workspacePage.mockGetFile("versions/get-file-14289.json");
  await workspacePage.mockRPC("get-profiles-for-file-comments?file-id=*", "versions/get-profiles-for-file-comments-14289.json");
  await workspacePage.mockRPC("get-file-snapshots?file-id=*", "versions/get-file-snapshots-14289.json");

  await workspacePage.goToWorkspace();

  await workspacePage.rightSidebar.getByRole("button", { name: "History" }).click();
  await workspacePage.rightSidebar.getByRole("button", { name: "Open version menu" }).click();
  await workspacePage.rightSidebar.getByRole("button", { name: "Restore" }).click();

  const dismissButton = workspacePage.page.getByRole("button", { name: /Dismiss/i });
  await dismissButton.click();

  await expect(dismissButton).toBeHidden();
  await expect(workspacePage.viewport).toBeVisible();
});

test("The History filter shows the versions of the chosen author", async ({
  page,
}) => {
  const workspacePage = new WasmWorkspacePage(page);
  const leia = "c7ce0794-0992-8105-8004-38e630f29a9b";
  const han = "c7ce0794-0992-8105-8004-38e630f29a9c";
  const version = (id, label, profileId) => ({
    "~:id": `~u406b7b01-d3e2-80e4-8005-3140249a2f${id}`,
    "~:label": label,
    "~:revn": 2,
    "~:created-at": "~m1730199694953",
    "~:created-by": "user",
    "~:profile-id": `~u${profileId}`,
  });
  const json = (body) => (route) =>
    route.fulfill({
      status: 200,
      contentType: "application/transit+json",
      body: JSON.stringify(body),
    });

  await page.route(
    /get-file-snapshots\?/,
    json([
      version("01", "Leia version", leia),
      version("02", "Han version", han),
    ]),
  );
  await page.route(
    /get-profiles-for-file-comments\?/,
    json([
      { "~:id": `~u${leia}`, "~:fullname": "Princesa Leia" },
      { "~:id": `~u${han}`, "~:fullname": "Han Solo" },
    ]),
  );

  await workspacePage.goToWorkspace();
  await workspacePage.rightSidebar
    .getByRole("button", { name: "History" })
    .click();

  const leiaVersion = page.getByText("Leia version");
  const hanVersion = page.getByText("Han version");
  await expect(leiaVersion).toBeVisible();
  await expect(hanVersion).toBeVisible();

  const filter = page.getByRole("combobox", { name: "Versions filter" });
  await filter.click();
  await page.getByRole("option", { name: "Han Solo's versions" }).click();
  await expect(filter).toHaveText("Han Solo's versions");
  await expect(hanVersion).toBeVisible();
  await expect(leiaVersion).toHaveCount(0);

  await filter.click();
  await page.getByRole("option", { name: "My versions" }).click();
  await expect(filter).toHaveText("My versions");
  await expect(leiaVersion).toBeVisible();
  await expect(hanVersion).toHaveCount(0);
});
