import { EmptyToolArgs, Tool } from "../Tool";
import { TextResponse, type ToolResponse } from "../ToolResponse";
import type { PenpotMcpServer } from "../PenpotMcpServer";

/** Explicit tab creation for a shared local server; no implicit assignment to an agent. */
export class OpenTabTool extends Tool<EmptyToolArgs> {
    constructor(server: PenpotMcpServer) {
        super(server, EmptyToolArgs.schema);
    }

    getToolName(): string {
        return "open_tab";
    }

    getToolDescription(): string {
        return (
            "Open a NEW Penpot tab in the desktop app, launching the app if needed. " +
            "Returns its sessionId after the local plugin connection is ready; pass that ID to subsequent tools. " +
            "To work in an existing connection, use its sessionId instead of opening a new tab. " +
            "If login_required is returned, the app shows the login UI: tell the user to log in and notify you when done, then retry this tool. " +
            "The request does not wait for login. A connected tab need not have a document open yet."
        );
    }

    protected async executeCore(): Promise<ToolResponse> {
        const result = await this.mcpServer.desktopApp!.openTab(
            this.mcpServer.port,
            (id) => !!this.mcpServer.pluginBridge.getUserConnections(null)?.get(id)
        );
        return new TextResponse(JSON.stringify(result));
    }
}
