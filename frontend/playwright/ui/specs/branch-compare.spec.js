import { test, expect } from "@playwright/test";
import { WorkspacePage } from "../pages/WorkspacePage";

const BRAND_KEY = "color//c7ce0794-0992-8105-8004-38f2804439a1";

test.beforeEach(async ({ page }) => {
  await WorkspacePage.init(page);
  await WorkspacePage.mockConfigFlags(page, ["enable-branching"]);
});

// The open file is the branch "checkout"; `diff` is what comparing it with
// main lists, in either direction.
const setupBranch = async (workspacePage, diff) => {
  await workspacePage.setupEmptyFile();
  await workspacePage.mockRPCs({
    "get-file-branch-info?file-id=*":
      "branch-reviews/get-file-branch-info-branch.json",
    "get-file-branches?file-id=*":
      "branch-reviews/get-file-branches-empty.json",
    "get-file-branch-reviews?file-id=*":
      "branch-reviews/get-file-branches-empty.json",
    "get-file-tasks?file-id=*": "branch-reviews/get-file-branches-empty.json",
    "get-file-branch-diff?branch-id=*": `compare/${diff}`,
    "get-branch-change-marks?branch-id=*":
      "compare/get-branch-change-marks-empty.json",
    "set-branch-change-mark": "compare/set-branch-change-mark.json",
  });
};

const banner = (page) => page.locator("#branch-banner");
const changes = (page) => page.getByTestId("left-sidebar");
const detail = (page) => page.getByTestId("right-sidebar");

const enterCompare = async (page) => {
  await banner(page).getByRole("button", { name: "Compare" }).click();
  await expect(banner(page).getByText("Comparing with main")).toBeVisible();
};

test("comparing takes the canvas, read-only, and Escape leaves it", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  await setupBranch(workspacePage, "get-file-branch-diff-changes.json");
  await workspacePage.goToWorkspace();
  await enterCompare(page);

  // no dialog: the changes take the left sidebar and the drawing tools go
  await expect(page.getByRole("dialog")).toBeHidden();
  await expect(changes(page).getByText("View only")).toBeVisible();
  await expect(
    changes(page).getByRole("tab", { name: "In this branch (2)" }),
  ).toBeVisible();
  await expect(changes(page).getByText("Brand")).toBeVisible();
  await expect(changes(page).getByText("Heading")).toBeVisible();
  await expect(
    page.getByRole("toolbar", { name: "Drawing tools" }),
  ).toBeHidden();
  await expect(
    page.getByRole("toolbar", { name: "Compare tools" }),
  ).toBeVisible();

  await page.keyboard.press("Escape");
  await expect(banner(page).getByText("1 change not in main")).toBeVisible();
  await expect(
    page.getByRole("toolbar", { name: "Drawing tools" }),
  ).toBeVisible();
});

test("a change left out stays out of the apply", async ({ page }) => {
  const workspacePage = new WorkspacePage(page);
  await setupBranch(workspacePage, "get-file-branch-diff-changes.json");
  await workspacePage.goToWorkspace();
  await enterCompare(page);

  await expect(
    banner(page).getByRole("button", { name: "Apply 2 changes" }),
  ).toBeVisible();

  // the list opens on its first change: its detail says what it did, and
  // leaves it out
  await expect(detail(page).getByText("#000000")).toBeVisible();
  await expect(detail(page).getByText("#ff0000")).toBeVisible();
  await detail(page)
    .getByRole("button", { name: "Leave out of apply" })
    .click();
  await expect(
    changes(page).getByText("Left out", { exact: true }),
  ).toBeVisible();
  await expect(banner(page).getByText("1 left out")).toBeVisible();

  // applying asks first, and sends what was left out
  const apply = page.waitForRequest(
    (req) =>
      req.url().includes("apply-file-branch") &&
      (req.postData() ?? "").includes(BRAND_KEY),
  );
  await banner(page).getByRole("button", { name: "Apply 1 change" }).click();
  const dialog = page.getByRole("dialog");
  await expect(dialog.getByText("change goes into main")).toBeVisible();
  await expect(dialog.getByText("change is left out")).toBeVisible();
  await dialog.getByRole("button", { name: "Apply now" }).click();
  await apply;
});

test("the filters keep a status or what is not viewed", async ({ page }) => {
  const workspacePage = new WorkspacePage(page);
  await setupBranch(workspacePage, "get-file-branch-diff-changes.json");
  await workspacePage.goToWorkspace();
  await enterCompare(page);

  const chip = (name) =>
    changes(page).getByRole("button", { name, exact: true });

  // one change of each status: a chip for each, none for what is not
  // viewed while it is everything
  await expect(chip("All (2)")).toBeVisible();
  await expect(chip("Modified (1)")).toBeVisible();
  await expect(chip("Added (1)")).toBeVisible();
  await expect(chip("Not viewed (2)")).toBeHidden();

  await chip("Modified (1)").click();
  await expect(changes(page).getByText("Brand")).toBeVisible();
  await expect(changes(page).getByText("Heading")).toBeHidden();
  await chip("All (2)").click();

  // the first change viewed brings its chip
  await detail(page).getByRole("button", { name: "Mark as viewed" }).click();
  await chip("Not viewed (1)").click();
  await expect(changes(page).getByText("Brand")).toBeHidden();
  await expect(changes(page).getByText("Heading")).toBeVisible();

  // once all are viewed the chip in use stays, and the list says so
  await page.keyboard.press("r");
  await expect(chip("Not viewed (0)")).toBeVisible();
  await expect(changes(page).getByText("Every change is viewed")).toBeVisible();
  await changes(page).getByRole("button", { name: "Show all changes" }).click();
  await expect(changes(page).getByText("Brand")).toBeVisible();
  await expect(changes(page).getByText("Heading")).toBeVisible();
});

test("with every change alike the list shows no filters", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  await setupBranch(workspacePage, "get-file-branch-diff-conflicts.json");
  await workspacePage.goToWorkspace();
  await enterCompare(page);

  await expect(
    changes(page).getByRole("button", { name: "Needs your decision (3)" }),
  ).toBeVisible();
  await expect(
    changes(page).getByRole("button", { name: /^All \(/ }),
  ).toBeHidden();
});

test("a change marked as viewed can lose the mark", async ({ page }) => {
  const workspacePage = new WorkspacePage(page);
  await setupBranch(workspacePage, "get-file-branch-diff-changes.json");
  await workspacePage.goToWorkspace();
  await enterCompare(page);

  // marking goes to the next change not viewed yet
  await expect(detail(page).getByText("1 / 2")).toBeVisible();
  await detail(page).getByRole("button", { name: "Mark as viewed" }).click();
  await expect(detail(page).getByText("2 / 2")).toBeVisible();
  await expect(
    changes(page).getByText("Viewed", { exact: true }),
  ).toBeVisible();

  // back on it, the same key clears the mark and stays
  await page.keyboard.press("k");
  await expect(detail(page).getByText("1 / 2")).toBeVisible();
  await expect(
    detail(page).getByRole("button", { name: "Mark as not viewed" }),
  ).toBeVisible();
  await page.keyboard.press("r");
  await expect(
    detail(page).getByRole("button", { name: "Mark as viewed" }),
  ).toBeVisible();
  await expect(detail(page).getByText("1 / 2")).toBeVisible();
  await expect(changes(page).getByText("Viewed", { exact: true })).toBeHidden();
});

test("main's changes are listed apart and update the branch", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  await setupBranch(workspacePage, "get-file-branch-diff-changes.json");
  await workspacePage.goToWorkspace();
  await enterCompare(page);

  const incoming = page.waitForRequest(
    (req) =>
      req.url().includes("get-file-branch-diff") &&
      req.url().includes("source-%3Ebranch"),
  );
  await changes(page).getByRole("tab", { name: "In main" }).click();
  await incoming;
  await expect(banner(page).getByText("main has 2 new changes")).toBeVisible();
  await expect(
    changes(page).getByRole("tab", { name: "In main (2)" }),
  ).toBeVisible();
  // the other direction keeps the count it had
  await expect(
    changes(page).getByRole("tab", { name: "In this branch (2)" }),
  ).toBeVisible();

  const update = page.waitForRequest((req) =>
    req.url().includes("update-file-branch-from-source"),
  );
  await banner(page)
    .getByRole("button", { name: "Update with 2 changes" })
    .click();
  await page.getByRole("button", { name: "Update", exact: true }).click();
  await update;
});

test("conflicts are decided in the sidebar and apply to the branch", async ({
  page,
}) => {
  const workspacePage = new WorkspacePage(page);
  await setupBranch(workspacePage, "get-file-branch-diff-conflicts.json");
  await workspacePage.goToWorkspace();
  await enterCompare(page);

  await banner(page)
    .getByRole("button", { name: "Resolve 3 decisions" })
    .click();
  await expect(banner(page).getByText("3 conflicts with main")).toBeVisible();
  await expect(banner(page).getByText("0 of 3 decided")).toBeVisible();
  // the choices go to the branch, never straight into main
  const apply = banner(page).getByRole("button", { name: "Apply to branch" });
  await expect(apply).toBeDisabled();
  await expect(changes(page).getByText("Needs a decision (3)")).toBeVisible();

  // a property: the value of a side keeps that side. The list opens on
  // its first conflict; a click on its row would let it go
  await detail(page).getByRole("radio", { name: "#ff0000" }).click();
  await expect(banner(page).getByText("1 of 3 decided")).toBeVisible();

  // a text both sides rewrote: chosen as any other value
  await changes(page).getByText("Legal footnote").click();
  await expect(
    detail(page).getByRole("radio").filter({ hasText: "Our terms apply." }),
  ).toBeVisible();
  await detail(page)
    .getByRole("radio")
    .filter({ hasText: "The terms of sale apply." })
    .click();
  await expect(banner(page).getByText("2 of 3 decided")).toBeVisible();
  await expect(apply).toBeDisabled();

  // an entity one side deleted: one of the two versions
  await changes(page).getByText("Heading").click();
  await expect(detail(page).getByText("This version deletes it")).toBeVisible();
  await detail(page).getByRole("radio").last().click();
  await expect(banner(page).getByText("All conflicts decided")).toBeVisible();
  await expect(changes(page).getByText("Decided (3)")).toBeVisible();

  const update = page.waitForRequest((req) => {
    const body = req.postData() ?? "";
    return (
      req.url().includes("update-file-branch-from-source") &&
      body.includes("38f2804439b1") &&
      body.includes("38f2804439b2") &&
      body.includes("38f2804439b3")
    );
  });
  await apply.click();
  await update;
});
