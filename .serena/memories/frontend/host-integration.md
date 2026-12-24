# External host integration

- The SaaS host can inject `globalThis` hooks consumed by `app.config`. Treat them as an external API: absence of in-repo callers is not evidence that a hook is dead. In particular, preserve `external-feature-flag` as the A/B test seam.
- `frontend/resources/templates/index.mustache` loads the callback registry stub before `config.js` so the host can register named callbacks during config evaluation. The CLJS fallback in `app.config` must preserve a registry or registration function already supplied by the host or stub.
- `app.main.data.event` forwards audit events after `make-event` via the named callbacks. Keep this boundary vendor-agnostic; don't add a vendor SDK to Penpot to deliver a host event.

## Webapp status for the MCP desktop app

- The optional Electron desktop app hosts the Penpot webapp so agents can work in the background through the local MCP server (see `mem:mcp/dedicated-app`).
- The desktop app needs to know when to show a hidden tab for login, even before the MCP plugin connects.
  - `app.main.host` exposes each tab’s status through the read-only `window.penpotHost` API before login and plugin startup.
  - Use status snapshots and subscriptions to keep the host independent of the frontend’s internal store.
