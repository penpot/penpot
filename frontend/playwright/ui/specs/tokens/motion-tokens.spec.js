import { test, expect } from "@playwright/test";
import { WorkspacePage } from "../../pages/WorkspacePage";
import { BaseWebSocketPage } from "../../pages/BaseWebSocketPage";
import { setupEmptyTokensFile, unfoldTokenType } from "./helpers";

test.beforeEach(async ({ page }) => {
  await WorkspacePage.init(page);
  await BaseWebSocketPage.mockRPC(page, "get-teams", "get-teams-tokens.json");
});

const openForm = async (page, modal, type) => {
  await page
    .getByRole("tabpanel", { name: "tokens" })
    .getByRole("button", { name: `Add Token: ${type}` })
    .click();
  await expect(modal.getByRole("heading", { level: 2 })).toHaveText(
    `Create new ${type.toLowerCase()} token`,
  );
};

const createToken = async (page, modal, type, { name, value, resolved }) => {
  await openForm(page, modal, type);
  await modal.getByLabel("Name").fill(name);
  await modal.getByLabel("Value").fill(value);
  await expect(modal.getByText(`Resolved value: ${resolved}`)).toBeVisible();
  await modal.getByRole("button", { name: "Save" }).click();
  await expect(modal).toBeHidden();
};

test("A motion follows the tokens of its duration and its curve", async ({
  page,
}) => {
  const { workspacePage, tokensUpdateCreateModal: modal } =
    await setupEmptyTokensFile(page, {
      flags: ["enable-feature-token-input"],
    });

  // The changes are saved, or the file can't be edited
  await workspacePage.mockRPC(
    /update\-file/,
    "workspace/update-file-empty.json",
  );

  await createToken(page, modal, "Duration", {
    name: "motion.fast",
    value: "400ms",
    resolved: "400",
  });
  await createToken(page, modal, "Easing", {
    name: "motion.out",
    value: "0.4, 0, 0.2, 1",
    resolved: "0.4, 0, 0.2, 1",
  });

  await workspacePage.rectShapeButton.click();
  await workspacePage.clickWithDragViewportAt(200, 250, 100, 100);
  await expect(page.getByTestId("add-stroke")).toBeVisible();
  const sidebar = workspacePage.rightSidebar;
  await sidebar.getByRole("tab", { name: "Prototype" }).click();
  const menu = sidebar.getByRole("region", { name: "Motion" });
  await menu.getByRole("button", { name: "Add motion" }).click();
  await menu.getByRole("button", { name: "Custom", exact: true }).click();
  await menu.getByRole("button", { name: "Edit motion" }).click();
  await expect(menu.getByText("1 layer · 200 ms")).toBeVisible();

  // The duration
  await menu.getByRole("button", { name: "Open token list" }).first().click();
  await page.getByRole("option", { name: "motion.fast" }).click();
  await expect(menu.getByText("1 layer · 400 ms")).toBeVisible();
  await expect(
    menu.getByRole("button", { name: "motion.fast" }),
  ).toBeVisible();

  // The curve
  await menu.getByRole("combobox").filter({ hasText: "Ease out" }).click();
  await page.getByRole("option", { name: "motion.out" }).click();
  await expect(
    menu.getByRole("combobox").filter({ hasText: "motion.out" }),
  ).toBeVisible();

  // The value of the token changes
  const tokens = page.getByRole("tabpanel", { name: "tokens" });
  await unfoldTokenType(tokens, "duration");
  await tokens
    .getByRole("button", { name: "motion.fast" })
    .click({ button: "right" });
  await page.getByText("Edit token", { exact: true }).click();
  await modal.getByLabel("Value").fill("650ms");
  await modal.getByRole("button", { name: "Save" }).click();
  await expect(menu.getByText("1 layer · 650 ms")).toBeVisible();

  // Without the token the value stays
  await menu.getByRole("button", { name: "Detach token" }).click();
  await expect(menu.getByText("1 layer · 650 ms")).toBeVisible();
  await expect(menu.getByRole("button", { name: "motion.fast" })).toHaveCount(
    0,
  );
});

test("The tokens of the motions have to be valid", async ({ page }) => {
  const { tokensUpdateCreateModal: modal } =
    await setupEmptyTokensFile(page);

  for (const [type, value] of [
    ["Duration", "red"],
    ["Easing", "0.4, 0, 0.2"],
    ["Easing", "1.4, 0, 0.2, 1"],
  ]) {
    await openForm(page, modal, type);
    await modal.getByLabel("Name").fill("wrong");
    await modal.getByLabel("Value").fill(value);
    await expect(modal.getByText("Invalid token value")).toBeVisible();
    await expect(modal.getByRole("button", { name: "Save" })).toBeDisabled();
    await modal.getByRole("button", { name: "Cancel" }).click();
  }
});
