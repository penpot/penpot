/** Native-process configuration. Never exposed to the hosted page (in particular the report token). */
export interface DesktopConfig {
    penpotUrl: string;
    statusUrl?: string;
    statusToken?: string;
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
    url.searchParams.set("mcp", "local");
    const statusUrl = option("--status-url");
    const statusToken = option("--status-token");
    if (statusUrl) {
        const target = new URL(statusUrl);
        if (
            target.protocol !== "http:" ||
            target.hostname !== "localhost" ||
            target.pathname !== "/desktop/status" ||
            target.search ||
            target.hash ||
            target.username ||
            target.password ||
            !statusToken
        ) {
            throw new Error("Status reports require a localhost /desktop/status endpoint and token.");
        }
    }
    return { penpotUrl: url.href, statusUrl, statusToken };
}

/** Validates the structured single-instance handoff, avoiding Chromium argv reordering. */
export function getHandoffConfig(data: unknown): DesktopConfig {
    const value = (data as { config?: DesktopConfig } | null)?.config;
    if (!value || typeof value.penpotUrl !== "string") {
        throw new Error("Missing desktop handoff configuration");
    }
    const args = ["--penpot-url", value.penpotUrl];
    if (value.statusUrl !== undefined || value.statusToken !== undefined) {
        if (typeof value.statusUrl !== "string" || typeof value.statusToken !== "string") {
            throw new Error("Invalid desktop callback configuration");
        }
        args.push("--status-url", value.statusUrl, "--status-token", value.statusToken);
    }
    return getConfig(args, {});
}
