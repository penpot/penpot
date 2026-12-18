import assert from "node:assert/strict";
import { once } from "node:events";
import { createServer, type Server } from "node:http";
import { afterEach, beforeEach, test } from "node:test";
import { InvalidTokenError, PenpotBackendClient, TokenVerificationUnavailableError } from "./PenpotBackendClient";

const PROFILE_ID = "0f8b5a0e-1d3c-4a52-9a53-0d7f6f7a1c11";

let backend: Server;
let client: PenpotBackendClient;
let reply: { status: number; body: string; location?: string };
let requests: { method?: string; url?: string; authorization?: string; client?: string; body: string }[];

beforeEach(async () => {
    requests = [];
    reply = { status: 200, body: JSON.stringify({ id: PROFILE_ID }) };
    backend = createServer(async (req, res) => {
        let body = "";
        for await (const chunk of req) body += chunk;
        requests.push({
            method: req.method,
            url: req.url,
            authorization: req.headers.authorization,
            client: req.headers["x-client"] as string,
            body,
        });
        res.writeHead(reply.status, {
            "content-type": "application/json",
            ...(reply.location ? { location: reply.location } : {}),
        });
        res.end(reply.body);
    });
    backend.listen(0, "127.0.0.1");
    await once(backend, "listening");
    const address = backend.address();
    assert.ok(address && typeof address === "object");
    client = new PenpotBackendClient(`http://127.0.0.1:${address.port}/penpot`);
});

afterEach(async () => {
    backend.closeAllConnections();
    await new Promise<void>((resolve, reject) => backend.close((error) => (error ? reject(error) : resolve())));
});

test("verifies a token with the backend's token authentication and returns the owner's profile ID", async () => {
    assert.equal(await client.verifyMcpToken("the-token"), PROFILE_ID);
    assert.deepEqual(requests, [
        {
            method: "POST",
            url: "/penpot/api/main/methods/verify-mcp-token",
            authorization: "Token the-token",
            client: "penpot-mcp",
            body: "{}",
        },
    ]);
});

test("normalizes the case of the profile ID", async () => {
    reply = { status: 200, body: JSON.stringify({ id: PROFILE_ID.toUpperCase() }) };
    assert.equal(await client.verifyMcpToken("t"), PROFILE_ID);
});

// the bodies the backend sends: the `type` and `code` of the error it raised
const REFUSALS: Array<[number, Record<string, string>]> = [
    [401, { type: "authentication", code: "authentication-required" }],
    [401, {}],
    [403, { type: "authorization", code: "token-auth-required" }],
    [403, { type: "authorization", code: "profile-blocked" }],
    [403, { type: "authorization", code: "profile-not-active" }],
    [404, { type: "not-found", code: "object-not-found" }],
];

for (const [status, body] of REFUSALS) {
    test(`a ${status} answer ${JSON.stringify(body)} means the token is not accepted`, async () => {
        reply = { status, body: JSON.stringify(body) };
        await assert.rejects(client.verifyMcpToken("t"), InvalidTokenError);
    });
}

// An old, rolled-back or misrouted backend answers 404 to a method it does not know, and a proxy may answer
// 403 or 404 in its own name: that says nothing about the key, which must not be reported as a bad key.
for (const [status, body] of [
    [404, JSON.stringify({ type: "not-found" })],
    [404, "<html>Not Found</html>"],
    [404, ""],
    [405, JSON.stringify({ type: "restriction", code: "method-not-allowed" })],
    [403, "<html>Forbidden</html>"],
    [403, JSON.stringify({ type: "authorization", code: "missing-perms" })],
] as Array<[number, string]>) {
    test(`a ${status} answer ${JSON.stringify(body)} without a refusal code does not decide the token`, async () => {
        reply = { status, body };
        await assert.rejects(client.verifyMcpToken("t"), TokenVerificationUnavailableError);
    });
}

test("a backend without verify-mcp-token is reported in the log, not as a bad key", async (t) => {
    reply = { status: 404, body: JSON.stringify({ type: "not-found" }) };
    const log = t.mock.method((client as any).logger, "error");
    await assert.rejects(client.verifyMcpToken("secret-token"), /does not offer verify-mcp-token.*upgrade the backend/);
    assert.equal(log.mock.callCount(), 1);
    const logged = JSON.stringify(log.mock.calls.map((call: { arguments: unknown[] }) => call.arguments));
    assert.match(logged, /lacks the method/);
    assert.equal(logged.includes("secret-token"), false);
});

test("a backend that never answers does not decide the token, within the time limit", async () => {
    backend.removeAllListeners("request");
    backend.on("request", () => {
        // never answers
    });
    const address = backend.address();
    assert.ok(address && typeof address === "object");
    const impatient = new PenpotBackendClient(`http://127.0.0.1:${address.port}/penpot`, 200);
    const started = Date.now();
    await assert.rejects(impatient.verifyMcpToken("t"), TokenVerificationUnavailableError);
    assert.ok(Date.now() - started < 5_000);
});

test("a backend that stalls in the middle of an error body does not decide the token, within the time limit", async () => {
    backend.removeAllListeners("request");
    backend.on("request", (_req, res) => {
        res.writeHead(403, { "content-type": "application/json" });
        res.write('{"type":"authorization",');
        // never finishes the body
    });
    const address = backend.address();
    assert.ok(address && typeof address === "object");
    const impatient = new PenpotBackendClient(`http://127.0.0.1:${address.port}/penpot`, 200);
    await assert.rejects(impatient.verifyMcpToken("t"), TokenVerificationUnavailableError);
});

for (const status of [400, 429, 500, 502, 503]) {
    test(`a ${status} answer does not decide the token`, async () => {
        reply = { status, body: "{}" };
        await assert.rejects(client.verifyMcpToken("t"), TokenVerificationUnavailableError);
    });
}

test("a redirect is not followed and does not decide the token", async () => {
    reply = { status: 307, body: "", location: "http://127.0.0.1:1/elsewhere" };
    await assert.rejects(client.verifyMcpToken("t"), TokenVerificationUnavailableError);
    assert.equal(requests.length, 1);
});

for (const [name, body] of [
    ["not JSON", "<html>"],
    ["no id", "{}"],
    ["an id that is not a UUID", JSON.stringify({ id: "alice" })],
    ["a non-string id", JSON.stringify({ id: 7 })],
]) {
    test(`an accepted answer with ${name} does not decide the token`, async () => {
        reply = { status: 200, body };
        await assert.rejects(client.verifyMcpToken("t"), TokenVerificationUnavailableError);
    });
}

test("an unreachable backend does not decide the token", async () => {
    backend.closeAllConnections();
    await new Promise<void>((resolve) => backend.close(() => resolve()));
    await assert.rejects(client.verifyMcpToken("t"), TokenVerificationUnavailableError);
    // restore a listening server for the shared teardown
    backend = createServer();
    backend.listen(0, "127.0.0.1");
    await once(backend, "listening");
});
