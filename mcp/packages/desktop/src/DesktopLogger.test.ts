import assert from "node:assert/strict";
import test from "node:test";
import { DesktopLogger, getLogUrl } from "./DesktopLogger";

test("native console diagnostics record transitions and redact credential fields", (t) => {
    const lines: string[] = [];
    t.mock.method(console, "info", (line: string) => lines.push(line));
    t.mock.method(console, "error", (line: string) => lines.push(line));
    const logger = new DesktopLogger();
    logger.info("authentication-changed", {
        authentication: "login-required",
        statusToken: "secret",
        nested: { password: "password" },
    });
    logger.error("tab-failed", new Error("Host API unavailable"), { tabId: "tab" });
    const events = lines.map((line) => JSON.parse(line));
    assert.equal(events[0].event, "authentication-changed");
    assert.equal(events[0].authentication, "login-required");
    assert.equal(events[0].statusToken, "[redacted]");
    assert.equal(events[0].nested.password, "[redacted]");
    assert.equal(events[1].error, "Host API unavailable");
    assert.equal(events[1].tabId, "tab");
    assert.ok(events[1].time);
    assert.equal(
        getLogUrl("https://user:password@penpot.example/login?token=secret#private"),
        "https://penpot.example/login"
    );
});
