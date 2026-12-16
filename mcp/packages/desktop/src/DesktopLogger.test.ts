import assert from "node:assert/strict";
import test from "node:test";
import { DesktopLogger, getLogUrl } from "./DesktopLogger";

test("desktop logs redact nested credentials and strip sensitive URL components", (t) => {
    const lines: string[] = [];
    t.mock.method(console, "info", (line: string) => lines.push(line));
    const logger = new DesktopLogger();
    logger.info("authentication-changed", {
        authentication: "login-required",
        statusToken: "secret",
        nested: { password: "password" },
    });
    const event = JSON.parse(lines[0]);
    assert.equal(event.statusToken, "[redacted]");
    assert.equal(event.nested.password, "[redacted]");
    assert.equal(
        getLogUrl("https://user:password@penpot.example/login?token=secret#private"),
        "https://penpot.example/login"
    );
});
