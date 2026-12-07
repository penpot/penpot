/**
 * Read-only Penpot host API, available before login and independently of the MCP plugin.
 * Each snapshot contains only public status, never profile credentials or editor objects.
 */
export interface PenpotHostStatus {
    version: 1;
    authentication: "checking" | "login-required" | "authenticated";
    application: "ready" | "error";
    mcp: { status: string; sessionId: string | null };
    workspace: { status: "none" | "loading" | "ready"; fileId: string | null; fileName: string | null };
}

export interface PenpotHostApi {
    getStatus(): PenpotHostStatus;
    /** Immediately reports a snapshot, then changes; returns an unsubscribe function. */
    subscribe(callback: (status: PenpotHostStatus) => void): () => void;
}

/** Desktop reports are tab-specific even though the first prototype opens only one tab. */
export interface DesktopStatus {
    tabs: Array<{
        id: string;
        health: "loading" | "ready" | "unavailable" | "unresponsive" | "crashed";
        status: PenpotHostStatus | null;
        error?: string;
    }>;
}
