import assert from "node:assert/strict";
import { test } from "node:test";
import { InvalidTokenError, TokenVerificationUnavailableError } from "./PenpotBackendClient";
import { FakeMcpTokenAuthority } from "./FakeMcpTokenAuthority";
import { TokenVerifier } from "./TokenVerifier";

function setup(...tokens: string[]) {
    let now = 1_000_000;
    const authority = new FakeMcpTokenAuthority(...tokens);
    const verifier = new TokenVerifier(authority, () => now);
    return { authority, verifier, advance: (ms: number) => (now += ms) };
}

test("returns the profile that owns an accepted token", async () => {
    const { authority, verifier } = setup();
    authority.issue("token-a", "profile-a");
    assert.equal(await verifier.verify("token-a"), "profile-a");
});

test("rejects an invented token", async () => {
    const { verifier } = setup("real");
    await assert.rejects(verifier.verify("invented"), InvalidTokenError);
});

test("caches an accepted token briefly and then asks the backend again", async () => {
    const { authority, verifier, advance } = setup("real");
    await verifier.verify("real");
    await verifier.verify("real");
    assert.equal(authority.calls, 1);
    advance(TokenVerifier.ACCEPTED_TTL_MS - 1);
    await verifier.verify("real");
    assert.equal(authority.calls, 1);
    advance(2);
    await verifier.verify("real");
    assert.equal(authority.calls, 2);
});

test("a revoked token is refused once the cached verdict has expired", async () => {
    const { authority, verifier, advance } = setup("real");
    await verifier.verify("real");
    authority.revoke("real");
    advance(TokenVerifier.ACCEPTED_TTL_MS + 1);
    await assert.rejects(verifier.verify("real"), InvalidTokenError);
});

test("caches a rejection for a shorter time, so that a token issued meanwhile works soon", async () => {
    const { authority, verifier, advance } = setup();
    await assert.rejects(verifier.verify("late"), InvalidTokenError);
    await assert.rejects(verifier.verify("late"), InvalidTokenError);
    assert.equal(authority.calls, 1);
    authority.issue("late");
    advance(TokenVerifier.REJECTED_TTL_MS + 1);
    assert.equal(await verifier.verify("late"), FakeMcpTokenAuthority.profileOf("late"));
});

test("shares one backend call among concurrent verifications of a token", async () => {
    const { authority, verifier } = setup("real");
    await Promise.all([verifier.verify("real"), verifier.verify("real"), verifier.verify("real")]);
    assert.equal(authority.calls, 1);
});

test("never caches a backend failure", async () => {
    const { authority, verifier } = setup("real");
    authority.unavailable = true;
    await assert.rejects(verifier.verify("real"), TokenVerificationUnavailableError);
    authority.unavailable = false;
    assert.equal(await verifier.verify("real"), FakeMcpTokenAuthority.profileOf("real"));
    assert.equal(authority.calls, 2);
});

test("bounds the cache, dropping the oldest verdicts first", async () => {
    const { authority, verifier } = setup();
    for (let i = 0; i < TokenVerifier.MAX_ENTRIES + 10; i++) {
        authority.issue(`token-${i}`);
        await verifier.verify(`token-${i}`);
    }
    const before = authority.calls;
    await verifier.verify(`token-${TokenVerifier.MAX_ENTRIES + 9}`);
    assert.equal(authority.calls, before, "a recent verdict is still cached");
    await verifier.verify("token-0");
    assert.equal(authority.calls, before + 1, "the oldest verdict was evicted");
});

test("keys the cache by the whole token, since real tokens share their first characters", async () => {
    // Penpot tokens are compact JWEs: the first 60 or so characters, the JOSE header, are the same in all of them
    const header = "eyJhbGciOiJBMjU2S1ciLCJlbmMiOiJBMjU2R0NNIiwidHlwIjoiSldFIn0";
    const alice = `${header}.alice-encrypted-key.alice-iv.alice-ciphertext.alice-tag`;
    const mallory = `${header}.mallory-encrypted-key.mallory-iv.mallory-ciphertext.mallory-tag`;
    const lookalike = `${alice.slice(0, -1)}X`;
    const { authority, verifier } = setup();
    authority.issue(alice, "profile-alice");
    authority.issue(mallory, "profile-mallory");
    assert.equal(await verifier.verify(alice), "profile-alice");
    assert.equal(await verifier.verify(mallory), "profile-mallory", "the second token is not served alice's verdict");
    await assert.rejects(verifier.verify(lookalike), InvalidTokenError, "a token that differs in its last character");
    assert.equal(authority.calls, 3);
});

test("a cached rejection of one token does not reject a token that shares its prefix", async () => {
    const { authority, verifier } = setup();
    const prefix = "p".repeat(60);
    authority.issue(`${prefix}-good`, "profile-good");
    await assert.rejects(verifier.verify(`${prefix}-bad`), InvalidTokenError);
    assert.equal(await verifier.verify(`${prefix}-good`), "profile-good");
});
