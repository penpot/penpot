import { app, BrowserWindow, ipcMain, nativeImage, Tray, type Session } from "electron";
import { join } from "node:path";
import type { DesktopLogger } from "./DesktopLogger";
import { DesktopMenus } from "./DesktopMenus";
import type { DesktopSettings } from "./DesktopSettings";
import type { DesktopStatusReporter } from "./DesktopStatusReporter";
import { DesktopTab, type DesktopTabOwner } from "./DesktopTab";
import { TabManager, type TabHost } from "./TabManager";
import { canHideToTray } from "./policy";

/** Native editor window, its local tab strip and the tray entry that can restore it. */
export class DesktopWindow implements TabHost {
    private readonly window: BrowserWindow;
    private readonly tray?: Tray;
    private readonly menus: DesktopMenus;
    private readonly tabs: TabManager;
    private readonly startInTray: boolean;
    private quitting = false;

    constructor(
        private readonly session: Session,
        private readonly penpotUrl: string,
        settings: DesktopSettings,
        reporter: DesktopStatusReporter,
        private readonly logger: DesktopLogger
    ) {
        const appIcon = nativeImage.createFromPath(join(__dirname, "assets/penpot.png"));
        // Electron loads the @2x/@3x siblings for high-DPI tray displays.
        const trayIcon = nativeImage.createFromPath(join(__dirname, "assets/tray.png"));
        if (appIcon.isEmpty() || trayIcon.isEmpty()) {
            throw new Error("Desktop icons are missing. Rebuild the desktop app.");
        }
        app.dock?.setIcon(appIcon);
        try {
            this.tray = new Tray(trayIcon);
            this.tray.on("click", () => this.show());
        } catch (error) {
            logger.error("tray-create-failed", error);
        }
        this.startInTray = settings.shouldStartInTray(process.platform, this.trayAvailable);
        logger.info("startup-visibility", { requestedTray: settings.startInTray, startInTray: this.startInTray });
        this.window = new BrowserWindow({
            width: 1400,
            height: 900,
            show: !this.startInTray,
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
        this.tabs = new TabManager(this, reporter, logger);
        this.menus = new DesktopMenus(this, this.tabs, this.tray, settings, logger);
        this.bindShell();
        this.bindWindowEvents();
        if (this.startInTray) {
            this.hideInTray();
        }
    }

    /** Give each editor a separate view in the shared login profile. */
    createEditor(owner: DesktopTabOwner): DesktopTab {
        return new DesktopTab(this.window, this.session, this.penpotUrl, owner, this.logger);
    }

    /** A cold tool launch creates only the requested tab. Other launches provide an initial editor. */
    openInitialTab(requestId?: string): void {
        if (requestId) {
            this.openAgentTab(requestId);
        } else {
            this.tabs.openUserTab(!this.startInTray);
        }
    }

    openAgentTab(requestId: string): void {
        this.tabs.openAgentTab(requestId);
    }

    get isClosing(): boolean {
        return (
            this.quitting ||
            this.window.isDestroyed() ||
            this.window.webContents.isDestroyed() ||
            !!this.tray?.isDestroyed()
        );
    }

    private get trayAvailable(): boolean {
        return !!this.tray && !this.tray.isDestroyed();
    }

    /** Restore the window even when the user has closed the last editor. */
    show(): void {
        if (this.isClosing) {
            return;
        }
        if (this.window.isMinimized()) {
            this.window.restore();
        }
        this.window.show();
        this.window.focus();
        this.tabs.focus();
    }

    minimize(): void {
        this.window.minimize();
    }

    private hideInTray(): void {
        this.window.hide();
        app.dock?.hide();
        this.logger.info("window-hidden-to-tray");
    }

    /** Refresh both native menus and the tab strip from the same selection. */
    refreshTabs(): void {
        if (this.isClosing) {
            return;
        }
        const strip = this.tabs.getStripState();
        this.window.webContents.send("penpot-desktop:tabs", strip);
        this.menus.refresh(strip);
        if (!strip.tabs.length) {
            this.window.webContents.focus();
        }
    }

    private bindWindowEvents(): void {
        const window = this.window;
        app.on("before-quit", () => {
            this.quitting = true;
            this.logger.info("app-quitting", { tabs: this.tabs.count });
        });
        window.on("show", () => {
            this.logger.info("window-shown");
            if (app.dock && !app.dock.isVisible()) {
                void app.dock.show().catch((error) => this.logger.error("dock-show-failed", error));
            }
        });
        window.on("minimize", () => this.logger.info("window-minimized"));
        window.on("restore", () => this.logger.info("window-restored"));
        this.logger.info("window-created", { visible: window.isVisible() });
        window.on("close", (event) => {
            if (!this.quitting) {
                event.preventDefault();
                if (canHideToTray(process.platform, this.trayAvailable)) {
                    this.hideInTray();
                } else {
                    window.minimize();
                }
            }
        });
    }

    private bindShell(): void {
        const window = this.window;
        // Tab controls belong only to the bundled local shell, never to hosted Penpot pages.
        const fromShell = (event: Electron.IpcMainEvent) =>
            event.sender === window.webContents && event.senderFrame === window.webContents.mainFrame;
        ipcMain.on("penpot-desktop:tabs-ready", (event) => {
            if (fromShell(event)) {
                this.refreshTabs();
            }
        });
        ipcMain.on("penpot-desktop:new-tab", (event) => {
            if (fromShell(event)) {
                this.tabs.openUserTab();
            }
        });
        ipcMain.on("penpot-desktop:select-tab", (event, id) => {
            if (fromShell(event) && typeof id === "string") {
                this.tabs.showById(id);
            }
        });
        ipcMain.on("penpot-desktop:close-tab", (event, id) => {
            if (fromShell(event) && typeof id === "string") {
                this.tabs.close(id);
            }
        });
        window.webContents.setWindowOpenHandler(() => ({ action: "deny" }));
        window.webContents.on("will-navigate", (event) => event.preventDefault());
        void window
            .loadFile(join(__dirname, "shell.html"))
            .catch((error) => this.logger.error("tab-strip-load-failed", error));
        ipcMain.on("penpot-desktop:status", (event, value) => this.tabs.receive(event, value));
    }
}
