import { randomBytes, randomUUID } from "node:crypto";
import { existsSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { resolve } from "node:path";
import { DesktopProcess, getElectronExecutable } from "./DesktopProcess";
import { z } from "zod";
import type { DesktopOpenResult, DesktopStatus } from "@penpot/mcp-common";
import { DesktopOpenTabTool } from "./tools/DesktopOpenTabTool";
import { createLogger } from "./logger";

/** Validates the small report sent by the native process; no arbitrary app data is retained. */
const statusSchema = z.object({
    requests: z
        .array(
            z.union([
                z.object({ id: z.string().max(128), sessionId: z.string().min(1).max(128) }),
                z.object({ id: z.string().max(128), error: z.string().min(1).max(2000) }),
            ])
        )
        .max(32)
        .optional(),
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
    private readonly logger = createLogger("DesktopApp");
    readonly token = randomBytes(32).toString("hex");
    readonly penpotUrl: URL;
    readonly webSocketUrl: string;
    private report: DesktopStatus = { tabs: [] };
    private receivedAt = 0;
    private launched = false;
    private launchError: string | null = null;
    private readonly process = new DesktopProcess();
    private readonly pending = new Map<string, (result: DesktopOpenResult) => void>();

    constructor(env: NodeJS.ProcessEnv, multiUser: boolean) {
        if (multiUser || env.PENPOT_MCP_REMOTE_MODE === "true") {
            throw new Error("Desktop integration is available only in local single-user mode.");
        }
        const host = env.PENPOT_MCP_SERVER_HOST ?? "localhost";
        if (!["localhost", "127.0.0.1", "::1"].includes(host)) {
            throw new Error("Desktop integration requires a loopback PENPOT_MCP_SERVER_HOST.");
        }
        const port = env.PENPOT_MCP_WEBSOCKET_PORT ?? "4402";
        if (!/^\d+$/.test(port) || Number(port) < 1 || Number(port) > 65535) {
            throw new Error("PENPOT_MCP_WEBSOCKET_PORT must be a port between 1 and 65535.");
        }
        this.webSocketUrl = `ws://${host === "::1" ? "[::1]" : host}:${Number(port)}`;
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
        for (const result of this.report.requests ?? []) {
            this.pending.get(result.id)?.(result);
        }
        return true;
    }

    /** Reports app health separately from plugin readiness and document availability. */
    getStatus() {
        const state = this.launchError
            ? "launch-failed"
            : this.receivedAt === 0
              ? this.launched
                  ? "starting"
                  : "not-started"
              : Date.now() - this.receivedAt > 15000
                ? "unreachable"
                : "running";
        let guidance: string | undefined;
        if (this.launchError) {
            guidance =
                "Electron failed to start. Inspect the MCP server console for desktop diagnostics; authentication state is not known.";
        } else if (
            state === "running" &&
            this.report.tabs.some((tab) => tab.status?.authentication === "login-required")
        ) {
            guidance = `Ask the user to log in and confirm when finished, then retry ${DesktopOpenTabTool.TOOL_NAME} if needed.`;
        }
        return { state, error: this.launchError, ...this.report, guidance };
    }

    /** Starts or reattaches the app without requesting an agent tab or waiting for login. */
    async start(port: number): Promise<void> {
        try {
            await this.launch(port);
        } catch (error) {
            this.launchError = error instanceof Error ? error.message : String(error);
            // Keep MCP available for diagnostics and a later desktop_open_tab retry.
            this.logger.error(error, "Desktop startup failed; the MCP server remains available");
        }
    }

    /** Opens one new tab on explicit request; the returned ID belongs to Penpot, not MCP transport. */
    async openTab(
        port: number,
        isConnected: (sessionId: string) => boolean,
        timeoutMs = 30000
    ): Promise<{ sessionId: string }> {
        if (this.pending.size >= 16) {
            throw new Error(`desktop_busy: Too many pending ${DesktopOpenTabTool.TOOL_NAME} requests.`);
        }
        const id = randomUUID();
        return new Promise((resolve, reject) => {
            let result: DesktopOpenResult | undefined;
            const finish = (error?: Error, sessionId?: string) => {
                if (!this.pending.delete(id)) {
                    return;
                }
                clearTimeout(timeout);
                clearInterval(poll);
                if (error) {
                    reject(error);
                } else {
                    resolve({ sessionId: sessionId! });
                }
            };
            const check = () => {
                if (result?.error) {
                    finish(new Error(result.error));
                } else if (result?.sessionId && isConnected(result.sessionId)) {
                    finish(undefined, result.sessionId);
                }
            };
            const timeout = setTimeout(
                () =>
                    finish(
                        new Error(
                            "connection_timeout: The new desktop tab did not establish a usable Penpot connection. Inspect desktop_status before opening another tab."
                        )
                    ),
                timeoutMs
            );
            // Native status and the plugin handshake travel independently; check both before success.
            const poll = setInterval(check, 100);
            this.pending.set(id, (value) => {
                result = value;
                check();
            });
            void this.launch(port, id).catch((error: Error) => {
                this.launchError = error.message;
                finish(error);
            });
        });
    }

    /** Launches detached without a shell, forwarding console output while keeping app lifetime independent. */
    async launch(port: number, openRequestId?: string): Promise<void> {
        this.launched = true;
        this.launchError = null;
        const desktopRoot = fileURLToPath(new URL("../../desktop/", import.meta.url));
        const entry = resolve(desktopRoot, "dist/main.cjs");
        if (!existsSync(entry)) {
            throw new Error("Build the desktop prototype first: pnpm run build:desktop (from mcp/).");
        }
        const executable = getElectronExecutable(desktopRoot);
        const url = new URL(this.penpotUrl);
        url.searchParams.set("mcp", "local");
        const statusUrl = new URL(this.webSocketUrl);
        statusUrl.protocol = "http:";
        statusUrl.port = String(port);
        statusUrl.pathname = "/desktop/status";
        const env = { ...process.env };
        delete env.ELECTRON_RUN_AS_NODE;
        await this.process.launch(
            executable,
            entry,
            [
                "--penpot-url",
                url.href,
                "--mcp-websocket-url",
                this.webSocketUrl,
                "--status-url",
                statusUrl.href,
                "--status-token",
                this.token,
                ...(openRequestId ? ["--open-request-id", openRequestId] : []),
            ],
            env,
            (error) => {
                this.logger.error(error, "Desktop process launch failed");
                this.launchError = error.message;
                if (openRequestId) {
                    this.pending.get(openRequestId)?.({ id: openRequestId, error: `launch_failed: ${error.message}` });
                }
            }
        );
    }
}
