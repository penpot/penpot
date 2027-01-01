# Plugins

`plugins/`: standalone TypeScript/pnpm workspace for Plugin API packages and sample plugins. Related to, distinct from, frontend CLJS Plugin API runtime.

## Layout

- `libs/plugin-types`: TypeScript declarations for the public Penpot Plugin API. Type-only package; runtime behavior is implemented elsewhere.
- `libs/plugins-runtime`: runtime that loads plugins and exposes/generated API behavior to plugin code.
- `libs/plugins-styles`: reusable styling package for plugins. Keep its root
  `styles.css`: it imports `src/lib/styles.css` and mirrors the bundled file
  `tools/scripts/build-css.mjs` publishes. When a consumer depends on the same
  version as this package, pnpm links the source tree instead of the published
  package, and the documented `@penpot/plugin-styles/styles.css` import must
  still resolve.
- `apps/*-plugin`: sample/development plugins. `apps/e2e`: plugin e2e tests.

## Dev Workflow

- From `plugins/`: install `pnpm -r install`; runtime dev server `pnpm run start` or `pnpm run start:app:runtime`; sample plugin `pnpm run start:plugin:<name>`; build runtime `pnpm run build:runtime`; build plugins `pnpm run build:plugins`; lint `pnpm run lint`; format `pnpm run format:check` / `pnpm run format`; tests `pnpm run test`; e2e `pnpm run test:e2e`.
- If a change affects public Plugin API types or runtime, update `plugins/CHANGELOG.md`. Prefix type/signature entries with `**plugin-types:**`; runtime behavior entries with `**plugin-runtime:**`.
- Every new or changed Plugin API member gets a test in `apps/plugin-api-test-suite/src/tests/` in the same change, whenever the suite can reach the case (skip only what its README lists as not reachable headless, such as needing a second user or closing the plugin). Cover each new behavior, including null and error cases. Read `apps/plugin-api-test-suite/README.md` before writing one: call the API through `ctx.penpot`/`ctx.penpotMgmt`, tag backend-dependent tests `skipIfMocked`, and rerun `gen:api` (then prettier on `src/generated/api-surface.json`, since the generator writes it unformatted) after changing `libs/plugin-types/index.d.ts`.
- Publishing the libs to npm (release script flags, exact pins in `apps/composable-test-suite`, changelog header, then the MCP follow-up): `mem:workflow/releasing-plugins-and-mcp`.
- Cross-cutting testing principles and anti-patterns: `mem:testing`.
- JS Plugin API behavior inside Penpot app: `mem:frontend/plugin-api-to-cljs-binding`; TS declarations are not runtime code; many API objects are CLJS proxies in `frontend/src/app/plugins/*.cljs`.
- For sandbox startup and plugin lifetime in `libs/plugins-runtime`, see `mem:plugins/runtime`.

## Sandbox and global cleanup

- `src/index.ts` calls `bootstrapSES()` (in `src/lib/bootstrap.ts`) at module load. If `repairIntrinsics` throws, the error is caught, `getPluginsRuntimeError()` exposes it, and `initPluginsRuntime` installs no `ɵ*` globals: the frontend app still boots, plugins and MCP are unavailable in that environment. On failure, `Function.prototype.toString` has already been replaced but no intrinsics are hardened and no compartment/sandbox is created — never run plugins on that path.
- SES validates prototypes and removes unknown properties; it cannot restore a global, and it accepts a replaced function. In Chromium before 158, `Temporal` takes the prototypes of the context that first reads it (Tampermonkey with "Allow User Scripts", for example), and SES 2.2+ rejects it. `frontend/resources/polyfills/temporal.js` deletes such a `Temporal` before `libs.js` loads: SES captures the global on import, so `bootstrapSES()` is too late, and resetting the top prototype leaves the inner ones foreign. Plugins then run without `Temporal`. To reproduce without the extension, read `iframe.contentWindow.Temporal` from the parent, then run SES inside the iframe.
- The runtime uses SES compartments. Public API return values are passed through `ses.safeReturn` before crossing back to plugin code.
- Plugin `fetch` is sanitized: credentials are omitted and Authorization is blanked. The exposed response only includes ok/status/statusText/url/text/json.
- Timer callbacks are wrapped to mark plugin-originated errors, and timeout/interval IDs are tracked so plugin close can clear them.
- Plugin-originated errors are tracked in a WeakMap instead of mutating error objects, because SES can freeze errors.
- Closing a plugin removes public API keys from the compartment globalThis.

## Lifecycle

- Loading a plugin closes existing non-background plugins and removes them from the runtime registry. Background plugins (`allowBackground`) keep running and must stay registered: the registry routes their UI `postMessage` traffic by sender iframe and is what `ɵunloadPlugin` searches.
- If sandbox evaluation fails, the runtime marks the error as plugin-originated, closes the plugin, and rethrows.
- `plugin-manager` removes event listeners, timers, intervals, and modal state on close, and marks the plugin destroyed. Listener callbacks check that flag because Penpot events can fire after close.

## Modal/UI behavior

- Modal URL preparation differs by manifest version: v1 uses query string parameters, v2 puts parameters in the URL hash.
- Frontend and runtime manifest fetches reject malformed URLs and non-HTTP(S) schemes before sending a request. Frontend resolves relative references against `cf/public-uri` and reports `:type :validation` and `:code :invalid-manifest-url`; direct runtime manifest fetches resolve against the current page. The frontend registry stores the original reference and supplies an absolute resource base as `host`; runtime resource resolution requires an absolute base. See `mem:frontend/plugin-api-to-cljs-binding` for the version-specific base. The manifest URL restriction does not apply to UI URLs or inline plugin code.
- Runtime manifest fetches and new modal document navigations append `__penpot_plugin_resource_cache_bust` with the compiled Penpot build tag, or a fresh random value when initialized without a tag. Frontend manifest fetches add or replace `version` with the compiled tag without changing stored URLs; a plugin update within the same build may remain cached. Runtime duplicate keys are retained and may limit cache busting if the origin or CDN ignores the new value. Servers must accept extra parameters and cache on them; UI scripts and styles remain separate requests.
- `openModal` is idempotent for the same iframe source and avoids reopening when the target URL is already displayed.
- Modal permissions are derived from manifest permissions (`allow:downloads`, `clipboard:read`, `clipboard:write`).
- `resizeModal` clamps to at least 200x200 and at most the window minus margins, adjusting transform so the modal remains in the viewport.
