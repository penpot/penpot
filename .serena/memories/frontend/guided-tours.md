# Guided tours

A guided tour is a card beside a real control of the workspace that asks for a small result and ticks it by reading the file, or the rest of the app state. It runs in a practice file in the user's Drafts, is offered from the menus and from release slides, and never starts unasked. Flag: `:guided-tours`.

## Layers

- `app.main.data.tours` is light: the catalog, `start-tour`, and the completed mark in the profile prop `:completed-tours`. The dashboard and the release notes use it, so it must not require anything under `app.main.data.workspace`; that would pull workspace code into the dashboard's module.
- `app.main.data.workspace.tours` is the engine. `tours.world` holds what a check may read, `tours.camera` moves the view.
- One namespace per tour under `app.main.data.workspace.tours`. A definition requires `world`, `camera` and workspace events, never the engine.
- `app.main.ui.workspace.tours` draws the card and the marker; `app.main.ui.tours` is the catalogue modal.

## Adding a tour

- Write the definition, then add it to `definitions` in the engine and to `catalog`, with the version that shipped the feature and the features it `:requires`. The keys of a definition are easiest to read in `tours/stroke_per_side.cljs`.
- Point at an element with a `data-tour` attribute, not with `data-testid`. A step whose anchor is not on screen still works.
- `:done?` is a pure, total predicate over the world. It checks the result, not the click, so any way that reaches the result counts. Use `:latch` only for selecting a shape or opening a panel, which later work in the same step undoes.
- A task about anything but shapes, selection, layout, or tokens needs `:observe` on the definition: a pure, total function of the app state that returns a small map of plain values, found under `:observed` in the world. It runs on every state change, so it only picks values. `world/modal-open?` says which dialog is open.
- `:solve` ("Show me") emits the events the interface emits. It may finish later, as tokens do; the engine waits for the tasks to hold before it offers the undo.
- `:enter` must work for a reader who arrives with Skip or Back, and must not do the exercise.
- Lock decorations and texts of the scene (`:blocked`), so that a click reaches the shape of the exercise. A click does not select a filled board at the root; put it inside another board.
- Order the exercises so that each one helps less than the one before.

## Traps

- An open dialog raises the card above its backdrop, and the card stands off the dialog. Two things follow for a step that opens one: the keyboard cannot reach the card with Tab until the dialog closes, and the dialog stays open when the reader goes on, so the `:enter` of the next step closes it.
- The scene and a token `:setup` are committed without undo entries; otherwise the reader's first undo removes the exercise.
- `update-profile-props` replaces a prop whole, so `mark-completed` sends the full set.
- The style watcher ignores a new `.scss` file until a full style compile.
