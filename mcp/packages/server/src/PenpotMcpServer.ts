import { createMcpHandler, isLegacyRequest, McpServer, type McpHttpHandler } from "@modelcontextprotocol/server";
import { NodeStreamableHTTPServerTransport, toNodeHandler, toWebRequest } from "@modelcontextprotocol/node";
import type { IncomingMessage, Server as HttpServer, ServerResponse } from "node:http";
import type { Express } from "express";
import { z } from "zod";
import { AsyncLocalStorage } from "async_hooks";
import { ExecuteCodeTool } from "./tools/ExecuteCodeTool";
import { PluginBridge } from "./PluginBridge";
import { RedisBridge } from "./RedisBridge";
import { ConfigurationLoader } from "./ConfigurationLoader";
import { PenpotBackendClient } from "./PenpotBackendClient";
import { SubmitFeedbackTool } from "./tools/SubmitFeedbackTool";
import { createLogger } from "./logger";
import { Tool } from "./Tool";
import { HighLevelOverviewTool } from "./tools/HighLevelOverviewTool";
import { PenpotApiInfoTool } from "./tools/PenpotApiInfoTool";
import { ExportShapeTool } from "./tools/ExportShapeTool";
import { ImportImageTool } from "./tools/ImportImageTool";
import { CljsReplTool } from "./tools/dev/CljsReplTool";
import { ImportPenpotFileTool } from "./tools/dev/ImportPenpotFileTool";
import { CljsCompilerOutputTool } from "./tools/dev/CljsCompilerOutputTool";
import { CljCheckParentheses } from "./tools/dev/CljCheckParentheses";
import { CljTestTool } from "./tools/dev/CljTestTool";
import { CljEvalTool } from "./tools/dev/CljEvalTool";
import { ReadTaigaIssueTool } from "./tools/dev/ReadTaigaIssueTool";
import { NreplClient } from "./NreplClient";
import { ReplServer } from "./ReplServer";
import { ApiDocs } from "./ApiDocs";
import { McpAuthentication } from "./McpAuthentication";
import { RequestGuard } from "./RequestGuard";
import { TokenVerifier } from "./TokenVerifier";

/**
 * Time that in-flight requests get to deliver their replies during shutdown.
 */
const SHUTDOWN_REPLY_GRACE_MS = 2_000;

/**
 * Session context for request-scoped data.
 */
export interface SessionContext {
    /** the user token the request presented, which the backend has verified in multi-user mode */
    userToken?: string;
    /** the ID of the Penpot profile that owns the verified user token; set in multi-user mode only */
    userId?: string;
}

/**
 * Holds information about a registered tool, including its instance, name, and configuration.
 */
class ToolInfo {
    constructor(
        public readonly instance: Tool<any>,
        public readonly name: string,
        public readonly config: { description: string; inputSchema: z.ZodObject<z.ZodRawShape> }
    ) {}
}

/**
 * Indicates whether developer tools may be registered for the current server mode.
 */
export function shouldRegisterDeveloperTools(isDevEnv: boolean, isMultiUserMode: boolean): boolean {
    return isDevEnv && !isMultiUserMode;
}

/**
 * Indicates whether the REPL server may be started for the current server mode.
 *
 * The REPL server never starts in multi-user mode, even when explicitly
 * enabled, mirroring the developer tools policy.
 */
export function shouldStartReplServer(isReplEnabled: boolean, isMultiUserMode: boolean): boolean {
    return isReplEnabled && !isMultiUserMode;
}

export class PenpotMcpServer {
    /**
     * Determines whether the server is running in a Penpot development
     * environment, based on the given environment variables.
     *
     * Returns ``true`` only when ``PENPOT_MCP_DEVENV`` is ``"true"``.
     */
    public static isDevEnvEnabled(env: Record<string, string | undefined>): boolean {
        return env.PENPOT_MCP_DEVENV === "true";
    }

    /**
     * Determines whether the REPL server should be enabled.
     *
     * If ``PENPOT_MCP_REPL_ENABLE`` is set, its value controls the result
     * (``"true"`` enables, any other value disables). When the variable is
     * not set, the result falls back to {@link isDevEnvEnabled}.
     */
    public static isReplEnabled(env: Record<string, string | undefined>): boolean {
        if (env.PENPOT_MCP_REPL_ENABLE !== undefined) {
            return env.PENPOT_MCP_REPL_ENABLE === "true";
        }
        return PenpotMcpServer.isDevEnvEnabled(env);
    }

    /**
     * Returns a short, non-reversible fingerprint of a user token, suitable for
     * correlating log lines without exposing the full credential.
     *
     * Penpot tokens are JWEs in compact serialization (RFC 7516 §7.1) with five
     * dot-separated segments; we use the first 8 chars of the wrapped CEK
     * (segment 1) as a stable per-token identifier. For malformed tokens (e.g.
     * test stubs that aren't real JWEs), we fall back to the first 8 chars of
     * the raw token.
     *
     * @param token - the token to fingerprint, or `undefined`
     * @returns a short fingerprint, or `<none>` if no token was given
     */
    private static tokenFingerprint(token: string | undefined): string {
        if (!token) {
            return "<none>";
        }
        const segments = token.split(".");
        const source = segments.length === 5 ? segments[1] : token;
        return source.slice(0, 8);
    }

    private readonly logger = createLogger("PenpotMcpServer");
    private readonly tools: ToolInfo[];
    public readonly configLoader: ConfigurationLoader;
    private app!: Express;
    private httpServer?: HttpServer;
    private readonly mcpHandler: McpHttpHandler;
    private readonly authentication: McpAuthentication;
    private readonly backendClient: PenpotBackendClient | null;

    /**
     * Verifier of the user tokens that MCP clients and plugins present; null outside multi-user mode.
     */
    public readonly tokenVerifier: TokenVerifier | null;

    /**
     * Whether the plugin WebSocket accepts a user token in its URL (`PENPOT_MCP_ALLOW_PLUGIN_URL_TOKEN=true`;
     * off by default). The URL ends up in access logs and proxies, and the plugin sends the token in its
     * first message instead; this is for plugins older than that. Multi-user mode only.
     */
    public readonly allowPluginUrlToken: boolean;

    /**
     * Whether MCP clients may send the user token in the URL query string of the MCP endpoint
     * (`?userToken=`; `/mcp/stream` behind the Penpot proxy). On by default for one release while clients and
     * documentation move to the `Authorization: Bearer` header; `PENPOT_MCP_ALLOW_STREAM_URL_TOKEN=false`
     * turns it off. Each use is logged as deprecated. Multi-user mode only.
     */
    public readonly allowStreamUrlToken: boolean;

    /**
     * Check of the `Host` and `Origin` headers of HTTP and plugin WebSocket requests.
     */
    public readonly requestGuard: RequestGuard;

    /**
     * Whether stateless legacy requests receive a single JSON reply instead of an SSE stream
     * (`PENPOT_MCP_JSON_RESPONSE=true`).
     */
    private readonly jsonResponse = process.env.PENPOT_MCP_JSON_RESPONSE === "true";
    private readonly jsonLegacyTransports = new Set<NodeStreamableHTTPServerTransport>();

    /**
     * HTTP requests currently being handled, so that shutdown can let them deliver their replies.
     */
    private readonly inFlightRequests = new Set<Promise<void>>();

    public readonly pluginBridge: PluginBridge;
    private readonly replServer: ReplServer | null;
    private apiDocs: ApiDocs;
    private readonly penpotHighLevelOverview: string;
    private readonly connectionInstructions: string;

    /**
     * Carries the user token through each request and its asynchronous tool execution.
     */
    private readonly sessionContext = new AsyncLocalStorage<SessionContext>();

    public readonly host: string;
    public readonly port: number;
    public readonly webSocketPort: number;
    public readonly replHost: string;
    public readonly replPort: number;

    /**
     * Optional Redis bridge for multi-instance task routing; present only when running
     * in multi-user mode with a configured Redis URI.
     */
    private readonly redisBridge?: RedisBridge;

    /**
     * Tenant identifier, read from the `PENPOT_TENANT` environment variable.
     *
     * Used to qualify Redis channel names so that multiple environments sharing a
     * Redis instance do not interfere with each other. Defaults to `"default"`,
     * matching the backend default.
     */
    private readonly tenant: string;

    /**
     * Maximum size of a JSON request body, read from the `PENPOT_MCP_MAX_BODY_SIZE` environment variable.
     *
     * Accepts any value supported by Express' `json` body parser (e.g. `"10mb"`). Defaults to `"10mb"`,
     * since tool calls such as `execute_code` can carry large payloads.
     */
    private readonly maxBodySize: string;

    /**
     * @param isMultiUser whether to run in multi-user mode, which verifies user tokens with the backend
     * @param tokenVerifier the verifier of user tokens, replacing the one for `PENPOT_MCP_BACKEND_URI` (for tests)
     * @throws Error in multi-user mode if neither `PENPOT_MCP_BACKEND_URI` nor a verifier is given
     */
    constructor(
        private isMultiUser: boolean = false,
        tokenVerifier?: TokenVerifier
    ) {
        const backendUri = process.env.PENPOT_MCP_BACKEND_URI?.trim();
        this.backendClient = backendUri ? new PenpotBackendClient(backendUri) : null;
        if (isMultiUser && !tokenVerifier && !this.backendClient) {
            throw new Error(
                "PENPOT_MCP_BACKEND_URI is required in multi-user mode: " +
                    "the server verifies every user token with the Penpot backend"
            );
        }
        this.tokenVerifier = isMultiUser ? (tokenVerifier ?? new TokenVerifier(this.backendClient!)) : null;
        this.allowPluginUrlToken = isMultiUser && process.env.PENPOT_MCP_ALLOW_PLUGIN_URL_TOKEN === "true";
        this.allowStreamUrlToken = isMultiUser && process.env.PENPOT_MCP_ALLOW_STREAM_URL_TOKEN !== "false";
        this.authentication = new McpAuthentication(
            process.env.PENPOT_MCP_AUTH_URI,
            isMultiUser,
            this.tokenVerifier,
            this.allowStreamUrlToken
        );
        // read port configuration from environment variables
        this.host = process.env.PENPOT_MCP_SERVER_HOST ?? "localhost";
        this.port = parseInt(process.env.PENPOT_MCP_SERVER_PORT ?? "4401", 10);
        this.webSocketPort = parseInt(process.env.PENPOT_MCP_WEBSOCKET_PORT ?? "4402", 10);
        this.replHost = process.env.PENPOT_MCP_REPL_HOST ?? "localhost";
        this.replPort = parseInt(process.env.PENPOT_MCP_REPL_PORT ?? "4403", 10);
        this.tenant = process.env.PENPOT_TENANT ?? "default";
        this.maxBodySize = process.env.PENPOT_MCP_MAX_BODY_SIZE ?? "10mb";
        const toolTimeoutSecs = parseInt(process.env.PENPOT_MCP_TOOL_TIMEOUT_S ?? "120", 10);

        this.requestGuard = RequestGuard.fromEnvironment(process.env, this.isMultiUserMode());

        this.configLoader = new ConfigurationLoader(process.cwd());
        this.apiDocs = new ApiDocs();

        // prepare instructions
        let instructions = this.configLoader.getInitialInstructions();
        instructions = instructions.replace("$api_types", this.apiDocs.getTypeNames().join(", "));
        this.penpotHighLevelOverview = instructions;
        this.connectionInstructions = this.configLoader.getBaseInstructions();

        this.tools = this.initTools();
        this.mcpHandler = createMcpHandler(() => this.createMcpServer(), {
            responseMode: this.jsonResponse ? "json" : "auto",
        });

        // Enable multi-instance task routing when running in multi-user mode with a
        // configured Redis URI. Without it, the server operates in single-instance mode,
        // requiring the plugin and the MCP client to connect to the same instance.
        const redisUri = process.env.PENPOT_MCP_REDIS_URI;
        if (this.isMultiUser && redisUri) {
            this.redisBridge = new RedisBridge(redisUri, this.tenant);
        }

        this.pluginBridge = new PluginBridge(this, this.webSocketPort, toolTimeoutSecs, this.redisBridge);

        if (shouldStartReplServer(PenpotMcpServer.isReplEnabled(process.env), this.isMultiUserMode())) {
            this.replServer = new ReplServer(this.pluginBridge, this.requestGuard, this.replPort, this.replHost);
        } else {
            this.replServer = null;
        }
    }

    /**
     * Indicates whether the server is running in multi-user mode,
     * where user tokens are required for authentication.
     */
    public isMultiUserMode(): boolean {
        return this.isMultiUser;
    }

    /**
     * Indicates whether the server is running in remote mode.
     *
     * In remote mode, the server is not assumed to be accessed only by a local user on the same machine,
     * with corresponding limitations being enforced.
     * Remote mode can be explicitly enabled by setting the environment variable PENPOT_MCP_REMOTE_MODE
     * to "true". Enabling multi-user mode forces remote mode, regardless of the value of the environment
     * variable.
     */
    public isRemoteMode(): boolean {
        const isRemoteModeRequested: boolean = process.env.PENPOT_MCP_REMOTE_MODE === "true";
        return this.isMultiUserMode() || isRemoteModeRequested;
    }

    /**
     * Indicates whether file system access is enabled for MCP tools.
     * Access is enabled only in local mode, where the file system is assumed
     * to belong to the user running the server locally.
     */
    public isFileSystemAccessEnabled(): boolean {
        return !this.isRemoteMode();
    }

    /**
     * Indicates whether the server is running in a Penpot development environment.
     *
     * When enabled (by setting the environment variable PENPOT_MCP_DEVENV to "true"),
     * additional developer tools such as ClojureScript expression evaluation are exposed.
     */
    public isDevEnv(): boolean {
        return PenpotMcpServer.isDevEnvEnabled(process.env);
    }

    /**
     * Indicates whether the REPL server was created.
     *
     * The REPL server is created when {@link isReplEnabled} returns true and
     * the server is not running in multi-user mode, which means either
     * ``PENPOT_MCP_REPL_ENABLE=true`` or, when that variable is unset,
     * ``PENPOT_MCP_DEVENV=true``, in single-user mode.
     */
    public hasReplServer(): boolean {
        return this.replServer !== null;
    }

    /**
     * Retrieves the high-level overview instructions explaining core Penpot usage.
     */
    public getHighLevelOverviewInstructions(): string {
        return this.penpotHighLevelOverview;
    }

    /**
     * Retrieves the current session context.
     *
     * @returns The session context for the current request, or undefined if not in a request context
     */
    public getSessionContext(): SessionContext | undefined {
        return this.sessionContext.getStore();
    }

    private initTools(): ToolInfo[] {
        const toolInstances: Tool<any>[] = [
            new ExecuteCodeTool(this),
            new HighLevelOverviewTool(this),
            new PenpotApiInfoTool(this, this.apiDocs),
            new ExportShapeTool(this),
        ];
        if (this.isFileSystemAccessEnabled()) {
            toolInstances.push(new ImportImageTool(this));
        }
        if (this.backendClient) {
            toolInstances.push(new SubmitFeedbackTool(this, this.backendClient));
        }
        if (shouldRegisterDeveloperTools(this.isDevEnv(), this.isMultiUserMode())) {
            const nreplClient = new NreplClient();
            toolInstances.push(new CljsReplTool(this, nreplClient));
            toolInstances.push(new ImportPenpotFileTool(this, nreplClient));
            toolInstances.push(new CljsCompilerOutputTool(this, nreplClient));
            toolInstances.push(new CljCheckParentheses(this));
            toolInstances.push(new CljTestTool(this));
            toolInstances.push(new CljEvalTool(this));
            toolInstances.push(new ReadTaigaIssueTool(this));
        }

        return toolInstances.map((instance) => {
            this.logger.info(`Registering tool: ${instance.getToolName()}`);
            return new ToolInfo(instance, instance.getToolName(), {
                description: instance.getToolDescription(),
                inputSchema: z.object(instance.getInputSchema()),
            });
        });
    }

    /**
     * Creates a fresh {@link McpServer} instance with all tools registered.
     */
    private createMcpServer(): McpServer {
        const server = new McpServer(
            { name: "penpot", version: "1.0.0" },
            { instructions: this.connectionInstructions }
        );

        for (const tool of this.tools) {
            server.registerTool(tool.name, tool.config, async (args) => tool.instance.execute(args));
        }

        return server;
    }

    /**
     * Handles a stateless legacy request with a dedicated transport that replies with a single JSON body.
     */
    private async handleJsonLegacyRequest(
        req: IncomingMessage & { body?: unknown },
        res: ServerResponse
    ): Promise<void> {
        const transport = new NodeStreamableHTTPServerTransport({
            sessionIdGenerator: undefined,
            enableJsonResponse: true,
        });
        const server = this.createMcpServer();
        this.jsonLegacyTransports.add(transport);
        try {
            await server.connect(transport);
            await transport.handleRequest(req, res, req.body);
        } finally {
            this.jsonLegacyTransports.delete(transport);
            await server.close();
        }
    }

    private setupHttpEndpoints(): void {
        const handleMcpRequest = toNodeHandler(this.mcpHandler);
        this.app.all("/mcp", async (req, res) => {
            const extracted = this.authentication.authenticate(req, res);
            if (extracted.isRejected) {
                return;
            }
            const authResult = await this.authentication.verify(extracted, res);
            if (authResult.isRejected) {
                return;
            }
            this.logger.info(
                `Received MCP request: method=${req.body?.method ?? "<none>"}; userTokenFp=${PenpotMcpServer.tokenFingerprint(authResult.userToken)}`
            );
            const context: SessionContext = { userToken: authResult.userToken, userId: authResult.userId };
            const request = this.sessionContext.run(context, async () => {
                // keep upstream's stateless legacy protocol, opting in only to JSON replies for POST;
                // other methods fall through so the default handler rejects them
                if (
                    this.jsonResponse &&
                    req.method === "POST" &&
                    (await isLegacyRequest(await toWebRequest(req, req.body), req.body))
                ) {
                    await this.handleJsonLegacyRequest(req, res);
                    return;
                }
                await handleMcpRequest(req, res, req.body);
            });
            this.inFlightRequests.add(request);
            try {
                await request;
            } finally {
                this.inFlightRequests.delete(request);
            }
        });
    }

    async start(): Promise<void> {
        const { default: express } = await import("express");
        this.app = express();
        this.app.use(this.requestGuard.httpMiddleware);
        this.app.use(express.json({ limit: this.maxBodySize }));

        this.setupHttpEndpoints();

        return new Promise((resolve, reject) => {
            this.httpServer = this.app.listen(this.port, this.host, async () => {
                this.logger.info(`Multi-user mode: ${this.isMultiUserMode()}`);
                this.logger.info(`OAuth enabled: ${this.authentication.isOAuthEnabled}`);
                this.logger.info(
                    `Multi-instance mode with Redis-backed transport: ${this.redisBridge ? "true" : "false"}`
                );
                this.logger.info(`Remote mode: ${this.isRemoteMode()}`);
                this.logger.info(`DevEnv mode: ${this.isDevEnv()}`);
                this.logger.info(`Allowed hosts and origins: ${this.requestGuard.describe()}`);
                if (this.isMultiUserMode() && this.allowStreamUrlToken) {
                    this.logger.warn(
                        "DEPRECATED: MCP clients may still send the user token in the URL (?userToken=), where " +
                            "access logs, browser history and proxies record it. Configure clients to send " +
                            "'Authorization: Bearer <token>'; set PENPOT_MCP_ALLOW_STREAM_URL_TOKEN=false to refuse the URL form."
                    );
                }
                if (this.allowPluginUrlToken) {
                    this.logger.warn(
                        "PENPOT_MCP_ALLOW_PLUGIN_URL_TOKEN is enabled: plugins may send the user token in the " +
                            "WebSocket URL, where access logs and proxies record it"
                    );
                }
                if (this.requestGuard.allowsAny() && !this.isMultiUserMode()) {
                    this.logger.warn(
                        "Host and Origin check is off and no user token is required: " +
                            "any web page opened in a browser that reaches this server can drive it"
                    );
                }
                this.logger.info(`Modern Streamable HTTP endpoint: http://${this.host}:${this.port}/mcp`);
                this.logger.info(`WebSocket server URL: ws://${this.host}:${this.webSocketPort}`);

                // start the REPL server when enabled
                if (this.replServer) {
                    await this.replServer.start();
                } else if (this.isMultiUserMode()) {
                    this.logger.info("REPL server disabled in multi-user mode (never started with --multi-user)");
                } else {
                    this.logger.info(
                        "REPL server disabled (set PENPOT_MCP_REPL_ENABLE=true or PENPOT_MCP_DEVENV=true to enable)"
                    );
                }

                resolve();
            });
            this.httpServer.once("error", reject);
        });
    }

    /**
     * Stops the MCP server and associated services.
     *
     * Gracefully shuts down the REPL server and other components.
     */
    public async stop(): Promise<void> {
        this.logger.info("Stopping Penpot MCP Server...");
        const httpClosed = this.httpServer
            ? new Promise<void>((resolve, reject) => {
                  this.httpServer!.close((error) => (error ? reject(error) : resolve()));
              })
            : Promise.resolve();
        // reject pending plugin tasks first, so that their requests can still report the unknown outcome
        await this.pluginBridge.close();
        await this.awaitInFlightRequests(SHUTDOWN_REPLY_GRACE_MS);
        // open SSE streams and requests exceeding the grace period would otherwise keep the server alive
        this.httpServer?.closeAllConnections();
        await Promise.all([...this.jsonLegacyTransports].map((transport) => transport.close()));
        await this.mcpHandler.close();
        await httpClosed;
        await this.redisBridge?.close();
        if (this.replServer) {
            await this.replServer.stop();
        }
        this.logger.info("Penpot MCP Server stopped");
    }

    /**
     * Waits until all in-flight HTTP requests have been handled or the given time has elapsed.
     */
    private async awaitInFlightRequests(timeoutMs: number): Promise<void> {
        if (this.inFlightRequests.size === 0) {
            return;
        }
        let timer: NodeJS.Timeout | undefined;
        const timeout = new Promise<void>((resolve) => {
            timer = setTimeout(resolve, timeoutMs);
        });
        await Promise.race([Promise.allSettled([...this.inFlightRequests]), timeout]);
        clearTimeout(timer);
    }
}
