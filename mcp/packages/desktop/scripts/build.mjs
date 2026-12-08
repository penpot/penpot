import { build } from "esbuild";
import { createRequire } from "node:module";
import { spawnSync } from "node:child_process";

// Prepare the platform-specific runtime during bootstrap, never inside open_tab's timeout.
const require = createRequire(import.meta.url);
const install = spawnSync(process.execPath, [require.resolve("electron/install.js")], { stdio: "inherit" });
if (install.error) {
    throw install.error;
}
if (install.status !== 0) {
    throw new Error(`Electron runtime preparation failed (${install.status}).`);
}
console.log("Electron runtime prepared.");

// Explicit script name prevents recursive server-only builds from packaging Electron.
await build({
    entryPoints: ["src/main.ts", "src/preload.ts"],
    outdir: "dist",
    outExtension: { ".js": ".cjs" },
    bundle: true,
    platform: "node",
    target: "node24",
    format: "cjs",
    external: ["electron"],
    sourcemap: true,
});
