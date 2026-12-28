# Guided tours

A guided tour is a card beside a real control that asks for a small result and ticks it by reading the file, or the rest of the app state. It runs in a practice file in the user's Drafts, and may go on in other files and on the dashboard. It is offered from the menus and from release slides, and never starts unasked. Flag: `:guided-tours`.

## Layers

- `app.main.data.tours` is light: the catalog, `start-tour`, and the completed mark in the profile prop `:completed-tours`. The dashboard and the release notes use it, so it must not require anything under `app.main.data.workspace`; that would pull workspace code into the dashboard's module.
- `app.main.data.workspace.tours` is the engine. `tours.world` holds what a check may read, `tours.camera` moves the view.
- One namespace per tour under `app.main.data.workspace.tours`. A definition requires `world`, `camera` and workspace events, never the engine.
- `app.main.ui.workspace.tours` draws the card and the marker; `app.main.ui.tours` is the catalogue modal.
- `app.main.ui.dashboard.tours` loads the card, with the engine, from the workspace module, and only when a tour has something to show on the dashboard. It must not require either of them.

## Hiding a tour

`:requires` in the catalog names features: without them the catalogue shows the tour as unavailable. `:flags` names configuration flags: without them the tour is hidden, and one left half done is not resumed.

## Several files

A tour runs in *places*, each one a file. `:home` is the practice file; a definition names the others under `:places`. The docstring of the engine gives the keys.

- A step happens in its `:place`, and a task is asked in its own `:place`, both `:home` unless said otherwise. A step that sends the reader to another file is a step of the first file with a task asked in the second.
- The tour follows the reader and never moves them unasked. In the wrong file, the card says so and offers to go to the right one.
- The engine makes a place that has `:name` and `:scene`: it creates the file when the reader first goes there, lays the scene on arrival, and deletes the file with the practice file. Use `:found?` and `:open` for a file that the reader makes or already has.
- `:found?` recognises an open file from the state, which may prove it only after more data loads. The `:found?` of a `:disposable` place must tie the file to the tour's own files, because "delete the practice file" deletes it too.
- `app.main.data.tours/get-place` alone decides which place is open, from the id of a file or from `get-dashboard-id`. If a file id stops being enough to name what is open, change it, and what builds a place: `app.main.data.tours/get-file-place`, `place-found`, and the navigation of `go-to-file`.
- One tour runs per browser, and its tabs follow each other through localStorage. The storage holds the tour and the state a copy, so `resume-tour` reads the storage. What must survive a resume is stored first, as `place-found` does. Only a finished tour lives in the state alone. A tab claims a file there before it lays a scene or makes a need in it (`claim-file`), because another tab with the same file open would do it too.
- A step cannot be entered in a file that the reader may not edit. A known place whose file is gone is still offered.

## The dashboard

- `:dashboard` is a place of every tour, with no file, no scene, no needs, and no undo history. It is the dashboard of the team that holds the practice file; the card stays away from those of other teams. A definition does not declare it: a step or a task names it in its `:place`.
- The stored tour carries `:on-dashboard`, because the dashboard cannot read the definition. The engine sets it on entering a step and on resuming, in `note-dashboard`. A reader who goes on from a step on the dashboard keeps the card there; one who comes from a file in the middle of the tour does not see it.
- The visit ends with `app.main.data.dashboard/finalize`, as it ends with `finalize-workspace` in a file. Work that must stop when the reader leaves uses `watch-leave` or `watch-closing`, never one of the two events. Changing the team closes one dashboard and opens another, so the tour is resumed when the reader comes back to its team.
- `:current-file-id` says nothing on the dashboard: the viewer leaves its last file there. Ask `on-dashboard?` in the engine.
- Deleting the practice file from the dashboard ends the tour. Every such path emits `app.main.data.dashboard/delete-file`, and `app.main.data.tours/watch-practice-file` listens to it without the engine. Deleting a project that the reader moved the file to does not end the tour.
- The anchor `{:file :home}` points at the card of that file, which carries `data-tour="file-<id>"`.
- A tour whose first step is on the dashboard has `:starts-at :dashboard` in the catalog; a test compares it with the definition. The scene is laid at the first visit to the practice file and keeps the current step.

## Adding a tour

- Write the definition, then add it to `definitions` in the engine and to `catalog`, with the version that shipped the feature and the features it `:requires`. The keys of a definition are easiest to read in `tours/stroke_per_side.cljs`.
- Point at an element with a `data-tour` attribute, not with `data-testid`. A step whose anchor is not on screen still works.
- The card keeps off the shapes of the scene where it can. When the anchor is not the shape that the reader must see, such as the target of a drag, name that shape under `:clear`: the card then covers the rest of the scene before it.
- `:done?` is a pure, total predicate over the world. It checks the result, not the click, so any way that reaches the result counts. Use `:latch` only for selecting a shape or opening a panel, which later work in the same step undoes.
- A task about anything but shapes, selection, layout, or tokens needs `:observe` on the definition: a pure, total function of the app state that returns a small map of plain values, found under `:observed` in the world. It runs on every state change, so it only picks values. `world/modal-open?` says which dialog is open.
- `:solve` ("Show me") emits the events the interface emits. It may finish later, as tokens do; the engine waits for the tasks to hold before it offers the undo. The undo goes through the undo history. A step whose `:solve` acts on the server, such as publishing the file, also needs `:undo`.
- A step that builds on an earlier exercise lists what it builds on under `:needs`, because the reader may have skipped it. The engine makes what is missing in the open file before `:enter`. A reader can skip a step without opening its file, so give a need the `:place` of the step that relies on it, even when the exercise happens in another file. A `:met?` that asks for more than the step needs makes the work twice, for a reader who did it another way.
- `:enter` must work for a reader who arrives with Skip or Back, and must not do the exercise.
- Lock decorations and texts of the scene (`:blocked`), so that a click reaches the shape of the exercise. A click does not select a filled board at the root; put it inside another board.
- Order the exercises so that each one helps less than the one before.

## Traps

- An open dialog raises the card above its backdrop, and the card stands off the dialog. Two things follow for a step that opens one: the keyboard cannot reach the card with Tab until the dialog closes, and the dialog stays open when the reader goes on, so the `:enter` of the next step closes it.
- The scene and a token `:setup` are committed without undo entries; otherwise the reader's first undo removes the exercise.
- `update-profile-props` replaces a prop whole, so `mark-completed` sends the full set.
- The style watcher ignores a new `.scss` file until a full style compile.
