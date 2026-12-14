import { app, BrowserWindow, Menu, Tray, nativeImage, session, ipcMain, dialog, net } from "electron";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import type { DesktopStatus } from "@penpot/mcp-common";
import { getConfig, getHandoffConfig, type DesktopConfig } from "./config";
import { allowLocalSocket, canHideToTray } from "./policy";
import { DesktopTab } from "./DesktopTab";
import { OpenTabRequests, LOGIN_REQUIRED } from "./OpenTabRequests";
import { DesktopLogger, getLogUrl } from "./DesktopLogger";
import { DesktopSettings } from "./DesktopSettings";
import type { TabStripState } from "./TabStrip";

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
const logger = new DesktopLogger();
const settings = new DesktopSettings(app.getPath("userData"), logger);
logger.info("process-started", { platform: process.platform, arch: process.arch, electron: process.versions.electron });
process.on("uncaughtExceptionMonitor", (error) => logger.error("uncaught-exception", error));
process.on("unhandledRejection", (error) => logger.error("unhandled-rejection", error));
app.on("child-process-gone", (_event, details) =>
    logger.error("native-child-process-gone", details.reason, { type: details.type, exitCode: details.exitCode })
);

let config = getConfig(process.argv, process.env);
// A second-instance handoff can arrive before readiness and replace config. Keep
// the initial command separate so a queued tab request is not processed twice.
const initialOpenRequestId = config.openRequestId;
logger.info("configured", {
    penpotUrl: getLogUrl(config.penpotUrl),
    webSocketUrl: config.webSocketUrl,
    hasStatusCallback: !!config.statusUrl,
    requestId: config.openRequestId,
});
let tab: DesktopTab | undefined;
let window: BrowserWindow;
let tray: Tray;
let quitting = false;
let reporting = false;
let reportFailure: string | null = null;
let reportAgain = false;
const queuedReports: Array<{ target: DesktopConfig; status: DesktopStatus }> = [];
const tabs: DesktopTab[] = [];
const requests = new OpenTabRequests(() => void report());
const queuedOpens: string[] = [];
let createTab: (() => DesktopTab) | undefined;

/** An explicit tab request creates a tab without claiming an existing agent session. */
function openTab(requestId: string): void {
    logger.info("open-tab-requested", { requestId });
    if (!createTab) {
        queuedOpens.push(requestId);
        return;
    }
    const loginTab = tabs.find((item) => item.getStatus().status?.authentication === "login-required");
    if (loginTab) {
        loginTab.show();
        logger.info("open-tab-login-required", { requestId, tabId: loginTab.id });
        requests.fail(requestId, LOGIN_REQUIRED);
        return;
    }
    if (tabs.length >= 32) {
        requests.fail(
            requestId,
            "tab_limit: The desktop prototype supports at most 32 tabs. Close an unused tab before opening another."
        );
        return;
    }
    const created = createTab();
    logger.info("open-tab-created", { requestId, tabId: created.id });
    requests.start(requestId, created.id);
    requests.observe(created.getStatus());
}

/** Keep an empty app discoverable after the last tab closes. */
function showWindow(): void {
    if (tab) {
        tab.show();
    } else if (window && !window.isDestroyed()) {
        if (window.isMinimized()) {
            window.restore();
        }
        window.show();
        window.focus();
    }
}

/** Hides the editor and its Dock entry without unloading any tabs. */
function hideWindowInTray(): void {
    window.hide();
    app.dock?.hide();
    logger.info("window-hidden-to-tray");
}

/** A user-created tab uses the same profile/connection, without an agent creation request. */
function newUserTab(): void {
    if (tabs.length < 32) {
        createTab?.().show();
    }
}

function removeTab(closed: DesktopTab): void {
    const index = tabs.indexOf(closed);
    if (index < 0) {
        return;
    }
    tabs.splice(index, 1);
    const wasActive = tab === closed;
    if (wasActive) {
        tab = tabs[Math.min(index, tabs.length - 1)];
    }
    if (quitting || window.isDestroyed() || window.webContents.isDestroyed() || tray?.isDestroyed()) {
        return;
    }
    requests.tabClosed(closed.getStatus());
    if (wasActive && tab) {
        tab.show();
    } else {
        update();
        if (!tab) {
            window.webContents.focus();
        }
    }
}

function selectTab(selected: DesktopTab): void {
    tab = selected;
    for (const item of tabs) {
        item.view.setVisible(item === selected);
    }
    update();
}

/** Native reports continue while minimized; a server restart replaces only the callback, not the page. */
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
        if (!response.ok) {
            throw new Error(`Status callback returned HTTP ${response.status}`);
        }
        if (reportFailure) {
            logger.info("status-callback-restored", { target: getLogUrl(target.statusUrl) });
            reportFailure = null;
        }
        if (!override) {
            for (const result of results) {
                logger.info("open-tab-result-delivered", {
                    requestId: result.id,
                    sessionId: result.sessionId,
                    error: result.error,
                });
            }
            requests.acknowledge(results);
        }
    } catch (error) {
        const reason = error instanceof Error ? error.message : String(error);
        // Log transitions rather than every retry while the server is stopped.
        if (reason !== reportFailure) {
            logger.warn("status-callback-failed", { target: getLogUrl(target.statusUrl), reason });
            reportFailure = reason;
        }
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
    if (quitting || window.isDestroyed() || window.webContents.isDestroyed() || tray?.isDestroyed()) {
        return;
    }
    for (const item of tabs) {
        requests.observe(item.getStatus());
    }
    const strip: TabStripState = {
        tabs: tabs.map((item) => ({
            id: item.id,
            title: item.getStatus().status?.workspace.fileName ?? "Penpot",
            active: item === tab,
        })),
        canCreate: tabs.length < 32,
    };
    window.webContents.send("penpot-desktop:tabs", strip);
    const status = tab?.getStatus();
    const label = !tab
        ? "No tabs open"
        : status?.status?.authentication === "login-required"
          ? "Sign in to Penpot"
          : (status?.error ?? `MCP: ${status?.status?.mcp.status ?? "starting"}`);
    tray?.setToolTip(`Penpot MCP — ${label}`);
    // Build separate native menus from this template; a submenu cannot own two parents.
    const tabMenu: Electron.MenuItemConstructorOptions[] = [
        ...tabs.map((item, index) => ({
            label: `${index + 1}: ${item.getStatus().status?.workspace.fileName ?? "Penpot"}`,
            type: "radio" as const,
            checked: item === tab,
            click: () => item.show(),
        })),
        { type: "separator" },
        { label: "New tab", accelerator: "CmdOrCtrl+T", enabled: tabs.length < 32, click: newUserTab },
        { label: "Close tab", accelerator: "CmdOrCtrl+W", enabled: !!tab, click: () => void tab?.close() },
    ];
    const startupPreference: Electron.MenuItemConstructorOptions = {
        label: "Start in tray (if supported)",
        type: "checkbox",
        checked: settings.startInTray,
        click: (item) => {
            try {
                settings.setStartInTray(item.checked);
                logger.info("startup-preference-changed", { startInTray: settings.startInTray });
            } catch (error) {
                logger.error("settings-save-failed", error);
                showWindow();
                dialog.showErrorBox("Could not save desktop settings", String(error));
            }
            update();
        },
    };
    const menu = Menu.buildFromTemplate([
        { label: label.slice(0, 100), enabled: false },
        { label: "Show Penpot", click: () => showWindow() },
        { label: "Minimize Penpot", click: () => window.minimize() },
        {
            label: "Tabs",
            // Keyboard shortcuts belong to the application menu, not the tray popup.
            submenu: tabMenu.map((item) => ({ ...item, accelerator: undefined })),
        },
        { type: "separator" },
        { ...startupPreference },
        { label: "Quit Penpot Desktop", click: () => app.quit() },
    ]);
    tray?.setContextMenu(menu);
    Menu.setApplicationMenu(
        Menu.buildFromTemplate([
            {
                label: "Penpot",
                submenu: [
                    { label: "Minimize", click: () => window.minimize() },
                    { ...startupPreference },
                    { label: "Quit", click: () => app.quit() },
                ],
            },
            { label: "Tabs", submenu: tabMenu },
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
    logger.info("request-handed-to-existing-app", { requestId: config.openRequestId });
    app.quit();
} else {
    app.on("second-instance", (_event, _argv, _directory, data) => {
        try {
            // Chromium can reorder argv; additionalData preserves the launch contract.
            const next = getHandoffConfig(data);
            logger.info("received-instance-handoff", {
                requestId: next.openRequestId,
                target: getLogUrl(next.penpotUrl),
            });
            if (!next.openRequestId && !next.statusUrl) {
                // A manual launch is a request to show the existing UI, not replace its callback.
                logger.info("manual-show-requested");
                showWindow();
                return;
            }
            if (next.penpotUrl !== config.penpotUrl) {
                logger.warn("configuration-conflict", { requestId: next.openRequestId });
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
            logger.error("instance-handoff-failed", error);
        }
    });

    app.on("before-quit", () => {
        logger.info("app-quitting", { tabs: tabs.length });
        quitting = true;
    });
    app.on("activate", () => showWindow());
    app.on("window-all-closed", () => {
        /* explicit quit owns app lifetime */
    });

    void app
        .whenReady()
        .then(() => {
            logger.info("app-ready");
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

            const appIcon = nativeImage.createFromPath(join(__dirname, "assets/penpot.png"));
            // Electron loads the @2x/@3x siblings for high-DPI tray displays.
            const trayIcon = nativeImage.createFromPath(join(__dirname, "assets/tray.png"));
            if (appIcon.isEmpty() || trayIcon.isEmpty()) {
                throw new Error("Desktop icons are missing. Rebuild the desktop app.");
            }
            app.dock?.setIcon(appIcon);
            try {
                tray = new Tray(trayIcon);
                tray.on("click", () => showWindow());
            } catch (error) {
                logger.error("tray-create-failed", error);
            }
            const startInTray = settings.shouldStartInTray(process.platform, !!tray && !tray.isDestroyed());
            logger.info("startup-visibility", { requestedTray: settings.startInTray, startInTray });
            window = new BrowserWindow({
                width: 1400,
                height: 900,
                show: !startInTray,
                skipTaskbar: false,
                title: "Penpot MCP Desktop",
                icon: appIcon,
                webPreferences: {
                    preload: join(__dirname, "shell-preload.cjs"),
                    contextIsolation: true,
                    sandbox: true,
                    nodeIntegration: false,
                },
            });
            // Tab controls belong only to the bundled local shell, never to hosted Penpot pages.
            const fromShell = (event: Electron.IpcMainEvent) =>
                event.sender === window.webContents && event.senderFrame === window.webContents.mainFrame;
            ipcMain.on("penpot-desktop:tabs-ready", (event) => {
                if (fromShell(event)) {
                    update();
                }
            });
            ipcMain.on("penpot-desktop:new-tab", (event) => {
                if (fromShell(event)) {
                    newUserTab();
                }
            });
            ipcMain.on("penpot-desktop:select-tab", (event, id) => {
                if (fromShell(event) && typeof id === "string") {
                    tabs.find((item) => item.id === id)?.show();
                }
            });
            ipcMain.on("penpot-desktop:close-tab", (event, id) => {
                if (fromShell(event) && typeof id === "string") {
                    void tabs.find((item) => item.id === id)?.close();
                }
            });
            window.webContents.setWindowOpenHandler(() => ({ action: "deny" }));
            window.webContents.on("will-navigate", (event) => event.preventDefault());
            void window
                .loadFile(join(__dirname, "shell.html"))
                .catch((error) => logger.error("tab-strip-load-failed", error));
            window.on("show", () => {
                logger.info("window-shown");
                if (app.dock && !app.dock.isVisible()) {
                    void app.dock.show().catch((error) => logger.error("dock-show-failed", error));
                }
            });
            window.on("minimize", () => logger.info("window-minimized"));
            window.on("restore", () => logger.info("window-restored"));
            logger.info("window-created", { visible: window.isVisible() });
            window.on("close", (event) => {
                if (!quitting) {
                    event.preventDefault();
                    if (canHideToTray(process.platform, !!tray && !tray.isDestroyed())) {
                        hideWindowInTray();
                    } else {
                        window.minimize();
                    }
                }
            });
            if (startInTray) {
                hideWindowInTray();
            }
            createTab = () => {
                let created: DesktopTab;
                created = new DesktopTab(
                    window,
                    browserSession,
                    config.penpotUrl,
                    update,
                    randomUUID(),
                    () => selectTab(created),
                    () => removeTab(created),
                    logger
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
            if (initialOpenRequestId) {
                // A tool launching a fresh process creates only its requested tab.
                openTab(initialOpenRequestId);
            } else {
                // Fresh server/manual launches provide an initial editor for login and use.
                // Reattachments go through second-instance and never reach this branch.
                const initialTab = createTab();
                if (!startInTray) {
                    initialTab.show();
                }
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
            logger.error("app-start-failed", error);
            dialog.showErrorBox("Penpot Desktop could not start", String(error));
            app.exit(1);
        });
}
