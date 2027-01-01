import { createHash } from "node:crypto";
import { InvalidTokenError, type McpTokenAuthority } from "./PenpotBackendClient";

/** Entry of the verification cache. */
interface CachedVerification {
    /** the profile owning the token, or null if the backend rejected it */
    readonly profileId: string | null;
    readonly expiresAt: number;
}

/**
 * Verifies MCP user tokens with the Penpot backend and caches the verdicts briefly.
 *
 * The MCP server cannot decrypt a token, so the backend is the only judge of whether a token is
 * genuine, unexpired and not revoked. An accepted verdict is cached for {@link ACCEPTED_TTL_MS}, and a
 * rejection for the shorter {@link REJECTED_TTL_MS}, so that revoking a token takes effect within the
 * first period and a flood of requests with one bad token costs the backend one call. Verdicts are
 * keyed by a hash of the token, the cache holds at most {@link MAX_ENTRIES} of them, and concurrent
 * verifications of one token share one backend call. A backend failure is never cached.
 */
export class TokenVerifier {
    /** How long, in ms, an accepted token stays verified without asking the backend again. */
    public static readonly ACCEPTED_TTL_MS = 30_000;

    /** How long, in ms, a rejected token stays rejected without asking the backend again. */
    public static readonly REJECTED_TTL_MS = 5_000;

    /** Maximum number of cached verdicts; the oldest ones go first. */
    public static readonly MAX_ENTRIES = 1_000;

    private readonly cache = new Map<string, CachedVerification>();
    private readonly pending = new Map<string, Promise<string>>();

    /**
     * @param authority the backend that judges tokens
     * @param now the clock, in ms since epoch
     */
    constructor(
        private readonly authority: McpTokenAuthority,
        private readonly now: () => number = Date.now
    ) {}

    /**
     * Verifies a token, using the cache when it holds a fresh verdict.
     *
     * @param userToken the token to verify
     * @returns the ID of the profile that owns the token
     * @throws InvalidTokenError if the backend does not accept the token
     * @throws TokenVerificationUnavailableError if the backend could not decide
     */
    public async verify(userToken: string): Promise<string> {
        const key = createHash("sha256").update(userToken).digest("hex");
        const cached = this.cache.get(key);
        if (cached && cached.expiresAt > this.now()) {
            if (cached.profileId === null) {
                throw new InvalidTokenError();
            }
            return cached.profileId;
        }
        let verification = this.pending.get(key);
        if (!verification) {
            verification = this.askBackend(key, userToken).finally(() => this.pending.delete(key));
            this.pending.set(key, verification);
        }
        return verification;
    }

    private async askBackend(key: string, userToken: string): Promise<string> {
        try {
            const profileId = await this.authority.verifyMcpToken(userToken);
            this.remember(key, profileId, TokenVerifier.ACCEPTED_TTL_MS);
            return profileId;
        } catch (error) {
            if (error instanceof InvalidTokenError) {
                this.remember(key, null, TokenVerifier.REJECTED_TTL_MS);
            }
            throw error;
        }
    }

    private remember(key: string, profileId: string | null, ttlMs: number): void {
        const now = this.now();
        this.cache.delete(key);
        if (this.cache.size >= TokenVerifier.MAX_ENTRIES) {
            for (const [oldKey, entry] of this.cache) {
                if (entry.expiresAt <= now) {
                    this.cache.delete(oldKey);
                }
            }
        }
        while (this.cache.size >= TokenVerifier.MAX_ENTRIES) {
            this.cache.delete(this.cache.keys().next().value!);
        }
        this.cache.set(key, { profileId, expiresAt: now + ttlMs });
    }
}
