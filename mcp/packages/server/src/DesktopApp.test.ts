import assert from "node:assert/strict";
import test from "node:test";
import { DesktopApp } from "./DesktopApp";
import { RequestGuard } from "./RequestGuard";

test("desktop mode rejects remote/multi-user mode and unsupported endpoints", () => {
    assert.throws(() => new DesktopApp({}, true), /local single-user/);
    assert.throws(() => new DesktopApp({ PENPOT_MCP_REMOTE_MODE: "true" }, false), /local single-user/);
    assert.throws(() => new DesktopApp({ PENPOT_MCP_WEBSOCKET_PORT: "4502" }, false), /4402/);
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
    assert.equal(desktop.getStatus().state, "starting");
    assert.equal(desktop.receive("wrong", report), false);
    assert.equal(desktop.receive(desktop.token, report), true);
    assert.equal(desktop.getStatus().state, "running");
    assert.equal(desktop.getStatus().tabs[0].status?.authentication, "login-required");
    assert.throws(() => desktop.receive(desktop.token, { tabs: [{}] }));
});
