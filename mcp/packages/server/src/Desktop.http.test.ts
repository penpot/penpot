import assert from "node:assert/strict";
import { once } from "node:events";
import { afterEach, beforeEach, mock, test } from "node:test";
import { Client, StreamableHTTPClientTransport } from "@modelcontextprotocol/client";
import WebSocket from "ws";
import { PenpotMcpServer } from "./PenpotMcpServer";
import { DesktopApp } from "./DesktopApp";

let previousEnv: NodeJS.ProcessEnv;
let server: PenpotMcpServer | undefined;
let client: Client | undefined;
let socket: WebSocket | undefined;
let nextPort = 18100;
let startupLaunches: Array<{ port: number; requestId?: string }>;
let failStartup: boolean;

beforeEach(() => {
    startupLaunches = [];
    failStartup = false;
    // Replace the native process boundary; the real HTTP callback must already be listening.
    mock.method(DesktopApp.prototype, "launch", async function (this: DesktopApp, port: number, requestId?: string) {
        startupLaunches.push({ port, requestId });
        if (failStartup) {
            throw new Error("Electron unavailable for startup");
        }
        const response = await fetch(`http://127.0.0.1:${port}/desktop/status`, {
            method: "POST",
            headers: { "content-type": "application/json", authorization: `Bearer ${this.token}` },
            body: JSON.stringify({ tabs: [] }),
        });
        assert.equal(response.status, 204);
    });
    previousEnv = { ...process.env };
    process.env.PENPOT_MCP_SERVER_HOST = "127.0.0.1";
    process.env.PENPOT_MCP_SERVER_PORT = String(nextPort++);
    process.env.PENPOT_MCP_WEBSOCKET_PORT = String(nextPort++);
    process.env.PENPOT_MCP_DESKTOP_URL = "https://localhost:3449";
    process.env.PENPOT_MCP_DEVENV = "false";
    process.env.PENPOT_MCP_REPL_ENABLE = "false";
    delete process.env.PENPOT_MCP_REMOTE_MODE;
    delete process.env.PENPOT_MCP_AUTH_URI;
});

afterEach(async () => {
    socket?.terminate();
    await client?.close();
    await server?.stop();
    socket = undefined;
    client = undefined;
    server = undefined;
    process.env = previousEnv;
    mock.restoreAll();
});

async function connect(desktop: boolean): Promise<Client> {
    server = new PenpotMcpServer(false, desktop);
    await server.start();
    client = new Client({ name: "desktop-test", version: "1" });
    await client.connect(new StreamableHTTPClientTransport(new URL(`http://127.0.0.1:${server.port}/mcp`)));
    return client;
}

for (const desktop of [false, true]) {
    test(`HTTP tool discovery gates desktop tools (desktop=${desktop})`, async () => {
        const connected = await connect(desktop);
        const names = (await connected.listTools()).tools.map((tool) => tool.name);
        assert.equal(names.includes("desktop_open_tab"), desktop);
        assert.equal(names.includes("desktop_status"), desktop);
        assert.equal(names.includes("open_tab"), false);
        const overview = await connected.callTool({ name: "high_level_overview", arguments: {} });
        assert.notEqual(overview.isError, true);
        assert.equal(JSON.stringify(overview.content).includes("desktop_open_tab"), desktop);
        if (desktop) {
            assert.equal(server!.desktopApp!.getStatus().state, "running");
            assert.deepEqual(startupLaunches, [{ port: server!.port, requestId: undefined }]);
        } else {
            assert.deepEqual(startupLaunches, []);
        }
    });
}

test("desktop_open_tab reports a usable connection on configured nondefault ports", async (t) => {
    const connected = await connect(true);
    const desktop = server!.desktopApp!;
    // Startup succeeded, but its process may since have been quit by the user.
    // A cached "running" status must never bypass the tool's launch/handoff step.
    assert.equal(desktop.getStatus().state, "running");
    let toolLaunches = 0;
    t.mock.method(desktop, "launch", async (port: number, id: string) => {
        toolLaunches++;
        assert.ok(id);
        assert.equal(port, server!.port);
        assert.equal(desktop.webSocketUrl, `ws://127.0.0.1:${server!.webSocketPort}`);
        // Native status may arrive before the socket handshake; the tool must await both.
        const response = await fetch(`http://127.0.0.1:${port}/desktop/status`, {
            method: "POST",
            headers: { "content-type": "application/json", authorization: `Bearer ${desktop.token}` },
            body: JSON.stringify({ tabs: [], requests: [{ id, sessionId: "new-tab-session" }] }),
        });
        assert.equal(response.status, 204);
        socket = new WebSocket(desktop.webSocketUrl, { origin: "https://localhost:3449" });
        await once(socket, "open");
        const initialized = once(socket, "message");
        socket.send(
            JSON.stringify({
                type: "initialize",
                session: { sessionId: "new-tab-session", fileId: null, fileName: null },
            })
        );
        await initialized;
    });
    const result = await connected.callTool({ name: "desktop_open_tab", arguments: {} });
    assert.notEqual(result.isError, true);
    assert.equal(toolLaunches, 1);
    assert.deepEqual(result.content, [{ type: "text", text: '{"sessionId":"new-tab-session"}' }]);
    assert.ok(server!.pluginBridge.getUserConnections(null)?.get("new-tab-session"));
});

test("desktop startup failure leaves MCP available and a later tool request retries launch", async (t) => {
    failStartup = true;
    const connected = await connect(true);
    assert.equal(server!.desktopApp!.getStatus().state, "launch-failed");
    const status = await connected.callTool({ name: "desktop_status", arguments: {} });
    assert.notEqual(status.isError, true);
    assert.match(JSON.stringify(status.content), /Electron unavailable for startup/);
    let retried = false;
    t.mock.method(server!.desktopApp!, "launch", async (_port: number, id: string) => {
        retried = true;
        server!.desktopApp!.receive(server!.desktopApp!.token, {
            tabs: [],
            requests: [{ id, error: "login_required: Ask the user to log in." }],
        });
    });
    const result = await connected.callTool({ name: "desktop_open_tab", arguments: {} });
    assert.equal(retried, true);
    assert.match(JSON.stringify(result.content), /login_required/);
    assert.equal(server!.desktopApp!.getStatus().state, "running");
});

test("desktop_open_tab exposes missing login as a tool error without a plugin connection", async (t) => {
    const connected = await connect(true);
    const desktop = server!.desktopApp!;
    t.mock.method(desktop, "launch", async (_port: number, id: string) => {
        desktop.receive(desktop.token, {
            tabs: [],
            requests: [{ id, error: "login_required: Ask the user to log in and confirm when finished." }],
        });
    });
    const result = await connected.callTool({ name: "desktop_open_tab", arguments: {} });
    assert.equal(result.isError, true);
    assert.match(JSON.stringify(result.content), /login_required/);
});
