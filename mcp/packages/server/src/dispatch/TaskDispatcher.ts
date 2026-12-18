import type { DiscoveredPenpotSession } from "../PenpotSessionSchema";
import type { PenpotConnection } from "../PenpotConnection";
import type { AbstractPluginTask } from "../PluginTask";
import type { UserPenpotConnections } from "../UserPenpotConnections";
import { PenpotMcpServer } from "../PenpotMcpServer";
import { DesktopOpenTabTool } from "../tools/DesktopOpenTabTool";

/** Local connection access and tracked task execution provided by PluginBridge. */
export interface TaskDispatchHost {
    getUserConnections(userToken: string | null): UserPenpotConnections | undefined;
    sendLocalTask(task: AbstractPluginTask, connection: PenpotConnection): void;
    sendRemoteTask(task: AbstractPluginTask, userToken: string, sessionId: string): void;
    displaceConnection(connection: PenpotConnection): void;
}

/** Session discovery, task routing, and connection subscription lifecycle. */
export abstract class TaskDispatcher {
    constructor(
        protected readonly host: TaskDispatchHost,
        protected readonly mcpServer: PenpotMcpServer
    ) {}

    abstract discoverSessions(userToken: string | null): Promise<DiscoveredPenpotSession[]>;
    abstract dispatch(task: AbstractPluginTask, userToken: string | null, sessionId: string): Promise<void>;
    abstract onNewConnection(connection: PenpotConnection): Promise<void>;
    abstract onConnectionClosed(connection: PenpotConnection): Promise<void>;
    abstract close(): Promise<void>;

    /**
     * Returns information about available sessions and pointers on how an agent should choose one.
     */
    public async getCurrentSessionInfo(userToken: string | null): Promise<string> {
        const sessions = await this.discoverSessions(userToken);
        const desktop = this.mcpServer.isDesktopMode();
        if (sessions.length === 0) {
            return (
                "\n\nNo Penpot sessions are connected.\n" +
                (desktop
                    ? `You may use the ${DesktopOpenTabTool.TOOL_NAME} tool to open a Penpot instance to work in.\n`
                    : "Ask the user to connect a Penpot instance to the MCP server and retry.\n")
            );
        } else {
            const now = Date.now();
            const sessionList = sessions
                .map(
                    (session) =>
                        `- ${session.sessionId}: ${session.fileId ? `${JSON.stringify(session.fileName)} (file ${session.fileId})` : "no active workspace"}; last agent use: ${session.lastUsedAt === null ? "none recorded" : this.formatElapsedTime(session.lastUsedAt, now)}`
                )
                .join("\n");
            const guidance = [];
            if (sessions.every((session) => session.lastUsedAt !== null)) {
                guidance.push(
                    "All connected sessions have previous agent activity. Ask the user which session, if any, may be reused" +
                        (desktop
                            ? `, or whether to open a new tab using ${DesktopOpenTabTool.TOOL_NAME}.`
                            : ", or ask them to connect another Penpot instance.")
                );
            } else {
                guidance.push(
                    "You may select a suitable session with no recorded agent use. If the intended session is unclear, ask the user to choose" +
                        (desktop ? ` or to authorize a new tab using ${DesktopOpenTabTool.TOOL_NAME}.` : ".")
                );
            }
            return sessionList + "\n\n" + guidance.join("\n");
        }
    }

    /** Formats age at discovery time; clamp clock skew between server instances to zero. */
    private formatElapsedTime(lastUsedAt: string, now: number): string {
        let seconds = Math.max(0, Math.floor((now - Date.parse(lastUsedAt)) / 1000));
        if (seconds === 0) {
            return "less than a second ago";
        }
        const units: Array<[string, number]> = [
            ["day", 86400],
            ["hour", 3600],
            ["minute", 60],
            ["second", 1],
        ];
        const parts: string[] = [];
        for (const [unit, size] of units) {
            const count = Math.floor(seconds / size);
            seconds %= size;
            if (count > 0) {
                parts.push(`${count} ${unit}${count === 1 ? "" : "s"}`);
            }
            if (parts.length === 2) {
                break;
            }
        }
        return parts.join(" ") + " ago";
    }

    /** Reject missing IDs even for callers that bypass MCP input validation. */
    protected requireSessionId(sessionId: string): string {
        if (typeof sessionId !== "string" || sessionId.trim().length === 0) {
            throw new Error(
                "An explicit sessionId is required. Read high_level_overview initially, or list_sessions to refresh the connected sessions."
            );
        }
        return sessionId;
    }
}

/**
 * Error returned when discovery cannot establish the complete set of sessions.
 *
 * The default message marks the failure as transient; subclasses describe failures that a retry does not fix.
 */
export class SessionDiscoveryError extends Error {
    /**
     * @param reason - what prevented discovery from completing
     * @param advice - what the caller can do about it
     */
    constructor(reason: string, advice = "This may be due to temporary server load. You can retry the request.") {
        super(`Penpot session discovery failed: ${reason}. ${advice}`);
        this.name = "SessionDiscoveryError";
    }
}

/** Error returned when an MCP server instance replies to discovery with a session list that cannot be read. */
export class InvalidDiscoveryResponseError extends SessionDiscoveryError {
    /**
     * @param cause - the parse failure of the reply
     */
    constructor(cause: Error) {
        super(
            `an MCP server instance sent a session list that cannot be read (${cause.message})`,
            "Retrying will not help; the MCP server instances may be running different versions. " +
                "To work around it, ask the user for the session ID of a Penpot instance that is safe to use (shown in its MCP menu) and pass it as sessionId."
        );
        this.name = "InvalidDiscoveryResponseError";
    }
}
