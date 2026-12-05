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
