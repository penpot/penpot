import { EmptyToolArgs, Tool } from "../Tool";
import "reflect-metadata";
import type { ToolResponse } from "../ToolResponse";
import { TextResponse } from "../ToolResponse";
import { PenpotMcpServer } from "../PenpotMcpServer";
import { SessionDiscoveryError } from "../dispatch/TaskDispatcher";

export class HighLevelOverviewTool extends Tool<EmptyToolArgs> {
    constructor(mcpServer: PenpotMcpServer) {
        super(mcpServer, EmptyToolArgs.schema);
    }

    public getToolName(): string {
        return "high_level_overview";
    }

    public getToolDescription(): string {
        return (
            "Returns basic high-level instructions on the usage of Penpot-related tools and the Penpot API, plus connected session IDs, elapsed time since last agent use, and selection guidance. " +
            "If you have already read the 'Penpot High-Level Overview', use list_sessions to refresh sessions instead of calling this tool again."
        );
    }

    protected async executeCore(args: EmptyToolArgs): Promise<ToolResponse> {
        let sessionInfo: string;
        try {
            sessionInfo = await this.mcpServer.pluginBridge.getSessionInstructions();
        } catch (error) {
            if (!(error instanceof SessionDiscoveryError)) {
                throw error;
            }
            // Discovery failure must not hide the API instructions or imply that no sessions exist.
            sessionInfo = "Error: " + error.message;
        }
        let instructions = this.mcpServer.getHighLevelOverviewInstructions();
        instructions = instructions.replace("$current_session_info", () => sessionInfo);
        return new TextResponse(instructions);
    }
}
