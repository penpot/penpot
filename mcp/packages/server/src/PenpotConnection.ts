import type { WebSocket } from "ws";
import type { PenpotSession } from "@penpot/mcp-common";

/**
 * Observable liveness state of a plugin connection.
 */
export interface PluginLivenessState {
    /** timestamp of the last plugin message, in ms since epoch. */
    lastHeartbeat: number;
    /** whether the plugin reported a browser freeze. */
    frozen: boolean;
}

/** One local Penpot WebSocket connection and its session metadata. */
export interface PenpotConnection extends PluginLivenessState {
    readonly socket: WebSocket;
    /** the user token the plugin presented, kept to verify it again; null in single-user mode. */
    readonly userToken: string | null;
    /** the ID of the Penpot profile owning the token, as the backend verified it; null in single-user mode. */
    readonly userId: string | null;
    /** timestamp of the last time the backend confirmed the token, in ms since epoch. */
    lastVerified: number;
    readonly session: PenpotSession;
    readonly pingInterval: NodeJS.Timeout;
    /** the interval sending heartbeat requests to the plugin. */
    readonly heartbeatRequestInterval: NodeJS.Timeout;
    /** whether initialization and dispatch subscriptions have completed. */
    ready: boolean;
}
