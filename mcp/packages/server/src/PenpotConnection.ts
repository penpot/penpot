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
    readonly userToken: string | null;
    readonly session: PenpotSession;
    readonly pingInterval: NodeJS.Timeout;
    /** the interval sending heartbeat requests to the plugin. */
    readonly heartbeatRequestInterval: NodeJS.Timeout;
    /** whether initialization and dispatch subscriptions have completed. */
    ready: boolean;
    /** Last task sent to this session, as an ISO timestamp; null means no locally recorded use. */
    lastUsedAt: string | null;
}
