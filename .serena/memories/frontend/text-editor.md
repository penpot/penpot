# Frontend text editor

- The renderer picks the editor. Classic (SVG) uses the v1 Draft.js editor: `app.main.ui.workspace.shapes.text.editor` over `frontend/packages/draft-js`, with state in `:workspace-editor-state`. The WASM renderer always enables `text-editor-wasm/v1` (`app.main.features/setup-wasm-features`): `app.main.ui.workspace.shapes.text.v3-editor` plus `app.render-wasm.text-editor`, with styles in `:workspace-wasm-editor-styles`. Shared text data rules are in `mem:common/text`.
- The `text-editor/v2` and `text-editor/v2-html-paste` feature names stay in `app.common.features` only so stored team and file features keep validating; nothing reads them.
- Workspace HTML paste runs only with `text-editor-wasm/v1-html-paste`. Parsing lives in `app.util.text.clipboard` (`html->fragment`, `html->payload`); `app.render-wasm.text-paste` turns fragments into content. The classic v1 editor handles paste inside Draft.js.
- Text behavior can cross render-wasm and CLJS integration; verify the runtime that owns the changed behavior. For the separate shared UI package see `mem:frontend/ui-package`.
