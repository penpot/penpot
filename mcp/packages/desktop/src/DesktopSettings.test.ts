import assert from "node:assert/strict";
import test, { type TestContext } from "node:test";
import { mkdtempSync, mkdirSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { DesktopSettings } from "./DesktopSettings";
import { DesktopLogger } from "./DesktopLogger";

class TestLogger extends DesktopLogger {
    readonly errors: unknown[] = [];
    override error(_event: string, error: unknown): void {
        this.errors.push(error);
    }
}

function fixture(t: TestContext) {
    const directory = mkdtempSync(join(tmpdir(), "desktop-settings-"));
    t.after(() => rmSync(directory, { recursive: true, force: true }));
    const logger = new TestLogger();
    const path = join(directory, "profile", "settings.json");
    return { directory, path, logger, load: () => new DesktopSettings(join(directory, "profile"), logger) };
}

test("missing settings default to visible startup without an error", (t) => {
    const f = fixture(t);
    assert.equal(f.load().startInTray, false);
    assert.equal(f.logger.errors.length, 0);
});

test("startup preference persists both enabled and disabled across launches", (t) => {
    const f = fixture(t);
    const settings = f.load();
    settings.setStartInTray(true);
    assert.equal(settings.startInTray, true);
    assert.equal(f.load().startInTray, true);
    settings.setStartInTray(false);
    assert.equal(f.load().startInTray, false);
    assert.deepEqual(JSON.parse(readFileSync(f.path, "utf8")), { startInTray: false });
    assert.deepEqual(readdirSync(join(f.directory, "profile")), ["settings.json"]);
});

test("invalid settings fall back to visible startup and report the problem", (t) => {
    const f = fixture(t);
    mkdirSync(join(f.directory, "profile"));
    for (const contents of ["{", "null", "[]", '{"startInTray":"true"}']) {
        writeFileSync(f.path, contents);
        assert.equal(f.load().startInTray, false);
    }
    assert.equal(f.logger.errors.length, 4);
});

test("failed writes retain the previous preference and remove the temporary file", (t) => {
    const f = fixture(t);
    const settings = f.load();
    settings.setStartInTray(true);
    rmSync(f.path);
    mkdirSync(f.path);
    assert.throws(() => settings.setStartInTray(false));
    assert.equal(settings.startInTray, true);
    assert.deepEqual(readdirSync(join(f.directory, "profile")), ["settings.json"]);
});

test("tray startup requires an enabled preference, a supported platform and a created tray", (t) => {
    const settings = fixture(t).load();
    for (const platform of ["win32", "darwin", "linux"] as const) {
        assert.equal(settings.shouldStartInTray(platform, true), false);
    }
    settings.setStartInTray(true);
    assert.equal(settings.shouldStartInTray("win32", true), true);
    assert.equal(settings.shouldStartInTray("darwin", true), true);
    assert.equal(settings.shouldStartInTray("linux", true), false);
    assert.equal(settings.shouldStartInTray("win32", false), false);
    assert.equal(settings.shouldStartInTray("darwin", false), false);
});
