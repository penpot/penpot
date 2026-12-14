import assert from "node:assert/strict";
import test from "node:test";
import childProcess from "node:child_process";
import { syncBuiltinESMExports } from "node:module";
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { DesktopProcess, getElectronExecutable } from "./DesktopProcess";

test(
    "desktop launch separates app URLs from Electron switches and reports abnormal exits",
    { timeout: 10000 },
    async (t) => {
        const directory = mkdtempSync(join(tmpdir(), "penpot-desktop-launch-"));
        const entry = join(directory, "main.cjs");
        // A real child verifies launch/exit handling without requiring a graphical display.
        writeFileSync(entry, "process.exit(7);");
        const appArgs = [
            "--penpot-url",
            "https://localhost:3449",
            "--status-url",
            "http://localhost:4411/desktop/status",
        ];
        const launcher = new DesktopProcess();
        const spawn = childProcess.spawn;
        t.mock.method(childProcess, "spawn", ((
            command: string,
            args: string[],
            options: import("node:child_process").SpawnOptions
        ) => {
            // Electron's Windows URL guard exits before JS starts if a URL is followed
            // by another argument without this delimiter (exit -1 / 4294967295).
            assert.deepEqual(args, [entry, "--log-level=3", "--", ...appArgs]);
            assert.deepEqual(options.stdio, ["ignore", "inherit", "inherit"]);
            assert.equal(options.detached, true);
            return spawn(command, args, options);
        }) as typeof spawn);
        syncBuiltinESMExports();
        try {
            let failed!: (error: Error) => void;
            const failure = new Promise<Error>((resolve) => {
                failed = resolve;
            });
            await launcher.launch(process.execPath, entry, appArgs, process.env, failed);
            assert.match((await failure).message, /code 7.*console/);
        } finally {
            t.mock.restoreAll();
            syncBuiltinESMExports();
            rmSync(directory, { recursive: true, force: true });
        }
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
