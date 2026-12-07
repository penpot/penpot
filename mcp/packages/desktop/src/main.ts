import { app, BrowserWindow, Menu, Tray, nativeImage, session, ipcMain, dialog, net } from "electron";
import { join } from "node:path";
import type { DesktopStatus } from "@penpot/mcp-common";
import { getConfig, getHandoffConfig, type DesktopConfig } from "./config";
import { allowLocalSocket } from "./policy";
import { DesktopTab } from "./DesktopTab";

let config = getConfig(process.argv, process.env);
let tab: DesktopTab | undefined;
let window: BrowserWindow;
let tray: Tray;
let quitting = false;
let reporting = false;

app.setName("Penpot MCP Desktop");
// Launching the bundle file and opening the package must use the same persistent profile.
if (!app.commandLine.hasSwitch("user-data-dir")) {
    app.setPath("userData", join(app.getPath("appData"), "PenpotMcpDesktop"));
}

/** Native reports continue while hidden; a server restart replaces only the callback, not the page. */
async function report(target: DesktopConfig = config, override?: DesktopStatus): Promise<void> {
    if (!target.statusUrl || !target.statusToken || reporting) {
        return;
    }
    reporting = true;
    try {
        await net.fetch(target.statusUrl, {
            method: "POST",
            headers: { "content-type": "application/json", authorization: `Bearer ${target.statusToken}` },
            body: JSON.stringify(override ?? { tabs: tab ? [tab.getStatus()] : [] }),
            signal: AbortSignal.timeout(2000),
        });
    } catch {
        // Server downtime must not terminate the editor or prompt for login.
    } finally {
        reporting = false;
    }
}

function update(): void {
    const status = tab?.getStatus();
    const label =
        status?.status?.authentication === "login-required"
            ? "Sign in to Penpot"
            : (status?.error ?? `MCP: ${status?.status?.mcp.status ?? "starting"}`);
    tray?.setToolTip(`Penpot MCP — ${label}`);
    const menu = Menu.buildFromTemplate([
        { label: label.slice(0, 100), enabled: false },
        { label: "Show Penpot", click: () => tab?.show() },
        { label: "Hide Penpot", click: () => window.hide() },
        { type: "separator" },
        { label: "Quit Penpot Desktop", click: () => app.quit() },
    ]);
    tray?.setContextMenu(menu);
    void report();
}

if (!app.requestSingleInstanceLock({ config })) {
    app.quit();
} else {
    app.on("second-instance", (_event, _argv, _directory, data) => {
        try {
            // Chromium can reorder argv; additionalData preserves the launch contract.
            const next = getHandoffConfig(data);
            if (next.penpotUrl !== config.penpotUrl) {
                void report(next, {
                    tabs: [
                        {
                            id: "primary",
                            health: "unavailable",
                            status: null,
                            error: "Prototype already hosts another Penpot URL. Quit the app before changing instances.",
                        },
                    ],
                });
                return;
            }
            config = next;
            void report();
            // Reattachment must not focus, reload or discard a user's live tab.
        } catch (error) {
            console.error("Could not reattach desktop server", error);
        }
    });

    app.on("before-quit", () => {
        quitting = true;
    });
    app.on("activate", () => tab?.show());
    app.on("window-all-closed", () => {
        /* explicit quit owns app lifetime */
    });

    void app
        .whenReady()
        .then(() => {
            const origin = new URL(config.penpotUrl).origin;
            const browserSession = session.fromPartition("persist:penpot-mcp");
            const permitted = (permission: string, url: string) => {
                try {
                    return (
                        new URL(url).origin === origin &&
                        [
                            "local-network-access",
                            "local-network",
                            "loopback-network",
                            "clipboard-sanitized-write",
                        ].includes(permission)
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
                        headers[name] = headers[name].map(allowLocalSocket);
                    }
                }
                callback({ responseHeaders: headers });
            });

            window = new BrowserWindow({
                width: 1400,
                height: 900,
                show: false,
                title: "Penpot MCP Desktop",
                webPreferences: { contextIsolation: true, sandbox: true, nodeIntegration: false },
            });
            window.on("close", (event) => {
                if (!quitting) {
                    event.preventDefault();
                    window.hide();
                }
            });
            const icon = nativeImage.createFromBitmap(
                Buffer.from(
                    Array(16 * 16)
                        .fill([165, 122, 18, 255])
                        .flat()
                ),
                { width: 16, height: 16 }
            );
            tray = new Tray(icon);
            tray.on("click", () => tab?.show());
            Menu.setApplicationMenu(
                Menu.buildFromTemplate([
                    {
                        label: "Penpot",
                        submenu: [
                            { label: "Show editor", click: () => tab?.show() },
                            { label: "Hide to tray", click: () => window.hide() },
                            { label: "Quit", click: () => app.quit() },
                        ],
                    },
                    {
                        label: "Edit",
                        submenu: [
                            { role: "undo" },
                            { role: "redo" },
                            { type: "separator" },
                            { role: "cut" },
                            { role: "copy" },
                            { role: "paste" },
                            { role: "selectAll" },
                        ],
                    },
                    {
                        label: "Debug",
                        submenu: [
                            {
                                label: "Open editor developer tools",
                                click: () => tab?.view.webContents.openDevTools({ mode: "detach" }),
                            },
                        ],
                    },
                ])
            );
            tab = new DesktopTab(window, browserSession, config.penpotUrl, update);
            ipcMain.on("penpot-desktop:status", (event, value) => tab?.receive(event, value));
            setInterval(() => {
                void report();
            }, 5000);
            update();
        })
        .catch((error) => {
            console.error("Penpot Desktop could not start", error);
            dialog.showErrorBox("Penpot Desktop could not start", String(error));
            app.exit(1);
        });
}
