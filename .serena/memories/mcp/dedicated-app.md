# Dedicated Penpot app for local MCP

## Goals and constraints

- Reliable agent operation without managing a browser tab
  - Prevent background-tab suspension from interrupting MCP activity.
  - Keep Penpot available while minimized or started in the tray, with a discoverable way to show the editor.
- Automatic connection to the local MCP server
  - Launch or reuse the dedicated app when a client explicitly requests a new tab.
  - Eliminate manual plugin connection steps.
- Normal Penpot login and editor
  - Open `https://design.penpot.app` or a configured Penpot instance.
  - Show the UI when login or other user interaction is required.
  - Reuse the current Plugin API, editor and renderers.
- Preserve agent capabilities
  - Full JavaScript execution with variables, closures and live proxies retained across calls.
  - Editing, rendering and shape export.
  - Local filesystem access through the local MCP server.
- Keep execution resources on the user's machine
  - Server-hosted alternatives have unacceptable resource requirements for this use case.
  - Local installation is the tradeoff.
  - Distribute the app and local server together, with required runtimes bundled rather than a separate Node installation.

## Overall design

- Optional desktop mode in the local MCP server
  - Keep `pnpm run bootstrap` as the user-facing source startup command.
  - `pnpm run bootstrap --desktop` adds desktop build/start; the published launcher forwards `--desktop` to the same workflow.
  - `PENPOT_MCP_DESKTOP=true` selects the same mode. No separate `bootstrap:desktop` or `start:desktop` commands.
  - Existing developer start/build commands retain their meanings.
  - Reject desktop mode in remote/multi-user mode.
  - Start or reuse the app after the server status endpoint is listening; also invoke the launcher for every explicit new-tab request so the tool can recover after the user quits the app.
  - Receives connection and readiness status.
  - Continues to handle agent requests and local filesystem operations.
- Electron hosts the regular Penpot webapp
  - Owns the browser profile, window, tray and process lifecycle.
  - Starts visibly by default; an app-wide preference permits tray-first startup on supported platforms. Both modes retain the execution environment.
  - Shows the editor when requested or when interaction is necessary.
- Webapp and integrated plugin support native-app integration
  - Accept a session-specific MCP target and automatic-connect request.
  - Report authentication, connection and document readiness.
  - Reuse the existing execution protocol and editing implementation.
- Parallel sessions through tabs
  - Each tab hosts a separate Penpot webapp instance and execution environment.
  - At most one agent may control a given tab at a time.
  - Multiple tabs must be able to run agent work concurrently, including when they show the same file.
  - Configuration, status and control are associated with individual tabs; the visible tab strip and native Tabs menus switch views without unloading them.
- Prototype status
  - Initial implementation lives in `mcp/packages/desktop`; setup and public contracts are documented in its `README.md`.
  - Frontend and MCP module checks, TypeScript checks and server/plugin builds passed.
  - A real Electron smoke test with a fixture validates explicit multi-tab creation, login failure and retry, separate session IDs, background timers, close-to-tray/minimize fallback and callback reattachment with surviving closures.
  - Initial Windows login, agent retry, automatic connection and editing were validated by the user against the development HTTP instance (`http://localhost:3450`). New tab controls, exports, hosted HTTPS policies and broader Windows/macOS behaviour still require target-desktop validation.

## Intended user experience

- Server startup in desktop mode
  - Launch a fresh app with one initial tab for login and editing, following its saved startup visibility preference; connect automatically when authenticated.
  - Reattach an existing app without creating tabs, changing selection or revealing its window, including if the user closed all tabs.
  - Startup does not assign a tab to an agent or wait for login/plugin readiness.
  - A launch failure leaves MCP available for diagnostics and a later tool retry.
- New-tab request without a valid login
  - App shows the normal Penpot login UI; the request immediately returns a login-required error.
  - The agent asks the user to log in and report when finished.
  - After the user's confirmation, the agent retries the request; login does not resume or complete the failed request.
- Login expiry or logout
  - App requests interaction again.
  - Agent receives an actionable login-required status.
- Normal operation
  - User can restore or minimize the editor at any time.
  - Closing the window hides it to the tray where supported, or minimizes otherwise; explicit Quit ends the app.
  - Unrelated Penpot tabs retain their existing connection settings.

### Desktop session selection

- Explicit client requests govern agent tab creation
  - The local HTTP MCP server is potentially shared; its startup or restart does not represent a new agent conversation or imply ownership of a tab.
  - Apart from the initial tab in a fresh app and user-created tabs, create tabs only on explicit client requests; omission of a session ID from an ordinary tool call does not trigger tab creation.
  - Open the tab with automatic local MCP connection, obtain its Penpot connection/session ID through the public host status API, and confirm the corresponding plugin connection before returning that ID.
  - The client supplies the returned Penpot session ID in subsequent requests using existing routing.
  - Clients can instead use an existing connection, including one manually connected in the user's regular browser.
- Identity and request correlation
  - No durable tab identifier or persistent server-to-tab ownership association is required by this flow.
  - Electron may use an in-memory tab reference and a temporary request identifier to correlate concurrent creation requests with the correct status reports.
  - The Penpot session ID is an application-level connection handle, not an MCP protocol session or agent identity.
  - Matching a Penpot URL, WebSocket endpoint, transport connection or server process does not identify an agent's intended tab.
- Login is a prerequisite, not part of the tab-creation request
  - If missing authentication is detected, immediately return a login-required error to the agent and reveal the Electron app for login.
  - The agent tells the user to log in and to notify the agent when login is complete.
  - End the request on that error; do not keep it pending during login or introduce a continuation handle for login.
  - After the user's confirmation, the agent retries the explicit new-tab request; verify authentication again rather than treating confirmation as proof.
  - Keep any UI needed for login available, but do not leave a pending agent tab-creation operation that completes automatically after login.
  - With authentication established, bound the wait for plugin connection readiness and report connection failures normally.
- Future investigation: agent assignment
  - The server cannot currently tell whether another agent is already using a connected session; explicit selection does not guarantee exclusive ownership.
  - Requiring users to supply a session ID at the start of every conversation is not satisfactory UX for reusing the browser tab already in front of them.
  - Consider application-level assignment tracking for convenient existing-connection selection and conflicting-agent prevention.
  - Agent identity, assignment lifetime, release and recovery remain open; no ownership model is implied by the current design.
- Protocol context
  - MCP specification 2026-07-28 is stateless: application state spanning requests must be addressed by an explicit client-supplied identifier, and even a stdio process must not be treated as a conversation identity.
  - Reference: https://modelcontextprotocol.io/specification/2026-07-28/basic/index#statelessness
- Implementation status
  - `desktop_open_tab` and `desktop_status` are registered only in desktop mode; server startup launches or reattaches the app without an agent creation request.
  - `desktop_open_tab` always invokes the launcher and uses a temporary creation-request ID in the single-instance handoff and native status report. A fresh tool launch creates only the requested tab, without an additional initial tab.
  - Electron returns login failure immediately when detected; later login cannot resume that failed request.
  - The server returns the reported Penpot session ID only after the plugin bridge confirms that connection is usable.
  - Connection readiness is bounded to 25 seconds in Electron and 30 seconds in the server.
  - A visible tab strip and native Tabs menus select among persistent views; no durable tab ID or server/agent ownership association is stored.
  - Limits: 32 tabs per app, 16 pending creation requests per server, one configured Penpot URL and server callback per running app. Coordination between independent server processes remains future work.

## Component changes

### New Electron app

- Package location
  - `mcp/packages/desktop` contains the Electron prototype.
  - Keep Electron dependencies, native lifecycle, tab UI and packaging in this package.
  - Keep server tool execution in the server package; put shared message contracts in common only where needed.
  - Register the package in the explicit workspace list.
  - Provide deliberate desktop build/start commands so existing recursive MCP scripts do not accidentally launch or package Electron in server-only workflows.
- Tab management
  - Local shell provides file-labelled tabs, close buttons and a new-tab button; Ctrl/Cmd+W closes the active tab, Ctrl/Cmd+T creates one.
  - Shell-only preload exposes narrow tab commands. Main-process handlers accept only the shell's main frame; Penpot pages keep the status-only preload.
  - Confirm closing because agent state ends; honour the editor's `beforeunload` protection before releasing the view.
  - Remove closed views, timers and resize listeners; cancel their pending creation requests and remove them from native status.
  - Closing the last tab leaves the app open and empty; subsequent user or agent requests can create tabs. Window close hides to the tray where supported, or minimizes otherwise, without closing tabs.
  - Maintain a separate webapp instance, execution environment, connection target and readiness state for each tab.
  - Preserve inactive tabs during agent work rather than unloading them.
  - Distinguish the app's tab identity, the Penpot connection/session ID and the agent's ownership of that tab.
  - Reuse the current connection-selection mechanism; do not make a single global active tab the routing target for agent requests.
- Browser lifecycle and visibility
  - Host the existing editor in a controlled browser window.
  - Default to visible startup; the checkbox "Start in tray (if supported)" appears in both tray and Penpot menus.
    - Persist the preference in `settings.json` under Electron `userData`; changes affect only subsequent launches.
    - Tray-first startup currently supports Windows/macOS when tray creation succeeds. Linux falls back to visible startup because tray construction does not prove a usable desktop tray host.
    - Restore the macOS Dock icon when revealing the window. Login and other intervention paths always reveal it.
    - The setting controls startup only. Close hides to the tray on supported platforms even when the preference is disabled; otherwise it minimizes. Minimize remains regular taskbar/Dock minimization.
    - `DesktopSettings` owns persistence and validation. The shared `canHideToTray` policy governs both startup and close; see the desktop README for paths and fallback behaviour.
  - Manage tray, restore, minimize and explicit quit actions. A manual launch of an already running app restores its window without replacing the active server callback.
  - Detect page-load failures, unresponsive content and renderer crashes.
- Persistent browser profile
  - Retain cookies and browser storage across launches.
  - Respect Penpot's normal authentication expiry and revocation.
  - Use the normal login flow without a separate password store.
- Session bootstrap
  - Open new agent tabs with a URL that selects local MCP mode and automatic connection.
  - Activation syntax: `?mcp=local`; `?mcp=default` clears the tab-local override.
  - Derive the local socket from `PENPOT_MCP_WEBSOCKET_PORT` (default 4402) and `PENPOT_MCP_SERVER_HOST` (`localhost`, `127.0.0.1` or `::1`). Derive the native HTTP status callback from the same host and the configured HTTP port.
  - Windows-host testing alongside the devenv can use HTTP 4411, WebSocket 4412 and explicit bind address `127.0.0.1` to avoid occupied ports and localhost IPv4/IPv6 resolution differences.
  - The server passes `--mcp-websocket-url` to Electron, which adds `mcp-ws` to the tab activation URL and allows that same endpoint in the configured origin's CSP.
  - Local-mode endpoints are validated as loopback WebSocket URLs without credentials, paths, query strings or fragments; arbitrary remote targets are not accepted by local mode.
  - Changing the configured endpoint while Electron is running returns a configuration conflict; quit the app before switching targets.
  - Preserve surviving tabs and their execution environments; subsequent requests select an existing Penpot connection explicitly.
- Webapp status integration
  - Read each tab's initial status through Penpot's read-only JavaScript host API.
  - Subscribe to subsequent changes instead of polling or inspecting internal application state.
  - Keep Electron-specific preload/IPC adaptation in the desktop package.
  - Combine application status with Electron's own health events.
  - When login is required, reveal the window and select the affected tab.
- Native access boundary
  - URL-based mode selection does not require a native configuration bridge.
  - Keep native communication limited to status integration and, if necessary, MCP transport.
  - Do not give the hosted webapp general Node or operating-system access.

### Existing Penpot webapp

- Connection configuration
  - Support instance-default, local and custom MCP targets.
  - Resolve the tab-local override before the ordinary preference or instance default.
  - Use the same connection mechanism for manual configuration and URL-based activation.
- URL-based local-mode activation
  - Read the mode parameter early, before authentication redirects.
  - Store the resolved endpoint in tab-local `sessionStorage`; preserve it through login/navigation and accept the old stored "local" value as the default endpoint.
  - Remove both `mcp` and `mcp-ws` activation parameters from the address bar after consuming them.
  - Preserve the configuration through reloads, login redirects and workspace navigation in that tab.
  - Do not write the override to profile settings or shared `localStorage`.
  - Ordinary tabs without an override retain normal behaviour.
  - `?mcp=local` uses `ws://localhost:4402`; an optional URL-encoded `mcp-ws` overrides it for that tab. `?mcp=default` clears the entire override.
- Local plugin startup
  - Wait for confirmed authentication and plugin-runtime readiness.
  - Initialise the integrated plugin with the tab-local target and request connection automatically.
  - Remove the dependency on a hosted MCP token for local operation.
  - Do not change the profile-wide MCP-enabled preference.
  - Reuse existing connection and reconnection handling.
- Read-only JavaScript host API
  - Expose only the data needed by the host, independently of the MCP plugin.
  - Make the API available before login and plugin startup.
  - Expose `window.penpotHost.getStatus()` and `subscribe(callback)`; subscription immediately delivers a snapshot and returns an unsubscribe function.
  - Dispatch `penpot-host-ready` on the window when the API is installed.
  - The versioned status schema is documented in `mcp/packages/desktop/README.md` and typed in `mcp/packages/common/src/Desktop.ts`.
  - Return plain JavaScript data; expose no internal store objects or mutation capabilities.
  - Keep the API host-neutral, with no Electron-specific dependencies in its public contract.
  - Each tab exposes its own API and status.
- Status data
  - Authentication: checking, login required or authenticated.
  - MCP connection status.
  - Workspace readiness and current file.
  - Application health where needed to explain unavailable functionality.
  - Keep these dimensions separate: an authenticated dashboard without a document is not a login screen, and a failed connection is not an expired login.
- Authoritative authentication detection
  - Derive status from authenticated profile/session handling, including logout and expiry.
  - Do not rely primarily on cookie presence, URL inspection or DOM scraping.
- Deployment prerequisite
  - The configured webapp must include the bootstrap/status integration.
  - Older unmodified Penpot releases cannot be assumed to support it.

### Existing integrated MCP plugin

- Automatic connection
  - Accept the resolved target and connection request.
  - Reuse the existing task protocol and execution handlers.
- Separate bundled-plugin status from hosted MCP mode
  - Current coupling affects hosted token handling and response-size limits.
  - A bundled plugin connected to the local server must retain local-mode behaviour.
- Target-specific authentication
  - Do not forward the hosted MCP token to a local or arbitrary custom endpoint.
  - The current single-user local server does not require that hosted token.
- Existing execution semantics
  - Keep closures, variables and proxies in the current browser/plugin environment.
  - Retain existing editing and export behaviour.

### Existing local MCP server

- App lifecycle management
  - Launch or reuse the app and provide its configuration.
  - Leave the app running when the MCP server stops, disconnects or restarts.
  - Reuse the surviving app process; tab selection follows the desktop session-selection flow above rather than inferring a tab from the app instance or endpoint.
  - Use Electron's single-instance `additionalData` handoff; Chromium can reorder command-line arguments.
  - Keep the initial creation-request ID separate from mutable callback configuration: a handoff received before app readiness must not execute both as the initial request and as a queued request.
  - Native reports use Electron `net.fetch` and a fresh per-server callback token.
  - Register `desktop_status` only in desktop mode; it remains usable before the plugin connects.
  - Wait for the plugin handshake before reporting a usable connection.
  - Expose startup, login-required, connection and error states to the agent.
- Connection routing and agent ownership
  - Correlate each requested new tab with its Penpot connection/session ID until creation completes; no durable server-to-tab ownership association is required.
  - Preserve existing selection by `sessionId`.
  - Treat process launch and page load as intermediate states, not connection completion.
  - Current routing selects a connection; it does not reserve that tab for one agent.
  - Investigate exclusive agent assignment separately, including identity, release and recovery; current explicit session routing provides no ownership guarantee.
  - Do not assume one MCP client connection necessarily identifies one agent conversation.
- Existing local launch mode
  - The documented launcher starts a single-user server with a shared local Streamable HTTP endpoint.
  - Single-user mode already accepts multiple Penpot connections; no multi-user flag is required.
  - An omitted `sessionId` selects the sole connected session; multiple sessions require explicit selection.
  - The documented stdio setup proxies to that shared HTTP endpoint rather than starting a separate Penpot server for each client.
  - Multi-user mode is for token-separated users and forces remote-mode restrictions; it is not the switch for multiple local tabs.
- Host and Origin checks
  - Permit the intended Penpot origin and loopback endpoint.
  - Configure the server guard independently of browser-side policies.
- Existing tool execution
  - Reuse execution dispatch after connection.
  - Keep filesystem operations in the local server.

## Connection transport

### First approach: direct WebSocket

- Reuse the plugin's configurable server URL
  - `penpotMcpServerURI` already overrides the same-origin default.
  - Additional work covers session-local configuration, local-mode startup and automatic connection.
- Apply Electron policy controls where needed
  - Local-network permission handling.
  - Response-header policy changes.
  - Mixed-content settings, if required.
  - Scope changes to the configured Penpot origin and endpoint.
- Validate the complete connection path
  - Actual plugin frame and origin.
  - Hosted webapp policies.
  - Behaviour in the chosen Electron version.

### Fallback: native WebSocket transport

- Electron's native process owns the socket
  - Plugin messages pass through a narrow preload/IPC adapter.
  - The socket is outside the page's network-policy restrictions.
- Preserve the existing API and execution environment
  - Change transport only.
  - Keep Plugin API behaviour and editing operations unchanged.

## State and intervention rules

### State lifetime

- App lifetime independent of server lifetime
  - Keep the app and its tabs alive when the local MCP server stops or restarts.
  - Users may continue editing or inspecting results while MCP is unavailable.
  - Surviving tabs may reconnect after a server restart without reloading; reconnecting sockets does not by itself select a tab for an agent.
  - Explicit app quit remains the user's way to end the application.
- Authentication persistence
  - Cookies and browser storage can survive app restarts.
  - Login validity remains subject to server policy.
- Execution persistence
  - Closures and live proxies require their JavaScript environment to remain alive.
  - Normal minimized operation must retain that environment.
  - Reload, crash or explicit quit can destroy execution state.
- Recovery
  - Report lost execution state explicitly.
  - Reconnect after login or transient failures.
  - Do not blindly replay a mutating operation whose outcome is unknown.

### Startup diagnostics

- Separate native switches from app arguments: `electron <entry> -- <app arguments>`.
  - Electron's Windows URL guard rejects subsequent arguments after a URL without this separator, returning `-1` (`4294967295`) before app JavaScript or logging starts.
  - This explains why a manual `electron .` launch can succeed while automatic `desktop_open_tab` fails.
  - Place native switches such as `--user-data-dir` before `--`; put Penpot URLs and callback options after it.
- Prepare the Electron runtime during desktop build/bootstrap, before the MCP server starts.
  - The installed Electron package can download synchronously when imported; never trigger that downloader inside an `desktop_open_tab` readiness timeout.
  - Server launches resolve an already prepared executable; missing runtime returns a bootstrap instruction.
- Log native app events to the console only.
  - Restrict Chromium diagnostics to fatal failures with `--log-level=3` in both launch paths and the main entry. Keep wrapper console logs and abnormal-exit reporting; do not filter inherited output or add a debugging mode.
  - Include startup, handoff, window/tab lifecycle, host API readiness, authentication/connection transitions, renderer/preload failures and callback failure/recovery.
  - Do not log credentials, URL parameters, page payloads or executed code.
  - Automatic launches inherit server stdout/stderr; direct `desktop:open` prints to its terminal.
  - Do not add log files or persistent log storage for now.
- Propagate abnormal Electron exits immediately to pending `desktop_open_tab` requests.
  - `launch-failed` means the process failed; it cannot establish that login is missing.
  - A fresh manual launch has no status callback, so it cannot update the MCP server's previous failure report. An explicit `desktop_open_tab` request supplies the callback.

### User intervention

- Follow the startup visibility preference and always restore the window when interaction is required
  - Initial authentication checks must not cause premature login prompts.
  - Network outages and MCP disconnections must not be classified as login failures.
- Avoid repeated focus changes
  - Reveal the app once per intervention episode.
  - Leave the window visible after login so the user can continue working; minimizing remains explicit.

## First prototype

### Scope

- One shared local HTTP MCP server and one configured Penpot instance, with explicit creation of multiple tabs.
  - Each new-tab request returns its own Penpot session ID; no exclusive agent assignment is implied.
  - The app and its tabs remain alive across server shutdown; routing uses the existing Penpot connection IDs.
- Electron shell with frontend/plugin bootstrap and status integration.
- Direct WebSocket connection first; native transport if necessary.

### Acceptance checks

- Automatic connection
  - Opening the local-mode URL with a valid retained login reaches a completed plugin handshake without connection clicks.
  - Global preferences remain unchanged.
- Login handling
  - Fresh profile shows the login UI.
  - Successful login connects automatically.
  - Logout or expiry prompts again.
  - Connection failures do not generate false login prompts.
- Hidden operation
  - Repeated JavaScript calls retain closures and proxies.
  - Shape export works while minimized.
  - Background activity remains reliable over a representative idle period.
- Lifecycle
  - Restore/minimize and close-to-tray (or minimize fallback) preserve execution state and access through the tray or taskbar/Dock.
  - Stopping the MCP server leaves the app usable and its execution state intact.
  - Reusing an explicitly selected surviving session preserves its tab and execution state; only an explicit new-tab request creates a tab.
  - Navigation/reload retains connection configuration.
  - Any lost execution state is reported.
- Session-local configuration
  - URL activation survives login redirects, reloads and workspace navigation.
  - Unrelated tabs retain their ordinary MCP settings and target.
- Read-only status API
  - Initial authentication status is available before MCP plugin startup.
  - Subscriptions report login and connection changes for the correct tab.
  - The desktop integration consumes public status data without DOM scraping or internal-store access.

### Choices to settle

- Validate the implemented direct WebSocket path against the target hosted HTTPS instance.
- Use native WebSocket transport only if those tests demonstrate a need.
- Implement and validate the tab-to-connection mapping and bounded readiness wait described under desktop session selection.
- Agent ownership identity, exclusive assignment, release and recovery for parallel operation.

### Subsequent product work

- Installation, updates and signing.
- Broader OS and SSO coverage.
- Agent assignment and richer tab lifecycle.
  - Explicit multi-tab creation is implemented; automatic selection of an existing tab and exclusive ownership remain open.
  - Validate tab controls on target desktops and concurrent real Penpot editing.
- Coordination with multiple local server processes, if needed beyond the normal shared-server launch.

## Code and documentation anchors

### Penpot

- Desktop implementation and setup
  - `mcp/packages/desktop/README.md`
  - `mcp/packages/desktop/src/DesktopTab.ts`
  - `mcp/packages/server/src/DesktopApp.ts`
- Connection setup and mode coupling
  - `frontend/src/app/config.cljs`
  - `frontend/src/app/main/mcp_local.cljs`
  - `frontend/src/app/main/host.cljs`
  - `frontend/src/app/main/data/workspace/mcp.cljs`
  - `mcp/packages/plugin/src/plugin.ts`
  - `mcp/packages/plugin/src/main.ts`
- Connection guards and handshake
  - `mcp/packages/server/src/RequestGuard.ts`
  - `mcp/packages/server/src/PluginBridge.ts`
  - `mcp/packages/server/src/UserPenpotConnections.ts`
  - `mcp/packages/server/src/dispatch/SingleInstanceTaskDispatcher.ts`
- Local launch and package structure
  - `mcp/bin/mcp-local.js`
  - `mcp/packages/server/src/index.ts`
  - `mcp/package.json`
  - `mcp/pnpm-workspace.yaml`
  - `mcp/README.md` (local client setup and working with multiple files)
  - Existing routing and reconnect details: `mem:mcp/connections`
- Authentication and host integration
  - `frontend/src/app/main/data/auth.cljs`
  - `frontend/src/app/main/data/profile.cljs`
  - Existing external host hooks: `mem:frontend/host-integration`

### Electron

- [Sessions, persistent profiles and permissions](https://www.electronjs.org/docs/latest/api/session)
- [Response-header interception](https://www.electronjs.org/docs/latest/api/web-request/)
- [Window/web preferences](https://www.electronjs.org/docs/latest/api/structures/web-preferences)
- [Preload and IPC](https://www.electronjs.org/docs/latest/tutorial/ipc)
- [Page health events](https://www.electronjs.org/docs/latest/api/web-contents)
