import { mkdirSync, readFileSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { DesktopLogger } from "./DesktopLogger";

/** App-wide preferences stored in the Electron user-data directory. */
export class DesktopSettings {
    private readonly directory: string;
    private readonly path: string;
    private startInTrayValue = false;

    constructor(userDataDirectory: string, logger: DesktopLogger) {
        this.directory = userDataDirectory;
        this.path = join(userDataDirectory, "settings.json");
        try {
            const value: unknown = JSON.parse(readFileSync(this.path, "utf8"));
            if (
                value === null ||
                typeof value !== "object" ||
                Array.isArray(value) ||
                ("startInTray" in value && typeof value.startInTray !== "boolean")
            ) {
                throw new Error("Invalid desktop settings");
            }
            this.startInTrayValue = "startInTray" in value && value.startInTray === true;
        } catch (error) {
            if ((error as NodeJS.ErrnoException).code !== "ENOENT") {
                logger.error("settings-load-failed", error);
            }
        }
    }

    /** Requested tray-first startup; changing it affects only subsequent launches. */
    get startInTray(): boolean {
        return this.startInTrayValue;
    }

    /** Persists the preference before exposing it as the current value. */
    setStartInTray(value: boolean): void {
        mkdirSync(this.directory, { recursive: true });
        const temporaryPath = this.path + ".tmp";
        try {
            writeFileSync(temporaryPath, JSON.stringify({ startInTray: value }, null, 2) + "\n");
            renameSync(temporaryPath, this.path);
            this.startInTrayValue = value;
        } finally {
            rmSync(temporaryPath, { force: true });
        }
    }

    /** Effective startup visibility after checking platform support and tray creation. */
    shouldStartInTray(platform: NodeJS.Platform, trayAvailable: boolean): boolean {
        // Linux tray construction does not establish that the desktop displays the icon.
        // Keep the window accessible until reliable tray-host detection is available.
        return this.startInTray && trayAvailable && (platform === "win32" || platform === "darwin");
    }
}
