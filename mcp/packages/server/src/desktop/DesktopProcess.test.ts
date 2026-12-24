import assert from "node:assert/strict";
import test from "node:test";
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { DesktopProcess, getElectronExecutable } from "./DesktopProcess";

test(
    "desktop launch separates app URLs from Electron switches and reports abnormal exits",
    { timeout: 10000 },
    async (t) => {
        const directory = mkdtempSync(join(tmpdir(), "penpot-desktop-launch-"));
        t.after(() => rmSync(directory, { recursive: true, force: true }));
        const entry = join(directory, "main.cjs");
        const appArgs = [
            "--penpot-url",
            "https://localhost:3449",
            "--status-url",
            "http://localhost:4411/desktop/status",
        ];
        // On Windows, Electron can exit before startup if URLs precede the delimiter.
        // Stand in for Electron and check the arguments the child actually receives.
        writeFileSync(
            entry,
            `
            const assert = require("node:assert/strict");
            assert.deepEqual(process.argv.slice(process.argv.indexOf("--")), ["--", ...${JSON.stringify(appArgs)}]);
            process.exit(7);
        `
        );
        const failure = new Promise<Error>((resolve, reject) => {
            void new DesktopProcess().launch(process.execPath, entry, appArgs, process.env, resolve).catch(reject);
        });
        assert.match((await failure).message, /code 7/);
    }
);

test("missing runtime fails without loading Electron's lazy downloader", () => {
    const directory = mkdtempSync(join(tmpdir(), "penpot-desktop-runtime-"));
    const electron = join(directory, "node_modules", "electron");
    mkdirSync(electron, { recursive: true });
    writeFileSync(join(directory, "package.json"), "{}");
    writeFileSync(join(electron, "package.json"), '{"main":"index.js"}');
    writeFileSync(join(electron, "index.js"), 'throw new Error("Lazy downloader must not run");');
    try {
        assert.throws(() => getElectronExecutable(directory), /runtime is not prepared/);
        writeFileSync(join(electron, "path.txt"), "test-electron");
        assert.throws(() => getElectronExecutable(directory), /runtime is not prepared/);
        mkdirSync(join(electron, "dist"));
        writeFileSync(join(electron, "dist", "test-electron"), "prepared runtime");
        assert.equal(getElectronExecutable(directory), join(electron, "dist", "test-electron"));
    } finally {
        rmSync(directory, { recursive: true, force: true });
    }
});
