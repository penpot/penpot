import assert from "node:assert/strict";
import { test } from "node:test";
import { RequestGuard } from "./RequestGuard";

test("single-user mode allows only loopback hosts and origins by default", () => {
    const guard = RequestGuard.fromEnvironment({}, false);
    assert.equal(guard.allowsAny(), false);
    assert.equal(guard.check({ host: "localhost:4401" }).isAllowed, true);
    assert.equal(guard.check({ host: "127.0.0.1:4401", origin: "http://localhost:4400" }).isAllowed, true);
    assert.equal(guard.check({ host: "[::1]:4401" }).isAllowed, true);
    assert.equal(guard.check({ host: "attacker.example:4401" }).isAllowed, false);
    assert.equal(guard.check({ host: "localhost:4401", origin: "https://attacker.example" }).isAllowed, false);
    assert.equal(guard.check({ host: "localhost:4401", origin: "null" }).isAllowed, false);
    assert.equal(guard.check({}).isAllowed, false);
});

test("multi-user mode allows only the public host, loopback and the proxy name by default", () => {
    const guard = RequestGuard.fromEnvironment({ PENPOT_PUBLIC_URI: "https://Penpot.Example.com/penpot/" }, true);
    assert.equal(guard.allowsAny(), false);
    assert.equal(guard.describe(), "localhost, 127.0.0.1, [::1], penpot-mcp, penpot.example.com");
    assert.equal(guard.check({ host: "penpot.example.com", origin: "https://penpot.example.com" }).isAllowed, true);
    assert.equal(guard.check({ host: "penpot-mcp:4401" }).isAllowed, true);
    assert.equal(guard.check({ host: "localhost:4401", origin: "http://localhost:3449" }).isAllowed, true);
    assert.equal(
        guard.check({ host: "evil.attacker.example", origin: "https://evil.attacker.example" }).isAllowed,
        false
    );
    assert.equal(guard.check({ host: "penpot.example.com", origin: "https://evil.attacker.example" }).isAllowed, false);
    assert.equal(guard.check({ host: "evil.attacker.example", origin: "https://penpot.example.com" }).isAllowed, false);
});

test("multi-user mode without a public URI allows only loopback and the proxy name", () => {
    for (const env of [{}, { PENPOT_MCP_ALLOWED_HOSTS: " , " }]) {
        const guard = RequestGuard.fromEnvironment(env, true);
        assert.equal(guard.allowsAny(), false);
        assert.equal(guard.describe(), "localhost, 127.0.0.1, [::1], penpot-mcp");
        assert.equal(guard.check({ host: "penpot.example.com" }).isAllowed, false);
    }
});

test("a public URI that is not an HTTP(S) URI stops a multi-user server from starting", () => {
    for (const uri of ["penpot.example.com", "ftp://penpot.example.com", "not a url"]) {
        assert.throws(() => RequestGuard.fromEnvironment({ PENPOT_PUBLIC_URI: uri }, true), /PENPOT_PUBLIC_URI/);
    }
});

test("multi-user mode also allows the hosts of PENPOT_TRUSTED_ORIGINS, which serve the same frontend and plugin", () => {
    const guard = RequestGuard.fromEnvironment(
        {
            PENPOT_PUBLIC_URI: "https://penpot.example.com",
            PENPOT_TRUSTED_ORIGINS: "https://alt.example.com:8443, https://Other.example.com\nhttp://localhost:9001",
        },
        true
    );
    assert.equal(
        guard.describe(),
        "localhost, 127.0.0.1, [::1], penpot-mcp, penpot.example.com, alt.example.com, other.example.com"
    );
    const alias = { host: "penpot-mcp:4402", origin: "https://alt.example.com:8443" };
    assert.equal(guard.checkWebSocket(alias).isAllowed, true);
    assert.equal(guard.check({ host: "penpot-mcp:4401", origin: "https://other.example.com" }).isAllowed, true);
    assert.equal(guard.check({ host: "penpot-mcp:4401", origin: "https://evil.attacker.example" }).isAllowed, false);
});

test("a malformed entry of PENPOT_TRUSTED_ORIGINS is ignored with a warning, not trusted and not fatal", () => {
    const guard = RequestGuard.fromEnvironment(
        {
            PENPOT_PUBLIC_URI: "https://penpot.example.com",
            PENPOT_TRUSTED_ORIGINS: "ftp://files.example.com, not a url, javascript:alert(1), https://ok.example.com",
        },
        true
    );
    assert.equal(guard.describe(), "localhost, 127.0.0.1, [::1], penpot-mcp, penpot.example.com, ok.example.com");
});

test("trusted origins widen only the multi-user default, never an explicit allowlist or single-user mode", () => {
    const env = { PENPOT_TRUSTED_ORIGINS: "https://alt.example.com" };
    assert.equal(RequestGuard.fromEnvironment(env, false).check({ host: "alt.example.com" }).isAllowed, false);
    assert.equal(
        RequestGuard.fromEnvironment({ ...env, PENPOT_MCP_ALLOWED_HOSTS: "penpot.example.com" }, true).check({
            host: "alt.example.com",
        }).isAllowed,
        false
    );
});

test("an empty Origin header does not count as an Origin on the plugin WebSocket", () => {
    const guard = RequestGuard.fromEnvironment({ PENPOT_PUBLIC_URI: "https://penpot.example.com" }, true);
    const result = guard.checkWebSocket({ host: "penpot-mcp:4402", origin: "" });
    assert.equal(result.isAllowed, false);
    assert.match(result.reason, /Origin header is required/);
});

test("a plugin WebSocket needs an Origin in multi-user mode, an HTTP request does not", () => {
    const guard = RequestGuard.fromEnvironment({ PENPOT_PUBLIC_URI: "https://penpot.example.com" }, true);
    const headers = { host: "penpot-mcp:4402" };
    assert.equal(guard.checkWebSocket(headers).isAllowed, false);
    assert.match(guard.checkWebSocket(headers).reason, /Origin/);
    assert.equal(guard.checkWebSocket({ ...headers, origin: "https://penpot.example.com" }).isAllowed, true);
    assert.equal(guard.checkWebSocket({ ...headers, origin: "https://evil.attacker.example" }).isAllowed, false);
    assert.equal(guard.check(headers).isAllowed, true);
});

test("an explicit allowlist in multi-user mode also requires an Origin on the plugin WebSocket", () => {
    const guard = RequestGuard.fromEnvironment({ PENPOT_MCP_ALLOWED_HOSTS: "penpot.example.com" }, true);
    assert.equal(guard.checkWebSocket({ host: "penpot.example.com" }).isAllowed, false);
    assert.equal(
        guard.checkWebSocket({ host: "penpot.example.com", origin: "https://penpot.example.com" }).isAllowed,
        true
    );
});

test("single-user mode does not require an Origin on the plugin WebSocket", () => {
    const guard = RequestGuard.fromEnvironment({}, false);
    assert.equal(guard.checkWebSocket({ host: "localhost:4402" }).isAllowed, true);
});

test("the wildcard is the explicit opt-in that turns the check off in multi-user mode", () => {
    const guard = RequestGuard.fromEnvironment({ PENPOT_MCP_ALLOWED_HOSTS: "*" }, true);
    assert.equal(guard.allowsAny(), true);
    assert.equal(guard.describe(), "<any>");
    assert.equal(guard.checkWebSocket({ host: "any.example" }).isAllowed, true);
});

test("the configured hosts replace the default in either mode", () => {
    for (const isMultiUserMode of [false, true]) {
        const guard = RequestGuard.fromEnvironment(
            { PENPOT_MCP_ALLOWED_HOSTS: " Penpot.Example.com, localhost " },
            isMultiUserMode
        );
        assert.equal(guard.describe(), "penpot.example.com, localhost");
        assert.equal(guard.check({ host: "penpot.example.com", origin: "https://penpot.example.com" }).isAllowed, true);
        assert.equal(guard.check({ host: "localhost:4401" }).isAllowed, true);
        assert.equal(guard.check({ host: "127.0.0.1:4401" }).isAllowed, false);
        assert.equal(guard.check({ host: "penpot.example.com", origin: "https://attacker.example" }).isAllowed, false);
    }
});

test("the wildcard turns the check off in single-user mode", () => {
    const guard = RequestGuard.fromEnvironment({ PENPOT_MCP_ALLOWED_HOSTS: "localhost, *" }, false);
    assert.equal(guard.describe(), "<any>");
    assert.equal(guard.check({ host: "attacker.example", origin: "https://attacker.example" }).isAllowed, true);
});

test("hostnames, bracketed IPv6 addresses and the wildcard are valid entries", () => {
    const guard = RequestGuard.fromEnvironment(
        { PENPOT_MCP_ALLOWED_HOSTS: "localhost, 127.0.0.1, [::1], penpot-mcp, penpot_mcp, penpot.example.com" },
        false
    );
    assert.equal(guard.check({ host: "penpot-mcp:4402" }).isAllowed, true);
    assert.equal(guard.check({ host: "[::1]:4401" }).isAllowed, true);
});

test("entries with a scheme, port or path stop the server from starting", () => {
    for (const entry of ["http://localhost", "localhost:4401", "localhost/", "[::1]:4401", "local host"]) {
        assert.throws(
            () => RequestGuard.fromEnvironment({ PENPOT_MCP_ALLOWED_HOSTS: `localhost, ${entry}` }, false),
            (error: Error) => error.message.includes(`"${entry}"`)
        );
    }
});
