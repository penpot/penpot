import assert from "node:assert/strict";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, beforeEach, test } from "node:test";
import { Client, StreamableHTTPClientTransport } from "@modelcontextprotocol/client";
import { PenpotMcpServer } from "../PenpotMcpServer";
import { ExtraTool, ExtraToolDefinition } from "./ExtraTool";

const listNotes = [
    "name: notes-list",
    "description: Lists the notes of the page.",
    "params:",
    "  pageId:",
    "    type: string",
    "    description: The page, the current one when left out.",
    "    optional: true",
    "  limit:",
    "    type: number",
    "    description: How many notes to return.",
    "code: |",
    "  return penpot.experiments.notes.list(args.pageId, args.limit);",
    "",
].join("\n");

let folder: string;
let previousEnv: NodeJS.ProcessEnv;
let server: PenpotMcpServer | undefined;
let client: Client | undefined;
let nextPort = 17_800;

beforeEach(() => {
    folder = mkdtempSync(join(tmpdir(), "penpot-extra-tools-"));
    previousEnv = { ...process.env };
    process.env.PENPOT_MCP_SERVER_HOST = "127.0.0.1";
    process.env.PENPOT_MCP_SERVER_PORT = String(nextPort++);
    process.env.PENPOT_MCP_WEBSOCKET_PORT = "0";
    process.env.PENPOT_MCP_DEVENV = "false";
    process.env.PENPOT_MCP_REPL_ENABLE = "false";
    delete process.env.PENPOT_MCP_REDIS_URI;
    delete process.env.PENPOT_MCP_BACKEND_URI;
    delete process.env.PENPOT_MCP_EXTRA_TOOLS_DIR;
});

afterEach(async () => {
    await client?.close();
    await server?.stop();
    client = undefined;
    server = undefined;
    process.env = previousEnv;
    rmSync(folder, { recursive: true, force: true });
});

async function listTools() {
    server = new PenpotMcpServer(false);
    await server.start();
    client = new Client({ name: "extra-tools-test", version: "1" });
    await client.connect(new StreamableHTTPClientTransport(new URL(`http://127.0.0.1:${server.port}/mcp`)));
    return (await client.listTools()).tools;
}

test("a definition reads its name, description, params and code", () => {
    const definition = ExtraToolDefinition.parse(listNotes);
    assert.equal(definition.name, "notes-list");
    assert.equal(definition.description, "Lists the notes of the page.");
    assert.deepEqual([...definition.params.keys()], ["pageId", "limit"]);
    assert.equal(definition.params.get("pageId")?.optional, true);
    assert.equal(definition.params.get("limit")?.optional, false);
});

test("a call's code binds only the tool's params as args", () => {
    const definition = ExtraToolDefinition.parse(listNotes);
    assert.equal(
        definition.toCode({ limit: 3, sessionId: "s1", other: true }),
        'const args = {"limit":3};\nreturn penpot.experiments.notes.list(args.pageId, args.limit);\n'
    );
});

test("malformed definitions are rejected", () => {
    assert.throws(() => ExtraToolDefinition.parse(listNotes.replace("notes-list", "Notes List")), /name must be/);
    assert.throws(() => ExtraToolDefinition.parse(listNotes.replace("type: number", "type: date")), /needs a type/);
    assert.throws(() => ExtraToolDefinition.parse(listNotes.replace("  limit:", "  sessionId:")), /reserved/);
    assert.throws(() => ExtraToolDefinition.parse("name: a\ndescription: b\n"), /code can't be empty/);
});

test("loading skips malformed files and taken names", () => {
    writeFileSync(join(folder, "a.yaml"), listNotes);
    writeFileSync(join(folder, "b.yaml"), "name: [\n");
    writeFileSync(join(folder, "c.yaml"), listNotes.replace("notes-list", "execute_code"));
    writeFileSync(join(folder, "d.yaml"), listNotes);
    writeFileSync(join(folder, "notes.txt"), "not a tool");
    const definitions = ExtraTool.loadDefinitions(folder, new Set(["execute_code"]));
    assert.deepEqual(
        definitions.map((definition) => definition.name),
        ["notes-list"]
    );
});

test("nothing loads without a folder or from a missing one", () => {
    assert.deepEqual(ExtraTool.loadDefinitions(undefined, new Set()), []);
    assert.deepEqual(ExtraTool.loadDefinitions(join(folder, "missing"), new Set()), []);
});

test("the server lists the extra tools with their schema", async () => {
    writeFileSync(join(folder, "notes-list.yaml"), listNotes);
    process.env.PENPOT_MCP_EXTRA_TOOLS_DIR = folder;
    const tool = (await listTools()).find((tool) => tool.name === "notes-list");
    assert.ok(tool);
    assert.equal(tool.description, "Lists the notes of the page.");
    assert.deepEqual(tool.inputSchema.required, ["limit"]);
    assert.deepEqual(Object.keys(tool.inputSchema.properties ?? {}).sort(), ["limit", "pageId", "sessionId"]);
});

test("the server lists no extra tool without the folder", async () => {
    writeFileSync(join(folder, "notes-list.yaml"), listNotes);
    const tools = await listTools();
    assert.ok(!tools.some((tool) => tool.name === "notes-list"));
    assert.ok(tools.some((tool) => tool.name === "execute_code"));
});
