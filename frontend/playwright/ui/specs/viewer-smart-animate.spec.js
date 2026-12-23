import { test, expect } from "@playwright/test";
import { ViewerPage } from "../pages/ViewerPage";

const fileId = "ce000000-0000-0000-0000-000000000001";
const pageId = "ce000000-0000-0000-0000-000000000002";

const start = {
  card: "ce000000-0001-0000-0000-000000000002",
  panel: "ce000000-0001-0000-0000-000000000003",
  old: "ce000000-0001-0000-0000-000000000004",
};

const end = {
  board: "ce000000-0002-0000-0000-000000000001",
  card: "ce000000-0002-0000-0000-000000000002",
  panel: "ce000000-0002-0000-0000-000000000003",
  new: "ce000000-0002-0000-0000-000000000004",
};

// The layers of the board are in the svg without fixed layers
const layer = (viewer, id) =>
  viewer.page.locator(
    `svg.main_ui_viewer_interactions__not-fixed [id='shape-${id}']`,
  );

const opacity = (locator) =>
  locator.evaluate((node) => Number(getComputedStyle(node).opacity));

// Position inside the board, which is not zoomed in these tests
const place = async (viewer, id) => {
  // The clickable area of the interactions is bigger than the layer
  const box = await layer(viewer, id).locator(".fills").first().boundingBox();
  const viewport = await viewer.page.locator("#viewer-section").boundingBox();
  return { x: box.x - viewport.x, y: box.y - viewport.y, width: box.width };
};

// Hold the transition at one point so the test doesn't depend on the time
const holdAnimations = (viewer, time) =>
  viewer.page.waitForFunction((time) => {
    const animations = document
      .getAnimations()
      .filter((animation) => animation.effect.getTiming().duration === 1000);
    animations.forEach((animation) => {
      animation.pause();
      animation.currentTime = time;
    });
    return animations.length > 1;
  }, time);

const finishAnimations = (viewer) =>
  viewer.page.evaluate(() =>
    document.getAnimations().forEach((animation) => animation.finish()),
  );

test.beforeEach(async ({ page }) => {
  await ViewerPage.init(page);
});

const openStart = async (page) => {
  const viewer = new ViewerPage(page);
  await viewer.setupLoggedInUser();
  await viewer.setupFileWithSmartAnimate();
  await viewer.goToViewer({ fileId, pageId });
  await expect(layer(viewer, start.card)).toBeVisible();
  return viewer;
};

test("Smart animate moves a layer from one board to the other", async ({
  page,
}) => {
  const viewer = await openStart(page);
  const from = await place(viewer, start.card);

  await layer(viewer, start.card).click();
  await holdAnimations(viewer, 0);
  const first = await place(viewer, end.card);
  expect(first.x).toBeCloseTo(from.x, 0);
  expect(first.y).toBeCloseTo(from.y, 0);

  await holdAnimations(viewer, 500);
  const middle = await place(viewer, end.card);
  expect(middle.x).toBeCloseTo(from.x + 120, 0);
  expect(middle.y).toBeCloseTo(from.y + 70, 0);
  expect(await opacity(layer(viewer, start.card))).toBe(0);
  expect(await opacity(layer(viewer, end.card))).toBe(1);

  await finishAnimations(viewer);
  await expect(layer(viewer, start.card)).toHaveCount(0);
  const last = await place(viewer, end.card);
  expect(last.x).toBeCloseTo(from.x + 240, 0);
  expect(last.y).toBeCloseTo(from.y + 140, 0);
  await expect(viewer.page).toHaveURL(/index=1/);
});

test("Smart animate resizes and fades the layers that change", async ({
  page,
}) => {
  const viewer = await openStart(page);
  await layer(viewer, start.card).click();
  await holdAnimations(viewer, 500);

  expect((await place(viewer, end.panel)).width).toBeCloseTo(150, 0);
  expect((await place(viewer, start.panel)).width).toBeCloseTo(150, 0);
  expect(await opacity(layer(viewer, end.panel))).toBeCloseTo(0.5, 1);
  expect(await opacity(layer(viewer, start.old))).toBeCloseTo(0.5, 1);
  expect(await opacity(layer(viewer, end.new))).toBeCloseTo(0.5, 1);
});

test("Smart animate leaves the board as it was drawn", async ({ page }) => {
  const viewer = await openStart(page);
  await layer(viewer, start.card).click();
  await holdAnimations(viewer, 500);

  const background = layer(viewer, end.board).locator(".fills").first();
  expect(await opacity(background)).toBe(0);

  await finishAnimations(viewer);
  await expect(layer(viewer, start.card)).toHaveCount(0);
  expect(await opacity(background)).toBe(1);
  await expect
    .poll(() => viewer.page.evaluate(() => document.getAnimations().length))
    .toBe(0);
});

test("Going back in the middle continues from the same point", async ({
  page,
}) => {
  const viewer = await openStart(page);
  const from = await place(viewer, start.card);
  await layer(viewer, start.card).click();
  await holdAnimations(viewer, 800);

  // All in the page, so the time between the frames is the real one
  const frames = await page.evaluate(
    async ([startCard, endCard]) => {
      const find = (id) =>
        document.querySelector(
          `svg.main_ui_viewer_interactions__not-fixed [id='shape-${id}']`,
        );
      const left = (node) =>
        node.querySelector(".fills").getBoundingClientRect().x;
      const section = document.querySelector("#viewer-section");
      const origin = section.getBoundingClientRect().x;

      find(endCard).dispatchEvent(
        new PointerEvent("pointerdown", { bubbles: true }),
      );
      const result = [];
      for (let i = 0; i < 300; i++) {
        await new Promise(requestAnimationFrame);
        const node = find(endCard) ?? find(startCard);
        result.push(left(node) - origin);
        if (!find(endCard)) break;
      }
      return result;
    },
    [start.card, end.card],
  );

  // It goes back from 80% of the way, without jumping to any of the ends
  expect(frames[0]).toBeGreaterThan(from.x + 150);
  expect(frames[0]).toBeLessThan(from.x + 195);
  frames.slice(1).forEach((x, i) => {
    expect(x).toBeLessThan(frames[i] + 1);
  });
  expect(frames.at(-1)).toBeCloseTo(from.x, 0);
});
