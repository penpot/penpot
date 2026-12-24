import { app, dialog, session, type Session } from "electron";
import { join } from "node:path";
import { getConfig, getHandoffConfig, type DesktopConfig } from "./config";
import { DesktopLogger, getLogUrl } from "./DesktopLogger";
import { DesktopSettings } from "./DesktopSettings";
import { DesktopStatusReporter } from "./DesktopStatusReporter";
import { DesktopWindow } from "./DesktopWindow";
import { allowLocalSocket } from "./policy";

/** One running app per user profile, with a fixed Penpot instance and local WebSocket. */
export class DesktopApplication {
    private readonly logger = new DesktopLogger();
    private readonly config: DesktopConfig;
    private readonly reporter: DesktopStatusReporter;
    private readonly settings: DesktopSettings;
    /** Tab requests received from subsequent launches before the window is ready. */
    private readonly queuedOpens: string[] = [];
    private window?: DesktopWindow;

    constructor() {
        // Fatal-only Chromium logging for direct bundle launches and inherited child switches.
        // DesktopLogger still reports wrapper events and errors through the Node console.
        app.commandLine.appendSwitch("log-level", "3");
        app.setName("Penpot MCP Desktop");
        if (process.platform === "win32") {
            // Give this app its own taskbar identity instead of grouping it with other Electron apps.
            app.setAppUserModelId("Penpot.McpDesktop");
        }
        // Launching the bundle file and opening the package must use the same persistent profile.
        if (!app.commandLine.hasSwitch("user-data-dir")) {
            app.setPath("userData", join(app.getPath("appData"), "PenpotMcpDesktop"));
        }
        this.settings = new DesktopSettings(app.getPath("userData"), this.logger);
        this.configureLogging();
        this.config = getConfig(process.argv, process.env);
        this.reporter = new DesktopStatusReporter(this.config, this.logger);
        this.logger.info("configured", {
            penpotUrl: getLogUrl(this.config.penpotUrl),
            webSocketUrl: this.config.webSocketUrl,
            hasStatusCallback: !!this.config.statusUrl,
            requestId: this.config.openRequestId,
        });
    }

    start(): void {
        if (!app.requestSingleInstanceLock({ config: this.config })) {
            this.logger.info("request-handed-to-existing-app", { requestId: this.config.openRequestId });
            app.quit();
            return;
        }

        // Electron preserves the structured launch data even when Chromium reorders argv.
        app.on("second-instance", (_event, _argv, _directory, data) => {
            try {
                this.handleLaunch(getHandoffConfig(data));
            } catch (error) {
                this.logger.error("instance-handoff-failed", error);
            }
        });
        app.on("activate", () => this.window?.show());
        app.on("window-all-closed", () => {
            /* explicit quit owns app lifetime */
        });
        void app
            .whenReady()
            .then(() => this.createWindow())
            .catch((error) => {
                this.logger.error("app-start-failed", error);
                dialog.showErrorBox("Penpot Desktop could not start", String(error));
                app.exit(1);
            });
    }

    private configureLogging(): void {
        this.logger.info("process-started", {
            platform: process.platform,
            arch: process.arch,
            electron: process.versions.electron,
        });
        process.on("uncaughtExceptionMonitor", (error) => this.logger.error("uncaught-exception", error));
        process.on("unhandledRejection", (error) => this.logger.error("unhandled-rejection", error));
        app.on("child-process-gone", (_event, details) =>
            this.logger.error("native-child-process-gone", details.reason, {
                type: details.type,
                exitCode: details.exitCode,
            })
        );
    }

    /** Reuse the live editors when a server restarts, including an intentionally empty window. */
    private handleLaunch(next: DesktopConfig): void {
        this.logger.info("received-instance-handoff", {
            requestId: next.openRequestId,
            target: getLogUrl(next.penpotUrl),
        });
        if (!next.openRequestId && !next.statusUrl) {
            // A manual launch reveals the existing window and preserves the server callback.
            this.logger.info("manual-show-requested");
            this.window?.show();
            return;
        }
        // The configured Penpot URL also contains the local WebSocket endpoint.
        if (next.penpotUrl !== this.config.penpotUrl) {
            this.logger.warn("configuration-conflict", { requestId: next.openRequestId });
            this.reporter.reportConflict(next);
            return;
        }
        this.reporter.setCallback(next);
        if (next.openRequestId) {
            if (this.window) {
                this.window.openAgentTab(next.openRequestId);
            } else {
                this.queuedOpens.push(next.openRequestId);
            }
        }
        this.reporter.report();
    }

    private createWindow(): void {
        this.logger.info("app-ready");
        this.window = new DesktopWindow(
            this.createSession(),
            this.config.penpotUrl,
            this.settings,
            this.reporter,
            this.logger
        );
        // Keep the original request separate from launches received during startup.
        this.window.openInitialTab(this.config.openRequestId);
        for (const id of this.queuedOpens.splice(0)) {
            this.window.openAgentTab(id);
        }
    }

    /** Shared login profile and origin-scoped network permissions for the hosted editor. */
    private createSession(): Session {
        const origin = new URL(this.config.penpotUrl).origin;
        const browserSession = session.fromPartition("persist:penpot-mcp");
        const permitted = (permission: string, url: string) => {
            try {
                return (
                    new URL(url).origin === origin &&
                    ["local-network-access", "local-network", "loopback-network", "clipboard-sanitized-write"].includes(
                        permission
                    )
                );
            } catch {
                return false;
            }
        };
        browserSession.setPermissionCheckHandler((_contents, permission, requestingOrigin) =>
            permitted(permission, requestingOrigin)
        );
        browserSession.setPermissionRequestHandler((_contents, permission, callback, details) =>
            callback(permitted(permission, details.requestingUrl))
        );
        browserSession.webRequest.onHeadersReceived({ urls: [origin + "/*"] }, (details, callback) => {
            const headers = { ...details.responseHeaders };
            for (const name of Object.keys(headers)) {
                if (
                    name.toLowerCase() === "content-security-policy" ||
                    name.toLowerCase() === "content-security-policy-report-only"
                ) {
                    headers[name] = headers[name].map((policy) => allowLocalSocket(policy, this.config.webSocketUrl));
                }
            }
            callback({ responseHeaders: headers });
        });
        return browserSession;
    }
}
