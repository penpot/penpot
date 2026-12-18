# Penpot desktop app for local MCP

## Design goals

- Let agents work in Penpot without asking the user to keep a browser tab active or connect the plugin manually.
  - Agents can open additional Penpot instances as needed.
  - Background tabs must stay responsive even without keyboard or mouse activity.
- Use Electron to run the regular Penpot webapp on the user’s machine.
  - Preserve full JavaScript execution, live shape proxies and the editor’s rendering and export capabilities.
  - Keep the cost of a persistent execution environment per tab off the backend.
- Give users access to the same editor the agent is working in.
  - Users can inspect and edit designs at any time, even when the app starts in the tray.

## App and tab lifetime

- Desktop mode is optional. The local MCP server starts or reuses the app, which can outlive the server.
  - A running app uses one Penpot URL, one loopback WebSocket endpoint and at most one status callback.
  - On server restart, replace the callback without opening, selecting or reloading tabs. Reject a different Penpot URL or WebSocket endpoint to keep existing sessions on their original server.
  - A manual launch reveals the running app and preserves its server callback.
  - A user can quit the app independently, so `desktop_open_tab` must also handle launching it.
- Tabs share a persistent login profile. Each tab has its own JavaScript environment.
  - Disable background throttling for every Penpot view. Keep the view alive when hiding it.
  - Reloading a tab destroys closures and live proxies. Reconnect the plugin in place.

## Local connection

- The webapp consumes `?mcp=local` and the optional loopback `mcp-ws` endpoint before authentication redirects.
  - Strip both parameters from the URL and retain the override in `sessionStorage` so it survives login without changing profile preferences.
- The integrated plugin connects directly to the local server over WebSocket.
  - The connection target determines token handling and response limits. Never forward a hosted MCP token to the local server.
  - Electron’s network policy and the server’s `RequestGuard` must both allow the configured Penpot origin and loopback connection.

## Security boundaries

- Only the bundled shell’s main frame may control tabs. Accept status reports only from each Penpot view’s main frame at the configured origin.
- Scope local network permissions and Content Security Policy changes to the configured Penpot origin. Keep Chromium’s mixed-content checks, TLS certificate validation and the site’s `upgrade-insecure-requests` directive intact.

## Tab readiness and session selection

- The webapp exposes read-only status through `window.penpotHost` before login or plugin startup. See `mem:frontend/host-integration`.
  - `desktop_status` covers disconnected tabs too. Determine login from Penpot’s authentication state, independently of connection and workspace status.
  - When login is required, show the app and fail `desktop_open_tab` immediately. The agent retries after the user confirms login.
- A temporary request ID links `desktop_open_tab` to the new tab.
  - Return its `sessionId` only once the server confirms the plugin connection.
  - Keep the desktop app’s tab creation timeout shorter than the server’s so its error can reach the agent before the server times out.
- Several agents can share one local HTTP server. Each should use a separate Penpot session.
  - Subsequent plugin calls require an explicit `sessionId`, even with one connection. Selection does not reserve a session. See `mem:mcp/connections` for usage tracking.

## Electron launch constraints

- Prepare Electron during bootstrap. A first-use download can exhaust the tab creation timeout.
- Put native switches before `--` and application arguments after it. On Windows, a URL followed by more arguments can otherwise cause exit code `4294967295` before JavaScript starts.
- Use Electron’s `additionalData` for handoff to a running instance. Chromium can reorder command-line arguments.
  - Keep the initial tab request separate from callback updates so a request arriving during startup cannot open two tabs.
