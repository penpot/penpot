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

/** Result of one explicit tab-creation request; never an agent ownership token. */
export type DesktopOpenResult = { id: string } & (
    { sessionId: string; error?: never } | { error: string; sessionId?: never }
);

/** Tab identities are internal to the running app and are not persisted. */
export interface DesktopStatus {
    requests?: DesktopOpenResult[];
    tabs: Array<{
        id: string;
        health: "loading" | "ready" | "unavailable" | "unresponsive" | "crashed";
        status: PenpotHostStatus | null;
        error?: string;
    }>;
}
