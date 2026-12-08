import type { PenpotSession } from "@penpot/mcp-common";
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

    abstract discoverSessions(userToken: string | null): Promise<PenpotSession[]>;
    abstract dispatch(task: AbstractPluginTask, userToken: string | null, sessionId?: string): Promise<void>;
    abstract onNewConnection(connection: PenpotConnection): Promise<void>;
    abstract onConnectionClosed(connection: PenpotConnection): Promise<void>;
    abstract close(): Promise<void>;

    /** Selects the sole session from a complete discovery result. */
    protected selectOnlySession(sessions: PenpotSession[]): string {
        const isDesktopMode = this.mcpServer.isDesktopMode();
        if (sessions.length === 0) {
            let errorMessage = "No Penpot sessions are connected. ";
            if (isDesktopMode) {
                errorMessage += `You may use the ${DesktopOpenTabTool.TOOL_NAME} tool to open a Penpot instance to work in.`;
            } else {
                errorMessage += "Ask the user to connect a Penpot instance to the MCP server and retry.";
            }
            throw new Error(errorMessage);
        }
        if (sessions.length !== 1) {
            const sessionList = sessions
                .map(
                    (session) =>
                        `${session.sessionId}: ${session.fileId ? `${JSON.stringify(session.fileName)} (file ${session.fileId})` : "no active workspace"}`
                )
                .join("\n");
            let errorMessage = "Multiple Penpot sessions are connected. ";
            if (isDesktopMode) {
                errorMessage += `Ask the user whether you should open a new tab to work in within the desktop app (${DesktopOpenTabTool.TOOL_NAME} tool) or whether they want to select one of the existing sessions, then retry with its sessionId:\n${sessionList}`;
            } else {
                errorMessage += `Ask the user to select one of the active sessions/provide a new session, then retry with its sessionId:\n${sessionList}`;
            }
            errorMessage += "\nRemind the user that two agents should never share a Penpot instance.";
            throw new Error(errorMessage);
        }
        return sessions[0].sessionId;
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
                "To work around it, ask the user for the session ID shown in the Penpot MCP menu and pass it as sessionId."
        );
        this.name = "InvalidDiscoveryResponseError";
    }
}
