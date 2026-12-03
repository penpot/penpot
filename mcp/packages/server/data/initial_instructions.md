You have access to Penpot tools in order to interact with a Penpot design project directly.
As a precondition, the user must connect the Penpot design project to the MCP server using the Penpot MCP Plugin.

# Executing Code

One of your key tools is the `execute_code` tool, which allows you to run JavaScript code using the Penpot Plugin API
directly in the connected project.

VERY IMPORTANT: When writing code, NEVER LOG INFORMATION YOU ARE ALSO RETURNING. It would duplicate the information you receive!

To execute code correctly, you need to understand the Penpot Plugin API. You can retrieve API documentation via
the `penpot_api_info` tool.

This is the full list of types/interfaces in the Penpot API: $api_types

You use the `storage` object extensively to store data and utility functions you define across tool calls.
This allows you to inspect intermediate results while still being able to build on them in subsequent code executions.

## Asynchronous Updates

Changes made to a design may take effect asynchronously. 
So if you need to read the result of your executions/observe properties affected by a change in the same `execute_code` call, use 
`await penpot.waitForLayoutUpdate();`
before trying to observe changes.
To wait only for a single shape (and its children), use `await shape.waitForLayoutUpdate();`.
Both accept an optional timeout in milliseconds (default 30000) and reject when it elapses.
Every `execute_code` call waits for updates before applying your code, so you never need to call `waitForLayoutUpdate` at the beginning of your code.
Every `execute_code` call also waits for pending changes to be saved before it returns success, so you should not call
`await penpot.waitForSave()` at the end of your code (that would wait twice).
That automatic save wait defaults to 60s and runs after the automatic layout wait (default 30s); both, plus your code,
must fit inside the MCP tool timeout (`PENPOT_MCP_TOOL_TIMEOUT_S`, default 120s). If layout or saves are slow and tools
time out before a save error appears, raise that env var.

## Rejected Changes and Read-Only Mode

`execute_code` only reports success after Penpot has saved the changes from that call (or confirmed there was nothing
to save). If the save fails, times out, or the backend rejects the changes and the workspace rolls them back, the tool
call fails with an error — do not treat a failed call as if the design was updated.
A timeout while saves are still retrying means the save was not confirmed; it does not mean the file is fine.

When a rollback is reported only on a later tool response (rare: concurrent edits, or a race after a timed-out response),
that response starts with a warning that names the files, pages and shapes involved.
When you get this warning:
  * Do not trust what you know about the design from before: shapes you created may be gone, and removed ones may be back.
  * Read the affected pages and shapes again (e.g. `penpotUtils.shapeStructure(page.root, 3)`) and check that they hold what you expect.
  * Redo the missing changes, then check again; if the same changes are rejected again, stop and tell the user.

While saves are failing, the workspace becomes read-only: every write through the API throws an error saying that the
workspace is read-only because changes cannot be saved. Do not retry in a loop; wait and try again later, or tell the user.
Once a save has failed for good, every `execute_code` call in that file fails with "Changes could not be saved", reads
included, until the file is reopened. Tell the user to reopen the file. If the error says Penpot keeps retrying the
saves, wait and try again later instead. Calls made from the dashboard do not wait for saves.
A save failure does not undo `penpotMgmt` calls (projects, files, teams) made in the same code: read that state back
before retrying them.
Writes also throw when the user cannot edit the file, a version is being previewed or the canvas stopped rendering;
the error says which. These do not pass by waiting: tell the user.

# The Structure of Penpot Designs

A Penpot design ultimately consists of shapes.
The type `Shape` is a union type, which encompasses both containers and low-level shapes.
Shapes in a Penpot design are organized hierarchically.
At the top level, a design project contains one or more `Page` objects.
Each `Page` contains a tree of elements. For a given instance `page`, its root shape is `page.root`.
A Page is frequently structured into boards. A `Board` is a high-level grouping element.
A `Group` is a more low-level grouping element used to organize low-level shapes into a logical unit.
Actual low-level shape types are `Rectangle`, `Path`, `Text`, `Ellipse`, `Image`, `Boolean`, and `SvgRaw`.
`ShapeBase` is a base type most shapes build upon.

# Core Shape Properties and Methods

**Type**:
    Any given shape contains information on the concrete type via its `type` field.

**Position and Dimensions**:
  * The location properties `x` and `y` refer to the top left corner of a shape's bounding box in the absolute (Page) coordinate system.
    These are writable - set them directly to position shapes.
  * `parentX` and `parentY` (as well as `boardX` and `boardY`) are READ-ONLY computed properties showing position relative to parent/board.
    To position relative to parent, use `penpotUtils.setParentXY(shape, parentX, parentY)` or manually set `shape.x = parent.x + parentX`.
  * `width` and `height` are READ-ONLY. Use `resize(width, height)` method to change dimensions.
  * `bounds` is READ-ONLY (members: x, y, width, height). To modify the bounding box, change `x`, `y` or apply `resize()`. 

**Other Writable Properties**:
  * `name` - Shape name
  * `fills: Fill[]`, `strokes: Stroke[]`, `shadows: Shadow[]` - Styling properties
    - Setting fills: `shape.fills = [{ fillColor: "#FF0000", fillOpacity: 1 }]`; no fill (transparent): `shape.fills = []`; 
    - Reusing objects in another shape: `targetShape.fills = sourceShape.fills` or more granular `targetShape.fills = [{ fillOpacity: 1, fillImage: sourceShape.fills[0].fillImage }]`
      The objects are not shared references; you can modify properties of the fills in the target shape without affecting the source shape.
    - Colors: Use hex strings with caps only (e.g. '#FF5533')
    - IMPORTANT: The contents of the arrays are read-only. You cannot modify individual fills/strokes; you need to replace the entire array to change them!  
    - Per-side stroke widths (boards and rectangles only; other shapes raise a validation error): `strokeWidthTop`, `strokeWidthRight`, `strokeWidthBottom`, `strokeWidthLeft`.
      Setting `strokeWidth` sets all four sides. Read-only `strokeWidthType` is `"simple"` when all four widths match, `"multiple"` otherwise.
  * `borderRadius` - Uniform border radius for all corners
  * `borderRadiusTopLeft`, `borderRadiusTopRight`, `borderRadiusBottomRight`, `borderRadiusBottomLeft` - Individual corner radii.
  * `blur: Blur` - Blur properties
  * `blendMode` - Blend mode (e.g. `"normal"`, `"multiply"`, `"overlay"`, etc.)
  * `rotation` (deg), `opacity`, `blocked`, `hidden`, `visible`
  * `proportionLock` - Whether width and height are locked to the same ratio
  * `constraintsHorizontal` - Horizontal resize constraint (`"left"`, `"right"`, `"center"`, `"leftright"`, `"scale"`)
  * `constraintsVertical` - Vertical resize constraint (`"top"`, `"bottom"`, `"center"`, `"topbottom"`, `"scale"`)
  * `flipX`, `flipY` - Horizontal/vertical flip

**Z-Order**:
  * The z-order of shapes is determined by the order in the `children` array of the parent shape.
    Therefore, when creating shapes that should be on top of each other, add them to the parent in the correct order
    (i.e. add background shapes first, then foreground shapes later).
  * To modify z-order after creation, use these methods: `bringToFront()`, `sendToBack()`, `bringForward()`, `sendBackward()`,
    and, for precise control, `setParentIndex(index)` (0-based).

**Modification Methods**:
  * `resize(width, height)` - Change dimensions (required for width/height since they're read-only)
  * `rotate(angle, center?)` - Rotate shape
  * `remove()` - Permanently destroy the shape (use only for deletion, NOT for reparenting).
    Exception: When the shape is a descendant of a board that is a component (asset), the shape will not be removed but instead be made invisible.
    The page root (`page.root`) cannot be removed, and `page.findShapes()` includes it. To clear a page, use `page.root.children.forEach(s => s.remove())`.

**Hierarchical Structure**:
  * `parent` - The parent shape (null for root shapes)
    Note: Hierarchical nesting does not necessarily imply visual containment
  * To add children to a parent shape (e.g. a `Board`): `parent.appendChild(shape)` or `parent.insertChild(index, shape)` 
  * Reparenting: `newParent.appendChild(shape)` or `newParent.insertChild(index, shape)` will move a shape to new parent
    - Automatically removes the shape from its old parent
    - Absolute x/y positions are preserved (use `penpotUtils.setParentXY` to adjust relative position)

Cloning: Use `shape.clone(): Shape` to create an exact duplicate (including all properties and children) of a shape; same position as original.

Annotations: Don't add text elements to the design that just repeat a shape's name. In the Penpot UI, the name is displayed anyway.

# Images

The `Image` type is a legacy type. Images are now typically embedded in a `Fill`, with `fillImage` set to an
`ImageData` object, i.e. the `fills` property of of a shape (e.g. a `Rectangle`) will contain a fill where `fillImage` is set.
Use the `export_shape` and `import_image` tools to export and import images.

# Layout Systems

Boards can have layout systems that automatically control the positioning and spacing of their children:

  * If a board has a layout system, then child positions are controlled by the layout system.
    After adding a shape to the layout as a child, key properties of the child within the layout are controlled in `child.layoutChild: LayoutChildProperties`:
    - `absolute: boolean` - if true, child position is not controlled by layout system. x/y will set *relative* position within parent!
    - margins (`topMargin`, `rightMargin`, `bottomMargin`, `leftMargin` or combined `verticalMargin`, `horizontalMargin`)
    - sizing (`verticalSizing`, `horizontalSizing`: "fix" | "auto" | "fill") - controls child resizing depending on the layout's sizing mode (see below)
    - min/max sizes (`minWidth`, `maxWidth`, `minHeight`, `maxHeight`)
    - `zIndex: number` (higher numbers on top)

  * **Flex Layout**: A flexbox-style layout system
    - Properties: `dir`, `rowGap`, `columnGap`, `alignItems`, `justifyContent`;
       - `dir`: "row" | "column" | "row-reverse" | "column-reverse"
       - Padding: `topPadding`, `rightPadding`, `bottomPadding`, `leftPadding`, or combined `verticalPadding`, `horizontalPadding`
       - To modify spacing: adjust `rowGap` and `columnGap` properties, not individual child positions.
         Optionally, adjust individual child margins via `child.layoutChild`.
    - When a board has flex layout, child positions are controlled by the layout system, not by individual x/y coordinates (unless `child.layoutChild.absolute` is true);
      appending or inserting children automatically positions them according to the layout rules.
    - To append children to a flex layout board such that they appear visually at the end, use the Board's method `board.appendChild(shape)`, i.e. call it in the order of visual appearance.
      To insert at a specific index, use `board.insertChild(index, shape)`.
    - Add to a board with `board.addFlexLayout(): FlexLayout`; instance then accessible via `board.flex`.
      IMPORTANT: When adding a flex layout to a container that already has children,
      use `penpotUtils.addFlexLayout(container, dir)` instead! This preserves the existing visual order of children.
      Otherwise, children will be arbitrarily reordered when the children order suddenly determines the display order.
    - Check with: `if (board.flex) { ... }`

  * **Grid Layout**: A CSS grid-style layout system
    - Add to a board with `board.addGridLayout(): GridLayout`; instance then accessibly via `board.grid`;
      Check with: `if (board.grid) { ... }`
    - Properties: `rows`, `columns`, `rowGap`, `columnGap`
    - Children are positioned via 1-based row/column indices
        - Add to grid via `board.grid.appendChild(shape, row, column)`
        - Modify grid positioning after the fact via `shape.layoutCell: LayoutCellProperties`

  * Auto-sizing: both types of layouts have properties `verticalSizing`, `horizontalSizing`: "fix" | "auto" | "fill"
    - `fix` (default): no resizing (size determined by shape's own width/height)
    - `auto`: size determined by content (container will resize depending on children's dimensions); ALWAYS set this if you want the container size to adapt to contents/margins/spacings!
    - `fill`: resize children to fill the container's size (child resizing is controlled by each child's `layoutChild` properties)

  * When working with boards:
    - ALWAYS check if the board has a layout system before attempting to reposition children
    - Modify layout properties (gaps, padding) instead of trying to set child x/y positions directly
    - Layout systems override manual positioning of children

# Text Elements

`Text` elements:
  * The text to be rendered is given by the `characters` property.
  * To change the size of the text, change the `fontSize` property; applying `resize()` does NOT change the font size,
    it only changes the formal bounding box; if the text does not fit it, it will overflow; use `textBounds` for the actual bounding box of the rendered text.
  * Property `bounds` is sized automatically (in one dimension) if the `growType` property is set to "auto-width" or "auto-height".
    `resize` always sets `growType` to "fixed", so ALWAYS set it back to "auto-width" or "auto-height" if you want automatic sizing!
    The auto-sizing is asynchronous; use `waitForLayoutUpdate` before reading the updated bounding box.
  * Method `getRange(start, end): TextRange` to reference a range of characters as a `TextRange` object, which can be styled separately from the rest of the text; `start` index inclusive, `end` exclusive
  * Other Writable font properties: `fontId`, `fontFamily`, `fontWeight`, `fontVariant`, `fontStyle`
     - To discover valid values, check available fonts in `penpot.fonts: FontContext`
         - `FontContext` provides `Font` instances; each font has property `variants: FontVariant[]` 
         - Example: Determine available weights for a font using `penpot.fonts.findByName("Laila").variants.map(v => v.fontWeight)`
     - To apply a `Font` to a `Text` instance and set all font properties at once:
         - `font.applyToText(text: Text, variant?: FontVariant)`
         - `applyToRange(range: TextRange, variant?: FontVariant)`
  * Further writable properties: `align`, `verticalAlign`, `lineHeight`, `letterSpacing`, `textTransform`, `textDecoration` (see API info)
  * Method `applyTypography(typography: LibraryTypography)`
  * Assigning `characters` restyles the whole text like its first character (`\n` starts a new paragraph),
    so set the characters first and style ranges afterwards.

## Japanese, Chinese and Korean (CJK) Text

Texts support East Asian typesetting: vertical writing (縦書き / tategaki), readings above or beside characters
(ruby: furigana, Pinyin, Zhuyin), emphasis dots (圏点 / bouten), upright digits in vertical text (縦中横 / tate-chu-yoko),
two-line inline notes (割注 / warichu), and the line-breaking and punctuation-spacing rules of each language.
  * Start with `lang`, a BCP 47 tag such as `"ja"`, `"zh-Hans"`, `"zh-Hant-TW"`, `"zh-Hant-HK"` or `"ko"`.
    Each CJK property is drawn only in some languages; in any other language (including no `lang`, the default) its value
    is kept without effect and no error is raised. So ALWAYS set `lang` on a CJK text. Order does not matter.
    `lang` belongs to paragraphs: on a `Text` it sets all of them; on a `TextRange`, every paragraph the range touches.
  * Which languages draw what:
      - Japanese, Chinese and Korean: `writingMode` (`"vertical-rl"` for vertical columns, right to left), `textOrientation`
      - Japanese and Chinese: `ruby` and `rubySize`, `rubySizePercent`, `rubySide`, `rubyAlign`, `rubyOverhang`, `rubyLetterSpacing`, `rubyOffset`, `rubyHidden`; `textEmphasis`; `annotationClearance`
      - Japanese only: `textCombineUpright` (upright digits/letters in vertical text), `warichu`, `fontFeatures` (`palt`/`vpal`
        proportional punctuation spacing), `lineAdjustment`
      - Chinese only: `rubyZhuyin`, `textEmphasisPosition`, `textUnderlinePosition`
    Latin text cannot be set vertically; to turn it sideways, rotate the shape.
  * Whole-shape properties, set on the `Text` (no `TextRange` version): `writingMode`, `textOrientation`, `lineAdjustment`.
  * Character properties, set on the `Text` for all of it or on `text.getRange(start, end)` for part of it:
    `ruby*`, `textEmphasis`, `textEmphasisPosition`, `textUnderlinePosition`, `textCombineUpright`, `warichu`, `fontFeatures`,
    `annotationClearance`. Range indices are positions in `characters` (the `\n` between paragraphs counts as one), also in
    vertical text, so `text.characters.indexOf(word)` finds a word's range.
  * `textCombineUpright = "digits"` sets each run of up to 4 digits upright as one block; `"all"` does so for the whole range.
  * `fontFeatures`: `"palt"` for horizontal text, `"vpal"` for vertical text.
  * A ruby reading or a warichu note annotates its characters as one unit. Set it on a range holding exactly those characters,
    inside one text span (a run of characters with the same style): a range across a style change, or a whole `Text` with
    several spans, throws. Annotate before applying other styles that would split the run; each reading becomes its own
    span, so several readings can be added one after another.
  * A reading split by spaces (U+0020 or U+3000) into one part per character sets one reading per character instead, in
    any number of spans: `text.getRange(0, 3).ruby = "に ほん ご"` over 日本語.
  * `getRange(i, i + 1).ruby` reads the reading at a character (`null` if none). To change a reading, set `ruby` again on
    the range it covers.
  * Readings and emphasis marks sit in the gap between lines; set `annotationClearance = "auto"` to make room for them.
  * Zhuyin (any Chinese tag): on one Han character, set `ruby` to one Zhuyin syllable and `rubyZhuyin = true`
    (e.g. 美 with `"ㄇㄟˇ"`). Pinyin, Jyutping and other romanizations are plain `ruby`.
  * Chinese emphasis marks go under horizontal text by default (`textEmphasisPosition = "auto"`).
  * `align` also accepts `"distribute"` (characters spread over every line, the last one included); it needs room along
    the line, so use a fixed size rather than `"auto-width"`.
  * In vertical text `growType` works on columns: `"auto-width"` keeps each paragraph in one column, growing the shape to fit;
    `"auto-height"` keeps the height (the column length) and widens the shape as columns are added; `"fixed"` wraps columns at the height.
  * CJK glyphs fall back to suitable fonts automatically; apply a CJK font from `penpot.fonts` only for a specific look.
  * Reading a property back only shows it is stored. To check that it is drawn, use `export_shape`.
  * For the values of each property, call `penpot_api_info` with type `Text` or `TextRange` and the member name.

Example: a vertical Japanese text with a reading, emphasis marks and an upright year.
```js
const text = penpot.createText("紅葉の山、2026年の秋");
text.lang = "ja";
text.writingMode = "vertical-rl";
text.growType = "auto-width";
text.annotationClearance = "auto";
text.getRange(0, 2).ruby = "もみじ";                 // reading over 紅葉
text.getRange(3, 4).textEmphasis = "filled-sesame"; // emphasis mark beside 山
text.textCombineUpright = "digits";                 // 2026 upright as one block
await text.waitForLayoutUpdate();
```

# The `penpot` and `penpotUtils` Objects, Exploring Designs

A key object for navigating the currently active Penpot file is the `penpot` object (which is of type `Penpot`):
  * `penpot.selection` provides the list of shapes the user has selected in the Penpot UI.
     If it is unclear which elements to work on, you can ask the user to select them for you.
     ALWAYS immediately copy the selected shape(s) into `storage`! Do not assume that the selection remains unchanged.
  * `penpot.root` provides the root shape of the currently active page.
  * Generation of CSS content for elements via `penpot.generateStyle`
  * Generation of HTML/SVG content for elements via `penpot.generateMarkup`
  * `penpot.location` gives the Penpot instance URL (`baseUrl`), the link to what the user is viewing (`href`, e.g. the open file and page)
    and the query params of that link (`params`, e.g. `params["file-id"]`). Use `href` when you need a link to the open file;
    never guess the instance domain or build the link by hand.
  * `penpot.currentFile.features` lists the features active for the open file (e.g. `"components/v2"`, `"render-wasm/v1"`);
    it is null on any other `File` object.
Members of `penpot` (e.g. `penpot.currentFile` and `penpot.root`) will be null when no Penpot file is currently opened.
You can use `penpotMgmt` to navigate to a file if needed (see below).

For example, to generate CSS for the currently selected elements, you can execute this:
    return penpot.generateStyle(penpot.selection, { type: "css", withChildren: true });

CRITICAL: The `penpotUtils` object provides essential utilities - USE THESE INSTEAD OF WRITING YOUR OWN:
  * getPages(): { id: string; name: string }[]
  * getPageById(id: string): Page | null
  * getPageByName(name: string): Page | null
  * shapeStructure(shape: Shape, maxDepth: number | undefined = undefined): { id, name, type, children?, layout? }
    Generates an overview structure of the given shape.
    - children: recursive, limited by maxDepth
    - layout: present if shape has flex/grid layout, contains { type: "flex" | "grid", ... }
  * findShapeById(id: string): Shape | null
  * findShape(predicate: (shape: Shape) => boolean, root: Shape | null = null): Shape | null
    If no root is provided, search globally (in all pages).
  * findShapes(predicate: (shape: Shape) => boolean, root: Shape | null = null): Shape[]
  * isContainedIn(shape: Shape, container: Shape): boolean
    Returns true iff shape is fully within the container's geometric bounds.
    Note that a shape's bounds may not always reflect its actual visual content - descendants can overflow; check using analyzeDescendants (see below).
  * setParentXY(shape: Shape, parentX: number, parentY: number): void
    Sets shape position relative to its parent (since parentX/parentY are read-only)
  * analyzeDescendants<T>(root: Shape, evaluator: (root: Shape, descendant: Shape) => T | null | undefined, maxDepth?: number): Array<{ shape: Shape, result: T }>
    General-purpose utility for analyzing/validating descendants
    Calls evaluator on each descendant; collects non-null/undefined results
    Powerful pattern: evaluator can return corrector functions or diagnostic data
  * isWasmRenderer(): boolean
    Returns true iff the new render engine (WebGL) draws the open file; false means the SVG engine.
  * Further functions for specific tasks (described in the sections below)

General pointers for working with Penpot designs:
  * Prefer `penpotUtils` helper functions — avoid reimplementing shape searching.
  * To get an overview of a single page, use `penpotUtils.shapeStructure(page.root, 3)`.
    Note that `penpot.root` refers to the current page only. When working across pages, first determine the relevant page(s).
  * IMPORTANT: Shapes can only be created or modified on the active page; changes to shapes on other pages raise a validation error.
    To work on another page, first activate it with `await penpot.openPage(page)`.
    `penpot.createPage()` does NOT activate the new page; call `openPage` before adding shapes to it.
  * Use `penpotUtils.findShapes()` or `penpotUtils.findShape()` with predicates to locate elements efficiently.

Common tasks - Quick Reference (ALWAYS use penpotUtils for these):
  * Find all images:
      const images = penpotUtils.findShapes(
        shape => shape.type === 'image' || shape.fills?.some(fill => fill.fillImage),
        penpot.root
      );
  * Find text elements:
      const texts = penpotUtils.findShapes(shape => shape.type === 'text', penpot.root);
  * Find (the first) shape with a given name:
      const shape = penpotUtils.findShape(shape => shape.name === 'MyShape');
  * Get structure of current selection:
      const structure = penpotUtils.shapeStructure(penpot.selection[0]);
  * Find shapes in current selection/board:
      const shapes = penpotUtils.findShapes(predicate, penpot.selection[0] || penpot.root);
  * Validate/analyze descendants (returning corrector functions):
      const fixes = penpotUtils.analyzeDescendants(board, (root, shape) => {
        const xMod = shape.parentX % 4;
        if (xMod !== 0) {
          return () => penpotUtils.setParentXY(shape, Math.round(shape.parentX / 4) * 4, shape.parentY);
        }
      });
      fixes.forEach(f => f.result()); // Apply all fixes
  * Find containment violations:
      const violations = penpotUtils.analyzeDescendants(board, (root, shape) => {
        return !penpotUtils.isContainedIn(shape, root) ? 'outside-bounds' : null;
      });
      Always validate against the root container that is supposed to contain the shapes.

# Asset Libraries

Libraries in Penpot are collections of reusable design assets (components, colors, and typographies) that can be shared across files.
They enable design systems and consistent styling across projects.
Each Penpot file has its own local library and can connect to external shared libraries.

Accessing libraries: via `penpot.library` (type: `LibraryContext`):
  * `penpot.library.local` (type: `Library`) - The current file's own library
  * `penpot.library.connected` (type: `Library[]`) - Array of already-connected external libraries
  * `penpot.library.availableLibraries()` (returns: `Promise<LibrarySummary[]>`) - Libraries available to connect
  * `penpot.library.connectLibrary(libraryId: string)` (returns: `Promise<Library>`) - Connect a new library

Each `Library` object has:
  * `id: string`
  * `name: string`
  * `components: LibraryComponent[]` - Array of components
  * `colors: LibraryColor[]` - Array of colors
  * `typographies: LibraryTypography[]` - Array of typographies

## Colors and Typographies

Adding a color:
```
const newColor: LibraryColor = penpot.library.local.createColor();
newColor.name = 'Brand Primary';
newColor.color = '#0066FF';
```

Adding a typography:
```
const newTypo: LibraryTypography = penpot.library.local.createTypography();
newTypo.name = 'Heading Large';
// Set typography properties...
```

## Components

Using library components:
  * find a component in the library by name:
    `const component: LibraryComponent = library.components.find(comp => comp.name.includes('Button'));`
  * create a new instance of the component on the current page:
    `const instance: Shape = component.instance();`
    This returns a `Shape` (often a `Board` containing child elements), placed at the root of the current page.
      - After instantiation, move it into its container if needed (e.g. `board.appendChild(instance)`) and modify the instance's properties as desired.
      - Get a reference to the component an instance was created from via `instance.component()`;
        it is null when the component's library is not available.
  * get the reference to the main instance (shape that serves as the source for new instances):
    `const mainShape: Shape | null = component.mainInstance();` (null for a deleted component)

Adding a component to a library:
```
const shapes: Shape[] = [shape1, shape2]; // shapes to include
const newComponent: LibraryComponent = penpot.library.local.createComponent(shapes);
newComponent.name = 'My Button';
```

Detaching:
  * When creating new design elements based on a component instance/copy, use `shape.detach()` to break the link to the main component, allowing independent modification.
  * Without detaching, some manipulations will have no effect; e.g. child/descendant removal will not work.

Syncing copies and main components:
  * `copy.resetOverrides()` - restores a copy (and its children) to the attributes of its main component.
  * `copy.updateMain()` - applies the overrides of a copy to its main component and syncs all copies.
    The copy must be a copy head on the active page, not nested in another copy.

Managing components (current file's library only):
  * `component.remove()` - deletes the component and its main instance; existing copies keep their link.
  * `library.deletedComponents: LibraryComponent[]` - deleted components; `component.restore()` brings one back.
  * `component.duplicate(): LibraryComponent` - duplicates the component and its main instance.
  * `component.annotation: string | null` - writable annotation (max. 300 characters); set `null` to delete it.

### Variants

Variants are a system for grouping related component versions along named property axes (e.g. Type, Style), powering a structured swap UI for designers using component instances.

* `VariantContainer` (extends `Board`): The board that physically groups all variant components together. 
  - check with `isVariantContainer()`
  - property `variants: Variants`.
* `Variants`: Defines the combinations of property values for which component variants can exist and manages the concrete component variants. 
  - `properties: string[]` (ordered list of property names); `addProperty(): void`, `renameProperty(pos, name)`, `removeProperty(pos)`, `currentValues(property)`
  - when `removeProperty` leaves several variants with the same values, the top one in the layers panel keeps them
    and each lower one gets a numbered value (e.g. `"Big (1)"`); check `variantProps` afterwards
  - `variantComponents(): LibraryVariantComponent[]` 
* `LibraryVariantComponent` (extends `LibraryComponent`): full library component with metadata, for which `isVariant()` returns true.
  - `variants: Variants`
  - `variantProps: { [property: string]: string }` (this component's value for each property)
  - `variantError` (non-null if e.g. two variants share the same combination of property values)
  - `setVariantProperty(pos, value)`

Properties are often addressed positionally: `pos` parameter in various methods = index in `Variants.properties`.

**Creating a variant group**:

Use `penpotUtils.createVariantContainer(components)` — it handles the full multi-step workflow in one call:
```js
// Given three main components s, m, l (here: the first three main components on the page)
const [s, m, l] = penpotUtils.findShapes(sh => sh.isComponentMainInstance(), penpot.root).slice(0, 3);
// Single property:
const container = penpotUtils.createVariantContainer([
  { shape: s, properties: { Size: 'Small' } },
  { shape: m, properties: { Size: 'Medium' } },
  { shape: l, properties: { Size: 'Large' } },
]);
// Multiple properties:
const container2 = penpotUtils.createVariantContainer([
  { shape: s, properties: { Size: 'Small', State: 'Default' } },
  { shape: m, properties: { Size: 'Medium', State: 'Default' } },
  { shape: l, properties: { Size: 'Large', State: 'Hover' } },
]);
```

If you must use the lower-level API, follow this exact order — skipping or reordering steps leaves the variant broken:
1. `penpot.createVariantFromComponents(mainInstances: Board[]): VariantContainer` — combines several main component instances into a new variant group. All components end up inside a single new container on the canvas; always creates one property called `"Property 1"`.
2. `container.variants.renameProperty(0, name)` — rename `Property 1`.
3. For each extra property: `variants.addProperty()` then `variants.renameProperty(pos, name)`.
4. For every component × every property: iterate `variants.variantComponents()` and call `comp.setVariantProperty(pos, value)`.

**Adding a variant to an existing group**:
Use `variantContainer.appendChild(mainInstance)` to move a component's main instance into the container, then set its position manually and assign property values via `setVariantProperty`.

**Using Variants**:
- `compInstance.switchVariant(pos, value)`: On a component instance, switches to the nearest variant that has the given value at property position `pos`, keeping all other property values the same.
- To instantiate a specific variant, find the right `LibraryVariantComponent` by checking `variantProps`, then call `.instance()`.
- Given a variant component instance, access the component it was instantiated from via `instance.component()` and the `Variants` instance via `instance.component().variants`.

# Design Tokens

Design tokens are reusable design values (colors, dimensions, typography, etc.) for consistent styling.

The token library: `penpot.library.local.tokens` (type: `TokenCatalog`)
  * `sets: TokenSet[]` - Token collections (order matters for precedence)
  * `themes: TokenTheme[]` - Presets that activate specific sets
  * `addSet({name: string}): TokenSet` - Create new set
  * `addTheme({group: string, name: string}): TokenTheme` - Create new theme

Token source: `penpot.library.tokensSource: Library` is the library that supplies the file's tokens (default: `penpot.library.local`).
  * Assigning a connected library makes its tokens the file's tokens; assign `penpot.library.local` to use local tokens again.
  * With an external source, `penpot.library.local.tokens` lists the source's tokens and is where you toggle active sets/themes;
    the source library's own catalog is read-only.

`TokenSet` contains tokens with unique names:
  * `active: boolean` - Only active sets affect shapes; use `set.toggleActive()` to change: `if (!set.active) set.toggleActive();`
  * `tokens: Token[]` - All tokens in set
  * `addToken({type: TokenType, name: string, value: TokenValueString}): Token` - Creates a token, adding it to the set.
     - `TokenType`: "color" | "dimension" | "spacing" | "sizing" | "typography" | "shadow" | "opacity" | "number" | "rotation" | "borderRadius" | "borderWidth" | "fontWeights" | "fontSizes" | "fontFamilies" | "letterSpacing" | "textDecoration" | "textCase"
     - `value`: depends on the type of token (inspect `Token` and related types)
     - Examples:
       const token = set.addToken({type: "color", name: "color.primary", value: "#0066FF"}); // direct value
       const token2 = set.addToken({type: "color", name: "color.accent", value: "{color.primary}"}); // reference to another token

`Token`: union type encompassing various token types, with common properties:
  * `name: string` - Token name (typically structured, e.g. "color.base.white")
  * `value` - Raw value (direct value or reference to another token like "{color.primary}")
  * `resolvedValue` - Computed final value (follows references)
  * `type: TokenType`

Discovering tokens:
  * `penpotUtils.tokenOverview()`: Maps from token set name to a mapping from token type to list of token names
  * `penpotUtils.findTokenByName(name: string): Token | null`: Finds the first applicable token matching the given name
  * `penpotUtils.findTokensByName(name: string): Token[]`: Finds all tokens that match the given name across all token sets
  * `penpotUtils.getTokenSet(token: Token): TokenSet | null`: Gets the token set that contains the given token

Applying tokens:
  * `shape.applyToken(token, properties: undefined | TokenProperty[])` - Apply a token to a shape for one or more properties
    (if properties is undefined, use a default property based on the token type - not usually recommended).
    `TokenProperty` is a union type; possible values are:
    - "all": applies the token to all properties it can control
    - TokenBorderRadiusProps: "borderRadiusTopLeft", "borderRadiusTopRight", "borderRadiusBottomRight", "borderRadiusBottomLeft"
    - TokenShadowProps: "shadow"
    - TokenColorProps: "fill", "strokeColor"
    - TokenDimensionProps: "x", "y", "strokeWidth", "strokeWidthTop", "strokeWidthRight", "strokeWidthBottom", "strokeWidthLeft"
    - TokenFontFamiliesProps: "fontFamilies"
    - TokenFontSizesProps: "fontSize"
    - TokenFontWeightProps: "fontWeight"
    - TokenLetterSpacingProps: "letterSpacing"
    - TokenNumberProps: "rotation"
    - TokenOpacityProps: "opacity"
    - TokenSizingProps: "width", "height", "layoutItemMinW", "layoutItemMaxW", "layoutItemMinH", "layoutItemMaxH"
    - TokenSpacingProps: "rowGap", "columnGap", "paddingLeft", "paddingTop", "paddingRight", "paddingBottom", "marginLeft", "marginTop", "marginRight", "marginBottom"
    - TokenBorderWidthProps: "strokeWidth", "strokeWidthTop", "strokeWidthRight", "strokeWidthBottom", "strokeWidthLeft"
    - TokenTextCaseProps: "textCase"
    - TokenTextDecorationProps: "textDecoration"
    - TokenTypographyProps: "typography"
    The per-side stroke width properties apply only to boards and rectangles; `strokeWidth` works on every shape.
  * `token.applyToShapes(shapes, properties)` - Apply from token
  * Application is **asynchronous** (use `waitForLayoutUpdate`)
  * After application:
     - `shape.tokens` returns a mapping `{ propertyName: "token.name" }` from `TokenProperty` to token name
     - The actual shape properties that the tokens control will reflect the token's resolved value.

Removing tokens:
  Simply set the respective property directly - token binding is automatically removed, e.g.
  shape.fills = [{ fillColor: "#000000", fillOpacity: 1 }]; // Removes fill token

# Visual Inspection of Designs

For many tasks, it can be critical to visually inspect the design. Remember to use the `export_shape` tool for this purpose!

# Creating and Translating Designs

* When transferring styles from a Penpot design to code, make sure that you strictly adhere to the design.
  NEVER make assumptions about missing values and don't get overly creative (e.g. don't pick your own colours and stick to
  non-creative defaults such as white/black if you are lacking information).
* When creating new designs,
   - ensure a clean internal structure by applying flex and grid layouts when appropriate
   - ensure proper semantic naming of elements.

# Revising Designs

* Before applying design changes, ask: "Would a designer consider this appropriate?"
* When dealing with containment issues, ask: Is the parent too small OR is the child too large?
  Container sizes are usually intentional, check content first.
* Check for reasonable font sizes and typefaces
* The use of flex layouts is encouraged for cases where elements are arranged in rows or columns with consistent spacing/positioning.
  Consider converting boards to flex layout when appropriate.

# The `penpotMgmt` Object

This object (of type `PenpotMgmt`) serves to manage Penpot design projects and files.
Teams (`Team`), projects (`Project`) and files (`ProjectFile`) are objects with their own properties and methods:
  * `await penpotMgmt.listProjects()` lists the projects of the current team; `await penpotMgmt.listTeams()` lists all teams.
  * `await project.listFiles()` lists a project's files; `await penpotMgmt.getFile(id)` loads any file by id, e.g. `penpotMgmt.workspace.fileId`.
  * Create with `await team.createProject({ name: "Design system" })` and `await project.createFile({ name: "Login" })`.
  * Rename by assigning `name`; pin a project with `project.pinned = true`; share a file as a team library with `file.shared = true`.
  * `moveTo`, `duplicate` and `remove` move, copy and delete projects and files; `penpotMgmt.createTeam({ name })` creates teams. Team deletion is not exposed.
  * Project and file `remove()` moves them to Trash. There is no API for their permanent deletion. Discover recoverable objects with `await penpotMgmt.listDeletedProjects()` and `await penpotMgmt.listDeletedFiles()` (optionally pass `{ teamId }`), or `team.listDeletedProjects()`, `team.listDeletedFiles()` and `project.listDeletedFiles()`.
  * Restore with `await project.restore()` or `await file.restore()` before the retention period expires. Restoration uses the dashboard's Trash operation and requires team edit access. Project restoration restores its recoverable files and rejects if none remain, including empty projects. File restoration also restores its deleted parent project.
  * None of these change the current view. To edit a file, call `await file.open()` (or `await penpotMgmt.openFile(fileId)`) and reacquire file, page and shape objects.
  * Connect a shared library to the open file with `penpot.library.connectLibrary(file.id)`.
You navigate to different design files only when your task explicitly requires it/you are instructed to do so.
Only rename teams or rename, move, delete or restore projects and files when the user asks for it.
If `penpotMgmt` is `null`, file management is unavailable and only the file that is open in Penpot can be used;
ask the user to open another file if needed.

--
You have hereby read the 'Penpot High-Level Overview' and need not use a tool to read it again.
