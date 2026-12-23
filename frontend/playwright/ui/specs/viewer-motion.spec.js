import { test, expect } from "@playwright/test";
import { ViewerPage } from "../pages/ViewerPage";

const fileId = "ce200000-0000-0000-0000-000000000001";
const pageId = "ce200000-0000-0000-0000-000000000002";

const card = "ce200000-0001-0000-0000-000000000002";
const image = "ce200000-0001-0000-0000-000000000003";
const title = "ce200000-0001-0000-0000-000000000004";
const badge = "ce200000-0001-0000-0000-000000000005";
const button = "ce200000-0001-0000-0000-000000000006";
const panel = "ce200000-0001-0000-0000-000000000008";
const chip = "ce200000-0001-0000-0000-000000000010";
const back = "ce200000-0002-0000-0000-000000000002";

const layer = (viewer, id) =>
  viewer.page.locator(
    `svg.main_ui_viewer_interactions__not-fixed [id='shape-${id}']`,
  );

const moved = (viewer, id) =>
  layer(viewer, id).locator("> [data-motion='state']");

// The scale, vertical offset and opacity that the layer shows right now
const read = (viewer, id) =>
  moved(viewer, id).evaluate((node) => {
    const style = getComputedStyle(node);
    const matrix = new DOMMatrix(style.transform);
    return {
      scale: Math.hypot(matrix.a, matrix.b),
      angle: Math.round((Math.atan2(matrix.b, matrix.a) * 180) / Math.PI),
      y: matrix.f,
      opacity: Number(style.opacity),
    };
  });

const scale = async (viewer, id) => (await read(viewer, id)).scale;

const isStill = (viewer, id) =>
  moved(viewer, id).evaluate((node) => node.getAnimations().length === 0);

// Move the mouse to a point of the layer, from its top left corner
const hover = async (viewer, id, x = 10, y = 10) => {
  const box = await layer(viewer, id).locator(".fills").first().boundingBox();
  await viewer.page.mouse.move(box.x + x, box.y + y);
  return box;
};

const leave = (viewer) => viewer.page.mouse.move(700, 600);

const openPage = async (page) => {
  const viewer = new ViewerPage(page);
  await viewer.setupLoggedInUser();
  await viewer.setupFileWithMotions();
  await viewer.goToViewer({ fileId, pageId });
  await expect(layer(viewer, card)).toBeAttached();
  return viewer;
};

test.beforeEach(async ({ page }) => {
  await ViewerPage.init(page);
});

test("The layers wait where their motion starts", async ({ page }) => {
  const viewer = await openPage(page);

  expect(await read(viewer, title)).toMatchObject({ y: 20, opacity: 0 });
  expect(await read(viewer, image)).toMatchObject({ scale: 1, opacity: 1 });
  // Nothing is added to the ones that don't move
  await expect(layer(viewer, back).locator("[data-motion]")).toHaveCount(0);
});

test("A hover moves all its targets and they come back", async ({ page }) => {
  const viewer = await openPage(page);

  await hover(viewer, card, 150, 180);
  await expect.poll(() => scale(viewer, image)).toBeCloseTo(1.5, 2);
  await expect.poll(async () => (await read(viewer, title)).opacity).toBe(1);
  await expect.poll(async () => (await read(viewer, card)).y).toBeCloseTo(-10);
  // Nothing keeps working when they arrive
  await expect.poll(() => isStill(viewer, image)).toBe(true);

  await leave(viewer);
  await expect.poll(() => scale(viewer, image)).toBeCloseTo(1, 2);
  await expect.poll(async () => (await read(viewer, title)).opacity).toBe(0);
  await expect.poll(async () => (await read(viewer, card)).y).toBeCloseTo(0);
  await expect.poll(() => isStill(viewer, card)).toBe(true);
});

test("A hover that ends halfway comes back from there", async ({ page }) => {
  const viewer = await openPage(page);

  // Note the scale of each frame, with the speed of the clock of the page
  await moved(viewer, image).evaluate((node) => {
    window.frames_ = [];
    const note = (time) => {
      const matrix = new DOMMatrix(getComputedStyle(node).transform);
      window.frames_.push([time, matrix.a]);
      requestAnimationFrame(note);
    };
    requestAnimationFrame(note);
  });
  await hover(viewer, card, 150, 180);
  await page.waitForFunction(() => window.frames_.at(-1)[1] > 1.2);
  await leave(viewer);
  await page.waitForFunction(() => window.frames_.at(-1)[1] === 1);

  const frames = await page.evaluate(() => window.frames_);
  const top = Math.max(...frames.map(([, value]) => value));
  expect(top).toBeGreaterThan(1.2);
  expect(top).toBeLessThan(1.5);

  // It goes 0.5 in 300 ms: 0.03 in each frame. A slow frame can go further
  for (let i = 1; i < frames.length; i++) {
    const elapsed = Math.max(17, frames[i][0] - frames[i - 1][0]);
    const jump = Math.abs(frames[i][1] - frames[i - 1][1]);
    expect(jump).toBeLessThan(0.03 * (elapsed / 17) + 0.02);
  }
});

test("A layer that moves away from the mouse doesn't blink", async ({
  page,
}) => {
  const viewer = await openPage(page);
  await page.evaluate(() => {
    window.starts = 0;
    const animate = Element.prototype.animate;
    Element.prototype.animate = function (...args) {
      if (this.dataset.motion) window.starts++;
      return animate.apply(this, args);
    };
  });

  // The card goes up 10 pixels, and this is its last row
  await hover(viewer, card, 150, 197);
  await page.waitForTimeout(1000);
  expect(await page.evaluate(() => window.starts)).toBe(3);
});

test("The hover of a layer doesn't end the one of its parent", async ({
  page,
}) => {
  const viewer = await openPage(page);

  await hover(viewer, badge, 20, 20);
  await expect.poll(async () => (await read(viewer, badge)).angle).toBe(45);
  await expect.poll(() => scale(viewer, image)).toBeCloseTo(1.5, 2);
});

test("A press goes before the hover, and the click still works", async ({
  page,
}) => {
  const viewer = await openPage(page);

  await hover(viewer, button);
  await expect.poll(() => scale(viewer, button)).toBeCloseTo(1.1, 2);

  await page.mouse.down();
  await expect(layer(viewer, back)).toBeAttached();
  await page.mouse.up();
});

// The color that is really on the screen
const colorAt = async (viewer, x, y) => {
  const image = await viewer.page.screenshot({
    clip: { x, y, width: 1, height: 1 },
  });
  return viewer.page.evaluate(async (data) => {
    const bitmap = await createImageBitmap(
      await (await fetch(`data:image/png;base64,${data}`)).blob(),
    );
    const context = new OffscreenCanvas(1, 1).getContext("2d");
    context.drawImage(bitmap, 0, 0);
    return [...context.getImageData(0, 0, 1, 1).data.slice(0, 3)];
  }, image.toString("base64"));
};

test("A hover changes the color and the corners of a board", async ({
  page,
}) => {
  const viewer = await openPage(page);
  const box = await hover(viewer, panel, 150, 50);
  const at = (x, y) => colorAt(viewer, box.x + x, box.y + y);

  await expect.poll(() => at(150, 50)).toEqual([0, 255, 0]);
  // Behind the new corner there is the page, and not the drawn one
  expect(await at(2, 2)).toEqual([255, 255, 255]);
  // Its layers are the same
  expect(await at(40, 40)).toEqual([0, 0, 255]);

  await leave(viewer);
  await expect.poll(() => at(150, 50)).toEqual([255, 0, 0]);
  expect(await at(2, 2)).toEqual([255, 0, 0]);
});

test("A hover can make a layer transparent", async ({ page }) => {
  const viewer = await openPage(page);
  const box = await hover(viewer, chip, 50, 20);
  await expect
    .poll(() => colorAt(viewer, box.x + 50, box.y + 20))
    .toEqual([255, 255, 255]);
});

test("A look doesn't repeat the ids of the layers", async ({ page }) => {
  const viewer = await openPage(page);
  await expect(layer(viewer, panel)).toHaveCount(1);
  await expect(
    layer(viewer, panel).locator("[data-look][aria-hidden]"),
  ).toHaveCount(1);
});

test("With reduced motion the changes have no animation", async ({ page }) => {
  await page.emulateMedia({ reducedMotion: "reduce" });
  const viewer = await openPage(page);

  await hover(viewer, card, 150, 180);
  expect(await scale(viewer, image)).toBeCloseTo(1.5, 2);
  expect(await isStill(viewer, image)).toBe(true);
});

test("The keyboard starts the motions and the clicks", async ({ page }) => {
  const viewer = await openPage(page);

  await layer(viewer, card).evaluate((node) => {
    // The previous element that can have the focus
    node.closest("svg").setAttribute("tabindex", "-1");
    node.closest("svg").focus();
  });
  await page.keyboard.press("Tab");
  await expect(layer(viewer, card)).toBeFocused();
  await expect.poll(() => scale(viewer, image)).toBeCloseTo(1.5, 2);

  await page.keyboard.press("Tab");
  await expect(layer(viewer, badge)).toBeFocused();
  await expect.poll(() => scale(viewer, image)).toBeCloseTo(1, 2);

  await page.keyboard.press("Tab");
  await expect(layer(viewer, button)).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(layer(viewer, back)).toBeAttached();
});

test("The mouse gives the focus without starting the hover", async ({
  page,
}) => {
  const viewer = await openPage(page);

  await hover(viewer, card, 150, 180);
  await page.mouse.down();
  await page.mouse.up();
  await leave(viewer);
  await expect.poll(() => scale(viewer, image)).toBeCloseTo(1, 2);

  // It's not shown either: the outline is only for the keyboard
  const outline = () =>
    page.evaluate(() => {
      const node = document.activeElement;
      return [node.id, getComputedStyle(node).outlineStyle];
    });
  expect(await outline()).toEqual([`shape-${card}`, "none"]);
  await page.keyboard.press("Tab");
  expect((await outline())[1]).toBe("auto");
});

test.describe("With a finger", () => {
  test.use({ hasTouch: true, viewport: { width: 390, height: 700 } });

  const center = async (viewer, id) => {
    const box = await layer(viewer, id).locator(".fills").first().boundingBox();
    return { x: box.x + box.width / 2, y: box.y + box.height / 2 };
  };

  test("A tap keeps the hover until there is another", async ({ page }) => {
    const viewer = await openPage(page);
    const { x, y } = await center(viewer, card);

    await page.touchscreen.tap(x, y);
    await expect.poll(() => scale(viewer, image)).toBeCloseTo(1.5, 2);
    await page.waitForTimeout(400);
    expect(await scale(viewer, image)).toBeCloseTo(1.5, 2);

    await page.touchscreen.tap(x, y + 400);
    await expect.poll(() => scale(viewer, image)).toBeCloseTo(1, 2);
  });

  test("A tap changes the screen and a scroll doesn't", async ({ page }) => {
    const viewer = await openPage(page);
    const { x, y } = await center(viewer, button);
    const client = await page.context().newCDPSession(page);
    const touch = (type, dy) =>
      client.send("Input.dispatchTouchEvent", {
        type,
        touchPoints: dy === null ? [] : [{ x, y: y + dy }],
      });

    await touch("touchStart", 0);
    for (const dy of [-5, -20, -60, -100]) await touch("touchMove", dy);
    await touch("touchEnd", null);
    await page.waitForTimeout(300);
    await expect(layer(viewer, button)).toBeVisible();

    const place = await center(viewer, button);
    await page.touchscreen.tap(place.x, place.y);
    await expect(layer(viewer, back)).toBeAttached();
  });
});
