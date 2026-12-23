import { test, expect } from "@playwright/test";
import { WorkspacePage } from "../pages/WorkspacePage";

test.beforeEach(async ({ page }) => {
  await WorkspacePage.init(page);
});

// A board with a rectangle inside, that is the selected layer
const openBoard = async (page) => {
  const workspace = new WorkspacePage(page);
  await workspace.setupEmptyFile();
  await workspace.goToWorkspace();

  await page.keyboard.press("b");
  await workspace.clickWithDragViewportAt(150, 200, 300, 300);
  await expect(workspace.layers.getByTestId("layer-row")).toHaveCount(1);
  await page.keyboard.press("r");
  await workspace.clickWithDragViewportAt(200, 250, 100, 100);
  await expect(workspace.layers.getByTestId("layer-row")).toHaveCount(2);

  await workspace.rightSidebar.getByRole("tab", { name: "Prototype" }).click();
  const menu = workspace.rightSidebar.getByRole("region", { name: "Motion" });
  await expect(menu).toBeVisible();
  return { workspace, menu };
};

const addEffect = async (menu, name) => {
  await menu.getByRole("button", { name: "Add motion" }).click();
  await menu.getByRole("button", { name, exact: true }).click();
};

const addMotion = async (menu) => {
  await addEffect(menu, "Custom");
  await menu.getByRole("button", { name: "Edit motion" }).last().click();
};

const field = (menu, name) =>
  menu.getByRole("textbox", { name, exact: true }).first();

const fill = async (input, value) => {
  await input.fill(value);
  await input.press("Enter");
};

test("A motion is added, changed, undone and removed", async ({ page }) => {
  const { menu } = await openBoard(page);
  const items = menu.getByRole("button", { name: "Edit motion" });

  await addMotion(menu);
  await expect(menu.getByText("1 layer · 200 ms")).toBeVisible();

  const scale = field(menu, "Scale %, End");
  await expect(scale).toHaveValue("105");
  await fill(scale, "120");
  await expect(scale).toHaveValue("120");
  await expect(field(menu, "Scale %, Start")).toHaveValue("100");

  await fill(field(menu, "Duration"), "350");
  await expect(menu.getByText("1 layer · 350 ms")).toBeVisible();

  // Each change is one step
  await scale.blur();
  await page.keyboard.press("ControlOrMeta+z");
  await expect(menu.getByText("1 layer · 200 ms")).toBeVisible();
  await expect(scale).toHaveValue("120");
  await page.keyboard.press("ControlOrMeta+z");
  await expect(scale).toHaveValue("105");

  await menu.getByRole("button", { name: "Remove motion" }).click();
  await expect(items).toHaveCount(0);
  await page.keyboard.press("ControlOrMeta+z");
  await expect(items).toHaveCount(1);
});

test("A motion moves other layers of its board", async ({ page }) => {
  const { workspace, menu } = await openBoard(page);
  await addMotion(menu);

  await menu.getByPlaceholder("Add layer").click();
  await page.getByRole("option", { name: "Board" }).click();
  await expect(menu.getByText("2 layers · 200 ms")).toBeVisible();
  await expect(menu.getByRole("group", { name: "Board" })).toBeVisible();

  // The board says who moves it, and takes to that layer
  await workspace.clickLeafLayer("Board");
  const mover = menu.getByRole("button", {
    name: "Moved by: Rectangle · Hover",
  });
  await mover.click();
  await expect(menu.getByText("2 layers · 200 ms")).toBeVisible();

  await menu.getByRole("button", { name: "Edit motion" }).click();
  await menu
    .getByRole("group", { name: "Board" })
    .getByRole("button", { name: "Remove layer" })
    .click();
  await expect(menu.getByText("1 layer · 200 ms")).toBeVisible();
});

test("The motions of a layer are sorted", async ({ page }) => {
  const { menu } = await openBoard(page);
  await addEffect(menu, "Grow");
  await addMotion(menu);
  await fill(field(menu, "Duration"), "350");

  await menu.getByRole("button", { name: "More" }).click();
  await menu.getByRole("button", { name: "Move up" }).click();
  await expect(menu.getByText(/layer · /)).toHaveText([
    "1 layer · 350 ms",
    "1 layer · 200 ms",
  ]);
});

test("An effect is added to more than one layer in one step", async ({
  page,
}) => {
  const { workspace, menu } = await openBoard(page);
  await page.keyboard.press("ControlOrMeta+d");
  await expect(workspace.layers.getByTestId("layer-row")).toHaveCount(3);
  const layers = workspace.layers.getByTestId("layer-row");
  await layers.nth(1).click();
  await layers.nth(2).click({ modifiers: ["Shift"] });

  await menu.getByRole("button", { name: "Add motion" }).click();
  await expect(menu.getByRole("button", { name: "Custom" })).toHaveCount(0);
  await menu.getByRole("button", { name: "Lift", exact: true }).click();

  const summary = menu.getByText("1 layer · 200 ms");
  for (const index of [1, 2]) {
    await layers.nth(index).click();
    await expect(summary).toHaveCount(1);
  }
  await page.keyboard.press("ControlOrMeta+z");
  for (const index of [1, 2]) {
    await layers.nth(index).click();
    await expect(menu).toBeVisible();
    await expect(summary).toHaveCount(0);
  }
});

test("A hover can change the fill, the shadow and the corners", async ({
  page,
}) => {
  const { menu } = await openBoard(page);
  await addMotion(menu);

  await menu.getByRole("button", { name: "Add fill" }).click();
  await expect(menu.getByRole("button", { name: "Add fill" })).toHaveCount(0);
  await menu.getByRole("button", { name: "Add shadow" }).click();
  await fill(field(menu, "Corners"), "24");
  await expect(field(menu, "Corners")).toHaveValue("24");

  await menu.getByRole("button", { name: "Remove shadow" }).click();
  await expect(menu.getByRole("button", { name: "Add shadow" })).toBeVisible();
});

test("The layers of other places have the name of their parent", async ({
  page,
}) => {
  const { workspace, menu } = await openBoard(page);
  // Another rectangle in the same board, with the same name
  await page.keyboard.press("ControlOrMeta+d");
  await expect(workspace.layers.getByTestId("layer-row")).toHaveCount(3);
  await addMotion(menu);
  await menu.getByPlaceholder("Add layer").click();
  await expect(page.getByRole("option")).toHaveText([
    "Board",
    "Board / Rectangle",
  ]);
});

test("A motion can start when its layer appears", async ({ page }) => {
  const { menu } = await openBoard(page);
  await addMotion(menu);
  await menu.getByRole("combobox").filter({ hasText: "Hover" }).click();
  await page.getByRole("option", { name: "When it appears" }).click();

  // What was not changed is the usual of the new trigger
  await expect(menu.getByText("1 layer · 600 ms")).toBeVisible();
  await expect(field(menu, "Opacity %, Start")).toHaveValue("0");
  await expect(field(menu, "Scale %, End")).toHaveValue("100");
  // It has no state where the layer can have another look
  await expect(menu.getByRole("button", { name: "Add fill" })).toHaveCount(0);

  await menu.getByRole("combobox").filter({ hasText: "Once" }).click();
  await page.getByRole("option", { name: "Every time" }).click();
  await menu.getByRole("button", { name: "More" }).click();
  await expect(field(menu, "Visible %")).toHaveValue("20");
  await fill(field(menu, "Visible %"), "50");
  await expect(field(menu, "Visible %")).toHaveValue("50");
  await expect(
    menu.getByRole("combobox").filter({ hasText: "Every time" }),
  ).toBeVisible();
});

test("A motion can follow the scroll", async ({ page }) => {
  const { menu } = await openBoard(page);
  await addEffect(menu, "Parallax");
  await expect(menu.getByText("1 layer · 0–100%")).toBeVisible();

  await menu.getByRole("button", { name: "Edit motion" }).click();
  await expect(field(menu, "Y, Start")).toHaveValue("-60");
  await expect(field(menu, "Y, End")).toHaveValue("60");
  // There is no time in it
  await expect(field(menu, "Duration")).toHaveCount(0);

  await menu.getByRole("button", { name: "More" }).click();
  await fill(field(menu, "Scroll end %"), "50");
  await expect(menu.getByText("1 layer · 0–50%")).toBeVisible();
  // The start can't be after the end
  await fill(field(menu, "Scroll start %"), "80");
  await expect(field(menu, "Scroll start %")).toHaveValue("49");
});

test("A motion can be a loop", async ({ page }) => {
  const { menu } = await openBoard(page);
  await addEffect(menu, "Spin");
  await addEffect(menu, "Float");
  await expect(menu.getByText("1 layer · 8000 ms")).toBeVisible();
  await expect(menu.getByText("1 layer · 2000 ms")).toBeVisible();

  await menu.getByRole("button", { name: "Edit motion" }).first().click();
  await expect(field(menu, "Rotate °, End")).toHaveValue("360");
  await menu
    .getByRole("combobox")
    .filter({ hasText: "From the start" })
    .click();
  await page.getByRole("option", { name: "Back and forth" }).click();
  await expect(
    menu.getByRole("combobox").filter({ hasText: "Back and forth" }),
  ).toBeVisible();
});

test("The layers of a board can be a marquee", async ({ page }) => {
  const { workspace, menu } = await openBoard(page);
  // A rectangle has nothing inside
  await menu.getByRole("button", { name: "Add motion" }).click();
  await expect(menu.getByRole("button", { name: "Spin" })).toBeVisible();
  await expect(menu.getByRole("button", { name: "Marquee" })).toHaveCount(0);

  await workspace.layers.getByText("Board").first().click();
  await addEffect(menu, "Marquee");
  await expect(menu.getByText("1 layer · 60 px/s")).toBeVisible();

  await menu.getByRole("button", { name: "Edit motion" }).click();
  await fill(field(menu, "Speed px/s"), "120");
  await expect(menu.getByText("1 layer · 120 px/s")).toBeVisible();
  await fill(field(menu, "Hover speed %"), "30");
  await expect(field(menu, "Hover speed %")).toHaveValue("30");
  await menu.getByRole("combobox").filter({ hasText: "To the left" }).click();
  await page.getByRole("option", { name: "Up", exact: true }).click();
  await expect(
    menu.getByRole("combobox").filter({ hasText: "Up" }),
  ).toBeVisible();
  // What it doesn't use is not there
  await expect(field(menu, "Duration")).toHaveCount(0);
  await expect(menu.getByPlaceholder("Add layer")).toHaveCount(0);

  // With another trigger it's a normal motion again
  await menu.getByRole("combobox").filter({ hasText: "In a loop" }).click();
  await page.getByRole("option", { name: "Hover", exact: true }).click();
  await expect(field(menu, "Scale %, End")).toHaveValue("105");
});
