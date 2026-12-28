import assert from "node:assert/strict";
import test from "node:test";
import * as fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { BlobReader, TextWriter, Uint8ArrayReader, ZipReader } from "@zip.js/zip.js";

import * as penpot  from "#self";


const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

const strokeGradient = {
  type: "linear", startX: 0, startY: 0, endX: 1, endY: 1, width: 1,
  stops: [{color: "#000000", offset: 0}],
};
const strokeImage = {
  id: "e6458e70-e57e-4d0c-b1ee-837c0f3b44c1",
  width: 10, height: 10, mtype: "image/png",
};

for (const [kind, maskedGroup] of [["regular", false], ["masked", true]]) {
  test(`closeGroup rejects an empty ${kind} group and allows recovery`, () => {
    const context = penpot.createBuildContext();
    const fileId = context.addFile({name: "file"});
    const pageId = context.addPage({name: "page"});
    const groupId = context.addGroup({name: "group", maskedGroup});
    const before = context.getInternalState();

    assert.throws(() => context.closeGroup(), (error) =>
      error instanceof penpot.BuilderError &&
      error.type === "validation" && error.code === "empty-children" &&
      error.cause != null && typeof error.stack === "string" &&
      /at least one/i.test(error.hint));
    assert.deepEqual(context.getInternalState(), before);

    const childId = context.addRect({x: 10, y: 20, width: 30, height: 40});
    context.closeGroup();
    const objects = context.getInternalState().files[fileId].data.pagesIndex[pageId].objects;
    assert.deepEqual(objects[groupId].shapes, [childId]);
    assert.deepEqual(objects[groupId].points, objects[childId].points);
    assert.deepEqual(objects[groupId].selrect, objects[childId].selrect);
  });
}

test("regular group bounds cover all children", () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "file"});
  const pageId = context.addPage({name: "page"});
  const groupId = context.addGroup({name: "group"});
  context.addRect({x: 10, y: 20, width: 30, height: 40});
  context.addRect({x: 50, y: 70, width: 10, height: 20});
  context.closeGroup();
  const group = context.getInternalState().files[fileId].data.pagesIndex[pageId].objects[groupId];
  assert.deepEqual([group.x, group.y, group.width, group.height], [10, 20, 50, 70]);
  assert.equal(group.points.length, 4);
});

test("masked group uses the first child's geometry", () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "file"});
  const pageId = context.addPage({name: "page"});
  const groupId = context.addGroup({name: "group", maskedGroup: true});
  const maskId = context.addRect({x: 10, y: 20, width: 30, height: 40});
  context.addRect({x: 50, y: 70, width: 10, height: 20});
  context.closeGroup();
  const objects = context.getInternalState().files[fileId].data.pagesIndex[pageId].objects;
  assert.deepEqual(objects[groupId].points, objects[maskId].points);
  assert.deepEqual(objects[groupId].selrect, objects[maskId].selrect);
});

test("nested empty groups and rejected children leave the current group open", () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "file"});
  const pageId = context.addPage({name: "page"});
  const outerId = context.addGroup({name: "outer"});
  const innerId = context.addGroup({name: "inner"});
  const before = context.getInternalState();
  assert.throws(() => context.addRect({x: 0, y: 0, width: 10, height: 10, hidden: "invalid"}));
  assert.throws(() => context.closeGroup());
  assert.deepEqual(context.getInternalState(), before);
  context.addRect({x: 10, y: 20, width: 30, height: 40});
  context.closeGroup();
  context.closeGroup();
  const objects = context.getInternalState().files[fileId].data.pagesIndex[pageId].objects;
  assert.deepEqual(objects[outerId].points, objects[innerId].points);
  assert.equal(objects[outerId].points.length, 4);
});

test("export after a caught closeGroup error still includes the open group", async () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "file"});
  const pageId = context.addPage({name: "page"});
  const groupId = context.addGroup({name: "group"});
  assert.throws(() => context.closeGroup());

  const reader = new ZipReader(new Uint8ArrayReader(await penpot.exportAsBytes(context)));
  const entries = await reader.getEntries();
  const entry = entries.find(({filename}) => filename === `files/${fileId}/pages/${pageId}/${groupId}.json`);
  assert.ok(entry);
  const group = JSON.parse(await entry.getData(new TextWriter()));
  assert.equal(group.id, groupId);
  assert.deepEqual(group.shapes, []);
  await reader.close();
});

test("addRect rejects invalid shape attributes without changing state", () => {
  const context = penpot.createBuildContext();
  context.addFile({name: "file"});
  context.addPage({name: "page"});
  const before = context.getInternalState();

  assert.throws(() => context.addRect({
    x: 0, y: 0, width: 10, height: 10, hidden: "invalid",
  }), (error) => error.code === "data-validation" &&
    error.cause != null && error.explain.hidden != null);
  assert.deepEqual(context.getInternalState(), before);
});

for (const [name, stroke] of [
  ["without a color source", {strokeWidth: 1}],
  ["with multiple color sources", {strokeColor: "#000000", strokeColorGradient: strokeGradient}],
]) {
  test(`addRect rejects a stroke ${name} without changing state`, () => {
    const context = penpot.createBuildContext();
    context.addFile({name: "file"});
    context.addPage({name: "page"});
    const before = context.getInternalState();

    assert.throws(() => context.addRect({
      x: 0, y: 0, width: 10, height: 10, strokes: [stroke],
    }), (error) => error.code === "data-validation" && error.cause != null);
    assert.deepEqual(context.getInternalState(), before);
  });
}

test("addRect accepts strokes with a single gradient or image source", () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "file"});
  const pageId = context.addPage({name: "page"});
  const strokes = [{strokeColorGradient: strokeGradient}, {strokeImage}];
  const id = context.addRect({x: 0, y: 0, width: 10, height: 10, strokes});
  const shape = context.getInternalState().files[fileId].data.pagesIndex[pageId].objects[id];
  assert.deepEqual(shape.strokes, strokes);
});

test("addPath rejects an unknown stroke attribute", () => {
  const context = penpot.createBuildContext();
  context.addFile({name: "file"});
  context.addPage({name: "page"});

  assert.throws(() => context.addPath({
    content: [
      {command: "move-to", params: {x: 0, y: 0}},
      {command: "line-to", params: {x: 10, y: 10}},
    ],
    strokes: [{strokeColor: "#000000", strokeCapRound: true}],
  }), (error) => error.code === "data-validation" &&
    error.cause != null && error.explain.strokes?.[0]?.strokeCapRound != null);
});

for (const method of ["addBoard", "addGroup", "addRect", "addCircle", "addText"]) {
  test(`${method} rejects an unknown stroke attribute without changing state`, () => {
    const context = penpot.createBuildContext();
    context.addFile({name: "file"});
    context.addPage({name: "page"});
    const before = context.getInternalState();

    assert.throws(() => context[method]({
      x: 0, y: 0, width: 10, height: 10,
      strokes: [{strokeColor: "#000000", strokeCapRound: true}],
    }), (error) => error.code === "data-validation" &&
      error.cause != null && error.explain.strokes?.[0]?.strokeCapRound != null);
    assert.deepEqual(context.getInternalState(), before);
  });
}

for (const method of ["addBoard", "addGroup", "addRect", "addCircle", "addPath", "addText"]) {
  test(`${method} accepts multiple valid strokes and absent strokes`, () => {
    const context = penpot.createBuildContext();
    const fileId = context.addFile({name: "file"});
    const pageId = context.addPage({name: "page"});
    const params = {
      x: 0, y: 0, width: 10, height: 10,
      ...(method === "addPath" ? {content: [
        {command: "move-to", params: {x: 0, y: 0}},
        {command: "line-to", params: {x: 10, y: 10}},
      ]} : {}),
    };
    const strokes = [
      {strokeColor: "#000000", strokeCapStart: "round", strokeCapEnd: "square"},
      {strokeColor: "#ffffff", strokeWidth: 2},
    ];
    const id = context[method]({...params, strokes});
    const shape = context.getInternalState().files[fileId].data.pagesIndex[pageId].objects[id];
    assert.deepEqual(shape.strokes, strokes);
    assert.ok(context[method](params));
  });
}

test("addBool derives valid strokes from its child", () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "file"});
  const pageId = context.addPage({name: "page"});
  const groupId = context.addGroup({name: "group"});
  const strokes = [{strokeColor: "#000000", strokeCapStart: "round"}];
  context.addRect({x: 0, y: 0, width: 10, height: 10, strokes});
  context.closeGroup();
  context.addBool({groupId, type: "union"});
  const shape = context.getInternalState().files[fileId].data.pagesIndex[pageId].objects[groupId];
  assert.deepEqual(shape.strokes, strokes);
});

test("create empty context", () => {
  const context = penpot.createBuildContext();
  assert.ok(context);
});

test("create context with single file", () => {
  const context = penpot.createBuildContext();
  context.addFile({name: "sample"});

  const internalState = context.getInternalState();

  // console.log(internalState);

  assert.ok(internalState.files);
  assert.equal(typeof internalState.files, "object");
  assert.equal(typeof internalState.currentFileId, "string");

  const file = internalState.files[internalState.currentFileId];
  assert.ok(file);
});

test("create context with two file", () => {
  const context = penpot.createBuildContext();

  const fileId_1 = context.addFile({name: "sample 1"});
  const fileId_2 = context.addFile({name: "sample 2"});

  const internalState = context.getInternalState();

  // console.log(internalState.files[fileId_1])

  assert.ok(internalState.files[fileId_1]);
  assert.ok(internalState.files[fileId_2]);
  assert.equal(internalState.files[fileId_1].name, "sample 1");
  assert.equal(internalState.files[fileId_2].name, "sample 2");

  const file = internalState.files[fileId_2];

  assert.ok(file.data);
  assert.ok(file.data.pages);
  assert.ok(file.data.pagesIndex);
  assert.equal(file.data.pages.length, 0)
});

test("create context with two file and relation between", () => {
  const context = penpot.createBuildContext();

  const fileId_1 = context.addFile({name: "sample 1"});
  const fileId_2 = context.addFile({name: "sample 2"});

  context.addRelation(fileId_1, fileId_2);

  const internalState = context.getInternalState();

  assert.ok(internalState.files[fileId_1]);
  assert.ok(internalState.files[fileId_2]);
  assert.equal(internalState.files[fileId_1].name, "sample 1");
  assert.equal(internalState.files[fileId_2].name, "sample 2");

  assert.ok(internalState.relations[fileId_1]);
  assert.equal(internalState.relations[fileId_1], fileId_2);

  const file = internalState.files[fileId_2];

  assert.ok(file.data);
  assert.ok(file.data.pages);
  assert.ok(file.data.pagesIndex);
  assert.equal(file.data.pages.length, 0)
});


test("create context with file and page", () => {
  const context = penpot.createBuildContext();

  const fileId = context.addFile({name: "file 1"});
  const pageId = context.addPage({name: "page 1"});

  const internalState = context.getInternalState();

  const file = internalState.files[fileId];

  assert.ok(file, "file should exist");

  assert.ok(file.data);
  assert.ok(file.data.pages);

  assert.equal(file.data.pages.length, 1);

  const page = file.data.pagesIndex[pageId];

  assert.ok(page, "page should exist");
  assert.ok(page.objects, "page objects should exist");
  assert.equal(page.id, pageId);


  const rootShape = page.objects["00000000-0000-0000-0000-000000000000"];
  assert.ok(rootShape, "root shape should exist");
  assert.equal(rootShape.id, "00000000-0000-0000-0000-000000000000");
});

async function readExportedPage(bytes, fileId, pageId) {
  const reader = new ZipReader(new Uint8ArrayReader(bytes));
  try {
    const entries = await reader.getEntries();
    const entry = entries.find(({filename}) => filename === `files/${fileId}/pages/${pageId}.json`);
    assert.ok(entry);
    return JSON.parse(await entry.getData(new TextWriter()));
  } finally {
    await reader.close();
  }
}

async function readExportedShapes(bytes, fileId, pageId) {
  const reader = new ZipReader(new Uint8ArrayReader(bytes));
  const prefix = `files/${fileId}/pages/${pageId}/`;
  try {
    const entries = (await reader.getEntries()).filter(({filename}) => filename.startsWith(prefix));
    return Object.fromEntries(await Promise.all(entries.map(async (entry) => [
      entry.filename.slice(prefix.length, -".json".length),
      JSON.parse(await entry.getData(new TextWriter())),
    ])));
  } finally {
    await reader.close();
  }
}

test("addRect accepts matrix arrays and exportAsBytes writes coefficient objects", async () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "file"});
  const pageId = context.addPage({name: "page"});
  const id = context.addRect({
    x: 10, y: 20, width: 30, height: 40,
    transform: [2, 0, 0, 4, 6, -8],
    transformInverse: [0.5, 0, 0, 0.25, -3, 2],
  });

  const shapes = await readExportedShapes(await penpot.exportAsBytes(context), fileId, pageId);
  assert.deepEqual(shapes[id].transform, {a: 2, b: 0, c: 0, d: 4, e: 6, f: -8});
  assert.deepEqual(shapes[id].transformInverse, {a: 0.5, b: 0, c: 0, d: 0.25, e: -3, f: 2});
});

test("addRect still accepts coefficient objects and strings", async () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "file"});
  const pageId = context.addPage({name: "page"});
  const transform = {a: 2, b: 0, c: 0, d: 4, e: 6, f: -8};
  const id = context.addRect({
    x: 10, y: 20, width: 30, height: 40,
    transform,
    transformInverse: "0.5,0,0,0.25,-3,2",
  });

  const shapes = await readExportedShapes(await penpot.exportAsBytes(context), fileId, pageId);
  assert.deepEqual(shapes[id].transform, transform);
  assert.deepEqual(shapes[id].transformInverse, {a: 0.5, b: 0, c: 0, d: 0.25, e: -3, f: 2});
});

test("addRect rejects an invalid matrix array without changing state", () => {
  const context = penpot.createBuildContext();
  context.addFile({name: "file"});
  context.addPage({name: "page"});
  const before = context.getInternalState();

  assert.throws(() => context.addRect({
    x: 10, y: 20, width: 30, height: 40,
    transform: [1, 0, 0, 1, 0],
  }), (error) => error instanceof penpot.BuilderError && error.code === "data-validation");
  assert.deepEqual(context.getInternalState(), before);
});

for (const field of ["transform", "transformInverse", "transform-inverse"]) {
  test(`addRect rejects a hole in ${field} without changing state`, () => {
    const context = penpot.createBuildContext();
    context.addFile({name: "file"});
    context.addPage({name: "page"});
    const before = context.getInternalState();
    const matrix = [1, 0, 0, 0, 1, 0, 0];
    delete matrix[2];

    assert.throws(() => context.addRect({
      x: 10, y: 20, width: 30, height: 40,
      [field]: matrix,
    }), (error) => error instanceof penpot.BuilderError && error.code === "data-validation");
    assert.deepEqual(context.getInternalState(), before);
  });
}

test("addBoard rejects an inherited matrix coefficient without changing state", () => {
  const context = penpot.createBuildContext();
  context.addFile({name: "file"});
  context.addPage({name: "page"});
  const before = context.getInternalState();
  const matrix = [1, 0, 0, 1, 0, 0];
  delete matrix[2];
  Object.setPrototypeOf(matrix, Object.assign(Object.create(Array.prototype), {2: 0}));

  assert.throws(() => context.addBoard({
    name: "board",
    transformInverse: matrix,
  }), (error) => error instanceof penpot.BuilderError && error.code === "data-validation");
  assert.deepEqual(context.getInternalState(), before);
});

test("addRect rejects a dense matrix array with a null coefficient", () => {
  const context = penpot.createBuildContext();
  context.addFile({name: "file"});
  context.addPage({name: "page"});
  const before = context.getInternalState();

  assert.throws(() => context.addRect({
    x: 10, y: 20, width: 30, height: 40,
    transform: [1, 0, null, 1, 0, 0],
  }), (error) => error instanceof penpot.BuilderError && error.code === "data-validation");
  assert.deepEqual(context.getInternalState(), before);
});

test("addRect rejects a duplicate shape ID on the same page without changing state", async () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "file"});
  const pageId = context.addPage({name: "page"});
  const firstBoardId = context.addBoard({name: "First board"});
  const firstRectId = context.genId();
  const rect = {x: 0, y: 0, width: 10, height: 10};
  context.addRect({...rect, id: firstRectId, name: "First rect"});
  context.closeBoard();
  const secondBoardId = context.addBoard({name: "Second board"});
  const before = context.getInternalState();

  assert.throws(() => context.addRect({...rect, id: firstRectId, name: "Second rect"}), (error) =>
    error instanceof penpot.BuilderError &&
    error.type === "validation" && error.code === "duplicate-shape-id");
  assert.deepEqual(context.getInternalState(), before);

  const secondRectId = context.addRect({...rect, name: "Second rect"});
  const shapes = await readExportedShapes(await penpot.exportAsBytes(context), fileId, pageId);
  assert.equal(shapes[firstRectId].id, firstRectId);
  assert.equal(shapes[firstRectId].name, "First rect");
  assert.equal(shapes[firstRectId].parentId, firstBoardId);
  assert.deepEqual(shapes[firstBoardId].shapes, [firstRectId]);
  assert.equal(shapes[secondRectId].id, secondRectId);
  assert.equal(shapes[secondRectId].name, "Second rect");
  assert.equal(shapes[secondRectId].parentId, secondBoardId);
  assert.deepEqual(shapes[secondBoardId].shapes, [secondRectId]);
});

for (const [method, exportBytes] of [
  ["exportAsBytes", penpot.exportAsBytes],
  ["exportAsBlob", async (context) =>
    new Uint8Array(await (await penpot.exportAsBlob(context)).arrayBuffer())],
  ["exportStream", async (context) => {
    const chunks = [];
    const stream = new WritableStream({
      write(chunk) { chunks.push(chunk); },
    });
    await penpot.exportStream(context, stream);
    return Buffer.concat(chunks);
  }],
]) {
  test(`${method} preserves shape identity on an open page`, async () => {
    const context = penpot.createBuildContext();
    const fileId = context.addFile({name: "file"});
    const pageId = context.addPage({name: "page"});
    const id = context.addRect({x: 0, y: 0, width: 10, height: 10});

    const shapes = await readExportedShapes(await exportBytes(context), fileId, pageId);
    const rootId = "00000000-0000-0000-0000-000000000000";
    assert.equal(shapes[id].id, id);
    assert.equal(shapes[rootId].id, rootId);
    assert.deepEqual(shapes[rootId].shapes, [id]);
  });
}

function isFlowValidationError(error) {
  return error instanceof penpot.BuilderError &&
    error.code === "data-validation" && error.cause != null;
}

const flowId = "0ebf5244-faca-43bd-83ac-66b0677e59c4";
const secondFlowId = "c5fdc5e4-5d6c-4660-8114-9be466ae63f9";
const boardId = "f0da0857-929c-4d7a-9cfe-326b24963012";
const secondBoardId = "2e904e6d-d63d-4ae6-a22f-616e4f2af3ca";
const flow = {id: flowId, name: "From the start", startingFrame: boardId};

for (const version of [1, 2]) {
  test(`version ${version} exports a valid flow map after adding the boards`, async () => {
    const context = penpot.createBuildContext();
    const fileId = context.addFile({name: "file"});
    const secondFlow = {id: secondFlowId, name: "From the end", startingFrame: secondBoardId};
    const pageId = context.addPage({name: "page", flows: {
      [flowId.toUpperCase()]: flow,
      [secondFlowId]: {id: secondFlowId, name: secondFlow.name, "starting-frame": secondBoardId},
    }});

    const expected = {[flowId]: flow, [secondFlowId]: secondFlow};
    assert.deepEqual(context.getInternalState().files[fileId].data.pagesIndex[pageId].flows, expected);

    context.addBoard({id: boardId});
    context.closeBoard();
    context.addBoard({id: secondBoardId});
    context.closeBoard();

    const bytes = await penpot.exportAsBytes(context, {version});
    const page = await readExportedPage(bytes, fileId, pageId);
    assert.deepEqual(page.flows, expected);
  });
}

test("export preserves an empty flow map and does not add omitted flows", async () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "file"});
  const emptyPageId = context.addPage({name: "Empty", flows: {}});
  context.closePage();
  const omittedPageId = context.addPage({name: "Omitted"});
  const bytes = await penpot.exportAsBytes(context);

  const emptyPage = await readExportedPage(bytes, fileId, emptyPageId);
  const omittedPage = await readExportedPage(bytes, fileId, omittedPageId);
  assert.deepEqual(emptyPage.flows, {});
  assert.equal(Object.hasOwn(omittedPage, "flows"), false);
});

test("addPage rejects two spellings of the flows parameter without changing state", () => {
  const context = penpot.createBuildContext();
  context.addFile({name: "file"});
  const before = context.getInternalState();

  assert.throws(() => context.addPage({
    name: "Ambiguous",
    flows: {[flowId]: flow},
    Flows: {[flowId]: {...flow, startingFrame: secondBoardId}},
  }), isFlowValidationError);
  assert.deepEqual(context.getInternalState(), before);
});

test("addPage rejects non-plain flow entries without changing state", () => {
  const context = penpot.createBuildContext();
  context.addFile({name: "file"});
  context.addPage({name: "Current"});
  const before = context.getInternalState();
  const entry = Object.assign(Object.create({}), flow, {"starting-frame": secondBoardId});

  assert.throws(() => context.addPage({
    name: "Next",
    flows: {[flowId]: entry},
  }), isFlowValidationError);
  assert.deepEqual(context.getInternalState(), before);
});

for (const [name, flows] of [
  ["a flow list", [flow]],
  ["a null flow map", null],
  ["a flow without a name", {[flowId]: {id: flowId, startingFrame: boardId}}],
  ["a flow ID that differs from its key", {[secondFlowId]: flow}],
  ["two flow keys that normalize to the same UUID", {
    [flowId]: flow,
    [flowId.toUpperCase()]: {...flow, startingFrame: secondBoardId},
  }],
  ["two spellings of the same flow field", {
    [flowId]: {...flow, "starting-frame": secondBoardId},
  }],
]) {
  test(`addPage rejects ${name} synchronously without changing state`, () => {
    const context = penpot.createBuildContext();
    context.addFile({name: "file"});
    context.addPage({name: "Current"});
    context.addBoard({id: boardId});
    context.closeBoard();
    context.addBoard({id: secondBoardId});
    const before = context.getInternalState();

    assert.throws(() => context.addPage({name: "Next", flows}), isFlowValidationError);
    assert.deepEqual(context.getInternalState(), before);
  });
}

test("exportAsBytes rejects a missing flow board on an open page and allows retrying", async () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "file"});
  const pageId = context.addPage({name: "Open", flows: {[flowId]: flow}});

  const result = penpot.exportAsBytes(context);
  assert.equal(typeof result.then, "function");
  await assert.rejects(result, isFlowValidationError);

  context.addBoard({id: boardId});
  const page = await readExportedPage(await penpot.exportAsBytes(context), fileId, pageId);
  assert.deepEqual(page.flows, {[flowId]: flow});
});

test("export rejects a flow board on another page", async () => {
  const context = penpot.createBuildContext();
  context.addFile({name: "file"});
  context.addPage({name: "First", flows: {[flowId]: flow}});
  context.closePage();
  context.addPage({name: "Second"});
  context.addBoard({id: boardId});

  await assert.rejects(penpot.exportAsBytes(context), isFlowValidationError);
});

test("export rejects a flow targeting the root", async () => {
  const context = penpot.createBuildContext();
  context.addFile({name: "file"});
  context.addPage({name: "page", flows: {
    [flowId]: {...flow, startingFrame: "00000000-0000-0000-0000-000000000000"},
  }});

  await assert.rejects(penpot.exportAsBytes(context), isFlowValidationError);
});

test("export rejects a flow targeting a shape that is not a board", async () => {
  const context = penpot.createBuildContext();
  context.addFile({name: "file"});
  context.addPage({name: "page", flows: {[flowId]: flow}});
  context.addRect({id: boardId, x: 0, y: 0, width: 10, height: 10});

  await assert.rejects(penpot.exportAsBytes(context), isFlowValidationError);
});

test("export rejects two flows targeting the same board", async () => {
  const context = penpot.createBuildContext();
  context.addFile({name: "file"});
  context.addPage({name: "page", flows: {
    [flowId]: flow,
    [secondFlowId]: {...flow, id: secondFlowId, name: "Same board"},
  }});
  context.addBoard({id: boardId});

  await assert.rejects(penpot.exportAsBytes(context), isFlowValidationError);
});

test("exportAsBlob rejects invalid flows in a file that is no longer current", async () => {
  const context = penpot.createBuildContext();
  context.addFile({name: "First"});
  context.addPage({name: "page", flows: {[flowId]: flow}});
  context.closeFile();
  context.addFile({name: "Second"});
  context.addPage({name: "page"});

  const result = penpot.exportAsBlob(context);
  assert.equal(typeof result.then, "function");
  await assert.rejects(result, isFlowValidationError);
});

for (const version of [1, 2]) {
  test(`version ${version} exportStream does not write or lock the stream for an invalid flow`, async () => {
    const context = penpot.createBuildContext();
    context.addFile({name: "file"});
    context.addPage({name: "page", flows: {[flowId]: flow}});
    const progress = [];
    let writtenBytes = 0;
    const stream = new WritableStream({
      write(chunk) { writtenBytes += chunk.byteLength; },
    });

    const result = penpot.exportStream(context, stream, {
      version,
      onProgress: ({path}) => progress.push(path),
    });
    assert.equal(typeof result.then, "function");
    await assert.rejects(result, isFlowValidationError);
    assert.equal(writtenBytes, 0);
    assert.deepEqual(progress, []);
    assert.equal(stream.locked, false);
  });

  test(`version ${version} export ignores mutations made after capturing the validated flow snapshot`, async () => {
    const context = penpot.createBuildContext();
    const fileId = context.addFile({name: "file"});
    const keptPageId = context.addPage({name: "Kept", flows: {[flowId]: flow}});
    context.addBoard({id: boardId});
    context.closeBoard();
    context.closePage();
    const paths = [];

    const result = penpot.exportAsBytes(context, {
      version,
      onProgress: ({path}) => paths.push(path),
    });
    const addedPageId = context.addPage({name: "Added later", flows: {[flowId]: flow}});
    const page = await readExportedPage(await result, fileId, keptPageId);

    assert.deepEqual(page.flows, {[flowId]: flow});
    assert.equal(paths.includes(`files/${fileId}/pages/${addedPageId}.json`), false);
  });
}

test("create context with color", () => {
  const context = penpot.createBuildContext();

  const fileId = context.addFile({name: "file 1"});
  const pageId = context.addPage({name: "page 1"});

  const colorId = context.genId();

  const params = {
    color: '#000000',
    gradient: undefined,
    id: colorId,
    image: undefined,
    name: 'Black-8',
    opacity: 0.800000011920929,
    path: 'Remote',
  };

  context.addLibraryColor(params);

  const internalState = context.getInternalState();

  const file = internalState.files[fileId];

  assert.ok(file, "file should exist");

  assert.ok(file.data);
  assert.ok(file.data.pages);

  const colors = file.data.colors

  assert.ok(colors, "colors should exist");

  const color = colors[colorId];

  assert.ok(color, "color objects should exist");
  assert.equal(color.color, params.color);
  assert.equal(color.id, colorId);
  assert.equal(color.path, params.path);
  assert.equal(color.opacity, params.opacity);
  assert.equal(color.name, params.name);
});


test("create context with tokens lib as json", () => {
  const context = penpot.createBuildContext();

  const fileId = context.addFile({name: "file 1"});
  const pageId = context.addPage({name: "page 1"});


  const tokensFilePath = path.join(__dirname, "_tokens-1.json");
  const tokens = fs.readFileSync(tokensFilePath, "utf8");

  context.addTokensLib(tokens);


  const internalState = context.getInternalState();
  const file = internalState.files[fileId];

  assert.ok(file, "file should exist");

  assert.ok(file.data);
  assert.ok(file.data.tokensLib)
});

test("create context with tokens lib as json 2", () => {
  const context = penpot.createBuildContext();

  const fileId = context.addFile({name: "file 1"});
  const pageId = context.addPage({name: "page 1"});


  const tokensFilePath = path.join(__dirname, "_tokens-2.json");
  const tokens = fs.readFileSync(tokensFilePath, "utf8");

  context.addTokensLib(tokens);

  const internalState = context.getInternalState();
  const file = internalState.files[fileId];

  assert.ok(file, "file should exist");

  assert.ok(file.data);
  assert.ok(file.data.tokensLib)
});

test("create context with tokens lib as obj", () => {
  const context = penpot.createBuildContext();

  const fileId = context.addFile({name: "file 1"});
  const pageId = context.addPage({name: "page 1"});


  const tokensFilePath = path.join(__dirname, "_tokens-1.json");
  const tokens = fs.readFileSync(tokensFilePath, "utf8");

  context.addTokensLib(JSON.parse(tokens))


  const internalState = context.getInternalState();
  const file = internalState.files[fileId];

  assert.ok(file, "file should exist");

  assert.ok(file.data);
  assert.ok(file.data.tokensLib)
});

test("export tokens status with the active themes", async () => {
  const context = penpot.createBuildContext();

  const fileId = context.addFile({name: "file 1"});
  context.addPage({name: "page 1"});

  context.addTokensLib({
    "Mode/Light": {color: {bg: {$type: "color", $value: "#ffffff"}}},
    "Mode/Dark": {color: {bg: {$type: "color", $value: "#000000"}}},
    $themes: [
      {name: "Light", group: "Mode", description: "", isSource: false,
       selectedTokenSets: {"Mode/Light": "enabled"}},
      {name: "Dark", group: "Mode", description: "", isSource: false,
       selectedTokenSets: {"Mode/Dark": "enabled"}}
    ],
    $metadata: {
      tokenSetOrder: ["Mode/Light", "Mode/Dark"],
      activeThemes: ["Mode/Light"],
      activeSets: ["Mode/Light"]
    }
  });

  context.closePage();
  context.closeFile();

  const bytes = await penpot.exportAsBytes(context);
  const reader = new ZipReader(new Uint8ArrayReader(bytes));
  const entries = await reader.getEntries();
  const entry = entries.find(
    (e) => e.filename === `files/${fileId}/tokens-status.json`
  );

  assert.ok(entry, "tokens-status.json should be exported");

  const status = JSON.parse(await entry.getData(new TextWriter()));
  await reader.close();

  assert.deepEqual(status.activeThemes, ["Mode/Light"]);
  assert.deepEqual(status.activeSets, ["Mode/Light"]);
});

test("compact export preserves active token themes and sets", async () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "file"});
  context.addPage({name: "page"});
  context.addTokensLib({
    "Mode/Light": {color: {bg: {$type: "color", $value: "#ffffff"}}},
    $themes: [
      {name: "Light", group: "Mode", description: "", isSource: false,
       selectedTokenSets: {"Mode/Light": "enabled"}}
    ],
    $metadata: {
      tokenSetOrder: ["Mode/Light"],
      activeThemes: ["Mode/Light"],
      activeSets: ["Mode/Light"]
    }
  });
  context.closePage();
  context.closeFile();

  const bytes = await penpot.exportAsBytes(context, {version: 2});
  const reader = new ZipReader(new Uint8ArrayReader(bytes));
  const entries = await reader.getEntries();
  const entry = entries.find(e => e.filename === `files/${fileId}/tokens-status.json`);
  assert.ok(entry, "tokens-status.json should be exported");
  const status = JSON.parse(await entry.getData(new TextWriter()));
  await reader.close();

  assert.deepEqual(status.activeThemes, ["Mode/Light"]);
  assert.deepEqual(status.activeSets, ["Mode/Light"]);
});

test("export compact format writes the page in chunks", async () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "test file"});
  const pageId = context.addPage({name: "test page"});

  context.addRect({name: "rect1", x: 100, y: 200, width: 50, height: 30});

  const blob = await penpot.exportAsBlob(context, {version: 2});

  const zipReader = new ZipReader(new BlobReader(new Blob([blob])));
  const entries = await zipReader.getEntries();

  const manifestEntry = entries.find(e => e.filename === "manifest.json");
  assert.ok(manifestEntry, "manifest should exist");

  const manifest = JSON.parse(await manifestEntry.getData(new TextWriter()));
  assert.equal(manifest.version, 2);
  assert.ok(manifest.files[0].features.includes("binfile/compact-v1"));
  const fileEntry = entries.find(e => e.filename === `files/${fileId}.json`);
  const exportedFile = JSON.parse(await fileEntry.getData(new TextWriter()));
  assert.ok(!exportedFile.features.includes("binfile/compact-v1"));

  const pageEntry = entries.find(e =>
    e.filename === `files/${fileId}/pages/${pageId}.json`);
  assert.ok(pageEntry, "page entry should exist");

  const pageData = JSON.parse(await pageEntry.getData(new TextWriter()));
  assert.equal(pageData.objects, undefined,
               "the shapes do not travel in the page entry");

  const chunkPrefix = `files/${fileId}/pages/${pageId}/chunks/`;
  const chunkEntries = entries.filter(e => e.filename.startsWith(chunkPrefix));
  assert.ok(chunkEntries.length > 0, "the page should have its chunks");
  assert.equal(chunkEntries.length, pageData.chunks,
               "the page entry names its chunks and every one is present");

  for (const entry of chunkEntries) {
    const text = await entry.getData(new TextWriter());
    const chunk = text.split("\n").filter(Boolean).map(JSON.parse);
    assert.ok(chunk.length > 0,
              `chunk ${entry.filename} should not be empty`);

    // The package does not repeat the id, which is the key of the map; the
    // parent and the frame are data and stay written.
    for (const [shapeId, shape] of chunk) {
      assert.equal(shape.id, undefined,
                   `shape ${shapeId} carries no id, the key is the identity`);
      assert.ok("parentId" in shape,
                `shape ${shapeId} keeps its parent as data`);
      assert.ok("frameId" in shape,
                `shape ${shapeId} keeps its frame as data`);
    }
  }

  const shapeEntries = entries.filter(e =>
    e.filename.startsWith(`files/${fileId}/pages/${pageId}/`) &&
    !e.filename.startsWith(chunkPrefix));
  assert.equal(shapeEntries.length, 0, "should not have per-shape entries");

  await zipReader.close();
});

test("export compact format splits a page and a family across chunks", async () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "multi chunk"});
  const pageId = context.addPage({name: "page"});

  // A budget small enough that every line is a chunk of its own: the split is
  // decided per line and the writer cannot split a value, so this crosses the
  // boundary without fabricating a document of megabytes.
  const chunkSize = 64;
  const shapeIds = [];
  for (let i = 0; i < 4; i++) {
    shapeIds.push(context.addRect({
      name: `rectá ${i}`, x: i * 10, y: 0, width: 10, height: 10,
    }));
  }

  const colorIds = [];
  for (let i = 0; i < 4; i++) {
    colorIds.push(context.addLibraryColor({
      name: `color ${i}`, color: "#FF0000", opacity: 1, path: "",
    }));
  }

  const reports = [];
  const blob = await penpot.exportAsBlob(context, {
    version: 2,
    chunkSize,
    onProgress: (report) => reports.push({...report}),
  });

  const zipReader = new ZipReader(new BlobReader(new Blob([blob])));
  const entries = await zipReader.getEntries();
  const names = entries.map((e) => e.filename);
  const entryText = async (name) => {
    const entry = entries.find((e) => e.filename === name);
    assert.ok(entry, `${name} should exist`);
    return entry.getData(new TextWriter());
  };
  const readJson = async (name) => JSON.parse(await entryText(name));
  const readLines = async (name) =>
    (await entryText(name)).split("\n").filter(Boolean).map(JSON.parse);

  const chunksOf = async (headerPath, prefix) => {
    const header = await readJson(headerPath);
    const chunkNames = names.filter((n) => n.startsWith(prefix));
    assert.equal(chunkNames.length, header.chunks,
                 `${headerPath} names its chunks and every one is present`);
    assert.ok(header.chunks > 1, `${headerPath} is split across several chunks`);
    for (let i = 0; i < header.chunks; i++) {
      assert.ok(names.includes(`${prefix}${i}.json`),
                `chunk ${i} of ${headerPath} is contiguous`);
    }
    return (await Promise.all(
      chunkNames.map(async (n) => readLines(n)),
    )).flat();
  };

  const pageLines = await chunksOf(
    `files/${fileId}/pages/${pageId}.json`,
    `files/${fileId}/pages/${pageId}/chunks/`,
  );
  const pageIds = pageLines.map(([id]) => id);
  assert.equal(new Set(pageIds).size, pageIds.length,
               "every shape travels once across the chunks");
  for (const id of shapeIds) {
    assert.ok(pageIds.includes(id), `shape ${id} travels in a chunk`);
  }

  const colorLines = await chunksOf(
    `files/${fileId}/colors.json`,
    `files/${fileId}/colors/chunks/`,
  );
  assert.deepEqual(
    colorLines.map(([id]) => id).sort(),
    [...colorIds].sort(),
    "every color travels once across the chunks",
  );

  assert.deepEqual(reports.map((r) => r.path), [
    "manifest.json",
    `files/${fileId}.json`,
    `files/${fileId}/pages/${pageId}.json`,
    `files/${fileId}/colors.json`,
  ], "one unit per manifest, file, page and family, never one per chunk");
  assert.ok(reports.every((r) => r.total === 4));

  await zipReader.close();
});

test("export compact format counts the chunk budget in UTF-8 bytes", async () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "utf8 budget"});
  context.addPage({name: "page"});

  // The two only objects of the colors family, named with accented characters:
  // a line weighs two bytes per character, so a writer that counted characters
  // would pack them differently than one that counts bytes.
  const colorIds = [];
  for (let i = 0; i < 2; i++) {
    colorIds.push(context.addLibraryColor({
      name: "é".repeat(40) + i,
      color: "#FF0000",
      opacity: 1,
      path: "",
    }));
  }

  const encoder = new TextEncoder();
  const byteSize = (value) => encoder.encode(value).length;

  const openZip = async (blob) => {
    const zipReader = new ZipReader(new BlobReader(new Blob([blob])));
    const entries = await zipReader.getEntries();
    const text = async (name) => {
      const entry = entries.find((e) => e.filename === name);
      assert.ok(entry, `${name} should exist`);
      return entry.getData(new TextWriter());
    };
    return {names: entries.map((e) => e.filename), text, close: () => zipReader.close()};
  };

  const headerPath = `files/${fileId}/colors.json`;
  const chunkPath = (index) => `files/${fileId}/colors/chunks/${index}.json`;

  // A first export at the default budget tells the size of each line.
  const first = await openZip(await penpot.exportAsBlob(context, {version: 2}));
  const lines = (await first.text(chunkPath(0))).split("\n").filter(Boolean);
  await first.close();

  assert.equal(lines.length, 2, "both colors travel in one chunk by default");

  // The newline belongs to the line: the splitter counts it.
  const bytes = lines.map((line) => byteSize(line) + 1);
  const chars = lines.map((line) => line.length + 1);
  const budget = bytes[0] + bytes[1] - 1;

  assert.ok(chars[0] + chars[1] <= budget,
            "by character count the two lines would still fit in one chunk");

  const second = await openZip(
    await penpot.exportAsBlob(context, {version: 2, chunkSize: budget}),
  );

  const header = JSON.parse(await second.text(headerPath));
  assert.equal(header.chunks, 2, "the byte budget starts a second chunk");

  const chunks = [];
  for (let i = 0; i < header.chunks; i++) {
    const text = await second.text(chunkPath(i));
    assert.ok(byteSize(text) <= budget,
              `chunk ${i} stays within the budget`);
    chunks.push(text);
  }

  const ids = chunks
    .flatMap((text) => text.split("\n").filter(Boolean).map(JSON.parse))
    .map(([id]) => id);
  assert.deepEqual(ids.sort(), [...colorIds].sort(),
                   "every color travels once across the chunks");

  await second.close();
});

test("export compact format reports one unit per planned step", async () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "progress"});
  const pageId = context.addPage({name: "page"});
  context.addRect({name: "rect", x: 0, y: 0, width: 10, height: 10});

  const reports = [];
  await penpot.exportAsBlob(context, {
    version: 2,
    onProgress: (report) => reports.push({...report}),
  });

  assert.deepEqual(reports.map((r) => r.path), [
    "manifest.json",
    `files/${fileId}.json`,
    `files/${fileId}/pages/${pageId}.json`,
  ], "one unit per manifest, file and page");
  assert.deepEqual(reports.map((r) => r.item), [1, 2, 3]);
  assert.ok(reports.every((r) => r.total === 3),
            "the total counts the planned units, not the chunks");
});

test("export compact format refuses a chunk size outside the budget", () => {
  const context = penpot.createBuildContext();
  context.addFile({name: "invalid budget"});
  context.addPage({name: "page"});

  const defaultBudget = 5 * 1024 * 1024;

  for (const [label, chunkSize] of [
    ["zero", 0],
    ["a negative value", -1],
    ["a fraction", 1.5],
    ["NaN", NaN],
    ["Infinity", Infinity],
    ["above the default budget", defaultBudget + 1],
  ]) {
    const options = {version: 2, chunkSize};
    assert.throws(() => penpot.exportAsBlob(context, options),
                  /invalid chunk-size/, label);
    assert.throws(() => penpot.exportAsBytes(context, options),
                  /invalid chunk-size/, label);
    assert.throws(
      () => penpot.exportStream(context, new WritableStream({write() {}}), options),
      /invalid chunk-size/, label,
    );
  }
});

test("export compact format accepts the default and a small chunk size", async () => {
  const context = penpot.createBuildContext();
  context.addFile({name: "valid budget"});
  context.addPage({name: "page"});
  context.addRect({name: "rect", x: 0, y: 0, width: 10, height: 10});

  for (const chunkSize of [undefined, 64]) {
    const options = chunkSize === undefined ? {version: 2} : {version: 2, chunkSize};
    const blob = await penpot.exportAsBlob(context, options);
    assert.ok(blob, `a chunk size of ${chunkSize} exports`);
  }
});

test("export legacy format reports one unit per entry", async () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "progress"});
  const pageId = context.addPage({name: "page"});
  const shapeId = context.addRect({name: "rect", x: 0, y: 0, width: 10, height: 10});

  const reports = [];
  await penpot.exportAsBlob(context, {
    version: 1,
    onProgress: (report) => reports.push({...report}),
  });

  assert.equal(reports.length, 5, "manifest, file, page, root and shape");
  assert.equal(reports[4].path, `files/${fileId}/pages/${pageId}/${shapeId}.json`);
  assert.deepEqual(reports.map((r) => r.item), [1, 2, 3, 4, 5]);
});

test("export compact format packs every family", async () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "packed"});
  context.addPage({name: "page"});

  const colorId = context.addLibraryColor({
    name: "Red",
    color: "#FF0000",
    opacity: 1,
    path: "",
  });

  const typographyId = context.addLibraryTypography({
    name: "Body",
    fontId: "sourcesanspro",
    fontFamily: "Source Sans Pro",
    fontVariantId: "regular",
    fontSize: "16",
    fontWeight: "400",
    fontStyle: "normal",
    lineHeight: "1.4",
    letterSpacing: "0",
    textTransform: "none",
  });

  context.addBoard({name: "board", x: 0, y: 0, width: 100, height: 100});
  const componentId = context.genId();
  context.addComponent({componentId, name: "component"});
  context.closeBoard();

  const png = Buffer.from(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
    "base64",
  );
  const fileMediaId = context.addFileMedia(
    {name: "pixel.png", width: 1, height: 1},
    new Blob([png], {type: "image/png"}),
  );

  const blob = await penpot.exportAsBlob(context, {version: 2});
  const zipReader = new ZipReader(new BlobReader(new Blob([blob])));
  const entries = await zipReader.getEntries();
  const names = entries.map((e) => e.filename);
  const entryText = async (name) => {
    const entry = entries.find((e) => e.filename === name);
    assert.ok(entry, `${name} should exist`);
    return entry.getData(new TextWriter());
  };
  const readJson = async (name) => JSON.parse(await entryText(name));
  const readLines = async (name) =>
    (await entryText(name)).split("\n").filter(Boolean).map(JSON.parse);

  // Each family is a header plus its chunks, never a per-object entry.
  for (const [family, id, path] of [
    ["components", componentId, `files/${fileId}/components`],
    ["colors", colorId, `files/${fileId}/colors`],
    ["typographies", typographyId, `files/${fileId}/typographies`],
    ["media", fileMediaId, `files/${fileId}/media`],
  ]) {
    assert.ok(names.includes(`${path}.json`), `${family}.json should exist`);
    assert.ok(names.includes(`${path}/chunks/0.json`),
              `${family} chunks should exist`);
    assert.equal((await readJson(`${path}.json`)).chunks, 1,
                 `${family} names its chunks`);
    const lines = await readLines(`${path}/chunks/0.json`);
    assert.equal(lines.length, 1, `${family} carries one object`);
    assert.equal(lines[0][0], id, `${family} is keyed by the object id`);
    assert.ok(!names.includes(`${path}/${id}.json`),
              `${family} writes no per-object entry`);
  }

  // The storage objects travel packed at the top level.
  assert.ok(names.includes("objects.json"), "objects.json should exist");
  assert.equal((await readJson("objects.json")).chunks, 1);
  const objects = await readLines("objects/chunks/0.json");
  assert.equal(objects.length, 1, "one storage object");
  assert.ok(objects[0][1].id, "the storage object carries its id");
  assert.ok(!names.some((n) => n.startsWith("objects/") && n.endsWith(".json")
                                && !n.startsWith("objects/chunks/")),
            "no per-object metadata entry");

  await zipReader.close();
});

test("export places every media under its own file", async () => {
  const context = penpot.createBuildContext();
  const png = Buffer.from(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
    "base64",
  );
  const addMedia = (name) =>
    context.addFileMedia({name, width: 1, height: 1},
                         new Blob([png], {type: "image/png"}));

  const fileA = context.addFile({name: "two media"});
  context.addPage({name: "page a"});
  const mediaA1 = addMedia("a1.png");
  const mediaA2 = addMedia("a2.png");

  const fileB = context.addFile({name: "no media"});
  context.addPage({name: "page b"});

  const fileC = context.addFile({name: "one media"});
  context.addPage({name: "page c"});
  const mediaC = addMedia("c1.png");

  for (const version of [1, 2]) {
    const blob = await penpot.exportAsBlob(context, {version});
    const zipReader = new ZipReader(new BlobReader(new Blob([blob])));
    const entries = await zipReader.getEntries();
    const names = entries.map((e) => e.filename);
    const entryText = async (name) => {
      const entry = entries.find((e) => e.filename === name);
      assert.ok(entry, `${name} should exist`);
      return entry.getData(new TextWriter());
    };

    // No media entry travels under a file that has none.
    assert.ok(!names.some((n) => n.includes("/media") && n.includes(fileB)),
              `version ${version}: the file without media writes no family`);

    if (version === 2) {
      const lines = async (fileId) =>
        (await entryText(`files/${fileId}/media/chunks/0.json`))
          .split("\n").filter(Boolean).map(JSON.parse);

      const linesA = await lines(fileA);
      const linesC = await lines(fileC);

      assert.deepEqual(linesA.map(([id]) => id).sort(),
                       [mediaA1, mediaA2].sort(),
                       "both media of the first file travel in its chunk");
      assert.deepEqual(linesC.map(([id]) => id), [mediaC],
                       "the third file carries its own media");
      assert.equal(JSON.parse(await entryText(`files/${fileA}/media.json`)).chunks, 1);
      assert.equal(JSON.parse(await entryText(`files/${fileC}/media.json`)).chunks, 1);
    } else {
      const mediaNames = names.filter((n) => n.includes("/media/"));
      assert.deepEqual(
        mediaNames.sort(),
        [`files/${fileA}/media/${mediaA1}.json`,
         `files/${fileA}/media/${mediaA2}.json`,
         `files/${fileC}/media/${mediaC}.json`].sort(),
        "every media is written once, under its own file",
      );
    }

    assert.ok(!names.includes(`files/${fileB}/media.json`),
              `version ${version}: no empty family`);

    await zipReader.close();
  }
});

test("addFileMedia refuses media that would leave invalid state", () => {
  const png = Buffer.from(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
    "base64",
  );
  const blob = () => new Blob([png], {type: "image/png"});
  const isInvalid = (code) => (error) =>
    error.type === "validation" && error.code === code;

  // A media belongs to a file: there is no current file yet.
  const empty = penpot.createBuildContext();
  assert.throws(
    () => empty.addFileMedia({name: "orphan.png", width: 1, height: 1}, blob()),
    isInvalid("media-without-file"),
  );

  const context = penpot.createBuildContext();
  context.addFile({name: "a"});
  context.addPage({name: "pa"});
  const firstId = context.addFileMedia(
    {name: "one.png", width: 1, height: 1},
    blob(),
  );

  // The same link id cannot be used twice, in the same file or in another.
  assert.throws(
    () => context.addFileMedia(
      {id: firstId, name: "again.png", width: 1, height: 1}, blob()),
    isInvalid("media-id-in-use"),
  );

  context.addFile({name: "b"});
  context.addPage({name: "pb"});
  assert.throws(
    () => context.addFileMedia(
      {id: firstId, name: "elsewhere.png", width: 1, height: 1}, blob()),
    isInvalid("media-id-in-use"),
  );

  const refused = context.getInternalState();
  assert.deepEqual(Object.keys(refused.fileMedia), [firstId],
                   "a refused call adds nothing to the state");

  // A fresh id in the second file is accepted and lands under it.
  const secondId = context.addFileMedia(
    {name: "two.png", width: 1, height: 1},
    blob(),
  );
  assert.notEqual(secondId, firstId);

  const after = context.getInternalState();
  assert.equal(Object.keys(after.fileMedia).length, 2);
  assert.equal(Object.keys(after.fileMediaByFile).length, 2,
               "each media belongs to its own file");
});

test("export legacy format produces per-shape entries", async () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "test file"});
  const pageId = context.addPage({name: "test page"});

  context.addRect({name: "rect1", x: 100, y: 200, width: 50, height: 30});

  const blob = await penpot.exportAsBlob(context, {version: 1});

  const zipReader = new ZipReader(new BlobReader(new Blob([blob])));
  const entries = await zipReader.getEntries();

  const manifestEntry = entries.find(e => e.filename === "manifest.json");
  assert.ok(manifestEntry, "manifest should exist");

  const manifest = JSON.parse(await manifestEntry.getData(new TextWriter()));
  assert.equal(manifest.version, 1);

  const pageEntry = entries.find(e =>
    e.filename === `files/${fileId}/pages/${pageId}.json`);
  assert.ok(pageEntry, "page entry should exist");

  const pageData = JSON.parse(await pageEntry.getData(new TextWriter()));
  assert.ok(!pageData.objects, "legacy page should not contain objects");

  const shapeEntries = entries.filter(e =>
    e.filename.startsWith(`files/${fileId}/pages/${pageId}/`) &&
    e.filename !== `files/${fileId}/pages/${pageId}.json`);
  assert.ok(shapeEntries.length > 0, "should have per-shape entries");

  await zipReader.close();
});

test("export default format produces per-shape entries", async () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "test file"});
  const pageId = context.addPage({name: "test page"});

  context.addRect({name: "rect1", x: 100, y: 200, width: 50, height: 30});

  const blob = await penpot.exportAsBlob(context);

  const zipReader = new ZipReader(new BlobReader(new Blob([blob])));
  const entries = await zipReader.getEntries();

  const manifest = JSON.parse(
    await entries.find(e => e.filename === "manifest.json")
                   .getData(new TextWriter()));
  assert.equal(manifest.version, 1);

  const shapeEntries = entries.filter(e =>
    e.filename.startsWith(`files/${fileId}/pages/${pageId}/`) &&
    e.filename !== `files/${fileId}/pages/${pageId}.json`);
  assert.ok(shapeEntries.length > 0,
            "default (legacy) should have per-shape entries");

  await zipReader.close();
});
