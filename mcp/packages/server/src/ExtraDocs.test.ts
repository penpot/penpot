import assert from "node:assert/strict";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, beforeEach, test } from "node:test";
import { ApiDocs } from "./ApiDocs";
import { ExtraDocs } from "./ExtraDocs";
import { PenpotMcpServer } from "./PenpotMcpServer";

const motionTypes = [
    "MotionTimeline:",
    "  overview: |-",
    "    interface MotionTimeline { duration: number; }",
    "  members:",
    "    Properties:",
    "      duration: The length of the timeline, in milliseconds.",
    "",
].join("\n");

let folder: string;
let previousEnv: NodeJS.ProcessEnv;

beforeEach(() => {
    folder = mkdtempSync(join(tmpdir(), "penpot-extra-docs-"));
    previousEnv = { ...process.env };
    process.env.PENPOT_MCP_WEBSOCKET_PORT = "0";
    process.env.PENPOT_MCP_DEVENV = "false";
    process.env.PENPOT_MCP_REPL_ENABLE = "false";
    delete process.env.PENPOT_MCP_REDIS_URI;
    delete process.env.PENPOT_MCP_EXTRA_DOCS_DIR;
});

afterEach(() => {
    process.env = previousEnv;
    rmSync(folder, { recursive: true, force: true });
});

test("no folder, no extra documentation", () => {
    const docs = ExtraDocs.load(undefined);
    assert.deepEqual(docs.instructions, []);
    assert.deepEqual(docs.apiTypes, []);
    assert.deepEqual(ExtraDocs.load(join(folder, "missing")).instructions, []);
});

test("instructions and API types are read in name order, and bad files skipped", () => {
    writeFileSync(join(folder, "b-motion.md"), "## Motion\n\nUse the timeline.\n");
    writeFileSync(join(folder, "a-notes.md"), "## Notes\n");
    writeFileSync(join(folder, "motion.yml"), motionTypes);
    writeFileSync(join(folder, "broken.yml"), "- a list\n");
    writeFileSync(join(folder, "other.txt"), "ignored");
    const docs = ExtraDocs.load(folder);
    assert.deepEqual(docs.instructions, ["## Notes", "## Motion\n\nUse the timeline."]);
    assert.deepEqual(Object.keys(docs.apiTypes[0]), ["MotionTimeline"]);
    assert.equal(docs.apiTypes.length, 1);
    assert.equal(docs.extendOverview("Overview\n"), "Overview\n\n## Notes\n\n## Motion\n\nUse the timeline.\n");
});

test("extra API types join core's, which keep their own definitions", () => {
    const core = new ApiDocs();
    const docs = new ApiDocs([
        { MotionTimeline: { overview: "interface MotionTimeline {}", members: {} } },
        { Penpot: { overview: "replaced", members: {} } },
    ]);
    assert.equal(docs.getTypeCount(), core.getTypeCount() + 1);
    assert.equal(docs.getType("motiontimeline")?.getOverviewText(), "interface MotionTimeline {}");
    assert.equal(docs.getType("Penpot")?.getOverviewText(), core.getType("Penpot")?.getOverviewText());
});

test("the server's overview holds the extra instructions and lists the extra types", async () => {
    writeFileSync(join(folder, "motion.md"), "## Motion\n\nUse the timeline.\n");
    writeFileSync(join(folder, "motion.yml"), motionTypes);
    process.env.PENPOT_MCP_EXTRA_DOCS_DIR = folder;
    const server = new PenpotMcpServer(false);
    try {
        const overview = server.getHighLevelOverviewInstructions();
        assert.ok(overview.endsWith("## Motion\n\nUse the timeline.\n"));
        assert.match(overview, /MotionTimeline/);
    } finally {
        await server.stop();
    }
});
