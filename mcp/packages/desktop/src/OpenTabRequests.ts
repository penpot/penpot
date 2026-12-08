import type { DesktopOpenResult, DesktopStatus } from "@penpot/mcp-common";

type TabStatus = DesktopStatus["tabs"][number];

export const LOGIN_REQUIRED =
    "login_required: The user is required to sign in to Penpot in the desktop app. Tell them to notify you when login is complete, then retry.";

/** Correlates only outstanding creation requests; it does not assign tabs to agents. */
export class OpenTabRequests {
    private readonly pending = new Map<string, { tabId: string; timer: ReturnType<typeof setTimeout> }>();
    private readonly completed = new Map<string, DesktopOpenResult>();

    constructor(private readonly changed: () => void) {}

    start(id: string, tabId: string, timeoutMs = 25000): void {
        if (this.pending.has(id) || this.completed.has(id)) {
            return;
        }
        const timer = setTimeout(
            () =>
                this.fail(
                    id,
                    "connection_timeout: Penpot did not connect in time. Inspect desktop_status before opening another tab."
                ),
            timeoutMs
        );
        this.pending.set(id, { tabId, timer });
    }

    fail(id: string, error: string): void {
        this.finish({ id, error });
    }

    /** Authentication failure completes the request immediately; later login cannot resume it. */
    observe(tab: TabStatus): void {
        for (const [id, request] of this.pending) {
            if (request.tabId !== tab.id) {
                continue;
            }
            if (tab.status?.authentication === "login-required") {
                this.fail(id, LOGIN_REQUIRED);
            } else if (tab.error || ["unavailable", "crashed", "unresponsive"].includes(tab.health)) {
                this.fail(id, `desktop_unavailable: ${tab.error ?? tab.health}`);
            } else if (tab.status?.application === "error") {
                this.fail(id, "application_error: Penpot reported an application error. Inspect the desktop app.");
            } else if (
                tab.status?.authentication === "authenticated" &&
                tab.status.mcp.status === "connected" &&
                tab.status.mcp.sessionId
            ) {
                this.finish({ id, sessionId: tab.status.mcp.sessionId });
            }
        }
    }

    /** Closing a tab must not leave creation waiting or deliver a connection that no longer exists. */
    tabClosed(tab: TabStatus): void {
        const error = "tab_closed: The user closed the desktop tab before its connection was delivered.";
        for (const [id, request] of this.pending) {
            if (request.tabId === tab.id) {
                this.fail(id, error);
            }
        }
        const sessionId = tab.status?.mcp.sessionId;
        for (const [id, result] of this.completed) {
            if (sessionId && result.sessionId === sessionId) {
                this.fail(id, error);
            }
        }
    }

    getResults(): DesktopOpenResult[] {
        return [...this.completed.values()];
    }

    /** Discards only results included in a successfully delivered native report. */
    acknowledge(results: DesktopOpenResult[]): void {
        for (const result of results) {
            if (this.completed.get(result.id) === result) {
                this.completed.delete(result.id);
            }
        }
    }

    private finish(result: DesktopOpenResult): void {
        clearTimeout(this.pending.get(result.id)?.timer);
        this.pending.delete(result.id);
        this.completed.set(result.id, result);
        // Bound retained reports when the MCP server has stopped.
        if (this.completed.size > 32) {
            this.completed.delete(this.completed.keys().next().value!);
        }
        this.changed();
    }
}
