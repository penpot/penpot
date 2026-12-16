# Penpot MCP Desktop prototype

## Purpose

- Run the existing Penpot webapp in a persistent native browser host.
  - Keep agent execution available while minimized or started in the tray, with a way to show the editor.
  - Retain normal editing, login and rendering.
- Connect the integrated MCP plugin to the local server automatically.
  - No manual plugin installation or connection selection.
  - No changes to the user's global MCP preference.
- Keep the editor alive when the MCP server stops.
  - Users can continue editing or inspecting results.
  - Existing plugin connections can reconnect after server restart without reloading their tabs.
  - Server startup launches the app if needed, with one initial tab for login and editing. Reusing an existing app preserves its tabs without assigning any to an agent.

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
$env:PENPOT_MCP_SERVER_HOST = "127.0.0.1"
$env:PENPOT_MCP_SERVER_PORT = "4411"
$env:PENPOT_MCP_WEBSOCKET_PORT = "4412"
pnpm run bootstrap --desktop
```

- One startup command, optional desktop mode.
  - Without the option: existing dependency installation, MCP build and server/plugin startup.
  - With `--desktop`: prepare the platform-specific Electron runtime, build the app and start the MCP server and desktop app.
  - After the status endpoint is listening, the server launches or reattaches Electron without waiting for login or a plugin connection.
  - A fresh app opens one initial tab and follows the saved startup visibility preference; an existing app keeps its tabs, selection and visibility, including an intentionally empty app.
  - Startup errors appear in the server console and `desktop_status`; MCP remains available, and a later tab request retries the launch.
  - Runtime download happens before server startup, outside the tool connection timeout.
  - `PENPOT_MCP_DESKTOP=true` selects the same mode.
  - The published launcher uses the same bootstrap workflow: `npx @penpot/mcp --desktop`.
  - Build-only commands remain available for development; no separate desktop bootstrap/start command is needed.
- The server's existing port settings also configure the desktop app.
  - Defaults remain HTTP 4401 and WebSocket 4402; the example uses 4411/4412 to avoid ports published by the devenv container.
  - Point the agent's MCP configuration at `http://127.0.0.1:4411/mcp` for this example.
  - `PENPOT_MCP_SERVER_HOST` accepts `localhost` (default), `127.0.0.1` or `::1`; desktop mode supports any WebSocket port from 1 to 65535.
  - The example uses explicit IPv4 to avoid differences in how clients resolve `localhost`. Both the socket and native status callback use the configured loopback address.
  - The server passes its socket URL to Electron; Electron uses it in both the tab activation URL and the scoped connection policy.
  - Remote/multi-user mode cannot enable desktop interaction.
  - TLS validation remains enabled; the Windows host must trust the development webapp's HTTPS certificate.
- Connect the agent to the normal local MCP HTTP endpoint.
  - `desktop_open_tab` explicitly opens a new tab, launching Electron if necessary, and returns its Penpot `sessionId` after the server confirms the plugin connection.
  - Pass that `sessionId` to subsequent tools. Existing browser sessions remain usable through their existing IDs.
  - `desktop_status` reports app health, authentication, connection and workspace readiness.
  - Both tools are registered only in desktop mode.
- Missing login immediately fails `desktop_open_tab` with `login_required` and reveals the app.
  - The agent asks the user to log in and notify it when finished, then retries `desktop_open_tab`.
  - The failed request never resumes after login; the retry creates a new tab using the shared authenticated profile.
  - Login always reveals the app, including after tray-first startup. Minimize it through the window or app/tray menu when desired.
  - Window close hides to the tray on supported platforms, or minimizes otherwise, without closing tabs. Explicit Quit ends the app and its execution state.
- `pnpm run desktop:open` opens the native app directly for diagnosis.
  - It uses `PENPOT_MCP_DESKTOP_URL` and the same persistent profile.
  - If the app is already running, a manual launch restores its existing window and preserves its server callback.
  - A fresh manual launch has no status callback; server startup supplies it without adding a tab. A later `desktop_open_tab` request also supplies it and creates its requested tab.

## Startup preference

- **Start in tray (if supported)** is a checkbox in both the tray menu and the Penpot application menu.
  - Disabled by default: a fresh app starts visibly.
  - Changes are saved immediately and apply on the next launch; toggling does not hide or show the current window.
  - On Windows and macOS, enabling it starts the editor hidden with a tray/menu-bar icon and no taskbar/Dock entry.
  - Linux currently falls back to visible startup because Electron does not establish whether the desktop exposes a usable tray icon. Tray creation failure also falls back to visible startup.
- **Show Penpot** in the tray reveals the editor; login and other required interactions still reveal it automatically.
  - Showing the editor restores its normal taskbar/Dock presence.
  - The preference controls startup only. Closing the window hides it to the tray on Windows/macOS when the tray is available, even with this preference disabled; otherwise it minimizes normally.
  - Minimize retains regular taskbar/Dock minimization. Quit ends the app.
- Preferences are app-wide and stored in `settings.json` under Electron's `userData` directory.
  - Default directory: `%APPDATA%/PenpotMcpDesktop` on Windows, `~/Library/Application Support/PenpotMcpDesktop` on macOS, and `$XDG_CONFIG_HOME/PenpotMcpDesktop` (normally `~/.config/PenpotMcpDesktop`) on Linux.
  - An explicit Electron `--user-data-dir` also relocates the settings.
  - Missing or invalid settings use visible startup. Invalid settings and save failures are reported in the console; save failures also display an error dialog.

## Tabs

- The visible tab strip shows each open file name and the active tab.
  - Click a tab to switch editors; inactive tabs keep their agent execution state.
  - Use **+** or **Ctrl+T** (**Cmd+T** on macOS) to open another Penpot tab.
  - Manually created tabs use the same login profile and automatic local connection.
- Click a tab's **×**, or press **Ctrl+W** (**Cmd+W** on macOS) to close the active tab.
  - Confirm closing because it disconnects that tab and clears its agent variables and functions.
  - If Penpot prevents unloading because work may be unsaved, choose whether to keep the tab open or discard that work.
  - Closing a background tab leaves the current selection unchanged; closing the active tab selects a neighbour.
  - The native view, timers and resize listener are released; closed tabs disappear from desktop status.
  - A pending `desktop_open_tab` request for that tab fails immediately with `tab_closed`.
- Closing the last tab leaves an empty app with the **+** button available.
  - A later agent `desktop_open_tab` request can create another tab normally.
  - Closing the window hides to the tray where supported, or minimizes otherwise; it does not close its tabs.
- Application and tray Tabs menus remain available alongside the strip.

## App icons

- Window/taskbar, tray and macOS Dock use the existing Penpot logo.
- `assets/` contains unchanged PNG copies from `mcp/packages/browser-extension/public/icons/`.
  - `penpot.png`: `icon-128.png` for the window and Dock.
  - `tray.png`, `tray@2x.png`, `tray@3x.png`: the 16, 32 and 48 pixel icons for display scaling.
  - The source artwork is the extension's `icon.svg`; copy regenerated PNGs here when updating it.
- The desktop build includes these files in `dist/assets`; runtime does not depend on the extension package.
- Executable/installer branding remains part of future app packaging; the source launcher still uses Electron's executable.

## Diagnostics

- The Electron app logs to the console only.
  - Chromium logging is restricted to fatal failures (`--log-level=3`) for both server and direct launches. Routine browser/network diagnostics are suppressed; explicit wrapper logs and abnormal-exit reporting remain enabled.
  - Includes process startup, instance handoff, window visibility, tab navigation, host API readiness, authentication/connection transitions, renderer/preload failures and status callback failures.
  - Credentials, URL parameters, page payloads and executed code are excluded.
  - Automatic launches forward stdout/stderr to the MCP server console; `pnpm run desktop:open` prints directly to its terminal.
- Native launch arguments use `electron <entry> -- <app arguments>`.
  - The separator is required: Electron's Windows URL guard rejects arguments following a URL without it, exiting before app code runs with `-1` (`4294967295`).
  - Keep Electron switches such as `--user-data-dir` before the separator; Penpot URLs and callback options go after it.
- Abnormal process exits fail the pending `desktop_open_tab` request immediately and direct the agent to the server console.
  - A missing Electron runtime fails with a bootstrap instruction; tool calls never download the runtime.
  - A manual launch does not update a server's status unless that app already has the server callback.

## Component boundaries

- Desktop package
  - Electron lifecycle, persistent profile, hosted view, tray and status adapter.
  - Separate persistent views, selected through the visible tab strip or application/tray Tabs menus.
  - Temporary creation-request correlation; no durable tab IDs or implicit agent ownership.
  - Explicit build/start scripts; recursive server builds do not launch Electron.
- Penpot frontend
  - `?mcp=local` selects the default local endpoint and automatic connection.
  - `?mcp=local&mcp-ws=ws%3A%2F%2Flocalhost%3A4412` selects a different tab-local endpoint.
  - Only loopback `ws:`/`wss:` endpoints are accepted in local mode, without credentials, paths, query strings or fragments.
  - Invalid explicit endpoints fail instead of silently connecting to another server.
  - Both activation parameters are consumed before login/routing; the resolved endpoint is retained in tab-local `sessionStorage`.
  - `?mcp=default` clears the override.
  - No profile settings or shared `localStorage` writes.
- Integrated plugin
  - Uses the existing task and WebSocket protocol.
  - Local integration does not require or forward a hosted MCP token.
  - Bundled UI visibility is independent of hosted response-size limits.
- Local MCP server
  - Starts or reattaches Electron after binding the native status endpoint.
  - Every explicit `desktop_open_tab` call also invokes the launcher, even if cached status says the app is running; the user may have quit it.
  - A tool launching a fresh process creates only its requested tab, without an additional startup tab.
  - Correlates native results with each request and confirms the reported session exists in the plugin bridge.
  - Creation waits at most 30 seconds; Electron reports its own readiness timeout after 25 seconds. Login failure returns as soon as detected.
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
- Tab controls run in a bundled local shell with a separate preload.
  - Only that shell's main frame can request native tab selection, creation or closing.
  - Hosted Penpot pages do not receive the shell's native API.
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
  - Starts the real Electron app with a temporary profile and a fixture implementing the public API, covering server startup, a fresh tool launch and tray startup.
  - Checks that server reattachment preserves tabs, closures and visibility, including when all tabs have been closed.
  - Checks URL activation, immediate login failure, explicit retry, separate tab sessions, close-to-tray/minimize fallback, background timers and callback reattachment with surviving closures.
  - Exercises the visible tab strip, selection, close cancellation, unsaved-work protection, empty-app handling and subsequent user/agent tab creation.
  - Opens a real WebSocket on a separate nondefault port to validate endpoint propagation and the connection policy.
  - Does not exercise a real Penpot login, document or rendering engine.
- Frontend tests cover local startup, token/preference isolation and public status.
- Plugin tests cover integrated local auto-connect and mode selection.
- Server tests cover mode restrictions, origin checks and authenticated status reports.

## Prototype limits

- Tabs remain alive until individually closed or app quit; up to 32 tabs per app and 16 concurrent creation requests per server.
  - The tab strip and native Tabs menus select a view without unloading the others.
  - Exclusive agent ownership is not implemented; do not assign the same Penpot session to concurrent agents.
  - Failed connection attempts can leave tabs available for inspection; check `desktop_status` before retrying a timeout.
- One local server callback per running app.
  - Multiple clients can share that HTTP server; coordination between independent server processes remains future work.
- One configured Penpot instance per running app.
  - Quit the app before changing the instance URL.
- One configured local WebSocket endpoint per running app.
  - Quit the app before changing the endpoint; existing tabs are never silently moved to another server.
- No production installer, signing or auto-update.
- Initial Windows login, agent retry, automatic connection and editing were validated against the development HTTP instance. The new tab strip, broader Windows/macOS lifecycle, SSO flows and exports still need target-desktop validation.
