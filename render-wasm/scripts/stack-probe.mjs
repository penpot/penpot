// Reports how much stack a release build uses on deeply nested shapes, and
// hashes a few PNG exports so two builds can be compared byte for byte.
//
// Usage: node scripts/stack-probe.mjs [dir with render-wasm.js and .wasm]
import { createHash } from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const dir = path.resolve(process.argv[2] ?? path.join(here, "../../frontend/resources/public/js"));
const DEPTHS = [10, 100, 1000];
// Every bool recomputes the ones inside it, so 1,000 take minutes.
const BOOL_DEPTHS = [10, 100, 300];
const PAINT = 0xa5;
const FILL_SIZE = 160;
const TYPES = { frame: 0, group: 1, bool: 2, rect: 3 };

// The glue is an ES module, whatever the package.json next to it says.
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "stack-probe-"));
const glue = path.join(tmp, "render-wasm.mjs");
fs.copyFileSync(path.join(dir, "render-wasm.js"), glue);
const { default: createModule } = await import(pathToFileURL(glue));
fs.rmSync(tmp, { recursive: true });
const wasmBinary = fs.readFileSync(path.join(dir, "render-wasm.wasm"));

const uuid = (n) => [0, 0, 0, n];
const u32 = (...values) => Buffer.from(Uint32Array.from(values).buffer);
const f32 = (...values) => Buffer.from(Float32Array.from(values).buffer);
const flag = (value) => Buffer.from([value, 0, 0, 0]);
const solid = (color) => Buffer.concat([u32(0, color)], FILL_SIZE);

// Mirrors the layout documented in src/wasm/shapes/upload_batch.rs.
function encodeShape(shape) {
  const { id, parent = 0, type, rect = [0, 0, 100, 100], opacity = 1 } = shape;
  const sections = [
    [0x01, shape.children && [u32(shape.children.length), ...shape.children.map((c) => u32(...uuid(c)))]],
    [0x02, shape.blur && [flag(0), f32(shape.blur)]],
    [0x04, shape.backgroundBlur && [flag(0), f32(shape.backgroundBlur)]],
    [0x08, shape.shadow && [u32(1, 0xff000000), f32(shape.shadow.blur, shape.shadow.spread, 6, 6), flag(0)]],
    [0x10, shape.masked && [flag(1)]],
    [0x20, type === "bool" && [flag(0)]],
    [0x200, shape.fill && [flag(1), solid(shape.fill)]],
    [0x400, shape.stroke && [u32(1), f32(shape.stroke), Buffer.from([0, 2, 0, 0]), f32(0, 0), flag(0), f32(0, 0, 0, 0), solid(0xff0000ff)]],
  ].filter(([, data]) => data);
  return Buffer.concat([
    u32(...uuid(id), ...uuid(parent)),
    Buffer.from([TYPES[type], shape.clip ? 1 : 0, 3, 0, 0, 0, 0, 0]),
    f32(opacity, 0, 1, 0, 0, 1, 0, 0, ...rect, 0, 0, 0, 0),
    u32(sections.reduce((mask, [bit]) => mask | bit, 0)),
    ...sections.flatMap(([, data]) => data),
  ]);
}

function write(module, bytes) {
  const pointer = module._alloc_bytes(bytes.length);
  module.HEAPU8.set(bytes, pointer);
}

async function load(shapes) {
  const module = await createModule({ wasmBinary, print() {}, printErr() {} });
  module._init_headless(1, 1);
  const payloads = shapes.map(encodeShape).flatMap((payload) => [u32(payload.length), payload]);
  write(module, Buffer.concat([u32(shapes.length), ...payloads]));
  module._set_shapes_batch();
  return module;
}

function nested(depth, type) {
  const shapes = [];
  for (let id = 1; id <= depth; id++) {
    shapes.push({ id, parent: id - 1, type, children: [id + 1] });
  }
  shapes.push({ id: depth + 1, parent: depth, type: "rect", fill: 0xffff0000 });
  return shapes;
}

// Bytes of stack `call` uses: paint the stack, then look for the lowest change.
function stackUse(module, call) {
  const top = module.stackSave();
  // With --stack-first the stack starts at 0. Older builds have 64 KB.
  const low = top === 1024 * 1024 ? 0 : top - 64 * 1024;
  module.HEAPU8.fill(PAINT, low, top);
  try {
    call();
  } catch (error) {
    return `fails: ${error.message}`;
  }
  let position = low;
  while (position < top && module.HEAPU8[position] === PAINT) position++;
  return position === low ? "overflow" : top - position;
}

const moveInnermost = (module, depth) => {
  write(module, Buffer.concat([u32(...uuid(depth + 1)), f32(1, 0, 0, 1, 5, 5), flag(1)]));
  module._propagate_modifiers(0);
};
const WALKS = {
  "raster, groups": ["group", (m) => m._render_shape_raster(...uuid(1), 1, 0)],
  "raster, boards": ["frame", (m) => m._render_shape_raster(...uuid(1), 1, 0)],
  "pdf, groups": ["group", (m) => m._render_shape_pdf(...uuid(1))],
  "pdf, boards": ["frame", (m) => m._render_shape_pdf(...uuid(1))],
  "svg, boards": ["frame", (m) => m._render_shape_svg(...uuid(1), 1)],
  "move in nested bools": ["bool", moveInnermost],
};

const RED = 0xffff0000;
const GREEN = 0xff00ff00;
const leaf = (id, parent, rect, extra) => ({ id, parent, type: "rect", rect, fill: RED, ...extra });
const SCENES = {
  "masked group with shadow": [
    { id: 1, type: "group", masked: true, children: [2, 3], shadow: { blur: 4, spread: 0 } },
    leaf(2, 1, [20, 20, 70, 70]),
    leaf(3, 1, [0, 0, 60, 60], { fill: GREEN }),
  ],
  "opacity and layer blur": [
    { id: 1, type: "group", children: [2, 3], opacity: 0.5, blur: 5 },
    leaf(2, 1, [0, 0, 60, 60]),
    leaf(3, 1, [30, 30, 90, 90], { fill: GREEN }),
  ],
  "clipped board with outer stroke": [
    { id: 1, type: "frame", clip: true, children: [2], fill: GREEN, stroke: 6 },
    leaf(2, 1, [50, 50, 150, 150]),
  ],
  "nested shadows with spread": [
    { id: 1, type: "group", children: [2], shadow: { blur: 4, spread: 3 } },
    { id: 2, parent: 1, type: "frame", children: [3], rect: [0, 0, 80, 80], fill: GREEN, shadow: { blur: 2, spread: 5 } },
    leaf(3, 2, [10, 10, 40, 40], { stroke: 4 }),
  ],
  "inherited group fills": [
    { id: 1, type: "group", children: [2, 4], fill: GREEN },
    { id: 2, parent: 1, type: "frame", children: [3], rect: [0, 0, 50, 50] },
    leaf(3, 2, [0, 0, 30, 30], { fill: 0 }),
    leaf(4, 1, [60, 60, 90, 90], { fill: 0 }),
  ],
  "background blur in a group": [
    { id: 1, type: "group", children: [2, 3] },
    leaf(2, 1, [0, 0, 60, 60]),
    leaf(3, 1, [30, 30, 90, 90], { fill: 0x4000ff00, backgroundBlur: 8 }),
  ],
};

console.log(`Stack bytes at depth ${DEPTHS.join(" / ")} (bools: ${BOOL_DEPTHS.join(" / ")})`);
for (const [name, [type, call]] of Object.entries(WALKS)) {
  const results = [];
  for (const depth of type === "bool" ? BOOL_DEPTHS : DEPTHS) {
    const module = await load(nested(depth, type));
    results.push(stackUse(module, () => call(module, depth)));
  }
  console.log(`  ${name.padEnd(34)}${results.join(" / ")}`);
}

console.log("PNG hashes");
for (const [name, shapes] of Object.entries(SCENES)) {
  const module = await load(shapes);
  const pointer = module._render_shape_raster(...uuid(1), 2, 0);
  const length = module.HEAPU32[pointer >> 2];
  const png = module.HEAPU8.slice(pointer + 12, pointer + 12 + length);
  if (process.env.PROBE_OUT) {
    fs.writeFileSync(path.join(process.env.PROBE_OUT, `${name.replaceAll(" ", "-")}.png`), png);
  }
  console.log(`  ${name.padEnd(34)}${createHash("sha256").update(png).digest("hex").slice(0, 16)}`);
}
