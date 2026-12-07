import { randomBytes } from "node:crypto";
import { spawn } from "node:child_process";
import { createRequire } from "node:module";
import { existsSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { resolve } from "node:path";
import { z } from "zod";
import type { DesktopStatus } from "@penpot/mcp-common";

/** Validates the small report sent by the native process; no arbitrary app data is retained. */
const statusSchema = z.object({
    tabs: z
        .array(
            z.object({
                id: z.string().max(128),
                health: z.enum(["loading", "ready", "unavailable", "unresponsive", "crashed"]),
                error: z.string().max(2000).optional(),
                status: z
                    .object({
                        version: z.literal(1),
                        authentication: z.enum(["checking", "login-required", "authenticated"]),
                        application: z.enum(["ready", "error"]),
                        mcp: z.object({ status: z.string().max(64), sessionId: z.string().max(128).nullable() }),
                        workspace: z.object({
                            status: z.enum(["none", "loading", "ready"]),
                            fileId: z.string().max(128).nullable(),
                            fileName: z.string().max(1024).nullable(),
                        }),
                    })
                    .nullable(),
            })
        )
        .max(32),
});

/**
 * Optional native-app integration. This controller never owns the lifetime of the app:
 * it starts a detached process or reattaches through Electron's single-instance mechanism.
 */
export class DesktopApp {
    readonly token = randomBytes(32).toString("hex");
    readonly penpotUrl: URL;
    private report: DesktopStatus = { tabs: [] };
    private receivedAt = 0;
    private launchError: string | null = null;

    constructor(env: NodeJS.ProcessEnv, multiUser: boolean) {
        if (multiUser || env.PENPOT_MCP_REMOTE_MODE === "true") {
            throw new Error("Desktop integration is available only in local single-user mode.");
        }
        // A fixed endpoint keeps URL activation small for the first prototype.
        if (
            (env.PENPOT_MCP_WEBSOCKET_PORT ?? "4402") !== "4402" ||
            (env.PENPOT_MCP_SERVER_HOST ?? "localhost") !== "localhost"
        ) {
            throw new Error("The desktop prototype requires SERVER_HOST=localhost and WEBSOCKET_PORT=4402.");
        }
        this.penpotUrl = new URL(env.PENPOT_MCP_DESKTOP_URL ?? "https://design.penpot.app");
        if (
            !["http:", "https:"].includes(this.penpotUrl.protocol) ||
            this.penpotUrl.username ||
            this.penpotUrl.password
        ) {
            throw new Error("PENPOT_MCP_DESKTOP_URL must be an HTTP(S) URL without credentials.");
        }
    }

    /** Returns guard configuration without mutating global process settings. */
    guardEnvironment(env: NodeJS.ProcessEnv): NodeJS.ProcessEnv {
        const hosts = env.PENPOT_MCP_ALLOWED_HOSTS || "localhost,127.0.0.1,[::1]";
        return { ...env, PENPOT_MCP_ALLOWED_HOSTS: hosts + "," + this.penpotUrl.hostname };
    }

    /** Accepts reports only from the app launched for this server lifetime. */
    receive(token: string | undefined, body: unknown): boolean {
        if (token !== this.token) {
            return false;
        }
        this.report = statusSchema.parse(body);
        this.receivedAt = Date.now();
        this.launchError = null;
        return true;
    }

    /** Reports app health separately from plugin readiness and document availability. */
    getStatus() {
        return {
            state: this.launchError
                ? "launch-failed"
                : this.receivedAt === 0
                  ? "starting"
                  : Date.now() - this.receivedAt > 15000
                    ? "unreachable"
                    : "running",
            error: this.launchError,
            ...this.report,
            guidance:
                "Login-required: complete login in the desktop app. A ready app is not necessarily a connected plugin or an open document.",
        };
    }

    /** Launches without a shell or inherited terminal; stopping the server leaves the app alive. */
    async launch(port: number): Promise<void> {
        const desktopRoot = fileURLToPath(new URL("../../desktop/", import.meta.url));
        const entry = resolve(desktopRoot, "dist/main.cjs");
        if (!existsSync(entry)) {
            throw new Error("Build the desktop prototype first: pnpm run build:desktop (from mcp/).");
        }
        const require = createRequire(resolve(desktopRoot, "package.json"));
        const executable = require("electron") as string;
        const url = new URL(this.penpotUrl);
        url.searchParams.set("mcp", "local");
        const env = { ...process.env };
        delete env.ELECTRON_RUN_AS_NODE;
        await new Promise<void>((done, reject) => {
            const child = spawn(
                executable,
                [
                    entry,
                    "--penpot-url",
                    url.href,
                    "--status-url",
                    `http://localhost:${port}/desktop/status`,
                    "--status-token",
                    this.token,
                ],
                { detached: true, stdio: "ignore", windowsHide: true, env }
            );
            child.once("error", (error) => {
                this.launchError = error.message;
                reject(error);
            });
            child.once("spawn", () => {
                child.unref();
                done();
            });
            child.once("exit", (code) => {
                // A second instance exits successfully after handing its configuration to the first.
                if (code && this.receivedAt === 0) {
                    this.launchError = `Desktop process exited with code ${code}. Try desktop:open to inspect startup errors.`;
                }
            });
        });
    }
}
