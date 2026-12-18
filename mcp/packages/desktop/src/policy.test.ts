import assert from "node:assert/strict";
import test from "node:test";
import { allowLocalSocket, canHideToTray, getHostStatus } from "./policy";

test("hiding to tray requires a supported platform and an available tray", () => {
    assert.equal(canHideToTray("win32", true), true);
    assert.equal(canHideToTray("darwin", true), true);
    assert.equal(canHideToTray("linux", true), false);
    assert.equal(canHideToTray("win32", false), false);
    assert.equal(canHideToTray("darwin", false), false);
});

test("local socket permission preserves script and other connection sources", () => {
    assert.equal(
        allowLocalSocket(
            "default-src 'self'; connect-src 'self' https://assets.example; script-src 'none'; upgrade-insecure-requests",
            "ws://localhost:4412"
        ),
        "default-src 'self'; connect-src 'self' https://assets.example ws://localhost:4412; script-src 'none'; upgrade-insecure-requests"
    );
    assert.equal(
        allowLocalSocket("default-src 'none'", "ws://localhost:4412"),
        "default-src 'none'; connect-src ws://localhost:4412"
    );
    assert.equal(
        allowLocalSocket("script-src 'self'", "ws://localhost:4412"),
        "script-src 'self'; connect-src * ws://localhost:4412"
    );
});

test("host reports discard extra fields and reject invalid authentication states", () => {
    const report = {
        version: 1,
        authentication: "login-required",
        application: "ready",
        mcp: { status: "disconnected", sessionId: null, token: "secret" },
        workspace: { status: "none", fileId: null, fileName: null },
        profile: { password: "secret" },
    };
    const accepted = getHostStatus(report);
    assert.ok(accepted);
    assert.equal("profile" in accepted, false);
    assert.equal("token" in accepted.mcp, false);
    assert.equal(getHostStatus({ ...report, authentication: "maybe" }), null);
    assert.equal(getHostStatus(null), null);
});
