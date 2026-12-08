import type { PenpotHostStatus } from "@penpot/mcp-common";

/** Adds only the configured socket to connect-src, preserving other resource restrictions. */
export function allowLocalSocket(policy: string, webSocketUrl: string): string {
    return policy
        .split(",")
        .map((part) => {
            const directives = part
                .split(";")
                .map((value) => value.trim())
                .filter(Boolean);
            const index = directives.findIndex((value) => /^connect-src(?:\s|$)/i.test(value));
            const inherited = directives.find((value) => /^default-src(?:\s|$)/i.test(value));
            const directive =
                index < 0 ? (inherited?.replace(/^default-src/i, "connect-src") ?? "connect-src *") : directives[index];
            const allowed = directive.replace(/(?:^|\s)'none'(?=\s|$)/g, "") + " " + webSocketUrl;
            if (index < 0) {
                directives.push(allowed);
            } else {
                directives[index] = allowed;
            }
            // An HTTP loopback socket cannot answer a forced TLS upgrade.
            return directives.filter((value) => !/^upgrade-insecure-requests$/i.test(value)).join("; ");
        })
        .join(", ");
}

/** Accept only the public status projection; page-controlled messages must not become native capabilities. */
export function getHostStatus(value: unknown): PenpotHostStatus | null {
    if (!value || typeof value !== "object") {
        return null;
    }
    const v = value as PenpotHostStatus;
    const nullableString = (item: unknown) => item === null || typeof item === "string";
    if (
        v.version !== 1 ||
        !["checking", "login-required", "authenticated"].includes(v.authentication) ||
        !["ready", "error"].includes(v.application) ||
        !v.mcp ||
        !v.workspace ||
        typeof v.mcp.status !== "string" ||
        !nullableString(v.mcp.sessionId) ||
        !["none", "loading", "ready"].includes(v.workspace.status) ||
        !nullableString(v.workspace.fileId) ||
        !nullableString(v.workspace.fileName)
    ) {
        return null;
    }
    return {
        version: 1,
        authentication: v.authentication,
        application: v.application,
        mcp: { status: v.mcp.status, sessionId: v.mcp.sessionId },
        workspace: { status: v.workspace.status, fileId: v.workspace.fileId, fileName: v.workspace.fileName },
    };
}
