import assert from "node:assert/strict";
import { beforeEach, test } from "node:test";
import express from "express";
import { McpAuthentication } from "./McpAuthentication";
import { FakeMcpTokenAuthority } from "./FakeMcpTokenAuthority";
import { TokenVerifier } from "./TokenVerifier";

let authority: FakeMcpTokenAuthority;
let verifier: TokenVerifier;

beforeEach(() => {
    authority = new FakeMcpTokenAuthority("query-token", "header-token", "valid", "alice");
    verifier = new TokenVerifier(authority);
});

test("OAuth is opt-in and requires multi-user mode", () => {
    assert.equal(new McpAuthentication(undefined, false).isOAuthEnabled, false);
    assert.equal(new McpAuthentication("", true, verifier).isOAuthEnabled, false);
    assert.throws(() => new McpAuthentication("https://penpot.example/api/mcp/oauth", false), /multi-user/);
    for (const uri of [
        "not a URL",
        "http://remote.example/auth",
        "https://user:secret@example.com/auth",
        "https://example.com/auth?x=1",
        "https://example.com/auth#fragment",
    ]) {
        assert.throws(() => new McpAuthentication(uri, true, verifier), /PENPOT_MCP_AUTH_URI/);
    }
    assert.equal(new McpAuthentication("http://localhost:3449/api/mcp/oauth", true, verifier).isOAuthEnabled, true);
});

test("multi-user mode requires a token verifier", () => {
    assert.throws(() => new McpAuthentication(undefined, true), /token verifier/);
});

async function withEndpoint(
    uri: string | undefined,
    run: (base: string, auth: McpAuthentication) => Promise<void>,
    allowUrlToken?: boolean,
    now?: () => number
) {
    const auth = new McpAuthentication(uri, true, verifier, allowUrlToken, now);
    const app = express();
    app.all("/mcp", async (req, res) => {
        const extracted = auth.authenticate(req, res);
        if (extracted.isRejected) return;
        const result = await auth.verify(extracted, res);
        if (!result.isRejected) res.json({ token: result.userToken ?? null, userId: result.userId ?? null });
    });
    const server = app.listen(0, "127.0.0.1");
    await new Promise<void>((resolve) => server.once("listening", resolve));
    const address = server.address();
    assert.ok(address && typeof address !== "string");
    try {
        await run(`http://127.0.0.1:${address.port}/mcp`, auth);
    } finally {
        await new Promise<void>((resolve, reject) => server.close((error) => (error ? reject(error) : resolve())));
    }
}

/**
 * Checks that a response is a 401 whose body and `WWW-Authenticate` header both say why, and returns the body.
 */
async function assertRejection(response: Response, error: string | undefined, description?: RegExp) {
    assert.equal(response.status, 401);
    const body = (await response.json()) as { error: string; error_description: string };
    assert.equal(body.error, error ?? "unauthorized");
    assert.ok(body.error_description.length > 20, "the 401 explains itself");
    if (description) assert.match(body.error_description, description);
    const challenge = response.headers.get("www-authenticate") ?? "";
    assert.ok(challenge.startsWith("Bearer "), challenge);
    assert.ok(challenge.includes(`error_description="${body.error_description}"`), challenge);
    return body;
}

test("missing credentials challenge the client only when OAuth is enabled", async () => {
    await withEndpoint(undefined, async (base) => {
        const response = await fetch(base);
        assert.equal(response.status, 200);
        assert.deepEqual(await response.json(), { token: null, userId: null });
    });
    await withEndpoint("https://penpot.example/api/mcp/oauth/", async (base) => {
        const response = await fetch(base);
        await assertRejection(response, undefined, /Authorization: Bearer/);
        assert.ok(
            response.headers
                .get("www-authenticate")!
                .startsWith('Bearer resource_metadata="https://penpot.example/api/mcp/oauth/resource", scope="mcp", ')
        );
        assert.equal(response.headers.get("cache-control"), "no-store");
    });
});

test("bearer credentials take precedence over query credentials when URL tokens are allowed", async () => {
    for (const uri of [undefined, "https://penpot.example/api/mcp/oauth"]) {
        await withEndpoint(
            uri,
            async (base) => {
                const bearer = await fetch(base + "?userToken=query-token", {
                    headers: { Authorization: "bEaReR header-token" },
                });
                assert.deepEqual(await bearer.json(), {
                    token: "header-token",
                    userId: FakeMcpTokenAuthority.profileOf("header-token"),
                });
                const query = await fetch(base + "?userToken=query-token");
                assert.deepEqual(await query.json(), {
                    token: "query-token",
                    userId: FakeMcpTokenAuthority.profileOf("query-token"),
                });
            },
            true
        );
    }
});

test("malformed credentials never fall back to another token", async () => {
    await withEndpoint("https://penpot.example/api/mcp/oauth", async (base) => {
        for (const header of ["Basic abc", "Bearer", "Bearer two tokens", "Bearer a, Bearer b"]) {
            const response = await fetch(base + "?userToken=valid", { headers: { Authorization: header } });
            await assertRejection(response, "invalid_token", /Bearer header/);
        }
        for (const query of ["?userToken=a&userToken=b", "?userToken=", "?userToken=a%20b"]) {
            await assertRejection(await fetch(base + query), "invalid_token", /not a valid/);
        }
    });
});

test("a token in the URL is refused by default, and the 401 says to send a header", async () => {
    await withEndpoint(undefined, async (base) => {
        const query = await fetch(base + "?userToken=query-token");
        await assertRejection(query, "invalid_token", /send the token as an Authorization: Bearer header/);
        const bearer = await fetch(base, { headers: { Authorization: "Bearer header-token" } });
        assert.equal(bearer.status, 200);
    });
});

test("a token in the URL is refused when the setting is explicitly off, and the 401 says to send a header", async () => {
    await withEndpoint(
        undefined,
        async (base) => {
            const query = await fetch(base + "?userToken=query-token");
            await assertRejection(query, "invalid_token", /send the token as an Authorization: Bearer header/);
            const bearer = await fetch(base, { headers: { Authorization: "Bearer header-token" } });
            assert.equal(bearer.status, 200);
        },
        false
    );
});

test("a token in the URL is deprecated: it works, the response warns, and the log warns without the token", async (t) => {
    let now = 1_000_000;
    await withEndpoint(
        undefined,
        async (base, auth) => {
            const warn = t.mock.method((auth as any).logger, "warn");
            const first = await fetch(base + "?userToken=query-token");
            assert.equal(first.status, 200);
            assert.match(first.headers.get("warning") ?? "", /^299 - ".*Authorization: Bearer/);
            await fetch(base + "?userToken=query-token");
            await fetch(base + "?userToken=query-token");
            assert.equal(warn.mock.callCount(), 1, "one warning per minute, not one per request");
            now += 60_000;
            await fetch(base + "?userToken=query-token");
            assert.equal(warn.mock.callCount(), 2);
            const logged = JSON.stringify(warn.mock.calls.map((call: { arguments: unknown[] }) => call.arguments));
            assert.match(logged, /DEPRECATED/);
            assert.equal(logged.includes("query-token"), false);
            assert.equal(warn.mock.calls[0].arguments[1], 1);
            assert.equal(warn.mock.calls[1].arguments[1], 3, "it counts the requests since the last warning");
            // the header form is not deprecated
            const bearer = await fetch(base, { headers: { Authorization: "Bearer header-token" } });
            assert.equal(bearer.headers.get("warning"), null);
            assert.equal(warn.mock.callCount(), 2);
        },
        true,
        () => now
    );
});

test("an invented, revoked or foreign token is refused with 401 and never reaches the handler", async () => {
    await withEndpoint(undefined, async (base) => {
        for (const token of ["invented", "alice-but-misspelled"]) {
            const response = await fetch(base, { headers: { Authorization: `Bearer ${token}` } });
            await assertRejection(response, "invalid_token", /unknown, expired or revoked/);
        }
        authority.revoke("valid");
        await assertRejection(
            await fetch(base, { headers: { Authorization: "Bearer valid" } }),
            "invalid_token",
            /Generate a new MCP key/
        );
    });
});

test("an unreachable backend answers 503 rather than accepting the token", async () => {
    authority.unavailable = true;
    await withEndpoint(undefined, async (base) => {
        const response = await fetch(base, { headers: { Authorization: "Bearer alice" } });
        assert.equal(response.status, 503);
        const body = (await response.json()) as { error: string; error_description: string };
        assert.equal(body.error, "token_verification_unavailable");
        assert.match(body.error_description, /retry later/);
    });
});

test("a request without a token is not verified, since it can reach no user's session", async () => {
    await withEndpoint(undefined, async (base) => {
        const response = await fetch(base);
        assert.equal(response.status, 200);
        assert.equal(authority.calls, 0);
    });
});

test("a token longer than any Penpot token is refused before the backend sees it", async () => {
    await withEndpoint(undefined, async (base) => {
        const response = await fetch(base, { headers: { Authorization: `Bearer ${"a".repeat(5000)}` } });
        assert.equal(response.status, 401);
        assert.equal(authority.calls, 0);
    });
});
