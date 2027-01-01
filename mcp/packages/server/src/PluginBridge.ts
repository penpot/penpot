import { WebSocket, WebSocketServer } from "ws";
import * as http from "http";
import { z } from "zod";
import { AbstractPluginTask, PluginTask, PluginTaskError } from "./PluginTask";
import { RollbackNotices } from "./RollbackNotices";
import {
    ContentRollbackEvent,
    PluginTaskResponse,
    PluginTaskResult,
    UnclaimedRollbacksMessage,
} from "@penpot/mcp-common";
import { createLogger } from "./logger";
import { penpotSessionSchema } from "./PenpotSessionSchema";
import { USER_TOKEN_MAX_LENGTH, USER_TOKEN_PATTERN } from "./McpAuthentication";
import { InvalidTokenError } from "./PenpotBackendClient";
import type { PenpotMcpServer } from "./PenpotMcpServer";
import type { RedisBridge } from "./RedisBridge";
import type { PenpotConnection, PluginLivenessState } from "./PenpotConnection";
import { UserPenpotConnections } from "./UserPenpotConnections";
import type { TaskDispatcher, TaskDispatchHost } from "./dispatch/TaskDispatcher";
import { SingleInstanceTaskDispatcher } from "./dispatch/SingleInstanceTaskDispatcher";
import { MultiInstanceTaskDispatcher } from "./dispatch/MultiInstanceTaskDispatcher";

const KEEP_ALIVE_TIME = 30000; // 30 seconds
const INITIALIZATION_TIMEOUT_MS = 10_000;

/**
 * The size, in bytes, above which a first message is refused before it is parsed.
 *
 * The first message authenticates the socket, so anyone who can reach the port can make the server read and
 * parse it. The `initialize` message holds a session description and a token of at most
 * {@link USER_TOKEN_MAX_LENGTH} characters, which is far below this limit.
 */
export const MAX_INITIALIZE_MESSAGE_BYTES = 16 * 1024;

/**
 * The size, in bytes, of the largest message that a plugin socket accepts in multi-user mode.
 *
 * The integrated plugin bounds the task responses it sends to 15,000,000 UTF-16 code units. Each unit of
 * the Basic Multilingual Plane can take up to 3 bytes in UTF-8, so the worst case is 45,000,000 bytes,
 * plus the JSON envelope; 48 MiB (50,331,648 bytes) covers it while staying below the 100 MiB default of
 * the `ws` library. The `ws` library buffers a whole message before it hands it over, so this is also the
 * most that one unauthenticated message can make the server buffer;
 * {@link MAX_INITIALIZE_MESSAGE_BYTES} stops it from being parsed.
 */
export const MAX_MESSAGE_BYTES_MULTI_USER = 48 * 1024 * 1024;

/**
 * The interval, in ms, between the checks of the user tokens of the open plugin connections (multi-user mode).
 *
 * Together with the cache time of {@link TokenVerifier}, it bounds how long a connection outlives the
 * revocation or expiry of its token: at most {@link TokenVerifier.ACCEPTED_TTL_MS} plus this interval.
 */
export const TOKEN_REVALIDATION_INTERVAL_MS = 30_000;

/**
 * The time, in ms, that a connection may stay open while the backend cannot be asked about its token.
 */
export const MAX_UNVERIFIED_TIME_MS = 300_000;

/**
 * The interval, in ms, between the heartbeat requests sent to each plugin.
 *
 * A browser runs the timers of a hidden page as rarely as once a minute, which would leave the
 * plugin's own heartbeat older than the stale threshold, but it handles socket messages at once.
 */
export const HEARTBEAT_REQUEST_INTERVAL_MS = 10_000;

/**
 * Maximum plugin heartbeat age before a connection is stale.
 *
 * This uses plugin heartbeats rather than WebSocket pongs because the browser can answer
 * protocol pings while the tab's JavaScript event loop is frozen.
 */
export const HEARTBEAT_STALE_THRESHOLD_MS = 30000;

const connectionInitSchema = z.object({
    type: z.literal("initialize"),
    session: penpotSessionSchema,
    // sent in the message rather than in the URL, which access logs and proxies record
    userToken: z.string().min(1).max(USER_TOKEN_MAX_LENGTH).regex(USER_TOKEN_PATTERN).optional(),
});

/**
 * Throws if the plugin tab cannot currently run tasks.
 *
 * A socket can stay open while the page event loop is paused, so task dispatch must check
 * plugin-level liveness before sending work.
 */
export function assertPluginResponsive(
    state: PluginLivenessState,
    now: number,
    staleThresholdMs: number = HEARTBEAT_STALE_THRESHOLD_MS
): void {
    if (state.frozen) {
        throw new Error(
            `The Penpot plugin tab has been frozen by the browser and cannot run tasks. ` +
                `Please click/focus the Penpot tab to wake it, then retry.`
        );
    }

    const heartbeatAge = now - state.lastHeartbeat;
    if (heartbeatAge > staleThresholdMs) {
        throw new Error(
            `The Penpot plugin tab appears to be suspended by the browser (no heartbeat for ` +
                `${Math.round(heartbeatAge / 1000)}s). Please click/focus the Penpot tab to wake it, ` +
                `then retry.`
        );
    }
}

/**
 * Manages WebSocket connections to Penpot plugin instances and handles plugin tasks
 * over these connections.
 */
export class PluginBridge implements TaskDispatchHost {
    public static readonly MULTIUSER_CONNECTION_ERROR_MESSAGE = `No Penpot instance connected for user token. Please ensure that Penpot is connected and that the MCP client connection is using the correct token.`;

    private readonly logger = createLogger("PluginBridge");
    private readonly wsServer: WebSocketServer;

    private readonly connectionsBySocket: Map<WebSocket, PenpotConnection> = new Map();
    private readonly userPenpotConnectionsById: Map<string, UserPenpotConnections> = new Map();
    private readonly singleUserConnections = new UserPenpotConnections();
    private readonly pendingTasks: Map<string, AbstractPluginTask<any, any>> = new Map();
    private readonly taskTimeouts: Map<string, NodeJS.Timeout> = new Map();
    private readonly taskConnections: Map<string, PenpotConnection> = new Map();
    private readonly dispatcher: TaskDispatcher;
    private readonly revalidationTimer?: NodeJS.Timeout;

    /**
     * Collector of the rollbacks that task responses report, per tool execution.
     */
    public readonly rollbackNotices = new RollbackNotices();

    /**
     * Creates the plugin bridge and starts its WebSocket server.
     *
     * @param mcpServer - The owning MCP server
     * @param port - The port on which to listen for plugin WebSocket connections
     * @param redisBridge - Optional Redis bridge enabling multi-instance task routing.
     *   When provided, tasks handled by this instance are routed to the instance
     *   holding the relevant plugin's WebSocket connection (which may be this same
     *   instance) via Redis, rather than dispatched directly over a local socket.
     * @param taskTimeoutSecs - Timeout, in seconds, for plugin task execution
     *   (defaults to {@link DEFAULT_TASK_TIMEOUT_SECS})
     */
    constructor(
        public readonly mcpServer: PenpotMcpServer,
        private port: number,
        private readonly taskTimeoutSecs: number,
        private readonly redisBridge?: RedisBridge
    ) {
        this.dispatcher = redisBridge
            ? new MultiInstanceTaskDispatcher(this, redisBridge)
            : new SingleInstanceTaskDispatcher(this);
        this.wsServer = new WebSocketServer({
            port: port,
            host: mcpServer.host,
            ...(mcpServer.isMultiUserMode() ? { maxPayload: MAX_MESSAGE_BYTES_MULTI_USER } : {}),
        });
        this.setupWebSocketHandlers();
        if (mcpServer.isMultiUserMode()) {
            this.revalidationTimer = setInterval(
                () => void this.revalidateConnections(),
                TOKEN_REVALIDATION_INTERVAL_MS
            );
            this.revalidationTimer.unref();
        }
    }

    /**
     * Sets up WebSocket connection handlers for plugin communication.
     *
     * Manages client connections and provides bidirectional communication
     * channel between the MCP mcpServer and Penpot plugin instances.
     */
    private setupWebSocketHandlers(): void {
        this.wsServer.on("connection", (ws: WebSocket, request: http.IncomingMessage) => {
            // reject pages on foreign sites before reading any message
            const guardResult = this.mcpServer.requestGuard.checkWebSocket(request.headers);
            if (!guardResult.isAllowed) {
                this.logger.warn("Rejected WebSocket connection: %s", guardResult.reason);
                ws.close(1008, "Origin or host not allowed; see PENPOT_MCP_ALLOWED_HOSTS");
                return;
            }

            // a token in the URL ends up in access logs and proxies; the plugin sends it in its first message
            const url = new URL(request.url!, `ws://${request.headers.host}`);
            const urlToken = url.searchParams.get("userToken");
            if (this.mcpServer.isMultiUserMode() && urlToken !== null) {
                if (!this.mcpServer.allowPluginUrlToken) {
                    this.logger.warn("Rejected a WebSocket connection with a user token in the URL");
                    ws.close(1008, "A userToken in the URL is not accepted; please update the Penpot MCP plugin.");
                    return;
                }
                if (urlToken.length > USER_TOKEN_MAX_LENGTH || !USER_TOKEN_PATTERN.test(urlToken)) {
                    this.logger.warn("Rejected a WebSocket connection with a malformed user token in the URL");
                    ws.close(1008, "Invalid user token.");
                    return;
                }
            }

            this.logger.info("New WebSocket connection established");

            // require metadata before registering a connection for dispatch
            const initializationTimeout = setTimeout(() => {
                ws.close(1008, "Connection initialization timed out; please update the Penpot MCP plugin.");
            }, INITIALIZATION_TIMEOUT_MS);
            let initializing = false;
            ws.on("message", (data: Buffer) => {
                // the first message carries the user token
                if (this.connectionsBySocket.has(ws)) {
                    this.logger.debug("Received WebSocket message: %s", data.toString());
                } else {
                    this.logger.debug("Received WebSocket message of %d bytes before initialization", data.length);
                }
                try {
                    const connection = this.connectionsBySocket.get(ws);
                    if (!connection) {
                        if (initializing) {
                            return;
                        }
                        // refuse an oversized first message before parsing it
                        if (data.length > MAX_INITIALIZE_MESSAGE_BYTES) {
                            clearTimeout(initializationTimeout);
                            ws.close(1009, "The first message is too large.");
                            return;
                        }
                        const initialization = connectionInitSchema.safeParse(JSON.parse(data.toString()));
                        if (!initialization.success) {
                            ws.close(1008, "Expected connection metadata; please update the Penpot MCP plugin.");
                            return;
                        }
                        initializing = true;
                        // Verifying the token has its own time limit (the backend request times out), and a slow
                        // backend must not be reported as an outdated plugin, which the plugin treats as final.
                        clearTimeout(initializationTimeout);
                        const userToken = this.mcpServer.isMultiUserMode()
                            ? (initialization.data.userToken ?? urlToken)
                            : null;
                        void this.initializeConnection(ws, userToken, initialization.data.session).catch((error) => {
                            this.removeConnection(ws);
                            if (error instanceof InvalidTokenError) {
                                this.logger.warn("Rejected a WebSocket connection with an invalid user token");
                                ws.close(1008, "Invalid, expired or revoked user token.");
                                return;
                            }
                            this.logger.error(error, "Failed to initialize Penpot connection");
                            ws.close(1011, "Failed to initialize Penpot connection; please retry.");
                        });
                        return;
                    }
                    const message = JSON.parse(data.toString());
                    // any plugin message proves the page event loop is running
                    connection.lastHeartbeat = Date.now();
                    if (message?.type === "freeze") {
                        connection.frozen = true;
                        this.logger.info("Plugin tab reported it is being frozen by the browser");
                        return;
                    }
                    connection.frozen = false;
                    if (message?.type === "context-update") {
                        const context = penpotSessionSchema.omit({ sessionId: true }).parse(message.context);
                        Object.assign(connection.session, context);
                        return;
                    }
                    if (message?.type === "heartbeat") {
                        return;
                    }
                    this.handlePluginTaskResponse(message as PluginTaskResponse<any>, connection);
                } catch (error) {
                    this.logger.error(error, "Failure while processing WebSocket message");
                }
            });

            ws.on("close", (code: number, reason: Buffer) => {
                this.logger.info("WebSocket connection closed (code %d%s)", code, reason.length ? `: ${reason}` : "");
                clearTimeout(initializationTimeout);
                this.removeConnection(ws);
            });

            ws.on("error", (error) => {
                this.logger.error(error, "WebSocket connection error");
                clearTimeout(initializationTimeout);
                this.removeConnection(ws);
                ws.terminate();
            });
        });

        this.logger.info("WebSocket mcpServer started on port %d", this.port);
    }

    private async initializeConnection(
        ws: WebSocket,
        userToken: string | null,
        session: PenpotConnection["session"]
    ): Promise<void> {
        // in multi-user mode, the backend decides who the token belongs to before the socket is registered
        let userId: string | null = null;
        if (this.mcpServer.isMultiUserMode()) {
            if (!userToken) {
                throw new InvalidTokenError();
            }
            userId = await this.mcpServer.tokenVerifier!.verify(userToken);
            if (ws.readyState !== WebSocket.OPEN) {
                return;
            }
        }
        let connections = this.getUserConnections(userId);
        if (!connections) {
            connections = new UserPenpotConnections();
            this.userPenpotConnectionsById.set(userId!, connections);
        }
        // start the per-connection keep-alive ping interval
        const pingInterval = setInterval(() => {
            ws.ping();
        }, KEEP_ALIVE_TIME);
        // the plugin answers with a heartbeat, which a frozen page cannot send
        const heartbeatRequestInterval = setInterval(() => {
            ws.send(JSON.stringify({ type: "heartbeat-request" }));
        }, HEARTBEAT_REQUEST_INTERVAL_MS);

        // register the client connection with both indexes
        const connection: PenpotConnection = {
            socket: ws,
            userToken,
            userId,
            lastVerified: Date.now(),
            pingInterval,
            heartbeatRequestInterval,
            session,
            ready: false,
            lastHeartbeat: Date.now(),
            frozen: false,
        };
        // the same tab reconnecting reuses its session ID while its previous socket may still be half-open
        const replaced = connections.add(connection);
        this.connectionsBySocket.set(ws, connection);
        if (replaced) {
            this.displaceConnection(replaced);
        }
        await this.dispatcher.onNewConnection(connection);
        // disconnect may have removed this connection while subscriptions were pending
        if (ws.readyState === WebSocket.OPEN && this.connectionsBySocket.get(ws) === connection) {
            connection.ready = true;
            ws.send(JSON.stringify({ type: "initialized" }));
        }
    }

    /**
     * Closes a connection superseded by a newer connection for the same session.
     *
     * Uses close code 1008 so that a still-running plugin behind the old socket stops
     * reconnecting instead of competing with the newer connection for the session.
     *
     * @param connection - The superseded connection
     */
    public displaceConnection(connection: PenpotConnection): void {
        this.logger.info("Closing connection replaced by a newer connection for the same session");
        this.closeConnection(connection, 1008, "Replaced by a newer connection for this Penpot session.");
    }

    /**
     * Removes a connection and closes its socket.
     *
     * @param connection - The connection to close
     * @param code - The WebSocket close code
     * @param reason - The close reason shown to the plugin
     */
    private closeConnection(connection: PenpotConnection, code: number, reason: string): void {
        this.removeConnection(connection.socket);
        connection.socket.close(code, reason);
    }

    /**
     * Verifies the token of every open connection again, closing those whose token the backend no longer accepts.
     *
     * Runs every {@link TOKEN_REVALIDATION_INTERVAL_MS}. A revoked or expired token (or one that now belongs to
     * another profile) closes the connection with code 1008, so that the plugin does not reconnect with it. When
     * the backend cannot be reached, connections stay open for up to {@link MAX_UNVERIFIED_TIME_MS} since
     * their last confirmation and then close with code 1013, after which the plugin reconnects with backoff.
     */
    private async revalidateConnections(): Promise<void> {
        const verifier = this.mcpServer.tokenVerifier;
        if (!verifier) {
            return;
        }
        const connectionsByToken = new Map<string, PenpotConnection[]>();
        for (const connection of this.connectionsBySocket.values()) {
            if (connection.userToken) {
                const connections = connectionsByToken.get(connection.userToken) ?? [];
                connections.push(connection);
                connectionsByToken.set(connection.userToken, connections);
            }
        }
        await Promise.all(
            [...connectionsByToken].map(async ([userToken, connections]) => {
                try {
                    const userId = await verifier.verify(userToken);
                    for (const connection of connections) {
                        if (connection.userId === userId) {
                            connection.lastVerified = Date.now();
                        } else {
                            this.closeConnection(connection, 1008, "The user token no longer belongs to this user.");
                        }
                    }
                } catch (error) {
                    if (error instanceof InvalidTokenError) {
                        this.logger.info(
                            "Closing %d connection(s) whose user token is no longer valid",
                            connections.length
                        );
                        for (const connection of connections) {
                            this.closeConnection(connection, 1008, "The user token was revoked or has expired.");
                        }
                        return;
                    }
                    this.logger.error(error, "Could not verify the user token of open connections");
                    for (const connection of connections) {
                        if (Date.now() - connection.lastVerified > MAX_UNVERIFIED_TIME_MS) {
                            this.closeConnection(
                                connection,
                                1013,
                                "The user token could not be verified; retry later."
                            );
                        }
                    }
                }
            })
        );
    }

    /**
     * Removes a client connection and releases all resources associated with it.
     *
     * Clears the per-connection keep-alive and heartbeat-request intervals and removes the
     * connection from the socket-keyed index and the user's session collection. The
     * token-keyed index entry is removed only when the user's last local connection closes.
     * Tasks sent over the connection and still awaiting a response fail at once. Safe to call
     * with a socket that is not (or no longer) registered.
     *
     * @param ws - The WebSocket whose connection state should be removed
     */
    private removeConnection(ws: WebSocket): void {
        const connection = this.connectionsBySocket.get(ws);
        if (!connection) {
            return;
        }
        connection.ready = false;
        clearInterval(connection.pingInterval);
        clearInterval(connection.heartbeatRequestInterval);
        this.connectionsBySocket.delete(ws);
        const connections = this.getUserConnections(connection.userId)!;
        connections.remove(connection);
        // a task sent over the closed socket can no longer be answered, since responses only count
        // from the connection the task went to
        for (const [taskId, taskConnection] of [...this.taskConnections]) {
            if (taskConnection === connection) {
                this.rejectPendingTask(taskId, new Error("The plugin connection closed before the task finished."));
            }
        }
        if (connection.userId !== null && connections.size === 0) {
            this.userPenpotConnectionsById.delete(connection.userId);
        }
        void this.dispatcher
            .onConnectionClosed(connection)
            .catch((error) => this.logger.error(error, "Failed to remove connection subscriptions"));
    }

    /**
     * Handles responses from the plugin for completed tasks.
     *
     * Finds the pending task by ID and resolves or rejects its promise
     * based on the execution result. A response that comes after its task
     * timed out has no task to report its rollbacks to, so they go back to
     * the plugin, which sends them with its next response.
     *
     * @param response - The plugin task response containing ID and result
     * @param connection - The responding local connection, or undefined for Redis responses
     */
    private handlePluginTaskResponse(response: PluginTaskResponse<any>, connection?: PenpotConnection): void {
        const task = this.pendingTasks.get(response.id);
        if (!task) {
            this.logger.info(`Received response for unknown task ID: ${response.id}`);
            this.returnRollbacks(connection, response.rollbacks);
            return;
        }

        if (this.taskConnections.get(response.id) !== connection) {
            return;
        }

        // Clear the timeout and remove the task from pending tasks
        const timeoutHandle = this.taskTimeouts.get(response.id);
        if (timeoutHandle) {
            clearTimeout(timeoutHandle);
            this.taskTimeouts.delete(response.id);
        }
        this.pendingTasks.delete(response.id);
        this.taskConnections.delete(response.id);

        // Resolve or reject the task's promise based on the result
        if (response.success) {
            task.resolveWithResult({ data: response.data, rollbacks: response.rollbacks });
        } else {
            const error = new PluginTaskError(
                response.error || "Task execution failed (details not provided)",
                response.rollbacks
            );
            task.rejectWithError(error);
        }

        this.logger.info(`Task ${response.id} completed: success=${response.success}`);
    }

    /**
     * Sends rollbacks that no tool execution received back to the plugin.
     *
     * @param connection - The plugin connection that reported them, if known
     * @param rollbacks - The rollbacks of a response whose task is gone
     */
    private returnRollbacks(
        connection: PenpotConnection | undefined,
        rollbacks: ContentRollbackEvent[] | undefined
    ): void {
        if (!connection || !rollbacks || rollbacks.length === 0) {
            return;
        }
        if (connection.socket.readyState !== 1) {
            this.logger.warn("Plugin disconnected; %d rollback(s) of a late response are lost", rollbacks.length);
            return;
        }
        const message: UnclaimedRollbacksMessage = { type: "unclaimed-rollbacks", rollbacks };
        connection.socket.send(JSON.stringify(message));
        this.logger.info("Returned %d rollback(s) of a late response to the plugin", rollbacks.length);
    }

    /**
     * Rejects a still-pending task with the given error, releasing its correlation state.
     *
     * Clears the task's timeout (if armed) and removes the task from the pending-task
     * index before rejecting its promise. Safe to call for a task that has already been
     * settled (e.g. by a response or a timeout), in which case nothing happens.
     *
     * @param taskId - The ID of the task to reject
     * @param error - The error with which to reject the task
     * @returns Whether the task was still pending and has been rejected
     */
    private rejectPendingTask(taskId: string, error: Error): boolean {
        const pendingTask = this.pendingTasks.get(taskId);
        if (!pendingTask) {
            return false;
        }

        const timeoutHandle = this.taskTimeouts.get(taskId);
        if (timeoutHandle) {
            clearTimeout(timeoutHandle);
            this.taskTimeouts.delete(taskId);
        }
        this.pendingTasks.delete(taskId);
        this.taskConnections.delete(taskId);

        pendingTask.rejectWithError(error);
        this.logger.info(`Task ${taskId} rejected: ${error.message}`);
        return true;
    }

    getUserConnections(userId: string | null): UserPenpotConnections | undefined {
        return userId === null ? this.singleUserConnections : this.userPenpotConnectionsById.get(userId);
    }

    /**
     * Executes a plugin task by sending it to the connected Penpot plugin instance,
     * either directly via WebSocket or indirectly via Redis (depending on the configuration),
     * and awaiting the result.
     * Rollbacks the response reports go to {@link rollbackNotices}.
     *
     * @param task - The plugin task to execute
     * @param sessionId - The target session; when omitted, discovery must yield exactly one session
     * @throws Error if no plugin instances are connected or available
     */
    public async executePluginTask<TResult extends PluginTaskResult<any>>(
        task: PluginTask<any, TResult>,
        sessionId?: string
    ): Promise<TResult> {
        let userId: string | null = null;
        if (this.mcpServer.isMultiUserMode()) {
            const sessionContext = this.mcpServer.getSessionContext();
            if (!sessionContext?.userId) {
                throw new Error("No verified user found in session context. Multi-user mode requires authentication.");
            }
            userId = sessionContext.userId;
        }
        // attach the result handler before dispatch can reject the task
        const resultPromise = task.getResultPromise();
        void this.dispatcher.dispatch(task, userId, sessionId).catch((error) => {
            task.rejectWithError(error instanceof Error ? error : new Error(String(error)));
        });
        try {
            const result = await resultPromise;
            this.rollbackNotices.record(result.rollbacks);
            return result;
        } catch (error) {
            if (error instanceof PluginTaskError) {
                this.rollbackNotices.record(error.rollbacks);
            }
            throw error;
        }
    }

    /**
     * Registers a task for response correlation, sends its request over Redis,
     * and arms a timeout that rejects the task if no response is received.
     *
     * The response (whether arriving over the local WebSocket or over Redis) is later
     * matched by ID in {@link handlePluginTaskResponse}, which settles the task via its
     * `resolveWithResult`/`rejectWithError` methods. The same correlation and timeout
     * handling therefore applies regardless of the transport.
     *
     * When routing via Redis, the task is rejected immediately (rather than timing out)
     * if the published request reached no instance, i.e. if no instance holds a plugin
     * connection for the user's session, or if publishing fails outright.
     *
     * @param task - The task to dispatch
     * @param userId - The ID of the profile that owns the target session
     * @param sessionId - The target Penpot session
     */
    public sendRemoteTask(task: AbstractPluginTask, userId: string, sessionId: string): void {
        const redisBridge = this.redisBridge!;
        this.logger.debug("Dispatching task %s via Redis", task.id);

        // register the task for result correlation, then publish the request via Redis
        this.pendingTasks.set(task.id, task);
        void redisBridge
            .sendTaskRequest(userId, sessionId, task.toRequest(), (response) => this.handlePluginTaskResponse(response))
            .then((receiverCount) => {
                // fail fast when no instance received the request (no connection with matching user token and session ID in any instance)
                if (receiverCount === 0) {
                    this.rejectPendingTask(
                        task.id,
                        new Error(`Penpot session ${JSON.stringify(sessionId)} is not connected for this user.`)
                    );
                }
            })
            .catch((error) => {
                this.rejectPendingTask(task.id, error instanceof Error ? error : new Error(String(error)));
            });

        // on timeout, release the response-channel subscription, since no response
        // will arrive to trigger its self-unsubscribe.
        this.startTaskTimeout(task, () => void redisBridge.unsubscribeFromResponse(task.id));
    }

    /** Sends a task directly to a ready local connection, with execution tracking. */
    public sendLocalTask(task: AbstractPluginTask, connection: PenpotConnection): void {
        const target = connection;
        if (!target.ready || target.socket.readyState !== 1) {
            // WebSocket is not open
            throw new Error(`Plugin instance is disconnected. Task could not be sent.`);
        }

        // the socket can be open while browser-throttled plugin JS cannot run tasks
        assertPluginResponsive(target, Date.now());

        // register the task for result correlation, then send over the socket
        this.pendingTasks.set(task.id, task);
        this.taskConnections.set(task.id, target);
        target.socket.send(JSON.stringify(task.toRequest()));
        this.startTaskTimeout(task);
    }

    /** Arms the shared execution timeout for a locally or remotely dispatched task. */
    private startTaskTimeout(task: AbstractPluginTask<any, any>, onTimeout?: () => void): void {
        // Set up a timeout to reject the task if no response is received
        const timeoutHandle = setTimeout(() => {
            if (
                this.rejectPendingTask(
                    task.id,
                    new Error(`Task ${task.id} timed out after ${this.taskTimeoutSecs} seconds`)
                )
            ) {
                onTimeout?.();
            }
        }, this.taskTimeoutSecs * 1000);

        this.taskTimeouts.set(task.id, timeoutHandle);
        this.logger.info(`Sent task ${task.id}`);
    }

    /**
     * Closes the WebSocket server and all connected client sockets.
     * Also releases task tracking and dispatch subscriptions.
     */
    public async close(): Promise<void> {
        clearInterval(this.revalidationTimer);
        for (const taskId of this.pendingTasks.keys()) {
            this.rejectPendingTask(taskId, new Error("Plugin bridge is shutting down; task outcome may be unknown"));
        }
        for (const socket of this.wsServer.clients) {
            this.removeConnection(socket);
            socket.terminate();
        }
        await this.dispatcher.close();
        return new Promise((resolve) => {
            this.wsServer.close(() => {
                this.logger.info("WebSocket server closed");
                resolve();
            });
        });
    }
}
