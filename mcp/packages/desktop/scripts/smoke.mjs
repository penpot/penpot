import { build } from "esbuild";
import { spawn } from "node:child_process";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import electron from "electron";

await build({
    entryPoints: ["scripts/smoke-runner.ts"],
    outfile: "dist/smoke.cjs",
    bundle: true,
    platform: "node",
    format: "cjs",
    external: ["electron"],
});
// Exercise both fresh server startup and a tool relaunch after the app has quit.
for (const initialMode of ["startup", "tool", "tray", "tray-tool"]) {
    const profile = await mkdtemp(join(tmpdir(), "penpot-desktop-smoke-"));
    const args = [resolve("dist/smoke.cjs"), "--user-data-dir=" + profile];
    if (process.env.PENPOT_DESKTOP_TEST_NO_SANDBOX === "true") {
        args.push("--no-sandbox");
    }
    const env = { ...process.env, PENPOT_DESKTOP_SMOKE_INITIAL_MODE: initialMode };
    delete env.ELECTRON_RUN_AS_NODE;
    try {
        console.log(`Native smoke initial mode: ${initialMode}`);
        const child = spawn(electron, args, { env, stdio: "inherit" });
        process.exitCode = await new Promise((resolve, reject) => {
            child.once("exit", (code) => resolve(code ?? 1));
            child.once("error", reject);
        });
    } finally {
        await rm(profile, { recursive: true, force: true });
    }
    if (process.exitCode !== 0) {
        break;
    }
}
