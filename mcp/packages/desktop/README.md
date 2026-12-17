# Penpot MCP Desktop

An optional Electron-based desktop app that enables effectively headless interaction with Penpot through the local MCP server.

When using Penpot in a regular browser, inactive tabs may be suspended despite ongoing agent activity, disrupting MCP interactions. The desktop app provides a dedicated execution environment under our control.

- Agents can open new Penpot instances and establish connections automatically.
- Each tab retains its own execution environment while running in the background.
- Users can inspect and edit designs at any time using the regular Penpot interface.

The app hosts the existing Penpot web application, preserving the full capabilities of the Plugin API while keeping execution resources on the user's machine.

## Architecture

- The local MCP server and Electron run on the same machine. The server starts or reuses the app and requests new tabs.
- Each tab loads the regular Penpot webapp from the configured URL. Tabs share a login but have separate JavaScript state and MCP connections.
- The Penpot instance can run elsewhere. Its frontend must support tab-local MCP configuration and the host status API, and its bundled plugin must support local connections.

### Communication channels

- **Desktop control and status**
  - The server passes tab requests as launch arguments. If the app is running, Electron forwards the request to the existing instance.
  - Electron observes each tab through the webapp’s read-only `window.penpotHost` API and reports status to the server through an authenticated HTTP callback. This works even before login or plugin startup.
- **Agent operations**
  - The integrated plugin exchanges tasks and results directly with the MCP server over WebSocket.
- `desktop_open_tab` uses both channels. It returns the new tab’s `sessionId` once the server matches the app’s report to a live plugin connection.

### How the desktop app configures Penpot

- Electron adds query parameters to the Penpot URL when opening each tab, for example `http://localhost:3450/?mcp=local&mcp-ws=ws%3A%2F%2F127.0.0.1%3A4412`.
  - `mcp=local` tells the frontend to connect the integrated plugin automatically after login.
  - `mcp-ws` supplies the server’s loopback WebSocket URL (`ws://127.0.0.1:4412` here). The frontend defaults to `ws://localhost:4402` if omitted.
- Before login redirects, the frontend removes both parameters from the URL and stores the endpoint in the tab’s `sessionStorage`.
  - The override survives navigation and reloads. `?mcp=default` clears it.
- Local mode bypasses the profile’s MCP settings and requires no hosted MCP token. Other tabs and profile preferences remain unchanged.
  - The editor’s connection controls apply to the local connection.
