import { z } from "zod";
import { Tool } from "../../Tool";
import "reflect-metadata";
import type { ToolResponse } from "../../ToolResponse";
import { TextResponse } from "../../ToolResponse";
import type { PenpotMcpServer } from "../../PenpotMcpServer";
import { NREPL_EVAL_SCRIPT, REPO_ROOT, ScriptRunner, TEST_REPL_SCRIPT } from "./runScript";

/**
 * A call to `restart` or `restart-all`, bare, var-quoted, or qualified with `user/`, `main/` or
 * `app.main/`. The match is textual, so a string or comment that spells such a call also matches.
 */
const RESTART = /\((?:#')?(?:user\/|main\/|app\.main\/)?restart(-all)?(?=[\s)])/;

/**
 * Why `code` must not be evaluated in `target`, or null when it may.
 *
 * `restart-all` never answers the nREPL client. In the test JVM,
 * `app.system/system` is empty, so `restart` starts a whole dev backend there.
 *
 * @param code - the code to evaluate
 * @param target - the JVM it would run in
 * @returns the refusal reason, or null
 */
export function restartRefusal(code: string, target: "test" | "backend"): string | null {
    const match = RESTART.exec(code);
    if (match === null) {
        return null;
    }
    if (match[1] !== undefined) {
        return "`restart-all` never sends the client a reply. Restart the backend process instead.";
    }
    if (target === "test") {
        return (
            "`restart` in the test JVM starts a whole dev backend inside it. clj_test reloads " +
            "changed namespaces by itself; `backend/scripts/test-repl stop` discards the JVM."
        );
    }
    return null;
}

/**
 * Arguments for the CljEvalTool.
 */
export class CljEvalArgs {
    static schema = {
        code: z.string().min(1, "Code cannot be empty").describe("The Clojure code to evaluate."),
        target: z
            .enum(["test", "backend"])
            .optional()
            .describe(
                "`test` (default) evaluates in the warm test JVM: test classpath, CI flags, " +
                    "test database. `backend` evaluates in the live dev backend."
            ),
    };

    /**
     * The Clojure code to evaluate.
     */
    code!: string;

    /**
     * The JVM to evaluate in: `test` (default) or `backend`.
     */
    target?: "test" | "backend";
}

/**
 * Evaluates Clojure code in a warm backend JVM.
 *
 * The tool shells out to the scripts that own the JVMs and reports the exit
 * status with the captured output. It keeps no connection of its own.
 */
export class CljEvalTool extends Tool<CljEvalArgs> {
    private readonly runner = new ScriptRunner(REPO_ROOT);

    /**
     * @param mcpServer - the MCP server instance
     */
    constructor(mcpServer: PenpotMcpServer) {
        super(mcpServer, CljEvalArgs.schema);
    }

    public getToolName(): string {
        return "clj_eval";
    }

    public getToolDescription(): string {
        return (
            "Evaluates Clojure code in a warm backend JVM. `test` (default) uses the test JVM " +
            "(test classpath, CI flags, test database); `backend` uses the live dev backend. " +
            "`restart-all`, and `restart` in the test JVM, are refused. Do not rely on defs " +
            "surviving a reload."
        );
    }

    protected async executeCore(args: CljEvalArgs): Promise<ToolResponse> {
        const target = args.target ?? "test";
        const refusal = restartRefusal(args.code, target);
        if (refusal !== null) {
            throw new Error(`Not evaluated: ${refusal}`);
        }
        const result =
            target === "backend"
                ? await this.runner.run(process.execPath, [NREPL_EVAL_SCRIPT, "--backend"], args.code)
                : await this.runner.run(TEST_REPL_SCRIPT, ["eval"], args.code);

        return new TextResponse(
            this.runner.format(result, {
                success: "OK",
                failure: "ERROR",
                byExitCode: { 2: "JVM DID NOT START", 3: "RELOAD FAILED", 124: "TIMEOUT" },
            })
        );
    }
}
