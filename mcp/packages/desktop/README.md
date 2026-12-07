# Penpot MCP Desktop prototype

## Purpose

- Run the existing Penpot webapp in a persistent native browser host.
  - Keep agent execution available while the window is hidden.
  - Retain normal editing, login and rendering.
- Connect the integrated MCP plugin to the local server automatically.
  - No manual plugin installation or connection selection.
  - No changes to the user's global MCP preference.
- Keep the editor alive when the MCP server stops.
  - Users can continue editing or inspecting results.
  - Restarting the server reattaches without reloading the tab.

## Run from a source checkout

- Run the local MCP server and Electron on the same desktop machine.
  - A server launched inside a remote/container environment opens Electron there, not on the host machine.
  - The Penpot webapp may run elsewhere, including a reachable development instance.
- Use a Penpot webapp build containing the frontend changes in this prototype.
  - An unmodified hosted release will report that the host API is unavailable.
  - The instance must serve the updated integrated plugin under `/plugins/mcp/`.
  - The repository's development nginx configuration already maps this to `mcp/packages/plugin/dist`.

From `mcp/`, use the existing bootstrap command:

```sh
pnpm run bootstrap
```

Add `--desktop` to install, build and start with the dedicated app. For a Windows host using the development webapp:

```powershell
$env:PENPOT_MCP_DESKTOP_URL = "https://localhost:3449"
pnpm run bootstrap --desktop
```

- One startup command, optional desktop mode.
  - Without the option: existing dependency installation, MCP build and server/plugin startup.
  - With `--desktop`: also build Electron and start the MCP server with desktop interaction enabled.
  - `PENPOT_MCP_DESKTOP=true` selects the same mode.
  - The published launcher uses the same bootstrap workflow: `npx @penpot/mcp --desktop`.
  - Build-only commands remain available for development; no separate desktop bootstrap/start command is needed.
- The prototype uses `ws://localhost:4402`.
  - Keep `PENPOT_MCP_SERVER_HOST=localhost` and WebSocket port 4402.
  - The MCP HTTP port remains configurable; its default endpoint is `http://localhost:4401/mcp`.
  - Remote/multi-user mode cannot enable desktop interaction.
- Connect the agent to the normal local MCP HTTP endpoint.
  - `desktop_status` reports app health, authentication, connection and workspace readiness.
  - It is registered only in desktop mode.
- First login reveals the editor and a sign-in prompt.
  - The plugin connects after authentication.
  - The window stays visible after prompted login; hide it through the app/tray menu when desired.
  - Window close hides to tray. Explicit Quit ends the app and its execution state.
- `pnpm run desktop:open` opens the native app directly for diagnosis.
  - It uses `PENPOT_MCP_DESKTOP_URL` and the same persistent profile.
  - A later desktop-enabled server launch attaches its status callback.

## Component boundaries

- Desktop package
  - Electron lifecycle, persistent profile, hosted view, tray and status adapter.
  - A tab-specific controller even though the prototype exposes only one tab.
  - Explicit build/start scripts; recursive server builds do not launch Electron.
- Penpot frontend
  - `?mcp=local` selects the local endpoint and automatic connection.
  - Activation is consumed before login/routing and retained in tab-local `sessionStorage`.
  - `?mcp=default` clears the override.
  - No profile settings or shared `localStorage` writes.
- Integrated plugin
  - Uses the existing task and WebSocket protocol.
  - Local integration does not require or forward a hosted MCP token.
  - Bundled UI visibility is independent of hosted response-size limits.
- Local MCP server
  - Starts Electron detached, or reattaches through Electron's single-instance handoff.
  - Adds the configured Penpot hostname to its request guard.
  - Accepts native status reports using a fresh per-server token.
  - Reports older than 15 seconds are marked unreachable.

## Read-only host API

- Each Penpot tab exposes `window.penpotHost`, independently of the MCP plugin.
- `getStatus()` returns a fresh plain JavaScript snapshot.
- `subscribe(callback)` immediately sends a snapshot, then changes.
  - Returns an unsubscribe function.
  - Subscriber failures do not interrupt the editor.
- `penpot-host-ready` is dispatched on the window when the API is installed.
- Status fields:
  - `version: 1`
  - `authentication`: `checking`, `login-required`, `authenticated`
  - `application`: `ready`, `error` (app exception state; not document readiness)
  - `mcp`: `status`, `sessionId`
  - `workspace`: `status` (`none`, `loading`, `ready`), `fileId`, `fileName`
- The API exposes neither store objects nor mutation capabilities.
  - Authentication comes from verified profile and logout events.
  - Network/MCP failures do not imply that login is required.
  - Electron-specific message forwarding stays in this package.

## Browser policies and state lifetime

- Context isolation, renderer sandboxing, web security and TLS validation remain enabled.
- The hosted view allows mixed content; its configured origin receives loopback-network permission.
- CSP adjustment is limited to responses from the configured Penpot origin.
  - Add the local socket to `connect-src`.
  - Remove forced insecure-request upgrading for this view's responses.
- Native status messages are accepted only from the configured origin's main frame.
- Browser cookies/storage persist in the app profile.
  - Live variables, closures and proxies require the page/plugin environment to stay alive.
  - Reload, renderer crash, explicit quit or closing/restarting the plugin can lose execution state.
  - Server reconnection does not reload the page.
- Other-origin authentication navigation is shown for user interaction.
  - The read-only host API is consumed only on the configured Penpot origin.

## Validation

```sh
pnpm --filter @penpot/mcp-desktop run types:check
pnpm --filter @penpot/mcp-desktop test
pnpm --filter @penpot/mcp-desktop run test:smoke
```

- The smoke test requires a graphical display, or a virtual display on Linux.
  - Starts the real Electron app with a temporary profile and a fixture implementing the public API.
  - Checks URL activation, pre-login reports, login reveal, close-to-tray, hidden timers and reattachment with a surviving closure.
  - Does not exercise a real Penpot login, document or rendering engine.
- Frontend tests cover local startup, token/preference isolation and public status.
- Plugin tests cover integrated local auto-connect and mode selection.
- Server tests cover mode restrictions, origin checks and authenticated status reports.

## Prototype limits

- One tab exposed initially.
  - Multiple parallel agent tabs remain required.
  - Exclusive agent ownership is not yet implemented; do not share the prototype tab between agents.
- One configured Penpot instance per running app.
  - Quit the app before changing the instance URL.
- Fixed local WebSocket endpoint.
- No production installer, signing or auto-update.
- Windows/macOS lifecycle, broader SSO flows and real Penpot editing/export still require end-to-end validation on the target desktop.
