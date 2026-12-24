import type { IpcMainEvent } from "electron";
import type { DesktopOpenResult, DesktopStatus } from "@penpot/mcp-common";
import type { DesktopLogger } from "./DesktopLogger";
import type { DesktopStatusReporter, DesktopStatusSource } from "./DesktopStatusReporter";
import type { DesktopTab, DesktopTabOwner } from "./DesktopTab";
import { LOGIN_REQUIRED, OpenTabRequests } from "./OpenTabRequests";
import type { TabStripState } from "./TabStrip";

/** Native window operations needed to host the editor collection. */
export interface TabHost {
    readonly isClosing: boolean;
    createEditor(owner: DesktopTabOwner): DesktopTab;
    refreshTabs(): void;
    show(): void;
}

/** The live editors, their selection and the agent requests waiting for a connection. */
export class TabManager implements DesktopTabOwner, DesktopStatusSource {
    private static readonly MAX_TABS = 32;
    private readonly tabs: DesktopTab[] = [];
    private active?: DesktopTab;
    private readonly requests = new OpenTabRequests(() => this.reporter.report());

    constructor(
        private readonly host: TabHost,
        private readonly reporter: DesktopStatusReporter,
        private readonly logger: DesktopLogger
    ) {
        reporter.start(this);
    }

    get count(): number {
        return this.tabs.length;
    }

    private get canCreate(): boolean {
        return this.tabs.length < TabManager.MAX_TABS;
    }

    /** User and startup tabs need no agent request. Tray startup keeps the first editor hidden. */
    openUserTab(reveal = true): void {
        if (this.canCreate) {
            this.create();
            if (reveal) {
                this.host.show();
            }
        }
    }

    /** An agent gets a fresh editor unless the user must first complete login. */
    openAgentTab(requestId: string): void {
        this.logger.info("open-tab-requested", { requestId });
        const loginTab = this.tabs.find((tab) => tab.getStatus().status?.authentication === "login-required");
        if (loginTab) {
            this.show(loginTab);
            this.logger.info("open-tab-login-required", { requestId, tabId: loginTab.id });
            this.requests.fail(requestId, LOGIN_REQUIRED);
            return;
        }
        if (!this.canCreate) {
            this.requests.fail(
                requestId,
                `tab_limit: The desktop prototype supports at most ${TabManager.MAX_TABS} tabs. Close an unused tab before opening another.`
            );
            return;
        }
        const tab = this.create();
        this.logger.info("open-tab-created", { requestId, tabId: tab.id });
        this.requests.start(requestId, tab.id);
        this.requests.observe(tab.getStatus());
    }

    private create(): DesktopTab {
        const tab = this.host.createEditor(this);
        this.tabs.push(tab);
        this.select(tab);
        this.reporter.report();
        return tab;
    }

    /** Selection alone keeps a hidden window in the background. */
    private select(tab: DesktopTab): void {
        this.active?.setVisible(false);
        this.active = tab;
        tab.setVisible(true);
        this.host.refreshTabs();
    }

    show(tab: DesktopTab): void {
        if (!this.tabs.includes(tab)) {
            return;
        }
        if (tab !== this.active) {
            this.select(tab);
        }
        this.host.show();
    }

    showById(id: string): void {
        const tab = this.tabs.find((item) => item.id === id);
        if (tab) {
            this.show(tab);
        }
    }

    close(id?: string): void {
        const tab = id === undefined ? this.active : this.tabs.find((item) => item.id === id);
        void tab?.close();
    }

    focus(): void {
        this.active?.focus();
    }

    openDevTools(): void {
        this.active?.openDevTools();
    }

    receive(event: IpcMainEvent, value: unknown): void {
        for (const tab of this.tabs) {
            tab.receive(event, value);
        }
    }

    changed(tab: DesktopTab): void {
        if (this.host.isClosing) {
            return;
        }
        this.requests.observe(tab.getStatus());
        this.host.refreshTabs();
        this.reporter.report();
    }

    removed(tab: DesktopTab): void {
        const index = this.tabs.indexOf(tab);
        if (index < 0) {
            return;
        }
        this.tabs.splice(index, 1);
        const wasActive = this.active === tab;
        if (wasActive) {
            this.active = undefined;
        }
        if (this.host.isClosing) {
            return;
        }
        this.requests.tabClosed(tab.getStatus());
        if (wasActive && this.tabs.length) {
            this.show(this.tabs[Math.min(index, this.tabs.length - 1)]);
        } else {
            this.host.refreshTabs();
        }
        this.reporter.report();
    }

    getStripState(): TabStripState {
        return {
            tabs: this.tabs.map((tab) => ({
                id: tab.id,
                title: tab.getStatus().status?.workspace.fileName ?? "Penpot",
                active: tab === this.active,
            })),
            canCreate: this.canCreate,
        };
    }

    getActiveStatus() {
        return this.active?.getStatus();
    }

    getStatus(): DesktopStatus {
        return { tabs: this.tabs.map((tab) => tab.getStatus()), requests: this.requests.getResults() };
    }

    acknowledge(results: DesktopOpenResult[]): void {
        this.requests.acknowledge(results);
    }
}
