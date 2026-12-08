import assert from "node:assert/strict";
import test from "node:test";
import { getConfig, getHandoffConfig } from "./config";

test("local activation preserves configured Penpot path and route", () => {
    const config = getConfig(["--penpot-url", "https://penpot.example/app/?screen=workspace"], {});
    assert.equal(config.penpotUrl, "https://penpot.example/app/?screen=workspace&mcp=local");
    assert.equal(config.statusUrl, undefined);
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
