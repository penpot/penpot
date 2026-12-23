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
const hello = "ce200000-0001-0000-0000-000000000011";
const late = "ce200000-0001-0000-0000-000000000012";
const again = "ce200000-0001-0000-0000-000000000013";
const depth = "ce200000-0001-0000-0000-000000000014";
const planet = "ce200000-0001-0000-0000-000000000015";
const strip = "ce200000-0001-0000-0000-000000000016";
const logo = "ce200000-0001-0000-0000-000000000017";
const link = "ce200000-0001-0000-0000-000000000018";
const words = "ce200000-0001-0000-0000-000000000019";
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
      // Slower, so that the mouse has time to leave before it ends
      for (const animation of node.getAnimations()) {
        animation.playbackRate = 0.25;
      }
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

  // It goes 0.5 in 1200 ms: 0.0075 in each frame. A slow frame can go further
  for (let i = 1; i < frames.length; i++) {
    const elapsed = Math.max(17, frames[i][0] - frames[i - 1][0]);
    const jump = Math.abs(frames[i][1] - frames[i - 1][1]);
    expect(jump).toBeLessThan(0.0075 * (elapsed / 17) + 0.02);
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

// The opacity and vertical offset of a layer that waits to appear
const appear = (viewer, id) =>
  layer(viewer, id)
    .locator("> [data-motion='appear']")
    .evaluate((node) => {
      const style = getComputedStyle(node);
      return {
        opacity: Number(style.opacity),
        y: new DOMMatrix(style.transform).f,
      };
    });

const opacity = async (viewer, id) => (await appear(viewer, id)).opacity;

const scrollTo = (viewer, top) =>
  viewer.page.evaluate((top) => {
    document.getElementById("viewer-section").scrollTop = top;
  }, top);

// Count the animations that start in the layers that appear
const countAppears = (page) =>
  page.addInitScript(() => {
    window.appears = 0;
    const animate = Element.prototype.animate;
    Element.prototype.animate = function (...args) {
      if (this.dataset.motion === "appear") window.appears++;
      return animate.apply(this, args);
    };
  });

test("A layer of the first screen appears when it's shown", async ({
  page,
}) => {
  // Note the opacity of the layer since its first frame
  await page.addInitScript((id) => {
    window.opacities = [];
    const note = () => {
      const node = document.querySelector(
        `[id='shape-${id}'] > [data-motion='appear']`,
      );
      if (node) window.opacities.push(Number(getComputedStyle(node).opacity));
      requestAnimationFrame(note);
    };
    requestAnimationFrame(note);
  }, hello);
  const viewer = await openPage(page);

  await expect.poll(() => opacity(viewer, hello)).toBe(1);
  expect((await appear(viewer, hello)).y).toBeCloseTo(0);
  expect(await page.evaluate(() => window.opacities[0])).toBe(0);
});

test("The layers out of the screen wait until the scroll shows them", async ({
  page,
}) => {
  await countAppears(page);
  const viewer = await openPage(page);
  await expect.poll(() => opacity(viewer, hello)).toBe(1);

  await page.waitForTimeout(500);
  expect(await page.evaluate(() => window.appears)).toBe(1);
  expect(await appear(viewer, late)).toEqual({ opacity: 0, y: 24 });

  await scrollTo(viewer, 900);
  await expect.poll(() => opacity(viewer, late)).toBe(1);
});

test("A layer appears only once, or every time", async ({ page }) => {
  await countAppears(page);
  const viewer = await openPage(page);

  await scrollTo(viewer, 900);
  await expect.poll(() => opacity(viewer, late)).toBe(1);
  await expect.poll(() => opacity(viewer, again)).toBe(1);

  await scrollTo(viewer, 0);
  await expect.poll(() => opacity(viewer, again)).toBe(0);
  expect(await opacity(viewer, late)).toBe(1);
  expect(await page.evaluate(() => window.appears)).toBe(3);

  await scrollTo(viewer, 900);
  await expect.poll(() => opacity(viewer, again)).toBe(1);
  expect(await page.evaluate(() => window.appears)).toBe(4);
});

test("What already appeared is there when the user comes back", async ({
  page,
}) => {
  await countAppears(page);
  const viewer = await openPage(page);
  await expect.poll(() => opacity(viewer, hello)).toBe(1);

  await hover(viewer, button);
  await page.mouse.down();
  await page.mouse.up();
  await expect(layer(viewer, back)).toBeAttached();
  await expect(layer(viewer, hello)).toHaveCount(0);
  await hover(viewer, back);
  await page.mouse.down();
  await page.mouse.up();
  await expect(layer(viewer, hello)).toBeAttached();
  expect(await opacity(viewer, hello)).toBe(1);
  await page.waitForTimeout(300);
  expect(await page.evaluate(() => window.appears)).toBe(1);
});

test("With reduced motion the layers appear at once", async ({ page }) => {
  await page.emulateMedia({ reducedMotion: "reduce" });
  await countAppears(page);
  const viewer = await openPage(page);

  await scrollTo(viewer, 900);
  await expect.poll(() => opacity(viewer, late)).toBe(1);
  expect(await page.evaluate(() => window.appears)).toBe(0);
});

// How far the scroll moved a layer from its place
const offset = (viewer, id) =>
  layer(viewer, id)
    .locator("> [data-motion='scroll']")
    .evaluate((node) => new DOMMatrix(getComputedStyle(node).transform).f);

// Scroll until a layer did this part of its way through the screen
const scrollPart = (viewer, { top, height }, part) =>
  viewer.page.locator("#viewer-section").evaluate(
    (section, [top, height, part]) =>
      new Promise((resolve) => {
        const screen = section.clientHeight;
        section.scrollTop = top - screen + part * (screen + height);
        requestAnimationFrame(() => requestAnimationFrame(resolve));
      }),
    [top, height, part],
  );

test("The scroll moves a layer back and forth", async ({ page }) => {
  // With the layer below the first screen
  await page.setViewportSize({ width: 1000, height: 600 });
  const viewer = await openPage(page);
  const place = async (part) => {
    await scrollPart(viewer, { top: 800, height: 100 }, part);
    return offset(viewer, depth);
  };

  // The scroll of the browser has no decimals
  expect(Math.abs((await place(0)) - -60)).toBeLessThan(0.5);
  expect(Math.abs((await place(0.5)) - 0)).toBeLessThan(0.5);
  expect(Math.abs((await place(1)) - 60)).toBeLessThan(0.5);
  expect(Math.abs((await place(0.25)) - -30)).toBeLessThan(0.5);
  // Out of the screen it doesn't go further
  await scrollTo(viewer, 1300);
  await expect.poll(() => offset(viewer, depth)).toBeCloseTo(60);
});

test("The scroll is measured with the zoom and the size of the window", async ({
  page,
}) => {
  const viewer = await openPage(page);
  const place = async (zoom, part) => {
    await scrollPart(viewer, { top: 800 * zoom, height: 100 * zoom }, part);
    return offset(viewer, depth);
  };

  await page.setViewportSize({ width: 1000, height: 500 });
  expect(Math.abs((await place(1, 0.5)) - 0)).toBeLessThan(0.5);

  await page.keyboard.press("+");
  const getZoom = () =>
    page
      .locator("svg.main_ui_viewer_interactions__not-fixed")
      .evaluate((node) => node.clientWidth / 400);
  await expect.poll(getZoom).toBeGreaterThan(1);
  const zoom = await getZoom();
  expect(Math.abs((await place(zoom, 0.25)) - -30)).toBeLessThan(0.5);
});

test("With reduced motion the scroll doesn't move the layers", async ({
  page,
}) => {
  await page.emulateMedia({ reducedMotion: "reduce" });
  const viewer = await openPage(page);
  await scrollPart(viewer, { top: 800, height: 100 }, 1);
  expect(await offset(viewer, depth)).toBe(0);
});

// The loops of a layer: each one has its own node
const loops = (viewer, id) =>
  layer(viewer, id)
    .locator(
      "> [data-motion='loop'], > [data-motion='loop'] > [data-motion='loop']",
    )
    .evaluateAll((nodes) =>
      nodes.map((node) => {
        const matrix = new DOMMatrix(getComputedStyle(node).transform);
        const [animation] = node.getAnimations();
        return {
          state: animation?.playState,
          time: animation?.currentTime,
          y: matrix.f,
          turned: Math.abs(matrix.b) > 0.01,
        };
      }),
    );

const loopStates = async (viewer, id) =>
  (await loops(viewer, id)).map(({ state }) => state);

test("A loop only works while its layer is in the screen", async ({ page }) => {
  await page.setViewportSize({ width: 1000, height: 600 });
  const viewer = await openPage(page);
  await page.waitForTimeout(300);
  expect(await loopStates(viewer, planet)).toEqual([undefined, undefined]);

  await scrollTo(viewer, 1400);
  await expect
    .poll(() => loopStates(viewer, planet))
    .toEqual(["running", "running"]);

  await scrollTo(viewer, 0);
  await expect
    .poll(() => loopStates(viewer, planet))
    .toEqual(["paused", "paused"]);
  const [before] = await loops(viewer, planet);
  await page.waitForTimeout(500);

  // It goes on from where it was
  expect((await loops(viewer, planet))[0].time).toBe(before.time);
  await scrollTo(viewer, 1400);
  await expect
    .poll(() => loopStates(viewer, planet))
    .toEqual(["running", "running"]);
  const [after] = await loops(viewer, planet);
  expect(after.time).toBeGreaterThanOrEqual(before.time);
  expect(after.time).toBeLessThan(before.time + 500);
});

test("A layer can float and spin at the same time", async ({ page }) => {
  await page.setViewportSize({ width: 1000, height: 600 });
  const viewer = await openPage(page);
  await scrollTo(viewer, 1400);

  // The spin is inside, so the layer floats always in the same direction
  await expect
    .poll(async () => (await loops(viewer, planet))[1].turned)
    .toBe(true);
  await expect
    .poll(async () => (await loops(viewer, planet))[0].y)
    .toBeLessThan(-10);
});

test("The loops stop when the tab is hidden", async ({ page }) => {
  await page.setViewportSize({ width: 1000, height: 600 });
  const viewer = await openPage(page);
  await scrollTo(viewer, 1400);
  await expect
    .poll(() => loopStates(viewer, planet))
    .toEqual(["running", "running"]);

  const setHidden = (hidden) =>
    page.evaluate((hidden) => {
      Object.defineProperty(document, "hidden", {
        configurable: true,
        value: hidden,
      });
      document.dispatchEvent(new Event("visibilitychange"));
    }, hidden);
  await setHidden(true);
  expect(await loopStates(viewer, planet)).toEqual(["paused", "paused"]);
  await setHidden(false);
  expect(await loopStates(viewer, planet)).toEqual(["running", "running"]);
});

test("With reduced motion the loops never start", async ({ page }) => {
  await page.emulateMedia({ reducedMotion: "reduce" });
  await page.setViewportSize({ width: 1000, height: 600 });
  const viewer = await openPage(page);
  await scrollTo(viewer, 1400);
  await page.waitForTimeout(500);
  expect(await loopStates(viewer, planet)).toEqual([undefined, undefined]);
});

const pieces = (viewer) =>
  layer(viewer, words).locator("[data-motion='pieces']");

test("A text can appear word by word", async ({ page }) => {
  await page.setViewportSize({ width: 1000, height: 600 });
  const viewer = await openPage(page);
  const drawn = await layer(viewer, words).evaluate((node) => node.outerHTML);
  await scrollTo(viewer, 1500);
  await expect(pieces(viewer).locator("text")).toHaveText([
    "Fewest",
    "moves",
    "(always)",
    "wins.",
  ]);
  await expect(pieces(viewer)).toHaveAttribute("aria-hidden", "true");

  const { sizes, opacities } = await pieces(viewer).evaluate((overlay) => {
    const animations = overlay.getAnimations({ subtree: true });
    animations.forEach((animation) => animation.pause());
    // Where the words end
    const opacities = [...overlay.children].map((node) =>
      Number(getComputedStyle(node).opacity),
    );
    animations.forEach((animation) => {
      animation.currentTime = 1299;
    });
    const drawn = overlay.parentNode.querySelector(".text-container");
    const sizes = [overlay, drawn].map((node) => {
      const texts = [...node.querySelectorAll("text")].map((text) =>
        text.getBoundingClientRect(),
      );
      return [
        Math.min(...texts.map(({ left }) => left)),
        Math.max(...texts.map(({ right }) => right)),
        Math.min(...texts.map(({ top }) => top)),
      ];
    });
    animations.forEach((animation) => animation.play());
    return { sizes, opacities };
  });
  // The first ones go before
  expect(opacities[0]).toBeGreaterThan(opacities[3]);
  sizes[0].forEach((value, index) =>
    expect(Math.abs(value - sizes[1][index])).toBeLessThan(1),
  );

  // And then there is nothing of them
  await expect(pieces(viewer)).toHaveCount(0);
  const text = layer(viewer, words).locator(".text-container");
  await expect(text).toHaveCSS("opacity", "1");
  await expect(text.locator("text")).toHaveText("Fewest moves (always) wins.");
  const clean = (html) => html.replaceAll(/ style="[^"]*"/g, "");
  expect(
    clean(await layer(viewer, words).evaluate((node) => node.outerHTML)),
  ).toBe(clean(drawn));
});

test("With reduced motion a text appears in one piece", async ({ page }) => {
  await page.emulateMedia({ reducedMotion: "reduce" });
  await page.setViewportSize({ width: 1000, height: 600 });
  const viewer = await openPage(page);
  await scrollTo(viewer, 1500);
  await expect.poll(() => opacity(viewer, words)).toBe(1);
  await expect(pieces(viewer)).toHaveCount(0);
});

const marquee = (viewer) =>
  layer(viewer, strip).locator("[data-motion='marquee']");

// The marquee goes at 200 px per second, and each turn is 160 px
const readMarquee = (viewer) =>
  marquee(viewer).evaluate((node) => {
    const [animation] = node.getAnimations();
    return { state: animation?.playState, time: animation?.currentTime };
  });

const openStrip = async (page) => {
  await page.setViewportSize({ width: 1000, height: 600 });
  const viewer = await openPage(page);
  await scrollTo(viewer, 1500);
  return viewer;
};

test("The layers of a marquee go around without a jump", async ({ page }) => {
  const viewer = await openStrip(page);
  await expect
    .poll(async () => (await readMarquee(viewer)).state)
    .toBe("running");
  await expect(marquee(viewer).locator("> .frame-children")).toHaveCount(3);

  // For more than two turns: where the logos are in each frame
  const result = await marquee(viewer).evaluate(async (node, logo) => {
    const board = node
      .closest(".frame-container-wrapper")
      .querySelector(".frame-background")
      .getBoundingClientRect();
    const logos = [...node.querySelectorAll(`[id='shape-${logo}']`)];
    const [animation] = node.getAnimations();
    const frames = [];
    const start = performance.now();
    while (performance.now() - start < 2000) {
      await new Promise(requestAnimationFrame);
      frames.push({
        time: animation.currentTime,
        places: logos
          .map((node) => node.getBoundingClientRect())
          .filter(({ left, right }) => right > board.left && left < board.right)
          .map(({ left }) => left),
      });
    }
    // A logo that is seen has to be near of one of the previous frame, or to
    // enter from the right side
    let jump = 0;
    for (let i = 1; i < frames.length; i++) {
      const way = ((frames[i].time - frames[i - 1].time) * 200) / 1000;
      for (const place of frames[i].places) {
        const previous = [...frames[i - 1].places, board.right];
        const nearest = Math.min(
          ...previous.map((other) => Math.abs(other - way - place)),
        );
        if (place < board.right - way) jump = Math.max(jump, nearest);
      }
    }
    const turns = Math.floor(
      frames.at(-1).time / animation.effect.getTiming().duration,
    );
    return { jump, turns, empty: frames.some((f) => !f.places.length) };
  }, logo);
  expect(result.turns).toBeGreaterThanOrEqual(2);
  expect(result.empty).toBe(false);
  expect(result.jump).toBeLessThan(1);
});

test("A marquee changes its speed under the mouse", async ({ page }) => {
  const viewer = await openStrip(page);
  await expect
    .poll(async () => (await readMarquee(viewer)).state)
    .toBe("running");

  // In a corner of the board, where there is no layer
  await hover(viewer, strip, 2, 2);
  await page.waitForTimeout(200);
  const { time } = await readMarquee(viewer);
  await page.waitForTimeout(300);
  expect((await readMarquee(viewer)).time).toBe(time);

  await leave(viewer);
  await expect
    .poll(async () => (await readMarquee(viewer)).time)
    .toBeGreaterThan(time);
});

test("The copies of a marquee work, but without the focus", async ({
  page,
}) => {
  const viewer = await openStrip(page);
  const copies = marquee(viewer).locator(
    `[aria-hidden='true'] [id='shape-${link}']`,
  );
  await expect(copies).toHaveCount(2);
  await expect(marquee(viewer).locator("[tabindex]")).toHaveCount(1);
  await expect(marquee(viewer).locator("[aria-hidden] [tabindex]")).toHaveCount(
    0,
  );

  // It goes slowly, to have time to click it
  await marquee(viewer).evaluate((node) => {
    const [animation] = node.getAnimations();
    animation.pause();
    animation.currentTime = 700;
  });
  await copies.first().locator(".fills").click();
  await expect(layer(viewer, back)).toBeVisible();
});

test("With reduced motion a marquee is only what was drawn", async ({
  page,
}) => {
  await page.emulateMedia({ reducedMotion: "reduce" });
  const viewer = await openStrip(page);
  await expect(marquee(viewer).locator("> .frame-children")).toHaveCount(1);
  await page.waitForTimeout(300);
  expect((await readMarquee(viewer)).state).toBeUndefined();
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

    // How far the scroll goes depends on the speed of the events, and it can
    // leave the button below the header
    await scrollTo(viewer, 0);
    const place = await center(viewer, button);
    await page.touchscreen.tap(place.x, place.y);
    await expect(layer(viewer, back)).toBeAttached();
  });
});

test("The exported code plays the same motions", async ({ page, context }) => {
  await context.grantPermissions(["clipboard-read", "clipboard-write"]);
  await page.setViewportSize({ width: 1000, height: 600 });
  const viewer = await openPage(page);
  await hover(viewer, card, 150, 180);
  await expect.poll(() => scale(viewer, image)).toBeCloseTo(1.5, 2);
  const preview = await scale(viewer, image);

  await viewer.showCode();
  await page.getByRole("combobox", { name: "Switch inspect tab" }).click();
  await page.getByRole("option", { name: "Code" }).click();
  await expect(page.getByRole("button", { name: "JS" })).toBeVisible();
  await page.getByRole("button", { name: "Copy all code" }).click();
  await expect
    .poll(() => page.evaluate(() => navigator.clipboard.readText()))
    .toContain("<script>");
  const code = await page.evaluate(() => navigator.clipboard.readText());

  // An empty page of any browser
  const site = await context.newPage();
  const errors = [];
  site.on("pageerror", (error) => errors.push(error.message));
  site.on("console", (message) => {
    if (message.type() === "error") errors.push(message.text());
  });
  await site.setViewportSize({ width: 1000, height: 600 });
  await site.setContent(code);

  const element = (id) => site.locator(`[class$="${id.slice(-12)}"]`).first();
  const css = (id, property) =>
    element(id).evaluate(
      (node, property) => getComputedStyle(node)[property],
      property,
    );

  // Hover
  const place = await element(card).boundingBox();
  expect(await css(title, "opacity")).toBe("0");
  await site.mouse.move(place.x + 150, place.y + 180);
  await expect
    .poll(async () => Math.abs(Number(await css(image, "scale")) - preview))
    .toBeLessThan(0.01);
  await expect.poll(() => css(title, "opacity")).toBe("1");
  await site.mouse.move(990, 590);
  await expect.poll(() => css(image, "scale")).toBe("none");

  // Loop
  const angle = await css(planet, "rotate");
  await expect.poll(() => css(planet, "rotate")).not.toBe(angle);

  // Appear
  expect(await css(late, "opacity")).toBe("0");
  await element(late).evaluate((node) => node.scrollIntoView());
  await expect.poll(() => css(late, "opacity")).toBe("1");

  // Scroll
  const go = (y) => site.evaluate((y) => window.scrollTo(0, y), y);
  const box = await element(depth).evaluate((node) => {
    const { top } = node.getBoundingClientRect();
    return top + window.scrollY;
  });
  await go(box - 500);
  const low = await css(depth, "translate");
  await go(box - 100);
  await expect.poll(() => css(depth, "translate")).not.toBe(low);

  // Marquee
  await element(strip).evaluate((node) => node.scrollIntoView());
  const logos = site.locator(`[class$="${logo.slice(-12)}"]`);
  expect(await logos.count()).toBeGreaterThan(1);
  const left = async () => (await logos.first().boundingBox()).x;
  const before = await left();
  await expect.poll(left).not.toBeCloseTo(before, 0);

  // Text
  await element(words).evaluate((node) => node.scrollIntoView());
  await expect(element(words).locator(".text-node > span")).toHaveText([
    "Fewest",
    "moves",
    "(always)",
    "wins.",
  ]);
  await expect(element(words).locator(".text-node > span")).toHaveCount(0);
  await expect(element(words)).toHaveText("Fewest moves (always) wins.");

  expect(errors).toEqual([]);

  // Without the motions everything can be seen
  await site.emulateMedia({ reducedMotion: "reduce" });
  await site.setContent(code);
  await expect.poll(() => css(late, "opacity")).toBe("1");
  await expect(logos).toHaveCount(1);
});
