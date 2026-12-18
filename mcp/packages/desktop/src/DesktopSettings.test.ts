import assert from "node:assert/strict";
import test, { type TestContext } from "node:test";
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { DesktopSettings } from "./DesktopSettings";
import { DesktopLogger } from "./DesktopLogger";

function fixture(t: TestContext) {
    const directory = mkdtempSync(join(tmpdir(), "desktop-settings-"));
    t.after(() => rmSync(directory, { recursive: true, force: true }));
    const logger = new DesktopLogger();
    t.mock.method(logger, "error", () => {});
    return { path: join(directory, "settings.json"), load: () => new DesktopSettings(directory, logger) };
}

test("tray startup is opt-in and persists across launches", (t) => {
    const { load } = fixture(t);
    const settings = load();
    assert.equal(settings.shouldStartInTray("win32", true), false);
    settings.setStartInTray(true);
    assert.equal(load().shouldStartInTray("win32", true), true);
    assert.equal(load().shouldStartInTray("win32", false), false);
    settings.setStartInTray(false);
    assert.equal(load().startInTray, false);
});

test("invalid settings fall back to visible startup", (t) => {
    const { path, load } = fixture(t);
    for (const contents of ["{", '{"startInTray":"true"}']) {
        writeFileSync(path, contents);
        assert.equal(load().startInTray, false);
    }
});

test("failed writes retain the previous preference", (t) => {
    const f = fixture(t);
    const settings = f.load();
    settings.setStartInTray(true);
    rmSync(f.path);
    mkdirSync(f.path);
    assert.throws(() => settings.setStartInTray(false));
    assert.equal(settings.startInTray, true);
});
