import { net } from "electron";
import type { DesktopOpenResult, DesktopStatus } from "@penpot/mcp-common";
import type { DesktopConfig } from "./config";
import { DesktopLogger, getLogUrl } from "./DesktopLogger";

/** Live desktop state and the results awaiting delivery to the MCP server. */
export interface DesktopStatusSource {
    getStatus(): DesktopStatus;
    acknowledge(results: DesktopOpenResult[]): void;
}

type Callback = Pick<DesktopConfig, "statusUrl" | "statusToken">;

/** Serialises status callbacks and acknowledges completed requests after successful delivery. */
export class DesktopStatusReporter {
    private source?: DesktopStatusSource;
    private reporting = false;
    /** Whether the live state changed while a report was in flight. */
    private reportAgain = false;
    private reportFailure: string | null = null;
    /** Replies queued for launches that requested a different server or Penpot instance. */
    private readonly conflicts: Array<{ target: Callback; status: DesktopStatus }> = [];

    constructor(
        private target: Callback,
        private readonly logger: DesktopLogger
    ) {}

    /** Heartbeats keep the server informed even when all tabs are idle or hidden. */
    start(source: DesktopStatusSource): void {
        this.source = source;
        setInterval(() => this.report(), 5000);
    }

    /** A restarted server supplies a fresh callback for the existing tabs. */
    setCallback(target: Callback): void {
        this.target = target;
    }

    report(): void {
        if (this.reporting) {
            // Coalesce changes and take the next snapshot when the current request finishes.
            this.reportAgain = true;
        } else if (this.source && this.target.statusUrl) {
            void this.send(this.target, this.source.getStatus(), this.source);
        }
    }

    /** A rejected launch must receive its own error without replacing the active callback. */
    reportConflict(next: DesktopConfig): void {
        const status: DesktopStatus = {
            requests: next.openRequestId
                ? [
                      {
                          id: next.openRequestId,
                          error: "desktop_configuration_conflict: Quit the app before changing Penpot instances or local endpoints.",
                      },
                  ]
                : [],
            tabs: [
                {
                    id: "unavailable",
                    health: "unavailable",
                    status: null,
                    error: "Prototype already uses another Penpot URL or local endpoint. Quit the app before changing configuration.",
                },
            ],
        };
        if (this.reporting) {
            this.conflicts.push({ target: next, status });
        } else {
            void this.send(next, status);
        }
    }

    private async send(target: Callback, status: DesktopStatus, source?: DesktopStatusSource): Promise<void> {
        if (!target.statusUrl || !target.statusToken) {
            return;
        }
        this.reporting = true;
        try {
            const response = await net.fetch(target.statusUrl, {
                method: "POST",
                headers: { "content-type": "application/json", authorization: `Bearer ${target.statusToken}` },
                body: JSON.stringify(status),
                signal: AbortSignal.timeout(2000),
            });
            if (!response.ok) {
                throw new Error(`Status callback returned HTTP ${response.status}`);
            }
            if (this.reportFailure) {
                this.logger.info("status-callback-restored", { target: getLogUrl(target.statusUrl) });
                this.reportFailure = null;
            }
            if (source && status.requests) {
                for (const result of status.requests) {
                    this.logger.info("open-tab-result-delivered", {
                        requestId: result.id,
                        sessionId: result.sessionId,
                        error: result.error,
                    });
                }
                source.acknowledge(status.requests);
            }
        } catch (error) {
            const reason = error instanceof Error ? error.message : String(error);
            // Log transitions rather than every retry while the server is stopped.
            if (reason !== this.reportFailure) {
                this.logger.warn("status-callback-failed", { target: getLogUrl(target.statusUrl), reason });
                this.reportFailure = reason;
            }
        } finally {
            this.reporting = false;
            const conflict = this.conflicts.shift();
            if (conflict) {
                void this.send(conflict.target, conflict.status);
            } else if (this.reportAgain) {
                this.reportAgain = false;
                this.report();
            }
        }
    }
}
