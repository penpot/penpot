import { createLogger } from "./logger";

/** A plain-text MCP feedback report. */
export interface Feedback {
    subject: string;
    feedback: string;
}

/** Backend operations available to MCP tools. */
export interface PenpotBackend {
    submitFeedback(userToken: string, feedback: Feedback): Promise<void>;
}

/** Authority that tells which Penpot profile owns an MCP user token. */
export interface McpTokenAuthority {
    /**
     * Verifies an MCP user token with the backend.
     *
     * @param userToken the token to verify
     * @returns the ID of the profile that owns the token
     * @throws InvalidTokenError if the backend does not accept the token
     * @throws TokenVerificationUnavailableError if the backend could not decide
     */
    verifyMcpToken(userToken: string): Promise<string>;
}

/** Error thrown when the backend does not accept a token, e.g. because it is unknown, revoked or expired. */
export class InvalidTokenError extends Error {
    constructor() {
        super("The Penpot backend does not accept this user token.");
        this.name = "InvalidTokenError";
    }
}

/** Error thrown when the backend could not decide whether a token is valid. */
export class TokenVerificationUnavailableError extends Error {
    constructor(message = "The Penpot backend could not verify the user token.") {
        super(message);
        this.name = "TokenVerificationUnavailableError";
    }
}

/** Client for the configured Penpot instance's backend services. */
export class PenpotBackendClient implements PenpotBackend, McpTokenAuthority {
    private static readonly DEFAULT_TIMEOUT_MS = 10_000;
    private static readonly MAX_BODY_BYTES = 4096;
    /** error codes of the 403 answers that mean the token cannot be used */
    private static readonly REFUSAL_CODES_403 = ["token-auth-required", "profile-blocked", "profile-not-active"];
    private static readonly UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

    private readonly logger = createLogger("PenpotBackendClient");
    private readonly baseUri: URL;

    /**
     * @param baseUri the base URI of the Penpot instance
     * @param timeoutMs the time, in ms, that a backend request may take
     */
    constructor(
        baseUri: string,
        private readonly timeoutMs: number = PenpotBackendClient.DEFAULT_TIMEOUT_MS
    ) {
        try {
            this.baseUri = new URL(baseUri);
        } catch {
            throw new Error("PENPOT_MCP_BACKEND_URI must be an absolute HTTP(S) instance URI.");
        }
        if (
            !["http:", "https:"].includes(this.baseUri.protocol) ||
            this.baseUri.username ||
            this.baseUri.password ||
            this.baseUri.search ||
            this.baseUri.hash
        ) {
            throw new Error(
                "PENPOT_MCP_BACKEND_URI must be an HTTP(S) instance URI without credentials, query or fragment."
            );
        }
        if (!this.baseUri.pathname.endsWith("/")) this.baseUri.pathname += "/";
    }

    public async submitFeedback(userToken: string, feedback: Feedback): Promise<void> {
        await this.callRpc("send-mcp-feedback", userToken, feedback);
    }

    public async verifyMcpToken(userToken: string): Promise<string> {
        let response: Response;
        let body: string;
        try {
            response = await fetch(new URL("api/main/methods/verify-mcp-token", this.baseUri), {
                method: "POST",
                headers: {
                    Authorization: `Token ${userToken}`,
                    "X-Client": "penpot-mcp",
                    "Content-Type": "application/json",
                    Accept: "application/json",
                },
                body: "{}",
                redirect: "manual",
                signal: AbortSignal.timeout(this.timeoutMs),
            });
            // an error body is read only for the error code, never logged or passed on, since it may contain private data
            body = await PenpotBackendClient.readBounded(response);
        } catch (error) {
            this.logger.error(error, "Penpot token verification request failed");
            throw new TokenVerificationUnavailableError();
        }

        if (response.ok) {
            let profileId: unknown;
            try {
                profileId = JSON.parse(body)?.id;
            } catch {
                // handled below
            }
            if (typeof profileId !== "string" || !PenpotBackendClient.UUID_PATTERN.test(profileId)) {
                throw new TokenVerificationUnavailableError("The Penpot backend sent an unreadable profile.");
            }
            return profileId.toLowerCase();
        }

        // Only a refusal that the backend itself gives for a token counts as an invalid token:
        // - 401: no valid token was presented (unknown, forged, revoked or expired)
        // - 403: the token is not an MCP token, or its profile is blocked or not active
        // - 404 `object-not-found`: the profile was deleted
        // Anything else, in particular the 404 without a code that a backend without this method answers,
        // says nothing about the token and must not be reported to the user as a bad key.
        const code = PenpotBackendClient.errorCode(body);
        if (
            response.status === 401 ||
            (response.status === 403 && code !== undefined && PenpotBackendClient.REFUSAL_CODES_403.includes(code)) ||
            (response.status === 404 && code === "object-not-found")
        ) {
            throw new InvalidTokenError();
        }
        if (response.status === 404 || response.status === 405) {
            this.logger.error(
                "The Penpot backend at %s answered HTTP %d to verify-mcp-token without refusing a token: it probably lacks the method; upgrade the backend to the version of the MCP server",
                this.baseUri.origin,
                response.status
            );
            throw new TokenVerificationUnavailableError(
                `The Penpot backend does not offer verify-mcp-token (HTTP ${response.status}); upgrade the backend.`
            );
        }
        throw new TokenVerificationUnavailableError(
            `The Penpot backend could not verify the user token (HTTP ${response.status}).`
        );
    }

    /** Reads at most {@link MAX_BODY_BYTES} bytes of a response body and discards the rest. */
    private static async readBounded(response: Response): Promise<string> {
        const reader = response.body?.getReader();
        if (!reader) {
            return "";
        }
        const decoder = new TextDecoder();
        let text = "";
        let bytes = 0;
        try {
            while (bytes < PenpotBackendClient.MAX_BODY_BYTES) {
                const { done, value } = await reader.read();
                if (done) {
                    break;
                }
                bytes += value.length;
                text += decoder.decode(value, { stream: true });
            }
        } finally {
            await reader.cancel().catch(() => undefined);
        }
        return text;
    }

    /** Extracts the `code` of a backend error body, or undefined if it has none. */
    private static errorCode(body: string): string | undefined {
        try {
            const code = JSON.parse(body)?.code;
            return typeof code === "string" ? code : undefined;
        } catch {
            return undefined;
        }
    }

    /** Calls a backend RPC method whose result body is not needed. */
    private async callRpc(methodName: string, userToken: string, params: object): Promise<void> {
        let response: Response;
        try {
            response = await fetch(new URL(`api/main/methods/${encodeURIComponent(methodName)}`, this.baseUri), {
                method: "POST",
                headers: {
                    Authorization: `Token ${userToken}`,
                    "X-Client": "penpot-mcp",
                    "Content-Type": "application/json",
                    Accept: "application/json",
                },
                body: JSON.stringify(params),
                redirect: "manual",
                signal: AbortSignal.timeout(this.timeoutMs),
            });
            // discard backend diagnostics, which may contain private data
            await response.body?.cancel();
        } catch (error) {
            this.logger.error(error, "Penpot RPC request failed");
            throw new Error("The backend operation could not be confirmed. Do not retry automatically.");
        }

        if (response.ok) return;

        switch (response.status) {
            case 401:
                throw new Error(
                    "The backend did not accept the MCP user token. It may be outdated, " +
                        "or the Penpot instance may not have access tokens enabled."
                );
            case 403:
                throw new Error("The MCP user token is not authorized for this backend operation.");
            case 400:
                throw new Error("The backend rejected the request parameters or the operation is disabled.");
            case 429:
                throw new Error("The backend request limit has been reached. Do not retry automatically.");
            default:
                throw new Error(
                    `The backend operation could not be confirmed (HTTP ${response.status}). Do not retry automatically.`
                );
        }
    }
}
