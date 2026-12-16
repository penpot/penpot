import { existsSync, readdirSync, readFileSync } from "fs";
import { join } from "path";
import * as yaml from "js-yaml";
import { createLogger } from "./logger.js";

/**
 * Documentation that extends the server's own, read from the folder `PENPOT_MCP_EXTRA_DOCS_DIR`
 * names: the instructions in its `.md` files, which join the high-level overview, and the API
 * types in its `.yml` files, in the format of `data/api_types.yml`, which join the API
 * reference. Files are read in name order. Penpot Kitchen writes one of each per experiment.
 */
export class ExtraDocs {
    readonly instructions: string[];
    readonly apiTypes: Record<string, any>[];

    constructor(instructions: string[], apiTypes: Record<string, any>[]) {
        this.instructions = instructions;
        this.apiTypes = apiTypes;
    }

    /**
     * Reads the documentation in `folder`; none when it is not given. A file that can't be read
     * is skipped with an error in the log.
     */
    static load(folder: string | undefined): ExtraDocs {
        const logger = createLogger("ExtraDocs");
        if (!folder) {
            return new ExtraDocs([], []);
        }
        if (!existsSync(folder)) {
            logger.error("Folder of extra documentation not found: %s", folder);
            return new ExtraDocs([], []);
        }
        const instructions: string[] = [];
        const apiTypes: Record<string, any>[] = [];
        for (const fileName of readdirSync(folder).sort()) {
            try {
                const text = readFileSync(join(folder, fileName), "utf8");
                if (fileName.endsWith(".md")) {
                    instructions.push(text.trim());
                } else if (fileName.endsWith(".yml")) {
                    const data = yaml.load(text);
                    if (data === null || typeof data !== "object" || Array.isArray(data)) {
                        throw new Error("it must map type names to their documentation");
                    }
                    apiTypes.push(data as Record<string, any>);
                }
            } catch (error) {
                logger.error(
                    "Skipping extra documentation %s: %s",
                    fileName,
                    error instanceof Error ? error.message : error
                );
            }
        }
        return new ExtraDocs(instructions, apiTypes);
    }

    /**
     * The high-level overview `overview` followed by the extra instructions.
     */
    extendOverview(overview: string): string {
        return [overview.trimEnd(), ...this.instructions].join("\n\n") + "\n";
    }
}
