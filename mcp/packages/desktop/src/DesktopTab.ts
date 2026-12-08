import { BrowserWindow, WebContentsView, dialog, type Session, type IpcMainEvent } from "electron";
import { join } from "node:path";
import type { DesktopStatus, PenpotHostStatus } from "@penpot/mcp-common";
import { getHostStatus } from "./policy";

type TabStatus = DesktopStatus["tabs"][number];

/** One persistent webapp instance. Routing/status belong to this tab, never to UI focus. */
export class DesktopTab {
    readonly view: WebContentsView;
    private health: TabStatus["health"] = "loading";
    private status: PenpotHostStatus | null = null;
    private error?: string;
    private loginPrompted = false;
    private hostTimer?: ReturnType<typeof setTimeout>;
    private readonly origin: string;

    constructor(
        private readonly window: BrowserWindow,
        session: Session,
        readonly url: string,
        private readonly changed: () => void,
        readonly id: string,
        private readonly select: () => void
    ) {
        this.origin = new URL(url).origin;
        this.view = new WebContentsView({
            webPreferences: {
                session,
                preload: join(__dirname, "preload.cjs"),
                contextIsolation: true,
                sandbox: true,
                nodeIntegration: false,
                backgroundThrottling: false,
                // Scoped to the native Penpot view; webSecurity and TLS validation remain enabled.
                allowRunningInsecureContent: true,
            },
        });
        const contents = this.view.webContents;
        window.contentView.addChildView(this.view);
        this.view.setVisible(false);
        const resize = () => {
            const [width, height] = window.getContentSize();
            this.view.setBounds({ x: 0, y: 0, width, height });
        };
        window.on("resize", resize);
        resize();
        contents.on("did-start-navigation", (_event, _url, inPlace, mainFrame) => {
            if (mainFrame && !inPlace) {
                this.health = "loading";
                this.status = null;
                this.error = undefined;
                clearTimeout(this.hostTimer);
                this.changed();
            }
        });
        contents.on("dom-ready", () => {
            void this.attach();
        });
        contents.on("did-fail-load", (_event, code, description, _url, mainFrame) => {
            if (mainFrame && code !== -3) {
                this.fail(description);
            }
        });
        contents.on("unresponsive", () => {
            this.health = "unresponsive";
            this.changed();
            this.show();
        });
        contents.on("responsive", () => {
            this.health = this.status ? "ready" : "loading";
            this.changed();
        });
        contents.on("render-process-gone", (_event, details) => {
            this.health = "crashed";
            this.status = null;
            this.error = `Renderer ${details.reason}; execution state was lost. Reload explicitly to recover.`;
            this.changed();
            this.show();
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
        if (new URL(this.view.webContents.getURL()).origin !== this.origin) {
            // An SSO/challenge redirect may need interaction outside the app's API.
            this.error = "Authentication navigation requires user interaction.";
            this.changed();
            this.show();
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
        this.status = status;
        this.health = "ready";
        this.error = undefined;
        if (status.authentication === "login-required" && !this.loginPrompted) {
            this.loginPrompted = true;
            this.show();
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
        this.changed();
    }

    getStatus(): TabStatus {
        return { id: this.id, health: this.health, status: this.status, error: this.error };
    }

    show(): void {
        this.select();
        if (this.window.isMinimized()) {
            this.window.restore();
        }
        this.window.show();
        this.window.focus();
        this.view.webContents.focus();
    }

    private fail(message: string): void {
        this.health = "unavailable";
        this.error = message;
        this.changed();
        this.show();
    }
}
