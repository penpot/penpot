# MCP plugin connections

## Transport and connection lifecycle

- Start at `PluginBridge`, `dispatch/MultiInstanceTaskDispatcher` and `RedisBridge` under `mcp/packages/server/src/`, and `main.ts` and `ReconnectPolicy.ts` under `mcp/packages/plugin/src/`. For OAuth client authentication, see `mem:mcp/oauth`.
- The browser gets `mcp-ws-uri` from frontend config: an explicit override or the instance public URI joined with `mcp/ws`. Keep that same-origin proxy routed to the matching MCP process in each devenv; offset host ports rather than internal ports. Sockets live only in the owning Node process. PostgreSQL holds access tokens and profile settings, not a socket registry; Redis routes cross-instance work. See `mem:devenv/core`.
- The integrated manifest is built in memory. Its `plugin.js` URL includes `?version=` from `cf/compiled-version-tag`. Iframe document navigations use the same build tag in the plugin runtime's cache query; `index.js` is a separate request and is not versioned by it. The CDN cache key must include these parameters. They do not pin a build at the origin during a mixed rollout or reload code in open tabs.
- `RequestGuard` protects HTTP and WebSocket entry points; keep it ahead of plugin messages. Single-user mode defaults to loopback even in remote mode; multi-user mode relies on user tokens. Check the proxy's forwarded `Host` and the plugin iframe's actual `Origin` against the configured hostnames, not URLs or ports. See `RequestGuard` and the environment table in `mcp/README.md`; bridge test doubles must provide the guard.
- MCP session IDs derive from the frontend session ID, not the file, so reconnect can reuse an ID while the previous socket is still open. For the same user and session the latest connection wins. Across processes, displace only after seeing a foreign claim published after the local claim, using Redis channel order rather than clocks. Discovery deduplicates by session ID.
- WebSocket close `1008` stops the plugin's automatic reconnect; other close codes use capped backoff. A first connection rejected before `connected` never arms the frontend fallback watcher. Check the reported close reason and use the MCP menu to reconnect after correcting the cause.

## Session selection and agent usage

- Agents should use only well-defined sessions/connections (and two agents should not share a session).
- `TaskDispatcher.getCurrentSessionInfo` owns discovery formatting and guidance specific to the available sessions; standing selection rules live in `initial_instructions.md`. Both `high_level_overview` and `list_sessions` use it.
- `PluginBridge.sendLocalTask` records last use of a session, which is durable across reconnects (as an indicator for session usage). 
