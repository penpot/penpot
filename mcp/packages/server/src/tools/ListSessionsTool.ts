import { EmptyToolArgs, Tool } from "../Tool";
import { TextResponse, type ToolResponse } from "../ToolResponse";
import type { PenpotMcpServer } from "../PenpotMcpServer";

/** Refreshes session availability without repeating the API overview or recording usage. */
export class ListSessionsTool extends Tool<EmptyToolArgs> {
    constructor(mcpServer: PenpotMcpServer) {
        super(mcpServer, EmptyToolArgs.schema);
    }

    public getToolName(): string {
        return "list_sessions";
    }

    public getToolDescription(): string {
        return "Refresh the connected Penpot sessions, the elapsed time since their last agent use, and session selection guidance. Does not select or use a session.";
    }

    protected async executeCore(): Promise<ToolResponse> {
        return new TextResponse(await this.mcpServer.pluginBridge.getSessionInstructions());
    }
}
