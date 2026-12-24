import { ExecuteCodeTaskHandler } from "./task-handlers/ExecuteCodeTaskHandler";
import { Task, TaskHandler } from "./TaskHandler";
import { formatTaskError } from "./ErrorUtils";
import { extractMinorVersion, isCompatibleVersion } from "./VersionCompatibility";
import type { ContentRollbackEvent, PluginConnectionInit } from "../../common/src";
import type { WorkspaceContext } from "@penpot/plugin-types";
import { LocalStorageRollbackStore, RollbackLog, type RollbackStore } from "./RollbackLog";

/** Bundled plugins have no visible UI, whether connected locally or to the hosted server. */
const isIntegratedMcp = !!mcp;

/** Older frontends expose no mode method and always use the hosted server. */
const isRemoteMcp = mcp ? (mcp.isRemote?.() ?? true) : false;

/**
 * the management API, which Penpot only exposes to plugins running with global scope;
 * null otherwise (e.g. in Penpot versions without global plugins)
 */
const management = typeof penpotMgmt === "undefined" ? null : penpotMgmt;

/**
 * the console of the plugin context, kept for task errors reported after the plugin is closed,
 * when the runtime has removed the `console` global
 */
const pluginConsole = console;

let uiInitialized = false;

/**
 * the ID of the task this tab is running, if any.
 * A tab runs one task at a time: its tasks share one execution state (the `storage` object,
 * the console log, the rollbacks), so concurrent tasks would interfere with each other.
 */
let runningTaskId: string | undefined;

/**
 * the error sent for a task received while another task is running
 */
const BUSY_TAB_ERROR =
    "Request denied, it did not run: this Penpot tab is already running another MCP request. " +
    "A tab serves one agent at a time, because its requests share one execution state " +
    "(the `storage` object, logs and rollbacks). Using one tab from several agents is not supported: " +
    "open a separate Penpot tab for each agent. If this agent sent the request, wait for its " +
    "previous request to finish before sending the next one.";

/**
 * Registry of all available task handlers.
 */
const taskHandlers: TaskHandler[] = [new ExecuteCodeTaskHandler()];

/**
 * Rollbacks of rejected changes, reported to the MCP server with the next task response.
 * The ones not reported yet are kept in the plugin local storage of the open file, so a reload
 * of the tab or of the plugin does not lose them.
 */
const rollbackLog = new RollbackLog(createRollbackStore());
rollbackLog.listen();

/**
 * Creates the store of the rollbacks not reported yet, for the open file.
 *
 * @returns the store, or undefined when no file is open or the local storage is unavailable
 */
function createRollbackStore(): RollbackStore | undefined {
    try {
        const fileId = penpot.currentFile?.id;
        return fileId ? new LocalStorageRollbackStore(penpot.localStorage, fileId) : undefined;
    } catch (error) {
        console.warn("Rollbacks are kept in memory only:", error);
        return undefined;
    }
}

// Open the plugin UI (main.ts)
penpot.ui.open("Penpot MCP Plugin", `?theme=${penpot.theme}`, {
    width: 236,
    height: 210,
    hidden: isIntegratedMcp,
} as any);

// Register message handlers
penpot.ui.onMessage<
    | string
    | {
          id: string;
          type?: string;
          status?: string;
          sessionId?: string;
          task: string;
          params: any;
          rollbacks?: ContentRollbackEvent[];
      }
>((message) => {
    if (typeof message === "object" && message.type === "ui-initialized") {
        uiInitialized = true;
        // Inform the UI about the operating mode
        penpot.ui.sendMessage({
            type: "mcp-mode",
            integratedRemoteMcp: isRemoteMcp,
        });
        // Check Penpot version compatibility
        const penpotVersionPrefix = penpot.version ? extractMinorVersion(penpot.version) : "<2.15"; // pre-2.15 versions don't have version info
        const mcpVersionPrefix = extractMinorVersion(PENPOT_MCP_VERSION);
        console.log(`Penpot version: ${penpotVersionPrefix}, MCP version: ${mcpVersionPrefix}`);
        if (!isCompatibleVersion(penpotVersionPrefix, mcpVersionPrefix)) {
            penpot.ui.sendMessage({
                type: "version-mismatch",
                mcpVersion: mcpVersionPrefix,
                penpotVersion: penpotVersionPrefix,
            });
        }
        // connect only when requested in this tab
        if (isIntegratedMcp && mcp?.isConnectionRequested()) {
            penpot.ui.sendMessage({
                type: "start-server",
                url: mcp?.getServerUrl(),
                token: mcp?.getToken(),
            });
        }
    } else if (typeof message === "object" && message.type === "connection-metadata-request") {
        const workspace = currentWorkspace();
        if (message.sessionId) {
            const initialization: PluginConnectionInit & { penpotUserSessionId?: string } = {
                type: "initialize",
                session: {
                    sessionId: message.sessionId,
                    fileId: workspace.fileId,
                    fileName: workspace.fileName,
                    workspaceState: workspace.status,
                },
                penpotUserSessionId: penpot.currentUser.sessionId,
            };
            penpot.ui.sendMessage(initialization);
        }
    } else if (typeof message === "object" && message.type === "context-request") {
        sendWorkspaceContext();
    } else if (typeof message === "object" && message.type === "unclaimed-rollbacks") {
        // the server got these with a response that came too late: report them again
        rollbackLog.restore(message.rollbacks ?? []);
    } else if (typeof message === "object" && message.type === "update-connection-status") {
        mcp?.setMcpStatus(message.status || "unknown", message.sessionId);
    } else if (typeof message === "object" && message.task && message.id) {
        // Handle plugin tasks submitted by the MCP server
        handlePluginTaskRequest(message).catch((error) => {
            pluginConsole.error("Error in handlePluginTaskRequest:", error);
        });
    }
});

/**
 * Provides the workspace metadata of this tab.
 * Without the management API, the metadata is derived from the open file.
 */
function currentWorkspace(): WorkspaceContext {
    if (management) {
        return management.workspace;
    }
    const file = penpot.currentFile;
    return {
        status: file ? "ready" : "none",
        fileId: file?.id ?? null,
        fileName: file?.name ?? null,
        teamId: null,
    };
}

/** Sends the current workspace metadata without replacing the connection. */
function sendWorkspaceContext(): void {
    const workspace = currentWorkspace();
    penpot.ui.sendMessage({
        type: "context-update",
        context: {
            fileId: workspace.fileId,
            fileName: workspace.fileName,
            workspaceState: workspace.status,
        },
    });
}

management?.on("workspacechange", sendWorkspaceContext);

/**
 * Whether the plugin runtime has closed this plugin.
 * Closing removes the plugin globals, which then read as undefined, but a task that was already
 * running goes on and fails at its next use of them.
 */
function isPluginClosed(): boolean {
    return typeof penpot === "undefined";
}

/**
 * Handles plugin task requests received from the MCP server via WebSocket.
 * A request received while another task is running is denied without running.
 *
 * @param request - The task request containing ID, task type and parameters
 */
async function handlePluginTaskRequest(request: { id: string; task: string; params: any }): Promise<void> {
    if (runningTaskId !== undefined) {
        // the rollbacks belong to the running task's response, so this one does not carry them
        console.warn(`Denying plugin task ${request.id}: task ${runningTaskId} is still running.`);
        new Task(request.id, request.task, request.params).sendError(BUSY_TAB_ERROR);
        return;
    }
    runningTaskId = request.id;
    try {
        await runPluginTask(request);
    } finally {
        runningTaskId = undefined;
    }
}

/**
 * Runs a plugin task with its handler and sends its response.
 *
 * @param request - The task request containing ID, task type and parameters
 */
async function runPluginTask(request: { id: string; task: string; params: any }): Promise<void> {
    console.log("Executing plugin task:", request.task, request.params);
    const task = new Task(request.id, request.task, request.params, rollbackLog);

    // Find the appropriate handler
    const handler = taskHandlers.find((h) => h.isApplicableTo(task));

    if (handler) {
        try {
            // Cast the params to the expected type and handle the task
            console.log("Processing task with handler:", handler);
            await handler.handle(task);

            // check whether a response was sent and send a generic success if not
            if (!task.isResponseSent) {
                console.warn("Handler did not send a response, sending generic success.");
                task.sendSuccess("Task completed without a specific response.");
            }

            console.log("Task handled successfully:", task);
        } catch (error) {
            if (isPluginClosed()) {
                // no way to answer: the MCP server fails the task when the plugin connection closes
                return;
            }
            console.error("Error handling task:", error);
            task.sendError(`Error handling task: ${formatTaskError(error)}`);
        }
    } else {
        console.error("Unknown plugin task:", request.task);
        task.sendError(`Unknown task type: ${request.task}`);
    }
}

if (mcp) {
    mcp.on("disconnect", async () => {
        penpot.ui.sendMessage({
            type: "stop-server",
        });
    });
    mcp.on("connect", async () => {
        if (!uiInitialized) return;
        penpot.ui.sendMessage({
            type: "start-server",
            url: mcp?.getServerUrl(),
            token: mcp?.getToken(),
        });
    });
}

// Handle theme change in the iframe
penpot.on("themechange", (theme) => {
    penpot.ui.sendMessage({
        source: "penpot",
        type: "themechange",
        theme,
    });
});
