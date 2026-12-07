# Dedicated Penpot app for local MCP

## Goals and constraints

- Reliable agent operation without managing a browser tab
  - Prevent background-tab suspension from interrupting MCP activity.
  - Keep Penpot available while hidden, with the editor accessible on demand.
- Automatic connection to the local MCP server
  - Launch or reuse the dedicated app when the local server starts.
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
  - Start or reuse the app and supply its connection configuration.
  - Receives connection and readiness status.
  - Continues to handle agent requests and local filesystem operations.
- Electron hosts the regular Penpot webapp
  - Owns the browser profile, window, tray and process lifecycle.
  - Keeps the existing execution environment alive while hidden.
  - Shows the editor when requested or when interaction is necessary.
- Webapp and integrated plugin support native-app integration
  - Accept a session-specific MCP target and automatic-connect request.
  - Report authentication, connection and document readiness.
  - Reuse the existing execution protocol and editing implementation.
- Parallel sessions through tabs
  - Each tab hosts a separate Penpot webapp instance and execution environment.
  - At most one agent may control a given tab at a time.
  - Multiple tabs must be able to run agent work concurrently, including when they show the same file.
  - The initial implementation may expose one tab, but configuration, status and control must be associated with individual tabs from the outset.
- Prototype status
  - Initial implementation lives in `mcp/packages/desktop`; setup and public contracts are documented in its `README.md`.
  - Frontend and MCP module checks, TypeScript checks and server/plugin builds passed.
  - A real Electron smoke test with a fixture validated login reveal, hidden timers, close-to-tray and reattachment with a surviving closure.
  - Real Penpot login/editing/export, hosted HTTPS policies and Windows/macOS behaviour still require end-to-end validation.

## Intended user experience

- Startup with a valid retained login
  - Local MCP server opens or reuses its app session.
  - Plugin connects automatically.
  - App remains available in the background without connection clicks.
- Startup without a valid login
  - App shows the normal Penpot login UI and prompts the user.
  - Successful authentication automatically completes the MCP connection.
- Login expiry or logout
  - App requests interaction again.
  - Agent receives an actionable login-required status.
- Normal operation
  - User can show or hide the editor at any time.
  - Closing the window normally hides it to the tray.
  - Unrelated Penpot tabs retain their existing connection settings.

## Component changes

### New Electron app

- Package location
  - `mcp/packages/desktop` contains the Electron prototype.
  - Keep Electron dependencies, native lifecycle, tab UI and packaging in this package.
  - Keep server tool execution in the server package; put shared message contracts in common only where needed.
  - Register the package in the explicit workspace list.
  - Provide deliberate desktop build/start commands so existing recursive MCP scripts do not accidentally launch or package Electron in server-only workflows.
- Tab management
  - Maintain a separate webapp instance, execution environment, connection target and readiness state for each tab.
  - Preserve inactive tabs during agent work rather than unloading them.
  - Distinguish the app's tab identity, the Penpot connection/session ID and the agent's ownership of that tab.
  - Reuse the current connection-selection mechanism; do not make a single global active tab the routing target for agent requests.
- Browser lifecycle and visibility
  - Host the existing editor in a controlled browser window.
  - Configure background operation and retain the window while hidden.
  - Manage tray, show, hide and explicit quit actions.
  - Detect page-load failures, unresponsive content and renderer crashes.
- Persistent browser profile
  - Retain cookies and browser storage across launches.
  - Respect Penpot's normal authentication expiry and revocation.
  - Use the normal login flow without a separate password store.
- Session bootstrap
  - Open new agent tabs with a URL that selects local MCP mode and automatic connection.
  - Activation syntax: `?mcp=local`; `?mcp=default` clears the tab-local override.
  - The prototype uses `ws://localhost:4402` and requires the server to bind to `localhost`.
  - Reattach to surviving tabs without reopening the URL or reloading the page.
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
  - Store local-mode activation in tab-local `sessionStorage`; the prototype derives its fixed endpoint and automatic-connect intent from that mode.
  - Remove the activation parameter from the address bar after consuming it.
  - Preserve the configuration through reloads, login redirects and workspace navigation in that tab.
  - Do not write the override to profile settings or shared `localStorage`.
  - Ordinary tabs without an override retain normal behaviour.
  - A fixed localhost endpoint is sufficient initially; configurable endpoints remain part of the wider design.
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
  - Reattach to the surviving app/tabs after restart without reloading their execution environments.
  - Use Electron's single-instance `additionalData` handoff; Chromium can reorder command-line arguments.
  - Native reports use Electron `net.fetch` and a fresh per-server callback token.
  - Register `desktop_status` only in desktop mode; it remains usable before the plugin connects.
  - Wait for the plugin handshake before reporting a usable connection.
  - Expose startup, login-required, connection and error states to the agent.
- Connection routing and agent ownership
  - Associate each controlled tab with its Penpot connection/session ID.
  - Preserve existing selection by `sessionId`.
  - Treat process launch and page load as intermediate states, not connection completion.
  - Current routing selects a connection; it does not reserve that tab for one agent.
  - Define exclusive agent assignment before enabling concurrent agents, including how an owner is identified, how ownership is released and how it is recovered after disconnection.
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
  - A server restart should restore connectivity without closing or reloading the tabs.
  - Explicit app quit remains the user's way to end the application.
- Authentication persistence
  - Cookies and browser storage can survive app restarts.
  - Login validity remains subject to server policy.
- Execution persistence
  - Closures and live proxies require their JavaScript environment to remain alive.
  - Normal hidden/tray operation must retain that environment.
  - Reload, crash or explicit quit can destroy execution state.
- Recovery
  - Report lost execution state explicitly.
  - Reconnect after login or transient failures.
  - Do not blindly replay a mutating operation whose outcome is unknown.

### User intervention

- Show the UI only when interaction is required
  - Initial authentication checks must not cause premature login prompts.
  - Network outages and MCP disconnections must not be classified as login failures.
- Avoid repeated focus changes
  - Reveal the app once per intervention episode.
  - The prototype leaves a revealed window visible after login so the user can continue working; hiding remains explicit.

## First prototype

### Scope

- One local MCP server, one controlled tab, one configured Penpot instance.
  - This is the initial implementation scope, not the final concurrency model.
  - Use tab-specific interfaces and state so parallel tabs can be added without redesigning control and routing.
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
  - Shape export works while hidden.
  - Background activity remains reliable over a representative idle period.
- Lifecycle
  - Show/hide and close-to-tray preserve execution state.
  - Stopping the MCP server leaves the app usable and its execution state intact.
  - Restarting the server reconnects to the same surviving tab without reloading it.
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
- Mapping app tabs to Penpot connections.
- Agent ownership identity, exclusive assignment, release and recovery for parallel operation.

### Subsequent product work

- Installation, updates and signing.
- Broader OS and SSO coverage.
- Parallel agent sessions in separate tabs.
  - Required product capability, supported by the initial architecture.
  - Validate exclusive tab ownership and concurrent execution.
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
