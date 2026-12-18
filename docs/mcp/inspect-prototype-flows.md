---
title: Inspect prototype flows with Penpot MCP
order: 5
desc: Identify prototype targets across connected files and verify pointer interactions in the Penpot viewer.
---
# Inspect prototype flows with Penpot MCP

Use the connected editor session to check which file, page and shape owns each interaction. Then run the same path in the native viewer to verify what a pointer can reach. The inspection uses the Plugin API's current editor state. Save the fixture before comparing it with the viewer.

## Set up a small prototype

1. In a disposable file named `Checkout`, create one page with boards named `Start`, `Details` and `Help`. Start a flow called `Checkout` on `Start`.
2. On `Start`, put a `View details` label over a decorative button background. Place a rectangle named `Details hotspot` in front of both. Make it larger than the label and keep its fill at 1% opacity so you can still see the label. Set the rectangle’s click action to navigate to `Details`.
3. Give another `Start` hotspot an open-overlay action targeting `Help`. Put a `Close` hotspot on `Help` with a close-overlay action.
4. Create a second file, `Checkout review`, with a copy of `Details`. In the first file, add a separate `Review copy` hotspot with an open-URL action pointing to the second file's viewer at `Details`.

## Inspect the connected session

Open the two files in separate connected editor sessions. Use `high_level_overview` to load the MCP guidance. Copy the first session ID from Penpot's MCP connection controls and pass it as `sessionId` to `execute_code`.

Select `Details hotspot` in the editor and run `return penpot.selection.map(({ id, name }) => ({ id, name }));` as the `code` value to get its ID. Get the file and page IDs from the editor URL. Replace the three placeholders below, then execute this code in the same session.

```js
const expectedFileId = "<file ID>";
const expectedPageId = "<page ID>";
const hotspotId = "<hotspot ID>";

const file = penpot.currentFile;
const page = penpot.currentPage;
if (file?.id !== expectedFileId || page?.id !== expectedPageId) {
    throw new Error("Switch the selected MCP session to the expected file and page.");
}

const hotspot = page.getShapeById(hotspotId);
if (!hotspot) {
    throw new Error("The requested hotspot is missing from this page.");
}

return {
    fileId: file.id,
    pageId: page.id,
    shapeId: hotspot.id,
    flows: page.flows.map((flow) => ({
        name: flow.name,
        startBoardId: flow.startingBoard?.id ?? null,
    })),
    interactions: hotspot.interactions.map(({ trigger, delay, action }) => ({
        trigger,
        action: action.type,
        delayMs: trigger === "after-delay" ? delay : null,
        destinationBoardId: "destination" in action ? action.destination?.id ?? null : null,
        url: action.type === "open-url" ? action.url : null,
    })),
};
```

Expect the `Checkout` flow to start at `Start` and the selected hotspot to have a `click` action targeting `Details` in `Checkout`. Run the same snippet for the overlay and review hotspots by swapping the shape ID. Retain the file and page IDs with every result so identically named boards in different files remain distinguishable. Use the second session with the first file's expected IDs to verify that the guard rejects a mismatched session.

## Check the viewer

| Step | Pointer action | Expected viewer state |
| --- | --- | --- |
| 1 | Open the `Checkout` flow. | `Start` is the current board. |
| 2 | Click inside the edge of `Details hotspot`, outside the label's glyphs. | `Details` in `Checkout` is the current board. |
| 3 | Return to `Start`, then click the help hotspot. | `Help` opens over `Start`. |
| 4 | Click `Close` in the overlay. | `Start` remains visible and the overlay is gone. |
| 5 | Click `Review copy`. | A new tab opens on `Details` in `Checkout review`. |

When a step fails, record the expected board, actual viewer location and a screenshot of the fixture. A missing interaction in the inspection points to its definition. A correct definition with a failed edge click calls for checking hotspot bounds and stacking order in the editor.

[Multi-file MCP sessions](/mcp/#working-with-multiple-files) · [Plugin API types](https://github.com/penpot/penpot/blob/a290dbcee6d327fbc6f5afd2da01c287df8a6baa/plugins/libs/plugin-types/index.d.ts) · [Penpot prototyping guide](/user-guide/prototyping-testing/prototyping/)
