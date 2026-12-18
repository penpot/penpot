import type { Request, Response } from "express";
import { InvalidTokenError } from "./PenpotBackendClient";
import { createLogger } from "./logger";
import type { TokenVerifier } from "./TokenVerifier";

/**
 * Pattern of a valid user token: the characters of a Penpot token, which is a compact JWE.
 */
export const USER_TOKEN_PATTERN = /^[A-Za-z0-9\-._~+/]+=*$/;

/**
 * Maximum length of a user token, far above the length of any token Penpot issues.
 */
export const USER_TOKEN_MAX_LENGTH = 4096;

/**
 * Result of processing credentials from an MCP HTTP request.
 */
export class McpAuthenticationResult {
    /**
     * @param userToken the extracted user token, if present
     * @param isRejected whether the request was rejected and its HTTP error response sent
     * @param userId the ID of the Penpot profile that owns the token, once the backend has verified it
     */
    constructor(
        public readonly userToken: string | undefined,
        public readonly isRejected: boolean = false,
        public readonly userId?: string
    ) {}
}

/**
 * How often, in ms, the use of a token in the URL is logged as deprecated.
 */
const URL_TOKEN_WARNING_INTERVAL_MS = 60_000;

/**
 * The `error_description` of each way in which a request is rejected with HTTP 401.
 *
 * They contain no quotes, since they are also sent in the `WWW-Authenticate` header.
 */
const DESCRIPTIONS = {
    unauthorized: "Authentication is required: send the Penpot MCP user token as an Authorization: Bearer header",
    malformedHeader:
        "The Authorization header must be a single Bearer header that holds the Penpot MCP user token and nothing else",
    malformedUrlToken: "The userToken in the URL is not a valid Penpot MCP user token",
    urlTokenRefused:
        "A userToken in the URL is not accepted by this server: send the token as an Authorization: Bearer header",
    rejectedToken:
        "The Penpot backend does not accept this user token: it is unknown, expired or revoked. " +
        "Generate a new MCP key in Account, Integrations and update the client configuration",
} as const;

/**
 * HTTP credential extraction, token verification and optional OAuth discovery for MCP clients.
 *
 * In multi-user mode, a token is verified with the Penpot backend, and the profile it belongs to,
 * rather than the token itself, matches requests to Penpot connections.
 */
export class McpAuthentication {
    public readonly isOAuthEnabled: boolean;
    private readonly resourceMetadataUri?: string;
    private readonly logger = createLogger("McpAuthentication");
    private readonly multiUser: boolean;
    private lastUrlTokenWarning = -Infinity;
    private urlTokenUses = 0;

    /**
     * Creates a new MCP authentication handler.
     *
     * @param authUri the authentication URI from PENPOT_MCP_AUTH_URI, or undefined/empty to disable OAuth
     * @param multiUser whether the server is running in multi-user mode
     * @param tokenVerifier the verifier of user tokens; required in multi-user mode, unused otherwise
     * @param allowUrlToken whether a token in the `userToken` query parameter is accepted in multi-user mode;
     *   its use is deprecated and logged, since URLs end up in access logs, browser history and proxies
     * @param now the clock, in ms since epoch
     */
    constructor(
        authUri: string | undefined,
        multiUser: boolean,
        private readonly tokenVerifier: TokenVerifier | null = null,
        private readonly allowUrlToken: boolean = false,
        private readonly now: () => number = Date.now
    ) {
        if (multiUser && !tokenVerifier) {
            throw new Error("Multi-user mode requires a token verifier");
        }
        this.multiUser = multiUser;
        if (!authUri?.trim()) {
            this.isOAuthEnabled = false;
        } else {
            if (!multiUser) {
                throw new Error("PENPOT_MCP_AUTH_URI (which enables OAuth) requires multi-user mode");
            }

            // validate the authentication URI
            let uri: URL;
            try {
                uri = new URL(authUri);
            } catch {
                throw new Error("PENPOT_MCP_AUTH_URI must be an absolute HTTP(S) URL");
            }
            const loopback = ["localhost", "127.0.0.1", "[::1]"].includes(uri.hostname);
            if (
                (uri.protocol !== "https:" && !(uri.protocol === "http:" && loopback)) ||
                uri.username ||
                uri.password ||
                uri.search ||
                uri.hash
            ) {
                throw new Error(
                    "PENPOT_MCP_AUTH_URI must use HTTPS (HTTP is allowed on loopback) without credentials, query, or fragment"
                );
            }

            this.resourceMetadataUri = uri.href.replace(/\/$/, "") + "/resource";
            this.isOAuthEnabled = true;
        }
    }

    /**
     * Extracts credentials.
     * If credentials are absent while OAuth is enabled, sends an authentication error.
     */
    public authenticate(req: Request, res: Response): McpAuthenticationResult {
        let userToken: string | undefined;

        // check for a Bearer token in the Authorization header
        const header = req.headers.authorization;
        if (header !== undefined) {
            const headerCount = req.rawHeaders.filter(
                (_, i) => i % 2 === 0 && req.rawHeaders[i].toLowerCase() === "authorization"
            ).length;
            const match = /^Bearer +([A-Za-z0-9\-._~+/]+=*)$/i.exec(header);
            if (headerCount !== 1 || !match || match[1].length > USER_TOKEN_MAX_LENGTH) {
                this.rejectOAuth(res, "invalid_token", DESCRIPTIONS.malformedHeader);
                return new McpAuthenticationResult(undefined, true);
            }
            userToken = match[1];
        }
        // check for a userToken query parameter
        else if (req.query.userToken !== undefined) {
            const value = req.query.userToken;
            if (typeof value !== "string" || value.length > USER_TOKEN_MAX_LENGTH || !USER_TOKEN_PATTERN.test(value)) {
                this.rejectOAuth(res, "invalid_token", DESCRIPTIONS.malformedUrlToken);
                return new McpAuthenticationResult(undefined, true);
            }
            // a URL ends up in access logs, browser history and proxies
            if (this.multiUser) {
                if (!this.allowUrlToken) {
                    this.logger.warn(
                        "Rejected a user token in the URL; send it as 'Authorization: Bearer <token>' " +
                            "(PENPOT_MCP_ALLOW_STREAM_URL_TOKEN=false)"
                    );
                    this.rejectOAuth(res, "invalid_token", DESCRIPTIONS.urlTokenRefused);
                    return new McpAuthenticationResult(undefined, true);
                }
                this.warnAboutUrlToken(res);
            }
            userToken = value;
        }

        // NOTE: This method only extracts the token. In multi-user mode, verify() asks the backend
        // whether it is genuine before any request is served; see TokenVerifier.

        if (this.isOAuthEnabled && !userToken) {
            this.rejectOAuth(res, undefined, DESCRIPTIONS.unauthorized);
            return new McpAuthenticationResult(undefined, true);
        } else {
            return new McpAuthenticationResult(userToken);
        }
    }

    /**
     * Verifies the token of an authenticated request with the Penpot backend (multi-user mode only).
     *
     * A token the backend rejects is answered with HTTP 401, and an unreachable backend with HTTP 503.
     * A request without a token is returned as it is, since it can reach no user's Penpot session.
     *
     * @param result the result of {@link authenticate}
     * @param res the response to send the error to
     * @returns the result, with the ID of the token's owner added, or a rejected result
     */
    public async verify(result: McpAuthenticationResult, res: Response): Promise<McpAuthenticationResult> {
        if (!this.tokenVerifier || !result.userToken) {
            return result;
        }
        try {
            const userId = await this.tokenVerifier.verify(result.userToken);
            return new McpAuthenticationResult(result.userToken, false, userId);
        } catch (error) {
            if (error instanceof InvalidTokenError) {
                this.rejectOAuth(res, "invalid_token", DESCRIPTIONS.rejectedToken);
            } else {
                this.logger.error(error, "Could not verify the user token");
                res.setHeader("Cache-Control", "no-store");
                res.status(503).json({
                    error: "token_verification_unavailable",
                    error_description: "The Penpot backend could not be asked about the user token; retry later",
                });
            }
            return new McpAuthenticationResult(undefined, true);
        }
    }

    /**
     * Tells the client, and the log, that a token in the URL is deprecated. The log line carries no token
     * and appears at most once per {@link URL_TOKEN_WARNING_INTERVAL_MS}.
     */
    private warnAboutUrlToken(res: Response): void {
        res.setHeader(
            "Warning",
            '299 - "A userToken in the URL is deprecated; send the token as an Authorization: Bearer header"'
        );
        this.urlTokenUses++;
        const now = this.now();
        if (now - this.lastUrlTokenWarning >= URL_TOKEN_WARNING_INTERVAL_MS) {
            this.logger.warn(
                "DEPRECATED: %d request(s) sent the user token in the URL (?userToken=); this will stop being accepted. Configure the MCP client to send 'Authorization: Bearer <token>'",
                this.urlTokenUses
            );
            this.lastUrlTokenWarning = now;
            this.urlTokenUses = 0;
        }
    }

    private rejectOAuth(res: Response, error: "invalid_token" | undefined, description: string): void {
        const params: string[] = [];
        if (this.resourceMetadataUri) {
            params.push(`resource_metadata="${this.resourceMetadataUri}"`, 'scope="mcp"');
        }
        if (error) params.push(`error="${error}"`);
        params.push(`error_description="${description}"`);
        const challenge = `Bearer ${params.join(", ")}`;
        res.setHeader("WWW-Authenticate", challenge);
        res.setHeader("Cache-Control", "no-store");
        res.status(401).json({ error: error ?? "unauthorized", error_description: description });
    }
}
