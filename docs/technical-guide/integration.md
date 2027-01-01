---
title: 4. Integration Guide
desc: Connect Penpot with other apps using webhooks and access tokens! Learn from Penpot's integration guide for seamless workflows. Try Penpot - It's free.
---

# Integration Guide

This section explains how to interconnect Penpot with other applications, so
they can collaborate and create new kinds of features, or integrate in DesignOps
or GitOps workflows.

The system is relatively simple for now, but expect more functions in the future.

## Webhooks

Outbound webhooks are event calls from Penpot to other applications, that
notify some particular event has occurred (e.g. a file has been created or
updated, a comment has been added, etc.).

#### Webhooks managament
In Penpot, webhooks are configured at Team level-

Only team members with edit permission (editors, admins and owners) can view and manage webhooks; viewers do not see this section.

![Webhooks area](/img/tech-guide/webhooks.webp)

#### Add webhooks
When you add a webhook, you specify the URL of a service you own. If the webhook
is active, a POST request will be sent to the URL on any event that occurs anywhere
in the team.
![Add a webhook](/img/tech-guide/add-webhook.webp)

You can specify the format of the call payload.

* JSON is a standard format, accepted by almost every web application.
* <a href="https://github.com/cognitect/transit-format" target="_blank">Transit</a>
is a format, that may be encapsulated inside JSON, that adds datatype
information and enriches the content with semantic information.

### Events list

Unfortunately, we do not have any specific documentation for the webhooks yet.
For the moment you can use the <a href="https://design.penpot.app/api/_doc"
target="_blank">backend API documentation</a>, generated automatically from <a
href="https://github.com/penpot/penpot/tree/main/backend/src/app/rpc"
target="_blank">source code</a>, as a guide.

All backend RPC calls labelled as <code class="language-bash">WEBHOOK</code> trigger webhook calls, if
appropriate, with an equivalent payload.

The payload content is specified as <a href="https://clojure.org/guides/spec"
target="_blank">Clojure Spec</a> predicates:

![Example of a RPC call](/img/tech-guide/webhook-call.webp)

The listed spec details all required (<code class="language-bash">:req</code> or <code class="language-bash">:req-un</code>) and optional
(<code class="language-bash">:opt-un</code>) attributes of the RPC parameters.

The payload of the webhook is similar, but there may be some changes (some
parameters ommited or others added). The recommended way of understanding the
webhook calls is by using <a href="https://webhook.site/" target="_blank">Webhook.site</a>.
Generate a site URL and set it into Penpot. Then you can inspect the calls received.


## Access tokens

Personal access tokens function like an alternative to our login/password authentication system and can be used to allow an application to access the internal Penpot API.

<p class="advice"><strong>Important:</strong> Treat your access tokens like passwords as they provide access to our account.</p>

### Manage access tokens
In Penpot, access tokens are configured at user account level. To manage your access tokens, go to Your account > Integrations. You'll find them in the Personal access tokens section.

![Access tokens](/img/tech-guide/access-tokens.webp)

### Generate access tokens

1. Press the "Create new access token" button.

![Creating token](/img/tech-guide/access-tokens-create-1.webp)

2. Fill the name of the token. Descriptive names are recommended.

3. Choose an expiration date. Current options are: Never, 30 days, 60 days, 90 days or 180 days.

![Token expiration](/img/tech-guide/access-tokens-create-2.webp)

4. Once you're happy with the name and the expiration date, press "Create access token". At this step you will be able to copy the token to your clipboard. Keep it somewhere safe: once you close the dialog you will not be able to see it again.

![Token created](/img/tech-guide/access-tokens-create-3.webp)

### Delete access tokens

You can delete tokens anytime. You'll find the option at the menu at the right side of each token of the tokens list.


### Using access tokens

Having a personal token will allow you to use it instead of your password.

This is an example of a curl command that you can run at the console to access your Penpot profile using an access token:

```bash
curl -H "Authorization: Token <replace-this-with-token>" https://design.penpot.app/api/rpc/command/get-profile
```

## Admin API

Use the Admin API to delegate operations such as reading basic team metadata without sharing an operator's session. Configure [superusers and access tokens](/technical-guide/configuration/#admin-api) on the backend first. The API is available over HTTP and does not require an admin panel.

Each method is under `/api/admin/methods` relative to your Penpot base URL. Use a valid session for a configured superuser to manage tokens. Ordinary sessions, personal tokens, MCP tokens, and management shared keys do not grant Admin API access. If `enable-client-header-check-middleware` is active, every call must include an `X-Client` header, or the backend responds with HTTP 403. `X-Client` does not authenticate the request.

| HTTP method and path suffix | Credentials | Parameters and result |
| --- | --- | --- |
| `GET get-admin-permissions` | Superuser session | Lists the permissions you can grant on this backend. The catalog includes `admin:get-team` and adds the JFR permissions only when the backend provides the JFR methods. |
| `POST create-admin-token` | Superuser session | Takes `name` and `perms` (a list of permission strings). Optional `profileId` (UUID) sets the owner; it defaults to the signed-in profile. Optional `expiration` is a duration such as `24h`; omit it for no expiration. Returns token metadata and the secret in `token`. |
| `GET get-admin-tokens` | Superuser session | Lists token metadata without secrets. Optionally filter by owner with `profile-id` (UUID) in the query string. |
| `POST revoke-admin-token` | Superuser session | Takes `id` (the token UUID, not the secret). Revokes only Admin API tokens. |
| `GET get-team` | Superuser session or Admin API token with `admin:get-team` | Takes a team `id` (UUID) in the query string. Returns only `id`, `name`, `createdAt`, and `modifiedAt` in JSON. A missing team or one marked for deletion returns `team-not-found`. |

The `admin:get-team` permission lets the holder read this metadata for any active team whose ID they supply. It does not list teams or expose their members or projects. The token cannot call any token management method, even if its owner is a superuser. The owner must remain active, unblocked, and not marked for deletion. Admin API tokens share the owner's quota with other access tokens.

### Issue, use, and revoke a token

Sign in as a configured superuser using your instance's login method. The first and last examples assume `SESSION_COOKIE_JAR` points to a private curl cookie jar with that valid session. Set `PENPOT_URL` to your HTTPS base URL without a trailing slash, keeping any subpath (for example, `https://design.example.com/penpot`).

If password login is enabled, you can obtain the session by sending a JSON `POST` with `email` and `password` to `$PENPOT_URL/api/main/methods/login-with-password` and saving the session cookie with curl's `--cookie-jar`. Include `X-Client` on the login request too if the header check is active. Keep the password and cookie jar private.

```bash
ADMIN_API="${PENPOT_URL}/api/admin/methods"

curl --fail-with-body --cookie "$SESSION_COOKIE_JAR" \
  -H 'X-Client: admin-script' -H 'Accept: application/json' \
  -H 'Content-Type: application/json' \
  --data '{"name":"Team metadata integration","perms":["admin:get-team"],"expiration":"24h"}' \
  "$ADMIN_API/create-admin-token"
```

Save the returned `id` for revocation and store `token` in a secret store. The creation response is the only time the API returns the secret. Do not log that response or the `Authorization` header.

Set `ADMIN_TOKEN` to the secret and `TEAM_ID` to the team UUID. Send `Authorization: Token <secret>` and **do not send a session cookie**: a session takes priority over the token.

```bash
curl --fail-with-body --get \
  -H "Authorization: Token $ADMIN_TOKEN" \
  -H 'X-Client: admin-script' -H 'Accept: application/json' \
  --data-urlencode "id=$TEAM_ID" \
  "$ADMIN_API/get-team"
```

To stop access, use the superuser session again and pass the token ID as `ADMIN_TOKEN_ID`. Subsequent calls with the revoked secret fail.

```bash
curl --fail-with-body --cookie "$SESSION_COOKIE_JAR" \
  -H 'X-Client: admin-script' -H 'Accept: application/json' \
  -H 'Content-Type: application/json' \
  --data "{\"id\":\"$ADMIN_TOKEN_ID\"}" \
  "$ADMIN_API/revoke-admin-token"
```

### Operator REPL

In the trusted backend SREPL (`app.srepl.main`), `(get-access-token-permissions "admin")` returns the set of grantable admin permissions. Use `"personal"` for personal tokens. The catalog does not require a session and does not show token secrets.

```clojure
(def issued-token
  (create-access-token owner-id
                       :name "Team metadata integration"
                       :type "admin"
                       :expiration "24h"
                       :perms #{"admin:get-team"}))
```

`owner-id` is the profile UUID. The required `:name` is a label for the token, not a permission. This helper applies the same admin token validation as HTTP creation. Its result contains the secret, so keep it private. To grant a permission to an existing token, use `(grant-access-token-perm token-id "admin:get-team")`. The helper checks the existing token's type and returns its ID and permissions, not its secret.

### Upgrade and rollback

Finish upgrading all backends before relying on the Admin API. Older backends do not accept the new credentials: Admin API tokens have a distinct issuer (`urn:penpot:admin-token`). Older versions' ordinary token methods remain unchanged: they can list and delete an Admin API token row belonging to the signed-in profile, but do not return its secret. The new version reserves the `admin` type for the Admin API. Any pre-existing token of type `admin` with a personal issuer stops authenticating on the new version; it does not become an Admin API token.

Rolling back does not revoke tokens or remove their rows. An unrevoked, unexpired token may work again when you reinstall a version with Admin API support. Revoke tokens before rollback if they must stay unusable after a later upgrade.

### Java Flight Recorder (JFR)

Use Java Flight Recorder (JFR) to collect a short diagnostic recording from one backend JVM. Complete the [backend configuration](/technical-guide/configuration/#java-flight-recorder) first. Use the same existing internal HTTPS base URL for all requests, directed to the selected replica. No VPN, proxy, or load balancer changes are needed.

| HTTP method and path suffix | Credentials | Parameters and result |
| --- | --- | --- |
| `POST start-jfr-recording` | Superuser session or Admin API token with `admin:start-jfr-recording` | Accepts only `durationSeconds`: an integer from 1 to 120 (default 30). Returns `recordingId`, `status`, `startedAt`, and `endsAt` in JSON. |
| `GET get-jfr-recording-status` | Superuser session or Admin API token with `admin:get-jfr-recording-status` | Takes `recording-id` in the query string. Returns the same `recordingId`, `status` (`recording`, `finalizing`, `ready`, or `failed`), timestamps and, when available, `expiresAt`, `sizeBytes`, or a failure code. |
| `GET get-jfr-recording` | Superuser session or Admin API token with `admin:get-jfr-recording` | Takes the same `recording-id` query parameter. Returns a complete `.jfr` only when `ready`, as `application/octet-stream` with a server-generated attachment name and `Cache-Control: no-store`. |

Copy `recordingId` from the start response and use it as `recording-id` for both reads. Treat it as an opaque string: it identifies the recording and the JVM that started it, but it is not a credential and does not route requests to that JVM.

The permissions are independent and apply to the method, not to the owner of a recording. Grant download access only to operators who may read any recording on the replicas they can reach. The backend persists audit events for starts and authorized downloads, with the actor, token ID and type if applicable, the internal JVM and recording UUIDs, and time. The download event records authorization, not successful delivery. If the audit write fails, the backend discards the new recording or withholds the download, respectively.

The JVM uses the `default` JFR configuration with a 64 MiB retention target. It stops recording at the requested duration and the backend finalizes it without a status request. There is no manual stop method. Only one recording can be active per JVM, including finalization. The backend keeps at most two completed recordings, each up to 128 MiB. Access expires one hour after a recording becomes `ready`; status checks and downloads do not extend that deadline. `jfr-capacity-exceeded` means there is no room for a new recording; the backend does not evict a recording before expiry to make room.

The backend queues a private `.jfr` for deletion only after the file is complete. If the shared cleaner's queue rejects it, the backend does not make it available for download. Cleanup by the shared cleaner is best effort; the JFR service still expires access on time and cleans up local files if the shared cleaner stalls.

If `recording-id` belongs to a different JVM, the backend returns `jfr-instance-mismatch` before looking up the recording. Check that you reached the original replica. If its JVM restarted or was lost, the recording is not recoverable. `jfr-recording-not-found` means the recording is unknown or has been purged; `jfr-recording-not-ready` means it cannot be downloaded yet. If the start request disconnects, do not repeat it automatically: the JVM might already have started recording.

#### Sandbox smoke check

Run this check only on a non-production replica with synthetic data. Use the target backend image and the dedicated volume and quota from the [backend configuration](/technical-guide/configuration/#java-flight-recorder).

1. On the sandbox replica, use the [token issuance example](#issue-use-and-revoke-a-token) with a short expiration and `perms` set to `["admin:start-jfr-recording","admin:get-jfr-recording-status","admin:get-jfr-recording"]`. Set `ADMIN_TOKEN` to the issued secret and set the base URL to that replica's internal HTTPS URL. Do not send a session cookie in the recording requests.

   ```bash
   PENPOT_URL='https://sandbox-backend.example.com'
   ADMIN_API="${PENPOT_URL}/api/admin/methods"

   curl --fail-with-body \
     -H "Authorization: Token $ADMIN_TOKEN" \
     -H 'X-Client: jfr-smoke-check' -H 'Accept: application/json' \
     -H 'Content-Type: application/json' \
     --data '{"durationSeconds":5}' \
     "$ADMIN_API/start-jfr-recording"
   ```

2. Set `RECORDING_ID` from `recordingId` in the response. Check status until `ready`, stopping on `failed`, expiry, or an operator-set timeout. Do not start a second recording to check progress.

   ```bash
   curl --fail-with-body --get \
     -H "Authorization: Token $ADMIN_TOKEN" \
     -H 'X-Client: jfr-smoke-check' -H 'Accept: application/json' \
     --data-urlencode "recording-id=$RECORDING_ID" \
     "$ADMIN_API/get-jfr-recording-status"
   ```

3. Download to a private directory on the operator's machine. Open the recording with the `jfr` tool from a local JDK.

   ```bash
   umask 077
   curl --fail --get --output recording.jfr \
     -H "Authorization: Token $ADMIN_TOKEN" \
     -H 'X-Client: jfr-smoke-check' \
     --data-urlencode "recording-id=$RECORDING_ID" \
     "$ADMIN_API/get-jfr-recording" &&
   jfr summary recording.jfr
   ```

4. While the sandbox recording runs and finalizes, verify at the filesystem or quota level that the JVM's temporary chunks, the partial export, and the final file all count against the same hard limit. With a separate, disposable sandbox volume, verify that writing past the configured limit fails and that a recording that runs out of space does not leave a partial download or an active slot. Do not attempt to fill a shared disk. Record the image version, volume and quota evidence, and whether the file opened; do not attach the recording.

Revoke the sandbox token when finished. JFR files can include sensitive runtime data; keep any downloaded recording private and follow your retention rules. If you have not verified storage placement and the hard limit, leave JFR disabled in production.
