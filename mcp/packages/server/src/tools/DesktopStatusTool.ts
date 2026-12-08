import { EmptyToolArgs, Tool } from "../Tool";
import { TextResponse, type ToolResponse } from "../ToolResponse";
import type { PenpotMcpServer } from "../PenpotMcpServer";

/** Reports login and page readiness even when no MCP plugin connection exists yet. */
export class DesktopStatusTool extends Tool<EmptyToolArgs> {
    constructor(server: PenpotMcpServer) {
        super(server, EmptyToolArgs.schema);
    }

    getToolName(): string {
        return "desktop_status";
    }

    getToolDescription(): string {
        return (
            "Read the status of the user's Penpot Desktop app (tabs, login status, MCP connection and workspace status). " +
            "Use while waiting for login or diagnosing a missing Penpot connection."
        );
    }

    protected async executeCore(): Promise<ToolResponse> {
        return new TextResponse(JSON.stringify(this.mcpServer.desktopApp!.getStatus()));
    }
}
