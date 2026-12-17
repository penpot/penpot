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

Use the Admin API to let an integration read basic team metadata without sharing an operator's session. Configure [superusers and access tokens](/technical-guide/configuration/#admin-api) on the backend first. The API is available over HTTP and does not require an admin panel.

Each method is under `/api/admin/methods` relative to your Penpot base URL. Use a valid session for a configured superuser to manage tokens. Ordinary sessions, personal tokens, MCP tokens, and management shared keys do not grant Admin API access. If `enable-client-header-check-middleware` is active, every call must include an `X-Client` header, or the backend responds with HTTP 403. `X-Client` does not authenticate the request.

| HTTP method and path suffix | Credentials | Parameters and result |
| --- | --- | --- |
| `GET get-admin-permissions` | Superuser session | Lists the permissions you can grant. The only one is `admin:get-team`. |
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
