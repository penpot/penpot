import { spawn } from "node:child_process";
import { createRequire } from "node:module";
import { existsSync, readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";

/** Resolves an already prepared runtime without triggering Electron's synchronous lazy downloader. */
export function getElectronExecutable(desktopRoot: string): string {
    const require = createRequire(resolve(desktopRoot, "package.json"));
    const root = dirname(require.resolve("electron/package.json"));
    const pathFile = resolve(root, "path.txt");
    const missing = () =>
        new Error(
            "Electron runtime is not prepared. Run pnpm run bootstrap --desktop (or pnpm run build:desktop) from mcp/ before calling open_tab."
        );
    if (!existsSync(pathFile)) {
        throw missing();
    }
    const executable = resolve(root, "dist", readFileSync(pathFile, "utf8").trim());
    if (!existsSync(executable)) {
        throw missing();
    }
    return executable;
}

/** Detached native process with console output and explicit abnormal-exit reporting. */
export class DesktopProcess {
    async launch(
        executable: string,
        entry: string,
        args: string[],
        env: NodeJS.ProcessEnv,
        failed: (error: Error) => void
    ): Promise<void> {
        await new Promise<void>((resolve, reject) => {
            // End Electron switch parsing before app URLs. On Windows, its URL guard
            // otherwise rejects subsequent arguments with exit -1 before app JS runs.
            // Chromium severity 3 is fatal-only; wrapper console logs remain unaffected.
            const child = spawn(executable, [entry, "--log-level=3", "--", ...args], {
                detached: true,
                // Preserve app diagnostics in the server console; never log the secret launch arguments.
                stdio: ["ignore", "inherit", "inherit"],
                windowsHide: true,
                env,
            });
            child.once("error", (error) => {
                failed(error);
                reject(error);
            });
            child.once("spawn", () => {
                child.unref();
                resolve();
            });
            child.once("exit", (code, signal) => {
                // A second instance normally exits with zero after handing its request to the first.
                if (code !== 0 || signal) {
                    failed(
                        new Error(
                            `Electron exited with ${signal ? `signal ${signal}` : `code ${code}`}. See the MCP server console for desktop diagnostics.`
                        )
                    );
                }
            });
        });
    }
}
