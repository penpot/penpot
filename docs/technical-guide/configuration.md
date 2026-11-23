---
title: 2. Penpot Configuration
desc: Learn about self-hosting, configuration via environment variables, and authentication providers. Try Penpot - It's free! See Penpot's technical guide.
---

# Penpot Configuration

This section explains the configuration options, both for self-hosting and developer setup.

<p class="advice">
Penpot is configured using environment variables and flags.
</p>

## How the configuration works

Penpot is configured using environment variables and flags. **Environment variables** start
with <code class="language-bash">PENPOT_</code>. **Flags** use the format
<code class="language-bash"><enable|disable>-<flag-name></code>.

Flags are used to enable/disable a feature or behaviour (registration, feedback),
while environment variables are used to configure the settings (auth, smtp, etc).
Flags and environment variables are also used together; for example:

```bash
# This flag enables the use of SMTP email
PENPOT_FLAGS: [...] enable-smtp

# These environment variables configure the specific SMTP service
# Backend
PENPOT_SMTP_HOST: <host>
PENPOT_SMTP_PORT: 587
```

**Flags** are configured in a single list, no matter they affect the backend, the frontend,
the exporter, or all of them; on the other hand, **environment variables** are configured for
each specific service. For example:

```bash
PENPOT_FLAGS: [...] enable-login-with-google

# Backend
PENPOT_GOOGLE_CLIENT_ID: <client-id>
PENPOT_GOOGLE_CLIENT_SECRET: <client-secret>
```

Check the configuration guide for [Elestio][1] or [Docker][2]. Additionally, if you are using
the developer environment, you may override its values in the startup scripts,
as explained in the [Developer Guide][3].

**NOTE**: All the examples that have value represent the **default** value, and the
examples that do not have value are optional, and inactive or disabled by default.

## Telemetries

Penpot uses anonymous telemetries from the self-hosted instances to improve the platform experience.
Consider sharing these anonymous telemetries enabling the corresponding flag:

```bash
PENPOT_FLAGS: [...] enable-telemetry
```

## Registration and authentication

There are different ways of registration and authentication in Penpot:
- email/password
- Authentication providers like Google, Github or GitLab
- LDAP

You can choose one of them or combine several methods, depending on your needs.
By default, the email/password registration is enabled and the rest are disabled.

### Penpot

This method of registration and authentication is enabled by default. For a production environment,
it should be configured next to the SMTP settings, so there is a proper registration and verification
process.

You may want to restrict the registrations to a closed list of domains,
or exclude a specific list of domains:

```bash
# Backend
# comma separated list of domains
PENPOT_REGISTRATION_DOMAIN_WHITELIST:

# Backend
# or a file with a domain per line
PENPOT_EMAIL_DOMAIN_WHITELIST: path/to/whitelist.txt
PENPOT_EMAIL_DOMAIN_BLACKLIST: path/to/blacklist.txt
```

Blank lines in these files are ignored. A whitelist file with no domains does not restrict registration unless domains are also set in `PENPOT_REGISTRATION_DOMAIN_WHITELIST`.

__Since version 2.1__

Email whitelisting should be explicitly
enabled with <code class="language-bash">enable-email-whitelist</code> flag. For backward compatibility, we
autoenable it when <code class="language-bash">PENPOT_REGISTRATION_DOMAIN_WHITELIST</code> is set with
not-empty content.

Penpot also comes with an option to disable public registration. Users with a
valid and active team invitation can still register an account when password
login is enabled. The invitation must still exist in the database and its
validity period must not have ended. To disable public registration, use the
following flag:

```bash
PENPOT_FLAGS: [...] disable-registration
```

For invitation-based registration, keep the password login flag enabled:

```bash
PENPOT_FLAGS: [...] disable-registration enable-login-with-password
```

The `disable-login-with-password` flag still disables password-based login and
registration, including password-based registration through an invitation.

This option is only recommended for demo instances, not for production environments.

### Authentication Providers

To configure the authentication with third-party auth providers you will need to
configure Penpot and set the correct callback of your Penpot instance in the auth-provider
configuration.

Append `api/auth/oidc/callback` to the public URL with a single `/` between
them. Register the exact URL, including any configured subpath:

- Public URL `https://mycompany.com/`: `https://mycompany.com/api/auth/oidc/callback`
- Public URL `https://mycompany.com/penpot/`: `https://mycompany.com/penpot/api/auth/oidc/callback`

If you configure [trusted alternate origins](#trusted-alternate-origins), register
the callback for each alias as well.

#### Google

Allows integrating with Google as OAuth provider:

```bash
PENPOT_FLAGS: [...] enable-login-with-google

# Backend only:
PENPOT_GOOGLE_CLIENT_ID: <client-id>
PENPOT_GOOGLE_CLIENT_SECRET: <client-secret>
```

#### GitLab

Allows integrating with GitLab as OAuth provider:

```bash
PENPOT_FLAGS: [...] enable-login-with-gitlab

# Backend only
PENPOT_GITLAB_BASE_URI: https://gitlab.com
PENPOT_GITLAB_CLIENT_ID: <client-id>
PENPOT_GITLAB_CLIENT_SECRET: <client-secret>
```

#### GitHub

Allows integrating with GitHub as OAuth provider:

```bash
PENPOT_FLAGS: [...] enable-login-with-github

# Backend only
PENPOT_GITHUB_CLIENT_ID: <client-id>
PENPOT_GITHUB_CLIENT_SECRET: <client-secret>
```

#### OpenID Connect

__Since version 1.5.0__

Allows integrating with a generic authentication provider that implements the OIDC
protocol (usually used for SSO).

All the other options are backend only:

```bash
PENPOT_FLAGS: [...] enable-login-with-oidc

# Backend
PENPOT_OIDC_CLIENT_ID: <client-id>

# Mainly used for auto discovery the openid endpoints
PENPOT_OIDC_BASE_URI: <uri>
PENPOT_OIDC_CLIENT_SECRET: <client-secret>

# Optional backend variables, used mainly if you want override; they are
# autodiscovered using the standard openid-connect mechanism.
PENPOT_OIDC_AUTH_URI: <uri>
PENPOT_OIDC_TOKEN_URI: <uri>
PENPOT_OIDC_USER_URI: <uri>
PENPOT_OIDC_JWKS_URI: <uri>

# Optional list of roles that users are required to have. If no role
# is provided, roles checking  disabled.
PENPOT_OIDC_ROLES: "role1 role2"

# Attribute to use for lookup roles on the user object. Optional, if
# not provided, the roles checking will be disabled.
PENPOT_OIDC_ROLES_ATTR:
```

<p class="advice">
For self-hosted and containerized deployments, the autodiscovered OIDC endpoints are
not always enough. Some providers expose browser-facing endpoints through a public
hostname while the Penpot backend must reach the same provider through an
internal/container-resolvable hostname. In that case, explicitly set the OIDC endpoint
overrides above so the browser can use the public authorization endpoint while the
backend uses reachable token, userinfo, and JWKS endpoints.
</p>

If the backend needs to contact the OIDC provider through a hostname not already allowed
by SSRF protection, add it to:

```bash
# Backend
# Space separated list of allowed hosts
PENPOT_SSRF_ALLOWED_HOSTS: "<internal-provider-host> <public-provider-host>"
```

This is commonly required when the provider is reachable from the browser via a public
URL but from the backend via a different internal hostname.
<br />

__Since version 1.6.0__

Added the ability to specify custom OIDC scopes.

```bash
# This settings allow overwrite the required scopes, use with caution
# because Penpot requires at least `name` and `email` attrs found on the
# user info. Optional, defaults to `openid profile`.
PENPOT_OIDC_SCOPES: "scope1 scope2"
```
<br />

__Since version 1.12.0__

Added the ability to specify the name and email attribute to use from
the userinfo object for the profile creation.

```bash
# Attribute to use for lookup the name on the user object. Optional,
# if not provided, the `name` prop will be used.
PENPOT_OIDC_NAME_ATTR:

# Attribute to use for lookup the email on the user object. Optional,
# if not provided, the `email` prop will be used.
PENPOT_OIDC_EMAIL_ATTR:
```
<br />

__Since version 1.19.0__

Introduced the ability to lookup the user info from the token instead
of making a request to the userinfo endpoint. This reduces the latency
of OIDC login operations and increases compatibility with some
providers that exposes some claims on tokens but not in userinfo
endpoint.

```bash
# Set the default USER INFO source. Can be `token` or `userinfo`. By default
# is unset (both will be tried, starting with token).

PENPOT_OIDC_USER_INFO_SOURCE:
```
<br />

__Since version 2.1.2__

Allows users to register and login with oidc without having to previously
register with another method. It also works with password login disabled
(`disable-login-with-password`): OIDC registration only needs this flag,
not password login. An invitation link also works as a substitute for
this flag: an invited user can register with OIDC even with both
registration flags disabled.

```bash
PENPOT_FLAGS: [...] enable-oidc-registration
```

__Since version 2.16.0__

Allows customising the label shown on the OIDC login button (defaults to "OpenID").

```bash
# Frontend
PENPOT_OIDC_NAME: <provider-name>
```
<br />

#### Azure Active Directory using OpenID Connect

Allows integrating with Azure Active Directory as authentication provider:

```bash
# Backend & Frontend
PENPOT_OIDC_CLIENT_ID: <client-id>

# Backend
PENPOT_OIDC_BASE_URI: https://login.microsoftonline.com/<tenant-id>/v2.0/
PENPOT_OIDC_CLIENT_SECRET: <client-secret>
```

### LDAP

Penpot comes with support for *Lightweight Directory Access Protocol* (LDAP). This is the
example configuration we use internally for testing this authentication backend.

```bash
PENPOT_FLAGS: [...] enable-login-with-ldap

# Backend
PENPOT_LDAP_HOST: ldap
PENPOT_LDAP_PORT: 10389
PENPOT_LDAP_SSL: false
PENPOT_LDAP_STARTTLS: false
PENPOT_LDAP_BASE_DN: ou=people,dc=planetexpress,dc=com
PENPOT_LDAP_BIND_DN: cn=admin,dc=planetexpress,dc=com
PENPOT_LDAP_BIND_PASSWORD: GoodNewsEveryone
PENPOT_LDAP_USER_QUERY: (&(|(uid=:username)(mail=:username))(memberOf=cn=penpot,ou=groups,dc=my-domain,dc=com))
PENPOT_LDAP_ATTRS_USERNAME: uid
PENPOT_LDAP_ATTRS_EMAIL: mail
PENPOT_LDAP_ATTRS_FULLNAME: cn
PENPOT_LDAP_ATTRS_PHOTO: jpegPhoto
```

### Account lockout

__Since version 2.19.0__

Account lockout is disabled by default. Backend administrators can enable it by
adding the <code class="language-bash">enable-account-lockout</code> flag:

```bash
PENPOT_FLAGS: [...] enable-account-lockout
```

When enabled, Penpot locks an existing account after 5 failed password or LDAP
login attempts within 15 minutes. It only applies to the password and LDAP
logins; OIDC and the other authentication providers are not affected. The
defaults can be changed with:

```bash
# Backend
PENPOT_LOGIN_LOCKOUT_MAX_ATTEMPTS: 5
PENPOT_LOGIN_LOCKOUT_WINDOW: 15m
```

While the account is locked, login returns HTTP 429 with a `Retry-After`
header and a JSON error with the code `account-locked` and the remaining
seconds in `ttl`.

Redis must be available. If Redis fails, login continues without lockout
checks. This feature prevents repeated password guessing, but anyone who knows
an email address can lock that account by failing the configured number of
attempts.

Lockout counters are scoped to the configured tenant and profile. When upgrading from a version that used keys without the tenant, active counters and lockouts reset for the new version. The old keys are not migrated or deleted; they expire according to their Redis TTL, which is renewed on each failed attempt. The window defaults to 15 minutes and can be configured as shown above. Mixed versions split attempts across old and new counters, and rollback has the same risk in reverse. Deploy the change to all backend instances in a coordinated way.

## Penpot URI

You will need to set the <code class="language-bash">PENPOT_PUBLIC_URI</code> environment variable in case you go to serve Penpot to the users;
it should point to public URI where users will access the application:

```bash
# Backend
PENPOT_PUBLIC_URI: https://penpot.mycompany.com

# Frontend
PENPOT_PUBLIC_URI: https://penpot.mycompany.com

# Exporter
PENPOT_PUBLIC_URI: https://penpot.mycompany.com
```

If you're using the official <code class="language-bash">docker-compose.yml</code> you only need to configure the
<code class="language-bash">PENPOT_PUBLIC_URI</code> envvar in the top of the file.

### Serve Penpot from a subpath

Penpot can be served from a subpath such as `https://mycompany.com/penpot/`.
Set `PENPOT_PUBLIC_URI` to the complete public URL, including the subpath and its
trailing slash:

```bash
PENPOT_PUBLIC_URI: https://mycompany.com/penpot/
```

Your reverse proxy or Ingress must also:

- Route requests under `/penpot/` to the Penpot frontend without rewriting the
  path. The frontend expects to receive the subpath.
- Preserve WebSocket upgrade headers for notifications and other services that
  use WebSockets.

#### Migrate an existing installation to a subpath

Moving an installation from `/` to a subpath does not require a database or
asset migration. Users, teams, projects, files, and uploaded assets remain in
the existing storage.

Before changing the public URL:

1. Back up the database, assets, and current deployment configuration.
2. Configure the proxy or Ingress route for the subpath.
3. Update `PENPOT_PUBLIC_URI` for every Penpot component that uses it.
4. Keep the existing `PENPOT_SECRET_KEY`, database, and asset storage
   configuration.
5. Restart or redeploy Penpot and verify login, static assets, API requests,
   WebSockets, file editing, and image uploads through the new URL.

Existing bookmarks and integrations that use the previous root URL must be
updated. You may also configure a redirect from the previous URL. If the scheme
or hostname changes in addition to the path, review your authentication provider
callback URLs and cookie settings. Active users may need to sign in again.
After upgrading, register the callback with the subpath at the identity provider
even when the scheme and hostname stay the same. For example, register
`https://mycompany.com/penpot/api/auth/oidc/callback` for
`https://mycompany.com/penpot/`.

<p class="advice">
    If you plan to serve Penpot under different domain than `localhost` without HTTPS,
    you need to disable the `secure` flag on cookies, with the `disable-secure-session-cookies` flag.
    This is a configuration NOT recommended for production environments; as some browser APIs do
    not work properly under non-https environments, this unsecure configuration
    may limit the usage of Penpot; as an example, the clipboard does not work with HTTP.
</p>

### Trusted alternate origins

Use `PENPOT_TRUSTED_ORIGINS` to serve the same Penpot installation on more than
one domain with a single frontend and a common backend. Give both services the
same list of aliases. With the official Docker Compose file, set the
canonical URL in the `x-uri` block. The separate `x-trusted-origins` block
passes the alias list only to the frontend and backend:

```yaml
x-uri: &penpot-public-uri
  PENPOT_PUBLIC_URI: https://mycompany.com/penpot/

x-trusted-origins: &penpot-trusted-origins
  PENPOT_TRUSTED_ORIGINS: "${PENPOT_TRUSTED_ORIGINS:-}"
```

Set the alias once in your environment or Compose `.env` file:

```dotenv
PENPOT_TRUSTED_ORIGINS=https://alt.mycompany.com
```

Set up DNS and TLS for both names. Configure your reverse proxy or Ingress to
route `https://mycompany.com/penpot/` and `https://alt.mycompany.com/penpot/` to
the same frontend, without rewriting the path. Follow the [subpath proxy
requirements](#serve-penpot-from-a-subpath) for both names. This setting does
not configure the proxy or share browser sessions between the two domains.

**Only list aliases you control.** Penpot can put the alias in sensitive links,
such as password reset links. Use HTTPS in production.

- Separate entries with commas or whitespace. Each is a bare HTTP(S) origin
  (`scheme://host[:port]`): no path (not even a trailing slash), query, fragment,
  credentials, or wildcard. Matching ignores case and surrounding whitespace.
  HTTPS with or without `:443` matches the same origin, as does HTTP with or
  without `:80`. Other ports must match exactly. For IPv6, use the origin
  as the browser reports it, without a path. For example, use
  `https://[::1]:9443`, not `https://[0:0:0:0:0:0:0:1]:9443`.
- At startup, the backend warns about and ignores invalid entries. It also logs
  one warning if the list contains any valid HTTP origin whose hostname is not
  `localhost`. Those HTTP entries still work; they do not change the secure
  session cookie flags.
- The frontend container writes the list to the existing `config.js` as data.
  At startup, the frontend uses the browser's origin if it matches the list;
  otherwise it keeps the canonical URL. On a match, only the scheme, host,
  and port change. Navigation, assets, and API calls keep the path and trailing
  slash from the configured base.
- The frontend sends `X-Penpot-Origin` only on Penpot API calls that need to
  select the public base, including RPC reads that may lack `Origin` and OIDC
  login requests. It does not add the header to general HTTP requests for
  fonts, assets, or external URLs. The backend uses `X-Penpot-Origin` if it
  matches the list, then tries `Origin`. If neither matches, it uses
  `PENPOT_PUBLIC_URI`. Generated links keep the configured path.
- This list does not grant cross-origin browser access. With `enable-cors`,
  `PENPOT_ALLOWED_ORIGINS` separately controls which origins may make CORS
  requests. Listing an origin in either setting does not add it to the other.

Register the exact OIDC callback URL for the canonical base and for each alias
at the identity provider. For example, with `PENPOT_PUBLIC_URI` set to
`https://mycompany.com/penpot/` and `https://alt.mycompany.com` in the list, register
both `https://mycompany.com/penpot/api/auth/oidc/callback` and
`https://alt.mycompany.com/penpot/api/auth/oidc/callback`. If you use SSO logout,
register the post-logout redirect URL as well. The OIDC callback reuses the
origin from the signed login state and combines it with the configured path.
Removing an alias does not invalidate state already signed with it; that state
expires within four hours. The backend can still redirect the user to the
removed alias, but if the frontend no longer accepts it, the user may need
to start a new login on the canonical domain. Changing the configured path
during a login can also require a new login. MCP OAuth always uses the
canonical base.

Server-sent events (SSE) keep the full base of the request that opened the stream.
An export requested through a trusted alias saves the full base in the job's
parameters for the download link. Without an alias, the export worker uses its
canonical base. Templated emails save the request's base in the template data
and the worker uses it when it renders the email. Workers that build new links
without a saved request base use the canonical `PENPOT_PUBLIC_URI`, as do
server-to-server calls with no matching origin.

#### Upgrade or roll back the `binfile` workers

Before enabling aliases, upgrade every worker that consumes the `binfile` queue.
Older workers whose export job schema does not accept `public-uri` reject jobs
that store an alternate public base.

To roll back to those workers, first disable aliases on the frontend and
all backend instances that accept requests so no new jobs store an alternate
base. Keep the upgraded workers
running until all queued or running export jobs with a saved alternate base
have finished. Removing an alias does not change jobs already submitted.

#### Retire an alternate domain

1. Remove the alias from `PENPOT_TRUSTED_ORIGINS` on the frontend and backend,
   and apply the new configuration on all instances. Direct users to the
   canonical URL for new logins and links.
2. Review pending mail in Penpot and any downstream mail queues. Stop delivery
   of sensitive links to the retired domain where possible, and reissue links
   from the canonical URL if users still need them. Queued mail can still
   contain the old base after you change the setting.
3. Keep control of the old domain until any sensitive links and in-flight OIDC
   logins that reference it are no longer valid. Removing the alias does not
   revoke links or signed state. Cancel invitations you need to invalidate
   rather than waiting for them to expire. For flows without a supported
   way to invalidate an individual link, such as password recovery or email
   verification, wait for the token to expire. Check the lifetime for each
   flow; there is no single safe waiting period for all links.

## Email configuration

By default, <code class="language-bash">smtp</code> flag is disabled, the email will be
printed to the console, which means that the emails will be shown in the stdout.

Note that if you plan to invite members to a team, it is recommended that you enable SMTP
as they will need to login to their account after receiving the invite link sent in an email.

There is one exception: with the `disable-email-verification` flag set, inviting an email
that already has a profile adds that user to the team directly, without sending any
invitation email and without requiring acceptance. Emails without an existing profile
still follow the normal invitation flow. See the
[`disable-email-verification` flag][11] description for more detail.

If you have an SMTP service, uncomment the appropriate settings section in
<code class="language-bash">docker-compose.yml</code> and configure those
environment variables.

Setting up the default FROM and REPLY-TO:

```bash
# Backend
PENPOT_SMTP_DEFAULT_REPLY_TO: Penpot <no-reply@example.com>
PENPOT_SMTP_DEFAULT_FROM: Penpot <no-reply@example.com>
```

Enable SMTP:

```bash
PENPOT_FLAGS: [...] enable-smtp

# Backend
PENPOT_SMTP_HOST: <host>
PENPOT_SMTP_PORT: 587
PENPOT_SMTP_USERNAME: <username>
PENPOT_SMTP_PASSWORD: <password>
PENPOT_SMTP_TLS: true
```

If you are not using SMTP configuration and want to log the emails in the console, you should use the following flag:

```bash
PENPOT_FLAGS: [...] enable-log-emails
```

Email bodies can contain sensitive information, such as verification and password reset links. Use this flag only where access to the logs is restricted.

### AWS SNS notifications

If you use AWS SNS to deliver email bounce or complaint notifications, configure `PENPOT_AWS_SNS_TOPIC_ARNS` on the backend with the allowed topic ARNs. Separate multiple ARNs with commas or whitespace:

```bash
PENPOT_AWS_SNS_TOPIC_ARNS: "arn:aws:sns:us-east-1:123456789012:bounces, arn:aws:sns:us-east-1:123456789012:complaints"
```

Configure the allow list before deploying this version. If the variable is absent or empty, Penpot starts but rejects notifications from all SNS topics.

Penpot uses Redis for best-effort deduplication of verified SNS notifications. After successful processing, it stores a completion marker for the topic and message ID with a TTL of at most 24 hours. Concurrent deliveries can both be processed, and Redis outages, timeouts, eviction, marker expiry, or a crash before the marker is stored can allow duplicate effects. Deduplication does not guarantee exactly-once processing.

## Valkey

The Valkey configuration is very simple, just provide a valid redis URI. Valkey is used
mainly for websocket notifications coordination.

```bash
# Backend
PENPOT_REDIS_URI: redis://localhost/0

# Exporter
PENPOT_REDIS_URI: redis://localhost/0
```

If you are using the official docker compose file, this is already configured.

## Demo environment

Penpot comes with facilities to create a demo environment so you can test the system quickly.
This is an example of a demo configuration:

```bash
PENPOT_FLAGS: disable-registration enable-demo-users enable-demo-warning
```

**disable-registration** prevents public registration in the platform, while
valid team invitations can still create accounts when password login is enabled.
**enable-demo-users** creates users with a default expiration time of 7 days, and
once expired they are completely deleted with all the generated content.
From the registration page, there is a link with a `Create demo account` which creates one of these
users and logs in automatically.
**enable-demo-warning** is a modal in the registration and login page saying that the
environment is a testing one and the data may be wiped without notice.

Another way to work in a demo environment is allowing users to register but removing the
verification process:

```bash
PENPOT_FLAGS: disable-email-verification enable-demo-warning
```

## Air gapped environments

The current Penpot installation defaults to several external proxies:
- to Github, from where the libraries and templates are downloaded
- to Google, from where the google-fonts are downloaded.

This is implemented as specific locations in the penpot-front Nginx. If your organization needs to install Penpot
in a 100% air-gapped environment, you can use the following configuration:

```bash
PENPOT_FLAGS: [...] enable-air-gapped-conf
```

When Penpot starts, it will leave out the Nginx configuration related to external requests. This means that,
with this flag enabled, the Penpot configuration will disable as well the libraries and templates dashboard and the use of Google fonts.

## Security headers

The frontend container always emits `X-Content-Type-Options`, `Referrer-Policy`,
`Permissions-Policy` and `X-Frame-Options`. Two additional headers are configurable.

### Content Security Policy

Penpot ships a Content Security Policy in **report-only** mode by default. In this mode
browsers report violations to the developer console but do not block anything, which makes
it safe to enable everywhere while the policy is being tuned.

```bash
PENPOT_CSP_MODE: report-only    # report-only (default) | enforce | disabled
```

The default policy is same-origin except for what the application genuinely requires:
`'wasm-unsafe-eval'` for the render engine, `'unsafe-inline'` styles for the inline style
attributes emitted by the UI, and `blob:`/`data:` for thumbnails, exports and fonts. The
external Google Fonts and GitHub templates endpoints do not need entries of their own
because they are reverse proxied by the frontend container.

The inline scripts of the pages served by the container are covered by sha256 hashes
generated during the frontend build, so they need no exception of their own.

One known source of violations remains, and it is the reason `enforce` is not yet the
default. The plugin runtime initialises on every page load, whether or not a plugin is
opened, and its sandbox needs `eval` to evaluate plugin code. Under the default policy
those calls are blocked: the application still loads, but the plugin system is degraded,
and opening a plugin additionally needs its remote host reachable from `connect-src` and
`frame-src`.

OIDC single sign-on needs no exception: the provider is reached by navigating away from
Penpot, which no directive of this policy governs, the response returns as a redirect, and
both discovery and the token exchange happen on the backend rather than in the browser.

#### Extending the policy

Most deployments need to add an origin rather than rewrite the policy: a plugin host, an
analytics endpoint, a corporate font server. Declare only the addition and the rest of the
default policy, hashes included, stays in place:

```bash
PENPOT_CSP_CONNECT_SRC_EXTRA: "https://analytics.example.com"
```

The extensible directives are `script-src`, `style-src`, `img-src`, `font-src`,
`connect-src` and `frame-src`. `base-uri`, `form-action`, `object-src` and
`frame-ancestors` are not extensible, since relaxing them removes the protection they
provide and no ordinary deployment needs to.

`PENPOT_CSP_REPORT_URI` adds a `report-uri` directive, which is how a deployment collects
violations from real traffic while the policy is still in report-only mode.

#### Running plugins under an enforcing policy

Plugins need four directives, and under enforcing mode a missing one fails quietly rather
than reporting an error. The symptoms are worth knowing: the sandbox refuses to start
without `script-src`, installing a plugin fails with a network error without
`connect-src`, its icon does not appear without `img-src`, and its interface stays blank
without `frame-src`.

```bash
PENPOT_CSP_SCRIPT_SRC_EXTRA: "'unsafe-eval'"
PENPOT_CSP_CONNECT_SRC_EXTRA: "https://plugins.example.com"
PENPOT_CSP_IMG_SRC_EXTRA: "https://plugins.example.com"
PENPOT_CSP_FRAME_SRC_EXTRA: "https://plugins.example.com"
```

`'unsafe-eval'` is required because the plugin sandbox evaluates plugin code, and it
applies to the whole application rather than to plugins alone. Note also that the plugin
runtime initialises on every page load whether or not a plugin is opened, so without it
the sandbox reports violations even on a deployment where nobody uses plugins.

Listing the origins explicitly restricts which plugins can run, which the browser then
enforces. A deployment that cannot know in advance where its users install plugins from
needs the permissive form instead:

```bash
PENPOT_CSP_SCRIPT_SRC_EXTRA: "'unsafe-eval'"
PENPOT_CSP_CONNECT_SRC_EXTRA: "https:"
PENPOT_CSP_IMG_SRC_EXTRA: "https:"
PENPOT_CSP_FRAME_SRC_EXTRA: "https:"
```

#### Replacing the policy

`PENPOT_CSP_POLICY` defines the whole policy and takes precedence, in which case the
variables above are ignored and a warning is logged at startup.

Be aware that this also replaces the generated hashes, which change on every build. A
deployment that pins the whole policy has to recompute them at each release or the
application stops loading, so prefer the extension variables unless you really need to
remove a directive or add one the variables above do not cover.

`upgrade-insecure-requests` is an example of the latter. To add it, read the policy the
container is currently serving and use it as the starting point:

```bash
curl -sI https://penpot.example.com/ | grep -i content-security-policy
```

Then set the whole thing, with the hashes taken from that output:

```bash
PENPOT_CSP_POLICY: "default-src 'self'; base-uri 'self'; object-src 'none'; frame-ancestors 'self'; form-action 'self'; manifest-src 'self'; script-src 'self' 'wasm-unsafe-eval' 'sha256-...' 'sha256-...'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self'; connect-src 'self' blob: data:; frame-src 'self'; worker-src 'self' blob:; media-src 'self' blob:; upgrade-insecure-requests"
```

Remember to repeat that step on every upgrade, since the hashes will have changed.

<p class="advice">
  Because of the above, <code class="language-bash">enforce</code> with the default policy
  suits deployments that do not use plugins. Anywhere else it needs a policy of your own.
</p>

### HTTP Strict Transport Security

HSTS is enabled automatically when `PENPOT_PUBLIC_URI` uses the `https` scheme, and
disabled otherwise. Override the header value directly to customise it, or set it to an
empty value to disable it:

```bash
PENPOT_HSTS_VALUE: "max-age=63072000; includeSubDomains; preload"
```

Note that `includeSubDomains` and `preload` affect every host under your domain and are
hard to roll back, so they are not enabled by default.

## High availability

The mechanisms for installing Penpot in HA depend largely on how each infrastructure is managed.
In this section, we mention the key factors to consider when replicating a Penpot installation:

The components that can be replicated are the `frontend`, the `backend`, the `exporter` and the `mcp`.
Replication management depends on the infrastructure, whether it's a load balancer or a Kubernetes deployment with HPA.

In a high-availability (HA) scenario, managing the state outside of replicas is crucial. This affects the following components:

- Database: Penpot typically operates with a single database instance. This database can also have a replica in case the primary instance fails.
- Valkey: Penpot only needs one Valkey instance to function correctly. Due to the nature of the data it manages, replication isn't even essential.
- User media storage: This should not be configured with local storage but rather with centralized storage, such as Kubernetes PVC or S3.

### Draining a backend instance

To restart one backend without affecting ongoing clients, take it out of the
load balancer first. From the backend REPL, run `(app.srepl.main/set-offline)`.
The `/readyz` endpoint then answers `503 OFFLINE`, so the load balancer stops
sending new requests to that instance while the requests already in flight
finish normally. Wait for the traffic to drop, restart the process, and the
instance comes back online on its own. To undo the drain without a restart,
run `(app.srepl.main/set-online)`. Drain one instance at a time.

## Backend

This section covers backend configuration variables. Some secret key settings also apply to other services, as noted below.

### Secret key

The backend requires a stable master key in `PENPOT_SECRET_KEY` or `PENPOT_SECRET_KEY_FILE`. It fails to start if the key is missing or blank; it does not generate or persist one. The backend derives keys for subsystems such as sessions and invitations from this master key. Keep the existing key across upgrades and restarts: changing it can invalidate existing sessions, invitations, and other tokens.

For a new installation, generate a random 512-bit key with:

```bash
python3 -c "import secrets; print(secrets.token_urlsafe(64))"
```

Store the result securely and provide it to the backend through `PENPOT_SECRET_KEY`, or set `PENPOT_SECRET_KEY_FILE` to a path readable by the backend process. If the direct variable is present, it takes priority over the file even when it is empty; an empty master key makes the backend fail to start.

**Security warning:** The included Docker Compose file sets `PENPOT_SECRET_KEY` to `change-this-insecure-key`. This is a public, insecure value. Replace it with a random secret in every service that must share the master key. For an existing installation, changing this value can invalidate existing tokens.

#### Service shared keys

The backend accepts independent shared keys for these services. Each direct variable also has the corresponding `_FILE` variant:

| Service | Backend direct variable | Backend file variable |
| --- | --- | --- |
| Exporter | `PENPOT_EXPORTER_SHARED_KEY` | `PENPOT_EXPORTER_SHARED_KEY_FILE` |
| Media processor | `PENPOT_MEDIA_PROCESSOR_SHARED_KEY` | `PENPOT_MEDIA_PROCESSOR_SHARED_KEY_FILE` |
| Admin Console | `PENPOT_ADMIN_CONSOLE_SHARED_KEY` | `PENPOT_ADMIN_CONSOLE_SHARED_KEY_FILE` |
| Nexus | `PENPOT_NEXUS_SHARED_KEY` | `PENPOT_NEXUS_SHARED_KEY_FILE` |

If a service key is not set, the backend derives it from the master key. An explicit service key must match between the backend and its consumer. Prefer an independent service key over giving a consumer the master key: access to the master exposes all keys derived from it. Check each other service's own configuration for its supported variables; the backend's support does not imply that every consumer supports the same file variables.

Exporter and media processor accept their respective direct and `_FILE` service variables shown above. When neither is present, they can derive their service key from `PENPOT_SECRET_KEY` or `PENPOT_SECRET_KEY_FILE`. They need access to the master key only when derivation is required. A present direct service variable takes priority over its file and the master, even if empty or whitespace-only. A blank explicit service key disables it on the backend; exporter fails to start with a blank explicit key, while media processor starts without a shared key and rejects protected requests. Media processor also rejects protected requests if no key source is configured.

For each key, a present direct variable takes priority over its `_FILE` variable, even when blank. When used, key files must be readable regular files of at most 4096 bytes. An empty master file path, a missing or invalid file, or a file whose content becomes empty causes a startup error when that source is selected. Exporter and media processor treat an empty service key file path as unset; the backend rejects it if selected. A consumer ignores the master file when it has a higher-priority service key or direct master key. File paths must exist and be readable inside each process or container that uses them; configure the backend and consumer separately.

The backend, exporter, and media processor remove Unicode whitespace and the byte order mark `U+FEFF` from key file contents. This covers `U+0009–U+000D`, `U+0020`, `U+0085`, `U+00A0`, `U+1680`, `U+2000–U+200A`, `U+2028`, `U+2029`, `U+202F`, `U+205F`, and `U+3000`. They apply this rule to file contents, not direct environment variables. For Admin Console and Nexus, configure the same key without whitespace on both sides; do not assume the consumer normalizes files in the same way.

### Session expiration

__Since version 2.19.0__

User sessions are stored server-side and expire on two independent conditions: an
**idle timeout** and an **absolute maximum lifetime**. Both are backend only.

```bash
# Backend
# Idle timeout: the session stops working after this much inactivity.
# Default: 168h
PENPOT_AUTH_TOKEN_COOKIE_MAX_AGE: 168h

# Absolute maximum lifetime from the moment the session was created,
# regardless of activity. Default: 720h
PENPOT_AUTH_TOKEN_COOKIE_MAX_AGE_ABSOLUTE: 720h
```

Durations use the `<number><unit>` form with hour, minute or second units,
for example `168h`, `30m` or `90s` (day units like `7d` are not accepted).

While a user is active the session is automatically renewed every 6 hours (not
configurable). Renewal extends the cookie, but never the absolute maximum. The
backend checks the idle timeout on every request, measured from the last
renewal: once it passes, the session stops working at once, even for a copied
token. A daily task (`session-gc`) then deletes the sessions that have exceeded
either window. Legacy v1 sessions and the old `http_session` table are no
longer used.

Sessions created before 2.19.0 carry no `:exp` in their token; they are still
removed by the 30-day `created_at` cleanup and acquire `:exp` on their next
renewal.

The `secure` and `same-site` attributes of the session cookie are controlled by
the `disable-secure-session-cookies`, `strict-session-cookies` and `enable-cors`
flags, and by whether `PENPOT_PUBLIC_URI` is served over HTTPS. See
[Penpot URI](#penpot-uri).

### Database

Penpot only supports PostgreSQL and we highly recommend >=15 version. If you are using official
docker images this is already solved for you.

Essential database configuration:

```bash
# Backend
PENPOT_DATABASE_USERNAME: penpot
PENPOT_DATABASE_PASSWORD: penpot
PENPOT_DATABASE_URI: postgresql://127.0.0.1/penpot
```

The username and password are optional. These settings should be compatible with the ones
in the postgres configuration:

```bash
# Postgres
POSTGRES_DATABASE: penpot
POSTGRES_USER: penpot
POSTGRES_PASSWORD: penpot
```

#### Connection pool

The backend keeps a pool of database connections. Its size can be tuned with:

```bash
# Backend
PENPOT_DATABASE_MIN_POOL_SIZE: 0
PENPOT_DATABASE_MAX_POOL_SIZE: 60
```

The values above are the defaults. The pool keeps at least `MIN_POOL_SIZE` idle
connections open and never opens more than `MAX_POOL_SIZE`, growing only under load
and closing idle connections after two minutes. A minimum larger than the maximum is
capped at the maximum.

If the PostgreSQL server is shared with other applications, make sure
`PENPOT_DATABASE_MAX_POOL_SIZE` plus the connections used by everything else stays below
the server's `max_connections` (100 by default).

#### Prepared statement cache

__Since version 2.20.0__

The driver keeps two things per connection: a cache of parsed queries and, once a query
runs enough times, a statement prepared in the server whose plan the server can reuse.
Both are on by default; you only need these settings to tune them or to turn them off:

```bash
# Backend
PENPOT_DATABASE_PREPARED_STATEMENT_CACHE_THRESHOLD: 5
PENPOT_DATABASE_PREPARED_STATEMENT_CACHE_QUERIES: 256
PENPOT_DATABASE_PREPARED_STATEMENT_CACHE_SIZE: 5242880
```

The values above are the driver defaults. `PENPOT_DATABASE_PREPARED_STATEMENT_CACHE_THRESHOLD`
is how many times a query runs on a connection before the driver prepares it server-side:
`-1` prepares it from the first execution and forces binary transfer, and `0` stops the
driver from preparing statements in the server. The cache of parsed queries stays in use
with the threshold at `0`: the connection caches up to
`PENPOT_DATABASE_PREPARED_STATEMENT_CACHE_QUERIES` queries, using at most
`PENPOT_DATABASE_PREPARED_STATEMENT_CACHE_SIZE` bytes per connection (the size is rounded
up to whole MiB for the driver), and setting either of those two to `0` disables the
cache. With 60 connections, the ceiling is 60 × the size. Leave a variable unset and the
driver default applies. A parameter of the same name in `PENPOT_DATABASE_URI`, such as
`?prepareThreshold=0`, takes precedence over these variables.

### Storage

Storage refers to storing the user uploaded different objects in Penpot (assets, file data,...).

Objects storage is implemented using "pluggable" backends. Currently there are two
backends available: <code class="language-bash">fs</code> and <code class="language-bash">s3</code> (for AWS S3).

__Since version 2.11.0__
The configuration variables related to storage has been renamed, `PENPOT_STORAGE_ASSETS_*` are now `PENPOT_OBJECTS_STORAGE_*`.
`PENPOT_ASSETS_STORAGE_BACKEND` becomes `PENPOT_OBJECTS_STORAGE_BACKEND` and its values now are `fs` and `s3` instead of `assets-fs` or `assets-s3`.

#### FS Backend (default)

This is the default backend when you use the official docker images and the default
configuration looks like this:

```bash
# Backend
PENPOT_OBJECTS_STORAGE_BACKEND: fs
PENPOT_OBJECTS_STORAGE_FS_DIRECTORY: /opt/data/objects
```

The main downside of this backend is the hard dependency on nginx approach to serve files
managed by an application (not a simple directory serving static files). But you should
not worry about this unless you want to install it outside the docker container and
configure the nginx yourself.

In case you want understand how it internally works, you can take a look on the [nginx
configuration file][4] used in the docker images.

#### AWS S3 Backend

This backend uses AWS S3 bucket for store the user uploaded objects. For use it you should
have an appropriate account on AWS cloud and have the credentials, region and the bucket.

This is how configuration looks for S3 backend:

```bash
# Backend
AWS_ACCESS_KEY_ID: <you-access-key-id-here>
AWS_SECRET_ACCESS_KEY: <your-secret-access-key-here>
PENPOT_OBJECTS_STORAGE_BACKEND: s3
PENPOT_OBJECTS_STORAGE_S3_REGION: <aws-region>
PENPOT_OBJECTS_STORAGE_S3_BUCKET: <bucket-name>

# Optional if you want to use it with non AWS, S3 compatible service:
PENPOT_OBJECTS_STORAGE_S3_ENDPOINT: <endpoint-uri>
```

<p class="advice">
These settings are equally useful if you have a Minio storage system.
</p>

#### Permanent storage cleanup

`storage-gc-deleted` removes objects already marked for deletion in batches. If one or more deletions fail, Penpot keeps all the database records for that batch and continues with later batches. The next run retries the failed batch, including objects already removed. `penpot_storage_gc_deleted_objects_total` counts only deletions that commit.

When upgrading from a version that does not handle partial storage deletions, pause `storage-gc-deleted` scheduling and do not start manual runs. Let active runs finish or stop the old workers that run them. Do not resume the job until all workers that can pick it up have been updated and no old manual run is still active.

#### Incomplete upload cleanup

`storage-gc-pending` reclaims uploads that are at least 24 hours old and still pending. It skips uploads that hold a row lock and keeps the database record when physical deletion fails, so it can retry on the next run. Pending uploads and deletions hold a database connection while they wait for storage. They suspend PostgreSQL's idle-transaction timeout for those transactions only; storage I/O timeouts still apply. This does not reconcile an S3 write that completes after the uploader loses its PostgreSQL connection and row lock.

When upgrading from `storage-pending-gc`:

1. Pause the old scheduler and stop manual invocations. Let old runs finish, including runs that already removed their database rows but are still deleting blobs. Once no old runner can claim more work, cancel any remaining queued jobs with the old name. The new sweep visits the same pending rows, so do not requeue them.
2. Drain old uploads and update all backends that can upload objects or consume the cleanup queue. Start updated instances with `disable-backend-worker` in `PENPOT_FLAGS` if any old worker or uploader is still running.
3. Re-enable workers and manual cleanup only once all old workers, cleanup runs and uploads have stopped. Old runners do not recognize `storage-gc-pending`, and updated runners do not recognize `storage-pending-gc`.

### File Data Storage

__Since version 2.11.0__

`PENPOT_DEFAULT_BLOB_VERSION` selects the format for new persisted blobs: `4` is the default (Fressian with Zstd); `5` uses Fressian with LZ4. The backend reads both formats regardless of the write setting and rejects versions 1–3. This setting does not select a storage backend or convert existing blobs. See the [stored-data upgrade check](/technical-guide/getting-started/docker/#check-stored-data-before-upgrading-to-a-backend-that-requires-blob-v4-or-v5).

You can change the file data storage backend with `PENPOT_FILE_DATA_BACKEND` environment variable. Possible values are:

- `db`: the default. Stores the file data on an specific table.
- `storage`: stores the file data using the objects storage system (S3 or FS, depending on which one is configured)

The `legacy-db` value is still accepted as a **read-only** alias for the payloads written by versions before 2.11.0: the backend reads them, but it no longer writes file data there. **If you upgrade a deployment with `PENPOT_FILE_DATA_BACKEND=legacy-db`, remove the variable (or set it to `db`) before the upgrade**: the backend reads `legacy-db` as `db` and logs a warning, so saves keep working, but remove the variable anyway so the deployment does not claim a read-only backend.

Tiered file data storage can move inactive file data from the database to object storage. Automatic offload is paused while the legacy `file-gc` job is paused. On builds that schedule offload, enable it with the `enable-tiered-file-data-storage` flag and use `db` as the file data storage backend.

```bash
# Backend
PENPOT_FLAGS: [...] enable-tiered-file-data-storage
PENPOT_FILE_DATA_BACKEND: db
```

Once enabled, the offload job handles one file per run in a single transaction. It skips locked or deleted files and selects only rows stored in PostgreSQL with no deletion deadline. A system snapshot with a future deadline can still be opened but is not offloaded. If a selected row changes or disappears before offload can attach the upload, the job leaves that row alone and storage GC can reclaim the unused upload. If storage GC marks the upload first, offload keeps the PostgreSQL copy.

`penpot_file_data_offload_rows_total` and `penpot_file_data_offload_bytes_total` count only moves that commit (label `type="main|snapshot|fragment|revision"`). `penpot_file_data_offload_timing_ms` measures the run (label `result="ok|skip|error"`). A run can report `ok` even if individual rows lost eligibility or there was nothing to move.

When upgrading from a version that does not coordinate file data writes with `storage-gc-touched`, stop and drain old runs of that job, including manual runs. Keep the job paused until every backend that can write file data to object storage and every worker that can run the job has been updated, and all old writes have finished. Turning off tiered offload alone does not stop direct writes when `PENPOT_FILE_DATA_BACKEND=storage`.

#### Fragment cleanup

If `file-fragments-gc` finds file history that has not been indexed, it marks no fragments and completes with `waiting-for-index`. It requests indexing. If the file has no durable pending check or reconciliation is disabled, it also schedules another pass in one minute unless a pass is already queued in `new` state. That pass keeps its scheduled time. Waiting does not use the worker's retry budget; actual failures still do.

For files with a durable pending check, `reconcile-file-fragments-gc` scans due checks once a minute in bounded batches. It waits at least five minutes between scheduling attempts for the same check and honors the file's inactivity deadline. It leaves existing save jobs in `new` state at their scheduled time and does not queue another recovery job while one is active. A pending check survives failed or aborted jobs, incomplete coverage, and recoverable trash. Only a successful pass that did not hit the candidate limit can clear the check it read. Permanent file deletion removes it. There is no global backfill, and installing the reconciler does not create pending checks for past changes.

Apply database migration `0162-add-file-fragment-gc-pending` before starting updated workers. To schedule the reconciler, add `enable-file-fragments-gc-reconciliation` to `PENPOT_FLAGS` on workers for the tenant's `cron` and `default` queues after all `cron` runners recognize the new job. An older runner fails it with `no-job-definition`. Enable producers of pending checks only after the `default` runners support the generation in the fragment cleanup result and can confirm it. Removing the reconciliation flag stops recovery without dropping pending checks or changing the normal follow-ups from saves. Disabling `feature-fdata-pointer-map` also stops marking.

With `enable-file-snapshots-purged-audit`, `objects-gc` records snapshot history purges in the same transaction that deletes the history. Marking a snapshot for deletion or deleting only its payload does not trigger a check. The `file-change-refs` consumer records pending checks even when pointer maps are off. With pointer maps on, it also tries to schedule a due check without moving an existing save job. If a file is locked, the consumer retries that batch without advancing its cursor.

Enable the purge producer only after the reconciler is deployed, every writable worker that can run `file-change-refs` is updated, and all old `objects-gc` runs, including manual ones, have finished. An older consumer ignores the event but advances the shared cursor (ID `5`). Disabling pointer maps or draining HTTP traffic does not stop that consumer. For rollback, disable the purge producer and drain its runs, let the updated consumer commit through the last purge event before restarting older consumers, and keep the pending table.

With `enable-file-read-migration-gc-audit`, a `get-file` request that persists a migration and drops fragment references asks for a cleanup check. Ordinary reads, `304 Not Modified` responses, and migrations that do not persist or that keep all fragment references do not request one. The request still uses the existing audit event, which is written after the migration commits. An audit failure can lose the signal while leaving the migration in place.

Before enabling the read migration flag on web instances, update all workers that can advance cursor `5` and set up reconciliation. This order also applies if snapshot purge events are disabled. For rollback, turn off the read producer, let its in-flight requests finish, and let an updated consumer catch up before restarting older consumers.

During a mixed-version rollout, workers with an older implementation of `file-fragments-gc` still consume retries when they find missing history coverage. Older result validators do not accept `waiting-for-index`. Rescheduling does not repair the index or bypass the coverage check.

### File revision retention

Penpot keeps new save revisions and their payloads while a file is active or can still be restored from the trash. A retained revision carries no deletion date: it follows the file. Sending the file to the trash marks the file, not its retained revisions; the collector removes them only when the file enters permanent purge. A manual version also follows the file, while an automatic version keeps its own retention. Restoring the file does not extend either deadline or bring back an expired or deleted version. For data written before the upgrade, `0161-clear-legacy-trash-dates` and restore treat a child date equal to the file's trash date as inherited and preserve distinct version dates. The old schema did not record the date's origin, so equality cannot prove it.

Retention does not require a flag. For a stop-start upgrade, the migration runner applies `0160-ensure-file-change-kind-and-revision-uniqueness` under an exclusive lock; its limit is 64 MiB across the `file_change` partitions, including indexes. `0161-clear-legacy-trash-dates` applies the legacy date correction and has a 256 MiB limit across the `file_data` and `file_change` partitions. `0163-require-file-change-kind` replaces the snapshot quota index. Budget time for all pending steps. For large instances, use `operations/2.21.0-unified.md` to prepare the migration without running the large scans and index builds under the startup lock.

Enable `file-catch-up` for production with `enable-file-catch-up` in `PENPOT_FLAGS` after verifying the semantic writers, retention and save backlog contract. With the flag off, an editor that misses a restore notification can remain stale. A save with the previous `vern` is rejected.

Legacy `update-file` clients can receive a `:lagged` list with the whole retained history after their revision; it has no size cap. The `penpot_rpc_update_file_lagged_bytes` histogram reports how many bytes each such response returns. The `update-file-v2` path does not return that list.

New save revisions store an ordered list of the accepted commits in `file_data`. Each commit records its redo operations, its ID, the base revision reported by the editor when available, its undo group when known, and any tags that identify derived work such as reflow or repair. Penpot does not store the editor's undo operations. The flat redo list remains available to legacy `update-file` clients and to `file-catch-up`; the new payload does not rewrite existing history.

The legacy `file-gc` pipeline stays paused. Cron does not schedule it, and queued `file-gc-scheduler` and `file-gc` jobs finish without changing files. Background repair and scheduling of `offload-file-data` through that pipeline remain paused. The separate `file-fragments-gc` job marks unused fragments with complete history coverage; `objects-gc` and storage GC still purge eligible data.

### Autosave

By default, Penpot stores manually saved versions indefinitely; these can be found in the History tab and can be renamed, restored, deleted, etc. Additionally, the default behavior of on-premise instances is to not keep automatic version history. This automatic behavior can be modified and adapted to each on-premise installation with the corresponding configuration.

Starting in 2.21.0, a file can have only one snapshot (a saved copy) per revision. In the new frontend, when you choose **Save version** again without changing the file, Penpot reuses an equivalent manual version without renaming it or opening History; a user version never changes owner or label. If an equivalent automatic version is available, including an operator backup, **Save version** makes it manual, subject to the usual permissions and quota. Operator backups are stored as retained automatic versions, with their label, and appear in History; a file whose revision already has a user version is reported by the team backup and can be restored by ID. A Save version that reuses an operator backup turns it into the user's version and consumes the operator label: the team restore by label no longer finds that revision, so restore it by ID, and taking the team backup again on the same revision reports the file as existing until it advances. Legacy administrative rows remain readable and restorable. If a snapshot already occupies that revision but differs from the current state, is deleted or expired, or is missing its data, **Save version** reports a conflict and leaves the snapshot untouched.

Restoring a version or repairing a file no longer saves a copy of its previous state. Existing versions and periodic snapshots remain available under the same retention rules. During a restore, the server reads the current revision and checks it again after locking the file. If another save advances the revision between those checks, the restore stops without overwriting the new edit. If there is no saved version of the state you are replacing, revision retention does not guarantee that you can restore it.

Files also store an explicit catch-up boundary when they are created, imported, duplicated or restored. The incremental catch-up endpoint requires that boundary before it serves a range; without it, it asks the client to reload. The `file-catch-up` feature flag is off by default; the production prerequisite is described in File revision retention above.

A batch restore from the trash skips a file if required data is missing or confirmed truncated, or if a pointer has invalid metadata. The skipped file stays in the trash, and other recoverable files can still be restored. If storage times out or the operation is interrupted, the whole batch fails without restoring any files.

Once the file enters permanent purge, it cannot be restored. The purge also removes its media and thumbnails, even if those rows have no deletion date of their own. This does not change when a file becomes eligible for permanent purge or remove storage objects still referenced by another file. A media or thumbnail upload that finishes after the file was deleted cannot attach its object to the file. Storage cleanup handles the object if no other reference uses it.

<p class="advice">
You need to be very careful when configuring automatic versioning, as it can significantly impact the size of your database. If you configure automatic versioning, you'll need to monitor this impact; if you're unsure about this management, we recommend leaving the default settings and using manual versioning.
</p>

With automatic versioning enabled, a save can take a snapshot of the previous state when the stored revision number is a multiple of 20 or the file has not changed for more than 3 hours. It does not create another snapshot if that revision already has one. The interval counts revisions, not save requests. The time limit is checked on save; it does not create snapshots on a timer.

Enable automatic versioning and set these variables only if you want to override the defaults. For example, this configuration uses an interval of 5 revisions and a time limit of 1 hour:

```bash
PENPOT_FLAGS: [...] enable-auto-file-snapshot               # Enable automatic version saving

# Backend
PENPOT_AUTO_FILE_SNAPSHOT_EVERY: 5
PENPOT_AUTO_FILE_SNAPSHOT_TIMEOUT: "1h"
```

Setting custom values for auto-file-snapshot does not change the behaviour for manual versions.

### ImageMagick Resource Limits

Penpot uses ImageMagick for image processing (thumbnail generation, MIME detection, dimension extraction).
You can configure resource limits for ImageMagick child processes to prevent a single image operation
from consuming unbounded server resources.

These environment variables override the default resource limits passed to ImageMagick via `MAGICK_*`
environment variables. They can make limits tighter than the Docker `policy.xml` but never looser.

```bash
# Backend
PENPOT_IMAGEMAGICK_THREAD_LIMIT: 2
PENPOT_IMAGEMAGICK_MEMORY_LIMIT: 256MiB
PENPOT_IMAGEMAGICK_MAP_LIMIT: 512MiB
PENPOT_IMAGEMAGICK_AREA_LIMIT: 128MP
PENPOT_IMAGEMAGICK_DISK_LIMIT: 1GiB
PENPOT_IMAGEMAGICK_TIME_LIMIT: 30
PENPOT_IMAGEMAGICK_WIDTH_LIMIT:
PENPOT_IMAGEMAGICK_HEIGHT_LIMIT:
```

| Variable | Default | Description |
|----------|---------|-------------|
| `PENPOT_IMAGEMAGICK_THREAD_LIMIT` | `2` | Max threads per ImageMagick process |
| `PENPOT_IMAGEMAGICK_MEMORY_LIMIT` | `256MiB` | Max heap memory per process |
| `PENPOT_IMAGEMAGICK_MAP_LIMIT` | `512MiB` | Max memory-mapped area (disk-backed pixel cache) |
| `PENPOT_IMAGEMAGICK_AREA_LIMIT` | `128MP` | Max total pixels (128 megapixels ≈ 11584×11096) |
| `PENPOT_IMAGEMAGICK_DISK_LIMIT` | `1GiB` | Max pixel cache on disk |
| `PENPOT_IMAGEMAGICK_TIME_LIMIT` | `30` | Max seconds per ImageMagick operation |
| `PENPOT_IMAGEMAGICK_WIDTH_LIMIT` | *(not set)* | Max width in pixels |
| `PENPOT_IMAGEMAGICK_HEIGHT_LIMIT` | *(not set)* | Max height in pixels |

The Docker image also includes a `policy.xml` that acts as a hard ceiling — these env vars
cannot exceed the limits set in `policy.xml`. The policy also blocks dangerous coders (PS,
EPS, PDF, XPS) that invoke Ghostscript.

### Import limits

Penpot checks every `.penpot` file it imports against a set of limits, so that a single import cannot exhaust the server's memory or disk. When a file exceeds one, the import fails and the import dialog names the limit and its value.

The browser uploads each file in 25 MiB chunks. The backend accepts a set number of chunks per upload, which caps the size of a single `.penpot` file:

```bash
# Backend
PENPOT_QUOTES_UPLOAD_CHUNKS_PER_SESSION: 20   # 20 x 25 MiB = 500 MiB per file
```

Once the file is uploaded, the backend checks its content. Sizes are in bytes and count the uncompressed content:

```bash
# Backend
PENPOT_BINFILE_IMPORT_MAX_TEXT_ENTRY_SIZE: 20971520     # 20 MiB
PENPOT_BINFILE_IMPORT_MAX_TEXT_TOTAL_SIZE: 524288000    # 500 MiB
PENPOT_BINFILE_IMPORT_MAX_BINARY_ENTRY_SIZE: 104857600  # 100 MiB
PENPOT_BINFILE_IMPORT_MAX_ZIP_ENTRIES: 500000
```

| Variable | Default | Description |
|----------|---------|-------------|
| `PENPOT_BINFILE_IMPORT_MAX_TEXT_ENTRY_SIZE` | `20971520` (20 MiB) | Max size of one design data entry: a shape, page, component, color, typography or the token set |
| `PENPOT_BINFILE_IMPORT_MAX_TEXT_TOTAL_SIZE` | `524288000` (500 MiB) | Max size of all the design data in one `.penpot` file, including the libraries exported with it |
| `PENPOT_BINFILE_IMPORT_MAX_BINARY_ENTRY_SIZE` | `104857600` (100 MiB) | Max size of one image or other media object |
| `PENPOT_BINFILE_IMPORT_MAX_ZIP_ENTRIES` | `500000` | Max number of entries in the `.penpot` archive. Each shape is one entry, so this is close to a limit on layers |

Raise a limit only as far as your server's memory allows: the import reads each design data entry into memory. These limits apply to the current `.penpot` format. Files in the deprecated v1 format keep a fixed 100 MiB limit per media object.

## Frontend

In comparison with backend, frontend only has a small number of runtime configuration
options, and they are located in the <code class="language-bash">\<dist>/js/config.js</code> file.

If you are using the official docker images, the best approach to set any configuration is
using environment variables, and the image automatically generates the <code class="language-bash">config.js</code> from
them.

In case you have a custom setup, you probably need to configure the following environment
variables on the frontend container:

To connect the frontend to the exporter and backend, you need to fill out these environment variables.

```bash
# Frontend
PENPOT_BACKEND_URI: http://your-penpot-backend:6060
PENPOT_EXPORTER_URI: http://your-penpot-exporter:6061
```

These variables are used for generate correct nginx.conf file on container startup.

### Exporter

The exporter uses this variable:

```bash
# Exporter
PENPOT_INTERNAL_URI: http://penpot-frontend:8080
```

- `PENPOT_INTERNAL_URI`: The URI used by the exporter's headless browser to
  communicate with the frontend (internal Docker network). Defaults to
  `PENPOT_PUBLIC_URI` if not set. The default value
  `http://penpot-frontend:8080` used in the docker-compose is a good default and
  it is recommended to keep it unchanged.

**Beta, new render engine (WebGL):** when you run more than one exporter, give
each one its own name and keep it across restarts and upgrades. An exporter
uses it to cancel only its own unfinished exports when it restarts:

```bash
# Exporter
PENPOT_EXPORTER_REPLICA_ID: exporter-1
```

### MCP

The MCP server lets AI agents read and edit Penpot files. It runs as a separate
`penpot-mcp` container, and the frontend proxies the requests to it. Enable it with
the corresponding flag:

```bash
PENPOT_FLAGS: [...] enable-mcp
```

With the flag enabled, the frontend container uses these variables to locate the MCP
server:

```bash
# Frontend
PENPOT_MCP_URI: http://penpot-mcp:4401
PENPOT_MCP_URI_WS: http://penpot-mcp:4402
```

- `PENPOT_MCP_URI`: The URI of the MCP server, used for the Streamable HTTP
  endpoint.
- `PENPOT_MCP_URI_WS`: The URI of the MCP server used for the websocket connection.

The defaults match the service name used in the official `docker-compose.yaml`. Change
them only if your MCP service has a different name or listens on other ports. Both
variables are ignored when the `enable-mcp` flag is not set.

#### MCP feedback

Agents can email feedback about Penpot MCP to an inbox you choose, through the
`submit_feedback` tool. Set the backend URI on the MCP container to offer the tool,
and the inbox on the backend to accept the emails:

```bash
# MCP
PENPOT_MCP_BACKEND_URI: http://penpot-backend:6060/

# Backend
PENPOT_MCP_FEEDBACK_EMAIL: mcp-feedback@example.com
```

- `PENPOT_MCP_BACKEND_URI`: The URI the MCP server uses to reach the backend. When
  unset, the MCP server does not offer the tool.
- `PENPOT_MCP_FEEDBACK_EMAIL`: The address that receives the feedback. When unset,
  the backend rejects submissions.

The backend accepts feedback when the `enable-mcp` or `enable-access-tokens` flag is
set, and sends it through the [email configuration](#email-configuration). Each
email carries the name and email address of the user who sent it, and uses that
address as reply-to.

#### MCP sign-in

MCP clients with OAuth support can connect with the URL
`https://<your-penpot-domain>/mcp/stream`, without a key. The client opens Penpot
in the browser, the user allows access, and Penpot gives the client the user's MCP
key. This is off by default. Turn it on by setting the public URL of the
authorization service on the MCP container:

```bash
# MCP
PENPOT_MCP_AUTH_URI: https://penpot.example.com/api/mcp/oauth
```

- `PENPOT_MCP_AUTH_URI`: Your Penpot public URI followed by `/api/mcp/oauth`. It
  must use HTTPS and have no credentials, query or fragment. When unset, clients
  must add the key to the URL as `userToken`.

The MCP server must run in multi-user mode, which the official `penpotapp/mcp`
image does by default. The server does not start if the value is invalid, and it
logs at startup whether sign-in is on.

The frontend container forwards the sign-in requests to the backend. If your proxy
sends `/api/` straight to the backend instead, send
`/.well-known/oauth-authorization-server/api/mcp/oauth` to the backend too.

Clients that already add the key to the URL keep working with sign-in on.

### Internal resolver

The frontend container resolves the backend, exporter and MCP service names with the
DNS servers listed in its `/etc/resolv.conf`. If that autodetection does not work for
your setup, set the resolver explicitly:

```bash
# Frontend
PENPOT_INTERNAL_RESOLVER: 127.0.0.11
```

- `PENPOT_INTERNAL_RESOLVER`: The DNS server nginx uses to resolve the internal service
  names. Defaults to the nameservers found in `/etc/resolv.conf`. `127.0.0.11` is the
  embedded Docker DNS server; use the address of your own resolver on other setups.

### Nginx workers

The frontend container sizes its nginx workers from the CPUs it can use, its CPU quota or
its cpuset, when they are fewer than the CPUs of the host. Otherwise it starts one worker
per CPU of the host. Each worker reserves the memory for all its connections when it
starts, so tune these if the frontend uses more memory than you expect:

```bash
# Frontend
PENPOT_HTTP_SERVER_WORKER_PROCESSES: 2
PENPOT_HTTP_SERVER_WORKER_CONNECTIONS: 2048
```

- `PENPOT_HTTP_SERVER_WORKER_PROCESSES`: Number of nginx worker processes, a positive
  integer or `auto` for one per host CPU. Defaults to the CPUs the container can use, with
  the quota rounded up, or `auto` when it has no limit.
- `PENPOT_HTTP_SERVER_WORKER_CONNECTIONS`: Maximum simultaneous connections per worker,
  a positive integer. Defaults to `65535`, which takes about 30 MB of memory per worker.

The container refuses to start if either value is not valid.

## Other flags

There are other flags that are useful for a more customized Penpot experience. This section has the list of the flags meant
for the user:

- <code class="language-bash">enable-cors</code>: Enables the default cors cofiguration that allows all domains
  (this configuration is designed only for dev purposes right now)
- <code class="language-bash">enable-backend-api-doc</code>: Enables the <code class="language-bash">/api/doc</code>
  endpoint that lists all rpc methods available on backend
- <code class="language-bash">disable-login-with-password</code>: allows disable password based login form
- <code class="language-bash">enable-mcp</code>: Enables the MCP server integration, so AI agents can
  read and edit Penpot files. It also makes the frontend proxy the MCP endpoints to the
  <code class="language-bash">penpot-mcp</code> service. Check the [MCP section][8] to get more detail.
- <code class="language-bash">enable-prepl-server</code>: enables PREPL server, used by manage.py and other additional
  tools to communicate internally with Penpot backend. Check the [CLI section][5] to get more detail.
- `disable-email-verification`: skips the email verification step on registration, making
  newly registered profiles active immediately without any verification email. It also
  changes the team invitation flow: inviting an email that already has a profile adds that
  user to the team directly, without sending an invitation email (check the
  [email configuration section][10] for more detail). Note that registering with an email
  that already has an inactive profile is rejected as "email already exists" while this
  flag is set. Not recommended for production environments.

__Since version 1.13.0__

- <code class="language-bash">enable-log-invitation-tokens</code>: for cases where you don't have email configured, this
  will log to console the invitation tokens.

__Since version 2.0.0__

- <code class="language-bash">disable-onboarding</code>: disables the onboarding modals.
- <code class="language-bash">disable-dashboard-templates-section</code>: hides the templates section from dashboard.
- <code class="language-bash">enable-webhooks</code>: enables webhooks. More detail about this configuration in [webhooks section][6].
- <code class="language-bash">enable-access-tokens</code>: enables access tokens. More detail about this configuration in [access tokens section][7].
- <code class="language-bash">disable-google-fonts-provider</code>: disables the google fonts provider.
- <code class="language-bash">enable-link-preview</code>: enables Open Graph link previews for shared links.
  File names and dashboard thumbnails become readable by anyone holding the link, so only enable
  it if you accept that trade-off. More detail in the [link previews page][9].

[1]: /technical-guide/getting-started#configure-penpot-with-elestio
[2]: /technical-guide/getting-started#configure-penpot-with-docker
[3]: /technical-guide/developer/common#dev-environment
[4]: https://github.com/penpot/penpot/blob/main/docker/images/files/nginx.conf
[5]: /technical-guide/getting-started/docker#using-the-cli-for-administrative-tasks
[6]: /technical-guide/integration/#webhooks
[7]: /technical-guide/integration/#access-tokens
[8]: /mcp/
[9]: /technical-guide/developer/subsystems/link-preview/
[10]: /technical-guide/configuration/#email-configuration
[11]: /technical-guide/configuration/#other-flags
