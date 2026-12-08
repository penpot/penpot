const assert = require("node:assert/strict");
const test = require("node:test");
const { mkdtempSync, writeFileSync, readFileSync, rmSync } = require("node:fs");
const { tmpdir } = require("node:os");
const { join } = require("node:path");
const { spawnSync } = require("node:child_process");

/** Runs the actual CLI with a fake package-manager boundary; no install or server is started. */
function bootstrap(args, overrides = {}) {
  const directory = mkdtempSync(join(tmpdir(), "penpot bootstrap "));
  const executable = join(directory, "pnpm stub.cjs");
  const log = join(directory, "calls.jsonl");
  writeFileSync(log, "");
  writeFileSync(executable, `
    const fs = require("node:fs");
    const args = process.argv.slice(2);
    fs.appendFileSync(process.env.BOOTSTRAP_TEST_LOG, JSON.stringify(args) + "\\n");
    if (args.join(" ") === process.env.BOOTSTRAP_TEST_FAIL) process.exit(23);
  `);
  try {
    const result = spawnSync(process.execPath, [join(__dirname, "bootstrap.js"), ...args], {
      env: { ...process.env, PENPOT_MCP_DESKTOP: "false",
        npm_execpath: executable, BOOTSTRAP_TEST_LOG: log, ...overrides },
      encoding: "utf8",
    });
    return { ...result, calls: readFileSync(log, "utf8").trim().split("\n").filter(Boolean).map(JSON.parse) };
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
}

test("ordinary bootstrap preserves install, build and start", () => {
  const result = bootstrap([]);
  assert.equal(result.status, 0, result.stderr);
  assert.deepEqual(result.calls, [["-r", "install"], ["run", "build"], ["run", "start"]]);
});

test("desktop option prepares the app and forwards the mode only to the server", () => {
  const result = bootstrap(["--desktop"]);
  assert.equal(result.status, 0, result.stderr);
  assert.deepEqual(result.calls, [
    ["-r", "install"], ["run", "build"], ["run", "build:desktop"],
    ["--filter", "mcp-server", "run", "start", "--desktop"],
  ]);
});

test("desktop environment option uses the same workflow", () => {
  assert.deepEqual(bootstrap([], { PENPOT_MCP_DESKTOP: "true" }).calls, bootstrap(["--desktop"]).calls);
});

test("a failed build prevents desktop build and server startup", () => {
  const result = bootstrap(["--desktop"], { BOOTSTRAP_TEST_FAIL: "run build" });
  assert.equal(result.status, 23);
  assert.deepEqual(result.calls, [["-r", "install"], ["run", "build"]]);
});

test("failed desktop preparation prevents server startup", () => {
  const result = bootstrap(["--desktop"], { BOOTSTRAP_TEST_FAIL: "run build:desktop" });
  assert.equal(result.status, 23);
  assert.deepEqual(result.calls, [["-r", "install"], ["run", "build"], ["run", "build:desktop"]]);
});

test("help and invalid options do not install anything", () => {
  const help = bootstrap(["--help"]);
  assert.equal(help.status, 0);
  assert.match(help.stdout, /bootstrap \[--desktop\]/);
  assert.deepEqual(help.calls, []);
  const invalid = bootstrap(["--unknown"]);
  assert.equal(invalid.status, 1);
  assert.match(invalid.stderr, /Unknown bootstrap option/);
  assert.deepEqual(invalid.calls, []);
});

test("published launcher forwards desktop mode to the same bootstrap command", () => {
  const { runInNewContext } = require("node:vm");
  const path = require("node:path");
  const commands = [];
  runInNewContext(readFileSync(join(__dirname, "mcp-local.js"), "utf8"), {
    __dirname,
    console: { log() {} },
    process: { argv: ["node", "mcp-local.js", "--desktop"], env: {},
      exit(code) { throw new Error("Unexpected exit: " + code); } },
    require(name) {
      if (name === "child_process") {
        return { execSync(command) { commands.push(command); } };
      }
      if (name === "fs") {
        return { existsSync(file) { return !file.endsWith("pnpm-lock.dist.yaml"); } };
      }
      if (name === "os") { return { homedir: () => "/home/test" }; }
      if (name === "path") { return path; }
      if (name.endsWith("package.json")) {
        return { version: "1.0.0", packageManager: "pnpm@12.21.0+hash" };
      }
      throw new Error("Unexpected import: " + name);
    },
  });
  assert.deepEqual(commands, ["npx -y pnpm@12.21.0 run bootstrap --desktop"]);
});
