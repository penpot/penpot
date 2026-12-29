import assert from "node:assert/strict";
import { once } from "node:events";
import { afterEach, beforeEach, describe, mock, test } from "node:test";
import { WebSocket } from "ws";
import { createServer, type Server } from "node:http";
import { FakeMcpTokenAuthority } from "./FakeMcpTokenAuthority";
import { PenpotBackendClient, TokenVerificationUnavailableError, type McpTokenAuthority } from "./PenpotBackendClient";
import {
    MAX_INITIALIZE_MESSAGE_BYTES,
    MAX_MESSAGE_BYTES_MULTI_USER,
    MAX_UNVERIFIED_TIME_MS,
    PluginBridge,
    TOKEN_REVALIDATION_INTERVAL_MS,
} from "./PluginBridge";
import { PluginTask } from "./PluginTask";
import type { PenpotMcpServer } from "./PenpotMcpServer";
import { RequestGuard } from "./RequestGuard";
import { TokenVerifier } from "./TokenVerifier";

let port = 19_100;
let bridge: PluginBridge | undefined;
let sockets: WebSocket[] = [];
let sessionUserId: string | undefined;

// A guard test that waits for a socket must fail, not hang: the CI job has no time limit of its own.
const TEST_OPTIONS = { timeout: 15_000 };

afterEach(async () => {
    mock.timers.reset();
    for (const socket of sockets) socket.terminate();
    sockets = [];
    await bridge?.close();
    bridge = undefined;
});

/**
 * Starts a bridge as the official image configures it: multi-user mode, a public host, no URL tokens.
 * The fake backend only knows the tokens it was given; see FakeMcpTokenAuthority.
 */
function start(authority: McpTokenAuthority, allowPluginUrlToken = false) {
    port++;
    bridge = new PluginBridge(
        {
            host: "127.0.0.1",
            isMultiUserMode: () => true,
            getSessionContext: () => ({ userId: sessionUserId }),
            requestGuard: RequestGuard.fromEnvironment({ PENPOT_PUBLIC_URI: "https://penpot.example.com" }, true),
            tokenVerifier: new TokenVerifier(authority),
            allowPluginUrlToken,
        } as unknown as PenpotMcpServer,
        port,
        1
    );
    return bridge;
}

/** Reads how a socket closed; a function, so that the compiler does not narrow the field across awaits. */
function closeOf(state: { closed?: { code: number; reason: string } }) {
    return state.closed;
}

const FROM_THE_PLUGIN_PAGE = { origin: "https://penpot.example.com", host: "penpot-mcp:4402" };

/** Opens a plugin socket and sends its initialization message, resolving with how the server answered. */
async function plugin(
    sessionId: string,
    token: string | undefined,
    options: { headers?: Record<string, string>; query?: string; reply?: string } = {}
) {
    const socket = new WebSocket(`ws://127.0.0.1:${port}${options.query ?? ""}`, {
        headers: options.headers ?? FROM_THE_PLUGIN_PAGE,
    });
    sockets.push(socket);
    const state = { socket, initialized: false, closed: undefined as { code: number; reason: string } | undefined };
    const settled = new Promise<void>((resolve) => {
        socket.on("message", (raw) => {
            const message = JSON.parse(raw.toString());
            if (message.type === "initialized") {
                state.initialized = true;
                resolve();
            } else if (message.task) {
                socket.send(JSON.stringify({ id: message.id, success: true, data: options.reply ?? sessionId }));
            }
        });
        socket.on("close", (code, reason) => {
            state.closed = { code, reason: reason.toString() };
            resolve();
        });
        socket.on("error", () => resolve());
    });
    await once(socket, "open").catch(() => {});
    if (socket.readyState === WebSocket.OPEN) {
        socket.send(
            JSON.stringify({
                type: "initialize",
                ...(token ? { userToken: token } : {}),
                session: { sessionId, fileId: "file-1", fileName: "Design" },
            })
        );
    }
    await settled;
    return state;
}

test("a plugin socket with an invented token cannot register", TEST_OPTIONS, async () => {
    const authority = new FakeMcpTokenAuthority("alice");
    const server = start(authority);
    const invented = await plugin("tab", "ANY-TOKEN-THE-SERVER-NEVER-CHECKS");
    assert.equal(invented.initialized, false);
    assert.equal(invented.closed?.code, 1008);
    assert.equal(server.getUserConnections("ANY-TOKEN-THE-SERVER-NEVER-CHECKS"), undefined);
    sessionUserId = "ANY-TOKEN-THE-SERVER-NEVER-CHECKS";
    await assert.rejects(server.executePluginTask(new PluginTask("test", {})), /No Penpot sessions/);
});

test("a plugin socket without a token cannot register", TEST_OPTIONS, async () => {
    start(new FakeMcpTokenAuthority("alice"));
    const anonymous = await plugin("tab", undefined);
    assert.equal(anonymous.initialized, false);
    assert.equal(anonymous.closed?.code, 1008);
});

test("a plugin socket with a genuine token registers under the profile that owns it", TEST_OPTIONS, async () => {
    const authority = new FakeMcpTokenAuthority();
    authority.issue("alice-token", "profile-alice");
    const server = start(authority);
    const alice = await plugin("tab", "alice-token", { reply: "from-alice" });
    assert.equal(alice.initialized, true);
    sessionUserId = "profile-alice";
    assert.equal((await server.executePluginTask(new PluginTask("test", {}))).data, "from-alice");
    sessionUserId = "alice-token";
    await assert.rejects(server.executePluginTask(new PluginTask("test", {})), /No Penpot sessions/);
});

test("a second socket with someone else's token cannot displace the first", TEST_OPTIONS, async () => {
    const authority = new FakeMcpTokenAuthority();
    authority.issue("alice-token", "profile-alice");
    authority.issue("mallory-token", "profile-mallory");
    const server = start(authority);
    const first = await plugin("tab", "alice-token", { reply: "alice" });
    const second = await plugin("tab", "mallory-token", { reply: "mallory" });
    assert.equal(second.initialized, true);
    assert.equal(first.closed, undefined, "the first socket stays open");
    sessionUserId = "profile-alice";
    assert.equal((await server.executePluginTask(new PluginTask("test", {}), "tab")).data, "alice");
    sessionUserId = "profile-mallory";
    assert.equal((await server.executePluginTask(new PluginTask("test", {}), "tab")).data, "mallory");
});

test(
    "a second socket with an invented token for the same session cannot displace the first",
    TEST_OPTIONS,
    async () => {
        const authority = new FakeMcpTokenAuthority();
        authority.issue("alice-token", "profile-alice");
        const server = start(authority);
        const first = await plugin("tab", "alice-token", { reply: "alice" });
        const second = await plugin("tab", "alice-token-guessed", { reply: "mallory" });
        assert.equal(second.closed?.code, 1008);
        assert.equal(first.closed, undefined);
        sessionUserId = "profile-alice";
        assert.equal((await server.executePluginTask(new PluginTask("test", {}), "tab")).data, "alice");
    }
);

test(
    "two genuine tokens of one profile pair by profile, so the newer socket replaces the older",
    TEST_OPTIONS,
    async () => {
        const authority = new FakeMcpTokenAuthority();
        authority.issue("old-key", "profile-alice");
        authority.issue("new-key", "profile-alice");
        start(authority);
        const first = await plugin("tab", "old-key");
        const second = await plugin("tab", "new-key");
        assert.equal(second.initialized, true);
        await once(first.socket, "close").catch(() => {});
        assert.equal(first.closed?.code, 1008);
    }
);

test("a token in the URL is refused by default, even a genuine one", TEST_OPTIONS, async () => {
    start(new FakeMcpTokenAuthority("alice"));
    const refused = await plugin("tab", undefined, { query: "?userToken=alice" });
    assert.equal(refused.initialized, false);
    assert.equal(refused.closed?.code, 1008);
    assert.match(refused.closed!.reason, /URL/);
    const alsoWithMessage = await plugin("tab", "alice", { query: "?userToken=alice" });
    assert.equal(alsoWithMessage.initialized, false);
    assert.equal(alsoWithMessage.closed?.code, 1008);
});

test("a token in the URL still has to be genuine when the setting allows it", TEST_OPTIONS, async () => {
    const server = start(new FakeMcpTokenAuthority("alice"), true);
    const invented = await plugin("tab", undefined, { query: "?userToken=invented" });
    assert.equal(invented.closed?.code, 1008);
    const genuine = await plugin("tab", undefined, { query: "?userToken=alice" });
    assert.equal(genuine.initialized, true);
    sessionUserId = FakeMcpTokenAuthority.profileOf("alice");
    assert.equal((await server.executePluginTask(new PluginTask("test", {}))).data, "tab");
});

test("a WebSocket without an Origin is refused in multi-user mode", TEST_OPTIONS, async () => {
    start(new FakeMcpTokenAuthority("alice"));
    const state = await plugin("tab", "alice", { headers: { host: "penpot-mcp:4402" } });
    assert.equal(state.initialized, false);
    assert.equal(state.closed?.code, 1008);
    assert.match(state.closed!.reason, /Origin or host not allowed/);
});

test("a WebSocket from a foreign Origin or Host is refused by default in multi-user mode", TEST_OPTIONS, async () => {
    start(new FakeMcpTokenAuthority("alice"));
    const foreignOrigin = await plugin("tab", "alice", {
        headers: { origin: "https://evil.attacker.example", host: "penpot-mcp:4402" },
    });
    assert.equal(foreignOrigin.closed?.code, 1008);
    const foreignHost = await plugin("tab", "alice", {
        headers: { origin: "https://penpot.example.com", host: "evil.attacker.example" },
    });
    assert.equal(foreignHost.closed?.code, 1008);
});

test("the token never reaches the debug log", TEST_OPTIONS, async () => {
    // the first message carries the token, so before initialization the log gets its size only
    const authority = new FakeMcpTokenAuthority("alice-secret-token");
    const server = start(authority);
    const debug = mock.method((server as any).logger, "debug");
    const state = await plugin("tab", "alice-secret-token");
    assert.equal(state.initialized, true);
    assert.ok(debug.mock.callCount() > 0);
    assert.equal(
        JSON.stringify(debug.mock.calls.map((call: { arguments: unknown[] }) => call.arguments)).includes(
            "alice-secret-token"
        ),
        false
    );
});

test("a backend that cannot be reached closes a new socket with a retryable code", TEST_OPTIONS, async () => {
    const authority = new FakeMcpTokenAuthority("alice");
    authority.unavailable = true;
    start(authority);
    const state = await plugin("tab", "alice");
    assert.equal(state.initialized, false);
    assert.notEqual(state.closed?.code, 1008, "1008 would stop the plugin from reconnecting");
    assert.equal(state.closed?.code, 1011);
});

test("revoking the token closes the open socket at the next check, within a minute", TEST_OPTIONS, async () => {
    mock.timers.enable({ apis: ["setInterval", "Date"] });
    const authority = new FakeMcpTokenAuthority("alice");
    const server = start(authority);
    const alice = await plugin("tab", "alice");
    assert.equal(alice.initialized, true);
    authority.revoke("alice");
    // inside the cache time of the verdict nothing changes
    mock.timers.tick(TOKEN_REVALIDATION_INTERVAL_MS - 1);
    await new Promise((resolve) => setImmediate(resolve));
    assert.equal(closeOf(alice), undefined);
    // the first check after the cached verdict expires closes it with a code that stops reconnecting
    mock.timers.tick(1);
    await once(alice.socket, "close");
    assert.equal(closeOf(alice)?.code, 1008);
    assert.match(closeOf(alice)!.reason, /revoked|expired/);
    assert.equal(server.getUserConnections(FakeMcpTokenAuthority.profileOf("alice"))?.size ?? 0, 0);
    assert.ok(2 * TOKEN_REVALIDATION_INTERVAL_MS <= 60_000);
});

test("a socket whose token is still valid survives the periodic check", TEST_OPTIONS, async () => {
    mock.timers.enable({ apis: ["setInterval", "Date"] });
    const authority = new FakeMcpTokenAuthority("alice");
    start(authority);
    const alice = await plugin("tab", "alice");
    const before = authority.calls;
    mock.timers.tick(TOKEN_REVALIDATION_INTERVAL_MS);
    await new Promise((resolve) => setTimeout(resolve, 50));
    assert.ok(authority.calls > before, "the backend was asked again");
    assert.equal(closeOf(alice), undefined);
});

test(
    "an unreachable backend leaves open sockets alone for a while, then closes them with a retryable code",
    TEST_OPTIONS,
    async () => {
        mock.timers.enable({ apis: ["setInterval", "Date"] });
        const authority = new FakeMcpTokenAuthority("alice");
        start(authority);
        const alice = await plugin("tab", "alice");
        authority.unavailable = true;
        mock.timers.tick(TOKEN_REVALIDATION_INTERVAL_MS);
        await new Promise((resolve) => setTimeout(resolve, 50));
        assert.equal(closeOf(alice), undefined);
        mock.timers.tick(MAX_UNVERIFIED_TIME_MS);
        await once(alice.socket, "close");
        assert.equal(closeOf(alice)?.code, 1013);
    }
);

test("a token that now belongs to another profile closes the socket", TEST_OPTIONS, async () => {
    mock.timers.enable({ apis: ["setInterval", "Date"] });
    const authority = new FakeMcpTokenAuthority();
    authority.issue("key", "profile-alice");
    start(authority);
    const alice = await plugin("tab", "key");
    authority.issue("key", "profile-bob");
    mock.timers.tick(TOKEN_REVALIDATION_INTERVAL_MS);
    await once(alice.socket, "close");
    assert.equal(closeOf(alice)?.code, 1008);
});

test("a URL token that the setting allows is still checked for its characters and length", TEST_OPTIONS, async () => {
    const authority = new FakeMcpTokenAuthority("alice");
    start(authority, true);
    for (const query of ["?userToken=", "?userToken=a%20b", `?userToken=${"a".repeat(5_000)}`]) {
        const state = await plugin("tab", undefined, { query });
        assert.equal(state.initialized, false);
        assert.equal(state.closed?.code, 1008);
    }
    assert.equal(authority.calls, 0, "the backend was not asked about any of them");
});

test("an oversized first message is refused before it is verified", TEST_OPTIONS, async () => {
    const authority = new FakeMcpTokenAuthority("alice");
    start(authority);
    const socket = new WebSocket(`ws://127.0.0.1:${port}`, { headers: FROM_THE_PLUGIN_PAGE });
    sockets.push(socket);
    const closing = once(socket, "close");
    await once(socket, "open");
    // a valid initialize message that is too large, so only its size can be the reason
    socket.send(
        JSON.stringify({
            type: "initialize",
            userToken: "alice",
            session: { sessionId: "tab", fileId: "file-1", fileName: "x".repeat(MAX_INITIALIZE_MESSAGE_BYTES) },
        })
    );
    const [code] = await closing;
    assert.equal(code, 1009);
    assert.equal(authority.calls, 0, "the token was not verified");
});

test(
    "a message above the transport limit closes the socket before the server holds all of it",
    TEST_OPTIONS,
    async () => {
        const authority = new FakeMcpTokenAuthority("alice");
        start(authority);
        const socket = new WebSocket(`ws://127.0.0.1:${port}`, { headers: FROM_THE_PLUGIN_PAGE });
        sockets.push(socket);
        const closing = once(socket, "close");
        await once(socket, "open");
        socket.on("error", () => {});
        socket.send(Buffer.alloc(MAX_MESSAGE_BYTES_MULTI_USER + 1, "a"));
        const [code] = await closing;
        // the library closes the socket with 1009; the server's error handler may cut the connection first (1006)
        assert.ok(code === 1009 || code === 1006, `closed with ${code}`);
        assert.equal(authority.calls, 0);
        assert.equal((bridge as any).wsServer.options.maxPayload, MAX_MESSAGE_BYTES_MULTI_USER);
    }
);

test("the multi-user payload bound covers the worst-case UTF-8 size of a plugin response", () => {
    assert.ok(MAX_MESSAGE_BYTES_MULTI_USER >= 3 * 15_000_000, `${MAX_MESSAGE_BYTES_MULTI_USER} bytes`);
});

test("single-user mode keeps the ws default payload bound", TEST_OPTIONS, async () => {
    port++;
    const single = new PluginBridge(
        {
            host: "127.0.0.1",
            isMultiUserMode: () => false,
            getSessionContext: () => undefined,
            requestGuard: RequestGuard.fromEnvironment({}, false),
        } as unknown as PenpotMcpServer,
        port,
        1
    );
    try {
        assert.notEqual((single as any).wsServer.options.maxPayload, MAX_MESSAGE_BYTES_MULTI_USER);
    } finally {
        await single.close();
    }
});

test("an ordinary first message is accepted", TEST_OPTIONS, async () => {
    start(new FakeMcpTokenAuthority("alice"));
    const state = await plugin("tab", "alice");
    assert.equal(state.initialized, true);
});

test("a WebSocket with an empty Origin header is refused in multi-user mode", TEST_OPTIONS, async () => {
    start(new FakeMcpTokenAuthority("alice"));
    const state = await plugin("tab", "alice", { headers: { host: "penpot-mcp:4402", origin: "" } });
    assert.equal(state.initialized, false);
    assert.equal(state.closed?.code, 1008);
});

/**
 * Starts a plugin socket and sends its initialization message, without waiting for the server's answer.
 */
async function pluginWithoutWaiting(sessionId: string, token: string) {
    const socket = new WebSocket(`ws://127.0.0.1:${port}`, { headers: FROM_THE_PLUGIN_PAGE });
    sockets.push(socket);
    const state = { socket, initialized: false, closed: undefined as { code: number; reason: string } | undefined };
    socket.on("message", (raw) => {
        if (JSON.parse(raw.toString()).type === "initialized") state.initialized = true;
    });
    socket.on("close", (code, reason) => (state.closed = { code, reason: reason.toString() }));
    await once(socket, "open");
    socket.send(
        JSON.stringify({
            type: "initialize",
            userToken: token,
            session: { sessionId, fileId: "file-1", fileName: "Design" },
        })
    );
    return state;
}

/** Lets pending socket I/O finish, without timers (which a test may have mocked). */
async function settle() {
    for (let i = 0; i < 300; i++) {
        await new Promise((resolve) => setImmediate(resolve));
    }
}

/** Lets the event loop run until the condition holds, without relying on timers (which a test may have mocked). */
async function until(condition: () => boolean) {
    for (let i = 0; i < 2_000 && !condition(); i++) {
        await new Promise((resolve) => setImmediate(resolve));
    }
    assert.ok(condition(), "the condition was not reached");
}

test("a backend that is slow to answer is not reported as an outdated plugin", TEST_OPTIONS, async () => {
    // the initialization timer is 10 s and the backend request has its own time limit; with the bug, the first
    // closed the socket with the final code 1008 while the backend was still being asked
    mock.timers.enable({ apis: ["setTimeout"] });
    const authority = new FakeMcpTokenAuthority("alice");
    authority.hanging = true;
    start(authority);
    const alice = await pluginWithoutWaiting("tab", "alice");
    await until(() => authority.heldCalls === 1);
    mock.timers.tick(60_000);
    await settle();
    assert.equal(closeOf(alice), undefined, "the socket waits for the verdict");
    // the backend's own time limit is what ends the wait, with a code that makes the plugin retry
    authority.release(new TokenVerificationUnavailableError());
    await until(() => closeOf(alice) !== undefined);
    assert.equal(closeOf(alice)?.code, 1011);
    assert.notEqual(closeOf(alice)?.code, 1008);
});

test("a backend that answers late with a verdict still registers the plugin", TEST_OPTIONS, async () => {
    mock.timers.enable({ apis: ["setTimeout"] });
    const authority = new FakeMcpTokenAuthority("alice");
    authority.hanging = true;
    start(authority);
    const alice = await pluginWithoutWaiting("tab", "alice");
    await until(() => authority.heldCalls === 1);
    mock.timers.tick(15_000);
    await settle();
    assert.equal(closeOf(alice), undefined, "the socket outlives the initialization timeout while it waits");
    authority.release();
    await until(() => alice.initialized);
    assert.equal(closeOf(alice), undefined);
});

test("a socket that sends nothing still closes after the initialization timeout", TEST_OPTIONS, async () => {
    mock.timers.enable({ apis: ["setTimeout"] });
    start(new FakeMcpTokenAuthority("alice"));
    const socket = new WebSocket(`ws://127.0.0.1:${port}`, { headers: FROM_THE_PLUGIN_PAGE });
    sockets.push(socket);
    const state = { closed: undefined as { code: number; reason: string } | undefined };
    socket.on("close", (code, reason) => (state.closed = { code, reason: reason.toString() }));
    await once(socket, "open");
    mock.timers.tick(10_001);
    await until(() => closeOf(state) !== undefined);
    assert.equal(closeOf(state)?.code, 1008);
});

describe("against a real backend client", () => {
    let backend: Server;
    let backendPort: number;
    let answer: (res: import("node:http").ServerResponse) => void;

    beforeEach(async () => {
        answer = (res) => res.writeHead(404, { "content-type": "application/json" }).end('{"type":"not-found"}');
        backend = createServer((_req, res) => answer(res));
        backend.listen(0, "127.0.0.1");
        await once(backend, "listening");
        backendPort = (backend.address() as { port: number }).port;
    });

    afterEach(async () => {
        backend.closeAllConnections();
        await new Promise<void>((resolve) => backend.close(() => resolve()));
    });

    test(
        "a backend without verify-mcp-token closes the plugin with a retryable code, not as a bad key",
        TEST_OPTIONS,
        async () => {
            start(new PenpotBackendClient(`http://127.0.0.1:${backendPort}/`));
            const state = await plugin("tab", "a-perfectly-good-key");
            assert.equal(state.initialized, false);
            assert.equal(state.closed?.code, 1011);
            assert.doesNotMatch(state.closed!.reason, /revoked|invalid/i);
        }
    );

    test(
        "a backend that never answers closes the plugin with a retryable code once its time limit passes",
        TEST_OPTIONS,
        async () => {
            answer = () => {
                // never answers
            };
            start(new PenpotBackendClient(`http://127.0.0.1:${backendPort}/`, 300));
            const started = Date.now();
            const state = await plugin("tab", "a-perfectly-good-key");
            assert.equal(state.closed?.code, 1011);
            assert.ok(Date.now() - started < 8_000);
        }
    );
});
