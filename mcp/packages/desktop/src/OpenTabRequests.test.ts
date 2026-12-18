import assert from "node:assert/strict";
import test from "node:test";
import type { DesktopStatus } from "@penpot/mcp-common";
import { OpenTabRequests } from "./OpenTabRequests";

function tab(
    id: string,
    authentication: "checking" | "login-required" | "authenticated",
    sessionId: string | null = null
): DesktopStatus["tabs"][number] {
    return {
        id,
        health: "ready",
        status: {
            version: 1,
            authentication,
            application: "ready",
            mcp: { status: sessionId ? "connected" : "disconnected", sessionId },
            workspace: { status: "none", fileId: null, fileName: null },
        },
    };
}

test("missing login ends creation immediately and subsequent login does not resume it", () => {
    const requests = new OpenTabRequests(() => {});
    requests.start("request", "tab");
    requests.observe(tab("tab", "login-required"));
    assert.match(requests.getResults()[0].error!, /login_required.*notify you/);
    requests.acknowledge(requests.getResults());
    requests.observe(tab("tab", "authenticated", "unexpected"));
    assert.deepEqual(requests.getResults(), []);
});

test("concurrent requests resolve only from their own connected tabs", () => {
    const requests = new OpenTabRequests(() => {});
    requests.start("first", "a");
    requests.start("second", "b");
    requests.observe(tab("unrelated", "authenticated", "wrong"));
    requests.observe(tab("a", "authenticated"));
    assert.deepEqual(requests.getResults(), []);
    requests.observe(tab("b", "authenticated", "session-b"));
    const delivered = requests.getResults();
    requests.observe(tab("a", "authenticated", "session-a"));
    requests.acknowledge(delivered);
    assert.deepEqual(requests.getResults(), [{ id: "first", sessionId: "session-a" }]);
});

test("creation timeout ends the request without later completing it", (t) => {
    t.mock.timers.enable({ apis: ["setTimeout"] });
    const requests = new OpenTabRequests(() => {});
    requests.start("request", "tab", 10);
    t.mock.timers.tick(10);
    assert.match(requests.getResults()[0].error!, /connection_timeout/);
    requests.observe(tab("tab", "authenticated", "too-late"));
    assert.equal(requests.getResults()[0].sessionId, undefined);
});

test("closing a tab fails only its pending creation and clears its timeout", (t) => {
    t.mock.timers.enable({ apis: ["setTimeout"] });
    const requests = new OpenTabRequests(() => {});
    requests.start("closed", "a", 10);
    requests.start("other", "b", 10);
    requests.tabClosed(tab("a", "checking"));
    assert.deepEqual(
        requests.getResults().map((result) => result.id),
        ["closed"]
    );
    assert.match(requests.getResults()[0].error!, /^tab_closed:/);
    requests.observe(tab("b", "authenticated", "session-b"));
    t.mock.timers.tick(10);
    assert.match(requests.getResults()[0].error!, /^tab_closed:/);
    assert.equal(requests.getResults()[1].sessionId, "session-b");
});

test("closing a connected tab replaces an undelivered success and survives a stale acknowledgement", () => {
    const requests = new OpenTabRequests(() => {});
    const connected = tab("a", "authenticated", "session-a");
    requests.start("request", "a");
    requests.observe(connected);
    const inFlight = requests.getResults();
    requests.tabClosed(connected);
    requests.acknowledge(inFlight);
    assert.match(requests.getResults()[0].error!, /^tab_closed:/);
    assert.equal(requests.getResults()[0].sessionId, undefined);
});

test("renderer failure returns an error instead of waiting for connection timeout", () => {
    const requests = new OpenTabRequests(() => {});
    requests.start("request", "tab");
    requests.observe({ id: "tab", health: "crashed", status: null, error: "Process gone" });
    assert.match(requests.getResults()[0].error!, /Process gone/);
});
