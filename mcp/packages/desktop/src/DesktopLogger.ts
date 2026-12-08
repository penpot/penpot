type Fields = Record<string, unknown>;

/** Removes credentials and navigation parameters before recording a location. */
export function getLogUrl(value: string): string {
    try {
        const url = new URL(value);
        return url.origin + url.pathname;
    } catch {
        return "invalid-url";
    }
}

/** Native console diagnostics; never log page payloads or execution code. */
export class DesktopLogger {
    info(event: string, fields: Fields = {}): void {
        this.write("info", event, fields);
    }

    warn(event: string, fields: Fields = {}): void {
        this.write("warn", event, fields);
    }

    error(event: string, error: unknown, fields: Fields = {}): void {
        this.write("error", event, {
            ...fields,
            error: error instanceof Error ? error.message : String(error),
            stack: error instanceof Error ? error.stack : undefined,
        });
    }

    private write(level: "info" | "warn" | "error", event: string, fields: Fields): void {
        const line = JSON.stringify(
            { time: new Date().toISOString(), pid: process.pid, level, event, ...fields },
            (key, value) => (/token|password|cookie|authorization|secret|^code$/i.test(key) ? "[redacted]" : value)
        );
        console[level](line);
    }
}
