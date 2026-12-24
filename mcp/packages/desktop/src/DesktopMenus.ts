import { app, dialog, Menu, type MenuItemConstructorOptions, type Tray } from "electron";
import type { DesktopLogger } from "./DesktopLogger";
import type { DesktopSettings } from "./DesktopSettings";
import type { DesktopWindow } from "./DesktopWindow";
import type { TabManager } from "./TabManager";
import type { TabStripState } from "./TabStrip";

/** Application and tray menus built from the same tab selection and preferences. */
export class DesktopMenus {
    constructor(
        private readonly window: DesktopWindow,
        private readonly tabs: TabManager,
        private readonly tray: Tray | undefined,
        private readonly settings: DesktopSettings,
        private readonly logger: DesktopLogger
    ) {}

    refresh(strip: TabStripState): void {
        const status = this.tabs.getActiveStatus();
        const label = !status
            ? "No tabs open"
            : status.status?.authentication === "login-required"
              ? "Sign in to Penpot"
              : (status.error ?? `MCP: ${status.status?.mcp.status ?? "starting"}`);
        this.tray?.setToolTip(`Penpot MCP — ${label}`);
        const tabMenu = this.tabMenu(strip);
        const startupPreference = this.startupPreference();
        const menu = Menu.buildFromTemplate([
            { label: label.slice(0, 100), enabled: false },
            { label: "Show Penpot", click: () => this.window.show() },
            { label: "Minimize Penpot", click: () => this.window.minimize() },
            {
                label: "Tabs",
                // Keyboard shortcuts belong to the application menu, not the tray popup.
                submenu: tabMenu.map((item) => ({ ...item, accelerator: undefined })),
            },
            { type: "separator" },
            { ...startupPreference },
            { label: "Quit Penpot Desktop", click: () => app.quit() },
        ]);
        this.tray?.setContextMenu(menu);
        Menu.setApplicationMenu(
            Menu.buildFromTemplate([
                {
                    label: "Penpot",
                    submenu: [
                        { label: "Minimize", click: () => this.window.minimize() },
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
                            click: () => this.tabs.openDevTools(),
                        },
                    ],
                },
            ])
        );
    }

    private tabMenu(strip: TabStripState): MenuItemConstructorOptions[] {
        return [
            ...strip.tabs.map((item, index) => ({
                label: `${index + 1}: ${item.title}`,
                type: "radio" as const,
                checked: item.active,
                click: () => this.tabs.showById(item.id),
            })),
            { type: "separator" },
            {
                label: "New tab",
                accelerator: "CmdOrCtrl+T",
                enabled: strip.canCreate,
                click: () => this.tabs.openUserTab(),
            },
            {
                label: "Close tab",
                accelerator: "CmdOrCtrl+W",
                enabled: strip.tabs.length > 0,
                click: () => this.tabs.close(),
            },
        ];
    }

    private startupPreference(): MenuItemConstructorOptions {
        return {
            label: "Start in tray (if supported)",
            type: "checkbox",
            checked: this.settings.startInTray,
            click: (item) => {
                try {
                    this.settings.setStartInTray(item.checked);
                    this.logger.info("startup-preference-changed", { startInTray: this.settings.startInTray });
                } catch (error) {
                    this.logger.error("settings-save-failed", error);
                    this.window.show();
                    dialog.showErrorBox("Could not save desktop settings", String(error));
                }
                this.refresh(this.tabs.getStripState());
            },
        };
    }
}
