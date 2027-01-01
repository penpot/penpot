import { InvalidTokenError, type McpTokenAuthority, TokenVerificationUnavailableError } from "./PenpotBackendClient";

/**
 * In-memory stand-in for the Penpot backend's `verify-mcp-token` call, for tests.
 *
 * It fakes only the verdict: a token is accepted when it was issued and not revoked, and it belongs to
 * the profile it was issued for. It does not decode tokens, check expiry dates or talk to a database.
 */
export class FakeMcpTokenAuthority implements McpTokenAuthority {
    /** the number of calls the backend received */
    public calls = 0;

    /** whether the fake backend currently fails every call, as an unreachable backend would */
    public unavailable = false;

    /** whether the fake backend currently holds every call without answering, as a hanging backend would */
    public hanging = false;

    private readonly held: Array<{
        resolve: (profileId: string) => void;
        reject: (error: Error) => void;
        token: string;
    }> = [];

    private readonly profilesByToken = new Map<string, string>();

    /**
     * @param tokens the tokens to issue, each for the profile with the same ID
     */
    constructor(...tokens: string[]) {
        for (const token of tokens) {
            this.issue(token);
        }
    }

    /**
     * The ID of the profile that owns a token issued without an explicit profile. It differs from the token,
     * so that a test cannot pass by confusing a token with the profile it belongs to.
     */
    public static profileOf(token: string): string {
        return `profile-of-${token}`;
    }

    /**
     * Issues a token.
     *
     * @param token the token string
     * @param profileId the profile that owns it; defaults to {@link FakeMcpTokenAuthority.profileOf}
     */
    public issue(token: string, profileId: string = FakeMcpTokenAuthority.profileOf(token)): void {
        this.profilesByToken.set(token, profileId);
    }

    /**
     * Revokes a token, as regenerating the MCP key or letting it expire does.
     */
    public revoke(token: string): void {
        this.profilesByToken.delete(token);
    }

    /** The number of calls that are being held, see {@link hanging}. */
    public get heldCalls(): number {
        return this.held.length;
    }

    /**
     * Answers every held call: with the verdict it would have had, or with the given error.
     */
    public release(error?: Error): void {
        for (const call of this.held.splice(0)) {
            if (error) {
                call.reject(error);
            } else {
                this.answer(call.token).then(call.resolve, call.reject);
            }
        }
    }

    public async verifyMcpToken(userToken: string): Promise<string> {
        this.calls++;
        if (this.hanging) {
            return new Promise((resolve, reject) => this.held.push({ resolve, reject, token: userToken }));
        }
        return this.answer(userToken);
    }

    private async answer(userToken: string): Promise<string> {
        if (this.unavailable) {
            throw new TokenVerificationUnavailableError();
        }
        const profileId = this.profilesByToken.get(userToken);
        if (profileId === undefined) {
            throw new InvalidTokenError();
        }
        return profileId;
    }
}
