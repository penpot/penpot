import assert from "node:assert/strict";
import { request as httpRequest } from "node:http";
import { once } from "node:events";
import { afterEach, beforeEach, test } from "node:test";
import { WebSocket } from "ws";
import { type CallToolResult, Client, StreamableHTTPClientTransport } from "@modelcontextprotocol/client";
import { PenpotMcpServer } from "./PenpotMcpServer";
import { FakeMcpTokenAuthority } from "./FakeMcpTokenAuthority";
import { TokenVerifier } from "./TokenVerifier";

let server: PenpotMcpServer;
let authority: FakeMcpTokenAuthority;
let now: number;
let baseUrl: string;
let previousEnv: NodeJS.ProcessEnv;
let nextPort = 16_500;

beforeEach(async () => {
    previousEnv = { ...process.env };
    process.env.PENPOT_MCP_SERVER_HOST = "127.0.0.1";
    process.env.PENPOT_MCP_SERVER_PORT = String(nextPort++);
    process.env.PENPOT_MCP_WEBSOCKET_PORT = "0";
    process.env.PENPOT_MCP_DEVENV = "false";
    process.env.PENPOT_MCP_REPL_ENABLE = "false";
    delete process.env.PENPOT_MCP_REDIS_URI;
    delete process.env.PENPOT_MCP_AUTH_URI;
    delete process.env.PENPOT_MCP_ALLOWED_HOSTS;
    delete process.env.PENPOT_MCP_ALLOW_STREAM_URL_TOKEN;
    delete process.env.PENPOT_MCP_ALLOW_PLUGIN_URL_TOKEN;
    delete process.env.PENPOT_TRUSTED_ORIGINS;
    process.env.PENPOT_PUBLIC_URI = "https://penpot.example.com";
    // the fake backend knows two users and nobody else
    authority = new FakeMcpTokenAuthority("alice", "bob");
    now = Date.now();
    server = new PenpotMcpServer(true, new TokenVerifier(authority, () => now));
    baseUrl = `http://127.0.0.1:${server.port}`;
    await server.start();
});

afterEach(async () => {
    await server?.stop();
    process.env = previousEnv;
});

async function modernRequest(method: string, params: Record<string, unknown> = {}, query = "", bearer?: string) {
    return fetch(`${baseUrl}/mcp${query}`, {
        method: "POST",
        headers: {
            "Content-Type": "application/json",
            Accept: "application/json, text/event-stream",
            "MCP-Protocol-Version": "2026-07-28",
            "Mcp-Method": method,
            ...(bearer ? { Authorization: `Bearer ${bearer}` } : {}),
            ...(typeof params.name === "string" ? { "Mcp-Name": params.name } : {}),
        },
        body: JSON.stringify({
            jsonrpc: "2.0",
            id: 1,
            method,
            params: {
                ...params,
                _meta: {
                    "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                    "io.modelcontextprotocol/clientInfo": { name: "penpot-test", version: "1" },
                    "io.modelcontextprotocol/clientCapabilities": {},
                },
            },
        }),
    });
}

test("serves repeated modern client requests without allocating a session", async () => {
    const client = new Client(
        { name: "modern-test", version: "1" },
        { versionNegotiation: { mode: { pin: "2026-07-28" } } }
    );
    const transport = new StreamableHTTPClientTransport(new URL(`${baseUrl}/mcp`));
    try {
        await client.connect(transport);
        for (let i = 0; i < 2; i++) {
            const result = await client.listTools();
            assert.equal(transport.sessionId, undefined);
            const tool = result.tools.find((tool) => tool.name === "execute_code");
            assert.ok(tool);
            assert.equal(tool.inputSchema.type, "object");
            assert.deepEqual(tool.inputSchema.required, ["code"]);
        }
    } finally {
        await client.close();
    }
});

test("isolates user tokens across overlapping tool calls with the same request ID", async (t) => {
    let release!: () => void;
    const bothStarted = new Promise<void>((resolve) => {
        release = resolve;
    });
    let started = 0;
    t.mock.method(server.pluginBridge, "executePluginTask", async () => {
        if (++started === 2) release();
        await bothStarted;
        return { data: server.getSessionContext()?.userToken ?? null };
    });

    const results = await Promise.all(
        ["alice", "bob"].map(async (token) => {
            const response = await modernRequest(
                "tools/call",
                {
                    name: "execute_code",
                    arguments: { code: "return 1;" },
                },
                "",
                token
            );
            const body = (await response.json()) as { result: CallToolResult };
            assert.equal(response.status, 200, JSON.stringify(body));
            const content = body.result.content[0];
            assert.equal(content.type, "text");
            return JSON.parse(content.text);
        })
    );
    assert.deepEqual(results, ["alice", "bob"]);
    assert.equal(server.getSessionContext(), undefined);
});

test("passes an explicit Penpot session ID from the tool call to plugin dispatch", async (t) => {
    t.mock.method(server.pluginBridge, "executePluginTask", async (_task: unknown, sessionId?: string) => ({
        data: sessionId,
    }));
    const response = await modernRequest(
        "tools/call",
        {
            name: "execute_code",
            arguments: { code: "return penpot.currentFile.id;", sessionId: "chosen-tab" },
        },
        "",
        "alice"
    );
    assert.equal(response.status, 200);
    const body = await response.json();
    assert.match(JSON.stringify(body), /chosen-tab/);
});

test("accepts tool calls with request bodies larger than 100 KiB", async (t) => {
    t.mock.method(server.pluginBridge, "executePluginTask", async () => ({ data: "ok" }));
    const code = `return "${"x".repeat(200_000)}".length;`;
    const response = await modernRequest("tools/call", { name: "execute_code", arguments: { code } });
    assert.equal(response.status, 200);
});

test("supports older Streamable HTTP clients without allocating a session", async () => {
    const client = new Client({ name: "legacy-test", version: "1" });
    const transport = new StreamableHTTPClientTransport(new URL(`${baseUrl}/mcp`));
    try {
        await client.connect(transport);
        assert.equal(transport.sessionId, undefined);
        const result = await client.listTools();
        assert.ok(result.tools.some((tool) => tool.name === "execute_code"));
    } finally {
        await client.close();
    }
});

test("OAuth challenges missing credentials and accepts bearer tokens, and query tokens only when allowed", async () => {
    await server.stop();
    process.env.PENPOT_MCP_AUTH_URI = "https://penpot.example/api/mcp/oauth";
    server = new PenpotMcpServer(true, new TokenVerifier(authority));
    await server.start();

    const missing = await modernRequest("tools/list");
    assert.equal(missing.status, 401);
    assert.match(missing.headers.get("www-authenticate") ?? "", /resource_metadata=/);

    const refused = await modernRequest("tools/list", {}, "?userToken=alice");
    assert.equal(refused.status, 401);
    assert.match(((await refused.json()) as { error_description: string }).error_description, /Authorization: Bearer/);

    const bearer = new Client({ name: "oauth-test", version: "1" });
    const bearerTransport = new StreamableHTTPClientTransport(new URL(`${baseUrl}/mcp`), {
        requestInit: { headers: { Authorization: "Bearer alice" } },
    });
    try {
        await bearer.connect(bearerTransport);
        const result = await bearer.listTools();
        assert.ok(result.tools.some((tool) => tool.name === "execute_code"));
    } finally {
        await bearer.close();
    }

    await server.stop();
    process.env.PENPOT_MCP_SERVER_PORT = String(nextPort++);
    process.env.PENPOT_MCP_ALLOW_STREAM_URL_TOKEN = "true";
    server = new PenpotMcpServer(true, new TokenVerifier(authority));
    baseUrl = `http://127.0.0.1:${server.port}`;
    await server.start();
    const query = new Client({ name: "oauth-test-query", version: "1" });
    const queryTransport = new StreamableHTTPClientTransport(new URL(`${baseUrl}/mcp?userToken=alice`));
    try {
        await query.connect(queryTransport);
        const result = await query.listTools();
        assert.ok(result.tools.some((tool) => tool.name === "execute_code"));
    } finally {
        await query.close();
    }
});

/**
 * Posts an MCP initialize request with the given extra headers and returns the response status.
 *
 * Uses `node:http`, since `fetch` does not let the caller set the `Host` header.
 */
function initializeStatus(headers: Record<string, string>): Promise<number> {
    const body = JSON.stringify({
        jsonrpc: "2.0",
        id: 1,
        method: "initialize",
        params: {
            protocolVersion: "2025-06-18",
            capabilities: {},
            clientInfo: { name: "guard-test", version: "1" },
        },
    });
    return new Promise((resolve, reject) => {
        const req = httpRequest(
            `${baseUrl}/mcp`,
            {
                method: "POST",
                headers: {
                    "Content-Type": "application/json",
                    Accept: "application/json, text/event-stream",
                    ...headers,
                },
            },
            (res) => {
                res.resume();
                resolve(res.statusCode!);
            }
        );
        req.on("error", reject);
        req.end(body);
    });
}

for (const remoteMode of [undefined, "true"]) {
    test(`single-user mode rejects requests from foreign hosts and origins (remote mode: ${remoteMode})`, async () => {
        await server.stop();
        if (remoteMode === undefined) {
            delete process.env.PENPOT_MCP_REMOTE_MODE;
        } else {
            process.env.PENPOT_MCP_REMOTE_MODE = remoteMode;
        }
        delete process.env.PENPOT_MCP_ALLOWED_HOSTS;
        server = new PenpotMcpServer(false);
        await server.start();

        assert.equal(await initializeStatus({ Host: `attacker.example:${server.port}` }), 403);
        assert.equal(
            await initializeStatus({ Host: `localhost:${server.port}`, Origin: "https://attacker.example" }),
            403
        );
        assert.equal(await initializeStatus({ Host: `localhost:${server.port}` }), 200);
        assert.equal(
            await initializeStatus({ Host: `127.0.0.1:${server.port}`, Origin: "http://localhost:4400" }),
            200
        );
    });
}

test("multi-user mode accepts only the public host and loopback by default", async () => {
    assert.equal(await initializeStatus({ Host: `penpot.example.com`, Origin: "https://penpot.example.com" }), 200);
    assert.equal(await initializeStatus({ Host: `127.0.0.1:${server.port}` }), 200);
    assert.equal(
        await initializeStatus({ Host: `evil.attacker.example`, Origin: "https://evil.attacker.example" }),
        403
    );
    assert.equal(await initializeStatus({ Host: `penpot.example.com`, Origin: "https://evil.attacker.example" }), 403);
});

test("multi-user mode still allows any host when PENPOT_MCP_ALLOWED_HOSTS is explicitly the wildcard", async () => {
    await server.stop();
    process.env.PENPOT_MCP_ALLOWED_HOSTS = "*";
    server = new PenpotMcpServer(true, new TokenVerifier(authority));
    await server.start();
    assert.equal(
        await initializeStatus({ Host: `evil.attacker.example`, Origin: "https://evil.attacker.example" }),
        200
    );
});

test("refuses to start in multi-user mode without a way to verify tokens with the backend", async () => {
    delete process.env.PENPOT_MCP_BACKEND_URI;
    assert.throws(() => new PenpotMcpServer(true), /PENPOT_MCP_BACKEND_URI is required in multi-user mode/);
});

test("an invented token is refused with 401 on a tool call and nothing reaches the plugin bridge", async (t) => {
    const executed = t.mock.method(server.pluginBridge, "executePluginTask", async () => ({ data: "reached" }));
    const response = await modernRequest(
        "tools/call",
        { name: "execute_code", arguments: { code: "return penpotMgmt" } },
        "",
        "ANY-TOKEN-THE-SERVER-NEVER-CHECKS"
    );
    assert.equal(response.status, 401);
    assert.equal(executed.mock.callCount(), 0);
});

/** Opens a plugin WebSocket to the running server and returns how the server closed it, if it did. */
async function pluginSocketOutcome(query: string, message?: object) {
    const port = ((server.pluginBridge as any).wsServer.address() as { port: number }).port;
    const socket = new WebSocket(`ws://127.0.0.1:${port}${query}`, {
        headers: { origin: "https://penpot.example.com", host: "penpot-mcp:4402" },
    });
    const outcome = { initialized: false, closed: undefined as { code: number; reason: string } | undefined };
    const settled = new Promise<void>((resolve) => {
        socket.on("message", (raw) => {
            if (JSON.parse(raw.toString()).type === "initialized") {
                outcome.initialized = true;
                resolve();
            }
        });
        socket.on("close", (code, reason) => {
            outcome.closed = { code, reason: reason.toString() };
            resolve();
        });
        socket.on("error", () => resolve());
    });
    await once(socket, "open").catch(() => {});
    if (message && socket.readyState === WebSocket.OPEN) socket.send(JSON.stringify(message));
    await settled;
    socket.terminate();
    return outcome;
}

test("PENPOT_MCP_ALLOW_STREAM_URL_TOKEN=true accepts a token in /mcp/stream?userToken=, with a warning that has no token", async (t) => {
    await server.stop();
    process.env.PENPOT_MCP_ALLOW_STREAM_URL_TOKEN = "true";
    server = new PenpotMcpServer(true, new TokenVerifier(authority));
    baseUrl = `http://127.0.0.1:${server.port}`;
    await server.start();
    t.mock.method(server.pluginBridge, "executePluginTask", async () => ({ data: "reached" }));
    const warn = t.mock.method((server as any).authentication.logger, "warn");
    const call = (query: string) =>
        modernRequest("tools/call", { name: "execute_code", arguments: { code: "return 1" } }, query);
    const viaUrl = await call("?userToken=alice");
    assert.equal(viaUrl.status, 200);
    assert.match(viaUrl.headers.get("warning") ?? "", /Authorization: Bearer/);
    assert.equal((await call("?userToken=invented")).status, 401, "the token in the URL is still verified");
    const logged = JSON.stringify(warn.mock.calls.map((c: { arguments: unknown[] }) => c.arguments));
    assert.match(logged, /DEPRECATED/);
    assert.equal(logged.includes("alice"), false);
    assert.equal(
        (await modernRequest("tools/call", { name: "execute_code", arguments: { code: "1" } }, "", "alice")).status,
        200
    );
});

test("the plugin WebSocket and the MCP endpoint both refuse a token in their URL by default", async (t) => {
    t.mock.method(server.pluginBridge, "executePluginTask", async () => ({ data: "reached" }));
    const init = { type: "initialize", userToken: "alice", session: { sessionId: "tab", fileId: "f", fileName: "d" } };
    const viaUrl = await pluginSocketOutcome("?userToken=alice", init);
    assert.equal(viaUrl.initialized, false);
    assert.equal(viaUrl.closed?.code, 1008);
    assert.match(viaUrl.closed!.reason, /userToken in the URL is not accepted/);
    const viaMessage = await pluginSocketOutcome("", init);
    assert.equal(viaMessage.initialized, true, "the first message is the accepted way");
    const stream = await modernRequest(
        "tools/call",
        { name: "execute_code", arguments: { code: "1" } },
        "?userToken=alice"
    );
    assert.equal(stream.status, 401);
});

test("a token in the MCP URL is refused by default and with PENPOT_MCP_ALLOW_STREAM_URL_TOKEN=false, with a hint", async (t) => {
    for (const value of [undefined, "false"]) {
        await server.stop();
        process.env.PENPOT_MCP_SERVER_PORT = String(nextPort++);
        if (value === undefined) {
            delete process.env.PENPOT_MCP_ALLOW_STREAM_URL_TOKEN;
        } else {
            process.env.PENPOT_MCP_ALLOW_STREAM_URL_TOKEN = value;
        }
        server = new PenpotMcpServer(true, new TokenVerifier(authority));
        baseUrl = `http://127.0.0.1:${server.port}`;
        await server.start();
        t.mock.method(server.pluginBridge, "executePluginTask", async () => ({ data: "reached" }));
        const refused = await modernRequest(
            "tools/call",
            { name: "execute_code", arguments: { code: "1" } },
            "?userToken=alice"
        );
        assert.equal(refused.status, 401);
        const body = (await refused.json()) as { error: string; error_description: string };
        assert.equal(body.error, "invalid_token");
        assert.match(body.error_description, /Authorization: Bearer/);
        assert.match(refused.headers.get("www-authenticate") ?? "", /error_description="/);
        assert.equal(
            (await modernRequest("tools/call", { name: "execute_code", arguments: { code: "1" } }, "", "alice")).status,
            200
        );
    }
});

test("PENPOT_MCP_ALLOW_PLUGIN_URL_TOKEN=true lets the plugin WebSocket take a token in its URL", async (t) => {
    await server.stop();
    process.env.PENPOT_MCP_ALLOW_PLUGIN_URL_TOKEN = "true";
    server = new PenpotMcpServer(true, new TokenVerifier(authority));
    await server.start();
    t.mock.method(server.pluginBridge, "executePluginTask", async () => ({ data: "reached" }));
    const init = { type: "initialize", session: { sessionId: "tab", fileId: "f", fileName: "d" } };
    assert.equal((await pluginSocketOutcome("?userToken=alice", init)).initialized, true);
    assert.equal((await pluginSocketOutcome("?userToken=invented", init)).initialized, false);
});

test("multi-user mode also allows the hosts of PENPOT_TRUSTED_ORIGINS", async () => {
    assert.equal(await initializeStatus({ Host: "alt.example.com", Origin: "https://alt.example.com" }), 403);
    await server.stop();
    process.env.PENPOT_TRUSTED_ORIGINS = "https://alt.example.com";
    server = new PenpotMcpServer(true, new TokenVerifier(authority));
    baseUrl = `http://127.0.0.1:${server.port}`;
    await server.start();
    assert.equal(await initializeStatus({ Host: "alt.example.com", Origin: "https://alt.example.com" }), 200);
    assert.equal(await initializeStatus({ Host: "alt.example.com", Origin: "https://evil.attacker.example" }), 403);
});

test("a revoked token is refused on the next request after the cached verdict expires", async () => {
    const response = () => modernRequest("tools/list", {}, "", "bob");
    assert.equal((await response()).status, 200);
    authority.revoke("bob");
    // within the cache time the previous verdict still holds
    assert.equal((await response()).status, 200);
    now += TokenVerifier.ACCEPTED_TTL_MS + 1;
    assert.equal((await response()).status, 401);
});

test("answers 503 rather than serving the request while the backend cannot verify tokens", async () => {
    authority.unavailable = true;
    assert.equal((await modernRequest("tools/list", {}, "", "alice")).status, 503);
});

/**
 * Makes the plugin bridge answer each dispatched task at once with the given responses, in order.
 */
function answerTasks(t: { mock: any }, responses: Array<Record<string, unknown>>): void {
    const bridge = server.pluginBridge as any;
    t.mock.method(bridge.dispatcher, "dispatch", async (task: { id: string }) => {
        bridge.pendingTasks.set(task.id, task);
        bridge.handlePluginTaskResponse({ id: task.id, ...responses.shift() });
    });
}

async function callExecuteCode(): Promise<CallToolResult> {
    const response = await modernRequest(
        "tools/call",
        { name: "execute_code", arguments: { code: "return 1;" } },
        "",
        "alice"
    );
    const body = (await response.json()) as { result: CallToolResult };
    assert.equal(response.status, 200, JSON.stringify(body));
    return body.result;
}

const rollback = { fileIds: ["file-1"], pageIds: ["page-1"], shapeIds: ["shape-1", "shape-2"] };

test("puts a warning first in the tool response that reports a rollback", async (t) => {
    answerTasks(t, [
        { success: true, data: { result: 1, log: "" }, rollbacks: [rollback] },
        { success: true, data: { result: 2, log: "" } },
    ]);

    const first = await callExecuteCode();
    const second = await callExecuteCode();

    assert.equal(first.content.length, 2);
    const [notice, data] = first.content;
    assert.equal(notice.type, "text");
    assert.match(notice.text, /CHANGES WERE ROLLED BACK/);
    assert.match(notice.text, /Pages: page-1/);
    assert.match(notice.text, /Shapes: shape-1, shape-2/);
    assert.equal(data.type, "text");
    assert.equal(JSON.parse(data.text).result, 1);

    assert.equal(second.content.length, 1);
});

test("puts a rollback warning first in a failed tool response too", async (t) => {
    answerTasks(t, [{ success: false, error: "Shape not found", rollbacks: [rollback] }]);

    const result = await callExecuteCode();

    assert.equal(result.content.length, 2);
    const [notice, failure] = result.content;
    assert.equal(notice.type, "text");
    assert.match(notice.text, /CHANGES WERE ROLLED BACK/);
    assert.equal(failure.type, "text");
    assert.match(failure.text, /Tool execution failed: .*Shape not found/);
});

/**
 * A plugin connection whose socket keeps the messages sent to it.
 */
function fakeConnection(): { socket: { readyState: number; send: (message: string) => void }; sent: unknown[] } {
    const sent: unknown[] = [];
    return { socket: { readyState: 1, send: (message: string) => sent.push(JSON.parse(message)) }, sent };
}

test("gives the rollbacks of a response that came after its task timed out back to the plugin", () => {
    const bridge = server.pluginBridge as any;
    const connection = fakeConnection();

    bridge.handlePluginTaskResponse(
        { id: "timed-out", success: true, data: { result: 1, log: "" }, rollbacks: [rollback] },
        connection
    );

    assert.deepEqual(connection.sent, [{ type: "unclaimed-rollbacks", rollbacks: [rollback] }]);
});

test("sends nothing back for a late response without rollbacks", () => {
    const bridge = server.pluginBridge as any;
    const connection = fakeConnection();

    bridge.handlePluginTaskResponse({ id: "timed-out", success: true, data: { result: 1, log: "" } }, connection);

    assert.deepEqual(connection.sent, []);
});
