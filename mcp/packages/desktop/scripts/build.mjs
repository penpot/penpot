import { build } from "esbuild";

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
