import { existsSync, readdirSync, readFileSync } from "fs";
import { join } from "path";
import * as yaml from "js-yaml";
import { z } from "zod";
import "reflect-metadata";
import { Tool } from "../Tool";
import type { ToolResponse } from "../ToolResponse";
import { TextResponse } from "../ToolResponse";
import type { PenpotMcpServer } from "../PenpotMcpServer";
import { ExecuteCodePluginTask } from "../tasks/ExecuteCodePluginTask";
import { createLogger } from "../logger";

/**
 * One parameter of an extra tool: its type, its description and whether a call may leave it out.
 */
export class ExtraToolParam {
    private static readonly TYPES = ["string", "number", "boolean"];

    readonly type: string;
    readonly description: string;
    readonly optional: boolean;

    constructor(type: string, description: string, optional: boolean) {
        this.type = type;
        this.description = description;
        this.optional = optional;
    }

    /**
     * Reads a parameter from its YAML value, throwing when it is malformed.
     */
    static parse(name: string, value: unknown): ExtraToolParam {
        if (value === null || typeof value !== "object") {
            throw new Error(`param ${name} must be a map`);
        }
        const { type, description, optional } = value as Record<string, unknown>;
        if (typeof type !== "string" || !ExtraToolParam.TYPES.includes(type)) {
            throw new Error(`param ${name} needs a type: ${ExtraToolParam.TYPES.join(", ")}`);
        }
        if (typeof description !== "string" || description.trim() === "") {
            throw new Error(`param ${name} needs a description`);
        }
        return new ExtraToolParam(type, description, optional === true);
    }

    /**
     * The Zod schema of the parameter.
     */
    toSchema(): z.ZodType {
        const base = this.type === "number" ? z.number() : this.type === "boolean" ? z.boolean() : z.string();
        const described = base.describe(this.description);
        return this.optional ? described.optional() : described;
    }
}

/**
 * The definition of an extra tool: a name, a description, its parameters and the plugin-API code it runs.
 *
 * The code is the body of a function that sees the parameters as `args`, next to `penpot` and the
 * rest of what `execute_code` offers, and returns the tool's result.
 */
export class ExtraToolDefinition {
    private static readonly NAME_PATTERN = /^[a-z][a-z0-9_-]{0,63}$/;

    readonly name: string;
    readonly description: string;
    readonly params: Map<string, ExtraToolParam>;
    readonly code: string;

    constructor(name: string, description: string, params: Map<string, ExtraToolParam>, code: string) {
        this.name = name;
        this.description = description;
        this.params = params;
        this.code = code;
    }

    /**
     * Reads a definition from the text of its YAML file, throwing when it is malformed.
     */
    static parse(text: string): ExtraToolDefinition {
        const data = yaml.load(text);
        if (data === null || typeof data !== "object") {
            throw new Error("the file must hold a map");
        }
        const { name, description, params, code } = data as Record<string, unknown>;
        if (typeof name !== "string" || !ExtraToolDefinition.NAME_PATTERN.test(name)) {
            throw new Error("name must be lowercase letters, digits, hyphens or underscores");
        }
        if (typeof description !== "string" || description.trim() === "") {
            throw new Error("description can't be empty");
        }
        if (typeof code !== "string" || code.trim() === "") {
            throw new Error("code can't be empty");
        }
        if (params !== undefined && (params === null || typeof params !== "object" || Array.isArray(params))) {
            throw new Error("params must be a map");
        }
        const parsed = new Map<string, ExtraToolParam>();
        for (const [paramName, value] of Object.entries((params ?? {}) as Record<string, unknown>)) {
            if (paramName === "sessionId") {
                throw new Error("sessionId is reserved");
            }
            parsed.set(paramName, ExtraToolParam.parse(paramName, value));
        }
        return new ExtraToolDefinition(name, description, parsed, code);
    }

    /**
     * The tool's input schema: its parameters and the session to use.
     */
    toSchema(): z.ZodRawShape {
        const schema: Record<string, z.ZodType> = { sessionId: Tool.SESSION_ID_SCHEMA };
        for (const [paramName, param] of this.params) {
            schema[paramName] = param.toSchema();
        }
        return schema;
    }

    /**
     * The code the plugin runs for a call with `args`.
     */
    toCode(args: Record<string, unknown>): string {
        const params: Record<string, unknown> = {};
        for (const paramName of this.params.keys()) {
            if (args[paramName] !== undefined) {
                params[paramName] = args[paramName];
            }
        }
        return `const args = ${JSON.stringify(params)};\n${this.code}`;
    }
}

/**
 * A tool the server loads at startup from a folder of extra tools, which runs its plugin-API code.
 */
export class ExtraTool extends Tool<Record<string, unknown>> {
    private readonly definition: ExtraToolDefinition;

    constructor(mcpServer: PenpotMcpServer, definition: ExtraToolDefinition) {
        super(mcpServer, definition.toSchema());
        this.definition = definition;
    }

    public getToolName(): string {
        return this.definition.name;
    }

    public getToolDescription(): string {
        return this.definition.description;
    }

    protected async executeCore(args: Record<string, unknown>): Promise<ToolResponse> {
        const task = new ExecuteCodePluginTask({ code: this.definition.toCode(args) });
        const sessionId = typeof args.sessionId === "string" ? args.sessionId : undefined;
        const result = await this.mcpServer.pluginBridge.executePluginTask(task, sessionId);
        if (result.data !== undefined) {
            return new TextResponse(JSON.stringify(result.data, null, 2));
        } else {
            return new TextResponse("Done, with no result.");
        }
    }

    /**
     * Loads the definitions in `folder`, one per `.yaml` file, in name order.
     *
     * A file that is malformed, or whose tool name is taken, is skipped with an error in the log, so
     * one bad tool doesn't keep the server from starting.
     *
     * @param folder - the folder of extra tools; nothing is loaded when it is undefined or missing
     * @param taken - the names of the tools already registered
     */
    static loadDefinitions(folder: string | undefined, taken: Set<string>): ExtraToolDefinition[] {
        const logger = createLogger("ExtraTool");
        if (!folder) {
            return [];
        }
        if (!existsSync(folder)) {
            logger.error("Folder of extra tools not found: %s", folder);
            return [];
        }
        const names = new Set(taken);
        const definitions: ExtraToolDefinition[] = [];
        for (const fileName of readdirSync(folder).sort()) {
            if (!fileName.endsWith(".yaml")) {
                continue;
            }
            try {
                const definition = ExtraToolDefinition.parse(readFileSync(join(folder, fileName), "utf8"));
                if (names.has(definition.name)) {
                    throw new Error(`the tool name ${definition.name} is taken`);
                }
                names.add(definition.name);
                definitions.push(definition);
            } catch (error) {
                logger.error("Skipping extra tool %s: %s", fileName, error instanceof Error ? error.message : error);
            }
        }
        return definitions;
    }
}
