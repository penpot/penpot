import { test, expect } from "@playwright/test";
import { readFile } from "node:fs/promises";
import { ViewerPage } from "../pages/ViewerPage";

const fileId = "ce100000-0000-0000-0000-000000000001";
const pageId = "ce100000-0000-0000-0000-000000000002";

const scene = "ce100000-0001-0000-0000-000000000002";
const card = "ce100000-0001-0000-0000-000000000003";
const footer = "ce100000-0001-0000-0000-000000000004";
const endCard = "ce100000-0003-0000-0000-000000000002";

const distance = 600;

const layer = (viewer, id) =>
  viewer.page.locator(
    `svg.main_ui_viewer_interactions__not-fixed [id='shape-${id}']`,
  );

// The clickable area of the interactions is bigger than the layer
const getBox = (viewer, id) =>
  layer(viewer, id).locator(".fills").first().boundingBox();

const top = async (viewer, id) => (await getBox(viewer, id)).y;

// Scroll until the scene has advanced this part of its distance
const scrollScene = async (viewer, start, part) => {
  await viewer.page.locator("#viewer-section").evaluate(
    (section, scroll) =>
      new Promise((resolve) => {
        section.scrollTop = scroll;
        requestAnimationFrame(() => requestAnimationFrame(resolve));
      }),
    start + distance * part,
  );
};

const openPage = async (page, prepare = () => {}) => {
  const viewer = new ViewerPage(page);
  await viewer.setupLoggedInUser();
  await viewer.setupFileWithScrollAnimation();
  await prepare();
  await viewer.goToViewer({ fileId, pageId });
  await expect(layer(viewer, footer)).toBeAttached();
  await expect(page.getByTestId("scroll-scene")).toBeAttached();

  // The scroll that puts the scene at the top
  const section = await page.locator("#viewer-section").boundingBox();
  const start = (await top(viewer, scene)) - section.y;
  return { viewer, start };
};

test.beforeEach(async ({ page }) => {
  await ViewerPage.init(page);
});

test("The layers of a board go back and forth with the scroll", async ({
  page,
}) => {
  const { viewer, start } = await openPage(page);

  const place = async (part) => {
    await scrollScene(viewer, start, part);
    const box = await getBox(viewer, endCard);
    const board = await page.getByTestId("scroll-scene").boundingBox();
    return [Math.round(box.x - board.x), Math.round(box.y - board.y)];
  };

  expect(await place(0)).toEqual([20, 20]);
  expect(await place(0.5)).toEqual([140, 90]);
  expect(await place(1)).toEqual([260, 160]);
  expect(await place(0.5)).toEqual([140, 90]);
  expect(await place(0)).toEqual([20, 20]);
});

test("A pinned board stays still until the animation ends", async ({
  page,
}) => {
  const { viewer, start } = await openPage(page);
  const board = page.getByTestId("scroll-scene");

  await scrollScene(viewer, start, 0);
  const still = (await board.boundingBox()).y;
  const footerTop = await top(viewer, footer);

  await scrollScene(viewer, start, 0.5);
  expect((await board.boundingBox()).y).toBeCloseTo(still, 0);
  expect(await top(viewer, scene)).toBeCloseTo(still, 0);
  // The rest of the page keeps moving
  expect(await top(viewer, footer)).toBeCloseTo(footerTop - distance / 2, 0);

  await scrollScene(viewer, start, 1.25);
  expect((await board.boundingBox()).y).toBeCloseTo(still - distance / 4, 0);
});

test("The destination gets the clicks only when it arrives", async ({
  page,
}) => {
  const { viewer, start } = await openPage(page);
  const board = page.getByTestId("scroll-scene");

  await scrollScene(viewer, start, 0.5);
  await expect(board).toHaveAttribute("inert", "");
  await scrollScene(viewer, start, 1);
  await expect(board).not.toHaveAttribute("inert", "");
  await scrollScene(viewer, start, 0.2);
  await expect(board).toHaveAttribute("inert", "");
});

test("The layers of a pinned board move with its animation", async ({
  page,
}) => {
  // The same file, with a scroll motion in the card of the scene
  const addMotion = async () => {
    const path = new URL(
      "../../data/viewer/get-file-fragment-scroll-animation.json",
      import.meta.url,
    );
    const fragment = JSON.parse(await readFile(path, "utf8"));
    const shape = fragment["~:data"]["~:objects"][`~u${card}`]["~#shape"];
    shape["~:motions"] = [
      {
        "~:id": "~uce100000-0009-0000-0000-000000000001",
        "~:trigger": "~:scroll",
        "~:duration": 0,
        "~:delay": 0,
        "~:easing": "~:linear",
        "~:origin": "~:center",
        "~:targets": [
          {
            "~:shape": `~u${card}`,
            "~:steps": [{ "~:at": 0 }, { "~:at": 1, "~:rotate": 90 }],
          },
        ],
      },
    ];
    await page.route(/get-file-fragment\?/, (route) =>
      route.fulfill({
        status: 200,
        contentType: "application/transit+json",
        body: JSON.stringify(fragment),
      }),
    );
  };
  const { viewer, start } = await openPage(page, addMotion);

  const angle = async (part) => {
    await scrollScene(viewer, start, part);
    return layer(viewer, card)
      .locator("> [data-motion='scroll']")
      .evaluate((node) => {
        const matrix = new DOMMatrix(getComputedStyle(node).transform);
        return Math.round((Math.atan2(matrix.b, matrix.a) * 180) / Math.PI);
      });
  };
  expect(await angle(0)).toBe(0);
  expect(await angle(0.5)).toBe(45);
  expect(await angle(1)).toBe(90);
});
