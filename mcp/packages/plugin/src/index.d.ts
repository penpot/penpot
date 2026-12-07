interface McpOptions {
    getToken(): string | undefined;
    /** Hosted-mode limits are independent of whether the plugin is bundled. */
    isRemote?(): boolean;
    getServerUrl(): string;
    isConnectionRequested(): boolean;
    setMcpStatus(status: string, sessionId?: string);
    on(eventType: "disconnect" | "connect", cb: () => void);
}

declare global {
    const mcp: undefined | McpOptions;
}

export {};
