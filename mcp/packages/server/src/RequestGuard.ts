import type { IncomingHttpHeaders } from "node:http";
import type { NextFunction, Request, Response } from "express";
import { localhostAllowedHostnames, validateHostHeader, validateOriginHeader } from "@modelcontextprotocol/server";
import { createLogger } from "./logger";

/**
 * Outcome of checking the headers of one request against a {@link RequestGuard}.
 */
export class RequestGuardResult {
    /**
     * @param isAllowed whether the request may proceed
     * @param reason why the request was rejected; empty when it is allowed
     */
    constructor(
        public readonly isAllowed: boolean,
        public readonly reason: string = ""
    ) {}
}

/**
 * Allowlist check of the `Host` and `Origin` headers of requests reaching the MCP server.
 *
 * Any web page the user opens can send requests to servers on the user's machine. The `Host`
 * check stops DNS rebinding, where a page on a foreign domain whose name resolves to the
 * loopback address reaches the server as a same-origin request. The `Origin` check stops
 * pages on foreign sites from sending requests or opening the plugin WebSocket directly.
 * Both headers are compared by hostname only, ignoring the port. A request without an
 * `Origin` header comes from a client other than a browser and passes the `Origin` check.
 *
 * The allowed hostnames come from `PENPOT_MCP_ALLOWED_HOSTS`, where `*` allows any hostname.
 * When it is unset, single-user mode allows only loopback hostnames, in local and remote mode
 * alike, since it has no other barrier. Multi-user mode allows the host of `PENPOT_PUBLIC_URI`, the
 * hosts of `PENPOT_TRUSTED_ORIGINS` (the alternate origins from which Penpot is served), the loopback
 * hostnames and `penpot-mcp`, the name under which the frontend proxy reaches the server; it is a
 * second barrier next to the user tokens, which the server verifies with the backend.
 * A plugin WebSocket in multi-user mode must carry an `Origin` header, which every browser sends.
 */
export class RequestGuard {
    /**
     * Pattern of a valid allowlist entry: a hostname or a bracketed IPv6 address, without scheme or port.
     */
    private static readonly HOSTNAME_PATTERN = /^(?:[a-z0-9_-]+(?:\.[a-z0-9_-]+)*|\[[0-9a-f:.]+\])$/;

    private readonly logger = createLogger("RequestGuard");

    /**
     * Hostname under which the frontend proxy reaches the MCP server in the official deployment.
     */
    private static readonly PROXY_HOSTNAME = "penpot-mcp";

    /**
     * @param allowedHostnames the hostnames allowed in `Host` and `Origin`, or null to allow any
     * @param requiresWebSocketOrigin whether a plugin WebSocket must carry an `Origin` header
     */
    private constructor(
        private readonly allowedHostnames: string[] | null,
        private readonly requiresWebSocketOrigin: boolean = false
    ) {}

    /**
     * Creates the guard configured by `PENPOT_MCP_ALLOWED_HOSTS`.
     *
     * The variable holds a comma-separated list of hostnames, without ports; IPv6 addresses
     * go in brackets (e.g. `[::1]`). The entry `*` allows any hostname, which turns the check off.
     * In multi-user mode, an unset variable allows the host of `PENPOT_PUBLIC_URI`, the hosts of
     * `PENPOT_TRUSTED_ORIGINS`, the loopback hostnames and `penpot-mcp`, and requires an `Origin` on
     * the plugin WebSocket.
     *
     * @param env the environment variables
     * @param isMultiUserMode whether the server runs in multi-user mode
     * @throws Error if an entry is neither `*` nor a hostname, e.g. when it has a scheme or port,
     *   or if `PENPOT_PUBLIC_URI` is set to something other than an absolute HTTP(S) URI in multi-user mode
     */
    public static fromEnvironment(env: Record<string, string | undefined>, isMultiUserMode: boolean): RequestGuard {
        const configured = (env.PENPOT_MCP_ALLOWED_HOSTS ?? "")
            .split(",")
            .map((hostname) => hostname.trim().toLowerCase())
            .filter((hostname) => hostname.length > 0);
        for (const hostname of configured) {
            if (hostname !== "*" && !RequestGuard.HOSTNAME_PATTERN.test(hostname)) {
                throw new Error(
                    `PENPOT_MCP_ALLOWED_HOSTS entry "${hostname}" is not a hostname; ` +
                        "give hostnames without scheme, port or path (e.g. localhost, [::1])"
                );
            }
        }
        if (configured.includes("*")) {
            return RequestGuard.allowingAny();
        }
        if (configured.length > 0) {
            return new RequestGuard(configured, isMultiUserMode);
        }
        if (isMultiUserMode) {
            return new RequestGuard(RequestGuard.multiUserDefaultHostnames(env), true);
        }
        return RequestGuard.allowing(localhostAllowedHostnames());
    }

    /**
     * Lists the hostnames that multi-user mode allows when `PENPOT_MCP_ALLOWED_HOSTS` is unset.
     */
    private static multiUserDefaultHostnames(env: Record<string, string | undefined>): string[] {
        const hostnames = [...localhostAllowedHostnames(), RequestGuard.PROXY_HOSTNAME];
        const publicUri = env.PENPOT_PUBLIC_URI?.trim();
        const add = (hostname: string) => {
            if (!hostnames.includes(hostname)) {
                hostnames.push(hostname);
            }
        };
        if (!publicUri) {
            createLogger("RequestGuard").warn(
                "PENPOT_PUBLIC_URI is not set: only %s are accepted as host and origin; set PENPOT_PUBLIC_URI or PENPOT_MCP_ALLOWED_HOSTS",
                hostnames.join(", ")
            );
        } else {
            let uri: URL;
            try {
                uri = new URL(publicUri);
            } catch {
                throw new Error("PENPOT_PUBLIC_URI must be an absolute HTTP(S) URI");
            }
            if (!["http:", "https:"].includes(uri.protocol)) {
                throw new Error("PENPOT_PUBLIC_URI must be an absolute HTTP(S) URI");
            }
            add(uri.hostname.toLowerCase());
        }
        // Penpot serves the frontend, and so the plugin, from each of these origins as well
        for (const entry of (env.PENPOT_TRUSTED_ORIGINS ?? "").split(/[\s,]+/).filter((entry) => entry.length > 0)) {
            try {
                const origin = new URL(entry);
                if (["http:", "https:"].includes(origin.protocol)) {
                    add(origin.hostname.toLowerCase());
                    continue;
                }
            } catch {
                // reported below
            }
            createLogger("RequestGuard").warn("Ignoring a malformed entry of PENPOT_TRUSTED_ORIGINS");
        }
        return hostnames;
    }

    /**
     * Creates a guard that allows only the given hostnames.
     */
    public static allowing(hostnames: string[]): RequestGuard {
        return new RequestGuard([...hostnames]);
    }

    /**
     * Creates a guard that allows every request.
     */
    public static allowingAny(): RequestGuard {
        return new RequestGuard(null);
    }

    /**
     * Indicates whether the guard allows every request.
     */
    public allowsAny(): boolean {
        return this.allowedHostnames === null;
    }

    /**
     * Describes the allowed hostnames, for logging.
     */
    public describe(): string {
        return this.allowedHostnames === null ? "<any>" : this.allowedHostnames.join(", ");
    }

    /**
     * Checks the `Host` and `Origin` headers of a plugin WebSocket upgrade.
     *
     * Unlike an HTTP request, the upgrade must carry an `Origin` header when the guard requires it,
     * since the plugin runs in a browser, which always sends one.
     */
    public checkWebSocket(headers: IncomingHttpHeaders): RequestGuardResult {
        if (this.requiresWebSocketOrigin && this.allowedHostnames !== null && !headers.origin) {
            return new RequestGuardResult(false, "Origin header is required");
        }
        return this.check(headers);
    }

    /**
     * Checks the `Host` and `Origin` headers of a request.
     */
    public check(headers: IncomingHttpHeaders): RequestGuardResult {
        if (this.allowedHostnames === null) {
            return new RequestGuardResult(true);
        }
        const host = validateHostHeader(headers.host, this.allowedHostnames);
        if (!host.ok) {
            return new RequestGuardResult(false, host.message);
        }
        const origin = validateOriginHeader(headers.origin, this.allowedHostnames);
        if (!origin.ok) {
            return new RequestGuardResult(false, origin.message);
        }
        return new RequestGuardResult(true);
    }

    /**
     * Express middleware that answers a rejected request with HTTP 403.
     */
    public readonly httpMiddleware = (req: Request, res: Response, next: NextFunction): void => {
        const result = this.check(req.headers);
        if (result.isAllowed) {
            next();
            return;
        }
        this.logger.warn("Rejected HTTP request to %s: %s", req.path, result.reason);
        res.status(403).json({
            jsonrpc: "2.0",
            error: { code: -32000, message: `${result.reason}; see PENPOT_MCP_ALLOWED_HOSTS` },
            id: null,
        });
    };
}
