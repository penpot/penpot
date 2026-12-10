import assert from "node:assert/strict";
import test from "node:test";
import { build } from "vite";

test("the release HTML loads a content-hashed UI script and the manifest entry stays stable", async () => {
    const result = await build({
        configFile: "vite.release.config.ts",
        build: { write: false },
        logLevel: "silent",
    });
    assert.ok(!Array.isArray(result) && "output" in result, "expected one bundle");

    const html = result.output.find((file) => file.type === "asset" && file.fileName === "index.html");
    assert.ok(html && typeof html.source === "string", "expected generated index.html");

    const script = html.source.match(/<script\b[^>]*\bsrc="\.\/(assets\/index-[\w-]+\.js)"/);
    assert.ok(script, "expected index.html to reference a relative, content-hashed UI script");
    assert.ok(result.output.some((file) => file.type === "chunk" && file.fileName === script[1]));
    assert.ok(result.output.some((file) => file.type === "chunk" && file.fileName === "plugin.js"));
});
