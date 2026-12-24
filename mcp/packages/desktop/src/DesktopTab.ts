import { BrowserWindow, WebContentsView, dialog, type Session, type IpcMainEvent } from "electron";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import type { DesktopStatus, PenpotHostStatus } from "@penpot/mcp-common";
import { getHostStatus } from "./policy";
import { DesktopLogger, getLogUrl } from "./DesktopLogger";
import { TAB_STRIP_HEIGHT } from "./TabStrip";

type TabStatus = DesktopStatus["tabs"][number];

/** The tab collection receives lifecycle events and handles requests for user attention. */
export interface DesktopTabOwner {
    changed(tab: DesktopTab): void;
    removed(tab: DesktopTab): void;
    show(tab: DesktopTab): void;
}

/** One persistent webapp instance. Routing/status belong to this tab, never to UI focus. */
export class DesktopTab {
    readonly id = randomUUID();
    private readonly view: WebContentsView;
    private health: TabStatus["health"] = "loading";
    private status: PenpotHostStatus | null = null;
    private error?: string;
    private loginPrompted = false;
    private closed = false;
    private confirmingClose = false;
    private hostTimer?: ReturnType<typeof setTimeout>;
    private readonly origin: string;

    constructor(
        private readonly window: BrowserWindow,
        session: Session,
        url: string,
        private readonly owner: DesktopTabOwner,
        private readonly logger: DesktopLogger
    ) {
        this.origin = new URL(url).origin;
        this.logger.info("tab-created", { tabId: this.id, url: getLogUrl(url) });
        this.view = new WebContentsView({
            webPreferences: {
                session,
                preload: join(__dirname, "preload.cjs"),
                contextIsolation: true,
                sandbox: true,
                nodeIntegration: false,
                backgroundThrottling: false,
            },
        });
        const contents = this.view.webContents;
        window.contentView.addChildView(this.view);
        this.view.setVisible(false);
        const resize = () => {
            const [width, height] = window.getContentSize();
            this.view.setBounds({ x: 0, y: TAB_STRIP_HEIGHT, width, height: Math.max(0, height - TAB_STRIP_HEIGHT) });
        };
        window.on("resize", resize);
        resize();
        contents.once("destroyed", () => {
            this.closed = true;
            clearTimeout(this.hostTimer);
            window.removeListener("resize", resize);
            if (!window.isDestroyed()) {
                window.contentView.removeChildView(this.view);
            }
            this.logger.info("tab-closed", { tabId: this.id });
            this.owner.removed(this);
        });
        // Honour the editor's unsaved-work protection instead of silently destroying its page.
        contents.on("will-prevent-unload", (event) => {
            const choice = dialog.showMessageBoxSync(window, {
                type: "warning",
                title: "Unsaved work",
                message: "Penpot reports that work may not be saved.",
                detail: "Keep the tab open to finish saving, or close anyway and discard unsaved work.",
                buttons: ["Keep tab open", "Close anyway"],
                defaultId: 0,
                cancelId: 0,
            });
            if (choice === 1) {
                event.preventDefault();
            }
        });
        contents.on("did-start-navigation", (_event, _url, inPlace, mainFrame) => {
            if (mainFrame && !inPlace) {
                this.logger.info("page-navigation", { tabId: this.id, url: getLogUrl(_url) });
                this.health = "loading";
                this.status = null;
                this.error = undefined;
                clearTimeout(this.hostTimer);
                this.owner.changed(this);
            }
        });
        contents.on("dom-ready", () => {
            this.logger.info("page-dom-ready", { tabId: this.id });
            void this.attach();
        });
        contents.on("preload-error", (_event, preloadPath, error) => {
            this.logger.error("preload-failed", error, { tabId: this.id, preloadPath });
        });
        contents.on("did-fail-load", (_event, code, description, _url, mainFrame) => {
            if (mainFrame && code !== -3) {
                this.fail(`${description} (${code})`);
            }
        });
        contents.on("unresponsive", () => {
            this.logger.warn("renderer-unresponsive", { tabId: this.id });
            this.health = "unresponsive";
            this.owner.changed(this);
            this.owner.show(this);
        });
        contents.on("responsive", () => {
            this.logger.info("renderer-responsive", { tabId: this.id });
            this.health = this.status ? "ready" : "loading";
            this.owner.changed(this);
        });
        contents.on("render-process-gone", (_event, details) => {
            this.logger.error("renderer-crashed", details.reason, { tabId: this.id, exitCode: details.exitCode });
            this.health = "crashed";
            this.status = null;
            this.error = `Renderer ${details.reason}; execution state was lost. Reload explicitly to recover.`;
            this.owner.changed(this);
            this.owner.show(this);
        });
        // Authentication popups stay sandboxed and visible, without the host preload.
        contents.setWindowOpenHandler(({ url: target }) => {
            if (!/^https?:/.test(target)) {
                return { action: "deny" };
            }
            return {
                action: "allow",
                overrideBrowserWindowOptions: {
                    parent: window,
                    show: true,
                    webPreferences: {
                        session,
                        contextIsolation: true,
                        sandbox: true,
                        nodeIntegration: false,
                        preload: undefined,
                    },
                },
            };
        });
        contents.on("will-navigate", (event, target) => {
            if (!/^https?:/.test(target)) {
                event.preventDefault();
            }
        });
        void contents.loadURL(url).catch((error: Error) => this.fail(error.message));
    }

    /** Reads/subscribes to the public API in the page world, with no store introspection. */
    private async attach(): Promise<void> {
        if (this.closed) {
            return;
        }
        if (new URL(this.view.webContents.getURL()).origin !== this.origin) {
            this.logger.info("authentication-navigation", {
                tabId: this.id,
                url: getLogUrl(this.view.webContents.getURL()),
            });
            // An SSO/challenge redirect may need interaction outside the app's API.
            this.error = "Authentication navigation requires user interaction.";
            this.owner.changed(this);
            this.owner.show(this);
            return;
        }
        try {
            await this.view.webContents.executeJavaScript(`(() => {
                const attach = () => {
                    if (!window.penpotHost || window.__penpotDesktopSubscribed) return;
                    window.__penpotDesktopSubscribed = true;
                    window.penpotHost.subscribe(status => window.postMessage(
                        {type: "penpot-desktop:status", status}, location.origin));
                };
                window.addEventListener("penpot-host-ready", attach);
                attach();
            })()`);
            if (this.closed) {
                return;
            }
            this.hostTimer = setTimeout(() => {
                if (!this.status) {
                    this.fail("Penpot host API unavailable. Use a webapp build containing the desktop integration.");
                }
            }, 20000);
        } catch (error) {
            this.fail(String(error));
        }
    }

    /** Checks sender identity as well as payload before accepting a tab status report. */
    receive(event: IpcMainEvent, value: unknown): void {
        if (
            this.closed ||
            event.sender !== this.view.webContents ||
            event.senderFrame !== this.view.webContents.mainFrame ||
            new URL(event.senderFrame.url).origin !== this.origin
        ) {
            return;
        }
        const status = getHostStatus(value);
        if (!status) {
            return;
        }
        clearTimeout(this.hostTimer);
        if (!this.status) {
            this.logger.info("host-api-attached", { tabId: this.id });
        }
        if (this.status?.authentication !== status.authentication) {
            this.logger.info("authentication-changed", { tabId: this.id, authentication: status.authentication });
        }
        if (this.status?.mcp.status !== status.mcp.status || this.status?.mcp.sessionId !== status.mcp.sessionId) {
            this.logger.info("mcp-connection-changed", {
                tabId: this.id,
                status: status.mcp.status,
                sessionId: status.mcp.sessionId,
            });
        }
        if (this.status?.application !== status.application && status.application === "error") {
            this.logger.warn("penpot-application-error", { tabId: this.id });
        }
        this.status = status;
        this.health = "ready";
        this.error = undefined;
        if (status.authentication === "login-required" && !this.loginPrompted) {
            this.loginPrompted = true;
            this.owner.show(this);
            void dialog.showMessageBox(this.window, {
                type: "info",
                title: "Sign in to Penpot",
                message: "Sign in to Penpot to connect your agent.",
                detail: "Tell your agent when login is complete so it can retry opening a tab.",
                buttons: ["Continue"],
            });
        } else if (status.authentication === "authenticated") {
            this.loginPrompted = false;
        }
        // Keep a revealed window visible; do not interrupt a user inspecting the editor.
        this.owner.changed(this);
    }

    getStatus(): TabStatus {
        return { id: this.id, health: this.health, status: this.status, error: this.error };
    }

    /** User-requested close ends this tab's agent state; the app and other tabs survive. */
    async close(): Promise<void> {
        if (this.closed || this.confirmingClose) {
            return;
        }
        this.confirmingClose = true;
        try {
            const { response } = await dialog.showMessageBox(this.window, {
                type: "question",
                title: "Close tab",
                message: `Close ${this.status?.workspace.fileName ?? "this Penpot tab"}?`,
                detail: "This disconnects the tab's agent and clears its JavaScript variables and functions. Saved designs remain available.",
                buttons: ["Cancel", "Close tab"],
                defaultId: 0,
                cancelId: 0,
            });
            if (response === 1 && !this.closed) {
                this.logger.info("tab-close-requested", { tabId: this.id });
                this.view.webContents.close({ waitForBeforeUnload: true });
            }
        } finally {
            this.confirmingClose = false;
        }
    }

    /** Hide inactive editors without unloading them or interrupting their sessions. */
    setVisible(visible: boolean): void {
        this.view.setVisible(visible);
    }

    focus(): void {
        this.view.webContents.focus();
    }

    openDevTools(): void {
        this.view.webContents.openDevTools({ mode: "detach" });
    }

    private fail(message: string): void {
        if (this.closed) {
            return;
        }
        this.logger.error("tab-failed", message, { tabId: this.id });
        this.health = "unavailable";
        this.error = message;
        this.owner.changed(this);
        this.owner.show(this);
    }
}
