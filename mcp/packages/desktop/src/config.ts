/** Native launch configuration. The report token stays in the native process, never in the hosted page. */
export interface DesktopConfig {
    penpotUrl: string;
    webSocketUrl: string;
    openRequestId?: string;
    statusUrl?: string;
    statusToken?: string;
}

/** Validates the local-mode boundary before a socket URL reaches page configuration or CSP. */
export function getWebSocketUrl(value: string): string {
    const url = new URL(value);
    if (
        !["ws:", "wss:"].includes(url.protocol) ||
        !["localhost", "127.0.0.1", "[::1]"].includes(url.hostname) ||
        url.port === "0" ||
        url.pathname !== "/" ||
        url.search ||
        url.hash ||
        url.username ||
        url.password
    ) {
        throw new Error(
            "Local MCP socket must be a loopback WebSocket URL with a valid port and no credentials, path, query or fragment."
        );
    }
    return url.origin;
}

/** Parses the launcher contract; only loopback servers may receive desktop reports. */
export function getConfig(args: string[], env: NodeJS.ProcessEnv): DesktopConfig {
    const option = (name: string) => {
        const index = args.indexOf(name);
        if (index < 0) {
            return undefined;
        }
        if (!args[index + 1] || args[index + 1].startsWith("--")) {
            throw new Error(`Missing value for ${name}`);
        }
        return args[index + 1];
    };
    const url = new URL(option("--penpot-url") ?? env.PENPOT_MCP_DESKTOP_URL ?? "https://design.penpot.app");
    if (!["http:", "https:"].includes(url.protocol) || url.username || url.password) {
        throw new Error("Penpot URL must use HTTP(S) without credentials.");
    }
    const webSocketUrl = getWebSocketUrl(
        option("--mcp-websocket-url") ??
            `ws://${env.PENPOT_MCP_SERVER_HOST === "::1" ? "[::1]" : (env.PENPOT_MCP_SERVER_HOST ?? "localhost")}:${env.PENPOT_MCP_WEBSOCKET_PORT ?? "4402"}`
    );
    url.searchParams.set("mcp", "local");
    url.searchParams.set("mcp-ws", webSocketUrl);
    const statusUrl = option("--status-url");
    const statusToken = option("--status-token");
    if (statusUrl) {
        const target = new URL(statusUrl);
        if (
            target.protocol !== "http:" ||
            !["localhost", "127.0.0.1", "[::1]"].includes(target.hostname) ||
            target.pathname !== "/desktop/status" ||
            target.search ||
            target.hash ||
            target.username ||
            target.password ||
            !statusToken
        ) {
            throw new Error("Status reports require a loopback /desktop/status endpoint and token.");
        }
    }
    const openRequestId = option("--open-request-id");
    if (openRequestId && (!/^[a-zA-Z0-9-]{1,128}$/.test(openRequestId) || !statusUrl)) {
        throw new Error("Tab creation requires a request ID and authenticated status callback.");
    }
    return { penpotUrl: url.href, webSocketUrl, statusUrl, statusToken, openRequestId };
}

/** Validates the structured single-instance handoff, avoiding Chromium argv reordering. */
export function getHandoffConfig(data: unknown): DesktopConfig {
    const value = (data as { config?: DesktopConfig } | null)?.config;
    if (!value || typeof value.penpotUrl !== "string") {
        throw new Error("Missing desktop handoff configuration");
    }
    if (typeof value.webSocketUrl !== "string") {
        throw new Error("Missing desktop WebSocket endpoint");
    }
    const args = ["--penpot-url", value.penpotUrl, "--mcp-websocket-url", value.webSocketUrl];
    if (value.statusUrl !== undefined || value.statusToken !== undefined) {
        if (typeof value.statusUrl !== "string" || typeof value.statusToken !== "string") {
            throw new Error("Invalid desktop callback configuration");
        }
        args.push("--status-url", value.statusUrl, "--status-token", value.statusToken);
    }
    if (value.openRequestId !== undefined) {
        if (typeof value.openRequestId !== "string") {
            throw new Error("Invalid tab request identifier");
        }
        args.push("--open-request-id", value.openRequestId);
    }
    return getConfig(args, {});
}
