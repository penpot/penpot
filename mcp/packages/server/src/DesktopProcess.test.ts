import assert from "node:assert/strict";
import test from "node:test";
import childProcess from "node:child_process";
import { syncBuiltinESMExports } from "node:module";
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { DesktopProcess, getElectronExecutable } from "./DesktopProcess";

test(
    "detached process inherits console output and reports abnormal exit after spawn",
    { timeout: 10000 },
    async (t) => {
        const launcher = new DesktopProcess();
        const spawn = childProcess.spawn;
        t.mock.method(childProcess, "spawn", ((
            command: string,
            args: string[],
            options: import("node:child_process").SpawnOptions
        ) => {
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
            await launcher.launch(process.execPath, ["-e", "process.exit(7);"], process.env, failed);
            assert.match((await failure).message, /code 7.*console/);
        } finally {
            t.mock.restoreAll();
            syncBuiltinESMExports();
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
