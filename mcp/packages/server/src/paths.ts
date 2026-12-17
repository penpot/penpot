import { resolve } from "node:path";

/** Server package root. Both this source module and the bundled entry live one level below it. */
export const SERVER_PACKAGE_ROOT = resolve(import.meta.dirname, "..");
