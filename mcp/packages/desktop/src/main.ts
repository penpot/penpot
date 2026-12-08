import { app, BrowserWindow, Menu, Tray, nativeImage, session, ipcMain, dialog, net } from "electron";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import type { DesktopStatus } from "@penpot/mcp-common";
import { getConfig, getHandoffConfig, type DesktopConfig } from "./config";
import { allowLocalSocket } from "./policy";
import { DesktopTab } from "./DesktopTab";
import { OpenTabRequests, LOGIN_REQUIRED } from "./OpenTabRequests";

let config = getConfig(process.argv, process.env);
let tab: DesktopTab | undefined;
let window: BrowserWindow;
let tray: Tray;
let quitting = false;
let reporting = false;
let reportAgain = false;
const queuedReports: Array<{ target: DesktopConfig; status: DesktopStatus }> = [];
const tabs: DesktopTab[] = [];
const requests = new OpenTabRequests(() => void report());
const queuedOpens: string[] = [];
let createTab: (() => DesktopTab) | undefined;

/** A launch is a command to create a tab, not a claim on an existing agent session. */
function openTab(requestId: string): void {
    if (!createTab) {
        queuedOpens.push(requestId);
        return;
    }
    const loginTab = tabs.find((item) => item.getStatus().status?.authentication === "login-required");
    if (loginTab) {
        loginTab.show();
        requests.fail(requestId, LOGIN_REQUIRED);
        return;
    }
    if (tabs.length >= 32) {
        requests.fail(
            requestId,
            "tab_limit: The desktop prototype supports at most 32 tabs. Quit the app to release them."
        );
        return;
    }
    const created = createTab();
    requests.start(requestId, created.id);
    requests.observe(created.getStatus());
}

function selectTab(selected: DesktopTab): void {
    tab = selected;
    for (const item of tabs) {
        item.view.setVisible(item === selected);
    }
    update();
}

app.setName("Penpot MCP Desktop");
// Launching the bundle file and opening the package must use the same persistent profile.
if (!app.commandLine.hasSwitch("user-data-dir")) {
    app.setPath("userData", join(app.getPath("appData"), "PenpotMcpDesktop"));
}

/** Native reports continue while hidden; a server restart replaces only the callback, not the page. */
async function report(target: DesktopConfig = config, override?: DesktopStatus): Promise<void> {
    if (!target.statusUrl || !target.statusToken) {
        return;
    }
    if (reporting) {
        if (override) {
            queuedReports.push({ target, status: override });
        } else {
            reportAgain = true;
        }
        return;
    }
    reporting = true;
    const results = requests.getResults();
    try {
        const response = await net.fetch(target.statusUrl, {
            method: "POST",
            headers: { "content-type": "application/json", authorization: `Bearer ${target.statusToken}` },
            body: JSON.stringify(override ?? { tabs: tabs.map((item) => item.getStatus()), requests: results }),
            signal: AbortSignal.timeout(2000),
        });
        if (response.ok && !override) {
            requests.acknowledge(results);
        }
    } catch {
        // Server downtime must not terminate the editor or prompt for login.
    } finally {
        reporting = false;
        const queued = queuedReports.shift();
        if (queued) {
            void report(queued.target, queued.status);
        } else if (reportAgain) {
            reportAgain = false;
            void report();
        }
    }
}

function update(): void {
    for (const item of tabs) {
        requests.observe(item.getStatus());
    }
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
        {
            label: "Tabs",
            submenu: tabs.map((item, index) => ({
                label: `${index + 1}: ${item.getStatus().status?.workspace.fileName ?? "Penpot"}`,
                type: "radio" as const,
                checked: item === tab,
                click: () => item.show(),
            })),
        },
        { type: "separator" },
        { label: "Quit Penpot Desktop", click: () => app.quit() },
    ]);
    tray?.setContextMenu(menu);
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
            { label: "Tabs", submenu: menu.items.find((item) => item.label === "Tabs")!.submenu },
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
                    requests: next.openRequestId
                        ? [
                              {
                                  id: next.openRequestId,
                                  error: "desktop_configuration_conflict: Quit the app before changing Penpot instances or local endpoints.",
                              },
                          ]
                        : [],
                    tabs: [
                        {
                            id: "unavailable",
                            health: "unavailable",
                            status: null,
                            error: "Prototype already uses another Penpot URL or local endpoint. Quit the app before changing configuration.",
                        },
                    ],
                });
                return;
            }
            config = next;
            if (next.openRequestId) {
                openTab(next.openRequestId);
            }
            void report();
            // Existing tabs remain alive; no server or agent implicitly owns them.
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
                        headers[name] = headers[name].map((policy) => allowLocalSocket(policy, config.webSocketUrl));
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
            createTab = () => {
                let created: DesktopTab;
                created = new DesktopTab(window, browserSession, config.penpotUrl, update, randomUUID(), () =>
                    selectTab(created)
                );
                tabs.push(created);
                selectTab(created);
                return created;
            };
            ipcMain.on("penpot-desktop:status", (event, value) => {
                for (const item of tabs) {
                    item.receive(event, value);
                }
            });
            if (config.openRequestId) {
                openTab(config.openRequestId);
            } else if (!config.statusUrl) {
                // Direct diagnostic launches provide a UI without creating an MCP request.
                createTab().show();
            }
            for (const id of queuedOpens.splice(0)) {
                openTab(id);
            }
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
