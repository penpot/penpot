import assert from "node:assert/strict";
import test from "node:test";
import { DesktopApp } from "./DesktopApp";
import { RequestGuard } from "./RequestGuard";

/** Replaces only the OS process boundary; exercises the real request and report lifecycle. */
class DesktopHarness extends DesktopApp {
    launches: string[] = [];
    override async launch(_port: number, requestId?: string): Promise<void> {
        this.launches.push(requestId!);
    }
}

test("desktop_open_tab correlates concurrent reports and confirms the live plugin connection", async (t) => {
    t.mock.timers.enable({ apis: ["setInterval", "setTimeout"] });
    const desktop = new DesktopHarness({}, false);
    const connected = new Set<string>();
    const first = desktop.openTab(4401, (id) => connected.has(id));
    const second = desktop.openTab(4401, (id) => connected.has(id));
    connected.add("b");
    desktop.receive(desktop.token, {
        tabs: [],
        requests: [
            { id: desktop.launches[1], sessionId: "b" },
            { id: desktop.launches[0], sessionId: "a" },
        ],
    });
    assert.deepEqual(await second, { sessionId: "b" });
    let completed = false;
    void first.then(() => {
        completed = true;
    });
    await Promise.resolve();
    assert.equal(completed, false);
    connected.add("a");
    t.mock.timers.tick(100);
    assert.deepEqual(await first, { sessionId: "a" });
});

test("login error is immediate and does not become success after authentication", async () => {
    const desktop = new DesktopHarness({}, false);
    const result = desktop.openTab(4401, () => true);
    const rejected = assert.rejects(result, /login_required/);
    desktop.receive(desktop.token, {
        tabs: [],
        requests: [{ id: desktop.launches[0], error: "login_required: Ask the user to log in." }],
    });
    await rejected;
    desktop.receive(desktop.token, { tabs: [], requests: [{ id: desktop.launches[0], sessionId: "late" }] });
    assert.equal(desktop.launches.length, 1);
});

test("unconfirmed connections time out and launch failures propagate", async (t) => {
    t.mock.timers.enable({ apis: ["setInterval", "setTimeout"] });
    const desktop = new DesktopHarness({}, false);
    const result = desktop.openTab(4401, () => false, 10);
    const rejected = assert.rejects(result, /connection_timeout/);
    desktop.receive(desktop.token, { tabs: [], requests: [{ id: desktop.launches[0], sessionId: "not-registered" }] });
    t.mock.timers.tick(10);
    await rejected;
    t.mock.method(desktop, "launch", async () => {
        throw new Error("Cannot start Electron");
    });
    await assert.rejects(
        desktop.openTab(4401, () => true),
        /Cannot start Electron/
    );
    assert.equal(desktop.getStatus().state, "launch-failed");
    assert.match(desktop.getStatus().error!, /Cannot start Electron/);
    assert.match(desktop.getStatus().guidance!, /console.*authentication state is not known/);
});

test("desktop mode rejects remote/multi-user mode and unsupported endpoints", () => {
    assert.throws(() => new DesktopApp({}, true), /local single-user/);
    assert.throws(() => new DesktopApp({ PENPOT_MCP_REMOTE_MODE: "true" }, false), /local single-user/);
    assert.equal(new DesktopApp({ PENPOT_MCP_WEBSOCKET_PORT: "4412" }, false).webSocketUrl, "ws://localhost:4412");
    assert.equal(
        new DesktopApp({ PENPOT_MCP_SERVER_HOST: "127.0.0.1", PENPOT_MCP_WEBSOCKET_PORT: "4412" }, false).webSocketUrl,
        "ws://127.0.0.1:4412"
    );
    assert.equal(
        new DesktopApp({ PENPOT_MCP_SERVER_HOST: "::1", PENPOT_MCP_WEBSOCKET_PORT: "4412" }, false).webSocketUrl,
        "ws://[::1]:4412"
    );
    assert.throws(() => new DesktopApp({ PENPOT_MCP_SERVER_HOST: "0.0.0.0" }, false), /loopback/);
    for (const port of ["0", "65536", "4412oops", ""]) {
        assert.throws(() => new DesktopApp({ PENPOT_MCP_WEBSOCKET_PORT: port }, false), /port/i);
    }
    assert.throws(() => new DesktopApp({ PENPOT_MCP_DESKTOP_URL: "file:///etc/passwd" }, false), /HTTP/);
});

test("desktop extends origin guard for just the configured site without mutating environment", () => {
    const env = { PENPOT_MCP_DESKTOP_URL: "https://penpot.example/app/" };
    const desktop = new DesktopApp(env, false);
    const guard = RequestGuard.fromEnvironment(desktop.guardEnvironment(env), false);
    assert.equal(guard.check({ host: "localhost:4402", origin: "https://penpot.example" }).isAllowed, true);
    assert.equal(guard.check({ host: "localhost:4402", origin: "https://foreign.example" }).isAllowed, false);
    assert.equal("PENPOT_MCP_ALLOWED_HOSTS" in env, false);
});

test("native status requires the current launch token and exposes login before plugin connection", () => {
    const desktop = new DesktopApp({}, false);
    const report = {
        tabs: [
            {
                id: "primary",
                health: "ready",
                status: {
                    version: 1,
                    authentication: "login-required",
                    application: "ready",
                    mcp: { status: "disconnected", sessionId: null },
                    workspace: { status: "none", fileId: null, fileName: null },
                },
            },
        ],
    };
    assert.equal(desktop.getStatus().state, "not-started");
    assert.equal(desktop.receive("wrong", report), false);
    assert.equal(desktop.receive(desktop.token, report), true);
    assert.equal(desktop.getStatus().state, "running");
    assert.equal(desktop.getStatus().tabs[0].status?.authentication, "login-required");
    assert.match(desktop.getStatus().guidance!, /log in/);
    report.tabs[0].status.authentication = "authenticated";
    desktop.receive(desktop.token, report);
    assert.equal(desktop.getStatus().guidance, undefined);
    assert.throws(() => desktop.receive(desktop.token, { tabs: [{}] }));
});
