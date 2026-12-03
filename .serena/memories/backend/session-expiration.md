# Backend Session Expiration

## Config

- `:auth-token-cookie-name` / `PENPOT_AUTH_TOKEN_COOKIE_NAME` (default `auth-token`): cookie name.
- `:auth-token-cookie-max-age` / `PENPOT_AUTH_TOKEN_COOKIE_MAX_AGE` (default 7d): idle window; drives the sliding cookie `Expires` and the GC idle threshold.
- `:auth-token-cookie-max-age-absolute` / `PENPOT_AUTH_TOKEN_COOKIE_MAX_AGE_ABSOLUTE` (default 30d): hard cap from `created-at`; drives the token `:exp` and the GC absolute threshold.
- Durations decode as `<n><unit>` with hour/minute/second units (`168h`, `30m`); day units like `7d` are rejected by the `Duration/parse` string path, use hours (`168h`, `720h`).
- Session lifetime defaults live only as code constants in `session.clj` (`default-cookie-max-age`, `default-cookie-max-age-absolute`); do not duplicate them in the `config.clj` default map. Call sites always pass the constant as the `cf/get` fallback.

## Token and session model

- Sessions live only in `http_session_v2`. Legacy v1 support (`http_session`, string ids, `:ver 0` tokens) was removed and the table dropped (`0155-drop-http-session-table`).
- `assign-token` emits header `{:kid 1 :ver 1}` with claims `:sid`, `:iat` (= `modified-at`) and `:exp` = `created-at + absolute-max-age` (omitted only when `created-at` is nil, which neither manager produces today; the branch is defensive).
- `:exp` is anchored to `created-at`, never `modified-at`, so renewal cannot extend the absolute maximum.
- Tokens issued before `:exp` existed carry no `:exp`; they are still bounded by the GC's `created_at` condition and acquire `:exp` on their next renewal (self-healing, no operator action).
- `wrap-authz` resolves the session by `(:sid claims)` only; there is no fallback to reading a session by the raw token string.
- `middleware/wrap-auth` attaches `::http/auth-data` only for `kid=1`/`ver=1` tokens with a configured decoder; anything else stays unauthenticated.
- Cookie authentication renews a valid session when `modified-at` is older than 6h (`default-renewal-max-age`, not configurable): it updates the session and issues a new token with the original `:exp`. The bearer authentication branch does not renew the session or issue a renewal cookie.
- `read-session` does not check age. Idle expiration is enforced on every request by `wrap-authz` (sessions past the idle window authenticate like missing ones and are never renewed); the GC only deletes the rows afterwards.
- `create-exporter-session` stores a server-owned `:service` principal in Transit `:props` without a session `profile-id`; its nested requester `:profile-id` is for audit, not user authorization. `get-service` reads that principal, and verified requests receive it as `::session/service`, separately from `::session/profile-id`. Consumers must enforce their own service allowlist, including RPC methods with optional authentication and private HTTP assets.
- Exporter sessions require an absolute `:expires-at` on both the stored principal and the signed token. Resolution rejects missing or later token expiry and expired stored principals; issuing a token cannot extend the stored expiry. Cookie requests do not renew exporter sessions. The ordinary session GC thresholds still collect their rows later, and the memory manager loses them on restart.

## Revocation paths

- Profile deletion → `session/invalidate-all` (sessions stored against the profile die). Exporter service sessions have no session `profile-id`; they are instead bounded by their expiry and job settlement.
- Authenticated password change → `session/invalidate-others` (every user session of that profile except the caller's dies; exporter service sessions are not selected).
- Password recovery (`recover-profile`, GHSA-3j2p-qr45-q365) → `session/invalidate-all` inside the same transaction as the password `UPDATE`; there is no current user session to preserve, and a captured user session must not survive recovery. Exporter service sessions are not selected. Sibling of GHSA-mj9f-5cwq-7p3q (logout deletes the current session row).

## GC (`::job-def`, job `:session-gc`, daily)

- Deletes from `http_session_v2` where `modified_at < now - :auth-token-cookie-max-age` **or** `created_at < now - :auth-token-cookie-max-age-absolute`.
- The two thresholds are separate task params (`::tasks/max-age`, `::tasks/max-age-absolute`) built in `ig/expand-key`; both must be durations.
- The absolute max-age must be at least the idle max-age; `ig/assert-key` enforces this even when Clojure assertions are disabled. The job has no business params; its thresholds come from the job definition config.
- Do not collapse the two conditions: `modified_at` alone never collects active sessions; `created_at` alone logs out active users at the idle window.

## Related lifetimes

- Organization SSO entries in session `:props` (`:sso {org-id exp}`) last 4h, hardcoded in `app.auth.oidc`.
- Access tokens (`app.rpc.commands.access-token`) have a user-chosen `:expires-at` (Never/30/60/90/180d), independent from HTTP sessions.
- Without `PENPOT_SECRET_KEY`, derived subsystem keys change on restart and all sessions/invitations are invalidated.
- Read-only DB pool: sessions fall back to `inmemory-manager`, lost on restart, no GC.
- HTTP middleware and cookie/header precedence details: `mem:backend/http-rpc`.
