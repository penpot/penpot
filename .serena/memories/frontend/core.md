# Frontend

Start at `app.main.ui` for Rumext components, `app.main.data` for Potok events, and `app.main.refs` for derived state. Shared model rules live in `mem:common/core`.

## UI and integration

- Exports live in `app.main.data.exports.*`: assets (shapes and frames) and files (binfile) both run as jobs of the jobs substrate (`create-export-*-job` + `dj/watch-job` on the websocket; the widget `ui.exports.assets/progress-widget` shows milestones `{stage counters}`, downloads on the completed row's `result` and cancels by job id). With render-wasm active the export never leaves the browser: the shared worker WASM module renders it (one file, a ZIP of shapes or a multi-page boards PDF) and the client downloads it locally, with no job.
- CLJS app components, accessibility and Design System: `mem:frontend/ui-cljs`. SCSS modules and Design System tokens: `mem:frontend/ui-styles`.
- Shared `frontend/packages/ui` React library and Storybook: `mem:frontend/ui-package`. JS text editor and render-wasm artifacts: `mem:frontend/text-editor`.
- PO files and locale conventions: `mem:frontend/translations`.
- JS Plugin API bindings and proxies: `mem:frontend/plugin-api-to-cljs-binding`; plugin save waits and rollback events: `mem:frontend/plugin-save-events`. External SaaS hooks and script load order: `mem:frontend/host-integration`.

## Workspace

- Store, refs, and interaction streams: `mem:frontend/workspace-store`.
- Local and remote commits, rebase, and undo: `mem:frontend/workspace-commits`.
- Save queue, rejected edits, retries, and recovery: `mem:frontend/workspace-persistence`.
- Modifier previews, transform commits, and WASM bridge: `mem:frontend/workspace-transforms`.
- Design token model, workspace application and propagation: `mem:common/tokens`.

## App shell

- Public URI selection for a shared frontend on trusted alternate origins, router, history, SSO destinations and team context: `mem:frontend/routing`.
- Authentication event sources and invitations: `mem:frontend/auth-events`.
- Error boundary, transport errors and reports: `mem:frontend/error-reporting`.
- WebSocket lifetime, membership revocation, and job progress: `mem:frontend/websocket-notifications`.
- Dashboard state and invitation controls: `mem:frontend/dashboard`. Import analysis and uploads: `mem:frontend/imports`. Viewer routes and bundle resolution: `mem:frontend/viewer`.

## Testing and diagnosis

- Choose the frontend test suite: `mem:frontend/testing`. Run `./scripts/ci frontend` from the repo root for lint, unit tests and format; see `mem:scripts/ci`.
- Failed compile, stale hot reload, or compiler warnings: `mem:frontend/compile-diagnostics`.
- Inspect the live browser, navigate or observe events: `mem:frontend/cljs-repl`. For delayed Internal Error pages, see `mem:frontend/handling-crashes`.
- Real pointer or keyboard input: `mem:frontend/playwright-gestures`.
