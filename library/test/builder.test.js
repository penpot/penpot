import assert from "node:assert/strict";
import test from "node:test";
import * as fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { ZipReader, Uint8ArrayReader, TextWriter } from "@zip.js/zip.js";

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

test("addPage preserves a valid flow map and exports it after adding the boards", async () => {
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

  const page = await readExportedPage(await penpot.exportAsBytes(context), fileId, pageId);
  assert.deepEqual(page.flows, expected);
});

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

test("exportStream reports no progress and writes no bytes when a flow is invalid", async () => {
  const context = penpot.createBuildContext();
  context.addFile({name: "file"});
  context.addPage({name: "page", flows: {[flowId]: flow}});
  const progress = [];
  let writtenBytes = 0;
  const stream = new WritableStream({
    write(chunk) { writtenBytes += chunk.byteLength; },
  });

  const result = penpot.exportStream(context, stream, {
    onProgress: ({path}) => progress.push(path),
  });
  assert.equal(typeof result.then, "function");
  await assert.rejects(result, isFlowValidationError);
  assert.equal(writtenBytes, 0);
  assert.deepEqual(progress, []);
  assert.equal(stream.locked, false);
});

test("export ignores mutations made after capturing the validated flow snapshot", async () => {
  const context = penpot.createBuildContext();
  const fileId = context.addFile({name: "file"});
  const keptPageId = context.addPage({name: "Kept", flows: {[flowId]: flow}});
  context.addBoard({id: boardId});
  context.closeBoard();
  context.closePage();
  const paths = [];

  const result = penpot.exportAsBytes(context, {
    onProgress: ({path}) => paths.push(path),
  });
  const addedPageId = context.addPage({name: "Added later", flows: {[flowId]: flow}});
  const page = await readExportedPage(await result, fileId, keptPageId);

  assert.deepEqual(page.flows, {[flowId]: flow});
  assert.equal(paths.includes(`files/${fileId}/pages/${addedPageId}.json`), false);
});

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
