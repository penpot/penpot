import assert from "node:assert/strict";
import test from "node:test";
import { getConfig, getHandoffConfig } from "./config";

test("app arguments after the Electron delimiter configure startup and instance handoff", () => {
    const config = getConfig(
        [
            "electron.exe",
            "main.cjs",
            "--",
            "--penpot-url",
            "https://localhost:3449",
            "--mcp-websocket-url",
            "ws://127.0.0.1:4412",
            "--status-url",
            "http://127.0.0.1:4411/desktop/status",
            "--status-token",
            "test-token",
            "--open-request-id",
            "request-1",
        ],
        {}
    );
    assert.equal(new URL(config.penpotUrl).origin, "https://localhost:3449");
    assert.equal(new URL(config.penpotUrl).searchParams.get("mcp"), "local");
    assert.equal(new URL(config.penpotUrl).searchParams.get("mcp-ws"), "ws://127.0.0.1:4412");
    assert.equal(config.webSocketUrl, "ws://127.0.0.1:4412");
    assert.equal(config.statusUrl, "http://127.0.0.1:4411/desktop/status");
    assert.equal(config.statusToken, "test-token");
    assert.equal(config.openRequestId, "request-1");
    assert.deepEqual(getHandoffConfig({ config }), config);
});

test("local activation preserves configured Penpot path and route", () => {
    const config = getConfig(["--penpot-url", "https://penpot.example/app/?screen=workspace"], {});
    assert.equal(
        config.penpotUrl,
        "https://penpot.example/app/?screen=workspace&mcp=local&mcp-ws=ws%3A%2F%2Flocalhost%3A4402"
    );
    assert.equal(config.statusUrl, undefined);
});

test("configured socket is propagated to the tab and survives native handoff", () => {
    const config = getConfig(["--mcp-websocket-url", "ws://localhost:4412"], {});
    assert.equal(new URL(config.penpotUrl).searchParams.get("mcp-ws"), "ws://localhost:4412");
    assert.deepEqual(getHandoffConfig({ config }), config);
});

test("local socket configuration rejects remote targets and malformed endpoints", () => {
    for (const url of [
        "https://localhost:4412",
        "ws://foreign.example:4412",
        "ws://user@localhost:4412",
        "ws://localhost:4412/path",
        "ws://localhost:4412/?token=x",
        "ws://localhost:70000",
        "ws://localhost:0",
    ]) {
        assert.throws(() => getConfig(["--mcp-websocket-url", url], {}));
    }
});

test("desktop reports can only target the local server with a token", () => {
    assert.throws(() =>
        getConfig(["--status-url", "https://foreign.example/desktop/status", "--status-token", "x"], {})
    );
    assert.throws(() => getConfig(["--status-url", "http://localhost:4401/desktop/status"], {}));
    assert.throws(() => getConfig(["--penpot-url", "javascript:alert(1)"], {}));
    assert.throws(() => getConfig(["--penpot-url"], {}));
    assert.equal(
        getConfig(["--status-url", "http://localhost:4401/desktop/status", "--status-token", "x"], {}).statusToken,
        "x"
    );
});

test("single-instance handoff preserves callback configuration and validates its origin", () => {
    const config = getConfig(["--status-url", "http://localhost:4401/desktop/status", "--status-token", "restart"], {});
    assert.deepEqual(getHandoffConfig({ config }), config);
    assert.deepEqual(getHandoffConfig({ config: { ...config, openRequestId: "request-1" } }), {
        ...config,
        openRequestId: "request-1",
    });
    assert.throws(() => getHandoffConfig({ config: { ...config, openRequestId: "bad id" } }));
    assert.throws(() => getConfig(["--open-request-id", "request-1"], {}));
    assert.throws(() => getHandoffConfig({ config: { ...config, statusUrl: "https://foreign.example" } }));
    assert.throws(() => getHandoffConfig(null));
});
